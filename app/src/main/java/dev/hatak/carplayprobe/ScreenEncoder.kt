package dev.hatak.carplayprobe

import android.app.Presentation
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.view.View
import java.nio.ByteBuffer

/**
 * Pushes H.264 video into the box's CarPlay screen stream so the car has an ACTIVE stream.
 *
 * We render our own content to a [VirtualDisplay] (no MediaProjection / no root needed), encode it
 * with [MediaCodec] (AVC/Surface input), and feed each access unit to native, which calls the box's
 * exported `ScreenStreamInputProcessData` (frames) / `ScreenStreamSetAVCC` (config). Native upcalls
 * [start] once the screen stream socket to the car is up.
 *
 * First pass renders an animated test pattern (moving box + clock) so we can confirm, in the car,
 * that pixels actually reach the display and that `streamCount` goes > 0.
 */
object ScreenEncoder {
    private const val TAG = "ScreenEncoder"
    // Non-zero routes H.264 to the from-scratch CarPlay engine (NativeEngine) instead of the box libs.
    @Volatile @JvmStatic var engineHandle: Long = 0L

    @JvmStatic fun nativeSendVideo(au: ByteArray, isConfig: Int) {
        // No engine session (between sessions, before connect): drop the frame. Never the old box bridge — that
        // route started the 32-bit helper mid-reconnect, and its errors ended this drain thread for good.
        val h = engineHandle
        if (h != 0L) NativeEngine.sendVideo(h, au, isConfig)
    }

    @Volatile var appContext: Context? = null      // set by ProbeService
    @Volatile var width = 1280                     // virtual display size (car MainScreen)
    @Volatile var height = 720
    @Volatile private var running = false
    @Volatile private var lastConfig: ByteArray? = null   // our encoder's SPS/PPS, re-sent to a new engine session
    /** Desk tests without a car: write the encoded stream here instead of sending it. */
    @Volatile var deskDump: java.io.OutputStream? = null
    private var touchDownTime = 0L
    private var codec: MediaCodec? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var drainThread: Thread? = null
    private var animThread: Thread? = null

    private fun log(m: String) = LogBus.log("$TAG: $m")

