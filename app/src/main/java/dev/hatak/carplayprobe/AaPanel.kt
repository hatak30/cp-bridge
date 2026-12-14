package dev.hatak.carplayprobe

import android.content.Context
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout

/**
 * Android Auto extension: a side panel on the car screen showing the phone's own screen (MediaProjection,
 * as in mirror mode) next to Android Auto, e.g. Yanosik's speed-camera alerts beside Google Maps.
 * Android Auto is told the narrower size, so nothing of it is covered. Off by default; settings apply at
 * the next Start.
 */
object AaPanel {
    /** Panel width as a share of the car screen, dragged in the card. */
    const val MIN_FRACTION = 0.15f
    const val MAX_FRACTION = 0.5f
    enum class Side(val label: String) { LEFT("Left"), RIGHT("Right") }

    private const val PREFS = "aa_panel"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(ctx: Context) = prefs(ctx).getBoolean("enabled", false)
    fun setEnabled(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("enabled", on).apply()
    fun fraction(ctx: Context) = prefs(ctx).getFloat("fraction", 0.2f).coerceIn(MIN_FRACTION, MAX_FRACTION)
    fun setFraction(ctx: Context, f: Float) = prefs(ctx).edit().putFloat("fraction", f.coerceIn(MIN_FRACTION, MAX_FRACTION)).apply()
    /** The panel's width in car pixels for [fraction]: multiples of 16, friendlier to the codec blocks. */
    fun panelWidth(carW: Int, fraction: Float) = (carW * fraction).toInt() / 16 * 16
    fun side(ctx: Context) = runCatching { Side.valueOf(prefs(ctx).getString("side", null)!!) }.getOrDefault(Side.RIGHT)
    fun setSide(ctx: Context, s: Side) = prefs(ctx).edit().putString("side", s.name).apply()

    // Car-screen layout of the running session (pixels of the car screen). panelW == 0: no panel, Android
    // Auto has the whole width. Read by CarTouch to route each touch.
    @Volatile var aaX = 0; private set
    @Volatile var aaW = 0; private set
    @Volatile var panelX = 0; private set
    @Volatile var panelW = 0; private set
    /** Where the current touch (DOWN until UP) goes, so a drag never jumps between the two. */
    @Volatile var touchInPanel = false

    /**
     * Decide this session's layout for a [carW]-wide screen. The panel needs the screen-capture consent;
     * without it Android Auto gets the whole width.
     */
    fun plan(ctx: Context, carW: Int) {
        val on = enabled(ctx) && MirrorSource.ready
        val pw = if (on) panelWidth(carW, fraction(ctx)) else 0
        panelW = pw
        aaW = carW - pw
        if (side(ctx) == Side.LEFT) { panelX = 0; aaX = pw } else { aaX = 0; panelX = aaW }
        LogBus.log("aa-panel: " + if (pw == 0) "off (enabled=${enabled(ctx)}, capture=${MirrorSource.ready})"
                   else "phone panel ${pw}px on the ${side(ctx).label.lowercase()}, Android Auto ${aaW}px")
    }

    fun inPanel(x: Float) = panelW > 0 && x >= panelX && x < panelX + panelW

    /** Car-screen content: Android Auto's view, plus the phone panel when [plan] made room for one. */
    fun content(ctx: Context, aa: View, carH: Int): View {
        if (panelW == 0) return aa
        return FrameLayout(ctx).apply {
            setBackgroundColor(Color.BLACK)
            addView(aa, FrameLayout.LayoutParams(aaW, carH).apply { leftMargin = aaX })
            addView(PhoneView(ctx, panelW, carH), FrameLayout.LayoutParams(panelW, carH).apply { leftMargin = panelX })
        }
    }

    /** The phone's screen, letterboxed into the panel by the system (MirrorSource's display is panel-sized). */
    private class PhoneView(ctx: Context, private val w: Int, private val h: Int) : FrameLayout(ctx),
        TextureView.SurfaceTextureListener {
        private val texture = TextureView(ctx)
        private var surface: Surface? = null

        init {
            setBackgroundColor(Color.rgb(12, 12, 14))
            texture.surfaceTextureListener = this
            addView(texture, LayoutParams(w, h))
        }

        override fun onSurfaceTextureAvailable(st: SurfaceTexture, sw: Int, sh: Int) {
            st.setDefaultBufferSize(w, h)
            val s = Surface(st).also { surface = it }
            if (!MirrorSource.attach(context, s, w, h)) LogBus.log("aa-panel: screen capture not available")
        }
        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, sw: Int, sh: Int) {}
        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
            MirrorSource.detach()
            surface?.release(); surface = null
            return true
        }
        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
    }
}
