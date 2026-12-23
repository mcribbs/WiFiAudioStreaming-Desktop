// SPDX-License-Identifier: EUPL-1.2-or-later
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking

/** Two local receivers, synthetic PCM, no server discovery or configured ports.
 * Exercise the production v2 packetizer across a failed read and reopen. */
object WindowsMulticastCheck {
    @JvmStatic fun main(args: Array<String>) = runBlocking {
        val loopback = InetAddress.getByName("127.0.0.1")
        val nic = checkNotNull(NetworkInterface.getByInetAddress(loopback))
        val group = InetAddress.getByName("239.255.42.23")
        var reads = 0
        var opens = 0
        val capture = WindowsCapture({ ++opens > 0 }, { if (++reads == 2) -1 else 8 },
            {}, { "injected invalidation" })
        check(capture.start())
        try {
            MulticastSocket(0).use { first ->
                val target = InetSocketAddress(group, first.localPort)
                MulticastSocket(first.localPort).use { second ->
                    val clients = listOf(first, second)
                    clients.forEach {
                        it.soTimeout = 2000
                        it.joinGroup(target, nic)
                    }
                    MulticastSocket(0).use { sender ->
                        sender.networkInterface = nic
                        sender.timeToLive = 0
                        repeat(2) { seq ->
                            val pcm = ShortArray(checkNotNull(capture.next())) { 42 }
                            val packet = ByteBuffer.allocate(26)
                            NetworkHandler_v1.processEngineFrame(pcm, ShortArray(8), packet, 8, 2) { length ->
                                sender.send(DatagramPacket(packet.array(), length, target))
                            }
                            for (client in clients) {
                                val received = DatagramPacket(ByteArray(64), 64)
                                client.receive(received)
                                check(received.port == sender.localPort && received.length == 26)
                                val bytes = ByteBuffer.wrap(received.data)
                                check(bytes.int == 0x57460200)
                                check(bytes.short.toInt() == seq && bytes.int == seq * 4)
                            }
                        }
                    }
                }
            }
            check(opens == 2)
        } finally {
            capture.stop()
        }
        println("WindowsMulticastCheck passed")
    }
}
