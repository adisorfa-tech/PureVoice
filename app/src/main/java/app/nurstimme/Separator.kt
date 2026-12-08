package app.nurstimme

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.jtransforms.fft.FloatFFT_1D
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/** KI-Trennung Stimme/Musik mit MDX-Net-Modellen (ONNX). */
class Separator(modelPath: String, threads: Int, val accel: String = "cpu") : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inputName: String
    private val dimF: Int
    private val nFft: Int
    private val comp: Float
    private val hop = 1024
    private val dimT = 256
    private val chunk = hop * (dimT - 1)
    private val window: FloatArray
    private val fft: FloatFFT_1D

    init {
        val opts = OrtSession.SessionOptions()
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        try { opts.setSymbolicDimensionValue("batch_size", 1) } catch (_: Throwable) { }
        when (accel) {
            "xnnpack" -> {
                opts.setIntraOpNumThreads(1)
                opts.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
            }
            "nnapi" -> {
                opts.setIntraOpNumThreads(threads)
                opts.addNnapi(java.util.EnumSet.of(ai.onnxruntime.providers.NNAPIFlags.USE_FP16))
            }
            else -> opts.setIntraOpNumThreads(threads)
        }
        session = env.createSession(modelPath, opts)
        inputName = session.inputNames.first()
        val shape = (session.inputInfo[inputName]!!.info as ai.onnxruntime.TensorInfo).shape
        dimF = shape[2].toInt()
        nFft = if (dimF == 3072) 7680 else 6144
        comp = if (dimF == 3072) 1.009f else 1.035f
        window = FloatArray(nFft) { (0.5 - 0.5 * cos(2 * PI * it / nFft)).toFloat() }
        fft = FloatFFT_1D(nFft.toLong())
    }

    fun vocals(mix: Stereo, progress: (Float) -> Unit, cancelled: () -> Boolean): Stereo {
        val n = mix.size
        var peak = 0f
        for (i in 0 until n) peak = max(peak, max(abs(mix.l[i]), abs(mix.r[i])))
        if (peak == 0f) peak = 1f
        val trim = nFft / 2
        val gen = chunk - 2 * trim
        val pad = gen - n % gen
        val total = trim + n + pad + trim
        // Kanäle mit Polsterung, normalisiert
        val p = arrayOf(FloatArray(total), FloatArray(total))
        for (i in 0 until n) { p[0][trim + i] = mix.l[i] / peak; p[1][trim + i] = mix.r[i] / peak }
        val outL = FloatArray(n); val outR = FloatArray(n)
        val steps = (n + pad) / gen
        val input = FloatArray(4 * dimF * dimT)
        for (step in 0 until steps) {
            if (cancelled()) throw InterruptedException()
            val off = step * gen
            stft(p, off, input)
            val pred = infer(input)
            val y = istft(pred) // [2][chunk]
            for (i in trim until chunk - trim) {
                val o = off + i - trim
                if (o < n) { outL[o] = y[0][i] * comp * peak; outR[o] = y[1][i] * comp * peak }
            }
            progress((step + 1).toFloat() / steps)
        }
        return Stereo(outL, outR)
    }

    /** Erster Abschnitt als Modelleingang (für den Geschwindigkeitstest). */
    fun testInput(mix: Stereo): FloatArray {
        val trim = nFft / 2
        val p = arrayOf(FloatArray(chunk), FloatArray(chunk))
        var peak = 1e-6f
        for (i in 0 until minOf(mix.size, chunk - trim)) peak = max(peak, max(abs(mix.l[i]), abs(mix.r[i])))
        for (i in 0 until minOf(mix.size, chunk - trim)) { p[0][trim + i] = mix.l[i] / peak; p[1][trim + i] = mix.r[i] / peak }
        val input = FloatArray(4 * dimF * dimT); stft(p, 0, input); return input
    }

    fun infer(input: FloatArray): FloatArray {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 4, dimF.toLong(), dimT.toLong())).use {
            session.run(mapOf(inputName to it)).use { res ->
                val fb = (res[0] as OnnxTensor).floatBuffer
                return FloatArray(fb.remaining()).also { a -> fb.get(a) }
            }
        }
    }

    private fun reflect(i: Int, len: Int): Int {
        var k = i
        if (k < 0) k = -k
        if (k >= len) k = 2 * (len - 1) - k
        return k.coerceIn(0, len - 1)
    }

    /** STFT eines Abschnitts -> Modelleingang [4, dimF, dimT] (Re/Im je Kanal). */
    private fun stft(p: Array<FloatArray>, off: Int, out: FloatArray) {
        val buf = FloatArray(2 * nFft)
        val half = nFft / 2
        val plane = dimF * dimT
        for (c in 0..1) {
            val x = p[c]
            for (t in 0 until dimT) {
                val start = t * hop - half
                for (k in 0 until nFft) {
                    val idx = start + k
                    val v = if (idx >= 0 && idx < chunk) x[off + idx] else x[off + reflect(idx, chunk)]
                    buf[k] = v * window[k]
                }
                java.util.Arrays.fill(buf, nFft, 2 * nFft, 0f)
                fft.realForwardFull(buf)
                val re = (c * 2) * plane; val im = (c * 2 + 1) * plane
                for (f in 0 until dimF) {
                    out[re + f * dimT + t] = buf[2 * f]
                    out[im + f * dimT + t] = buf[2 * f + 1]
                }
            }
        }
    }

    /** Inverse STFT der Modellausgabe -> [2][chunk]. */
    private fun istft(pred: FloatArray): Array<FloatArray> {
        val plane = dimF * dimT
        val len = nFft + hop * (dimT - 1)
        val y = arrayOf(DoubleArray(len), DoubleArray(len))
        val wsum = DoubleArray(len)
        for (t in 0 until dimT) for (k in 0 until nFft) wsum[t * hop + k] += (window[k] * window[k]).toDouble()
        val buf = FloatArray(2 * nFft)
        for (c in 0..1) {
            val re = (c * 2) * plane; val im = (c * 2 + 1) * plane
            for (t in 0 until dimT) {
                java.util.Arrays.fill(buf, 0f)
                for (f in 0 until dimF) {
                    val r = pred[re + f * dimT + t]; val i = pred[im + f * dimT + t]
                    buf[2 * f] = r; buf[2 * f + 1] = i
                    if (f in 1 until nFft / 2) { // hermitesche Symmetrie
                        buf[2 * (nFft - f)] = r; buf[2 * (nFft - f) + 1] = -i
                    }
                }
                fft.complexInverse(buf, true)
                val yo = t * hop
                for (k in 0 until nFft) y[c][yo + k] += (buf[2 * k] * window[k]).toDouble()
            }
        }
        val half = nFft / 2
        return Array(2) { c ->
            FloatArray(chunk) { i ->
                val w = wsum[half + i]
                (y[c][half + i] / max(w, 1e-8)).toFloat()
            }
        }
    }

    override fun close() { session.close() }
}

