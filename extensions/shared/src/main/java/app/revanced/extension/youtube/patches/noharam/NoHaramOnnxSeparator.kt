package app.revanced.extension.youtube.patches.noharam

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import app.revanced.extension.shared.utils.Logger
import java.io.File
import java.io.FileOutputStream
import java.nio.FloatBuffer
import java.util.Collections
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

internal data class SeparationResult(
    val vocalsLeft: FloatArray,
    val vocalsRight: FloatArray,
    val sampleRate: Int,
    val musicRatio: Double,
)

internal object NoHaramOnnxSeparator {
    private const val MODEL_ASSET = "noharam_vocals.onnx"
    private const val CONFIG_ASSET = "noharam_model_config.txt"
    private const val TARGET_SR = 44100

    private val initLock = Any()
    @Volatile private var ortEnv: OrtEnvironment? = null
    @Volatile private var ortSession: OrtSession? = null
    @Volatile private var inputName: String = "input"
    @Volatile private var nFft: Int = 6144
    @Volatile private var hopLength: Int = 1024
    @Volatile private var dimF: Int = 2048
    @Volatile private var dimT: Int = 256
    @Volatile private var compensate: Float = 1.035f
    @Volatile private var initialized = false
    @Volatile private var initFailed = false

    private var hannWindow: FloatArray = FloatArray(0)
    private var mixedFft: MixedRadixFft? = null

    fun ensureLoaded(ctx: Context): Boolean {
        if (initialized && ortSession != null) return true
        if (initFailed) return false
        synchronized(initLock) {
            if (initialized && ortSession != null) return true
            if (initFailed) return false
            try {
                loadConfig(ctx)
                val modelFile = File(ctx.filesDir, MODEL_ASSET)
                if (!modelFile.exists() || modelFile.length() < 1024L * 1024L) {
                    val tmp = File(ctx.filesDir, "$MODEL_ASSET.tmp")
                    ctx.assets.open(MODEL_ASSET).use { inp ->
                        FileOutputStream(tmp).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val r = inp.read(buf); if (r <= 0) break
                                out.write(buf, 0, r)
                            }
                        }
                    }
                    if (modelFile.exists()) modelFile.delete()
                    if (!tmp.renameTo(modelFile)) { tmp.copyTo(modelFile, true); tmp.delete() }
                }

                val env = OrtEnvironment.getEnvironment()
                val opts = OrtSession.SessionOptions()
                val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
                opts.setIntraOpNumThreads(max(2, min(4, cores / 2)))
                opts.setInterOpNumThreads(1)
                opts.setCPUArenaAllocator(false)
                opts.setMemoryPatternOptimization(false)
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.EXTENDED_OPT)
                opts.setSymbolicDimensionValue("batch_size", 1L)