    /** Called by native (on the control-client poller thread) when the screen stream is ready. */
    @JvmStatic
    fun start(width: Int, height: Int) {
        // New engine session after a car reconnect, same screen: keep the virtual display, the Presentation and
        // — crucially — the Android Auto view with its running decoder. AA sends its SPS/PPS once per AA
        // session; tearing the view down (as below) left the new one waiting forever for a config that never
        // came, and the car showed the "Waiting for Android Auto… Start head unit server" placeholder after
        // every reconnect (car test 2026-10-17 21:14). Our encoder just re-sends its config to the new engine
        // and emits a keyframe.
        if (running && engineHandle != 0L && codec != null && width == this.width && height == this.height) {
            log("new session: keeping the display + Android Auto view; re-sending codec config, requesting a keyframe")
            lastConfig?.let { nativeSendVideo(it, 1) }
            runCatching { codec?.setParameters(android.os.Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
                .onFailure { log("keyframe request failed: $it") }
            return
        }
        // New session otherwise (box path, size change, leftover desk-test encoder): restart so the codec
        // config is emitted again — native only pushes video once it has this session's config.
        if (running) { log("restarting encoder for a new session"); stop() }
        val ctx = appContext
        if (ctx == null) { log("no appContext — cannot start encoder"); return }
        running = true
        this.width = width; this.height = height
        log("start ${width}x$height")
        CarStatus.set("CarPlay active — streaming to the car")
        // Encoder + VirtualDisplay creation + the Presentation must touch the main looper.
        Handler(Looper.getMainLooper()).post {
            try { startInternal(ctx, width, height) }
            catch (e: Throwable) { log("start failed: $e"); running = false; stop() }
        }
    }

    /** Car touch (display pixels) -> MotionEvent into our Presentation's window (main thread). */
    @JvmStatic
    fun injectTouch(action: Int, x: Float, y: Float) {
        Handler(Looper.getMainLooper()).post {
            val pres = presentation ?: return@post
            val now = android.os.SystemClock.uptimeMillis()
            if (action == android.view.MotionEvent.ACTION_DOWN) touchDownTime = now
            val ev = android.view.MotionEvent.obtain(touchDownTime, now, action, x, y, 0)
            ev.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            try { pres.window?.decorView?.dispatchTouchEvent(ev) } catch (e: Throwable) { log("touch dispatch failed: $e") }
            ev.recycle()
        }
    }

    @JvmStatic
    fun stop() {
        running = false
        try { presentation?.dismiss() } catch (_: Throwable) {}
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        MirrorSource.detach()   // keep the (one-per-consent) mirror display, drop the dying surface
        try { codec?.stop(); codec?.release() } catch (_: Throwable) {}
        presentation = null; virtualDisplay = null; codec = null
        log("stopped")
    }

    private fun startInternal(ctx: Context, width: Int, height: Int) {
        // 30 fps, or 60 in Android Auto mode when chosen (AndroidAutoHU.fps; the BMW's /info says maxFPS 60).
        val fps = if (ContentMode.get(ctx) == ContentMode.ANDROID_AUTO) AndroidAutoHU.fps(ctx) else 30
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, if (fps >= 60) 5_000_000 else 3_000_000)   // 1280x480
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            // NO prepend-header: WriteVideo wants the SPS/PPS as their OWN call (exactly
            // `00000001 SPS 00000001 PPS`) and then one NALU per call; SPS/PPS glued onto an IDR
            // would be mis-parsed (prepareVideo takes everything after PPS's start code as PPS).
            // A surface encoder emits nothing while the picture is static (mirrored phone idle);
            // keep re-sending the last frame so the car's stream never starves.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            // Mirroring a 120 Hz phone panel fed the encoder ~120 fps (KEY_FRAME_RATE is only a hint):
            // far too much for the car link; the car dropped the session. Hard-cap what reaches the encoder.
            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
        }
        val mc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        mc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = mc.createInputSurface()
        mc.start()
        codec = mc

        val mode = ContentMode.get(ctx)
        if (mode == ContentMode.MIRROR && MirrorSource.attach(ctx, inputSurface, width, height)) {
            drainThread = Thread({ drainLoop() }, "carplay-video-drain").also { it.start() }
            log("encoder up; MIRRORING the phone screen")
            // Sound: phone media audio -> car (same consent as the screen capture).
            // (AudioCapture mutes the phone only once the car accepts audio — see its loop.)
            MirrorSource.projection?.let { AudioCapture.start(it) }
            return
        }
        if (mode == ContentMode.MIRROR) log("mirror mode but no screen-capture consent — showing the test pattern")

        // VirtualDisplay rendering to the encoder's input surface; a Presentation draws into it.
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        // OWN_CONTENT_ONLY + PRESENTATION = a private virtual display showing only our own content;
        // no CAPTURE_VIDEO_OUTPUT / MediaProjection needed (PUBLIC would require that permission).
        val vd = dm.createVirtualDisplay(
            "carplay-screen", width, height, 160, inputSurface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
        )
        virtualDisplay = vd
        // Android Auto mode: our head unit (AndroidAutoHU) gets AA's video, AaVideoView decodes it
        // into this display. AA is told the size of its area so it draws its UI for exactly that area:
        // the whole car screen, or what the optional phone panel (AaPanel) leaves.
        val content: View = if (mode == ContentMode.ANDROID_AUTO) {
            AaPanel.plan(ctx, width)
            if (!AndroidAutoHU.started) AndroidAutoHU.start(ctx, AaPanel.aaW, height, fps = fps)
            AaPanel.content(ctx, AaVideoView(ctx, AaPanel.aaW, height), height)
        } else TestPatternView(ctx)
        val pres = Presentation(ctx, vd.display).also {
            it.setContentView(content)   // Presentation manages its own window type
            try { it.show() } catch (e: Throwable) { log("presentation.show failed: $e") }
        }
        presentation = pres

        // Drain encoded output and feed native.
        drainThread = Thread({ drainLoop() }, "carplay-video-drain").also { it.start() }
        // Keep redrawing so the encoder keeps producing frames.
        animThread = Thread({ animLoop(pres) }, "carplay-video-anim").also { it.start() }
        log("encoder + virtual display up; feeding video (${fps} fps)")
    }

    private fun animLoop(pres: Presentation) {
        val view = pres.findViewById<View>(android.R.id.content)
        while (running) {
            try { view?.postInvalidate() } catch (_: Throwable) {}
            Thread.sleep(33)
        }
    }

