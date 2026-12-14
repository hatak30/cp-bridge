package dev.hatak.carplayprobe

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Drives the from-scratch CarPlay source engine ([NativeEngine], libcarplay_engine.so) for a Wi-Fi
 * session, as the open-source replacement for the box's Shark libraries. The app's existing Bluetooth
 * iAP2 + Wi-Fi join get the phone onto the car's AP; this then advertises the phone, finds the car, and
 * hands off to the engine, feeding it the [ScreenEncoder] H.264.
 *
 * Triggered by the `engineCp` flag (ProbeService), parallel to the box path. First car-gated bring-up
 * of the engine (ALTERNATIVE_ENGINE.md stages 1-4); the box path stays the default.
 */
object CpEngineSession {
    @Volatile private var handle = 0L
    /** The CarPlay screen size the car reported in GET /info (during connect), or null. */
    @Volatile var carDisplay: Pair<Int, Int>? = null
    @Volatile private var started = false
    private lateinit var log: (String) -> Unit
    // Held so stop() can release them: a dropped session must leave nothing behind, or the car's reconnect
    // meets the old engine ("already running") and the picture never comes back.
    private var advertiser: NsdCarplayAdvertiser? = null
    private var nsd: NsdManager? = null
    private var discovery: NsdManager.DiscoveryListener? = null

