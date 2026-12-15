package com.example.micinject

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.InvocationTargetException
import java.nio.ByteOrder
import kotlin.system.exitProcess

/**
 * Runs inside the Shizuku user-service process (uid 2000 / shell), which holds
 * MODIFY_AUDIO_ROUTING. It registers a hidden AudioPolicy with a loopback
 * RECORDER mix that matches every microphone capture preset, then writes the
 * decoded mp3 into the AudioTrack that the policy hands back. Any app that
 * records from the mic receives that audio instead of the real microphone.
 */
class MicService() : IMicService.Stub() {

    // Shizuku may instantiate with a Context
    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : this()

    companion object {
        const val TAG = "MicInject"
        const val RATE = 48000
        // MIC, CAMCORDER, VOICE_RECOGNITION, VOICE_COMMUNICATION, UNPROCESSED, VOICE_PERFORMANCE
        val PRESETS = intArrayOf(1, 5, 6, 7, 9, 10)
        const val MAX_SECONDS = 20 * 60
    }

    private var policy: Any? = null
    private var audioManager: AudioManager? = null
    private var track: AudioTrack? = null
    private var policyThread: HandlerThread? = null
    @Volatile private var volume = 1f
    @Volatile private var stopFlag = false
    private var worker: Thread? = null

    // ---------------------------------------------------------------- AIDL

    @Synchronized
    override fun enable(): String {
        val token = android.os.Binder.clearCallingIdentity()
        return try { enableInner() } finally { android.os.Binder.restoreCallingIdentity(token) }
    }

    private fun enableInner(): String {
        if (track != null) return ""
        return try {
            doEnable(); ""
        } catch (t: Throwable) {
            Log.e(TAG, "enable failed", t)
            cleanup()
            val r = root(t)
            "${r.javaClass.simpleName}: ${r.message}\n" + logTail()
        }
    }

    @Synchronized
    override fun play(fd: ParcelFileDescriptor, loop: Boolean): String {
        val t = track ?: run { fd.close(); return "Virtual mic not enabled" }
        haltWorker()
        stopFlag = false
        worker = Thread {
            try {
                val pcm = decode(fd)
                t.play()
                val chunk = ShortArray(2048)
                do {
                    var pos = 0
                    while (pos < pcm.size && !stopFlag) {
                        val n = minOf(chunk.size, pcm.size - pos)
                        val v = volume
                        for (i in 0 until n) {
                            chunk[i] = (pcm[pos + i] * v).toInt().coerceIn(-32768, 32767).toShort()
                        }
                        t.write(chunk, 0, n)
                        pos += n
                    }
                } while (loop && !stopFlag)
            } catch (e: Throwable) {
                Log.e(TAG, "playback failed", e)
            } finally {
                try { fd.close() } catch (_: Throwable) {}
                try { t.pause(); t.flush() } catch (_: Throwable) {}
            }
        }.also { it.isDaemon = true; it.start() }
        return ""
    }

    override fun playPath(path: String, loop: Boolean): String = try {
        play(ParcelFileDescriptor.open(java.io.File(path), ParcelFileDescriptor.MODE_READ_ONLY), loop)
    } catch (t: Throwable) { "Can't open $path: ${t.message}" }

    override fun stop() = haltWorker()

    override fun setVolume(volume: Float) { this.volume = volume.coerceIn(0f, 2f) }

    @Synchronized
    override fun disable() = cleanup()

    override fun destroy() {
        cleanup()
        exitProcess(0)
    }

    // ------------------------------------------------------ policy plumbing

    private fun doEnable() {
        try { HiddenApiBypass.addHiddenApiExemptions("") } catch (_: Throwable) {}
        val ctx = systemContext()

        val ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val ruleBCls = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
        val mixBCls = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val polCls = Class.forName("android.media.audiopolicy.AudioPolicy")
        val polBCls = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")

        // Rule: match every mic-type capture preset
        val ruleConst = ruleCls.getField("RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET").getInt(null)
        val ruleB = ruleBCls.getConstructor().newInstance()
        val addMixRule = ruleBCls.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
        var added = 0
        for (p in PRESETS) {
            val attrs = presetAttrs(p) ?: continue
            try { addMixRule.invoke(ruleB, ruleConst, attrs); added++ } catch (_: Throwable) {}
        }
        if (added == 0) throw IllegalStateException("No capture-preset rules accepted")
        val rule = ruleBCls.getMethod("build").invoke(ruleB)

        val format = AudioFormat.Builder()
            .setSampleRate(RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()

        val loopBack = mixCls.getField("ROUTE_FLAG_LOOP_BACK").getInt(null)
        val mixB = mixBCls.getConstructor(ruleCls).newInstance(rule)
        mixBCls.getMethod("setFormat", AudioFormat::class.java).invoke(mixB, format)
        mixBCls.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mixB, loopBack)
        val mix = mixBCls.getMethod("build").invoke(mixB)

        val ht = HandlerThread("mic-policy").also { it.start() }
        policyThread = ht
        val polB = polBCls.getConstructor(Context::class.java).newInstance(ctx)
        polBCls.getMethod("setLooper", android.os.Looper::class.java).invoke(polB, ht.looper)
        polBCls.getMethod("addMix", mixCls).invoke(polB, mix)
        val pol = polBCls.getMethod("build").invoke(polB)

        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val res = AudioManager::class.java.getMethod("registerAudioPolicy", polCls).invoke(am, pol) as Int
        if (res != 0) throw IllegalStateException("registerAudioPolicy returned $res")
        policy = pol
        audioManager = am

        track = polCls.getMethod("createAudioTrackSource", mixCls).invoke(pol, mix) as AudioTrack?
            ?: throw IllegalStateException("createAudioTrackSource returned null (mixType=${mixCls.getMethod("getMixType").invoke(mix)}, routeFlags=${mixCls.getMethod("getRouteFlags").invoke(mix)})")
    }

