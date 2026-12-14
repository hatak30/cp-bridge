package dev.hatak.carplayprobe

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.util.UUID

@SuppressLint("MissingPermission")
class ProbeService : Service() {

    companion object {
        /** True once CarPlay was (re)registered during a Bluetooth start-up = near the front of the phone's
         *  SDP list, inside the first 15 entries the BMW reads at pairing. False = registered late (likely
         *  invisible to the car on phones with many Bluetooth services); the UI asks for a Bluetooth off/on. */
        @Volatile var carplayRegisteredEarly = false
            private set
        const val ACTION_START_SERVER = "dev.hatak.carplayprobe.START_SERVER"
        const val ACTION_STOP = "dev.hatak.carplayprobe.STOP"
        const val ACTION_CONNECT_CLIENT = "dev.hatak.carplayprobe.CONNECT_CLIENT"
        const val ACTION_WIFI_TEST = "dev.hatak.carplayprobe.WIFI_TEST"
        // Mirror mode: MainActivity hands over the screen-capture consent result.
        const val ACTION_SET_PROJECTION = "dev.hatak.carplayprobe.SET_PROJECTION"
        // Auto-start (CompanionDeviceManager woke us because the car connected): open the app on the
        // auto-start path. Started as a foreground service, so it may launch the activity from background.
        const val ACTION_AUTO_START = "dev.hatak.carplayprobe.AUTO_START"
        const val EXTRA_PROJ_CODE = "proj_code"
        const val EXTRA_PROJ_DATA = "proj_data"
        const val EXTRA_WIFI_SSID = "wifi_ssid"
        const val EXTRA_WIFI_PASS = "wifi_pass"
        const val EXTRA_UUID = "uuid"
        const val EXTRA_NAME = "name"
        const val EXTRA_INSECURE = "insecure"
        const val EXTRA_REPLY_DETECT = "reply_detect"
        const val EXTRA_REPLY_LINK = "reply_link"
        const val EXTRA_DRIVE = "drive"
        const val EXTRA_SYNACK = "synack"
        private const val MAX_DETECT_REPLIES = 30
        const val EXTRA_ADDRESS = "address"
        private const val CHANNEL_ID = "probe"
        private const val NOTIFICATION_ID = 1

        // The running foreground-service instance (set in onCreate, cleared in onDestroy) so a session
        // ending can pause it in-process. See pauseSession / CarTouch.onSessionEnded.
        @Volatile var instance: ProbeService? = null

        private val MAC_RE = Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}")
        private fun validMac(s: String?): String? = s?.uppercase()?.takeIf {
            it.matches(MAC_RE) && it != "02:00:00:00:00:00" && it != "00:00:00:00:00:00"
        }

        // Last resort for phones that hide the BT MAC from apps entirely (no Settings key, no
        // root): a per-device override, keyed at runtime by Build. The MAC is read once from the
        // phone's Settings > About phone > Status > Bluetooth address. Add a device = one entry.
        //   Honor Magic V2 (model VER-N49, device HNVER) = 94:32:C1:5E:DD:07
        fun overrideBtMac(): String? = when {
            Build.DEVICE.equals("HNVER", true) ||
                Build.MODEL.replace('_', '-').equals("VER-N49", true) -> "94:32:C1:5E:DD:07"
            // Samsung Galaxy S20 FE (SM-G780G, device r8q): Android 13 hides Settings "bluetooth_address" from apps too
            Build.DEVICE.equals("r8q", true) || Build.MODEL.equals("SM-G780G", true) -> "F8:8F:07:45:52:34"
            else -> null
        }

        private fun wlanMac(): String? = try {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .firstOrNull { it.name == "wlan0" }?.hardwareAddress
                ?.joinToString(":") { "%02X".format(it) }?.let { validMac(it) }
        } catch (_: Exception) { null }

        // The phone's own BT MAC via Settings.Secure/Global "bluetooth_address" — the only sources
        // that reliably return the REAL MAC or nothing (Samsung has it; Honor doesn't). We do NOT
        // use BluetoothAdapter.getAddress()/reflection: on redacting OEMs it returns a wrong but
        // valid-looking MAC, which would silently bypass the per-device override. Returns null when
        // the device hides it (then overrideBtMac is used).
        private fun btMac(ctx: Context): String? {
            try { validMac(android.provider.Settings.Secure.getString(ctx.contentResolver, "bluetooth_address"))?.let { return it } } catch (_: Exception) {}
            try { validMac(android.provider.Settings.Global.getString(ctx.contentResolver, "bluetooth_address"))?.let { return it } } catch (_: Exception) {}
            return null
        }

