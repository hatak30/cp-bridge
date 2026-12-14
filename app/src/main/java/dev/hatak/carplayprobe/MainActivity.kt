@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
package dev.hatak.carplayprobe

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.animation.core.animateFloat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay

/**
 * Simple main screen: one Start/Stop action and the car-content switch (Mirror / Android Auto). All
 * Bluetooth/iAP2 knobs are fixed to the configuration that works. Logs still go to the session file
 * (files/logs); [DebugActivity] stays for the adb desk hooks only (no button leads to it).
 */
class MainActivity : ComponentActivity() {

    companion object {
        // Main screen on screen? (session-end restart reopens it only then)
        @Volatile var visible = false
        private val PERMISSIONS = buildList {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
            add(Manifest.permission.RECORD_AUDIO)   // car sound (playback capture)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}

    // "Auto-start in the car": the CompanionDeviceManager chooser confirming the car (see CarCompanion).
    private val associateLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) {
            CarCompanion.onAssociationResultOk(applicationContext); LogBus.log("autostart: enabled")
            ensureBatteryExempt()   // so the background reconnect isn't frozen (esp. on Honor)
        } else LogBus.log("autostart: association cancelled")
    }

    /** Ask to ignore battery optimisation so a background reconnect (auto-start / pause-resume) isn't
     *  frozen. Honor/MagicOS also has its own "protected apps" layer an app can't toggle — the manual
     *  covers that. One-time: does nothing if already exempt. */
    private fun ensureBatteryExempt() {
        val pm = getSystemService(android.os.PowerManager::class.java) ?: return
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        runCatching {
            @Suppress("BatteryLife")
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:$packageName")))
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    private fun onEnableAutoStart() {
        val car = CarPairing.pairedCar(this)
        if (car == null) {
            toast("Pair with your car and connect once first, then turn this on.")
            return
        }
        CarCompanion.associate(applicationContext, car, associateLauncher) { msg -> runOnUiThread { toast(msg) } }
    }

    private fun onDisableAutoStart() = CarCompanion.stop(applicationContext)

    private fun toast(msg: String) = android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()

    // Screen-capture consent for Mirror mode; Start continues once it's answered.
    private var startAfterConsent = false
    private val captureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == Activity.RESULT_OK && data != null) {
            ContextCompat.startForegroundService(this, Intent(this, ProbeService::class.java)
                .setAction(ProbeService.ACTION_SET_PROJECTION)
                .putExtra(ProbeService.EXTRA_PROJ_CODE, r.resultCode)
                .putExtra(ProbeService.EXTRA_PROJ_DATA, data))
        } else {
            LogBus.log("mirror: screen capture not allowed — the car will show the test pattern")
        }
        if (startAfterConsent) { startAfterConsent = false; startServer() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogBus.init(applicationContext)
        AaCert.init(applicationContext)
        AppRestart.appContext = applicationContext
        if (!CarStatus.serverRunning) PhoneVolume.restore(applicationContext)   // after a crash mid-session
        MirrorTouchService.ensureEnabled(applicationContext)   // Samsung turns it off on force-stop/update
        UpdateWorker.schedule(applicationContext)   // daily background check for a newer GitHub release (C)
        enableEdgeToEdge()
        val missing = PERMISSIONS.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
        // Debug builds: `--es fakestatus "<status text>"` shows that connection status (UI check, no car).
        if (BuildConfig.DEBUG) intent?.getStringExtra("fakestatus")?.let {
            CarStatus.serverRunning = it != "Stopped"; CarStatus.set(it)
        }
        // Debug builds: `--ez updatetest true` forces the updater to treat the latest GitHub release as newer
        // (to exercise banner + notification even when installed == latest); add `--ez updatego true` to also
        // download and launch the installer. For on-device verification only.
        if (BuildConfig.DEBUG) intent?.let { i ->
            if (i.getBooleanExtra("updatetest", false))
                UpdateState.debugRun(applicationContext, install = i.getBooleanExtra("updatego", false))
        }
        setContent {
            val dark = isSystemInDarkTheme()
            MaterialTheme(colorScheme = if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)) {
                MainScreen(
                    onStart = ::onStartPressed,
                    onStop = ::stopServer,
                    onEnableTouch = ::openTouchSettings,
                    onPairNewCar = ::onMakeVisiblePressed,
                    onEnableAutoStart = ::onEnableAutoStart,
                    onDisableAutoStart = ::onDisableAutoStart,
                )
            }
        }
    }