    private fun drainLoop() {
        val mc = codec ?: return
        val info = MediaCodec.BufferInfo()
        var frames = 0
        while (running) {
            try {
                val idx = mc.dequeueOutputBuffer(info, 100_000)
                if (idx < 0) continue
                val buf: ByteBuffer? = mc.getOutputBuffer(idx)
                if (buf != null && info.size > 0) {
                    buf.position(info.offset); buf.limit(info.offset + info.size)
                    val bytes = ByteArray(info.size); buf.get(bytes)
                    deskDump?.let { out ->
                        out.write(bytes); out.flush()
                        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && ++frames % 30 == 0) log("desk: dumped $frames frames")
                        mc.releaseOutputBuffer(idx, false); continue
                    }
                    val nalus = splitNalus(bytes)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        // Config for WriteVideo's first-frame path: EXACTLY 00000001 SPS 00000001 PPS
                        // (normalized to 4-byte start codes; native caches it and pushes it until the
                        // lib reports the avcC header sent).
                        val sps = nalus.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1f) == 7 }
                        val pps = nalus.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1f) == 8 }
                        if (sps != null && pps != null) {
                            lastConfig = START + sps + START + pps
                            nativeSendVideo(lastConfig!!, 1)
                            log("codec config: SPS ${sps.size}B PPS ${pps.size}B -> cached for WriteVideo")
                        } else log("codec config without SPS/PPS? types=${nalus.map { it[0].toInt() and 0x1f }}")
                    } else {
                        // One VCL NALU per WriteVideo call, Annex-B (it rewrites the start code into a
                        // BE length itself). Skip SEI/AUD/param-set NALUs inside frames.
                        if (frames < 3) log("frame $frames NAL types=${nalus.map { it[0].toInt() and 0x1f }}")
                        for (n in nalus) {
                            val t = n[0].toInt() and 0x1f
                            if (t == 1 || t == 5) nativeSendVideo(START + n, 0)
                        }
                        if (++frames % 30 == 0) log("fed $frames frames (last ${bytes.size}B)")
                    }
                }
                mc.releaseOutputBuffer(idx, false)
            } catch (e: Throwable) { log("drain error: $e"); break }
        }
    }

    // ---- H.264 helpers: Annex-B (start codes) -> avcC / length-prefixed NALUs -----------------
    /** Split Annex-B bitstream into NAL units (without start codes). */
    private fun splitNalus(data: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var i = 0
        val n = data.size
        // find each start code (00 00 01 or 00 00 00 01)
        fun startCodeLen(p: Int): Int {
            if (p + 3 < n && data[p].toInt() == 0 && data[p + 1].toInt() == 0 && data[p + 2].toInt() == 0 && data[p + 3].toInt() == 1) return 4
            if (p + 2 < n && data[p].toInt() == 0 && data[p + 1].toInt() == 0 && data[p + 2].toInt() == 1) return 3
            return 0
        }
        // skip to first start code
        while (i < n && startCodeLen(i) == 0) i++
        while (i < n) {
            val sc = startCodeLen(i)
            if (sc == 0) { i++; continue }
            val start = i + sc
            var j = start
            while (j < n && startCodeLen(j) == 0) j++
            if (j > start) out.add(data.copyOfRange(start, j))
            i = j
        }
        return out
    }

    private val START = byteArrayOf(0, 0, 0, 1)   // 4-byte Annex-B start code (WriteVideo requires 4)

    /** Simple animated content so we can see motion on the car + keep frames flowing. */
    private class TestPatternView(ctx: Context) : View(ctx) {
        private val bg = Paint().apply { color = Color.rgb(16, 24, 48) }
        private val box = Paint().apply { color = Color.rgb(255, 128, 0) }
        private val text = Paint().apply { color = Color.WHITE; textSize = 48f; isAntiAlias = true }
        private val dot = Paint().apply { isAntiAlias = true }
        private var tx = -1f; private var ty = -1f; private var tDown = false; private var tCount = 0

        override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
            tx = e.x; ty = e.y
            tDown = e.actionMasked != android.view.MotionEvent.ACTION_UP && e.actionMasked != android.view.MotionEvent.ACTION_CANCEL
            if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) tCount++
            invalidate()
            return true
        }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            c.drawRect(0f, 0f, w, h, bg)
            val t = (System.currentTimeMillis() % 2000) / 2000f
            val bx = t * (w - 160f)
            c.drawRect(bx, h / 2 - 60f, bx + 160f, h / 2 + 60f, box)
            c.drawText("CarPlay phone  ${System.currentTimeMillis() / 1000 % 1000}", 24f, 64f, text)
            // Touch feedback: green dot while pressed, grey where the last touch lifted.
            if (tx >= 0f) {
                dot.color = if (tDown) Color.rgb(0, 220, 90) else Color.GRAY
                c.drawCircle(tx, ty, 40f, dot)
                c.drawText("touch #$tCount  ${tx.toInt()},${ty.toInt()}${if (tDown) "  DOWN" else ""}", 24f, h - 32f, text)
            } else {
                c.drawText("touch the screen", 24f, h - 32f, text)
            }
            // Redraw ourselves ~30 fps. (Invalidating the parent content view from animLoop did NOT
            // redraw this child under hardware rendering — every encoded frame was identical.)
            postInvalidateDelayed(33)
        }
    }
}