/** Pausen/Intro entfernen und Musikreste in Pausen stummschalten (wie in der Python-Version). */
object Cleaner {
    fun clean(a: Stereo, sensitivity: String, maxPause: Double = 0.6): Pair<Stereo, Double> {
        val sr = AudioIO.SR
        val thrRel = when (sensitivity) { "niedrig" -> -45.0; "hoch" -> -32.0; else -> -38.0 }
        val win = (0.05 * sr).toInt()
        val nwin = a.size / win
        if (nwin < 2) return a to 0.0
        val db = DoubleArray(nwin) { w ->
            var s = 0.0
            for (k in w * win until (w + 1) * win) { val m = (abs(a.l[k]) + abs(a.r[k])) / 2.0; s += m * m }
            10 * kotlin.math.log10(s / win + 1e-12)
        }
        val ref = db.sorted()[min(nwin - 1, (nwin * 0.95).toInt())]
        val active = BooleanArray(nwin) { db[it] > ref + thrRel }
        fun runs(): List<Triple<Int, Int, Boolean>> {
            val r = ArrayList<Triple<Int, Int, Boolean>>(); var s = 0
            for (i in 1..nwin) if (i == nwin || active[i] != active[s]) { r.add(Triple(s, i, active[s])); s = i }
            return r
        }
        for ((s, e, v) in runs()) if (!v && e - s <= 4 && s > 0 && e < nwin) for (i in s until e) active[i] = true
        for ((s, e, v) in runs()) if (v && e - s <= 2) for (i in s until e) active[i] = false
        // weiche Verstärkungskurve (Gate)
        val gw = FloatArray(nwin) { if (active[it]) 1f else 0f }
        val gw2 = FloatArray(nwin) { i ->
            val avg = (gw[max(0, i - 1)] + gw[i] + gw[min(nwin - 1, i + 1)]) / 3f
            min(1f, avg + gw[i])
        }
        val gain = FloatArray(a.size) { gw2[min(nwin - 1, it / win)] }
        val sm = (0.02 * sr).toInt()
        val pre = DoubleArray(a.size + 1)
        for (i in 0 until a.size) pre[i + 1] = pre[i] + gain[i]
        val smooth = FloatArray(a.size) { i ->
            val lo = max(0, i - sm / 2); val hi = min(a.size, i + sm / 2 + 1)
            ((pre[hi] - pre[lo]) / (hi - lo)).toFloat()
        }
        val gl = FloatArray(a.size) { a.l[it] * smooth[it] }
        val gr = FloatArray(a.size) { a.r[it] * smooth[it] }
        // Pausen kürzen
        val keep = (maxPause * sr).toInt(); val edge = (0.15 * sr).toInt()
        val outL = FloatList(); val outR = FloatList()
        var removed = 0
        val rr = runs()
        for ((idx, run) in rr.withIndex()) {
            val (s, e, v) = run
            val s0 = s * win; val e0 = if (e < nwin) e * win else a.size
            val len = e0 - s0
            val ranges: List<IntRange> = if (v) listOf(s0 until e0) else {
                val first = idx == 0; val last = idx == rr.size - 1
                val limit = if (first || last) edge else keep
                if (len <= limit) listOf(s0 until e0) else {
                    removed += len - limit
                    when {
                        first -> listOf(e0 - limit until e0)
                        last -> listOf(s0 until s0 + limit)
                        else -> { val h = limit / 2; listOf(s0 until s0 + h, e0 - (limit - h) until e0) }
                    }
                }
            }
            for (r in ranges) for (k in r) { outL.add(gl[k]); outR.add(gr[k]) }
        }
        return Stereo(outL.toArray(), outR.toArray()) to Math.round(removed * 10.0 / sr) / 10.0
    }
}
