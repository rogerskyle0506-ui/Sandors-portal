package com.sandors.mirrorcast.sender.net

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport

/**
 * Zero-allocation UDP fragmenter with lightweight burst pacing so large 1080p
 * keyframes do not overflow Fire TV Stick Wi-Fi / UDP receive queues.
 */
class Packetizer(
    private val socket: DatagramSocket,
    private val address: InetAddress,
    private val port: Int,
) {
    private val sequence = AtomicInteger(0)
    private val txBuffer = ByteArray(Wire.HEADER_SIZE + Wire.MAX_PAYLOAD)
    private val headerView = ByteBuffer.wrap(txBuffer)
    private val datagram = DatagramPacket(txBuffer, txBuffer.size, address, port)

    @Synchronized
    fun sendFrame(kind: Int, flags: Int, timestampMs: Long, payload: ByteArray) {
        val max = Wire.MAX_PAYLOAD
        val count = if (payload.isEmpty()) 1 else (payload.size + max - 1) / max
        if (count > Wire.MAX_FRAGMENTS) return
        val frameSeq = sequence.getAndIncrement()
        val paceBurst = count > 8
        var offset = 0
        for (frag in 0 until count) {
            val len = if (payload.isEmpty()) 0 else minOf(max, payload.size - offset)
            headerView.clear()
            headerView.putInt(Wire.MAGIC)
            headerView.put(Wire.VERSION.toByte())
            headerView.put(kind.toByte())
            headerView.put(flags.toByte())
            headerView.put(0)
            headerView.putInt(frameSeq)
            headerView.putInt((timestampMs and 0xffffffffL).toInt())
            headerView.putShort(frag.toShort())
            headerView.putShort(count.toShort())
            if (len > 0) {
                System.arraycopy(payload, offset, txBuffer, Wire.HEADER_SIZE, len)
            }
            datagram.length = Wire.HEADER_SIZE + len
            socket.send(datagram)
            offset += len
            if (paceBurst && (frag and 7) == 7 && frag + 1 < count) {
                LockSupport.parkNanos(120_000L)
            }
        }
    }
}
