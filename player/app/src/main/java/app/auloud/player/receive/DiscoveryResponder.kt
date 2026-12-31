package app.auloud.player.receive

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import kotlin.concurrent.thread
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class DiscoveryResponder(model: String?, private val port: Int = ReceiveServer.RECEIVE_PORT) {
    private val reply = buildJsonObject {
        put("service", "AULOUD-RECEIVE-V1")
        put("port", port)
        val label = model.orEmpty().filter {
            it in ' '..'~' && (it.isLetterOrDigit() || it in " ._-+()")
        }.take(64).trim()
        put("device_name", label.takeIf { it.any(Char::isLetterOrDigit) } ?: "Android")
    }.toString().toByteArray()
    private var socket: DatagramSocket? = null

    fun start() {
        if (socket?.isClosed == false) return
        val bound = DatagramSocket(port)
        socket = bound
        thread(name = "Receive discovery", isDaemon = true) {
            bound.use {
                // One extra byte distinguishes a valid probe from a truncated longer packet.
                val bytes = ByteArray(PROBE.size + 1)
                val request = DatagramPacket(bytes, bytes.size)
                while (!bound.isClosed) {
                    try {
                        request.length = bytes.size
                        bound.receive(request)
                        if (request.length != PROBE.size || PROBE.indices.any { bytes[it] != PROBE[it] }) continue
                        bound.send(DatagramPacket(reply, reply.size, request.address, request.port))
                    } catch (_: IOException) {
                        break
                    }
                }
            }
        }
    }

    fun stop() {
        socket?.close()
        socket = null
    }

    private companion object {
        val PROBE = "AULOUD-DISCOVER-V1".toByteArray(Charsets.US_ASCII)
    }
}
