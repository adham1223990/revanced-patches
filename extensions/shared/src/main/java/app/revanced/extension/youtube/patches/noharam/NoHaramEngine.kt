package app.revanced.extension.youtube.patches.noharam

import android.media.AudioAttributes
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import app.revanced.extension.shared.innertube.utils.StreamingDataOuterClassUtils
import app.revanced.extension.shared.patches.AppCheckPatch.IS_YOUTUBE
import app.revanced.extension.shared.settings.BaseSettings
import app.revanced.extension.shared.utils.Logger
import app.revanced.extension.shared.utils.Utils
import app.revanced.extension.youtube.shared.VideoInformation
import com.google.protos.youtube.api.innertube.StreamingDataOuterClass.StreamingData
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

@Suppress("unused", "DEPRECATION")
object NoHaramEngine {
    private const val MAX_AUDIO_BYTES = 55L * 1024L * 1024L
    private const val MAX_CACHE_BYTES = 140L * 1024L * 1024L
    private const val MAX_PRELOAD_SHORTS = 5

    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerPool = Executors.newFixedThreadPool(4)
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
            .callTimeout(75, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val audioUrls = ConcurrentHashMap<String, String>()
    private val shortIds = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val inProgress = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val blockedIds = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val preloadOrder = ArrayDeque<String>()

    @Volatile private var currentVideoId: String = ""
    @Volatile private var isYouTubePlaying: Boolean = false
    @Volatile private var activeTrack: WeakReference<AudioTrack>? = null
    @Volatile private var cleanPlayer: MediaPlayer? = null
    @Volatile private var cleanPlayerVideoId: String = ""
    private val playerLock = Any()

    private fun isLocalIsolationActive(): Boolean {
        if (!IS_YOUTUBE) return false
        if (!BaseSettings.NOHARAM_ENABLED.get()) return false
        return BaseSettings.NOHARAM_MODE.get() != "fast"
    }

    @JvmStatic
    fun hookSetVolume(track: AudioTrack, gain: Float): Int {
        activeTrack = WeakReference(track)
        return track.setVolume(if (isLocalIsolationActive()) 0.0f else gain)
    }

    @JvmStatic
    fun hookSetStereoVolume(track: AudioTrack, left: Float, right: Float): Int {
        activeTrack = WeakReference(track)
        return if (isLocalIsolationActive()) track.setStereoVolume(0.0f, 0.0f)
        else track.setStereoVolume(left, right)
    }

    @JvmStatic
    fun hookPlay(track: AudioTrack) {
        activeTrack = WeakReference(track)
        isYouTubePlaying = true
        if (isLocalIsolationActive()) {
            try { track.setVolume(0.0f) } catch (_: Exception) {}
            track.play()
            syncStartCurrentVideo()
        } else {
            try { track.setVolume(1.0f) } catch (_: Exception) {}
            track.play()
            stopCleanPlayer()
        }
    }

    @JvmStatic
    fun hookPause(track: AudioTrack) {
        isYouTubePlaying = false
        pauseCleanPlayer()
        track.pause()
    }

    @JvmStatic
    fun hookStop(track: AudioTrack) {
        isYouTubePlaying = false
        stopCleanPlayer()
        track.stop()
    }

    @JvmStatic
    fun hookRelease(track: AudioTrack) {
        isYouTubePlaying = false
        stopCleanPlayer()
        track.release()
    }

    @JvmStatic
    fun onPlayerResponseVideoId(videoId: String, isShort: Boolean) {
        if (videoId.isEmpty() || !isLocalIsolationActive()) return
        if (isShort) {
            shortIds.add(videoId)
            if (BaseSettings.NOHARAM_PRELOAD_SHORTS.get() && audioUrls.containsKey(videoId)) {
                enqueuePreloadShort(videoId)
            }
        }
    }

    @JvmStatic
    fun onVideoIdChanged(videoId: String) {
        if (videoId.isEmpty() || videoId == currentVideoId) return
        currentVideoId = videoId
        stopCleanPlayer()
        if (!isLocalIsolationActive()) return
        try { activeTrack?.get()?.setVolume(0.0f) } catch (_: Exception) {}
        syncStartCurrentVideo()
    }

    @JvmStatic
    fun onVideoTime(timeMs: Long) {
        if (!isLocalIsolationActive() || !isYouTubePlaying) return
        try { activeTrack?.get()?.setVolume(0.0f) } catch (_: Exception) {}
        synchronized(playerLock) {
            val mp = cleanPlayer ?: return
            if (cleanPlayerVideoId == currentVideoId && mp.isPlaying) {
                val drift = abs(mp.currentPosition.toLong() - timeMs)
                if (drift > 380L && timeMs >= 0 && timeMs < mp.duration) {
                    mp.seekTo(timeMs.toInt())
                }
            }
        }
    }

    @JvmStatic
    fun onStreamingDataFetched(videoId: String, streamingData: StreamingData?) {
        if (videoId.isEmpty() || streamingData == null || !isLocalIsolationActive()) return
        val extracted = extractBestAudioUrl(streamingData) ?: return
        audioUrls[videoId] = extracted.first
        val isShort = shortIds.contains(videoId) || (extracted.second in 1L..65_000L)
        if (isShort) shortIds.add(videoId)

        if (videoId == currentVideoId) {
            triggerIsolation(videoId, isShort, notifyWait = !isShort)
        } else if (isShort && BaseSettings.NOHARAM_PRELOAD_SHORTS.get()) {
            enqueuePreloadShort(videoId)
        }
    }

    private fun enqueuePreloadShort(videoId: String) {
        synchronized(preloadOrder) {
            if (preloadOrder.contains(videoId)) return
            preloadOrder.addLast(videoId)
            while (preloadOrder.size > MAX_PRELOAD_SHORTS) preloadOrder.removeFirst()
        }
        triggerIsolation(videoId, isShort = true, notifyWait = false)
    }

    private fun syncStartCurrentVideo() {
        val vid = currentVideoId
        if (vid.isEmpty()) return
        val isShort = shortIds.contains(vid)
        if (blockedIds.contains(vid)) return
        val file = getCleanFile(vid)
        if (file != null && file.exists() && file.length() > 44L) {
            startCleanPlayer(vid, file, isShort)
        } else if (audioUrls.containsKey(vid)) {
            triggerIsolation(vid, isShort, notifyWait = !isShort)
        }
    }

    private fun triggerIsolation(videoId: String, isShort: Boolean, notifyWait: Boolean) {
        val existing = getCleanFile(videoId)
        if (existing != null && existing.exists() && existing.length() > 44L) {
            if (videoId == currentVideoId && isYouTubePlaying) startCleanPlayer(videoId, existing, isShort)
            return
        }
        if (!inProgress.add(videoId)) return
        if (notifyWait && videoId == currentVideoId) {
            mainHandler.post { Utils.showToastShort("NoHaram: Isolating music locally...") }
        }
        workerPool.execute {
            try {
                val url = audioUrls[videoId] ?: return@execute
                val clean = isolateToWav(videoId, url)
                if (clean != null && videoId == currentVideoId && isYouTubePlaying) {
                    startCleanPlayer(videoId, clean, isShort)
                    if (!isShort && VideoInformation.getVideoTime() in 1L..6000L) {
                        mainHandler.post { VideoInformation.seekTo(0L) }
                    }
                }
            } catch (ex: Exception) {
                Logger.printException({ "NoHaram isolation error for $videoId" }, ex)
                if (!BaseSettings.NOHARAM_FAIL_SAFE.get() && videoId == currentVideoId) {
                    try { activeTrack?.get()?.setVolume(1.0f) } catch (_: Exception) {}
                }
            } finally {
                inProgress.remove(videoId)
            }
        }
    }

    private fun startCleanPlayer(videoId: String, file: File, isShort: Boolean) {
        synchronized(playerLock) {
            try {
                if (cleanPlayerVideoId == videoId && cleanPlayer != null) {
                    if (!cleanPlayer!!.isPlaying) cleanPlayer!!.start()
                    return
                }
                releasePlayerLocked()
                val mp = MediaPlayer()
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                mp.setDataSource(file.absolutePath)
                mp.isLooping = isShort
                mp.prepare()
                val pos = if (isShort) 0 else VideoInformation.getVideoTime().toInt()
                if (pos in 300 until mp.duration) mp.seekTo(pos)
                mp.start()
                cleanPlayer = mp
                cleanPlayerVideoId = videoId
            } catch (ex: Exception) {
                Logger.printException({ "NoHaram clean player failed" }, ex)
                releasePlayerLocked()
            }
        }
    }

    private fun pauseCleanPlayer() {
        synchronized(playerLock) {
            try { if (cleanPlayer?.isPlaying == true) cleanPlayer?.pause() } catch (_: Exception) {}
        }
    }

    private fun stopCleanPlayer() {
        synchronized(playerLock) { releasePlayerLocked() }
    }

    private fun releasePlayerLocked() {
        try { cleanPlayer?.stop() } catch (_: Exception) {}
        try { cleanPlayer?.release() } catch (_: Exception) {}
        cleanPlayer = null
        cleanPlayerVideoId = ""
    }

    private fun extractBestAudioUrl(streamingData: StreamingData): Pair<String, Long>? {
        val list = StreamingDataOuterClassUtils.getAdaptiveFormats(streamingData) ?: return null
        var bestUrl: String? = null
        var bestScore = Int.MAX_VALUE
        var bestDur = 0L
        for (item in list) {
            if (item == null) continue
            try {
                val cls = item.javaClass
                val mime = cls.getField("g").apply { isAccessible = true }.get(item) as? String ?: continue
                if (!mime.startsWith("audio/")) continue
                val url = cls.getField("f").apply { isAccessible = true }.get(item) as? String ?: continue
                if (!url.startsWith("http")) continue
                val bitrate = (cls.getField("i").apply { isAccessible = true }.get(item) as? Int) ?: 128000
                val dur = (cls.getField("F").apply { isAccessible = true }.get(item) as? Long) ?: 0L
                val fmtPenalty = if (mime.contains("mp4")) 0 else 50000
                val score = fmtPenalty + abs(bitrate - 96000)
                if (score < bestScore) {
                    bestScore = score; bestUrl = url; bestDur = dur
                }
            } catch (_: Exception) {}
        }
        return bestUrl?.let { Pair(it, bestDur) }
    }

    private fun getCacheDir(): File? {
        val ctx = Utils.getContext() ?: return null
        return File(ctx.cacheDir, "noharam_audio").apply { if (!exists()) mkdirs() }
    }

    private fun getCleanFile(videoId: String): File? {
        val dir = getCacheDir() ?: return null
        val key = sha256("$videoId|${BaseSettings.NOHARAM_MODE.get()}|${BaseSettings.NOHARAM_SENSITIVITY.get()}")
        return File(dir, "clean_$key.wav")
    }

    private fun pruneCache(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= MAX_CACHE_BYTES) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(12).joinToString("") { "%02x".format(it) }

    private class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
        private var z1 = 0.0; private var z2 = 0.0
        fun process(x: Double): Double {
            val y = b0 * x + z1; z1 = b1 * x - a1 * y + z2; z2 = b2 * x - a2 * y; return y
        }
        companion object {
            fun hp(fs: Double, fc: Double): Biquad {
                val w = 2.0 * PI * fc / fs; val c = cos(w); val a = sin(w) / 1.4142; val a0 = 1.0 + a
                return Biquad(((1.0 + c) / 2.0) / a0, (-(1.0 + c)) / a0, ((1.0 + c) / 2.0) / a0, (-2.0 * c) / a0, (1.0 - a) / a0)
            }
            fun lp(fs: Double, fc: Double): Biquad {
                val w = 2.0 * PI * fc / fs; val c = cos(w); val a = sin(w) / 1.4142; val a0 = 1.0 + a
                return Biquad(((1.0 - c) / 2.0) / a0, (1.0 - c) / a0, ((1.0 - c) / 2.0) / a0, (-2.0 * c) / a0, (1.0 - a) / a0)
            }
        }
    }

