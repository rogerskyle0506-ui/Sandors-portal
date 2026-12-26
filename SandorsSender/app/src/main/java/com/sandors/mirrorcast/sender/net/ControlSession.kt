package com.sandors.mirrorcast.sender.net

import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket

class ControlSession(private val host: String, private val port: Int) {
    private lateinit var socket: Socket
    private lateinit var input: InputStream
    private lateinit var writer: BufferedWriter

    fun connect() {
        val clean = host.substringBefore('%')
        socket = Socket()
        socket.tcpNoDelay = true
        socket.keepAlive = true
        socket.connect(InetSocketAddress(clean, port), 4_000)
        socket.soTimeout = 180_000
        input = BufferedInputStream(socket.getInputStream())
        writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
    }

    fun setIdleTimeout() {
        socket.soTimeout = 0
    }

    fun send(message: JSONObject) {
        synchronized(writer) {
            writer.write(message.toString())
            writer.write("\n")
            writer.flush()
        }
    }

    fun read(): JSONObject? {
        while (true) {
            val line = readBoundedLine() ?: return null
            if (line.isBlank()) continue
            return try {
                JSONObject(line)
            } catch (_: JSONException) {
                continue
            }
        }
    }

    private fun readBoundedLine(): String? {
        val buf = ByteArrayOutputStream(256)
        var overflow = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (buf.size() == 0 || overflow) null else buf.toString("UTF-8")
            }
            if (b == '\n'.code) {
                return if (overflow) "" else buf.toString("UTF-8")
            }
            if (b == '\r'.code) continue
            if (!overflow) {
                if (buf.size() >= Wire.MAX_CONTROL_LINE_BYTES) {
                    overflow = true
                } else {
                    buf.write(b)
                }
            }
        }
    }

    fun close() {
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }
}
