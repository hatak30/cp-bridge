package dev.hatak.carplayprobe

import android.content.Context
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import android.widget.TextView
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Android Auto mode content for the car screen: decodes Android Auto's H.264 (from [AndroidAutoHU])
 * into a TextureView inside our Presentation, which [ScreenEncoder] already encodes for CarPlay.
 *
 * AA renders 1280x720 (or 800x480 / 1080p) and, for a wide car screen, draws its UI in a band in
 * the middle (e.g. 1280x480 at rows 120..600 for margins 0,240). The TextureView is sized to the
 * full AA frame and shifted so exactly that band fills the car screen.
 */
class AaVideoView(ctx: Context, private val carW: Int, private val carH: Int) : FrameLayout(ctx),
    TextureView.SurfaceTextureListener {

    private val texture = TextureView(ctx)
    private val hint = TextView(ctx).apply {
        setTextColor(Color.WHITE); textSize = 22f; gravity = Gravity.CENTER
        text = "Waiting for Android Auto…\n(Android Auto ⋮ menu → Start head unit server)"
    }
    @Volatile private var running = true
    private var codec: MediaCodec? = null
    private var feeder: Thread? = null
    private var drainer: Thread? = null

    init {
        setBackgroundColor(Color.BLACK)
        addView(hint, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        texture.surfaceTextureListener = this
        layoutTexture(AndroidAutoHU.videoWidth.takeIf { it > 0 } ?: 1280, AndroidAutoHU.videoHeight.takeIf { it > 0 } ?: 720,
            AndroidAutoHU.marginX, AndroidAutoHU.marginY)
        addView(texture)
        AndroidAutoHU.videoListener = { w, h, mx, my -> post { layoutTexture(w, h, mx, my) } }
    }

    /** Full AA frame w x h; its UI band is (w - mx) x (h - my), centered. Map that band onto the car. */
    private fun layoutTexture(w: Int, h: Int, mx: Int, my: Int) {
        val bandW = (w - mx).coerceAtLeast(1); val bandH = (h - my).coerceAtLeast(1)
        val sx = carW.toFloat() / bandW; val sy = carH.toFloat() / bandH
        texture.layoutParams = LayoutParams(w, h)
        texture.pivotX = 0f; texture.pivotY = 0f
        texture.scaleX = sx; texture.scaleY = sy
        texture.translationX = -(mx / 2f) * sx
        texture.translationY = -(my / 2f) * sy
        LogBus.log("aa-video: AA frame ${w}x$h band ${bandW}x$bandH -> car ${carW}x$carH")
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
        val surface = Surface(st)
        feeder = Thread({ decodeLoop(surface) }, "aa-decode").also { it.start() }
    }
    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { release(); return true }
    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}

    fun release() {
        running = false
        AndroidAutoHU.videoSink = null
        AndroidAutoHU.videoListener = null
        feeder?.interrupt()
        try { codec?.stop(); codec?.release() } catch (_: Throwable) {}
        codec = null
    }

    // Screen-lag diagnostics (debug builds): once a second, frames in / to the decoder / rendered, the queue
    // depth and the longest wait in it, and frames the decoder was too busy to take (dropped).
    private val statIn = java.util.concurrent.atomic.AtomicInteger()
    private val statRendered = java.util.concurrent.atomic.AtomicInteger()
    private var statDecoded = 0; private var statBusy = 0; private var statMaxDepth = 0; private var statMaxWaitMs = 0L
    private var statAt = System.nanoTime()
    private fun lagStats(depth: Int) {
        if (!BuildConfig.DEBUG) return
        val now = System.nanoTime()
        if (now - statAt < 1_000_000_000L) return
        statAt = now
        val inN = statIn.getAndSet(0); val rendered = statRendered.getAndSet(0)
        if (inN > 0 || rendered > 0 || depth > 0)
            LogBus.log("aa-video lag: in $inN, decoded $statDecoded, rendered $rendered, queue $depth (max $statMaxDepth), " +
                "longest wait ${statMaxWaitMs} ms, decoder-busy drops $statBusy")
        statDecoded = 0; statBusy = 0; statMaxDepth = 0; statMaxWaitMs = 0
    }

    private fun decodeLoop(surface: Surface) {
        val queue = LinkedBlockingQueue<Pair<Long, ByteArray>>(120)
        // The config (SPS+PPS) arrives once, as AA's first frame; keep it so a late decoder can start.
        var config: ByteArray? = null
        AndroidAutoHU.videoSink = { au ->
            if (nalType(au) == 7) config = au
            statIn.incrementAndGet()
            if (!queue.offer(System.nanoTime() to au)) { queue.clear(); LogBus.log("aa-video: decoder behind, dropped queued frames") }
        }
        var started = false
        var frames = 0
        try {
            while (running) {
                lagStats(queue.size)
                val (queuedAt, au) = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                if (queue.size + 1 > statMaxDepth) statMaxDepth = queue.size + 1
                val waited = (System.nanoTime() - queuedAt) / 1_000_000
                if (waited > statMaxWaitMs) statMaxWaitMs = waited
                val type = nalType(au)
                if (!started) {
                    val cfg = config ?: continue          // need SPS/PPS first
                    if (type != 5 && type != 7) continue    // then start on a keyframe
                    val w = AndroidAutoHU.videoWidth.takeIf { it > 0 } ?: 1280
                    val h = AndroidAutoHU.videoHeight.takeIf { it > 0 } ?: 720
                    val mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    mc.configure(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h), surface, null, 0)
                    mc.start()
                    codec = mc
                    drainer = Thread({ drainLoop(mc) }, "aa-decode-out").also { it.start() }
                    queueInput(mc, cfg, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                    started = true
                    post { hint.visibility = GONE }
                    LogBus.log("aa-video: decoder up ${w}x$h")
                    if (type == 7) continue
                }
                if (type == 7) { queueInput(codec ?: break, au, MediaCodec.BUFFER_FLAG_CODEC_CONFIG); continue }
                queueInput(codec ?: break, au, if (type == 5) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                if (++frames % 300 == 0) LogBus.log("aa-video: decoded $frames frames")
            }
        } catch (_: InterruptedException) {
        } catch (e: Throwable) {
            LogBus.log("aa-video: decode error: $e")
        }
    }

    private fun queueInput(mc: MediaCodec, au: ByteArray, flags: Int) {
        val idx = mc.dequeueInputBuffer(100_000)
        if (idx < 0) { statBusy++; return }   // decoder busy: drop this AU (next keyframe recovers)
        statDecoded++
        val buf = mc.getInputBuffer(idx) ?: return
        buf.clear(); buf.put(au)
        mc.queueInputBuffer(idx, 0, au.size, System.nanoTime() / 1000, flags)
    }

    private fun drainLoop(mc: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            try {
                val idx = mc.dequeueOutputBuffer(info, 100_000)
                if (idx >= 0) { mc.releaseOutputBuffer(idx, true); statRendered.incrementAndGet() }   // render to the TextureView
            } catch (_: Throwable) { break }
        }
    }

    /** NAL type of the first NALU after an Annex-B start code. */
    private fun nalType(au: ByteArray): Int {
        val i = when {
            au.size > 4 && au[0].toInt() == 0 && au[1].toInt() == 0 && au[2].toInt() == 0 && au[3].toInt() == 1 -> 4
            au.size > 3 && au[0].toInt() == 0 && au[1].toInt() == 0 && au[2].toInt() == 1 -> 3
            else -> return -1
        }
        return au[i].toInt() and 0x1f
    }
}