    private fun isolateToWav(videoId: String, url: String): File? {
        val dir = getCacheDir() ?: return null
        val outFile = getCleanFile(videoId) ?: return null
        if (outFile.exists() && outFile.length() > 44L) return outFile

        val raw = File(dir, "raw_${sha256(videoId)}.tmp")
        val wip = File(dir, "wip_${sha256(videoId)}.wav")
        try {
            val req = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Linux; Android 14)").build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                val stream = resp.body?.byteStream() ?: throw IllegalStateException("Empty body")
                var total = 0L
                stream.use { inp ->
                    FileOutputStream(raw).use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = inp.read(buf); if (n <= 0) break
                            total += n; if (total > MAX_AUDIO_BYTES) throw IllegalStateException("Too large")
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
            val detected = decodeAndIsolate(raw, wip)
            if (detected && BaseSettings.NOHARAM_MODE.get() == "strict_mute") {
                wip.delete(); blockedIds.add(videoId)
                if (videoId == currentVideoId) mainHandler.post { Utils.showToastShort("NoHaram: Music detected (muted)") }
                return null
            }
            if (outFile.exists()) outFile.delete()
            if (!wip.renameTo(outFile)) { wip.copyTo(outFile, true); wip.delete() }
            pruneCache(dir)
            return outFile
        } finally { raw.delete(); if (wip.exists()) wip.delete() }
    }

