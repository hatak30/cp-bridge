package dev.hatak.carplayprobe

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat

/**
 * The car's microphone -> Android Auto's Assistant (AA mode).
 *
 * On the voice button we ask the car for its mic over CarPlay (speech = phone, recognizing, on the
 * speechRecognition channel; native startCarMicReceive). The car's packets are decrypted by the CarPlay
 * lib; native hooks queue each authenticated plaintext payload. Here we decode it (the BMW advertises
 * AAC-ELD 16/24 kHz mono, 480-sample frames; raw PCM handled too), resample to the rate Android Auto
 * opened its mic at, and push it into the head unit's mic (AndroidAutoHU.micPush).
 * No phone-mic fallback on purpose: if nothing arrives, Assistant hears silence and the indicator says so.
 */
object CarMic {
    private const val FOURCC_AAC_ELD = 0x61616365   // 'aace'
    private const val FOURCC_LPCM = 0x6c70636d      // 'lpcm'

    @Volatile var running = false; private set
    @Volatile private var thread: Thread? = null
    @Volatile var packets = 0L; private set
    @Volatile var decodedBytes = 0L; private set
    @Volatile var formatNote = ""; private set
    @Volatile var outRate = 16_000          // Android Auto's mic rate (mic_init)

    private fun log(m: String) = LogBus.log("carmic: $m")

    // start/stop come from the AA callback thread and the CarPlay callback thread — never interleave them.
    @Volatile private var gen = 0   // one loop per start: a slow old loop (join timed out) stops itself

    @Synchronized fun start() {
        if (running) return
        running = true
        val my = ++gen
        finished.set(false); micClosedAt = 0L; replyAfterClose = false; replyQueue.clear(); onDone = null
        synchronized(replyPending) { replyPending.reset(); replyResampler.reset() }
        packets = 0; decodedBytes = 0; formatNote = ""
        runCatching { AudioCapture.nativeStartCarMicReceive() }.onFailure { log("no CarPlay session: $it"); running = false; return }
        log("asking the car for its microphone")
        thread = Thread({ loop(my) }, "car-mic").also { it.start() }
    }

    @Synchronized fun stop() {
        if (!running) return
        running = false
        thread?.join(500); thread = null
        finishNative()
    }

    // --- AA voice audio while the mic is open (listening chimes) goes out on the two-way speech stream ---
    // (The spoken reply comes after AA closes the mic; the car didn't play it on this stream, car test
    // 151214, so the session now ends at mic close and the reply goes to the music stream.)
    private val replyQueue = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()
    private val replyPending = java.io.ByteArrayOutputStream()
    private val replyResampler = Resampler()
    @Volatile private var micClosedAt = 0L
    @Volatile private var lastReplyAt = 0L
    @Volatile private var replyAfterClose = false
    @Volatile private var onDone: (() -> Unit)? = null
    private val finished = java.util.concurrent.atomic.AtomicBoolean(false)

    /** AA voice audio (Assistant reply, chimes) while the speech stream is up. False = not taken. */
    fun pushReply(pcm: ByteArray, rate: Int, ch: Int): Boolean {
        if (!running) return false
        if (rate <= 0 || ch <= 0) return true
        synchronized(replyPending) {
            val mono = replyResampler.toMono(pcm, pcm.size, ch, rate, 24_000)
            replyPending.write(mono)
            val all = replyPending.toByteArray()
            var off = 0
            while (all.size - off >= 960) { replyQueue.add(all.copyOfRange(off, off + 960)); off += 960 }
            replyPending.reset(); replyPending.write(all, off, all.size - off)
        }
        lastReplyAt = android.os.SystemClock.elapsedRealtime()
        if (micClosedAt != 0L) replyAfterClose = true
        return true
    }