    // Auto-start while the app is already open (singleTop): the ACTION_AUTO_START launch lands here.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(AppRestart.EXTRA_AUTO_START, false) && !CarStatus.serverRunning) {
            LogBus.log("autostart: app already open — starting")
            autoStart = true
            onStartPressed()
        }
    }

    override fun onStart() { super.onStart(); visible = true; if (BuildConfig.DEBUG) android.util.Log.i("CarPlayProbe", "main: visible") }
    override fun onStop() { visible = false; if (BuildConfig.DEBUG) android.util.Log.i("CarPlayProbe", "main: hidden"); super.onStop() }

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        // Reopened by AppRestart after a car session ended: start again right away.
        if (savedInstanceState == null && intent?.getBooleanExtra(AppRestart.EXTRA_AUTO_START, false) == true) {
            LogBus.log("session: auto-start after restart")
            autoStart = true   // already paired + mid-drive: no visibility pop-up
            onStartPressed()
        }
    }

    // Pairing must be started BY THE CAR (its "add device / Apple CarPlay" search finds this phone):
    // that is the flow in which the BMW opens CarPlay (iAP2). When the phone starts the pairing (car
    // tapped in the phone's Bluetooth list), the car treats it as an ordinary phone: music + calls only
    // (Honor test 20:14: "Create bond ... Local initiated" -> no CarPlay; every working Samsung pairing
    // was preceded by "Discoverable for 300s").
    private val discoverableLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        LogBus.log(if (r.resultCode > 0) "pairing: phone discoverable for ${r.resultCode}s — now add it from the car"
                   else "pairing: discoverable not allowed")
        ensureWifiOn()
    }
    // CarPlay video/touch run over the car's Wi-Fi: with Wi-Fi off, joining the car's network fails
    // instantly (Samsung test 20:41). Apps can't switch it on, so show the system Wi-Fi panel.
    private fun ensureWifiOn() {
        val wm = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
        if (runCatching { wm?.isWifiEnabled }.getOrNull() == false) {
            LogBus.log("wifi: Wi-Fi is off — CarPlay needs it; asking to switch it on")
            runCatching { startActivity(Intent(Settings.Panel.ACTION_WIFI)) }
        }
    }

    // 60 s, not 300: while discoverable the phone's Bluetooth listens every ~1.3 s, and on the car's
    // 2.4 GHz Wi-Fi (channel 11, the car's choice) Bluetooth shares the radio — car test 2026-10-15: the
    // screen lagged in phases (car RTT 10 -> 150 ms, touch reports bunched ~300 ms apart) and was
    // perfectly fluent with Bluetooth off. A minute is enough to add the phone from the car (the button on
    // the pairing card makes it visible again if not).
    private fun pairNewCar() {
        discoverableLauncher.launch(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
            .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 60))
    }

    /** Our accessibility service's own settings page (one switch), falling back to the list. */
    private fun openTouchSettings() {
        val cn = android.content.ComponentName(this, MirrorTouchService::class.java).flattenToString()
        try {
            startActivity(Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS").putExtra(Intent.EXTRA_COMPONENT_NAME, cn))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
    }

    private var lastStartMs = 0L
    // "Make the phone visible to the car": always available — the car may have deleted the phone while the
    // phone still lists the car as paired (then Start doesn't make it visible). The car only finds CarPlay
    // while we listen, so when stopped this starts first and makes the phone visible as part of it.
    private var visibleAfterStart = false
    private fun onMakeVisiblePressed() {
        if (CarStatus.serverRunning) pairNewCar()
        else { visibleAfterStart = true; onStartPressed() }
    }

    private fun onStartPressed() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastStartMs < 3000) return   // double tap: one set of pop-ups
        lastStartMs = now
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            permissionLauncher.launch(PERMISSIONS.toTypedArray())
            return
        }
        val mode = ContentMode.get(this)
        val needsCapture = mode == ContentMode.MIRROR || (mode == ContentMode.ANDROID_AUTO && AaPanel.enabled(this))
        if (needsCapture && !MirrorSource.ready) {
            startAfterConsent = true
            captureLauncher.launch(screenCaptureIntent())
            return
        }
        startServer()
    }

    /** Screen-sharing consent for the whole screen. Android 14+ also offers "a single app", which then mirrors
     *  only our app (user report 2026-10-29: Waze/Spotify not shown): ask for the entire display only. */
    private fun screenCaptureIntent(): Intent {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        return if (Build.VERSION.SDK_INT >= 34) mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else mpm.createScreenCaptureIntent()
    }

    /** The configuration every successful car run used (see DebugActivity defaults). */
    private var autoStart = false

    // Start = Bluetooth off (system pop-up) -> start listening -> Bluetooth back on + visible (pop-up), so
    // CarPlay registers while Bluetooth starts up: near the front of the SDP list, inside the 15 entries
    // the BMW reads at pairing. Apps can't switch Bluetooth themselves (Android 13+); these are the
    // system's confirmation dialogs (REQUEST_DISABLE is hidden API but handled by Settings on both phones).
    private val btOffLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        LogBus.log(if (r.resultCode == Activity.RESULT_OK) "pairing: Bluetooth switched off — starting, then turning it back on"
                   else "pairing: Bluetooth stays on — CarPlay may be too far down the list (see the card)")
        startServerNow()
    }

    // Decided before Bluetooth goes off: with the adapter off, bondedDevices is empty and the paired car
    // looked unpaired, so every Start made the phone discoverable (Honor 2026-10-16).
    private var carPaired = false
    private val btOnLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { ensureWifiOn() }

    private fun startServer() {
        val bt = getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
        carPaired = CarPairing.pairedCar(this) != null
        // The off/on dance only matters for a new pairing (SDP order); a paired car just reconnects.
        if (!autoStart && !carPaired && !visibleAfterStart && bt?.isEnabled == true) {
            val ok = runCatching { btOffLauncher.launch(Intent("android.bluetooth.adapter.action.REQUEST_DISABLE")) }.isSuccess
            if (ok) return
        }
        startServerNow()
    }

    private fun startServerNow() {
        try {
            ContextCompat.startForegroundService(this, Intent(this, ProbeService::class.java)
                .setAction(ProbeService.ACTION_START_SERVER)
                .putExtra(ProbeService.EXTRA_UUID, DebugActivity.DEFAULT_UUID)
                .putExtra(ProbeService.EXTRA_NAME, "Wireless iAP")
                .putExtra(ProbeService.EXTRA_INSECURE, true)
                .putExtra(ProbeService.EXTRA_REPLY_DETECT, true)
                .putExtra(ProbeService.EXTRA_REPLY_LINK, true)
                .putExtra(ProbeService.EXTRA_DRIVE, true)
                .putExtra(ProbeService.EXTRA_SYNACK, true))
        } catch (e: Exception) {
            LogBus.error("Cannot start service", e)
        }
        // Make the phone visible so the car can find it and start the pairing itself (the flow in
        // which it opens CarPlay). After the server so the CarPlay service is already advertised.
        // Only when the CarPlay car isn't paired (first time, or after deleting it): see CarPairing.
        when {
            autoStart -> autoStart = false
            visibleAfterStart -> { visibleAfterStart = false; pairNewCar() }
            carPaired -> {
                LogBus.log("pairing: ${CarPairing.pairedCar(this)} already paired — not making the phone discoverable")
                val bt = getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
                if (bt?.isEnabled == false) btOnLauncher.launch(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE))
                else ensureWifiOn()
            }
            else -> pairNewCar()
        }
    }

    private fun stopServer() {
        startService(Intent(this, ProbeService::class.java).setAction(ProbeService.ACTION_STOP))
        AudioCapture.stop()
        PhoneVolume.restore(this)
        MirrorSource.release()
        CarStatus.serverRunning = false
        CarStatus.set("Stopped")
    }

}

