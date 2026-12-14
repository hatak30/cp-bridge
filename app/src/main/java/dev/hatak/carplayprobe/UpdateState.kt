package dev.hatak.carplayprobe

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * App-wide, Compose-observable state for the in-app updater, shared by the top banner (A) and the Updates
 * card so the two can't desync. A check also posts a system notification when it finds a newer version (B).
 * The background worker (C) uses [Updater] directly and doesn't touch this (it runs without Compose).
 */
object UpdateState {
    var checking by mutableStateOf(false); private set
    var checked by mutableStateOf(false); private set
    var latest by mutableStateOf<Updater.Release?>(null); private set
    var failed by mutableStateOf(false); private set

    var downloading by mutableStateOf(false); private set
    var progress by mutableFloatStateOf(0f); private set
    var note by mutableStateOf<String?>(null); private set

    val updateAvailable: Boolean get() = latest?.let { Updater.isNewer(it) } == true

    private val scope = CoroutineScope(Dispatchers.Main)

    /** Check GitHub for the latest release. [notify] posts the system notification on a newer version (B). */
    fun check(ctx: Context, notify: Boolean = true) {
        if (checking) return
        checking = true; failed = false; note = null
        val app = ctx.applicationContext
        scope.launch {
            val r = withContext(Dispatchers.IO) { Updater.fetchLatest() }
            latest = r
            checked = true; checking = false
            if (r == null) failed = true
            else if (notify && Updater.isNewer(r)) Updater.notifyUpdate(app, r)
        }
    }

    /** Download the latest APK and hand it to the system installer. Shared by the banner and the card. */
    fun downloadAndInstall(ctx: Context) {
        val r = latest ?: return
        if (downloading) return
        if (!Updater.canInstall(ctx)) {
            note = "Allow “Install unknown apps” for CarPlay Bridge, then tap Install again."
            Updater.requestInstallPermission(ctx); return
        }
        downloading = true; progress = 0f; note = null
        val app = ctx.applicationContext
        scope.launch {
            android.util.Log.i("CarPlayProbe", "update: download start ${r.apkUrl}")
            val file = withContext(Dispatchers.IO) {
                Updater.download(app, r) { sum, total -> if (total > 0) progress = (sum.toFloat() / total).coerceIn(0f, 1f) }
            }
            downloading = false
            android.util.Log.i("CarPlayProbe", "update: download done file=${file?.absolutePath} size=${file?.length()}")
            when {
                file == null -> note = "Download failed. Try again."
                !Updater.install(ctx, file) -> { note = "Couldn't open the installer."; android.util.Log.w("CarPlayProbe", "update: installer did not launch") }
                else -> { Updater.clearNotification(app); android.util.Log.i("CarPlayProbe", "update: installer launched") }
            }
        }
    }

    /** Debug-only one-shot for on-device testing: fetch, force "newer", post the notification, and
     *  optionally download+install — all logged under tag CarPlayProbe. Drives the banner via [latest]. */
    fun debugRun(ctx: Context, install: Boolean) {
        Updater.debugForceNewer = true
        val app = ctx.applicationContext
        scope.launch {
            android.util.Log.i("CarPlayProbe", "update: fetch start")
            val r = withContext(Dispatchers.IO) { Updater.fetchLatest() }
            android.util.Log.i("CarPlayProbe", "update: fetch result version=${r?.versionName} url=${r?.apkUrl} size=${r?.size}")
            latest = r; checked = true
            if (r == null) { failed = true; return@launch }
            Updater.notifyUpdate(app, r)
            android.util.Log.i("CarPlayProbe", "update: notified; updateAvailable=$updateAvailable")
            if (install) downloadAndInstall(ctx)
        }
    }
}