    /** Called once the phone is on the car's Wi-Fi (process bound to that network). */
    fun start(ctx: Context, deviceId: String, logFn: (String) -> Unit) {
        if (started) { logFn("cpengine: already running"); return }
        started = true
        log = logFn
        log("cpengine: starting — advertising _carplay-ctrl and browsing for the car")

        // Advertise the phone's _carplay-ctrl so the car connects to our :49431 listener during pairing.
        runCatching { NsdCarplayAdvertiser(ctx, log).also { it.register(49431, deviceId); advertiser = it } }
            .onFailure { log("cpengine: advertise failed: $it") }

        // Browse for the car's _airplay._tcp (port 7000) and connect the engine to the first one found.
        val mgr = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (mgr == null) { log("cpengine: NsdManager unavailable"); return }
        val app = ctx.applicationContext
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) { log("cpengine: browsing $t") }
            override fun onServiceFound(info: NsdServiceInfo) {
                log("cpengine: found '${info.serviceName}' ${info.serviceType}")
                resolve(mgr, info, app, deviceId)
            }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, e: Int) { log("cpengine: browse failed $e") }
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
        }
        nsd = mgr; discovery = listener
        runCatching { mgr.discoverServices("_airplay._tcp", NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { log("cpengine: discoverServices threw $it") }
    }

    @Volatile private var resolving = false
    private fun resolve(mgr: NsdManager, info: NsdServiceInfo, ctx: Context, deviceId: String) {
        if (handle != 0L || resolving) return      // one car, one resolve (NsdManager dislikes concurrent)
        resolving = true
        val l = object : NsdManager.ResolveListener {
            override fun onResolveFailed(i: NsdServiceInfo, e: Int) { resolving = false; log("cpengine: resolve failed $e") }
            override fun onServiceResolved(r: NsdServiceInfo) {
                resolving = false
                @Suppress("DEPRECATION")
                val host = r.host?.hostAddress ?: return
                if (handle != 0L) return
                log("cpengine: car resolved -> $host:${r.port}")
                connect(ctx, deviceId, host)
            }
        }
        runCatching { mgr.resolveService(info, l) }.onFailure { resolving = false; log("cpengine: resolveService threw $it") }
    }

    /** Desk test: connect straight to a known host[:port] (e.g. the Mac fake car), skipping discovery. */
    fun connectDirect(ctx: Context, deviceId: String, hostPort: String, logFn: (String) -> Unit) {
        log = logFn
        val host = hostPort.substringBefore(':')
        val port = hostPort.substringAfter(':', "7000").toIntOrNull() ?: 7000
        log("cpengine: direct connect to $host:$port (desk test)")
        connect(ctx.applicationContext, deviceId, host, port)
    }

    private fun connect(ctx: Context, deviceId: String, host: String, port: Int = 7000) {
        handle = runCatching { NativeEngine.create(deviceId, "iPhone9,4") }.getOrDefault(0L)
        if (handle == 0L) { log("cpengine: engine create failed"); return }
        carDisplay = null
        ScreenEncoder.appContext = ctx
        appCtx = ctx.applicationContext
        thread(name = "cpengine-connect") {
            val rc = runCatching { NativeEngine.connect(handle, host, port) }.getOrDefault(-99)
            log("cpengine: connect($host:7000) rc=$rc")
            if (rc == 0) {
                // Session is up through RECORD; route video, audio and the car mic to the engine, then
                // start the encoder (which also starts the content + audio per ContentMode), at the size the car
                // reported: the i8 says 1280x480; iDrive 6 without full-screen coding gives CarPlay only part
                // of its screen (G31 user report 2026-10-29) and a fixed 1280x480 picture would be squeezed.
                ScreenEncoder.engineHandle = handle
                AudioCapture.engineHandle = handle
                val (w, h) = encodeSize(carDisplay)
                log("cpengine: car screen ${carDisplay?.let { "${it.first}x${it.second}" } ?: "not reported"} -> encoding ${w}x$h")
                ScreenEncoder.width = w; ScreenEncoder.height = h
                runCatching { ScreenEncoder.start(w, h) }.onFailure { log("cpengine: encoder start failed $it") }
                // Connected + streaming now: keep the screen on so Android honours the Wi-Fi low-latency lock
                // for the drive. Released when the session ends (pauseSession/stopServer -> holdWifiAwake(false)).
                runCatching { ProbeService.instance?.keepScreenOn(true) }
                log("cpengine: session up — streaming screen, audio + touch routed to the engine")
            }
        }
    }

    /**
     * The encoder size for the car's reported screen, even; else the i8's. A screen bigger than 1920x1080 (the
     * largest Android Auto renders) is scaled down to fit it with its shape kept; the car scales it back up.
     */
    internal fun encodeSize(d: Pair<Int, Int>?): Pair<Int, Int> {
        val (w0, h0) = d ?: return 1280 to 480
        if (w0 !in 320..4096 || h0 !in 240..2160) return 1280 to 480
        val k = minOf(1.0, 1920.0 / w0, 1080.0 / h0)
        return ((w0 * k).toInt() and 1.inv()) to ((h0 * k).toInt() and 1.inv())
    }

    // ---- iAP2 over the Wi-Fi session -------------------------------------------------------------
    // After RECORD the BMW moves iAP2 onto the session: it sends the detect, then (once echoed) a link SYN,
    // and expects the full device side — SYN+ACK, IDPS, identification, auth — exactly as the box does over
    // Wi-Fi (box real-car log 2026-10-16 14:28:35: "WIFI-iAP2 iAP2 link: established (answered car SYN)"),
    // and the box session then ran 15 minutes. Without it the car drops the session 10 s after it starts
    // (car test 2026-10-17 21:14: five drops at 10.0-10.4 s). The fake car never pushes that SYN, which is why
    // a box capture taken against it showed only the 6-byte echo and misled 8166ff2 into removing this.
    // The box's iAP2-over-Wi-Fi engine and settings; replies go out through NativeEngine.sendIap on the
    // engine's control link. The native engine already echoes the detect, so this one does not again.
    private val iapExec = Executors.newSingleThreadExecutor { r -> Thread(r, "cpengine-iap2") }
    private val iapDetector = Iap2Stream()
    @Volatile private var iap2: Iap2LinkEngine? = null
    @Volatile private var appCtx: Context? = null
    @Volatile private var carFeatures: CarFeatures? = null

    /** Called by NativeEngine.onCommand with one iAPSendMessage payload the car sent on the session. */
    fun onCarIap(data: ByteArray) {
        val h = handle
        if (h == 0L) return
        iapExec.execute {
            try {
                if (iapDetector.countDetects(data, data.size) > 0) {
                    // A detect starts (or restarts) the link on this transport: fresh engine.
                    iap2?.stop()
                    carFeatures?.stop()
                    val features = appCtx?.let { c -> CarFeatures(c, send = { b -> iapExec.execute { iap2?.sendUpdate(b) } }, log = log) }
                    carFeatures = features
                    iap2 = Iap2LinkEngine(
                        mode = Iap2LinkEngine.Mode.DRIVE,
                        send = { d, _ -> NativeEngine.sendIap(h, d) },
                        log = { log("WIFI-iAP2 $it") },
                        logLines = { it.forEach { l -> log("WIFI-iAP2 $l") } },
                        onWifiConfig = null,
                        synAckHandshake = true,
                        requestWifiAfterAuth = false,
                        onNowPlaying = { req -> onCarNowPlaying(req) },
                        onReady = { iapExec.execute { features?.onAuthenticated(iap2?.carAccepts ?: emptySet()) } },
                        onCarMessage = { msg -> features?.onCarMessage(msg) },
                    )
                    log("cpengine: iAP2 detect over the session — echoed; driving the Wi-Fi iAP2 link like the box")
                }
                iap2?.onReceived(data, data.size)
            } catch (t: Throwable) { log("cpengine: iap2 handling failed: $t") }
        }
    }

    /** The car started (or, null, stopped) now-playing updates: feed it the phone's track info. */
    private fun onCarNowPlaying(req: Iap2Control.NowPlayingRequest?) {
        val c = appCtx
        if (req == null || c == null) { NowPlaying.stop(); return }
        var wasPlaying = false
        NowPlaying.start(c) { t ->
            // Only a change to playing (not every update while playing) asks the car for main audio back.
            val playing = t?.status == Iap2Control.NP_PLAYING
            if (playing && !wasPlaying) CarTouch.onPhonePlaying()
            wasPlaying = playing
            val body = Iap2Control.nowPlayingUpdate(req, t)
            iapExec.execute { iap2?.sendNowPlaying(body) }
        }
    }

    /** Tear the session down completely (engine, Bonjour advert, browse) so the next start() is clean. */
    fun stop() {
        val wasRunning = started
        val h = handle; handle = 0L; ScreenEncoder.engineHandle = 0L; AudioCapture.engineHandle = 0L
        // First make every engine call return (sends blocked on a dying link, the iAP2 link's own sends), so the
        // iAP2 stop below doesn't wait on them; destroy then frees it once no thread is inside.
        if (h != 0L) runCatching { NativeEngine.shutdown(h) }
        started = false; resolving = false
        discovery?.let { l -> nsd?.let { m -> runCatching { m.stopServiceDiscovery(l) } } }
        discovery = null; nsd = null
        advertiser?.let { runCatching { it.unregister() } }; advertiser = null
        iap2?.stop(); iap2 = null
        NowPlaying.stop()
        carFeatures?.stop(); carFeatures = null
        if (h != 0L) runCatching { NativeEngine.destroy(h) }
        if (wasRunning && ::log.isInitialized) log("cpengine: stopped (engine destroyed, advert + browse released)")
    }
}