    private fun cleanup() {
        haltWorker()
        try { track?.release() } catch (_: Throwable) {}
        track = null
        val p = policy
        if (p != null) {
            try {
                val polCls = Class.forName("android.media.audiopolicy.AudioPolicy")
                AudioManager::class.java.getMethod("unregisterAudioPolicy", polCls).invoke(audioManager, p)
            } catch (t: Throwable) { Log.w(TAG, "unregister failed", t) }
        }
        policy = null
        audioManager = null
        policyThread?.quitSafely()
        policyThread = null
    }

    private fun haltWorker() {
        stopFlag = true
        try { track?.pause(); track?.flush() } catch (_: Throwable) {}
    }

    private fun systemContext(): Context {
        val at = Class.forName("android.app.ActivityThread")
        val thread = at.getMethod("currentActivityThread").invoke(null)
            ?: run {
                if (android.os.Looper.getMainLooper() == null) android.os.Looper.prepareMainLooper()
                at.getMethod("systemMain").invoke(null)
            }
        return at.getMethod("getSystemContext").invoke(thread) as Context
    }

    private fun presetAttrs(preset: Int): AudioAttributes? = try {
        val b = AudioAttributes.Builder()
        val int = Int::class.javaPrimitiveType
        try {
            AudioAttributes.Builder::class.java.getMethod("setCapturePreset", int).invoke(b, preset)
        } catch (e: NoSuchMethodException) {
            AudioAttributes.Builder::class.java.getMethod("setInternalCapturePreset", int).invoke(b, preset)
        }
        b.build()
    } catch (_: Throwable) { null }

    private fun logTail(): String = try {
        val p = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", "400", "-s", "AudioPolicy", "AudioTrack", "AudioService"))
        p.inputStream.bufferedReader().readLines().takeLast(10).joinToString("\n")
    } catch (t: Throwable) { "(no log: $t)" }

    private fun root(t: Throwable): Throwable =
        if (t is InvocationTargetException && t.cause != null) root(t.cause!!) else t

    // ------------------------------------------------------------- decoding

    /** Decodes any Android-supported audio file to 48 kHz mono 16-bit PCM. */
    private fun decode(pfd: ParcelFileDescriptor): ShortArray {
        val ex = MediaExtractor()
        ex.setDataSource(pfd.fileDescriptor)
        var idx = -1
        var fmt: MediaFormat? = null
        for (i in 0 until ex.trackCount) {
            val f = ex.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { idx = i; fmt = f; break }
        }
        require(idx >= 0 && fmt != null) { "No audio track" }
        ex.selectTrack(idx)

        val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(fmt, null, null, 0)
        codec.start()

        var srcRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var buf = ShortArray(1 shl 20)
        var n = 0
        val info = MediaCodec.BufferInfo()
        var inDone = false
        var outDone = false

        while (!outDone && n < srcRate * MAX_SECONDS) {
            if (!inDone) {
                val i = codec.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    val ib = codec.getInputBuffer(i)!!
                    val size = ex.readSampleData(ib, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inDone = true
                    } else {
                        codec.queueInputBuffer(i, 0, size, ex.sampleTime, 0)
                        ex.advance()
                    }
                }
            }
            val o = codec.dequeueOutputBuffer(info, 10_000)
            when {
                o >= 0 -> {
                    val ob = codec.getOutputBuffer(o)!!
                    ob.position(info.offset)
                    ob.limit(info.offset + info.size)
                    val sb = ob.order(ByteOrder.nativeOrder()).asShortBuffer()
                    val frames = sb.remaining() / ch
                    if (n + frames > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, n + frames))
                    for (f in 0 until frames) {
                        var sum = 0
                        for (c in 0 until ch) sum += sb.get()
                        buf[n++] = (sum / ch).toShort()
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                }
                o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val of = codec.outputFormat
                    srcRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }
            }
        }
        codec.stop(); codec.release(); ex.release()
        return resample(buf, n, srcRate)
    }

    private fun resample(src: ShortArray, n: Int, from: Int): ShortArray {
        if (from == RATE) return src.copyOf(n)
        val outLen = (n.toLong() * RATE / from).toInt()
        val out = ShortArray(outLen)
        val step = from.toDouble() / RATE
        for (i in 0 until outLen) {
            val pos = i * step
            val i0 = pos.toInt()
            val frac = pos - i0
            val a = src[i0].toInt()
            val b = if (i0 + 1 < n) src[i0 + 1].toInt() else a
            out[i] = (a + (b - a) * frac).toInt().toShort()
        }
        return out
    }
}
