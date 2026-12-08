package app.nurstimme

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Stereo-Audio als zwei FloatArrays (links/rechts) mit 44,1 kHz. */
class Stereo(val l: FloatArray, val r: FloatArray) {
    val size get() = l.size
    val seconds get() = size / AudioIO.SR.toDouble()
}

object AudioIO {
    const val SR = 44100

    /** Beliebige Audio-/Videodatei dekodieren -> Stereo 44,1 kHz. */
    fun decode(path: String, onProgress: ((Float) -> Unit)? = null): Stereo {
        val ex = MediaExtractor()
        ex.setDataSource(path)
        var track = -1
        for (i in 0 until ex.trackCount) {
            val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) { track = i; break }
        }
        require(track >= 0) { "Keine Tonspur in der Datei gefunden" }
        ex.selectTrack(track)
        val fmt = ex.getTrackFormat(track)
        val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
        val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(fmt, null, null, 0)
        codec.start()

        var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var floatPcm = false
        val outL = FloatList(); val outR = FloatList()
        val info = MediaCodec.BufferInfo()
        var inDone = false; var outDone = false
        try {
            while (!outDone) {
                if (!inDone) {
                    val ii = codec.dequeueInputBuffer(10000)
                    if (ii >= 0) {
                        val buf = codec.getInputBuffer(ii)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true
                        } else {
                            codec.queueInputBuffer(ii, 0, n, ex.sampleTime, 0); ex.advance()
                            if (durUs > 0) onProgress?.invoke((ex.sampleTime.toFloat() / durUs).coerceIn(0f, 1f))
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10000)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = codec.outputFormat
                    rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    floatPcm = of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                } else if (oi >= 0) {
                    val ob = codec.getOutputBuffer(oi)!!
                    ob.position(info.offset); ob.limit(info.offset + info.size)
                    ob.order(ByteOrder.nativeOrder())
                    if (floatPcm) {
                        val fb = ob.asFloatBuffer()
                        val frames = fb.remaining() / ch
                        for (f in 0 until frames) {
                            val a = fb.get(f * ch); val b = if (ch > 1) fb.get(f * ch + 1) else a
                            outL.add(a); outR.add(b)
                        }
                    } else {
                        val sb = ob.asShortBuffer()
                        val frames = sb.remaining() / ch
                        for (f in 0 until frames) {
                            val a = sb.get(f * ch) / 32768f; val b = if (ch > 1) sb.get(f * ch + 1) / 32768f else a
                            outL.add(a); outR.add(b)
                        }
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                }
            }
        } finally {
            codec.stop(); codec.release(); ex.release()
        }
        var l = outL.toArray(); var r = outR.toArray()
        if (rate != SR) { l = resample(l, rate, SR); r = resample(r, rate, SR) }
        return Stereo(l, r)
    }

    /** Polyphasen-Windowed-Sinc-Resampler (gute Qualität, schnell). */
    fun resample(x: FloatArray, from: Int, to: Int): FloatArray {
        fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
        val g = gcd(from, to)
        val up = to / g; val down = from / g
        val n = (x.size.toLong() * up / down).toInt()
        val out = FloatArray(n)
        val half = 16
        val cutoff = min(1.0, to.toDouble() / from) * 0.95
        if (up > 4000) { // ungewöhnliche Raten: lineare Interpolation
            for (i in 0 until n) {
                val t = i.toDouble() * from / to; val c = t.toInt(); val f = (t - c).toFloat()
                val a0 = x[min(c, x.size - 1)]; val a1 = x[min(c + 1, x.size - 1)]
                out[i] = a0 + (a1 - a0) * f
            }
            return out
        }
        val taps = 2 * half
        val table = Array(up) { p ->
            val row = FloatArray(taps); var sum = 0.0
            for (j in 0 until taps) {
                val d = (half - 1 - j) + p.toDouble() / up
                val sv = if (abs(d) < 1e-9) 1.0 else sin(PI * d * cutoff) / (PI * d * cutoff)
                val w = 0.5 + 0.5 * cos(PI * d / half)
                row[j] = (sv * w).toFloat(); sum += sv * w
            }
            for (j in 0 until taps) row[j] = (row[j] / sum).toFloat()
            row
        }
        for (i in 0 until n) {
            val num = i.toLong() * down
            val c = (num / up).toInt(); val p = (num % up).toInt()
            val row = table[p]
            var acc = 0f
            val k0 = c - half + 1
            if (k0 >= 0 && k0 + taps <= x.size) {
                for (j in 0 until taps) acc += x[k0 + j] * row[j]
            } else {
                for (j in 0 until taps) { val k = k0 + j; if (k in x.indices) acc += x[k] * row[j] }
            }
            out[i] = acc
        }
        return out
    }

