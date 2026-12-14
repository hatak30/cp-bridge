package dev.hatak.carplayprobe

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import kotlin.concurrent.thread
import android.os.ParcelUuid
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

@SuppressLint("MissingPermission")
class DebugActivity : AppCompatActivity() {
    companion object {
        private var deskFeatures: CarFeatures? = null   // the `carfeatures` desk run (outlives the activity)
        val sdpTestSockets = mutableListOf<android.bluetooth.BluetoothServerSocket>()
        const val DEFAULT_UUID = "00000000-deca-fade-deca-deafdecacafe"
        const val DEFAULT_SERVICE_NAME = "Wireless iAP"
        private const val IAP2_MARKER = "deca-fade-deca-deafdecaca"
        private val REQUIRED_PERMISSIONS = buildList {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private lateinit var uuidField: EditText
    private lateinit var serviceNameField: EditText
    private lateinit var insecureCheck: CheckBox
    private lateinit var replyDetectCheck: CheckBox
    private lateinit var replyLinkCheck: CheckBox
    private lateinit var driveCheck: CheckBox
    private lateinit var synAckCheck: CheckBox
    private lateinit var currentName: TextView
    private lateinit var btNameField: EditText
    private lateinit var bondedSpinner: Spinner
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView

    private var bondedDevices: List<BluetoothDevice> = emptyList()

    private val adapter: BluetoothAdapter? by lazy {
        getSystemService(BluetoothManager::class.java)?.adapter
    }

    private val logListener = LogBus.Listener { line ->
        logView.append(line)
        logView.append("\n")
        logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        result.forEach { (perm, granted) -> LogBus.log("Permission ${perm.substringAfterLast('.')}: ${if (granted) "granted" else "DENIED"}") }
        refreshState()
    }

    // Mirror mode: Android's screen-capture consent (needed each session; the service keeps it).
    private val captureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == Activity.RESULT_OK && data != null) {
            ContextCompat.startForegroundService(this, Intent(this, ProbeService::class.java)
                .setAction(ProbeService.ACTION_SET_PROJECTION)
                .putExtra(ProbeService.EXTRA_PROJ_CODE, r.resultCode)
                .putExtra(ProbeService.EXTRA_PROJ_DATA, data))
        } else {
            LogBus.log("mirror: screen capture consent denied")
        }
        contentStatus.postDelayed({ refreshContentStatus() }, 500)
        if (aaCarTestPending && r.resultCode == Activity.RESULT_OK) {
            aaCarTestPending = false
            contentStatus.postDelayed({ aaCarTest() }, 1500)   // the service sets up the projection first
        }
        if (mirrorTestPending && r.resultCode == Activity.RESULT_OK) {
            mirrorTestPending = false
            // Desk test: run the encoder standalone on the mirror (native drops frames: no car session).
            contentStatus.postDelayed({
                ScreenEncoder.appContext = applicationContext
                AudioCapture.sendToCar = !audioTestPending   // desk: level meter only
                ScreenEncoder.start(1280, 720)               // mirror branch also starts AudioCapture
                if (audioTestPending) { audioTestPending = false; runAudioTest() }
            }, 1500)
        }
    }
    private var mirrorTestPending = false
    private var aaCarTestPending = false
    private fun aaCarTest() {
        ContentMode.set(this, ContentMode.ANDROID_AUTO)
        ScreenEncoder.appContext = applicationContext
        ScreenEncoder.deskDump = java.io.FileOutputStream(java.io.File(getExternalFilesDir(null), "aa_car.h264"))
        ScreenEncoder.start(1280, 480)
    }
    private var audioTestPending = false

    /**
     * Desk audio test (`--ez mirrortest true --ez audiotest true`): play a 440 Hz tone as media for
     * 8 s; after 4 s set the phone's media volume to 0. The capture level meter shows whether
     * playback capture still receives audio when the phone itself is muted (so the car could play
     * it while the phone speaker stays silent). Restores the volume afterwards.
     */
    private fun runAudioTest() {
        Thread({
            val am = getSystemService(android.media.AudioManager::class.java)
            val before = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
            val rate = 48000
            val track = android.media.AudioTrack.Builder()
                .setAudioAttributes(android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(android.media.AudioFormat.Builder()
                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
                    .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(rate)
                .build()
            val buf = ShortArray(rate / 10)
            var phase = 0.0
            track.play()
            LogBus.log("audio-test: tone ON, phone media volume=$before")
            for (k in 0 until 80) {   // 8 s in 100 ms chunks
                if (k == 40) {
                    am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, 0, 0)
                    LogBus.log("audio-test: phone media volume -> 0 (muted)")
                }
                for (j in buf.indices) { buf[j] = (Math.sin(phase) * 8000).toInt().toShort(); phase += 2 * Math.PI * 440 / rate }
                track.write(buf, 0, buf.size)
            }
            track.stop(); track.release()
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, before, 0)
            LogBus.log("audio-test: done, volume restored to $before")
        }, "audio-test").start()
    }

