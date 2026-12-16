package com.example.micinject

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Binder
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.InvocationTargetException
import java.nio.ByteOrder
import kotlin.system.exitProcess

private class Variant(val name: String, val presets: IntArray, val channelMask: Int, val rate: Int)

// MIC, CAMCORDER, VOICE_RECOGNITION, VOICE_COMMUNICATION, UNPROCESSED, VOICE_PERFORMANCE
private val ALL_PRESETS = intArrayOf(1, 5, 6, 7, 9, 10)

// enable() tries these in order until Android accepts one.
private val VARIANTS = listOf(
    Variant("all-presets/mono/48k", ALL_PRESETS, AudioFormat.CHANNEL_IN_MONO, 48000),
    Variant("mic-only/mono/48k", intArrayOf(1), AudioFormat.CHANNEL_IN_MONO, 48000),
    Variant("all-presets/stereo/48k", ALL_PRESETS, AudioFormat.CHANNEL_IN_STEREO, 48000),
    Variant("mic-only/mono/16k", intArrayOf(1), AudioFormat.CHANNEL_IN_MONO, 16000),
    Variant("mic-only/stereo/44.1k", intArrayOf(1), AudioFormat.CHANNEL_IN_STEREO, 44100),
)

/**
 * Runs inside the Shizuku user-service process (shell uid). Registers a hidden
 * AudioPolicy with a loopback recorder mix matching mic capture presets, then
 * feeds decoded audio into the AudioTrack the policy returns.
 */
class MicService() : IMicService.Stub() {

    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : this()

    companion object {
        const val TAG = "MicInject"
        const val MAX_SECONDS = 20 * 60
    }

    private var policy: Any? = null
    private var audioManager: AudioManager? = null
    private var track: AudioTrack? = null
    private var policyThread: HandlerThread? = null
    @Volatile private var volume = 1f
    @Volatile private var gen = 0          // bumped on every play/stop; a worker only runs while gen == its own id
    @Volatile private var playing = false
    private var worker: Thread? = null

    // ---------------------------------------------------------------- AIDL

