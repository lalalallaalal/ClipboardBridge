package com.lala.clipboardbridge

import android.os.Handler
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lala.clipboardbridge.lan.FileSink
import com.lala.clipboardbridge.lan.LanServer
import com.lala.clipboardbridge.protocol.LanFeatures
import com.lala.clipboardbridge.protocol.LanOffer
import com.lala.clipboardbridge.protocol.LanPhoneOutbox
import com.lala.clipboardbridge.protocol.LanProtocol
import com.lala.clipboardbridge.protocol.ShareGroup
import com.lala.clipboardbridge.protocol.SecureProtocol
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.cert.X509Certificate
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith

/** Photo positions and files go only to a Mac that said it understands them. Fixed data only; needs Wi-Fi. */
@RunWith(AndroidJUnit4::class)
class ShareLinkTest {
    private val main = Handler(Looper.getMainLooper())
    private val offers = LinkedBlockingQueue<LanOffer>()
    private val connected = LinkedBlockingQueue<Boolean>()
    private var server: LanServer? = null
    private var client: SSLSocket? = null
    private val kinds = setOf(LanProtocol.PHONE_GROUP, LanProtocol.PHONE_IMAGE, LanProtocol.RECEIPT)

    private fun <T> onMain(block: () -> T): T =
        FutureTask(Callable { block() }).also { main.post(it) }.get(5, TimeUnit.SECONDS)
    private fun connect(files: FileSink? = null): Pair<LanServer, SSLSocket> {
        val lan = onMain {
            LanServer(InstrumentationRegistry.getInstrumentation().targetContext,
                stateChanged = { ready, _ -> if (ready) connected.add(true) },
                offerChanged = { offer -> if (offer != null) offers.add(offer) },
                payload = { _, _ -> 0 }, diagnostic = { }, files = files).also { it.start(); server = it }
        }
        val offer = offers.poll(10, TimeUnit.SECONDS)
        assumeNotNull(offer)
        val trust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) =
                assertArrayEquals(offer!!.certificateHash, SecureProtocol.hash(chain[0].encoded))
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }
        val socket = SSLContext.getInstance("TLSv1.3").apply { init(null, arrayOf(trust), null) }.socketFactory.createSocket() as SSLSocket
        client = socket
        socket.connect(InetSocketAddress(InetAddress.getByAddress(offer!!.address), offer.port), 5000)
        socket.soTimeout = 5000; socket.startHandshake()
        send(socket, LanProtocol.HELLO, 0, offer.token)
        LanProtocol.read(DataInputStream(socket.inputStream), setOf(LanProtocol.WELCOME))
        assertEquals(true, connected.poll(5, TimeUnit.SECONDS))
        return lan to socket
    }
    private fun send(socket: SSLSocket, kind: Int, id: Long, body: ByteArray) =
        socket.outputStream.run { write(LanProtocol.Header(kind, id, body.size).bytes() + body); flush() }
    private fun image() = ByteArray(4096).also { // Header-valid filler, not a picture.
        byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82, 0, 0, 0, 32, 0, 0, 0, 32).copyInto(it)
    }
    @After fun tearDown() { server?.let { lan -> onMain { lan.stop() } }; client?.let { runCatching { it.close() } } }

    @Test fun aMacThatAnnouncesGroupsGetsThePositionRightBeforeEachPhoto() {
        val (lan, socket) = connect(); val input = DataInputStream(socket.inputStream)
        assertFalse(onMain { lan.supportsPhotoGroups }); assertFalse(onMain { lan.featuresSettled })
        send(socket, LanProtocol.PROBE, 1, LanFeatures.body(LanFeatures.PHOTO_GROUPS))
        assertEquals(LanProtocol.RECEIPT, LanProtocol.read(input, kinds).first.kind)
        assertTrue(onMain { lan.supportsPhotoGroups && lan.featuresSettled && !lan.supportsFiles })
        val results = LinkedBlockingQueue<Result<LanPhoneOutbox.Delivery>>()
        for (index in 0..1) {
            val group = ShareGroup(ByteArray(8) { 9 }, 2, index)
            assertTrue(onMain { lan.sendPhone(LanProtocol.PHONE_IMAGE, image(), group) { results.add(it) } })
            val (first, body) = LanProtocol.read(input, kinds)
            assertEquals(LanProtocol.PHONE_GROUP, first.kind); assertEquals(index, ShareGroup.decode(body).index)
            val (second, photo) = LanProtocol.read(input, kinds)
            assertEquals(LanProtocol.PHONE_IMAGE, second.kind); assertEquals(first.id, second.id)
            send(socket, LanProtocol.PHONE_RECEIPT, second.id, byteArrayOf(1) + SecureProtocol.hash(photo))
            assertEquals(1, results.poll(5, TimeUnit.SECONDS)?.getOrNull()?.status)
        }
    }
    @Test fun partsOfAFileOverlapAndAreAnsweredInOrder() {
        val (lan, socket) = connect(); val input = DataInputStream(socket.inputStream)
        send(socket, LanProtocol.PROBE, 1, LanFeatures.body(LanFeatures.PHOTO_GROUPS or LanFeatures.FILES))
        LanProtocol.read(input, kinds)
        assertTrue(onMain { lan.supportsFiles })
        val results = LinkedBlockingQueue<Int>()
        fun part(value: Int) = ByteArray(LanProtocol.MAX_FILE_PART) { value.toByte() }
        fun offer(value: Int) = onMain { lan.sendPhone(LanProtocol.PHONE_FILE_PART, part(value), digest = SecureProtocol.hash(part(value))) { r -> results.add(r.getOrNull()?.status ?: -1) } }
        for (value in 1..LanPhoneOutbox.WINDOW) assertTrue(offer(value))
        assertFalse(offer(9)); assertFalse(onMain { lan.sendPhone(LanProtocol.PHONE_TEXT, byteArrayOf(97)) { } })
        for (value in 1..LanPhoneOutbox.WINDOW) {
            val (header, body) = LanProtocol.read(input, setOf(LanProtocol.PHONE_FILE_PART))
            assertArrayEquals(part(value), body)
            send(socket, LanProtocol.PHONE_RECEIPT, header.id, byteArrayOf(if (value == 2) 4 else 0) + SecureProtocol.hash(body))
            assertEquals(if (value == 2) 4 else 0, results.poll(5, TimeUnit.SECONDS))
        }
        assertTrue(offer(5)); assertTrue(offer(6))
        socket.close() // Whatever is still on its way ends as lost.
        assertEquals(-1, results.poll(10, TimeUnit.SECONDS)); assertEquals(-1, results.poll(5, TimeUnit.SECONDS))
    }
    @Test fun filesFromTheMacReachTheSinkInOrderAndTheEndOfTheLinkIsReported() {
        val steps = LinkedBlockingQueue<Pair<Int, Int>>()
        val (_, socket) = connect(object : FileSink {
            override fun receive(kind: Int, bytes: ByteArray): Int { steps.add(kind to bytes.size); return if (bytes.size == 5) 4 else 0 }
            override fun linkEnded() { steps.add(0 to 0) }
        })
        val input = DataInputStream(socket.inputStream); val answers = setOf(LanProtocol.RECEIPT, LanProtocol.PHONE_FEATURES)
        // A Mac that does not know the answer must not get it.
        send(socket, LanProtocol.PROBE, 1, LanFeatures.body(LanFeatures.PHOTO_GROUPS or LanFeatures.FILES))
        send(socket, LanProtocol.PROBE, 2, LanFeatures.body(LanFeatures.ASKS_PHONE))
        assertEquals(listOf(1L, 2L), List(2) { LanProtocol.read(input, answers).first.id })
        assertArrayEquals(LanFeatures.PHONE_BODY, LanProtocol.read(input, setOf(LanProtocol.PHONE_FEATURES)).second)
        for ((index, size) in listOf(4, 5).withIndex()) send(socket, LanProtocol.FILE_PART, 3L + index, ByteArray(size))
        send(socket, LanProtocol.TEXT, 5, byteArrayOf(97)) // Copying goes on between the parts.
        assertEquals(listOf(0, 4, 0), List(3) { LanProtocol.read(input, answers).second[0].toInt() })
        socket.close()
        assertEquals(listOf(LanProtocol.FILE_PART to 4, LanProtocol.FILE_PART to 5, 0 to 0), List(3) { steps.poll(10, TimeUnit.SECONDS) })
    }
    @Test fun anOlderMacGetsOnlyThePhoto() {
        val (lan, socket) = connect()
        Thread.sleep(1600)
        assertTrue(onMain { lan.featuresSettled && !lan.supportsPhotoGroups && !lan.supportsFiles })
        assertTrue(onMain { lan.sendPhone(LanProtocol.PHONE_IMAGE, image(), ShareGroup(ByteArray(8), 2, 0)) { } })
        assertEquals(LanProtocol.PHONE_IMAGE, LanProtocol.read(DataInputStream(socket.inputStream), kinds).first.kind)
    }
}