        // Phones that hide their BT MAC (Honor, ...): the user types it once (main screen), stored here.
        private const val PREFS_BT = "bt_identity"
        private const val KEY_MANUAL_MAC = "manual_bt_mac"

        /** Accepts "94:32:c1:5e:dd:07", "94-32-C1-5E-DD-07", "9432C15EDD07" (spaces ignored). */
        fun normalizeMac(input: String): String? {
            val hex = input.uppercase().filter { it.isLetterOrDigit() }
            if (hex.length != 12 || hex.any { it !in "0123456789ABCDEF" }) return null
            return validMac(hex.chunked(2).joinToString(":"))
        }

        fun manualBtMac(ctx: Context): String? =
            validMac(ctx.getSharedPreferences(PREFS_BT, Context.MODE_PRIVATE).getString(KEY_MANUAL_MAC, null))

        /** Saves (or with null, forgets) the user-entered address. Returns false if it isn't a valid MAC. */
        fun saveManualBtMac(ctx: Context, input: String?): Boolean {
            val mac = input?.let { normalizeMac(it) ?: return false }
            ctx.getSharedPreferences(PREFS_BT, Context.MODE_PRIVATE).edit().putString(KEY_MANUAL_MAC, mac).apply()
            LogBus.log("bt: phone Bluetooth address ${if (mac == null) "cleared" else "set by user to $mac"}")
            return true
        }

        /** "Enter the address myself" checkbox: the user's address wins even over a detected one. */
        fun useManualBtMac(ctx: Context): Boolean =
            ctx.getSharedPreferences(PREFS_BT, Context.MODE_PRIVATE).getBoolean(KEY_USE_MANUAL, false)
        fun setUseManualBtMac(ctx: Context, on: Boolean) {
            ctx.getSharedPreferences(PREFS_BT, Context.MODE_PRIVATE).edit().putBoolean(KEY_USE_MANUAL, on).apply()
        }
        private const val KEY_USE_MANUAL = "use_manual_bt_mac"

        /** The phone's own Bluetooth address as Android reports it, or null when the phone hides it. */
        fun detectedBtMac(ctx: Context): String? = btMac(ctx)

        // Shared resolver so the AirPlay receiver (deviceID), the Bonjour `id`, and the UI all show
        // the SAME value: the user's address if they chose to override, else the detected BT MAC,
        // else the user's address (phones that hide it), else per-device override, else wlan0, else default.
        fun resolveDeviceId(ctx: Context): String {
            val manual = manualBtMac(ctx)
            if (manual != null && useManualBtMac(ctx)) return manual
            return btMac(ctx) ?: manual ?: overrideBtMac() ?: wlanMac() ?: "F8:8F:07:45:52:34"
        }

