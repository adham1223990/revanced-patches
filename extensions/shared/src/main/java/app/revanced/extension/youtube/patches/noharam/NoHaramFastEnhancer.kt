package app.revanced.extension.youtube.patches.noharam

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import app.revanced.extension.shared.utils.Logger
import java.io.File
import java.io.FileOutputStream
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal object NoHaramFastEnhancer {
    private const val MODEL_ASSET = "noharam_fe.onnx"
    private const val TARGET_SR = 48000

    private val initLock = Any()
    @Volatile private var ortEnv: OrtEnvironment? = null
    @Volatile private var ortSession: OrtSession? = null
    @Volatile private var hopSize: Int = 512
    @Volatile private var cacheInNames: List<String> = emptyList()
    @Volatile private var cacheOutNames: List<String> = emptyList()
    @Volatile private var cacheShapes: List<LongArray> = emptyList()
    @Volatile private var initialized = false
    @Volatile private var initFailed = false

    fun ensureLoaded(ctx: Context): Boolean {
        if (initialized && ortSession != null) return true
        if (initFailed) return false
        synchronized(initLock) {
            if (initialized && ortSession != null) return true
            if (initFailed) return false
            try {
                val modelFile = File(ctx.filesDir, MODEL_ASSET)
                if (!modelFile.exists() || modelFile.length() < 50_000L) {
                    val tmp = File(ctx.filesDir, "$MODEL_ASSET.tmp")
                    ctx.assets.open(MODEL_ASSET).use { inp ->
                        FileOutputStream(tmp).use { out ->
                            val buf = ByteArray(32 * 1024)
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
                opts.setCPUArenaAllocator(false)
                opts.setMemoryPatternOptimization(false)
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.EXTENDED_OPT)
                opts.setIntraOpNumThreads(2)
                opts.setInterOpNumThreads(1)

                val session = env.createSession(modelFile.absolutePath, opts)
                val inNames = session.inputInfo.keys
                val outNames = session.outputInfo.keys

                val cIn = inNames.filter { it.startsWith("cache_in_") }
                    .sortedBy { it.substringAfterLast('_').toIntOrNull() ?: 0 }
                val cOut = outNames.filter { it.startsWith("cache_out_") }
                    .sortedBy { it.substringAfterLast('_').toIntOrNull() ?: 0 }

                val wavInfo = session.inputInfo["wav_in"]?.info as? TensorInfo
                if (wavInfo != null && wavInfo.shape.size >= 2 && wavInfo.shape[1] > 0) {
                    hopSize = wavInfo.shape[1].toInt()
                }

                val shapes = cIn.map { name ->
                    val info = session.inputInfo[name]?.info as? TensorInfo
                    if (info != null) {
                        LongArray(info.shape.size) { idx -> if (info.shape[idx] > 0) info.shape[idx] else 1L }
                    } else {
                        longArrayOf(1L)
                    }
                }

                cacheInNames = cIn
                cacheOutNames = cOut
                cacheShapes = shapes
                ortEnv = env
                ortSession = session
                initialized = true
                return true
            } catch (ex: Throwable) {
                Logger.printException({ "NoHaram FastEnhancer load failed" }, ex)
                initFailed = true
                return false
            }
        }
    }

    fun separate(
        ctx: Context,
        inLeft: FloatArray,
        inRight: FloatArray,
        inSampleRate: Int,
        vocalBoost: Boolean,
        shouldYield: () -> Boolean,
        onProgress: (Int) -> Unit,
    ): SeparationResult {
        if (!ensureLoaded(ctx)) {
            throw IllegalStateException("FastEnhancer ONNX model unavailable")
        }
        val env = ortEnv!!
        val session = ortSession!!
        val hop = hopSize

        val left = if (inSampleRate != TARGET_SR) resampleLinear(inLeft, inSampleRate, TARGET_SR) else inLeft
        val right = if (inSampleRate != TARGET_SR) resampleLinear(inRight, inSampleRate, TARGET_SR) else inRight
        val totalLen = min(left.size, right.size)
        if (totalLen <= 0) return SeparationResult(FloatArray(0), FloatArray(0), TARGET_SR, 0.0)

        val outLeft = FloatArray(totalLen)
        val outRight = FloatArray(totalLen)

        val leftCaches = Array(cacheShapes.size) { i ->
            val size = cacheShapes[i].fold(1L) { acc, v -> acc * v }.toInt()
            FloatArray(size)
        }
        val rightCaches = Array(cacheShapes.size) { i ->
            val size = cacheShapes[i].fold(1L) { acc, v -> acc * v }.toInt()
            FloatArray(size)
        }

        val hopBufL = FloatArray(hop)
        val hopBufR = FloatArray(hop)
        val wavShape = longArrayOf(1L, hop.toLong())
        val totalHops = max(1, (totalLen + hop - 1) / hop)
        var monoSynced = true

        var pos = 0
        var hIdx = 0
        while (pos < totalLen) {
            if (shouldYield()) {
                try { Thread.sleep(10L) } catch (_: InterruptedException) {}
            }
            val copyLen = min(hop, totalLen - pos)
            System.arraycopy(left, pos, hopBufL, 0, copyLen)
            System.arraycopy(right, pos, hopBufR, 0, copyLen)
            if (copyLen < hop) {
                hopBufL.fill(0f, copyLen, hop)
                hopBufR.fill(0f, copyLen, hop)
            }

            var isMono = true
            for (i in 0 until copyLen) {
                if (abs(hopBufL[i] - hopBufR[i]) > 1e-4f) {
                    isMono = false
                    break
                }
            }

            val resL = runHop(env, session, hopBufL, wavShape, leftCaches)
            System.arraycopy(resL, 0, outLeft, pos, copyLen)

            if (isMono && monoSynced) {
                System.arraycopy(resL, 0, outRight, pos, copyLen)
            } else {
                if (monoSynced) {
                    for (i in leftCaches.indices) {
                        System.arraycopy(leftCaches[i], 0, rightCaches[i], 0, leftCaches[i].size)
                    }
                    monoSynced = false
                }
                val resR = runHop(env, session, hopBufR, wavShape, rightCaches)
                System.arraycopy(resR, 0, outRight, pos, copyLen)
            }

            hIdx++
            if (hIdx % 25 == 0) {
                onProgress(((hIdx * 100) / totalHops).coerceIn(1, 99))
            }
            pos += hop
        }

        // Compute rough music/background reduction ratio & optional Vocal Clarity Boost
        var activeFrames = 0L
        var musicFrames = 0L
        val win = TARGET_SR / 20
        var peak = 1e-6f
        var p = 0
        while (p < totalLen) {
            val end = min(totalLen, p + win)
            var mixE = 0.0; var instE = 0.0
            for (i in p until end) {
                val ml = left[i].toDouble(); val mr = right[i].toDouble()
                val vl = outLeft[i].toDouble(); val vr = outRight[i].toDouble()
                mixE += ml * ml + mr * mr
                instE += (ml - vl) * (ml - vl) + (mr - vr) * (mr - vr)
                val a = max(abs(outLeft[i]), abs(outRight[i]))
                if (a > peak) peak = a
            }
            val n = (end - p).toDouble()
            if (sqrt(mixE / (2.0 * n)) > 0.015) {
                activeFrames++
                if (instE / (mixE + 1e-9) > 0.40) musicFrames++
            }
            p = end
        }

        val gain = if (vocalBoost && peak > 0.02f) (0.88f / peak).coerceIn(0.9f, 2.0f) else 1.0f
        for (i in 0 until totalLen) {
            outLeft[i] = (outLeft[i] * gain).coerceIn(-0.98f, 0.98f)
            outRight[i] = (outRight[i] * gain).coerceIn(-0.98f, 0.98f)
        }

        onProgress(100)
        val ratio = if (activeFrames > 0L) musicFrames.toDouble() / activeFrames.toDouble() else 0.0
        return SeparationResult(outLeft, outRight, TARGET_SR, ratio)
    }

    private fun runHop(
        env: OrtEnvironment,
        session: OrtSession,
        wav: FloatArray,
        wavShape: LongArray,
        caches: Array<FloatArray>,
    ): FloatArray {
        val feeds = HashMap<String, OnnxTensor>(cacheInNames.size + 1)
        val toClose = ArrayList<OnnxTensor>(cacheInNames.size + 1)
        try {
            val wavTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(wav), wavShape)
            feeds["wav_in"] = wavTensor
            toClose.add(wavTensor)

            for (i in cacheInNames.indices) {
                val t = OnnxTensor.createTensor(env, FloatBuffer.wrap(caches[i]), cacheShapes[i])
                feeds[cacheInNames[i]] = t
                toClose.add(t)
            }

            session.run(feeds).use { res ->
                val wavOut = (res.get("wav_out").orElse(res[0]) as OnnxTensor).floatBuffer
                wavOut.rewind()
                val outArr = FloatArray(wav.size)
                wavOut.get(outArr)

                for (i in cacheOutNames.indices) {
                    val outOpt = res.get(cacheOutNames[i])
                    if (outOpt.isPresent) {
                        val fb = (outOpt.get() as OnnxTensor).floatBuffer
                        fb.rewind()
                        val dst = caches[i]
                        fb.get(dst, 0, min(dst.size, fb.remaining()))
                    }
                }
                return outArr
            }
        } finally {
            for (t in toClose) try { t.close() } catch (_: Exception) {}
        }
    }

    private fun resampleLinear(input: FloatArray, srcSr: Int, dstSr: Int): FloatArray {
        if (input.isEmpty() || srcSr == dstSr) return input
        val ratio = srcSr.toDouble() / dstSr.toDouble()
        val outLen = max(1, (input.size / ratio).toInt())
        val out = FloatArray(outLen)
        val last = input.size - 1
        for (i in 0 until outLen) {
            val pos = i * ratio
            val i0 = pos.toInt().coerceIn(0, last)
            val i1 = (i0 + 1).coerceAtMost(last)
            val frac = (pos - i0).toFloat()
            out[i] = input[i0] + (input[i1] - input[i0]) * frac
        }
        return out
    }
}
