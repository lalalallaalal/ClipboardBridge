package com.lala.clipboardbridge.lan

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.system.OsConstants
import com.lala.clipboardbridge.protocol.*
import java.io.DataInputStream
import java.io.IOException
import java.math.BigInteger
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.*
import javax.security.auth.x500.X500Principal

/** Takes files from the Mac. Called on the LAN worker only, so a slow disk never holds up the screen. */
interface FileSink {
    /** The receipt status for one FILE, FILE_PART or FILE_END. Throwing ends the link. */
    fun receive(kind: Int, bytes: ByteArray): Int
    fun linkEnded()
}

/** App-private TLS listener. Main owns lifecycle; one worker bounds accept/read/handshake work. */
class LanServer(private val context: Context,
    private val stateChanged: (Boolean, String) -> Unit,
    private val offerChanged: (LanOffer?) -> Unit,
    private val payload: (Int, ByteArray) -> Int,
    private val diagnostic: (String) -> Unit,
    private val files: FileSink? = null) {
    private val main = Handler(Looper.getMainLooper())
    private val network = context.getSystemService(ConnectivityManager::class.java)
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "ClipboardBridge-LAN").apply { isDaemon = true } }
    @Volatile private var epoch = 0
    @Volatile private var listener: SSLServerSocket? = null
    @Volatile private var socket: SSLSocket? = null
    @Volatile private var activeEpoch = -1
    @Volatile private var permit: LanTicket? = null
    private var bound: Pair<Network, Inet4Address>? = null
    private var endpoint: Triple<ByteArray, Int, ByteArray>? = null
    private var running = false
    private val outputLock = Any()
    private val sender = Executors.newSingleThreadExecutor { r -> Thread(r, "ClipboardBridge-LAN-send").apply { isDaemon = true } }
    private var phoneOutbox = LanPhoneOutbox() // Main only.
    private var reverseSocket: SSLSocket? = null // Main only, identity isolates late callbacks.
    private var phoneTimeout: Runnable? = null
    private var features: Int? = null // Main only. Null until this Mac has said what it supports.
    private var connectedAt = 0L
    val supportsPhotoGroups: Boolean get() = supports(LanFeatures.PHOTO_GROUPS)
    val supportsFiles: Boolean get() = supports(LanFeatures.FILES)
    private fun supports(feature: Int) = connected && (features ?: 0) and feature != 0
    /** Older Macs never announce features, so silence counts as an answer after a moment. */
    val featuresSettled: Boolean get() = features != null || SystemClock.elapsedRealtime() - connectedAt > 1500
    private val phoneCompletions = ArrayDeque<(Result<LanPhoneOutbox.Delivery>) -> Unit>() // In the order of phoneOutbox.
    /**
     * Ends a link from the main thread. Closing a TLS socket writes a close alert, which is network I/O and
     * must not run there; the listener is closed on the same short-lived thread to keep the order.
     */
    private fun release(client: SSLSocket?, host: SSLServerSocket? = null) {
        if (client == null && host == null) return
        Thread({ abort(client); try { host?.close() } catch (_: IOException) { } }, "ClipboardBridge-LAN-close")
            .apply { isDaemon = true }.start()
    }
    /**
     * Never on the main thread. Shutting the descriptor down first releases a reader or writer that is
     * blocked on a peer that stopped responding, so the close below cannot wait behind it.
     */
    private fun abort(client: SSLSocket?) {
        client ?: return
        try { ParcelFileDescriptor.fromSocket(client)?.use { Os.shutdown(it.fileDescriptor, OsConstants.SHUT_RDWR) } }
        catch (_: Exception) { /* Already closed: the plain close below still applies. */ }
        try { client.close() } catch (_: IOException) { }
    }
    private fun failPhone() {
        phoneTimeout?.let(main::removeCallbacks); phoneTimeout = null
        val callbacks = phoneCompletions.toList(); phoneCompletions.clear(); phoneOutbox = LanPhoneOutbox()
        for (callback in callbacks) callback(Result.failure(IOException("LAN transfer stopped")))
    }
    /** `group` is left out for a Mac that does not support it. */
    fun sendPhone(kind: Int, bytes: ByteArray, group: ShareGroup? = null, digest: ByteArray? = null,
        completion: (Result<LanPhoneOutbox.Delivery>) -> Unit): Boolean {
        val client = reverseSocket ?: return false
        if (!connected || client !== socket || !phoneOutbox.accepts(kind)) return false
        val request = try { phoneOutbox.begin(kind, bytes, SystemClock.elapsedRealtime(), digest) } catch (_: Exception) { return false }
        phoneCompletions.addLast(completion)
        val attempt = epoch
        val position = group?.takeIf { supportsPhotoGroups }?.body()
        sender.execute {
            try {
                check(attempt == epoch && socket === client)
                // One lock: nothing may come between a photo and its position.
                synchronized(outputLock) {
                    if (position != null) write(client, LanProtocol.PHONE_GROUP, request.id, position)
                    write(client, request.kind, request.id, request.bytes)
                }
            } catch (_: Exception) {
                main.post { if (reverseSocket === client && phoneCompletions.isNotEmpty()) { failPhone(); release(client) } }
            }
        }
        if (phoneTimeout == null) watchPhone(client)
        return true
    }
    private fun watchPhone(client: SSLSocket) {
        phoneTimeout?.let(main::removeCallbacks); phoneTimeout = null
        if (!phoneOutbox.waiting) return
        val deadline = Runnable {
            if (reverseSocket === client && phoneOutbox.expired(SystemClock.elapsedRealtime())) {
                failPhone(); release(client)
            }
        }
        phoneTimeout = deadline; main.postDelayed(deadline, 30000)
    }
    private fun write(client: SSLSocket, kind: Int, id: Long, bytes: ByteArray = byteArrayOf()) {
        val header = LanProtocol.Header(kind, id, bytes.size).bytes()
        synchronized(outputLock) {
            client.outputStream.write(header); client.outputStream.write(bytes); client.outputStream.flush()
        }
    }
    private var protocolStage = "TLS"
    private var registered = false
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { main.post { refresh() } }
        override fun onLost(network: Network) { main.post { refresh() } }
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) { main.post { refresh() } }
    }
    private val renew = object : Runnable {
        override fun run() {
            if (!running) return
            refresh(); publishOffer()
            main.postDelayed(this, 15000)
        }
    }
    val connected: Boolean get() = running && activeEpoch == epoch
    fun hasPermission(): Boolean = Build.VERSION.SDK_INT < 37 ||
        context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    fun start() {
        if (!running) {
            running = true
            try {
                network.registerNetworkCallback(NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build(), networkCallback)
                registered = true
            } catch (_: RuntimeException) { stateChanged(false, "네트워크 상태를 확인하지 못했어요.") }
            main.post(renew)
        } else refresh()
    }
    fun stop() {
        running = false; main.removeCallbacks(renew)
        if (registered) { network.unregisterNetworkCallback(networkCallback); registered = false }
        closeTransport()
        stateChanged(false, "고속 연결이 꺼져 있어요.")
    }
    private fun closeTransport() {
        failPhone(); reverseSocket = null
        epoch++; activeEpoch = -1; permit = null; endpoint = null; bound = null
        release(socket, listener)
        socket = null; listener = null
        offerChanged(null)
    }
    private fun refresh() {
        if (!running) return
        if (!hasPermission()) {
            if (bound != null) closeTransport()
            stateChanged(false, "고속 연결을 쓰려면 설정에서 ‘고속 연결 권한 허용’을 눌러 주세요.")
            return
        }
        val candidate = network.allNetworks.asSequence().filter { n ->
            network.getNetworkCapabilities(n)?.let { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) } == true
        }.mapNotNull { n -> network.getLinkProperties(n)?.linkAddresses?.map { it.address }
            ?.filterIsInstance<Inet4Address>()?.firstOrNull { !it.isLoopbackAddress && !it.isAnyLocalAddress && !it.isMulticastAddress }
            ?.let { n to it } }.firstOrNull()
        if (candidate != null && candidate == bound) return
        closeTransport()
        if (candidate == null) { stateChanged(false, "고속 연결을 쓰려면 Mac과 같은 Wi-Fi에 연결해 주세요."); return }
        bound = candidate
        val attempt = epoch
        stateChanged(false, "고속 연결을 준비하고 있어요.")
        worker.execute {
            var host: SSLServerSocket? = null
            try {
                if (attempt != epoch) return@execute
                val (tls, fingerprint) = identity()
                host = tls.serverSocketFactory.createServerSocket() as SSLServerSocket
                host.enabledProtocols = arrayOf("TLSv1.3")
                host.reuseAddress = true
                host.bind(InetSocketAddress(candidate.second, 0), 2)
                host.soTimeout = 1000
                if (attempt != epoch) return@execute
                listener = host
                val port = host.localPort
                main.post {
                    if (attempt == epoch && running) {
                        endpoint = Triple(candidate.second.address, port, fingerprint)
                        stateChanged(false, "고속 연결을 기다리고 있어요. 블루투스로 Mac을 확인하면 자동으로 연결돼요.")
                        publishOffer()
                    }
                }
                while (attempt == epoch) {
                    val client = try { host.accept() as SSLSocket } catch (_: java.net.SocketTimeoutException) { continue }
                    socket = client
                    try { serve(client, attempt) } catch (error: Exception) {
                        val reason = Regex("[A-Z_]*(?:SIGNATURE|CERTIFICATE|PROTOCOL|CIPHER)[A-Z_]*").findAll(error.message ?: "").map { it.value }.distinct().take(3).joinToString("/")
                        val summary = "LAN $protocolStage: ${error.javaClass.simpleName} $reason"
                        main.post { if (attempt == epoch) diagnostic(summary) }
                    }
                    finally {
                        abort(client); files?.linkEnded()
                        if (socket === client) socket = null
                        val wasAuthenticated = activeEpoch == attempt
                        if (wasAuthenticated) activeEpoch = -1
                        main.post {
                            if (attempt == epoch && running) {
                                if (wasAuthenticated) permit = null
                                if (reverseSocket === client) { failPhone(); reverseSocket = null }
                                stateChanged(false, "고속 연결이 끊겼어요. 자동으로 다시 연결할게요.")
                                publishOffer()
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                main.post {
                    if (attempt == epoch && running) {
                        bound = null; endpoint = null; permit = null
                        offerChanged(null)
                        stateChanged(false, "고속 연결을 준비하지 못했어요. Wi-Fi와 권한을 확인해 주세요.")
                    }
                }
            } finally { try { host?.close() } catch (_: IOException) { } }
        }
    }
    private fun publishOffer() {
        val target = endpoint ?: return
        if (connected || !running) return
        if (permit?.let { SystemClock.elapsedRealtime() < it.expires } == true) return
        val offer = LanOffer(target.first, target.second, target.third, SecureProtocol.randomBytes(32), version = 3)
        permit = LanTicket(offer, SystemClock.elapsedRealtime() + 60000)
        offerChanged(offer)
    }
    private fun serve(client: SSLSocket, attempt: Int) {
        client.soTimeout = 5000; client.tcpNoDelay = true
        protocolStage = "TLS"
        client.startHandshake()
        val input = DataInputStream(client.inputStream)
        protocolStage = "HELLO"
        val hello = LanProtocol.read(input, setOf(LanProtocol.HELLO))
        require(hello.first.kind == LanProtocol.HELLO)
        protocolStage = "TOKEN"
        val ticket = checkNotNull(permit)
        require(attempt == epoch && ticket.accept(hello.second, SystemClock.elapsedRealtime()))
        permit = null; activeEpoch = attempt
        client.soTimeout = 120000
        write(client, LanProtocol.WELCOME, 0)
        main.post { if (attempt == epoch && socket === client) {
            failPhone(); reverseSocket = client; features = null; connectedAt = SystemClock.elapsedRealtime()
            offerChanged(null); stateChanged(true, "고속 연결됐어요.")
        } }
        protocolStage = "DATA"
        var nextId = 1L
        while (attempt == epoch) {
            val (header, bytes) = LanProtocol.read(input, setOf(LanProtocol.PROBE, LanProtocol.IMAGE, LanProtocol.TEXT, LanProtocol.PING, LanProtocol.PHONE_RECEIPT,
                LanProtocol.FILE, LanProtocol.FILE_PART, LanProtocol.FILE_END))
            if (header.kind == LanProtocol.PING) { write(client, LanProtocol.PONG, 0); continue }
            if (header.kind == LanProtocol.PHONE_RECEIPT) {
                main.post {
                    if (attempt == epoch && reverseSocket === client) {
                        try {
                            val delivered = phoneOutbox.complete(header.id, bytes, SystemClock.elapsedRealtime())
                            val callback = phoneCompletions.removeFirst()
                            watchPhone(client)
                            callback(Result.success(delivered))
                        } catch (_: Exception) { failPhone(); release(client) }
                    }
                }
                continue
            }
            require(header.id == nextId)
            nextId++
            val announced = if (header.kind == LanProtocol.PROBE) LanFeatures.decode(bytes) else null
            if (announced != null) main.post { if (attempt == epoch && reverseSocket === client) features = announced }
            val status = if (header.kind == LanProtocol.PROBE) 0 else if (header.kind in LanProtocol.FILE..LanProtocol.FILE_END) {
                checkNotNull(files).receive(header.kind, bytes)
            } else {
                val done = CountDownLatch(1); var result: Int? = null
                main.post {
                    try { if (attempt == epoch && running) result = payload(header.kind, bytes) }
                    catch (_: Exception) { /* Invalid files fail without a receipt. */ }
                    finally { done.countDown() }
                }
                check(done.await(10, TimeUnit.SECONDS))
                checkNotNull(result)
            }
            require(attempt == epoch)
            write(client, LanProtocol.RECEIPT, header.id, byteArrayOf(status.toByte()) + SecureProtocol.hash(bytes))
            if (files != null && (announced ?: 0) and LanFeatures.ASKS_PHONE != 0) write(client, LanProtocol.PHONE_FEATURES, 0, LanFeatures.PHONE_BODY)
        }
    }
    private fun identity(): Pair<SSLContext, ByteArray> {
        val alias = "ClipboardBridge.LAN.TLS.v2"
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keys.containsAlias(alias)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    // TLS computes its digest before requesting the keystore signature.
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384)
                    .setCertificateSubject(X500Principal("CN=ClipboardBridge LAN"))
                    .setCertificateSerialNumber(BigInteger.ONE)
                    .setCertificateNotBefore(Date(System.currentTimeMillis() - 86400000L))
                    .setCertificateNotAfter(Date(System.currentTimeMillis() + 315360000000L)).build())
                generateKeyPair()
            }
        }
        // Choose only this app's LAN identity, never an unrelated keystore entry.
        val certificate = keys.getCertificateChain(alias).map { it as java.security.cert.X509Certificate }.toTypedArray()
        val key = keys.getKey(alias, null) as java.security.PrivateKey
        val manager = object : X509ExtendedKeyManager() {
            override fun getCertificateChain(name: String?) = if (name == alias) certificate else null
            override fun getPrivateKey(name: String?) = if (name == alias) key else null
            override fun getServerAliases(type: String?, issuers: Array<out java.security.Principal>?) = if (type?.startsWith("EC") == true) arrayOf(alias) else null
            override fun chooseServerAlias(type: String?, issuers: Array<out java.security.Principal>?, socket: java.net.Socket?) = getServerAliases(type, issuers)?.firstOrNull()
            override fun chooseEngineServerAlias(type: String?, issuers: Array<out java.security.Principal>?, engine: SSLEngine?) = getServerAliases(type, issuers)?.firstOrNull()
            override fun getClientAliases(type: String?, issuers: Array<out java.security.Principal>?) = null
            override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out java.security.Principal>?, socket: java.net.Socket?) = null
        }
        val tls = SSLContext.getInstance("TLSv1.3").apply { init(arrayOf<KeyManager>(manager), null, null) }
        return tls to SecureProtocol.hash(keys.getCertificate(alias).encoded)
    }
}
