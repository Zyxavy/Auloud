package app.auloud.player.receive

import app.auloud.player.bundle.Manifest
import app.auloud.player.data.BookEntity
import app.auloud.player.data.LibraryRepository
import app.auloud.player.storage.FileBundleStorage
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryResponderTest {
    private val receivePort = ReceiveServer.RECEIVE_PORT
    private val probe = "AULOUD-DISCOVER-V1"
    private val loopback = InetAddress.getByName("127.0.0.1")

    private fun DatagramSocket.exchange(message: String): String {
        val bytes = message.toByteArray()
        send(DatagramPacket(bytes, bytes.size, loopback, receivePort))
        val packet = DatagramPacket(ByteArray(512), 512)
        receive(packet)
        assertEquals(receivePort, packet.port)
        return String(packet.data, 0, packet.length)
    }

    @Test fun onlyExactProbeGetsPublicFields() {
        val responder = DiscoveryResponder("  Tab\n<E>\u0000  ")
        responder.start()
        try {
            DatagramSocket().use { client ->
                client.soTimeout = 150
                for (bad in listOf("A", probe.lowercase(), probe + "\n", probe + "x".repeat(256))) {
                    assertThrows(SocketTimeoutException::class.java) { client.exchange(bad) }
                }
                client.soTimeout = 2000
                assertEquals("""{"service":"AULOUD-RECEIVE-V1","port":8089,"device_name":"TabE"}""", client.exchange(probe))
            }
        } finally {
            responder.stop()
        }
    }

    private val vm = ReceiveViewModel(
        booksRoot = ".",
        storage = FileBundleStorage(),
        library = object : LibraryRepository {
            override fun books() = emptyFlow<List<BookEntity>>()
            override suspend fun importBundle(bundleDir: String, manifest: Manifest): Result<BookEntity> = error("unused")
            override suspend fun refreshMissing(presentBundleDirs: Collection<String>) = Result.success(Unit)
            override suspend fun deleteBook(bookId: String) = Result.success(Unit)
        }
    )

    @Test fun pauseReleasesPortAndExplicitStopSurvivesResume() {
        try {
            vm.resume()
            DatagramSocket().use {
                it.soTimeout = 2000
                assertTrue(vm.state.value.code.isNotEmpty())
                assertFalse(it.exchange(probe).contains(vm.state.value.code))
            }
            vm.pause()
            DatagramSocket(receivePort).close()
            vm.resume()
            assertTrue(vm.state.value.listening)
            vm.stop()
            vm.pause()
            vm.resume()
            assertTrue(vm.state.value.stopped)
            DatagramSocket(receivePort).close()
            vm.start()
            assertTrue(vm.state.value.listening)
            DatagramSocket().use {
                it.soTimeout = 2000
                assertTrue(it.exchange(probe).contains("AULOUD-RECEIVE-V1"))
            }
        } finally {
            vm.clear()
        }
        DatagramSocket(receivePort).close()
    }

    @Test fun occupiedUdpPortLeavesManualTcpAvailable() {
        DatagramSocket(receivePort).use {
            try {
                vm.resume()
                assertTrue(vm.state.value.listening)
                Socket(loopback, receivePort).close()
            } finally {
                vm.clear()
            }
        }
    }
}