    /** adb desk hooks for mirror mode (no car needed). */
    private fun handleMirrorHooks(i: Intent?) {
        i ?: return
        // `--ez mirrortest true`: ask for screen capture, then run the encoder on the mirror.
        if (i.getBooleanExtra("mirrortest", false)) {
            ContentMode.set(this, ContentMode.MIRROR)
            mirrorTestPending = true
            audioTestPending = i.getBooleanExtra("audiotest", false)
            val mpm = getSystemService(android.media.projection.MediaProjectionManager::class.java)
            captureLauncher.launch(mpm.createScreenCaptureIntent())
        }
        // `--ef cardragx1 .5 --ef cardragy1 .05 --ef cardragx2 .5 --ef cardragy2 .7 [--ei cardragms 600]`:
        // fake a live car drag (DOWN, 10 MOVEs, UP) in normalized car coords.
        if (i.hasExtra("cardragx1")) {
            val x1 = i.getFloatExtra("cardragx1", .5f); val y1 = i.getFloatExtra("cardragy1", .1f)
            val x2 = i.getFloatExtra("cardragx2", .5f); val y2 = i.getFloatExtra("cardragy2", .7f)
            val ms = i.getIntExtra("cardragms", 600).toLong()
            moveTaskToBack(true)
            val ctx = applicationContext
            val h = android.os.Handler(android.os.Looper.getMainLooper())
            LogBus.log("mirror-test: fake car drag $x1,$y1 -> $x2,$y2 over ${ms}ms")
            h.postDelayed({ MirrorTouchService.onCarTouch(ctx, android.view.MotionEvent.ACTION_DOWN, x1, y1) }, 800)
            for (k in 1..10) {
                val f = k / 10f
                h.postDelayed({ MirrorTouchService.onCarTouch(ctx, android.view.MotionEvent.ACTION_MOVE, x1 + (x2 - x1) * f, y1 + (y2 - y1) * f) },
                    800 + ms * k / 10)
            }
            h.postDelayed({ MirrorTouchService.onCarTouch(ctx, android.view.MotionEvent.ACTION_UP, x2, y2) }, 800 + ms + 30)
        }
        // `--ez aactest true` (after `--ez apreceiver true` in the same process): PCM->AAC-LC converter test.
        // `--ez eldalttest true` (after `--ez apreceiver true`): the alt stream's AAC-ELD 44.1k stereo encode + decode.
        // `--ez aamotion true`: ~12 s of finger drags up and down on Android Auto's screen (scrolls lists): a moving
        // picture for video-rate tests. `--ei aaknobburst N`: N knob detents, 80 ms apart, alternating direction every 10.
        if (i.getBooleanExtra("aamotion", false)) thread {
            LogBus.log("aa: motion test start")
            val t0 = android.os.SystemClock.elapsedRealtime()
            var up = true
            while (android.os.SystemClock.elapsedRealtime() - t0 < 12_000) {
                val (y0, y1) = if (up) 400 to 80 else 80 to 400
                AndroidAutoHU.touch(640, y0, android.view.MotionEvent.ACTION_DOWN)
                for (k in 1..20) { Thread.sleep(16); AndroidAutoHU.touch(640, y0 + (y1 - y0) * k / 20, android.view.MotionEvent.ACTION_MOVE) }
                AndroidAutoHU.touch(640, y1, android.view.MotionEvent.ACTION_UP)
                Thread.sleep(150); up = !up
            }
            LogBus.log("aa: motion test end")
        }
        if (i.hasExtra("aaknobburst")) thread {
            val n = i.getIntExtra("aaknobburst", 40)
            LogBus.log("aa: knob burst start ($n)")
            for (k in 0 until n) { AndroidAutoHU.knob(if ((k / 10) % 2 == 0) 1 else -1); Thread.sleep(80) }
            LogBus.log("aa: knob burst end")
        }
        // `--ei aafps 60|30`: video rate in Android Auto mode (asked of AA + our CarPlay encoder); next session.
        if (i.hasExtra("aafps")) {
            val f = if (i.getIntExtra("aafps", 30) >= 60) 60 else 30
            getSharedPreferences("aa_hu", MODE_PRIVATE).edit().putInt("fps", f).apply()
            LogBus.log("aa: video rate set to $f fps (next session)")
        }
        // `--ez cpstop true`: stop the CarPlay engine session mid-stream, as a car reconnect does (resetPhase4State).
        if (i.getBooleanExtra("cpstop", false)) thread { LogBus.log("cpengine: desk stop"); CpEngineSession.stop() }
        // `--ez cpstopstress true`: four threads call into the engine back to back (audio, mic reads, iAP2, video)
        // with the live handle while the session is stopped under them — destroy-while-in-use, on demand.
        if (i.getBooleanExtra("cpstopstress", false)) thread {
            val h = AudioCapture.engineHandle
            LogBus.log("cpengine: stop stress on handle $h")
            if (h != 0L) {
                val run = java.util.concurrent.atomic.AtomicBoolean(true)
                val pcm = ByteArray(4096); val mic = ByteArray(4096); val iap = byteArrayOf(-1, 0x55, 2, 0, -18, 16)
                val ts = listOf(
                    thread { while (run.get()) runCatching { NativeEngine.sendAudio(h, pcm, 1024) } },
                    thread { while (run.get()) runCatching { NativeEngine.readMic(h, mic) } },
                    thread { while (run.get()) { runCatching { NativeEngine.sendIap(h, iap) }; Thread.sleep(5) } },
                    thread { while (run.get()) { runCatching { NativeEngine.sendVideo(h, byteArrayOf(0, 0, 0, 1, 0x65, 1, 2, 3), 0) }; Thread.sleep(2) } })
                Thread.sleep(800)
                CpEngineSession.stop()
                Thread.sleep(1500)
                run.set(false); ts.forEach { it.join(2000) }
                LogBus.log("cpengine: stop stress done — still alive")
            }
        }
        // `--ez aaimport true`: import the head-unit certificate + key from the files pushed into the app's
        // external folder aa-import/ (adb push ... /sdcard/Android/data/<pkg>/files/aa-import/), then delete them.
        // Desk setup of test phones; on a phone the user imports in the main screen's card.
        if (i.getBooleanExtra("aaimport", false)) thread {
            val dir = java.io.File(getExternalFilesDir(null), "aa-import")
            val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
            runCatching {
                require(files.isNotEmpty()) { "no files in $dir" }
                val id = dev.hatak.carplayprobe.aa.HeadUnitStore.install(this, files.map { it.readText() })
                LogBus.log("aa: head-unit certificate imported (desk): ${id.describe()}")
            }.onFailure { LogBus.log("aa: head-unit certificate import (desk) failed: ${it.message}") }
            files.forEach { it.delete() }
        }
        // `--es aatoken CPBAA1-...`: install the Android Auto certificate from a token, exercising the real
        // paste path (AaCert.add). Desk equivalent of pasting into the Android Auto certificate card.
        i.getStringExtra("aatoken")?.let { tok ->
            thread { LogBus.log("aa: token install (desk) -> ${AaCert.add(this, tok)}") }
        }
        // `--ez aadrop true`: cut our own AA head unit's connection, as if Android Auto dropped it (it reconnects).
        if (i.getBooleanExtra("aadrop", false)) AndroidAutoHU.dropOwnSession()
        // `--ez carfeatures true|false`: run battery / call / signal updates as if the BMW had asked (its own
        // requests), logging each update we would send; no car needed. false stops.
        if (i.hasExtra("carfeatures")) {
            deskFeatures?.stop(); deskFeatures = null
            if (i.getBooleanExtra("carfeatures", false)) {
                val f = CarFeatures(this, send = { b ->
                    val m = Iap2Control.parse(b)
                    LogBus.log("carfeatures (desk): ${m?.let { Iap2Control.name(it.id) }} ${b.joinToString(" ") { "%02x".format(it.toInt() and 0xff) }}")
                }, log = { LogBus.log(it) })
                deskFeatures = f
                f.onAuthenticated(setOf(Iap2Car.DEVICE_INFORMATION_UPDATE, Iap2Car.DEVICE_LANGUAGE_UPDATE, Iap2Car.DEVICE_TIME_UPDATE))
                fun start(id: Int, ids: List<Int>) = f.onCarMessage(Iap2Control.Message(id, ids.map { Iap2Control.Param(it, ByteArray(0)) }))
                start(Iap2Car.START_POWER_UPDATES, listOf(6))
                start(Iap2Car.START_CALL_STATE_UPDATES, (0..10).toList())
                start(Iap2Car.START_COMMUNICATIONS_UPDATES, (0..17).toList() - listOf(3, 14))
            }
        }
        // `--ez nowplaying true|false`: follow the phone's media as for the car (no car needed) and log each
        // NowPlayingUpdate we would send for the BMW's request; false stops.
        if (i.hasExtra("nowplaying")) {
            if (i.getBooleanExtra("nowplaying", false)) {
                val req = Iap2Control.NowPlayingRequest(item = setOf(0, 1, 4, 6, 12), playback = setOf(0, 1, 7, 16))
                NowPlaying.start(this) { t ->
                    val body = Iap2Control.nowPlayingUpdate(req, t)
                    LogBus.log("nowplaying (desk): update ${body.size} B: " + body.joinToString(" ") { "%02x".format(it.toInt() and 0xff) })
                }
            } else NowPlaying.stop()
        }
        // `--ez aaprobe true`: our own Android Auto head unit (aa/) — version exchange + TLS against the phone's AA.
        if (i.getBooleanExtra("aaprobe", false)) kotlin.concurrent.thread { runCatching { dev.hatak.carplayprobe.aa.AapProbe.run(this) }.onFailure { LogBus.log("aaprobe: failed: $it") } }
        // `--es cpconnect <ip>`: desk test — connect the from-scratch engine straight to a fake car (no
        // BT/Wi-Fi/discovery), to validate the JNI bridge + helper path on a real device.
        i.getStringExtra("cpconnect")?.let { host ->
            // In the foreground service, like a car session: without it, a phone with strict background limits
            // (Honor) reset the session's sockets ~5 s after another app (the music) came to the front.
            runCatching { startForegroundService(Intent(this, ProbeService::class.java)) }
            kotlin.concurrent.thread { CpEngineSession.connectDirect(this, ProbeService.resolveDeviceId(this), host) { LogBus.log(it) } }
        }
        if (i.getBooleanExtra("eldalttest", false)) {
            val path = (getExternalFilesDir(null) ?: filesDir).absolutePath + "/eldalt.bin"
            for (f480 in listOf(true, false)) LogBus.log("ELD test " + runCatching { CarMic.decodeEldFile(path, 44_100, 2, f480) }.getOrElse { "decode failed: $it" })
        }
        // `--ez aatest true`: Android Auto head unit only (no car): needs Android Auto's developer
        // "Start head unit server". Logs status/video; dumps the first frames to files/aa.h264.
        if (i.getBooleanExtra("aatest", false)) {
            AndroidAutoHU.start(applicationContext, i.getIntExtra("aaw", 1280), i.getIntExtra("aah", 720), dpi = i.getIntExtra("aadpi", 160), dumpVideo = true)
        }
        // `--ez aavoice true`: press the car voice button in Android Auto mode (AA's Assistant + our mic).
        if (i.getBooleanExtra("aavoice", false)) AndroidAutoHU.voiceButton()
        // `--ei aaknob N`: turn the rotary controller N detents; `--ei aakey CODE`: tap an Android keycode.
        if (i.hasExtra("aaknob")) AndroidAutoHU.knob(i.getIntExtra("aaknob", 1))
        if (i.hasExtra("aakey")) AndroidAutoHU.tap(i.getIntExtra("aakey", android.view.KeyEvent.KEYCODE_DPAD_CENTER))
        // `--ez eldtest true`: desk check of the car-mic AAC-ELD decoder (16k and 24k mono).
        if (i.getBooleanExtra("eldtest", false)) Thread {
            for (r in intArrayOf(24_000, 16_000)) LogBus.log(runCatching { CarMic.selfTest(r) }.getOrElse { "carmic selftest $r failed: $it" })
        }.start()
        // `--es sdptest <uuid> [--es sdpname <name>] [--ez sdpsecure true]`: register an RFCOMM service
        // record and keep it open, to check from another device (SDP query) whether this phone
        // publishes app service records at all / for a given UUID.
        if (i.hasExtra("sdptest")) {
            val uuid = java.util.UUID.fromString(i.getStringExtra("sdptest"))
            val name = i.getStringExtra("sdpname") ?: "SdpTest"
            val secure = i.getBooleanExtra("sdpsecure", false)
            try {
                val bt = getSystemService(android.bluetooth.BluetoothManager::class.java).adapter
                val s = if (secure) bt.listenUsingRfcommWithServiceRecord(name, uuid)
                        else bt.listenUsingInsecureRfcommWithServiceRecord(name, uuid)
                sdpTestSockets.add(s)
                LogBus.log("sdptest: listening '$name' $uuid secure=$secure channel=${runCatching { s.javaClass.getMethod("getChannel").invoke(s) }.getOrNull()}")
            } catch (e: Throwable) { LogBus.log("sdptest: failed: $e") }
        }
        // `--es uuidconnect <MAC> [--es uuid <uuid>]`: connect to a service on another phone BY ITS UUID.
        // Android finds the channel with an SDP search for that one 128-bit UUID (a targeted lookup, as a
        // car may do), unlike fetchUuidsWithSdp's browse-everything query. Logs whether the lookup works.
        i.getStringExtra("uuidconnect")?.let { mac ->
            val uuid = java.util.UUID.fromString(i.getStringExtra("uuid") ?: DEFAULT_UUID)
            thread {
                val bt = getSystemService(android.bluetooth.BluetoothManager::class.java).adapter
                val dev = bt.getRemoteDevice(mac.uppercase())
                val t0 = android.os.SystemClock.elapsedRealtime()
                try {
                    bt.cancelDiscovery()
                    dev.createInsecureRfcommSocketToServiceRecord(uuid).use { s ->
                        s.connect()
                        LogBus.log("uuidconnect $mac $uuid: CONNECTED in ${android.os.SystemClock.elapsedRealtime() - t0} ms (targeted SDP lookup works)")
                        Thread.sleep(500)
                    }
                } catch (e: Throwable) {
                    LogBus.log("uuidconnect $mac $uuid: FAILED after ${android.os.SystemClock.elapsedRealtime() - t0} ms: $e")
                }
            }
        }
        // `--ez localuuids true`: this phone's own service UUIDs as Android reports them to apps (to see
        // whether their order follows the SDP record order the car reads).
        if (i.getBooleanExtra("localuuids", false)) {
            val bt = getSystemService(android.bluetooth.BluetoothManager::class.java).adapter
            val list = try {
                bt.javaClass.getMethod("getUuidsList").invoke(bt) as List<*>
            } catch (e: Throwable) {
                try { (bt.javaClass.getMethod("getUuids").invoke(bt) as Array<*>).toList() } catch (e2: Throwable) { listOf("failed: $e / $e2") }
            }
            LogBus.log("localuuids: ${list.size}")
            list.forEachIndexed { n, u -> LogBus.log("localuuids ${n + 1}: $u") }
        }
        // `--ez btscan true`: classic device discovery (what a car does when adding a phone), so the
        // HCI log captures nearby phones' inquiry advertisements (EIR).
        if (i.getBooleanExtra("btscan", false)) {
            val bt = getSystemService(android.bluetooth.BluetoothManager::class.java).adapter
            LogBus.log("btscan: startDiscovery -> ${try { bt.startDiscovery() } catch (e: Throwable) { e.toString() }}")
        }
        // `--es sdpfetch <MAC>`: fresh SDP query of another device (like a car does at pairing); logs
        // every service UUID it advertises (Android's own, uncached).
        i.getStringExtra("sdpfetch")?.let { mac ->
            try {
                val bt = getSystemService(android.bluetooth.BluetoothManager::class.java).adapter
                val dev = bt.getRemoteDevice(mac.uppercase())
                val rx = object : android.content.BroadcastReceiver() {
                    override fun onReceive(c: android.content.Context, it: Intent) {
                        val d = it.getParcelableExtra<android.bluetooth.BluetoothDevice>(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)
                        if (d?.address != dev.address) return
                        val uuids = it.getParcelableArrayExtra(android.bluetooth.BluetoothDevice.EXTRA_UUID).orEmpty()
                        LogBus.log("sdpfetch ${dev.address}: ${uuids.size} UUIDs")
                        uuids.forEach { u -> LogBus.log("sdpfetch   $u${if (u.toString().contains("deca-fade")) "   <<< iAP2" else ""}") }
                    }
                }
                registerReceiver(rx, android.content.IntentFilter(android.bluetooth.BluetoothDevice.ACTION_UUID), RECEIVER_EXPORTED)
                LogBus.log("sdpfetch: querying $mac -> ${dev.fetchUuidsWithSdp()}")
            } catch (e: Throwable) { LogBus.log("sdpfetch failed: $e") }
        }
        // `--ez carmic true`: ask the car for its microphone (speechRecognition channel), then press the
        // car voice button. Watch the log for "car-audio decrypt: authenticated/TAG FAILED" = right/wrong key.
        if (i.getBooleanExtra("carmic", false)) {
            runCatching { AudioCapture.nativeStartCarMicReceive() }
                .onFailure { LogBus.log("carmic: $it") }
        }
        // `--ez aacartest true`: the whole Android Auto mode chain without a car: AA -> head unit ->
        // decoder -> car-size (1280x480) display -> CarPlay encoder, written to files/aa_car.h264.
        // Add `--ez panel true` for the phone panel next to Android Auto (asks for screen capture first).
        if (i.getBooleanExtra("aacartest", false)) {
            if (i.hasExtra("panel")) AaPanel.setEnabled(this, i.getBooleanExtra("panel", false))
            if (AaPanel.enabled(this) && !MirrorSource.ready) {
                aaCarTestPending = true
                captureLauncher.launch(getSystemService(android.media.projection.MediaProjectionManager::class.java).createScreenCaptureIntent())
            } else aaCarTest()
        }
        // `--ei aatapx X --ei aatapy Y`: tap Android Auto's screen at video pixel X,Y (head unit running).
        if (i.hasExtra("aatapx")) {
            val x = i.getIntExtra("aatapx", 0); val y = i.getIntExtra("aatapy", 0)
            thread {
                AndroidAutoHU.touch(x, y, android.view.MotionEvent.ACTION_DOWN)
                Thread.sleep(80)
                AndroidAutoHU.touch(x, y, android.view.MotionEvent.ACTION_UP)
                LogBus.log("aa: test tap at $x,$y")
            }
        }
        // `--ez voicetest true`: fake the car's voice button (opens the assistant from the background).
        if (i.getBooleanExtra("voicetest", false)) {
            moveTaskToBack(true)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ CarTouch.onVoiceButton() }, 1500)
        }
        // `--ez testsessionend true`: fake "car session ended" (exercises the restart path) after
        // returning to whatever was on screen before (e.g. the main screen).
        if (i.getBooleanExtra("testsessionend", false)) {
            finish()
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ CarTouch.onSessionEnded() }, 1500)
        }
        // `--ef cartapx 0.5 --ef cartapy 0.5 [--ei cartapms 60]`: fake a car touch (normalized car coords).
        if (i.hasExtra("cartapx")) {
            val nx = i.getFloatExtra("cartapx", 0.5f); val ny = i.getFloatExtra("cartapy", 0.5f)
            val ms = i.getIntExtra("cartapms", 60).toLong()
            LogBus.log("mirror-test: fake car tap at $nx,$ny for ${ms}ms (after moving to background)")
            moveTaskToBack(true)   // so the gesture lands on whatever is behind us (e.g. the launcher)
            val ctx = applicationContext
            contentStatus.postDelayed({
                MirrorTouchService.onCarTouch(ctx, android.view.MotionEvent.ACTION_DOWN, nx, ny)
                contentStatus.postDelayed({ MirrorTouchService.onCarTouch(ctx, android.view.MotionEvent.ACTION_UP, nx, ny) }, ms)
            }, 800)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!BuildConfig.DEBUG) { finish(); return }
        handleMirrorHooks(intent)
    }

    private lateinit var contentStatus: TextView

    private fun refreshContentStatus() {
        if (!::contentStatus.isInitialized) return
        val mode = ContentMode.get(this)
        val capture = if (MirrorSource.ready) "granted" else "NOT granted"
        val touch = if (MirrorTouchService.isEnabled(this)) "enabled" else "NOT enabled"
        contentStatus.text = when (mode) {
            ContentMode.MIRROR -> "Mirror phone · screen capture: $capture · car touch: $touch"
            ContentMode.ANDROID_AUTO -> "Android Auto · not implemented yet (test pattern shown)"
            ContentMode.TEST_PATTERN -> "Test pattern · car touches draw on the pattern"
        }
    }

    override fun onResume() {
        super.onResume()
        refreshContentStatus()
    }

    private val discoverableLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_CANCELED) {
            LogBus.log("Discoverable request cancelled")
        } else {
            LogBus.log("Discoverable for ${result.resultCode}s")
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
                    LogBus.log("Adapter state: ${adapterStateName(state)}")
                    refreshState()
                }
                BluetoothAdapter.ACTION_SCAN_MODE_CHANGED -> {
                    val mode = intent.getIntExtra(BluetoothAdapter.EXTRA_SCAN_MODE, -1)
                    LogBus.log("Scan mode: ${scanModeName(mode)}")
                }
                BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED -> {
                    val name = intent.getStringExtra(BluetoothAdapter.EXTRA_LOCAL_NAME)
                    LogBus.log("Local name changed: $name")
                    refreshState()
                }
                BluetoothDevice.ACTION_UUID -> handleUuidResult(intent)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Diagnostics and desk hooks only (logs, video/audio dumps): a release build has none of it.
        if (!BuildConfig.DEBUG) { finish(); return }
        LogBus.init(this)
        setContentView(R.layout.activity_main)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left + 16, bars.top + 16, bars.right + 16, bars.bottom + 16)
            insets
        }

        uuidField = findViewById(R.id.uuidField)
        serviceNameField = findViewById(R.id.serviceNameField)
        insecureCheck = findViewById(R.id.insecureCheck)
        replyDetectCheck = findViewById(R.id.replyDetectCheck)
        replyLinkCheck = findViewById(R.id.replyLinkCheck)
        driveCheck = findViewById(R.id.driveCheck)
        synAckCheck = findViewById(R.id.synAckCheck)
        currentName = findViewById(R.id.currentName)
        btNameField = findViewById(R.id.btNameField)
        bondedSpinner = findViewById(R.id.bondedSpinner)
        logView = findViewById(R.id.logView)
        logScroll = findViewById(R.id.logScroll)

        if (savedInstanceState == null) {
            uuidField.setText(DEFAULT_UUID)
            serviceNameField.setText(DEFAULT_SERVICE_NAME)
        }

        contentStatus = findViewById(R.id.contentStatus)
        findViewById<android.widget.RadioGroup>(R.id.contentModeGroup).apply {
            check(when (ContentMode.get(this@DebugActivity)) {
                ContentMode.MIRROR -> R.id.modeMirror
                ContentMode.ANDROID_AUTO -> R.id.modeAndroidAuto
                ContentMode.TEST_PATTERN -> R.id.modeTestPattern
            })
            setOnCheckedChangeListener { _, id ->
                ContentMode.set(this@DebugActivity, when (id) {
                    R.id.modeMirror -> ContentMode.MIRROR
                    R.id.modeAndroidAuto -> ContentMode.ANDROID_AUTO
                    else -> ContentMode.TEST_PATTERN
                })
                refreshContentStatus()
            }
        }
        findViewById<Button>(R.id.grantCaptureButton).setOnClickListener {
            val mpm = getSystemService(android.media.projection.MediaProjectionManager::class.java)
            captureLauncher.launch(mpm.createScreenCaptureIntent())
        }
        findViewById<Button>(R.id.enableTouchButton).setOnClickListener {
            startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        refreshContentStatus()
        handleMirrorHooks(intent)

        findViewById<Button>(R.id.setNameButton).setOnClickListener { setBtName() }
        findViewById<Button>(R.id.discoverableButton).setOnClickListener { requestDiscoverable() }
        findViewById<Button>(R.id.startServerButton).setOnClickListener { startServer() }
        findViewById<Button>(R.id.stopServerButton).setOnClickListener { stopServer() }
        findViewById<Button>(R.id.refreshBondedButton).setOnClickListener { refreshBonded(true) }
        findViewById<Button>(R.id.fetchSdpButton).setOnClickListener { fetchSdp() }
        findViewById<Button>(R.id.connectClientButton).setOnClickListener { connectClient() }
        findViewById<Button>(R.id.clearButton).setOnClickListener {
            LogBus.clear()
            logView.text = ""
        }
        findViewById<Button>(R.id.shareButton).setOnClickListener { shareLog() }

        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_SCAN_MODE_CHANGED)
            addAction(BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED)
            addAction(BluetoothDevice.ACTION_UUID)
        }
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_EXPORTED)

        logView.text = LogBus.snapshot()
        LogBus.addListener(logListener)

        if (savedInstanceState == null) {
            LogBus.log("App started, log file: ${LogBus.logFile?.absolutePath}")
        }
        ensurePermissions()
        refreshState()

        // adb hook: `am start -n .../.DebugActivity --ez wifitest true --es ssid <S> --es pass <P>`
        // Diagnostic: does WifiNetworkSpecifier surface its approval dialog on this phone?
        if (intent?.getBooleanExtra("wifitest", false) == true) {
            ContextCompat.startForegroundService(
                this, Intent(this, ProbeService::class.java)
                    .setAction(ProbeService.ACTION_WIFI_TEST)
                    .putExtra(ProbeService.EXTRA_WIFI_SSID, intent.getStringExtra("ssid"))
                    .putExtra(ProbeService.EXTRA_WIFI_PASS, intent.getStringExtra("pass"))
            )
        }
        // Foolproof launch into the proven CarPlay recipe (server + drive + insecure):
        // `am start -n .../.DebugActivity --ez autostart true`.
        // Also selectable from the UI by tapping the buttons; this just removes wrong-mode risk.
        if (intent?.getBooleanExtra("autostart", false) == true) {
            insecureCheck.isChecked = true
            replyDetectCheck.isChecked = true
            replyLinkCheck.isChecked = true
            driveCheck.isChecked = true
            startServer()
        }
    }

    override fun onDestroy() {
        LogBus.removeListener(logListener)
        unregisterReceiver(receiver)
        super.onDestroy()
    }

    private fun hasPermission(perm: String) =
        ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED

    private fun ensurePermissions(): Boolean {
        val missing = REQUIRED_PERMISSIONS.filterNot { hasPermission(it) }
        if (missing.isEmpty()) return true
        permissionLauncher.launch(missing.toTypedArray())
        return false
    }

    private fun requireConnect(): Boolean {
        if (hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) return true
        LogBus.log("BLUETOOTH_CONNECT not granted")
        ensurePermissions()
        return false
    }

    private fun refreshState() {
        val bt = adapter
        if (bt == null) {
            currentName.text = "No Bluetooth adapter"
            return
        }
        if (!hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
            currentName.text = "BLUETOOTH_CONNECT not granted"
            return
        }
        currentName.text = "Current BT name: ${bt.name}  state: ${adapterStateName(bt.state)}\n" +
            "CarPlay id (Bonjour): ${ProbeService.resolveDeviceId(this)}  [adapter reports: ${bt.address}]"
        if (btNameField.text.isNullOrEmpty()) btNameField.setText(bt.name)
        refreshBonded(false)
    }

    private fun refreshBonded(log: Boolean) {
        val bt = adapter ?: return
        if (!requireConnect()) return
        val previous = selectedDevice()?.address
        bondedDevices = bt.bondedDevices.orEmpty().sortedBy { it.address }
        val labels = bondedDevices.map { ProbeService.describe(it) }
        val spinnerAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        spinnerAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        bondedSpinner.adapter = spinnerAdapter
        val index = bondedDevices.indexOfFirst { it.address == previous }
        if (index >= 0) bondedSpinner.setSelection(index)
        if (log) {
            LogBus.log("Bonded devices: ${bondedDevices.size}")
            bondedDevices.forEach { LogBus.log("  ${ProbeService.describe(it)} type=${it.type} class=${it.bluetoothClass}") }
        }
    }

    private fun selectedDevice(): BluetoothDevice? {
        val pos = bondedSpinner.selectedItemPosition
        return bondedDevices.getOrNull(pos)
    }

    private fun setBtName() {
        val bt = adapter ?: return
        if (!requireConnect()) return
        val name = btNameField.text.toString()
        val ok = bt.setName(name)
        LogBus.log("setName('$name') returned $ok")
    }

    private fun requestDiscoverable() {
        if (!hasPermission(Manifest.permission.BLUETOOTH_ADVERTISE)) {
            LogBus.log("BLUETOOTH_ADVERTISE not granted")
            ensurePermissions()
            return
        }
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
            .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
        discoverableLauncher.launch(intent)
    }

    private fun serviceIntent(action: String) = Intent(this, ProbeService::class.java)
        .setAction(action)
        .putExtra(ProbeService.EXTRA_UUID, uuidField.text.toString().trim())
        .putExtra(ProbeService.EXTRA_NAME, serviceNameField.text.toString())
        .putExtra(ProbeService.EXTRA_INSECURE, insecureCheck.isChecked)
        .putExtra(ProbeService.EXTRA_REPLY_DETECT, replyDetectCheck.isChecked)
        .putExtra(ProbeService.EXTRA_REPLY_LINK, replyLinkCheck.isChecked)
        .putExtra(ProbeService.EXTRA_DRIVE, driveCheck.isChecked)
        .putExtra(ProbeService.EXTRA_SYNACK, synAckCheck.isChecked)

    private fun startServer() {
        if (!requireConnect()) return
        try {
            ContextCompat.startForegroundService(this, serviceIntent(ProbeService.ACTION_START_SERVER))
        } catch (e: Exception) {
            LogBus.error("Cannot start service", e)
        }
    }

    private fun stopServer() {
        startService(Intent(this, ProbeService::class.java).setAction(ProbeService.ACTION_STOP))
    }

    private fun connectClient() {
        if (!requireConnect()) return
        val device = selectedDevice()
        if (device == null) {
            Toast.makeText(this, "Select a bonded device", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            ContextCompat.startForegroundService(
                this,
                serviceIntent(ProbeService.ACTION_CONNECT_CLIENT).putExtra(ProbeService.EXTRA_ADDRESS, device.address)
            )
        } catch (e: Exception) {
            LogBus.error("Cannot start service", e)
        }
    }

    private fun fetchSdp() {
        if (!requireConnect()) return
        val device = selectedDevice()
        if (device == null) {
            Toast.makeText(this, "Select a bonded device", Toast.LENGTH_SHORT).show()
            return
        }
        val cached = device.uuids
        LogBus.log("Cached UUIDs for ${ProbeService.describe(device)}: ${cached?.size ?: 0}")
        cached?.forEach { LogBus.log("  cached ${flagUuid(it.toString())}") }
        val ok = device.fetchUuidsWithSdp()
        LogBus.log("fetchUuidsWithSdp() returned $ok, waiting for ACTION_UUID")
    }

    private fun handleUuidResult(intent: Intent) {
        val device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        val uuids = IntentCompat.getParcelableArrayExtra(intent, BluetoothDevice.EXTRA_UUID, ParcelUuid::class.java)
        LogBus.log("ACTION_UUID for ${ProbeService.describe(device)}: ${uuids?.size ?: "null"}")
        uuids?.forEach { LogBus.log("  sdp ${flagUuid(it.toString())}") }
    }

    private fun flagUuid(uuid: String): String =
        if (uuid.lowercase().contains(IAP2_MARKER)) "$uuid  <<< iAP2 MATCH" else uuid

    private fun shareLog() {
        val file = LogBus.logFile
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
        if (file != null && file.exists()) {
            val uri = FileProvider.getUriForFile(this, "$packageName.logs", file)
            intent.putExtra(Intent.EXTRA_STREAM, uri)
            intent.putExtra(Intent.EXTRA_SUBJECT, file.name)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            intent.putExtra(Intent.EXTRA_TEXT, LogBus.snapshot())
        }
        startActivity(Intent.createChooser(intent, getString(R.string.share_log)))
    }

    private fun adapterStateName(state: Int): String = when (state) {
        BluetoothAdapter.STATE_OFF -> "OFF"
        BluetoothAdapter.STATE_TURNING_ON -> "TURNING_ON"
        BluetoothAdapter.STATE_ON -> "ON"
        BluetoothAdapter.STATE_TURNING_OFF -> "TURNING_OFF"
        else -> state.toString()
    }

    private fun scanModeName(mode: Int): String = when (mode) {
        BluetoothAdapter.SCAN_MODE_NONE -> "NONE"
        BluetoothAdapter.SCAN_MODE_CONNECTABLE -> "CONNECTABLE"
        BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE -> "CONNECTABLE_DISCOVERABLE"
        else -> mode.toString()
    }
}