    /** Stereo -> AAC (.m4a). */
    fun encodeM4a(a: Stereo, path: String, bitrate: Int = 192000) {
        File(path).delete()
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SR, 2)
        fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val mux = MediaMuxer(path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var trackIdx = -1; var muxStarted = false
        val info = MediaCodec.BufferInfo()
        var pos = 0; var inDone = false; var outDone = false
        try {
            while (!outDone) {
                if (!inDone) {
                    val ii = codec.dequeueInputBuffer(10000)
                    if (ii >= 0) {
                        val buf = codec.getInputBuffer(ii)!!
                        buf.clear(); buf.order(ByteOrder.LITTLE_ENDIAN)
                        val frames = min(buf.capacity() / 4, a.size - pos)
                        if (frames <= 0) {
                            codec.queueInputBuffer(ii, 0, 0, pts(pos), MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true
                        } else {
                            val sb = buf.asShortBuffer()
                            for (f in 0 until frames) {
                                sb.put(toS16(a.l[pos + f])); sb.put(toS16(a.r[pos + f]))
                            }
                            codec.queueInputBuffer(ii, 0, frames * 4, pts(pos), 0)
                            pos += frames
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10000)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    trackIdx = mux.addTrack(codec.outputFormat); mux.start(); muxStarted = true
                } else if (oi >= 0) {
                    val ob = codec.getOutputBuffer(oi)!!
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0 && muxStarted) {
                        ob.position(info.offset); ob.limit(info.offset + info.size)
                        mux.writeSampleData(trackIdx, ob, info)
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                }
            }
        } finally {
            codec.stop(); codec.release()
            if (muxStarted) mux.stop()
            mux.release()
        }
    }

    private fun pts(frame: Int) = frame * 1_000_000L / SR
    private fun toS16(v: Float): Short = (max(-1f, min(1f, v)) * 32767f).toInt().toShort()

    fun slice(a: Stereo, start: Double, end: Double, fade: Double = 0.05): Stereo {
        val s = (start * SR).toInt().coerceIn(0, a.size)
        val e = (end * SR).toInt().coerceIn(s, a.size)
        val l = a.l.copyOfRange(s, e); val r = a.r.copyOfRange(s, e)
        val fl = min((fade * SR).toInt(), l.size / 4)
        for (i in 0 until fl) {
            val g = i.toFloat() / fl
            l[i] *= g; r[i] *= g
            l[l.size - 1 - i] *= g; r[r.size - 1 - i] *= g
        }
        return Stereo(l, r)
    }

    fun peaks(a: Stereo, points: Int = 800): List<Double> {
        val n = max(1, a.size / points)
        val out = ArrayList<Double>(points)
        var i = 0
        while (i + n <= a.size && out.size < points) {
            var m = 0f
            for (k in i until i + n) m = max(m, max(abs(a.l[k]), abs(a.r[k])))
            out.add(Math.round(m * 1000) / 1000.0); i += n
        }
        return out
    }
}

/** Wachsende Float-Liste ohne Boxing. */
class FloatList {
    private var data = FloatArray(1 shl 20)
    var size = 0; private set
    fun add(v: Float) {
        if (size == data.size) data = data.copyOf(data.size * 2)
        data[size++] = v
    }
    fun toArray(): FloatArray = data.copyOf(size)
}
