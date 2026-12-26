package com.sandors.mirrorcast.receiver.net

import java.nio.ByteBuffer

class Reassembler(
    private val onDrop: (() -> Unit)? = null,
    private val onFrame: (kind: Int, flags: Int, timestampMs: Long, data: ByteArray) -> Unit,
) {
    private class Slot(
        val kind: Int,
        val flags: Int,
        val timestampMs: Long,
        val count: Int,
        val parts: Array<ByteArray?>,
        var got: Int,
        val bornNs: Long,
    )

    private val lock = Any()
    private val slots = HashMap<Long, Slot>()
    private var lastDropNotifyNs = 0L

    fun reset() {
        synchronized(lock) {
            slots.clear()
            lastDropNotifyNs = 0L
        }
    }

    fun push(packet: ByteArray, length: Int) {
        if (length < Wire.HEADER_SIZE) return
        val buf = ByteBuffer.wrap(packet, 0, length)
        if (buf.int != Wire.MAGIC) return
        val version = buf.get().toInt() and 0xFF
        if (version != Wire.VERSION) return
        val kind = buf.get().toInt() and 0xFF
        val flags = buf.get().toInt() and 0xFF
        buf.get()
        val frameSeq = buf.int
        val timestampMs = buf.int.toLong() and 0xffffffffL
        val frag = buf.short.toInt() and 0xFFFF
        val count = buf.short.toInt() and 0xFFFF
        if (count <= 0 || count > Wire.MAX_FRAGMENTS || frag >= count) return
        val payloadLen = length - Wire.HEADER_SIZE
        val payload = ByteArray(payloadLen)
        if (payloadLen > 0) buf.get(payload)

        if (count == 1) {
            onFrame(kind, flags, timestampMs, payload)
            return
        }

        var completed: ByteArray? = null
        var notifyDrop = false
        synchronized(lock) {
            val key = (kind.toLong() shl 32) xor (frameSeq.toLong() and 0xffffffffL)
            val now = System.nanoTime()
            val slot = slots.getOrPut(key) {
                Slot(kind, flags, timestampMs, count, arrayOfNulls(count), 0, now)
            }
            if (slot.count != count) return
            if (slot.parts[frag] == null) {
                slot.parts[frag] = payload
                slot.got += 1
            }
            if (slot.got == slot.count) {
                var total = 0
                for (part in slot.parts) total += part?.size ?: return
                val out = ByteArray(total)
                var cursor = 0
                for (part in slot.parts) {
                    val bytes = part ?: return
                    System.arraycopy(bytes, 0, out, cursor, bytes.size)
                    cursor += bytes.size
                }
                slots.remove(key)
                completed = out
            }
            if (slots.size > 6) {
                val it = slots.entries.iterator()
                var dropped = false
                while (it.hasNext()) {
                    if (now - it.next().value.bornNs > 80_000_000L) {
                        it.remove()
                        dropped = true
                    }
                }
                // Strict memory cap for 1 GB RAM Fire OS 7 Sticks
                while (slots.size > MAX_SLOTS) {
                    val oldest = slots.entries.minByOrNull { it.value.bornNs } ?: break
                    slots.remove(oldest.key)
                    dropped = true
                }
                if (dropped && now - lastDropNotifyNs > 500_000_000L) {
                    lastDropNotifyNs = now
                    notifyDrop = true
                }
            }
        }
        completed?.let { onFrame(kind, flags, timestampMs, it) }
        if (notifyDrop) onDrop?.invoke()
    }

    companion object {
        private const val MAX_SLOTS = 12
    }
}