    private fun decodeAndIsolate(input: File, outWav: File): Boolean {
        val ex = MediaExtractor(); ex.setDataSource(input.absolutePath)
        var tIdx = -1; var fmt: MediaFormat? = null
        for (i in 0 until ex.trackCount) {
            val f = ex.getTrackFormat(i)
            if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) { tIdx = i; fmt = f; break }
        }
        if (tIdx < 0 || fmt == null) { ex.release(); throw IllegalStateException("No audio track") }
        ex.selectTrack(tIdx)
        var sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
        val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(fmt, null, null, 0); codec.start()

        var hp1 = Biquad.hp(sr.toDouble(), 240.0); var hp2 = Biquad.hp(sr.toDouble(), 240.0)
        var lp1 = Biquad.lp(sr.toDouble(), 3400.0); var lp2 = Biquad.lp(sr.toDouble(), 3400.0)
        var bassLp = Biquad.lp(sr.toDouble(), 170.0)
        var totF = 0L; var musF = 0L; var dataBytes = 0L
        val info = MediaCodec.BufferInfo(); var inDone = false; var outDone = false

        BufferedOutputStream(FileOutputStream(outWav), 32 * 1024).use { out ->
            out.write(ByteArray(44)); val pcm = ByteArray(16 * 1024)
            try {
                while (!outDone) {
                    if (!inDone) {
                        val ii = codec.dequeueInputBuffer(10_000L)
                        if (ii >= 0) {
                            val sz = ex.readSampleData(codec.getInputBuffer(ii)!!, 0)
                            if (sz < 0) { codec.queueInputBuffer(ii, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                            else { codec.queueInputBuffer(ii, 0, sz, ex.sampleTime, 0); ex.advance() }
                        }
                    }
                    val oi = codec.dequeueOutputBuffer(info, 10_000L)
                    if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val of = codec.outputFormat
                        sr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        hp1 = Biquad.hp(sr.toDouble(), 240.0); hp2 = Biquad.hp(sr.toDouble(), 240.0)
                        lp1 = Biquad.lp(sr.toDouble(), 3400.0); lp2 = Biquad.lp(sr.toDouble(), 3400.0); bassLp = Biquad.lp(sr.toDouble(), 170.0)
                    } else if (oi >= 0) {
                        val ob = codec.getOutputBuffer(oi)
                        if (ob != null && info.size > 0) {
                            ob.position(info.offset); ob.limit(info.offset + info.size)
                            val sl = ob.slice().order(ByteOrder.LITTLE_ENDIAN)
                            val frames = (info.size / 2) / ch
                            var mE = 0.0; var sE = 0.0; var bE = 0.0; var spE = 0.0; var p = 0
                            for (f in 0 until frames) {
                                val l = sl.short.toDouble() / 32768.0
                                val r = if (ch >= 2) { val s = sl.short.toDouble() / 32768.0; for (k in 2 until ch) sl.short; s } else l
                                val mid = 0.5 * (l + r); val side = 0.5 * (l - r); val bass = bassLp.process(mid)
                                val sp = lp2.process(lp1.process(hp2.process(hp1.process(mid))))
                                val sup = if (ch >= 2) (1.0 - (abs(side) / (abs(mid) + 1e-4) * 1.18).coerceIn(0.0, 0.94)) else 1.0
                                val cl = (sp * sup * 1.25).coerceIn(-0.98, 0.98)
                                mE += mid * mid; sE += side * side; bE += bass * bass; spE += sp * sp
                                val v = (cl * 32767.0).toInt().coerceIn(-32768, 32767)
                                pcm[p++] = (v and 0xFF).toByte(); pcm[p++] = ((v shr 8) and 0xFF).toByte()
                                if (p >= pcm.size - 2) { out.write(pcm, 0, p); dataBytes += p; p = 0 }
                            }
                            if (p > 0) { out.write(pcm, 0, p); dataBytes += p }
                            if (frames > 0 && sqrt((mE + sE) / frames) > 0.012) {
                                totF++
                                if (sE / (mE + 1e-9) > 0.14 || bE / (mE + 1e-9) > 0.24 || 1.0 - (spE / (mE + 1e-9)).coerceIn(0.0, 1.0) > 0.58) musF++
                            }
                        }
                        codec.releaseOutputBuffer(oi, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true
                    }
                }
            } finally { try { codec.stop() } catch (_: Exception) {}; codec.release(); ex.release() }
        }
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray()); hdr.putInt((36L + dataBytes).toInt()); hdr.put("WAVEfmt ".toByteArray())
        hdr.putInt(16); hdr.putShort(1); hdr.putShort(1); hdr.putInt(sr); hdr.putInt(sr * 2)
        hdr.putShort(2); hdr.putShort(16); hdr.put("data".toByteArray()); hdr.putInt(dataBytes.toInt())
        RandomAccessFile(outWav, "rw").use { it.seek(0); it.write(hdr.array()) }
        val ratio = if (totF > 0L) musF.toDouble() / totF.toDouble() else 0.0
        val thr = when (BaseSettings.NOHARAM_SENSITIVITY.get()) { "low" -> 0.55; "medium" -> 0.36; else -> 0.22 }
        return ratio >= thr
    }
}
