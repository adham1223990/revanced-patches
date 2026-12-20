package app.revanced.extension.youtube.patches.noharam

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import app.revanced.extension.shared.utils.Logger
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal object NoHaramFastEnhancer {
    private const val MODEL_ASSET = "noharam_fe.onnx"
    const val TARGET_SR = 48000

    private val initLock = Any()
    @Volatile private var ortEnv: OrtEnvironment? = null
    @Volatile private var ortSession: OrtSession? = null
    @Volatile private var hopSize: Int = 512
    @Volatile private var cacheInNames: List<String> = emptyList()
    @Volatile private var cacheOutNames: List<String> = emptyList()
    @Volatile private var cacheShapes: List<LongArray> = emptyList()
    @Volatile private var initialized = false
    @Volatile private var initError: String? = null

    fun getLastError(): String = initError ?: "Unknown ONNX error"

    fun ensureLoaded(ctx: Context): Boolean {
        if (initialized && ortSession != null) return true
        synchronized(initLock) {
            if (initialized && ortSession != null) return true
            try {
                val modelFile = File(ctx.filesDir, MODEL_ASSET)
                if (!modelFile.exists() || modelFile.length() < 80_000L) {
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
                opts.setIntraOpNumThreads(1)
                opts.setInterOpNumThreads(1)

                val session = env.createSession(modelFile.absolutePath, opts)
                val cIn = session.inputInfo.keys.filter { it.startsWith("cache_in_") }
                    .sortedBy { it.substringAfterLast('_').toIntOrNull() ?: 0 }
                val cOut = session.outputInfo.keys.filter { it.startsWith("cache_out_") }
                    .sortedBy { it.substringAfterLast('_').toIntOrNull() ?: 0 }

                val wavInfo = session.inputInfo["wav_in"]?.info as? TensorInfo
                if (wavInfo != null && wavInfo.shape.size >= 2 && wavInfo.shape[1] > 0) {
                    hopSize = wavInfo.shape[1].toInt()
                }
                val shapes = cIn.map { name ->
                    val info = session.inputInfo[name]?.info as? TensorInfo
                    if (info != null) LongArray(info.shape.size) { idx -> if (info.shape[idx] > 0) info.shape[idx] else 1L }
                    else longArrayOf(1L)
                }

                cacheInNames = cIn; cacheOutNames = cOut; cacheShapes = shapes
                ortEnv = env; ortSession = session; initialized = true; initError = null
                return true
            } catch (ex: Throwable) {
                initError = ex.message ?: ex.javaClass.simpleName
                Logger.printException({ "NoHaram FastEnhancer load failed" }, ex)
                return false
            }
        }
    }

    internal class StreamState {
        private val hop = hopSize
        private val wavShape = longArrayOf(1L, hop.toLong())
        private val wavBuf = allocDirect(hop)
        private val leftCaches = Array(cacheShapes.size) { i -> FloatArray(cacheShapes[i].fold(1L) { a, v -> a * v }.toInt()) }
        private val rightCaches = Array(cacheShapes.size) { i -> FloatArray(cacheShapes[i].fold(1L) { a, v -> a * v }.toInt()) }
        private val cacheBufs = Array(cacheShapes.size) { i -> allocDirect(leftCaches[i].size) }
        private val hopArrL = FloatArray(hop)
        private val hopArrR = FloatArray(hop)
        private val outArr = FloatArray(hop)
        private var monoSynced = true

        fun reset() {
            for (c in leftCaches) c.fill(0f)
            for (c in rightCaches) c.fill(0f)
            monoSynced = true
        }

        fun processChunk(
            inLeft: FloatArray, inRight: FloatArray, inSampleRate: Int,
            vocalBoost: Boolean, isCancelled: () -> Boolean,
        ): Pair<FloatArray, FloatArray> {
            val env = ortEnv!!; val session = ortSession!!
            val left = if (inSampleRate != TARGET_SR) resampleLinear(inLeft, inSampleRate, TARGET_SR) else inLeft
            val right = if (inSampleRate != TARGET_SR) resampleLinear(inRight, inSampleRate, TARGET_SR) else inRight
            val totalLen = min(left.size, right.size)
            val outL = FloatArray(totalLen); val outR = FloatArray(totalLen)
            var peak = 1e-5f
            var pos = 0

            while (pos < totalLen && !isCancelled()) {
                val copyLen = min(hop, totalLen - pos)
                System.arraycopy(left, pos, hopArrL, 0, copyLen)
                System.arraycopy(right, pos, hopArrR, 0, copyLen)
                if (copyLen < hop) { hopArrL.fill(0f, copyLen, hop); hopArrR.fill(0f, copyLen, hop) }

                var isMono = true
                for (i in 0 until copyLen) { if (abs(hopArrL[i] - hopArrR[i]) > 1e-4f) { isMono = false; break } }

                runHop(env, session, hopArrL, leftCaches)
                System.arraycopy(outArr, 0, outL, pos, copyLen)

                if (isMono && monoSynced) {
                    System.arraycopy(outArr, 0, outR, pos, copyLen)
                } else {
                    if (monoSynced) {
                        for (i in leftCaches.indices) System.arraycopy(leftCaches[i], 0, rightCaches[i], 0, leftCaches[i].size)
                        monoSynced = false
                    }
                    runHop(env, session, hopArrR, rightCaches)
                    System.arraycopy(outArr, 0, outR, pos, copyLen)
                }
                for (i in pos until pos + copyLen) {
                    val a = max(abs(outL[i]), abs(outR[i])); if (a > peak) peak = a
                }
                pos += hop
            }
            val gain = if (vocalBoost && peak > 0.02f) (0.88f / peak).coerceIn(0.95f, 1.8f) else 1.0f
            for (i in 0 until totalLen) {
                outL[i] = (outL[i] * gain).coerceIn(-0.98f, 0.98f)
                outR[i] = (outR[i] * gain).coerceIn(-0.98f, 0.98f)
            }
            return Pair(outL, outR)
        }

        private fun runHop(env: OrtEnvironment, session: OrtSession, wav: FloatArray, caches: Array<FloatArray>) {
            val feeds = HashMap<String, OnnxTensor>(cacheInNames.size + 1)
            val toClose = ArrayList<OnnxTensor>(cacheInNames.size + 1)
            try {
                wavBuf.clear(); wavBuf.put(wav); wavBuf.rewind()
                val wt = OnnxTensor.createTensor(env, wavBuf, wavShape)
                feeds["wav_in"] = wt; toClose.add(wt)
                for (i in cacheInNames.indices) {
                    val cb = cacheBufs[i]; cb.clear(); cb.put(caches[i]); cb.rewind()
                    val ct = OnnxTensor.createTensor(env, cb, cacheShapes[i])
                    feeds[cacheInNames[i]] = ct; toClose.add(ct)
                }
                session.run(feeds).use { res ->
                    val vo = res.get("wav_out")
                    val fb = ((if (vo.isPresent) vo.get() else res[0]) as OnnxTensor).floatBuffer
                    fb.rewind(); fb.get(outArr, 0, min(outArr.size, fb.remaining()))
                    for (i in cacheOutNames.indices) {
                        val co = res.get(cacheOutNames[i])
                        if (co.isPresent) {
                            val cfb = (co.get() as OnnxTensor).floatBuffer
                            cfb.rewind(); cfb.get(caches[i], 0, min(caches[i].size, cfb.remaining()))
                        }
                    }
                }
            } finally { for (t in toClose) try { t.close() } catch (_: Exception) {} }
        }
    }

    fun newStream(ctx: Context): StreamState {
        if (!ensureLoaded(ctx)) throw IllegalStateException(getLastError())
        return StreamState()
    }

    fun separate(
        ctx: Context, inLeft: FloatArray, inRight: FloatArray, inSampleRate: Int,
        vocalBoost: Boolean, shouldYield: () -> Boolean, onProgress: (Int) -> Unit,
    ): SeparationResult {
        val st = newStream(ctx)
        val res = st.processChunk(inLeft, inRight, inSampleRate, vocalBoost, shouldYield)
        onProgress(100)
        return SeparationResult(res.first, res.second, TARGET_SR, 0.0)
    }

    private fun allocDirect(size: Int): FloatBuffer =
        ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    private fun resampleLinear(input: FloatArray, srcSr: Int, dstSr: Int): FloatArray {
        if (input.isEmpty() || srcSr == dstSr) return input
        val ratio = srcSr.toDouble() / dstSr.toDouble()
        val outLen = max(1, (input.size / ratio).toInt())
        val out = FloatArray(outLen); val last = input.size - 1
        for (i in 0 until outLen) {
            val p = i * ratio; val i0 = p.toInt().coerceIn(0, last); val i1 = (i0 + 1).coerceAtMost(last)
            out[i] = input[i0] + (input[i1] - input[i0]) * (p - i0).toFloat()
        }
        return out
    }
}