    @Synchronized
    override fun enable(): String {
        if (track != null) return ""
        val token = Binder.clearCallingIdentity()
        try {
            val errors = StringBuilder()
            for (v in VARIANTS) {
                try {
                    doEnable(v)
                    Log.i(TAG, "enabled with variant ${v.name}")
                    return ""
                } catch (t: Throwable) {
                    Log.e(TAG, "variant ${v.name} failed", t)
                    errors.append(v.name).append(" -> ").append(root(t).message).append('\n')
                    cleanup()
                }
            }
            return errors.toString() + "--- system log ---\n" + logTail()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    @Synchronized
    override fun play(fd: ParcelFileDescriptor, loop: Boolean): String {
        val t = track ?: run { fd.close(); return "Virtual mic not enabled" }
        haltWorker()
        val my = ++gen
        playing = true
        worker = Thread {
            try {
                val rate = t.sampleRate
                val chans = maxOf(1, t.channelCount)
                val pcm = decode(fd, rate)
                if (gen != my) return@Thread
                t.play()
                val frames = 2048
                val chunk = ShortArray(frames * chans)
                do {
                    var pos = 0
                    while (pos < pcm.size && gen == my) {
                        val n = minOf(frames, pcm.size - pos)
                        val v = volume
                        for (i in 0 until n) {
                            val s = (pcm[pos + i] * v).toInt().coerceIn(-32768, 32767).toShort()
                            for (c in 0 until chans) chunk[i * chans + c] = s
                        }
                        t.write(chunk, 0, n * chans)
                        pos += n
                    }
                } while (loop && gen == my)
            } catch (e: Throwable) {
                Log.e(TAG, "playback failed", e)
            } finally {
                try { fd.close() } catch (_: Throwable) {}
                synchronized(this@MicService) {
                    if (gen == my) {
                        playing = false
                        try { t.stop() } catch (_: Throwable) {}   // lets the tail drain
                    }
                }
            }
        }.also { it.isDaemon = true; it.start() }
        return ""
    }

    override fun playPath(path: String, loop: Boolean): String = try {
        play(ParcelFileDescriptor.open(java.io.File(path), ParcelFileDescriptor.MODE_READ_ONLY), loop)
    } catch (t: Throwable) { "Can't open $path: ${t.message}" }

    override fun stop() = haltWorker()

    override fun isPlaying(): Boolean = playing

    override fun setVolume(volume: Float) { this.volume = volume.coerceIn(0f, 2f) }

    @Synchronized
    override fun disable() = cleanup()

    override fun destroy() {
        cleanup()
        exitProcess(0)
    }

    override fun diag(): String {
        val cmds = listOf(
            "getprop ro.product.model",
            "getprop ro.build.version.release",
            "dumpsys media.audio_policy | grep -i -E 'submix|hw module' | head -40",
            "ls /vendor/lib64/hw /vendor/lib/hw /system/lib64/hw 2>/dev/null | grep -i -E 'submix|audio'",
            "ls /vendor/etc /odm/etc /system/etc 2>/dev/null | grep -i audio_policy"
        )
        val sb = StringBuilder()
        for (c in cmds) {
            sb.append("$ ").append(c).append('\n')
            try {
                val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", c))
                sb.append(p.inputStream.bufferedReader().readText().take(1500))
            } catch (t: Throwable) { sb.append(t.toString()) }
            sb.append('\n')
        }
        return sb.toString()
    }

    // ------------------------------------------------------ policy plumbing

    private fun doEnable(v: Variant) {
        try { HiddenApiBypass.addHiddenApiExemptions("") } catch (_: Throwable) {}
        val ctx = systemContext()

        val ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val ruleBCls = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
        val mixBCls = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val polCls = Class.forName("android.media.audiopolicy.AudioPolicy")
        val polBCls = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")

        val ruleConst = ruleCls.getField("RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET").getInt(null)
        val ruleB = ruleBCls.getConstructor().newInstance()
        val addMixRule = ruleBCls.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
        var added = 0
        for (p in v.presets) {
            val attrs = presetAttrs(p) ?: continue
            try { addMixRule.invoke(ruleB, ruleConst, attrs); added++ } catch (_: Throwable) {}
        }
        if (added == 0) throw IllegalStateException("No capture-preset rules accepted")
        val rule = ruleBCls.getMethod("build").invoke(ruleB)

        val format = AudioFormat.Builder()
            .setSampleRate(v.rate)
            .setChannelMask(v.channelMask)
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

        val t = polCls.getMethod("createAudioTrackSource", mixCls).invoke(pol, mix) as AudioTrack?
            ?: throw IllegalStateException("createAudioTrackSource returned null")
        track = t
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

    @Synchronized
    private fun haltWorker() {
        gen++
        playing = false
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

    /** Last few system-log lines that mention the audio policy, submix or permissions. */
    private fun logTail(): String = try {
        val p = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", "2000"))
        val keys = listOf("audioservice", "audiopolicy", "apm_", "submix", "permission denial", "permission denied", "registeraudiopolicy")
        p.inputStream.bufferedReader().readLines()
            .filter { l ->
                val x = l.lowercase()
                keys.any { x.contains(it) } && !x.contains("volumetric")
            }
            .takeLast(14)
            .joinToString("\n") { it.take(170) }
            .ifEmpty { "(no matching log lines)" }
    } catch (t: Throwable) { "(no log: $t)" }

    private fun root(t: Throwable): Throwable =
        if (t is InvocationTargetException && t.cause != null) root(t.cause!!) else t

    // ------------------------------------------------------------- decoding

    /** Decodes any Android-supported audio file to mono 16-bit PCM at outRate. */
    private fun decode(pfd: ParcelFileDescriptor, outRate: Int): ShortArray {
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
        return resample(buf, n, srcRate, outRate)
    }

    private fun resample(src: ShortArray, n: Int, from: Int, to: Int): ShortArray {
        if (from == to) return src.copyOf(n)
        val outLen = (n.toLong() * to / from).toInt()
        val out = ShortArray(outLen)
        val step = from.toDouble() / to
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
