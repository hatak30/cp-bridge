package dev.hatak.carplayprobe

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * App log: logcat + a session file (files/logs) + live listeners. Always on in debug builds. In release it
 * is off by default ([enabled] false: every call returns at once), but the user can turn it on from the Logs
 * card — persisted via [setEnabled] — so a session can be captured and emailed to support without needing a
 * special debug build.
 */
object LogBus {
    const val TAG = "CarPlayProbe"
    // Debug: always on. Release: follows the user's persisted toggle (loaded in [init], set by [setEnabled]).
    @Volatile private var runtimeEnabled = false
    val enabled: Boolean get() = BuildConfig.DEBUG || runtimeEnabled

    private const val PREFS = "logbus"
    private const val KEY_ENABLED = "enabled"

    /** Whether the user has turned logging on (release). Debug is always on regardless. */
    fun isUserEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    /** Turn session logging on/off at runtime (release). Persists and opens/closes the log file at once. */
    @Synchronized
    fun setEnabled(context: Context, on: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, on).apply()
        runtimeEnabled = on
        if (on) init(context) else closeFiles()
    }

    @Synchronized
    private fun closeFiles() {
        runCatching { writer?.flush(); writer?.close() }; writer = null
        runCatching { hidWriter?.flush(); hidWriter?.close() }; hidWriter = null
    }

    private const val MAX_BUFFER_CHARS = 400_000
    // Size-based rotation for each file on disk (session log and HID capture). Keeps a single long drive
    // from producing an unbounded file (and an oversized "Send logs" attachment): at [ROLL_BYTES] the file
    // rolls over to a ".1" backup (one backup kept) and a fresh file starts, so we always retain the most
    // recent ~5-10 MB — including the end of the drive, where a late failure shows up. The live on-screen
    // log is unaffected.
    private const val ROLL_BYTES = 5L * 1024 * 1024
    private var fileBytes = 0L
    private var hidBytes = 0L

    fun interface Listener {
        fun onLine(line: String)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val buffer = StringBuilder()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var writer: FileWriter? = null
    private var hidWriter: FileWriter? = null
    private var hidFile: File? = null

    var logFile: File? = null
        private set

    @Synchronized
    fun init(context: Context) {
        // Release: pick up the user's persisted toggle so logging resumes across launches.
        if (!BuildConfig.DEBUG) runtimeEnabled = isUserEnabled(context)
        if (!enabled || writer != null) return
        val dir = context.applicationContext.getExternalFilesDir("logs") ?: File(context.filesDir, "logs")
        dir.mkdirs()
        // One file per process (= per car session): keep the newest 30.
        runCatching {
            for (p in listOf("session-", "hid-"))
                dir.listFiles { f -> f.name.startsWith(p) }?.sortedByDescending { it.name }?.drop(29)?.forEach { it.delete() }
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "session-$stamp.log")
        logFile = file
        hidFile = File(dir, "hid-$stamp.txt")
        fileBytes = 0L; hidBytes = 0L
        writer = try {
            FileWriter(file, true)
        } catch (e: Exception) {
            Log.e(TAG, "Cannot open log file ${file.absolutePath}", e)
            null
        }
    }

    /**
     * Roll [file] over: close nothing here (caller already closed the writer), drop any existing ".1"
     * backup, rename the full file to "<name>.1", and open a fresh writer on the original path. Returns the
     * new writer, or null if the file couldn't be reopened (caller then lazily reopens in append mode).
     */
    private fun roll(file: File?): FileWriter? {
        file ?: return null
        runCatching {
            val bak = File(file.parentFile, file.name + ".1")
            if (bak.exists()) bak.delete()
            file.renameTo(bak)
        }
        return runCatching { FileWriter(file, false) }.getOrNull()
    }

    /**
     * Every HID report from the car, one line each ("<seconds of day> <device> <uuid> <hex>"), in hid-<stamp>.txt
     * next to the session log — the exact input of a drive, for the fake car to replay
     * (tools/fakecar/trace_from_log.py). The session log keeps only a sample of the touch reports.
     */
    @Synchronized
    fun hid(device: String, uuid: String, report: ByteArray) {
        if (!enabled) return
        val f = hidFile ?: return
        val w = hidWriter ?: runCatching { FileWriter(f, true) }.getOrNull()?.also { hidWriter = it } ?: return
        val c = java.util.Calendar.getInstance()
        val s = c.get(java.util.Calendar.HOUR_OF_DAY) * 3600 + c.get(java.util.Calendar.MINUTE) * 60 + c.get(java.util.Calendar.SECOND)
        val hex = report.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val line = "%d.%03d %s %s %s\n".format(Locale.US, s, c.get(java.util.Calendar.MILLISECOND), device.replace(' ', '_'), uuid, hex)
        runCatching {
            w.write(line); w.flush()
            hidBytes += line.length
            if (hidBytes >= ROLL_BYTES) {
                w.flush(); w.close()
                hidWriter = roll(hidFile)   // null on failure: next call lazily reopens in append mode
                hidBytes = 0L
            }
        }
    }

    fun log(message: String) {
        logLines(listOf(message))
    }

    fun error(prefix: String, t: Throwable) {
        log("$prefix: ${t.javaClass.name}: ${t.message}")
    }

    fun logLines(messages: List<String>) {
        if (!enabled) return
        val lines = synchronized(this) {
            val stamp = timeFormat.format(Date())
            val formatted = messages.map { "$stamp $it" }
            for (line in formatted) {
                Log.i(TAG, line)
                buffer.append(line).append('\n')
                writer?.let { w ->
                    try {
                        w.write(line)
                        w.write("\n")
                        fileBytes += line.length + 1
                        if (fileBytes >= ROLL_BYTES) {
                            w.flush(); w.close()
                            writer = roll(logFile)
                            fileBytes = 0L
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Log file write failed", e)
                    }
                }
            }
            try {
                writer?.flush()
            } catch (_: Exception) {
            }
            if (buffer.length > MAX_BUFFER_CHARS) {
                buffer.delete(0, buffer.length - MAX_BUFFER_CHARS)
            }
            formatted
        }
        if (listeners.isEmpty()) return
        mainHandler.post {
            for (line in lines) {
                listeners.forEach { it.onLine(line) }
            }
        }
    }

    @Synchronized
    fun snapshot(): String = buffer.toString()

    @Synchronized
    fun clear() {
        buffer.setLength(0)
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }
}