        fun describe(device: BluetoothDevice?): String {
            if (device == null) return "<null device>"
            val name = try {
                device.name
            } catch (e: SecurityException) {
                null
            }
            return "${name ?: "<no name>"} [${device.address}]"
        }
    }

    private val adapter: BluetoothAdapter? by lazy {
        getSystemService(BluetoothManager::class.java)?.adapter
    }

    @Volatile
    private var serverRunning = false

    // Drive mode: answer the car's SYN with a single 0xC0 SYN+ACK (cold-car handshake) vs
    // our 0x80 SYN + separate bare ACK (the split that works on a clean/warm connect).
    @Volatile
    private var synAckHandshake = true

    @Volatile
    private var serverSocket: BluetoothServerSocket? = null

    @Volatile
    private var serverClient: BluetoothSocket? = null

    @Volatile
    private var clientSocket: BluetoothSocket? = null

    private val clientLock = Any()

    private var serverThread: Thread? = null
    private var receiverRegistered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            when (intent.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    val transport = transportOf(intent)
                    LogBus.log("ACL connected: ${describe(device)} transport=${transportName(transport)}")
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    val transport = transportOf(intent)
                    LogBus.log("ACL disconnected: ${describe(device)} transport=${transportName(transport)}")
                }
                BluetoothDevice.ACTION_ACL_DISCONNECT_REQUESTED ->
                    LogBus.log("ACL disconnect requested: ${describe(device)}")
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
                    val prev = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1)
                    LogBus.log("Bond state: ${describe(device)} ${bondName(prev)} -> ${bondName(state)}")
                }
                BluetoothDevice.ACTION_PAIRING_REQUEST -> {
                    val variant = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1)
                    val key = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_KEY, -1)
                    LogBus.log("Pairing request: ${describe(device)} variant=$variant key=$key")
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        LogBus.init(this)
        AppRestart.appContext = applicationContext
        instance = this
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECT_REQUESTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_PAIRING_REQUEST)
        }
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        receiverRegistered = true
        LogBus.log("Service started, watching ACL/bond events")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_SERVER -> {
                val uuid = parseUuid(intent.getStringExtra(EXTRA_UUID)) ?: return START_NOT_STICKY
                val name = intent.getStringExtra(EXTRA_NAME) ?: "Wireless iAP"
                synAckHandshake = intent.getBooleanExtra(EXTRA_SYNACK, true)
                startServer(uuid, name, intent.getBooleanExtra(EXTRA_INSECURE, false), intent.getBooleanExtra(EXTRA_REPLY_DETECT, false), intent.getBooleanExtra(EXTRA_REPLY_LINK, false), intent.getBooleanExtra(EXTRA_DRIVE, false))
            }
            ACTION_CONNECT_CLIENT -> {
                val uuid = parseUuid(intent.getStringExtra(EXTRA_UUID)) ?: return START_NOT_STICKY
                val address = intent.getStringExtra(EXTRA_ADDRESS) ?: return START_NOT_STICKY
                connectClient(address, uuid, intent.getBooleanExtra(EXTRA_INSECURE, false), intent.getBooleanExtra(EXTRA_REPLY_DETECT, false), intent.getBooleanExtra(EXTRA_REPLY_LINK, false), intent.getBooleanExtra(EXTRA_DRIVE, false))
            }
            ACTION_SET_PROJECTION -> {
                val code = intent.getIntExtra(EXTRA_PROJ_CODE, 0)
                val data: Intent? = if (android.os.Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableExtra(EXTRA_PROJ_DATA, Intent::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_PROJ_DATA)
                if (data != null) {
                    try {
                        // Android 14+: the service must be a mediaProjection FGS (started after the
                        // consent) before getMediaProjection().
                        startForeground(NOTIFICATION_ID, buildNotification(),
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                        val mpm = getSystemService(android.media.projection.MediaProjectionManager::class.java)
                        val mp = mpm.getMediaProjection(code, data)
                        if (mp != null) MirrorSource.setProjection(mp) else LogBus.log("mirror: getMediaProjection returned null")
                    } catch (e: Throwable) {
                        LogBus.error("mirror: screen-capture setup failed", e)
                    }
                }
            }
            ACTION_WIFI_TEST -> {
                // Desk diagnostic: does WifiNetworkSpecifier surface its approval dialog?
                val ssid = intent.getStringExtra(EXTRA_WIFI_SSID) ?: "test"
                val pass = intent.getStringExtra(EXTRA_WIFI_PASS) ?: "00000000"
                LogBus.log("=== wifi-test: requesting join to '$ssid' ===")
                wifiJoin?.release()
                wifiJoin = WifiJoin(this) { LogBus.log(it) }.also {
                    it.join(ssid, pass) { LogBus.log("wifi-test: onJoined fired") }
                }
            }
            ACTION_AUTO_START -> {
                // We're a foreground service now (onCreate called startForeground), so we may launch the
                // activity from the background. MainActivity's EXTRA_AUTO_START path then presses Start
                // without the Bluetooth toggle (the no-toggle attempt; the manual button stays as fallback).
                LogBus.log("autostart: opening the app to start a session")
                runCatching {
                    startActivity(Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        .putExtra(AppRestart.EXTRA_AUTO_START, true))
                }.onFailure { LogBus.error("autostart: couldn't open the app", it) }
            }
            ACTION_STOP -> {
                LogBus.log("Stop requested")
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopServer()
        synchronized(clientLock) {
            closeQuietly(clientSocket)
            clientSocket = null
        }
        if (receiverRegistered) {
            unregisterReceiver(receiver)
            receiverRegistered = false
        }
        if (instance === this) instance = null
        LogBus.log("Service stopped")
        super.onDestroy()
    }

    @Volatile private var wifiJoin: WifiJoin? = null
    /** Clear a previous attempt's state (engine session, Wi-Fi request + process network bind). */
    private fun resetPhase4State() {
        if (wifiJoin != null) LogBus.log("Phase 4: resetting stale state from a previous attempt (wifi)")
        // Drop the previous session's engine before a new attempt. Without this the car's reconnect after a
        // dropped session hit "cpengine: already running" and never got the picture back.
        CpEngineSession.stop()
        wifiJoin?.release(); wifiJoin = null  // release() also does bindProcessToNetwork(null)
    }

    /**
     * End of a drive (the car went away): stop all processing and release the CPU + Wi-Fi locks so the phone
     * draws essentially nothing, but keep the foreground service and the Bluetooth listener up (serverRunning
     * stays true, so serverLoop keeps accepting) — the next drive then resumes in-process, no process restart.
     * Our own engine tears down cleanly, so unlike the old box library a finished session needs no fresh
     * process. Screen capture is released (one MediaProjection consent per session anyway), so a Mirror-mode
     * resume re-asks for it; Android Auto has no projection and resumes with no prompt.
     */
    fun pauseSession() {
        LogBus.log("session: car gone — pausing (locks released; Bluetooth listener stays up for the next drive)")
        runCatching { AndroidAutoHU.stop() }         // was leaking past the session, forwarding AA media to a dead engine
        runCatching { CpEngineSession.stop() }
        runCatching { ScreenEncoder.stop() }
        runCatching { AudioCapture.stop() }
        runCatching { MirrorSource.release() }
        runCatching { PhoneVolume.restore(this) }
        holdWifiAwake(false)                        // release the partial wake lock + the Wi-Fi lock
        wifiJoin?.release(); wifiJoin = null         // drop the car-AP network binding
        // Drop the accepted Bluetooth link so the car reconnects and serverLoop builds a fresh full session
        // (engine + head unit + encoder) — like the old process restart did, but in-process. The listening
        // socket (serverSocket) is untouched, so CarPlay keeps its place in the car's SDP list.
        closeQuietly(serverClient); serverClient = null
        if (serverRunning) CarStatus.set("Drive ended — waiting for the car")
        // Re-assert the foreground service as connectedDevice only (we released the mediaProjection).
        runCatching { startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) }
    }

    // Keep the Wi-Fi radio out of power-save while connected to the car: CarPlay music is realtime UDP
    // (no retransmits seen), and power-save batching/loss gave choppy audio every 5-10 s (car test 141507:
    // the phone sent perfectly evenly). Only WIFI_MODE_FULL_LOW_LATENCY has a real effect on API 29+;
    // the old WIFI_MODE_FULL_HIGH_PERF is deprecated (a no-op since API 29), so we no longer take it.
    private var wifiLocks: List<android.net.wifi.WifiManager.WifiLock> = emptyList()
    @Suppress("DEPRECATION")
    // Plus a partial wake lock: with the screen off on a long drive the CPU must not suspend the encoder,
    // the head unit's threads or the iAP2 timers.
    private var cpuLock: android.os.PowerManager.WakeLock? = null
    // Plus a screen wake lock, held ONLY while the car session is actually up and streaming (see
    // [keepScreenOn], called from CpEngineSession once the engine reports the session up). Android only
    // honours WIFI_MODE_FULL_LOW_LATENCY while the screen is on, so with the screen off on a pocketed phone
    // the radio drops to power-save; on a marginal car link (seen falling to -85 dBm) that stalls the
    // audio/video on the car and then drops the Wi-Fi (Honor, session-20261028-184904: clean for 4.5 min,
    // then signal collapsed and the car went silent + froze before disconnecting). Keeping the screen dimly
    // on holds the radio out of power-save for the drive. It is NOT taken while merely connecting (BT accept
    // / Wi-Fi join before the session comes up), nor between drives with the service idle — only connected +
    // streaming. Costs battery, so it must never linger: released on every teardown via holdWifiAwake(false).
    @Suppress("DEPRECATION")
    private var screenLock: android.os.PowerManager.WakeLock? = null
    // Keep the CPU awake so a background reconnect/handshake isn't suspended (Honor/MagicOS freezes
    // background threads). Idempotent; released by holdWifiAwake(false). Taken at BT accept, before the
    // Wi-Fi join, so the whole handshake is protected.
    private fun acquireCpuLock() {
        if (cpuLock != null) return
        cpuLock = runCatching {
            (getSystemService(android.os.PowerManager::class.java))
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "carplay:session")
                .apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
    }
    @Suppress("DEPRECATION")
    private fun acquireScreenLock() {
        if (screenLock != null) return
        screenLock = runCatching {
            (getSystemService(android.os.PowerManager::class.java))
                .newWakeLock(
                    android.os.PowerManager.SCREEN_DIM_WAKE_LOCK or android.os.PowerManager.ON_AFTER_RELEASE,
                    "carplay:screen",
                ).apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
    }
    private fun releaseScreenLock() {
        screenLock?.let { runCatching { if (it.isHeld) it.release() } }; screenLock = null
    }
    /**
     * Keep the screen on while — and only while — the car session is actually streaming. Called with true
     * from CpEngineSession the moment the engine reports the session up, and with false when it tears down.
     * Gating it on the live session (not on BT accept / Wi-Fi join / an idle service) is why the screen never
     * stays on when we aren't connected to the car. holdWifiAwake(false) releases it too, as a safety net on
     * every teardown path.
     */
    fun keepScreenOn(on: Boolean) {
        if (on) acquireScreenLock() else releaseScreenLock()
    }
    private fun holdWifiAwake(on: Boolean) {
        if (!on) {
            wifiStatsThread?.interrupt(); wifiStatsThread = null
            wifiLocks.forEach { runCatching { if (it.isHeld) it.release() } }; wifiLocks = emptyList()
            cpuLock?.let { runCatching { if (it.isHeld) it.release() } }; cpuLock = null
            releaseScreenLock()
            return
        }
        acquireCpuLock()
        if (wifiLocks.isNotEmpty()) return
        val wm = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java) ?: return
        wifiLocks = listOf(android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY)
            .mapNotNull { mode -> runCatching { wm.createWifiLock(mode, "carplay-$mode").apply { setReferenceCounted(false); acquire() } }.getOrNull() }
        LogBus.log("wifi: holding ${wifiLocks.size} Wi-Fi low-latency lock while connected to the car")
        if (BuildConfig.DEBUG) startWifiStats(wm)
    }

    // Screen-lag diagnostics (debug builds): once a second, the car Wi-Fi link and whether Android can keep
    // its radio in low-latency mode. Car tests showed the lag comes and goes with the link's round-trip time
    // (~10 ms vs 100-200 ms with touch reports bunched ~300 ms apart): typical of Wi-Fi power saving, which
    // the low-latency lock only prevents while the app is in front with the screen on.
    @Volatile private var wifiStatsThread: Thread? = null
    private fun startWifiStats(wm: android.net.wifi.WifiManager) {
        if (wifiStatsThread != null) return
        val pm = getSystemService(android.os.PowerManager::class.java)
        wifiStatsThread = Thread({
            try {
                while (true) {
                    Thread.sleep(1000)
                    val i = CarWifiStats.info
                    val screenOn = pm?.isInteractive == true
                    val front = MainActivity.visible
                    val band = when (i?.frequency ?: 0) { in 2400..2500 -> "2.4 GHz"; in 4900..5900 -> "5 GHz"; in 5925..7125 -> "6 GHz"; else -> "?" }
                    LogBus.log("wifi lag: " + (if (i == null) "no link info" else
                        "rssi ${i.rssi} dBm, ${i.frequency} MHz ($band), link ${i.linkSpeed} Mbit/s (tx ${i.txLinkSpeedMbps} / rx ${i.rxLinkSpeedMbps})") +
                        ", screen ${if (screenOn) "on" else "off"}, app ${if (front) "in front" else "in background"}, low-latency lock " +
                        if (screenOn && front) "can be in effect" else "inactive (needs screen on + app in front)")
                }
            } catch (_: InterruptedException) {}
        }, "wifi-stats").apply { isDaemon = true; start() }
    }

    // DIAGNOSIS ONLY, rooted test phone: record the car session's Wi-Fi traffic (car <-> phone: CarPlay
    // control, timing, audio) to /data/local/tmp/car-<time>.pcap with phone-carplay/pcapcap (pushed there
    // by hand). Does nothing without root or without the tool, so the root-free app is unaffected.
    private fun startDiagCapture() {
        if (!BuildConfig.DEBUG) return   // never invoke su in release — it pops the root prompt on rooted phones
        Thread({
            try {
                val tool = "/data/local/tmp/pcapcap"
                val out = "/data/local/tmp/car-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date()) + ".pcap"
                val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "[ -x $tool ] && exec $tool wlan0 $out 1200"))
                if (!p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
                    LogBus.log("diag: capturing car Wi-Fi traffic (root) -> $out (20 min)")
                }
            } catch (_: Throwable) { /* no root: nothing to do */ }
        }, "diag-capture").start()
    }

    // Fully root-free Phase-4 bring-up: join the car's AP via WifiNetworkSpecifier, then (once
    // joined + process bound to that network) start the in-app receiver + NsdManager. No su.
    private fun launchWirelessBringupRootfree(ssid: String, pass: String) {
        if (wifiJoin != null) { LogBus.log("wifi: bringup already running"); return }
        LogBus.log("Phase 4 (root-free): joining car AP '$ssid' via WifiNetworkSpecifier …")
        LogBus.log(">>> ACTION: a 'Connect to $ssid?' dialog will pop up on the PHONE — TAP CONNECT NOW (car waits ~25s) <<<")
        // Shown in the app's status bar (above Start), not as a Toast: a Toast covered the system's
        // Wi-Fi "Connect" dialog it was pointing at.
        CarStatus.set("Tap CONNECT on the Wi-Fi pop-up to join \"$ssid\"")
        startDiagCapture()
        wifiJoin = WifiJoin(this, onUnavailable = ::onCarWifiUnavailable, onLost = ::onCarWifiLost) { LogBus.log(it) }.also {
            it.join(ssid, pass) { _ ->
                // Bound to the car AP network now: keep the radio out of power save and the CPU awake for the
                // drive (since the engine switch nothing took these: the box receiver's start did), then
                // drive the session with our engine.
                holdWifiAwake(true)
                CpEngineSession.start(this, receiverDeviceId()) { LogBus.log(it) }
            }
        }
    }

    // Join refused / timed out: drop the request so the car's next attempt (over Bluetooth) can join again —
    // before, the leftover request blocked every later join ("bringup already running").
    private fun onCarWifiUnavailable() {
        wifiJoin?.release(); wifiJoin = null
        CarStatus.set("Couldn't join the car's Wi-Fi — waiting for the car to try again")
    }
    // Car network lost mid-drive: the engine notices its control link die and ends the session itself
    // (CarTouch.onSessionEnded -> clean app restart), so nothing to do here.
    private fun onCarWifiLost() {}

    /** The phone's wlan0 MAC (TXT `id`), or null if not readable (apps can't read it on P+). */

    // The phone's real Bluetooth MAC — the identity the car bonded with over iAP2. CarPlay's
    // device deviceID == this MAC, and the car looks for a Bonjour receiver whose `id` matches
    // the iAP2-authenticated device (libAppStub: "iAP2 deviceID equal deviceID, then update
    // bonjour services"). BluetoothAdapter.getAddress() is redacted for apps, so read the
    // system Secure setting (works unprivileged on this Samsung). Returns uppercase AA:BB:...
    // Our device identity for the AirPlay receiver (deviceID) and the Bonjour `id`: the real local
    // BT MAC where readable (dynamic), else the per-device override, else wlan0, else a safe default.
    private fun receiverDeviceId(): String = resolveDeviceId(this)

    private fun parseUuid(value: String?): UUID? = try {
        UUID.fromString(value?.trim())
    } catch (e: Exception) {
        LogBus.error("Invalid UUID '$value'", e)
        null
    }

    private fun startServer(uuid: UUID, name: String, insecure: Boolean, reply: Boolean, replyLink: Boolean, drive: Boolean) {
        if (serverRunning) {
            LogBus.log("Server already running")
            return
        }
        val bt = adapter
        if (bt == null) {
            LogBus.log("No Bluetooth adapter")
            return
        }
        serverRunning = true
        CarStatus.serverRunning = true
        CarStatus.set("Waiting for the car (Bluetooth)…")
        serverThread = Thread({ serverLoop(bt, uuid, name, insecure, reply, replyLink, drive) }, "rfcomm-server").also { it.start() }
    }

    private fun serverLoop(bt: BluetoothAdapter, uuid: UUID, name: String, insecure: Boolean, reply: Boolean, replyLink: Boolean, drive: Boolean) {
        var ss: BluetoothServerSocket? = null
        var waitingForBt = false
        while (serverRunning) {
            try {
                val listening = ss ?: run {
                    val created = if (insecure) {
                        bt.listenUsingInsecureRfcommWithServiceRecord(name, uuid)
                    } else {
                        bt.listenUsingRfcommWithServiceRecord(name, uuid)
                    }
                    serverSocket = created
                    ss = created
                    if (!serverRunning) closeQuietly(created)
                    // Early = registered while Bluetooth was still starting up: either we waited for it, or
                    // the stack was already up in its low-energy phase (Start pressed with Bluetooth "off").
                    carplayRegisteredEarly = waitingForBt || bt.state != BluetoothAdapter.STATE_ON
                    if (waitingForBt) { waitingForBt = false; LogBus.log("CarPlay re-registered after Bluetooth restart (state=${bt.state})") }
                    LogBus.log("Listening: name='$name' uuid=$uuid insecure=$insecure replyDetect=$reply replyLink=$replyLink drive=$drive synAck=$synAckHandshake")
                    created
                }
                LogBus.log("Waiting for accept")
                val socket = listening.accept()
                serverClient = socket
                acquireCpuLock()   // CPU awake through the BT handshake + Wi-Fi join, so a background reconnect isn't frozen
                LogBus.log("Accepted from ${describe(socket.remoteDevice)} type=${socket.connectionType} maxRx=${socket.maxReceivePacketSize}")
                CarStatus.set("Car connected over Bluetooth — pairing…")
                // Reset stale Phase-4 state from a previous attempt so this connection starts
                // clean (a leftover wifiJoin would block the new join + keep the process bound
                // to a dead car AP). Done on accept, not disconnect, so a real wireless handoff
                // that drops BT wouldn't tear down a working receiver.
                resetPhase4State()
                readLoop(socket, "server", reply, replyLink, drive)
                serverClient = null
                // Handshake never reached Wi-Fi (failed/abandoned): drop the CPU lock so we idle at accept.
                // A live session keeps it (wifiJoin != null after the BT->Wi-Fi handoff).
                if (wifiJoin == null) holdWifiAwake(false)
            } catch (e: Exception) {
                closeQuietly(ss)
                ss = null
                serverSocket = null
                if (serverRunning) {
                    // The car reads only the FIRST 15 entries of the phone's SDP service list (car HCI log
                    // 2026-10-13: ServiceSearch MaxServiceRecordCount=15) and the order is registration
                    // order since Bluetooth last turned on. After Bluetooth restarts, re-register the
                    // moment it's back, ahead of other apps (Google Nearby, vendor services), so the
                    // CarPlay entry lands right after the system's own profiles.
                    // Keep retrying every few ms WHILE Bluetooth starts up (not just once it reports ON):
                    // the system registers its profiles one by one during start-up, and an early
                    // success can land ours before the last of them (contacts/messages).
                    if (!bt.isEnabled) {
                        if (!waitingForBt) LogBus.log("Bluetooth is off — retrying CarPlay registration continuously while it starts up")
                        waitingForBt = true
                        // Fast retries only while it's starting up (to land early in the SDP list); while it
                        // stays off, don't spin 200x/s.
                        val st = bt.state
                        val starting = st == BluetoothAdapter.STATE_TURNING_ON || st == 14 || st == 15   // hidden BLE_TURNING_ON / BLE_ON
                        try { Thread.sleep(if (starting) 5 else 300) } catch (_: InterruptedException) {}
                        continue
                    }
                    LogBus.error("Server error, recreating server socket in 1s", e)
                    try {
                        Thread.sleep(1000)
                    } catch (_: InterruptedException) {
                    }
                }
            }
        }
        closeQuietly(ss)
        serverSocket = null
        LogBus.log("Server loop ended")
    }

    private fun stopServer() {
        CarStatus.serverRunning = false
        CarStatus.set("Stopped")
        if (!serverRunning) return
        carplayRegisteredEarly = false
        serverRunning = false
        runCatching { AndroidAutoHU.stop() }   // our Android Auto head unit (only process death used to end it)
        // And the encoder with its Android Auto view: kept alive, the next session reused that view with no head
        // unit behind it and the car showed "Waiting for Android Auto…" after every Stop/Start (Honor 2026-11-19).
        runCatching { ScreenEncoder.stop() }
        CpEngineSession.stop()   // Stop ends the CarPlay session too
        wifiJoin?.release(); wifiJoin = null
        holdWifiAwake(false)
        closeQuietly(serverSocket)
        closeQuietly(serverClient)
        serverSocket = null
        serverClient = null
        serverThread?.interrupt()
        serverThread = null
    }

    private fun connectClient(address: String, uuid: UUID, insecure: Boolean, reply: Boolean, replyLink: Boolean, drive: Boolean) {
        val bt = adapter
        if (bt == null) {
            LogBus.log("No Bluetooth adapter")
            return
        }
        synchronized(clientLock) {
            clientSocket?.let {
                LogBus.log("Client already active, closing previous socket")
                closeQuietly(it)
            }
            clientSocket = null
        }
        Thread({
            var socket: BluetoothSocket? = null
            try {
                val device = bt.getRemoteDevice(address)
                try {
                    if (bt.isDiscovering) bt.cancelDiscovery()
                } catch (e: SecurityException) {
                    LogBus.error("cancelDiscovery", e)
                }
                val local = if (insecure) {
                    device.createInsecureRfcommSocketToServiceRecord(uuid)
                } else {
                    device.createRfcommSocketToServiceRecord(uuid)
                }
                socket = local
                synchronized(clientLock) { clientSocket = local }
                LogBus.log("Client connecting to ${describe(device)} uuid=$uuid insecure=$insecure replyDetect=$reply")
                local.connect()
                LogBus.log("Client connected to ${describe(device)} type=${local.connectionType} maxRx=${local.maxReceivePacketSize}")
                readLoop(local, "client", reply, replyLink, drive)
            } catch (e: Exception) {
                LogBus.error("Client error", e)
            } finally {
                closeQuietly(socket)
                synchronized(clientLock) {
                    if (clientSocket === socket) clientSocket = null
                }
            }
        }, "rfcomm-client").start()
    }

    private fun readLoop(socket: BluetoothSocket, role: String, reply: Boolean, replyLink: Boolean, drive: Boolean) {
        val peer = describe(socket.remoteDevice)
        val buf = ByteArray(4096)
        val iap2 = Iap2Stream()
        val output = socket.outputStream
        val writeLock = Any()
        var total = 0L
        var replies = 0

        // All socket writes funnel through here so the read loop, detect replies
        // and the engine's retransmit timer never interleave bytes.
        val sendRaw: (ByteArray, String) -> Unit = { data, label ->
            try {
                synchronized(writeLock) {
                    output.write(data)
                    output.flush()
                }
                val lines = ArrayList<String>()
                lines.add("TX ${data.size} bytes to $peer [$role] ($label)")
                HexDump.lines(data, data.size).forEach { lines.add("TX $it") }
                LogBus.logLines(lines)
            } catch (e: Exception) {
                LogBus.error("[$role] TX failed ($label)", e)
            }
        }

        val engine = if (replyLink || drive) {
            Iap2LinkEngine(
                mode = if (drive) Iap2LinkEngine.Mode.DRIVE else Iap2LinkEngine.Mode.PASSIVE,
                send = sendRaw,
                log = { LogBus.log(it) },
                logLines = { LogBus.logLines(it) },
                // Join the car AP (WifiNetworkSpecifier), then our engine runs the CarPlay session.
                onWifiConfig = { ssid, pass, _, _ ->
                    socket.remoteDevice?.address?.let { CarPairing.remember(this, it) }   // Start skips discoverable next time
                    launchWirelessBringupRootfree(ssid, pass)
                },
                synAckHandshake = synAckHandshake,
                deviceNameAndLanguage = (android.provider.Settings.Global.getString(contentResolver,
                    android.provider.Settings.Global.DEVICE_NAME) ?: android.os.Build.MODEL) to java.util.Locale.getDefault().language,
            )
        } else null

        try {
            val input = socket.inputStream
            while (true) {
                val n = input.read(buf)
                if (n < 0) {
                    LogBus.log("[$role] EOF from $peer after $total bytes")
                    break
                }
                if (n == 0) continue
                val lines = ArrayList<String>()
                lines.add("RX $n bytes from $peer [$role] (stream offset $total)")
                HexDump.lines(buf, n, total).forEach { lines.add("RX $it") }
                LogBus.logLines(lines)
                total += n

                if (engine != null) {
                    // The engine parses, logs, acks and drives the control session.
                    engine.onReceived(buf, n)
                } else {
                    // Logging-only: annotate link packets without answering them.
                    val items = iap2.parse(buf, n)
                    val annotated = ArrayList<String>()
                    for (item in items) {
                        item.note?.let { annotated.add(it) }
                        item.packet?.let { p ->
                            annotated.add("iAP2 link packet: ${p.describe}")
                            if (p.isSyn && p.hasPayload) {
                                annotated.add("SYN payload: " + p.payload.joinToString(" ") { "%02x".format(it.toInt() and 0xff) })
                            }
                        }
                    }
                    if (annotated.isNotEmpty()) LogBus.logLines(annotated)
                }

                repeat(iap2.countDetects(buf, n)) {
                    LogBus.log("iAP2 detect received")
                    if (reply) {
                        if (replies < MAX_DETECT_REPLIES) {
                            replies++
                            sendRaw(Iap2Stream.DETECT.copyOf(), "detect reply ${replies}/$MAX_DETECT_REPLIES")
                        } else if (replies == MAX_DETECT_REPLIES) {
                            replies++
                            LogBus.log("[$role] Detect reply cap of $MAX_DETECT_REPLIES reached, no more replies on this connection")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            LogBus.error("[$role] Read ended from $peer after $total bytes", e)
        } finally {
            engine?.stop()
            closeQuietly(socket)
            LogBus.log("[$role] Disconnected $peer")
        }
    }

    private fun closeQuietly(closeable: java.io.Closeable?) {
        try {
            closeable?.close()
        } catch (_: Exception) {
        }
    }

    private fun transportOf(intent: Intent): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, -1)
        } else {
            -1
        }

    private fun transportName(transport: Int): String = when (transport) {
        BluetoothDevice.TRANSPORT_BREDR -> "BR/EDR"
        BluetoothDevice.TRANSPORT_LE -> "LE"
        BluetoothDevice.TRANSPORT_AUTO -> "AUTO"
        else -> transport.toString()
    }

    private fun bondName(state: Int): String = when (state) {
        BluetoothDevice.BOND_NONE -> "NONE"
        BluetoothDevice.BOND_BONDING -> "BONDING"
        BluetoothDevice.BOND_BONDED -> "BONDED"
        else -> state.toString()
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }
}