    private fun finishNative() {
        if (!finished.compareAndSet(false, true)) return
        runCatching { AudioCapture.nativeStopCarMicReceive() }
        log("stopped after $packets packets, ${decodedBytes / 1024} KB decoded" +
            if (replyAfterClose) ", reply sent on the speech stream" else "")
        val d = onDone; onDone = null
        d?.invoke()
    }


    private fun loop(my: Int) {
        val pkt = ByteArray(4096)
        var codec: MediaCodec? = null
        var pcmRate = 0; var pcmCh = 1; var raw = false; var frame480 = true
        val resampler = Resampler()
        val info = MediaCodec.BufferInfo()
        // A real iPhone sends audio on the (two-way) speechRecognition stream during Siri; the car may
        // wait for our packets before streaming its mic. Send 20 ms of silence every 20 ms, as PCM at the
        // speech stream's rate (24 kHz mono: we ask for AAC-ELD 24k; the lib encodes).
        val silence = ByteArray(960)
        var nextSilence = System.nanoTime(); var silenceSent = 0L
        try {
            while (running && gen == my) {
                if (System.nanoTime() >= nextSilence) {
                    val block = replyQueue.poll() ?: silence
                    val rc = runCatching { AudioCapture.nativeSendAudio(block, block.size, 480) }.getOrDefault(-99)
                    if (silenceSent++ % 100 == 0L) log("silence block $silenceSent -> car speech stream rc=$rc")
                    nextSilence += 20_000_000L
                }
                val n = AudioCapture.nativeReadCarMic(pkt)
                if (n <= 0) { drain(codec, info, resampler, pcmRate, pcmCh); Thread.sleep(5); continue }
                packets++
                if (packets <= 3) log("packet #$packets: $n B, head ${pkt.take(minOf(n, 8)).joinToString(" ") { "%02x".format(it) }}")
                if (codec == null && !raw) {
                    val f = AudioCapture.nativeCarMicFormat()   // [fourcc, rate, ch] from the lib's decoder setup
                    pcmRate = if (f[1] > 0) f[1] else 24_000
                    pcmCh = if (f[2] > 0) f[2] else 1
                    raw = f[0] == FOURCC_LPCM
                    formatNote = "(${if (raw) "PCM" else "AAC-ELD"} $pcmRate Hz x$pcmCh${if (f[0] == 0) ", guessed" else ""})"
                    log("car mic format $formatNote")
                    if (!raw) codec = eldDecoder(pcmRate, pcmCh, frame480)
                }
                // Apple's AAC-ELD uses 480-sample frames; if a dozen packets decode to nothing, the
                // frame length is the other one (512) — rebuild the decoder (the flag is in the ASC).
                if (!raw && packets == 12L && decodedBytes == 0L) {
                    frame480 = !frame480
                    log("no PCM from 11 packets — retrying with ${if (frame480) 480 else 512}-sample frames")
                    runCatching { codec?.stop(); codec?.release() }
                    codec = eldDecoder(pcmRate, pcmCh, frame480)
                }
                if (raw) {
                    deliver(pkt, n, pcmRate, pcmCh, resampler)
                } else codec?.let { c ->
                    val idx = c.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        c.getInputBuffer(idx)!!.apply { clear(); put(pkt, 0, n) }
                        c.queueInputBuffer(idx, 0, n, packets * 20_000, 0)
                    }
                    drain(c, info, resampler, pcmRate, pcmCh)
                }
            }
        } catch (e: Throwable) {
            log("loop error: $e")
        } finally {
            runCatching { codec?.stop(); codec?.release() }
            // Died on its own (decoder error...): don't leave `running` set — that gates music off and
            // fills replyQueue with nobody draining it. (A normal stop() cleared running first.)
            if (running && gen == my) synchronized(this) {
                if (running && gen == my) { running = false; thread = null; finishNative() }
            }
        }
    }

    private fun drain(c: MediaCodec?, info: MediaCodec.BufferInfo, rs: Resampler, rate: Int, ch: Int) {
        c ?: return
        while (true) {
            val o = c.dequeueOutputBuffer(info, 0)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { log("decoder output ${c.outputFormat}"); continue }
            if (o < 0) return
            val b = c.getOutputBuffer(o)!!
            val bytes = ByteArray(info.size); b.position(info.offset); b.get(bytes)
            c.releaseOutputBuffer(o, false)
            deliver(bytes, bytes.size, rate, ch, rs)
        }
    }

    private fun deliver(pcm: ByteArray, n: Int, rate: Int, ch: Int, rs: Resampler) {
        decodedBytes += n
        val mono = rs.toMono(pcm, n, ch, rate, outRate)
        AndroidAutoHU.micPush(mono, mono.size)
    }

    // AAC-ELD AudioSpecificConfig: AOT 39 (escape 31 + 7), freq index, channels,
    // ELDSpecificConfig: frameLengthFlag (1 = 480, 0 = 512), 3 resilience flags 0, ldSbrPresent 0, ELDEXT_TERM.
    internal fun eldDecoder(rate: Int, ch: Int, frame480: Boolean = true): MediaCodec {
        val idx = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000).indexOf(rate).let { if (it < 0) 6 else it }
        var bits = 0L; var nb = 0
        fun put(v: Int, w: Int) { bits = (bits shl w) or (v.toLong() and ((1L shl w) - 1)); nb += w }
        put(31, 5); put(39 - 32, 6); put(idx, 4); put(ch, 4); put(if (frame480) 1 else 0, 1); put(0, 3); put(0, 1); put(0, 4)
        val pad = (8 - nb % 8) % 8; bits = bits shl pad; nb += pad
        val asc = ByteArray(nb / 8) { i -> (bits shr (nb - 8 * (i + 1))).toByte() }
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, ch).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectELD)
            setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(asc))
        }
        log("AAC-ELD decoder, ASC ${asc.joinToString("") { "%02x".format(it) }}")
        return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply { configure(fmt, null, null, 0); start() }
    }

    /**
     * Desk test (no car): encode 1 s of 440 Hz with Android's AAC-ELD encoder at [rate] mono, show its
     * AudioSpecificConfig next to ours, decode the frames with OUR decoder config, report the RMS.
     */
    fun selfTest(rate: Int = 24_000): String {
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        enc.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectELD)
            setInteger(MediaFormat.KEY_BIT_RATE, 32_000)
        }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()
        val frames = mutableListOf<ByteArray>(); var encCsd = ""
        val info = MediaCodec.BufferInfo()
        val total = rate; var fed = 0; var t = 0.0
        while (frames.size < 60) {
            if (fed < total) {
                val i = enc.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    val b = enc.getInputBuffer(i)!!; b.clear()
                    val n = minOf(b.remaining() / 2, 1024, total - fed)
                    for (k in 0 until n) { b.putShort((Math.sin(t) * 8000).toInt().toShort()); t += 2 * Math.PI * 440 / rate }
                    fed += n
                    enc.queueInputBuffer(i, 0, n * 2, fed * 1_000_000L / rate, if (fed >= total) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                }
            }
            val o = enc.dequeueOutputBuffer(info, 10_000)
            if (o >= 0) {
                val b = enc.getOutputBuffer(o)!!; val d = ByteArray(info.size); b.position(info.offset); b.get(d)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) encCsd = d.joinToString("") { "%02x".format(it) } else if (d.isNotEmpty()) frames.add(d)
                enc.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        }
        enc.stop(); enc.release()
        val dec = eldDecoder(rate, 1, frame480 = false)   // Android's encoder makes 512-sample frames
        var sumSq = 0.0; var n = 0L; var outBytes = 0
        for ((k, f) in frames.withIndex()) {
            val i = dec.dequeueInputBuffer(10_000)
            if (i >= 0) { dec.getInputBuffer(i)!!.apply { clear(); put(f) }; dec.queueInputBuffer(i, 0, f.size, k * 20_000L, 0) }
            while (true) {
                val o = dec.dequeueOutputBuffer(info, 5_000); if (o < 0) break
                val b = dec.getOutputBuffer(o)!!; b.position(info.offset)
                val sb = b.order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                for (q in 0 until info.size / 2) { val v = sb.get(q).toDouble(); sumSq += v * v; n++ }
                outBytes += info.size
                dec.releaseOutputBuffer(o, false)
            }
        }
        dec.stop(); dec.release()
        val rms = Math.sqrt(sumSq / maxOf(n, 1)).toInt()
        return "carmic selftest $rate Hz: encoder ASC $encCsd, ${frames.size} frames (${frames.firstOrNull()?.size} B first) -> our decoder $outBytes B PCM, rms $rms (tone ~5650)"
    }

    /** Decode a [u16 len][AU] AAC-ELD file (nativeTestAltEld) and report PCM bytes + RMS. */
    fun decodeEldFile(path: String, rate: Int, ch: Int, frame480: Boolean): String {
        val d = java.io.File(path).readBytes()
        val dec = eldDecoder(rate, ch, frame480)
        val info = MediaCodec.BufferInfo()
        var p = 0; var k = 0L; var sumSq = 0.0; var n = 0L; var outBytes = 0
        fun drain(wait: Long) {
            while (true) {
                val o = dec.dequeueOutputBuffer(info, wait); if (o < 0) return
                val b = dec.getOutputBuffer(o)!!; b.position(info.offset)
                val sb = b.order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                for (q in 0 until info.size / 2) { val v = sb.get(q).toDouble(); if (outBytes > rate * ch * 2 / 10) { sumSq += v * v; n++ } }
                outBytes += info.size
                dec.releaseOutputBuffer(o, false)
            }
        }
        while (p + 2 <= d.size) {
            val len = (d[p].toInt() and 0xff) or ((d[p + 1].toInt() and 0xff) shl 8); p += 2
            if (p + len > d.size) break
            val i = dec.dequeueInputBuffer(10_000)
            if (i >= 0) { dec.getInputBuffer(i)!!.apply { clear(); put(d, p, len) }; dec.queueInputBuffer(i, 0, len, k++ * 10_000, 0) }
            p += len
            drain(2_000)
        }
        drain(20_000)
        dec.stop(); dec.release()
        return "decode ($rate Hz x$ch, ${if (frame480) 480 else 512}-frame): $outBytes B PCM, rms ${Math.sqrt(sumSq / maxOf(n, 1)).toInt()} (tone ~5650)"
    }

    /** s16 interleaved -> s16 mono at outRate (linear). */
    private class Resampler {
        private var pos = 0.0
        private var last = 0
        fun reset() { pos = 0.0; last = 0 }
        fun toMono(pcm: ByteArray, n: Int, ch: Int, inRate: Int, outRate: Int): ByteArray {
            val frames = n / (2 * ch)
            val mono = IntArray(frames + 1)
            mono[0] = last
            for (i in 0 until frames) {
                var sum = 0
                for (c in 0 until ch) { val k = (i * ch + c) * 2; sum += ((pcm[k + 1].toInt() shl 8) or (pcm[k].toInt() and 0xff)).toShort().toInt() }
                mono[i + 1] = sum / ch
            }
            if (frames > 0) last = mono[frames]
            val step = inRate.toDouble() / outRate
            val out = java.io.ByteArrayOutputStream(frames * 2 * outRate / maxOf(inRate, 1) + 4)
            while (pos < frames) {
                val i = pos.toInt(); val f = pos - i
                val v = (mono[i] + (mono[i + 1] - mono[i]) * f).toInt()
                out.write(v and 0xff); out.write((v shr 8) and 0xff)
                pos += step
            }
            pos -= frames
            return out.toByteArray()
        }
    }
}
