package dev.hatak.carplayprobe

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import kotlin.math.sqrt

/**
 * Phone media audio -> the car's CarPlay main-audio channel.
 *
 * Root-free: AudioPlaybackCapture (rides the screen-capture MediaProjection, needs RECORD_AUDIO)
 * captures what apps play (media/game/unknown usages; apps can opt out, navigation prompts can't
 * be captured). PCM 48 kHz / 16-bit / stereo = the CarPlay media default (AirPlay format 0x8000),
 * pushed in 10 ms blocks to native -> AirPlayReceiverSessionWriteAudio(session, MainAudio=100, ...).
 */
object AudioCapture {
    // The engine session's handle (NativeEngine): audio out and the car mic go to it; 0 = no session.
    @Volatile @JvmStatic var engineHandle: Long = 0L

    @JvmStatic fun nativeSendAudio(pcm: ByteArray, len: Int, frames: Int): Int {
        // No engine session: nothing takes the audio.
        val h = engineHandle
        return if (h != 0L) NativeEngine.sendAudio(h, pcm, frames) else -1
    }
    // The car's media PCM rate: the engine's fixed media format (AAC-LC 44.1 kHz, the BMW's).
    @JvmStatic fun nativeAudioRate(): Int = NativeEngine.MEDIA_RATE
    // The car mic: our engine's session, or nothing (no session).
    @JvmStatic fun nativeStartCarMicReceive() { val h = engineHandle; if (h != 0L) NativeEngine.startMic(h) else throw IllegalStateException("no CarPlay session") }
    @JvmStatic fun nativeStopCarMicReceive() { val h = engineHandle; if (h != 0L) NativeEngine.stopMic(h) }
    @JvmStatic fun nativeReadCarMic(out: ByteArray): Int { val h = engineHandle; return if (h != 0L) NativeEngine.readMic(h, out) else 0 }
    @JvmStatic fun nativeCarMicFormat(): IntArray { val h = engineHandle; return if (h != 0L) NativeEngine.carMicFormat(h) else intArrayOf(0x08000000, 24000, 1) }

    @Volatile private var rate = 48_000
    private val framesPerBlock get() = rate / 100        // 10 ms
    private val bytesPerBlock get() = framesPerBlock * 4  // stereo s16

    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile var sendToCar = true                           // false = level-meter only (desk test)
    @Volatile private var carAccepted = false

    private fun log(m: String) = LogBus.log("audio: $m")

    @SuppressLint("MissingPermission")   // RECORD_AUDIO is requested by MainActivity before Start
    fun start(projection: MediaProjection) {
        if (running) return
        rate = try { nativeAudioRate() } catch (_: Throwable) { 48_000 }
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuf, bytesPerBlock * 8))
                .setAudioPlaybackCaptureConfig(config)
                .build()
        } catch (e: Throwable) { log("capture setup failed: $e"); return }
        running = true
        thread = Thread({ loop(rec) }, "carplay-audio").also { it.start() }
        log("capturing phone media audio $rate Hz stereo (send to car: $sendToCar)")
    }

    fun stop() {
        running = false
        thread?.join(500)
        thread = null
    }

    private fun loop(rec: AudioRecord) {
        val buf = ByteArray(bytesPerBlock)
        val frames = framesPerBlock
        var blocks = 0L
        var sumSq = 0.0; var n = 0
        try {
            rec.startRecording()
            while (running) {
                var off = 0
                while (off < buf.size && running) {
                    val r = rec.read(buf, off, buf.size - off)
                    if (r <= 0) { if (r < 0) log("read error $r"); break }
                    off += r
                }
                if (off < buf.size) continue
                // Level meter (RMS over ~1 s) so desk tests can tell silence from sound.
                var i = 0
                while (i < buf.size) {
                    val s = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xff)).toShort().toDouble()
                    sumSq += s * s; n++; i += 2
                }
                if (sendToCar) {
                    val rc = nativeSendAudio(buf, buf.size, frames)
                    if (blocks % 500 == 0L) log("block $blocks -> car audio rc=$rc" + when (rc) { -2 -> " (stream not ready)"; -3 -> " (no AudioStream api)"; -1 -> " (no session/channel)"; -4 -> " (car audio stream not started)"; -5 -> " (car audio stream has no input callback)"; else -> "" })
                    // Mute the phone only once the car really takes audio (else keep phone sound).
                    if (rc == 0 && !carAccepted) {
                        carAccepted = true
                        log("car accepted audio — playing through the car")
                        AppRestart.appContext?.let { PhoneVolume.muteForCar(it) }
                    }
                }
                if (++blocks % 100 == 0L) {
                    val rms = sqrt(sumSq / maxOf(n, 1))
                    log("level rms=${rms.toInt()} (blocks $blocks)")
                    sumSq = 0.0; n = 0
                }
            }
        } catch (e: Throwable) {
            log("capture loop error: $e")
        } finally {
            try { rec.stop() } catch (_: Throwable) {}
            rec.release()
            log("capture stopped")
        }
    }
}
