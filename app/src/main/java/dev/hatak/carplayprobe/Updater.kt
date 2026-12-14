package dev.hatak.carplayprobe

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * In-app updater. Checks the public GitHub release for a newer APK and hands it to the system installer.
 *
 * The APK on GitHub is signed with the release key; Android only lets a download replace the install in
 * place when the signing key matches, so this updates real (release-signed) installs and the OS itself
 * refuses anything signed differently — a debug build on a test phone can't be updated this way (expected).
 * We never install silently: the user confirms in the system installer, and grants "Install unknown apps"
 * for this app once.
 */
object Updater {
    // Public distribution repo. Releases are tagged vX.Y.Z and carry a cp-bridge-X.Y.Z.apk asset.
    private const val REPO = "hatak30/cp-bridge"
    private const val API = "https://api.github.com/repos/$REPO/releases/latest"
    private const val UA = "CarPlayBridge-Updater"

    data class Release(
        val versionName: String,   // "0.2.4" (no leading v)
        val versionCode: Int,      // 204, same formula the build uses
        val apkUrl: String,
        val size: Long,
        val notes: String,
    )

    /** Parse "v0.2.4" / "0.2.4" to the build's versionCode (major*10000+minor*100+patch), or -1 if malformed. */
    private fun codeOf(tag: String): Int {
        val parts = tag.trim().trimStart('v', 'V').split(".")
        if (parts.size != 3) return -1
        val n = parts.map { it.toIntOrNull() ?: return -1 }
        return n[0] * 10000 + n[1] * 100 + n[2]
    }

    /** Fetch the latest GitHub release. Null on any error or if it has no APK asset. Call off the main thread. */
    fun fetchLatest(): Release? = runCatching {
        val c = (URL(API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", "application/vnd.github+json")
            connectTimeout = 15000; readTimeout = 15000
        }
        try {
            if (c.responseCode != 200) return null
            val o = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val tag = o.optString("tag_name")
            val code = codeOf(tag)
            if (code < 0) return null
            val assets = o.optJSONArray("assets") ?: return null
            var url: String? = null; var size = 0L
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name").endsWith(".apk")) {
                    url = a.optString("browser_download_url"); size = a.optLong("size"); break
                }
            }
            if (url.isNullOrEmpty()) return null
            Release(tag.trimStart('v', 'V'), code, url, size, o.optString("body"))
        } finally { c.disconnect() }
    }.getOrNull()

    // Debug-only: force the check to treat any fetched release as newer, so the update flow (banner,
    // notification, download, installer) can be exercised on a device even when installed == latest.
    @JvmField @Volatile var debugForceNewer = false

    fun isNewer(r: Release): Boolean =
        (BuildConfig.DEBUG && debugForceNewer) || r.versionCode > BuildConfig.VERSION_CODE

    /**
     * Download the APK into external-files/updates (cleans older ones first). [onProgress] reports
     * (bytesSoFar, totalBytes); total is -1 if unknown. Returns the file, or null on any error.
     */
    fun download(ctx: Context, r: Release, onProgress: (Long, Long) -> Unit): File? = runCatching {
        val dir = File(ctx.getExternalFilesDir(null), "updates").apply { mkdirs() }
        dir.listFiles { f -> f.name.endsWith(".apk") }?.forEach { it.delete() }
        val out = File(dir, "cp-bridge-${r.versionName}.apk")
        val c = (URL(r.apkUrl).openConnection() as HttpURLConnection).apply {
            setRequestProperty("User-Agent", UA)
            connectTimeout = 15000; readTimeout = 30000; instanceFollowRedirects = true
        }
        try {
            if (c.responseCode !in 200..299) return null
            val total = if (r.size > 0) r.size else c.contentLengthLong
            c.inputStream.use { inp ->
                out.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024); var sum = 0L; var n: Int
                    while (inp.read(buf).also { n = it } >= 0) {
                        o.write(buf, 0, n); sum += n; onProgress(sum, total)
                    }
                }
            }
            if (out.length() <= 0L) null else out
        } finally { c.disconnect() }
    }.getOrNull()

    /** Whether the OS currently lets this app install packages ("Install unknown apps" granted). */
    fun canInstall(ctx: Context): Boolean =
        runCatching { ctx.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    /** Open the system screen where the user grants this app "Install unknown apps". */
    fun requestInstallPermission(ctx: Context) {
        runCatching {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    /**
     * Install the downloaded APK via the PackageInstaller session API: streams the APK into a session and
     * commits it. The system then shows its standard confirm dialog (no app chooser) and enforces the
     * signing key; [InstallResultReceiver] launches that dialog and logs the result. Returns false only if
     * the session couldn't be created/committed (not for a user-cancelled install).
     */
    fun install(ctx: Context, apk: File): Boolean = runCatching {
        val pi = ctx.packageManager.packageInstaller
        val params = android.content.pm.PackageInstaller.SessionParams(
            android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val sid = pi.createSession(params)
        pi.openSession(sid).use { s ->
            apk.inputStream().use { input ->
                s.openWrite("cpb", 0, apk.length()).use { out -> input.copyTo(out); s.fsync(out) }
            }
            val intent = Intent(ctx, InstallResultReceiver::class.java).setAction(InstallResultReceiver.ACTION)
            val pending = android.app.PendingIntent.getBroadcast(ctx, sid, intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE)
            s.commit(pending.intentSender)
        }
        true
    }.getOrElse { android.util.Log.w("CarPlayProbe", "update: install() failed $it"); false }

    // ---- notification (B: on-check alert; C: background alert) ------------------------------------

    private const val CHANNEL = "updates"
    private const val NOTIF_ID = 4021

    private fun ensureChannel(ctx: Context) {
        val mgr = ctx.getSystemService(android.app.NotificationManager::class.java) ?: return
        if (mgr.getNotificationChannel(CHANNEL) != null) return
        mgr.createNotificationChannel(android.app.NotificationChannel(
            CHANNEL, "App updates", android.app.NotificationManager.IMPORTANCE_DEFAULT
        ).apply { description = "Tells you when a newer CarPlay Bridge is available." })
    }

    /**
     * Post (or update) a single "update available" notification. Tapping it opens the app, where the
     * Updates card / top banner offer the install. Safe to call repeatedly: it reuses one notification id,
     * so it never stacks. No-op if the release isn't newer or notifications are blocked.
     */
    fun notifyUpdate(ctx: Context, r: Release) {
        if (!isNewer(r)) return
        ensureChannel(ctx)
        val tap = android.app.PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        val n = androidx.core.app.NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_card_info)
            .setContentTitle("Update available")
            .setContentText("CarPlay Bridge ${r.versionName} is ready to install.")
            .setAutoCancel(true)
            .setContentIntent(tap)
            .build()
        runCatching { androidx.core.app.NotificationManagerCompat.from(ctx).notify(NOTIF_ID, n) }
    }

    fun clearNotification(ctx: Context) {
        runCatching { androidx.core.app.NotificationManagerCompat.from(ctx).cancel(NOTIF_ID) }
    }
}