                val session = env.createSession(modelFile.absolutePath, opts)
                val firstEntry = session.inputInfo.entries.firstOrNull()
                if (firstEntry != null) {
                    inputName = firstEntry.key
                    val info = firstEntry.value.info
                    if (info is ai.onnxruntime.TensorInfo && info.shape.size == 4) {
                        if (info.shape[2] > 0) dimF = info.shape[2].toInt()
                        if (info.shape[3] > 0) dimT = info.shape[3].toInt()
                    }
                }
                hannWindow = FloatArray(nFft) { i -> (0.5 * (1.0 - cos(2.0 * PI * i.toDouble() / nFft.toDouble()))).toFloat() }
                mixedFft = MixedRadixFft(nFft)
                ortEnv = env; ortSession = session; initialized = true
                return true
            } catch (ex: Throwable) {
                Logger.printException({ "NoHaram ONNX load failed" }, ex)
                initFailed = true
                return false
            }
        }
    }

    private fun loadConfig(ctx: Context) {
        try {
            ctx.assets.open(CONFIG_ASSET).bufferedReader().useLines { lines ->
                for (raw in lines) {
                    val line = raw.trim()
                    if (line.isEmpty() || line.startsWith("#") || !line.contains("=")) continue
                    val (k, v) = line.split("=", limit = 2)
                    when (k.trim()) {
                        "n_fft" -> nFft = v.trim().toIntOrNull() ?: nFft
                        "hop" -> hopLength = v.trim().toIntOrNull() ?: hopLength
                        "dim_f" -> dimF = v.trim().toIntOrNull() ?: dimF
                        "dim_t" -> dimT = v.trim().toIntOrNull() ?: dimT
                        "compensate" -> compensate = v.trim().toFloatOrNull() ?: compensate
                    }
                }
            }
        } catch (_: Exception) {}
    }

    fun separate(
        ctx: Context, inLeft: FloatArray, inRight: FloatArray, inSampleRate: Int,
        vocalBoost: Boolean, shouldYield: () -> Boolean, onProgress: (Int) -> Unit,
    ): SeparationResult {
        if (!ensureLoaded(ctx)) throw IllegalStateException("ONNX AI vocal model unavailable")
        val env = ortEnv!!; val session = ortSession!!; val fft = mixedFft!!
        val left = if (inSampleRate != TARGET_SR) resampleLinear(inLeft, inSampleRate, TARGET_SR) else inLeft
        val right = if (inSampleRate != TARGET_SR) resampleLinear(inRight, inSampleRate, TARGET_SR) else inRight
        val totalLen = min(left.size, right.size)
        if (totalLen <= 0) return SeparationResult(FloatArray(0), FloatArray(0), TARGET_SR, 0.0)

        val chunkSamples = (dimT - 1) * hopLength
        val margin = hopLength * 24
        val step = max(hopLength * 16, chunkSamples - margin)
        val totalChunks = max(1, ((totalLen - 1) / step) + 1)

        val outLeft = FloatArray(totalLen); val outRight = FloatArray(totalLen); val outWeight = FloatArray(totalLen)
        val specSize = 4 * dimF * dimT
        val inputSpec = FloatArray(specSize); val outputSpec = FloatArray(specSize)
        val shape = longArrayOf(1L, 4L, dimF.toLong(), dimT.toLong())
        val chunkL = FloatArray(chunkSamples); val chunkR = FloatArray(chunkSamples)
        val vocChunkL = FloatArray(chunkSamples); val vocChunkR = FloatArray(chunkSamples)
        val pad = nFft / 2; val paddedLen = chunkSamples + 2 * pad
        val padL = FloatArray(paddedLen); val padR = FloatArray(paddedLen)
        val recL = FloatArray(paddedLen); val recR = FloatArray(paddedLen); val winSum = FloatArray(paddedLen)
        val reBuf = FloatArray(nFft); val imBuf = FloatArray(nFft)
        val planeStride = dimF * dimT; val halfFft = nFft / 2

        var start = 0; var chunkIdx = 0
        while (start < totalLen) {
            if (shouldYield()) try { Thread.sleep(120L) } catch (_: InterruptedException) {}
            val copyLen = min(chunkSamples, totalLen - start)
            System.arraycopy(left, start, chunkL, 0, copyLen); System.arraycopy(right, start, chunkR, 0, copyLen)
            if (copyLen < chunkSamples) { chunkL.fill(0f, copyLen, chunkSamples); chunkR.fill(0f, copyLen, chunkSamples) }
            padL.fill(0f); padR.fill(0f)
            System.arraycopy(chunkL, 0, padL, pad, chunkSamples); System.arraycopy(chunkR, 0, padR, pad, chunkSamples)

            for (t in 0 until dimT) {
                val fs = t * hopLength
                for (i in 0 until nFft) { val idx = fs + i; reBuf[i] = if (idx < paddedLen) padL[idx] * hannWindow[i] else 0f; imBuf[i] = 0f }
                fft.forward(reBuf, imBuf)
                for (f in 0 until dimF) { val o = f * dimT + t; inputSpec[o] = reBuf[f]; inputSpec[planeStride + o] = imBuf[f] }
                for (i in 0 until nFft) { val idx = fs + i; reBuf[i] = if (idx < paddedLen) padR[idx] * hannWindow[i] else 0f; imBuf[i] = 0f }
                fft.forward(reBuf, imBuf)
                for (f in 0 until dimF) { val o = f * dimT + t; inputSpec[2 * planeStride + o] = reBuf[f]; inputSpec[3 * planeStride + o] = imBuf[f] }
            }

            for (c in 0 until 4) {
                for (f in 0 until min(3, dimF)) {
                    val row = (c * dimF + f) * dimT
                    for (t in 0 until dimT) inputSpec[row + t] = 0f
                }
            }
            val inTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(inputSpec), shape)
            try {
                session.run(Collections.singletonMap(inputName, inTensor)).use { res ->
                    val fb = (res[0] as OnnxTensor).floatBuffer; fb.rewind(); fb.get(outputSpec)
                }
            } finally { inTensor.close() }

            recL.fill(0f); recR.fill(0f); winSum.fill(0f)
            for (t in 0 until dimT) {
                val fs = t * hopLength
                reBuf.fill(0f); imBuf.fill(0f)
                for (f in 0 until dimF) { val o = f * dimT + t; reBuf[f] = outputSpec[o]; imBuf[f] = outputSpec[planeStride + o] }
                imBuf[0] = 0f; imBuf[halfFft] = 0f
                for (f in 1 until halfFft) { reBuf[nFft - f] = reBuf[f]; imBuf[nFft - f] = -imBuf[f] }
                fft.inverse(reBuf, imBuf)
                for (i in 0 until nFft) { val idx = fs + i; if (idx < paddedLen) { val w = hannWindow[i]; recL[idx] += reBuf[i] * w; winSum[idx] += w * w } }

                reBuf.fill(0f); imBuf.fill(0f)
                for (f in 0 until dimF) { val o = f * dimT + t; reBuf[f] = outputSpec[2 * planeStride + o]; imBuf[f] = outputSpec[3 * planeStride + o] }
                imBuf[0] = 0f; imBuf[halfFft] = 0f
                for (f in 1 until halfFft) { reBuf[nFft - f] = reBuf[f]; imBuf[nFft - f] = -imBuf[f] }
                fft.inverse(reBuf, imBuf)
                for (i in 0 until nFft) { val idx = fs + i; if (idx < paddedLen) recR[idx] += reBuf[i] * hannWindow[i] }
            }

            for (i in 0 until copyLen) {
                val ws = winSum[pad + i]
                if (ws > 1e-6f) { vocChunkL[i] = (recL[pad + i] / ws) * compensate; vocChunkR[i] = (recR[pad + i] / ws) * compensate }
                else { vocChunkL[i] = 0f; vocChunkR[i] = 0f }
            }
            val fadeLen = min(margin, copyLen / 2)
            for (i in 0 until copyLen) {
                var w = 1.0f
                if (start > 0 && i < fadeLen) w = (i.toFloat() / fadeLen.toFloat()).coerceIn(0.001f, 1.0f)
                else if (start + step < totalLen && i >= copyLen - fadeLen) w = ((copyLen - i).toFloat() / fadeLen.toFloat()).coerceIn(0.001f, 1.0f)
                val g = start + i; outLeft[g] += vocChunkL[i] * w; outRight[g] += vocChunkR[i] * w; outWeight[g] += w
            }
            chunkIdx++
            onProgress(((chunkIdx * 100) / totalChunks).coerceIn(1, 99))
            if (start + chunkSamples >= totalLen) break
            start += step
        }

        for (i in 0 until totalLen) { val w = outWeight[i]; if (w > 1e-6f) { outLeft[i] /= w; outRight[i] /= w } }
        var activeFrames = 0L; var musicFrames = 0L; val gateWin = TARGET_SR / 20; var peak = 1e-6f; var pos = 0
        while (pos < totalLen) {
            val end = min(totalLen, pos + gateWin)
            var mixE = 0.0; var vocE = 0.0; var instE = 0.0
            for (i in pos until end) {
                val ml = left[i].toDouble(); val mr = right[i].toDouble()
                val vl = outLeft[i].toDouble(); val vr = outRight[i].toDouble()
                mixE += ml * ml + mr * mr; vocE += vl * vl + vr * vr
                instE += (ml - vl) * (ml - vl) + (mr - vr) * (mr - vr)
            }
            val n = (end - pos).toDouble()
            if (sqrt(mixE / (2.0 * n)) > 0.015) {
                activeFrames++
                val vR = sqrt(vocE / (2.0 * n)); val iR = sqrt(instE / (2.0 * n))
                if (instE / (mixE + 1e-9) > 0.42 && iR > 0.018) musicFrames++
                if (vR < 0.007 && iR > vR * 3.5) for (i in pos until end) { outLeft[i] *= 0.08f; outRight[i] *= 0.08f }
            }
            for (i in pos until end) { val a = max(abs(outLeft[i]), abs(outRight[i])); if (a > peak) peak = a }
            pos = end
        }
        val gain = if (vocalBoost && peak > 0.02f) (0.88f / peak).coerceIn(0.9f, 2.2f) else 1.0f
        for (i in 0 until totalLen) { outLeft[i] = (outLeft[i] * gain).coerceIn(-0.98f, 0.98f); outRight[i] = (outRight[i] * gain).coerceIn(-0.98f, 0.98f) }
        onProgress(100)
        return SeparationResult(outLeft, outRight, TARGET_SR, if (activeFrames > 0L) musicFrames.toDouble() / activeFrames else 0.0)
    }

    private fun resampleLinear(input: FloatArray, srcSr: Int, dstSr: Int): FloatArray {
        if (input.isEmpty() || srcSr == dstSr) return input
        val ratio = srcSr.toDouble() / dstSr.toDouble(); val outLen = max(1, (input.size / ratio).toInt())
        val out = FloatArray(outLen); val last = input.size - 1
        for (i in 0 until outLen) {
            val pos = i * ratio; val i0 = pos.toInt().coerceIn(0, last); val i1 = (i0 + 1).coerceAtMost(last)
            out[i] = input[i0] + (input[i1] - input[i0]) * (pos - i0).toFloat()
        }
        return out
    }

    private class MixedRadixFft(private val n: Int) {
        private val m: Int; private val p: Int
        private val bitRev: IntArray; private val rad2Cos: FloatArray; private val rad2Sin: FloatArray
        private val twCos: FloatArray; private val twSin: FloatArray
        private val subRe: Array<FloatArray>; private val subIm: Array<FloatArray>
        init {
            var tmpP = 1; var tmpM = n
            while (tmpM % 2 == 0) { tmpM /= 2; tmpP *= 2 }
            m = tmpM; p = tmpP
            bitRev = IntArray(p); val bits = Integer.numberOfTrailingZeros(p)
            for (i in 0 until p) bitRev[i] = Integer.reverse(i) ushr (32 - bits)
            rad2Cos = FloatArray(p / 2); rad2Sin = FloatArray(p / 2)
            for (i in 0 until p / 2) { val a = -2.0 * PI * i / p; rad2Cos[i] = cos(a).toFloat(); rad2Sin[i] = sin(a).toFloat() }
            twCos = FloatArray(n * m); twSin = FloatArray(n * m)
            if (m > 1) for (o in 0 until n) for (r in 0 until m) {
                val a = -2.0 * PI * (o.toLong() * r.toLong()) / n
                twCos[o * m + r] = cos(a).toFloat(); twSin[o * m + r] = sin(a).toFloat()
            }
            subRe = Array(m) { FloatArray(p) }; subIm = Array(m) { FloatArray(p) }
        }
        fun forward(re: FloatArray, im: FloatArray) {
            if (m == 1) { fftRadix2(re, im); return }
            for (r in 0 until m) {
                var src = r; for (i in 0 until p) { subRe[r][i] = re[src]; subIm[r][i] = im[src]; src += m }
                fftRadix2(subRe[r], subIm[r])
            }
            for (j in 0 until m) for (k in 0 until p) {
                val o = j * p + k; val b = o * m; var sr = 0f; var si = 0f
                for (r in 0 until m) { sr += subRe[r][k] * twCos[b + r] - subIm[r][k] * twSin[b + r]; si += subRe[r][k] * twSin[b + r] + subIm[r][k] * twCos[b + r] }
                re[o] = sr; im[o] = si
            }
        }
        fun inverse(re: FloatArray, im: FloatArray) {
            for (i in 0 until n) im[i] = -im[i]; forward(re, im)
            val inv = 1.0f / n; for (i in 0 until n) { re[i] *= inv; im[i] = -im[i] * inv }
        }
        private fun fftRadix2(re: FloatArray, im: FloatArray) {
            for (i in 0 until p) { val j = bitRev[i]; if (j > i) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t } }
            var len = 2
            while (len <= p) {
                val half = len shr 1; val step = p / len; var i = 0
                while (i < p) {
                    var tw = 0
                    for (j in 0 until half) {
                        val wr = rad2Cos[tw]; val wi = rad2Sin[tw]; val u = i + j; val v = u + half
                        val vr = re[v] * wr - im[v] * wi; val vi = re[v] * wi + im[v] * wr
                        re[v] = re[u] - vr; im[v] = im[u] - vi; re[u] += vr; im[u] += vi; tw += step
                    }
                    i += len
                }
                len = len shl 1
            }
        }
    }
}
