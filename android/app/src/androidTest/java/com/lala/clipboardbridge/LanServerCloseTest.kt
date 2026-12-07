package com.lala.clipboardbridge

import android.os.Handler
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lala.clipboardbridge.lan.LanServer
import com.lala.clipboardbridge.protocol.LanOffer
import com.lala.clipboardbridge.protocol.LanPhoneOutbox
import com.lala.clipboardbridge.protocol.LanProtocol
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The TLS link is closed from main-thread callbacks (Wi-Fi lost, stop, send timeout). That must neither
 * do network I/O on the main thread nor wait for a peer that stopped reading. Fixed data only; needs Wi-Fi.
 */
@RunWith(AndroidJUnit4::class)
class LanServerCloseTest {
    private val main = Handler(Looper.getMainLooper())
    private val offers = LinkedBlockingQueue<LanOffer>()
    private val connected = LinkedBlockingQueue<Boolean>()
    private val clients = ArrayList<SSLSocket>()
    private var server: LanServer? = null

    /** Runs on the main thread and rethrows whatever it threw there. */
    private fun <T> onMain(block: () -> T): T =
        FutureTask(Callable { block() }).also { main.post(it) }.get(5, TimeUnit.SECONDS)

    private fun start(): LanServer = onMain {
        LanServer(InstrumentationRegistry.getInstrumentation().targetContext,
            stateChanged = { ready, _ -> if (ready) connected.add(true) },
            offerChanged = { offer -> if (offer != null) offers.add(offer) },
            payload = { _, _ -> 0 }, diagnostic = { }).also { it.start(); server = it }
    }
    private fun nextOffer(): LanOffer {
        val offer = offers.poll(10, TimeUnit.SECONDS)
        assumeNotNull(offer) // No Wi-Fi/LAN address: nothing to bind, so nothing to test.
        return offer!!
    }
    /** The same steps the Mac takes: pinned certificate, one-time token, WELCOME. */
    private fun connect(offer: LanOffer, receiveBuffer: Int? = null): SSLSocket {
        val trust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) = throw CertificateException()
            override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) {
                if (!MessageDigest.getInstance("SHA-256").digest(chain[0].encoded).contentEquals(offer.certificateHash)) throw CertificateException()
            }
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }
        val tls = SSLContext.getInstance("TLSv1.3").apply { init(null, arrayOf(trust), null) }
        val socket = tls.socketFactory.createSocket() as SSLSocket
        clients.add(socket)
        receiveBuffer?.let { socket.receiveBufferSize = it }
        socket.connect(InetSocketAddress(InetAddress.getByAddress(offer.address), offer.port), 5000)
        socket.soTimeout = 5000
        socket.startHandshake()
        socket.outputStream.run { write(LanProtocol.Header(LanProtocol.HELLO, 0, 32).bytes() + offer.token); flush() }
        LanProtocol.read(DataInputStream(socket.inputStream), setOf(LanProtocol.WELCOME))
        assertEquals(true, connected.poll(5, TimeUnit.SECONDS))
        return socket
    }

    @After fun tearDown() {
        server?.let { lan -> runCatching { onMain { lan.stop() } } }
        clients.forEach { runCatching { it.close() } }
    }

    @Test fun stoppingOnTheMainThreadWithAConnectedPeerIsSafe() {
        val lan = start()
        val client = connect(nextOffer())
        onMain { lan.stop() }
        val ended = try { client.inputStream.read() == -1 }
            catch (_: SocketTimeoutException) { false } catch (_: IOException) { true }
        assertTrue("The peer should see the link end promptly", ended)
    }

    @Test fun aStalledPeerDoesNotBlockStoppingOrTheNextConnection() {
        val lan = start()
        connect(nextOffer(), receiveBuffer = 16384) // Never reads again, so the phone's send stalls.
        val results = LinkedBlockingQueue<Result<LanPhoneOutbox.Delivery>>()
        val image = ByteArray(LanProtocol.MAX_IMAGE) // Header-valid filler, not a picture.
        byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82, 0, 0, 3, -24, 0, 0, 3, -24).copyInto(image)
        assertTrue(onMain { lan.sendPhone(LanProtocol.PHONE_IMAGE, image) { results.add(it) } })
        Thread.sleep(1000)
        assertNull("The send should still be in flight", results.peek())
        onMain { lan.stop() }
        assertTrue(results.poll(2, TimeUnit.SECONDS)?.isFailure == true)
        onMain { lan.start() }
        val next = offers.poll(10, TimeUnit.SECONDS)
        assertNotNull("A new server should come up although the old link was stalled", next)
        connect(next!!) // Times out if the old sender or reader is still blocked.
    }
}
