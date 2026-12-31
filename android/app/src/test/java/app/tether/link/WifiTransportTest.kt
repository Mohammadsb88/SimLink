package app.tether.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WifiTransportTest {
    @Test fun interfaceFilteringAllowsHotspotAndBlocksCellularAndVpn() {
        assertTrue(WifiLocalNet.isAllowedInterface("ap0"))
        assertTrue(WifiLocalNet.isAllowedInterface("swlan0"))
        assertTrue(WifiLocalNet.isAllowedInterface("softap0"))
        assertTrue(WifiLocalNet.isAllowedInterface("wlan0"))
        assertTrue(WifiLocalNet.isHotspotInterface("ap0"))
        assertTrue(WifiLocalNet.isHotspotInterface("swlan0"))
        assertFalse(WifiLocalNet.isHotspotInterface("wlan0"))

        for (bad in listOf("", "lo", "rmnet0", "ccmni0", "tun0", "ppp0", "v4-rmnet0", "clat4")) {
            assertFalse(bad, WifiLocalNet.isAllowedInterface(bad))
        }
    }

    @Test fun addressFilteringAcceptsOnlyPrivateAndLinkLocalV4() {
        for (ok in listOf("10.135.215.35", "192.168.43.1", "172.16.0.1", "169.254.10.2")) {
            assertTrue(ok, WifiLocalNet.isPrivateOrLinkLocalV4(InetAddress.getByName(ok)))
        }
        for (bad in listOf("127.0.0.1", "100.72.24.79", "8.8.8.8", "1.1.1.1", "::1")) {
            assertFalse(bad, WifiLocalNet.isPrivateOrLinkLocalV4(InetAddress.getByName(bad)))
        }
    }

    @Test fun wifiTransportRoundTripsBytesAndSignalsClose() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val accepted = arrayOfNulls<Socket>(1)
        val latch = CountDownLatch(1)
        Thread {
            accepted[0] = server.accept()
            latch.countDown()
        }.start()

        val client = Socket("127.0.0.1", port)
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        val transport = WifiTransport(accepted[0]!!)
        assertEquals("wifi", transport.label)
        assertFalse(transport.packets)

        val got = ArrayList<ByteArray>()
        val closed = CountDownLatch(1)
        val rxLatch = CountDownLatch(1)
        transport.start({ b, n ->
            got += b.copyOfRange(0, n)
            rxLatch.countDown()
        }, { closed.countDown() })

        client.getOutputStream().write("hello-wifi".toByteArray())
        client.getOutputStream().flush()
        assertTrue(rxLatch.await(2, TimeUnit.SECONDS))
        assertArrayEquals("hello-wifi".toByteArray(), got.first())

        transport.write("reply-wifi".toByteArray())
        val replyBuf = ByteArray(10)
        assertEquals(10, client.getInputStream().read(replyBuf))
        assertEquals("reply-wifi", String(replyBuf))

        client.close()
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        transport.close()
        server.close()
    }
}