@Composable
private fun MainScreen(
    onStart: () -> Unit,
    onStop: () -> Unit,
    onEnableTouch: () -> Unit,
    onPairNewCar: () -> Unit,
    onEnableAutoStart: () -> Unit,
    onDisableAutoStart: () -> Unit,
) {
    val ctx = LocalContext.current
    var mode by remember { mutableStateOf(ContentMode.get(ctx)) }
    var running by remember { mutableStateOf(CarStatus.serverRunning) }
    var phase by remember { mutableStateOf(CarStatus.phase) }
    var captureReady by remember { mutableStateOf(MirrorSource.ready) }
    var touchEnabled by remember { mutableStateOf(MirrorTouchService.isEnabled(ctx)) }
    var aaServer by remember { mutableStateOf<Boolean?>(null) }   // Android Auto head unit server running?
    var registeredEarly by remember { mutableStateOf(ProbeService.carplayRegisteredEarly) }
    var nowPlayingAccess by remember { mutableStateOf(NowPlaying.hasAccess(ctx)) }
    var callsAllowed by remember { mutableStateOf(PhoneStatus.callsAllowed(ctx)) }
    var mockLocationApp by remember { mutableStateOf(CarLocation.isMockApp(ctx)) }

    // Status is cheap to read; poll it.
    LaunchedEffect(Unit) {
        var aaRecheck = 0
        while (true) {
            if (!MainActivity.visible) { delay(1000); continue }   // nothing to show: no binder/socket probes
            running = CarStatus.serverRunning
            phase = CarStatus.phase
            captureReady = MirrorSource.ready
            touchEnabled = MirrorTouchService.isEnabled(ctx)
            registeredEarly = ProbeService.carplayRegisteredEarly
            nowPlayingAccess = NowPlaying.hasAccess(ctx)
            callsAllowed = PhoneStatus.callsAllowed(ctx)
            mockLocationApp = CarLocation.isMockApp(ctx)
            // The probe binds AA's port for a moment: only before Start. Once AA is there, re-check only every
            // 5 s (the phone may kill it), so a probe rarely races AA's own bind when it comes back.
            if (mode == ContentMode.ANDROID_AUTO && !running && (aaServer != true || ++aaRecheck % 10 == 0))
                aaServer = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { AndroidAutoHU.isHeadUnitServerRunning() }
            delay(500)
        }
    }


    // Sticky header: app name, mode switch and the connection status (always visible).
    val header: @Composable () -> Unit = {
        androidx.compose.material3.Surface(tonalElevation = 3.dp, shadowElevation = 6.dp) {
            Column(
                Modifier.fillMaxWidth().statusBarsPadding().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    androidx.compose.material3.Icon(
                        painterResource(R.drawable.ic_status_car), contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
                    Text(ctx.getString(R.string.app_name), style = MaterialTheme.typography.titleLarge,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                }
                val options = listOf(ContentMode.ANDROID_AUTO to "Android Auto", ContentMode.MIRROR to "Mirror phone")
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    options.forEachIndexed { i, (m, label) ->
                        SegmentedButton(
                            selected = mode == m,
                            onClick = { mode = m; ContentMode.set(ctx, m) },
                            shape = SegmentedButtonDefaults.itemShape(index = i, count = options.size),
                            enabled = !running,
                        ) { Text(label) }
                    }
                }
                StatusPanel(CarStatus.view(phase, running))
            }
        }
    }

    // Setup cards: the only part that scrolls (landscape is short).
    val controls: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            // Prominent at the top the moment a check finds a newer release (renders nothing otherwise).
            UpdateTopBanner()
            BtAddressCard(enabled = !running)
            PairCarCard(running, registeredEarly, onPairNewCar)
            AutoStartCard(enabled = !running, onEnable = onEnableAutoStart, onDisable = onDisableAutoStart)

            if (mode == ContentMode.MIRROR) MirrorCard(captureReady, touchEnabled, onEnableTouch)

            if (mode == ContentMode.ANDROID_AUTO) {
                AaCertCard(enabled = !running)
                PhonePanelCard(enabled = !running, captureReady = captureReady, touchEnabled = touchEnabled, onEnableTouch = onEnableTouch)
                // SmoothMotionCard(enabled = !running)
                if (aaServer == true) AndroidAutoReadyCard()
                else if (!running && aaServer == false) AndroidAutoGuide()
            }

            // Track info on the car (both modes): needs notification access to read the phone's media.
            NowPlayingCard(nowPlayingAccess)
            CarCallsCard(callsAllowed) { callsAllowed = PhoneStatus.callsAllowed(ctx) }
            CarGpsCard(enabled = !running, mockApp = mockLocationApp)

            // In-app updater: checks the public GitHub release and installs a newer (release-signed) APK.
            UpdateCard()

            // Logs: enable session logging (on by default in debug) and email it to support. Shown on every
            // build so a release user can turn logs on when asked, reproduce, and send — no special build.
            LogsCard()

            // App version at the very bottom of the scrolling part.
            Text(
                "CarPlay Bridge ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ${BuildConfig.GIT_COMMIT}" +
                    if (BuildConfig.DEBUG) " · debug" else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            )
        }
    }

    // Start/Stop: pinned to the bottom, always visible.
    val bottomBar: @Composable () -> Unit = {
        androidx.compose.material3.Surface(tonalElevation = 3.dp, shadowElevation = 8.dp) {
            Column(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (running) {
                    // Stop needs a LONG press: a stray tap (e.g. through the Assistant's panel closing over
                    // our screen, car test 113700) ended a live car session. A tap only shows the hint.
                    var stopHint by remember { mutableStateOf(false) }
                    LaunchedEffect(stopHint) { if (stopHint) { delay(2500); stopHint = false } }
                    androidx.compose.material3.Surface(
                        color = MaterialTheme.colorScheme.error,
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(28.dp),
                        modifier = Modifier.fillMaxWidth().height(56.dp)
                            .combinedClickable(onClick = { stopHint = true },
                                onLongClick = { LogBus.log("Stop: long-pressed in the app"); onStop() }),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(if (stopHint) "Hold to stop" else "Stop (hold)", fontSize = 20.sp,
                                color = MaterialTheme.colorScheme.onError)
                        }
                    }
                } else Button(
                    onClick = onStart,
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                ) { Text("Start", fontSize = 20.sp) }
            }
        }
    }

    Scaffold(topBar = header, bottomBar = bottomBar) { inner ->
        controls(Modifier.fillMaxSize().padding(inner).padding(16.dp))
    }
}

// Status colours that read well on the dynamic (wallpaper) themes, light and dark.
internal val StatusGreen = androidx.compose.ui.graphics.Color(0xFF2E9D58)
internal val StatusAmber = androidx.compose.ui.graphics.Color(0xFFE59A12)

/**
 * The connection status, simplified to just the four steps — Bluetooth, the car's Wi-Fi, CarPlay, playing
 * — with the current one highlighted (icons + captions). The big state icon and the title/hint text are
 * hidden for a cleaner header; the colour still reflects problem / needs-you / active / stopped.
 */
@Composable
private fun StatusPanel(v: CarStatus.View) {
    val cs = MaterialTheme.colorScheme
    val accent = when {
        v.problem -> cs.error
        v.needsYou -> StatusAmber
        v.stage == CarStatus.Stage.ACTIVE -> StatusGreen
        v.stage == CarStatus.Stage.STOPPED -> cs.outline
        else -> cs.primary
    }
    androidx.compose.material3.Surface(
        color = accent.copy(alpha = 0.12f),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp)) {
            StatusSteps(v, accent)
        }
    }
}

/** Bluetooth -> Wi-Fi -> CarPlay -> playing: done steps filled, the current one in the status colour. */
@Composable
private fun StatusSteps(v: CarStatus.View, accent: androidx.compose.ui.graphics.Color) {
    val cs = MaterialTheme.colorScheme
    val steps = listOf(R.drawable.ic_status_bluetooth to "Bluetooth", R.drawable.ic_status_wifi to "Car Wi-Fi",
        R.drawable.ic_status_car to "CarPlay", R.drawable.ic_status_music to "Playing")
    val allDone = v.stage == CarStatus.Stage.ACTIVE
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        steps.forEachIndexed { i, (icon, label) ->
            val done = allDone || i < v.step
            val current = !allDone && i == v.step
            val color = when { done -> StatusGreen; current -> accent; else -> cs.outline.copy(alpha = 0.6f) }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f).height(2.dp).background(
                        if (i == 0) androidx.compose.ui.graphics.Color.Transparent
                        else if (done || current) StatusGreen.copy(alpha = 0.6f) else cs.outlineVariant))
                    Box(
                        Modifier.size(34.dp).background(
                            if (done) StatusGreen else if (current) accent.copy(alpha = 0.18f) else cs.surfaceVariant,
                            androidx.compose.foundation.shape.CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        androidx.compose.material3.Icon(painterResource(icon), contentDescription = label,
                            tint = if (done) androidx.compose.ui.graphics.Color.White else color,
                            modifier = Modifier.size(18.dp))
                    }
                    Box(Modifier.weight(1f).height(2.dp).background(
                        if (i == steps.lastIndex) androidx.compose.ui.graphics.Color.Transparent
                        else if (done) StatusGreen.copy(alpha = 0.6f) else cs.outlineVariant))
                }
                Text(label, style = MaterialTheme.typography.labelSmall,
                    color = if (done || current) cs.onSurface else cs.onSurfaceVariant)
            }
        }
    }
}
