package app.revanced.extension.youtube.patches.noharam

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.os.BatteryManager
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
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

@Suppress("unused", "DEPRECATION")
object NoHaramEngine {
    private const val MAX_AUDIO_BYTES = 55L * 1024L * 1024L
    private const val MAX_CACHE_BYTES = 260L * 1024L * 1024L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val fgExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "NoHaram-FG-AI") }
    private val preloadExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "NoHaram-Preload-AI") }
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(35, TimeUnit.SECONDS).callTimeout(90, TimeUnit.SECONDS).followRedirects(true).build()
    }
    private val audioUrls = ConcurrentHashMap<String, String>()
    private val shortIds = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val inProgress = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val blockedIds = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val bgQueue = ConcurrentLinkedDeque<String>()
    private val playingTracks = Collections.newSetFromMap(ConcurrentHashMap<Int, Boolean>())
    private val trackRefs = ConcurrentHashMap<Int, WeakReference<AudioTrack>>()
    @Volatile private var primaryTrackId: Int = 0
    @Volatile private var currentVideoId: String = ""
    @Volatile private var isAppInForeground: Boolean = true
    @Volatile private var isYouTubePlaying: Boolean = false
    @Volatile private var cleanPlayer: MediaPlayer? = null
    @Volatile private var cleanPlayerVideoId: String = ""
    @Volatile private var lastVideoTimeMs: Long = -1L
    @Volatile private var lastSeekSyncMs: Long = 0L
    private val fgPriorityCount = AtomicInteger(0)
    private val playerLock = Any()

    private fun isLocalIsolationActive(): Boolean {
        if (!IS_YOUTUBE) return false
        checkCacheClearTrigger()
        return BaseSettings.NOHARAM_ENABLED.get() && BaseSettings.NOHARAM_MODE.get() != "fast"
    }

    private fun checkCacheClearTrigger() {
        if (BaseSettings.NOHARAM_CLEAR_CACHE.get()) {
            BaseSettings.NOHARAM_CLEAR_CACHE.save(false)
            fgExecutor.execute {
                val dir = getCacheDir() ?: return@execute
                var freed = 0L; var count = 0
                dir.listFiles()?.forEach { f -> if (f.isFile) { val len = f.length(); if (f.delete()) { freed += len; count++ } } }
                blockedIds.clear()
                mainHandler.post { Utils.showToastShort("NoHaram: Cleared $count files (${String.format("%.1f", freed / 1048576.0)} MB)") }
            }
        }
    }

    @JvmStatic fun onMainActivityStart(activity: Activity) {
        isAppInForeground = true
        NoHaramBackgroundService.stopService(activity.applicationContext)
        NoHaramOnboarding.maybeShowPrompt(activity)
        // Lazy load ONNX only when isolating a video (prevents startup freeze)
    }

    @JvmStatic fun onMainActivityStop(activity: Activity) {
        isAppInForeground = false
        if (isLocalIsolationActive() && BaseSettings.NOHARAM_BG_ENABLED.get()) {
            NoHaramBackgroundService.startIfEligible(activity.applicationContext)
        }
    }

    @JvmStatic fun hookSetVolume(track: AudioTrack, gain: Float): Int {
        trackRefs[System.identityHashCode(track)] = WeakReference(track)
        return track.setVolume(if (isLocalIsolationActive()) 0.0f else gain)
    }

    @JvmStatic fun hookSetStereoVolume(track: AudioTrack, left: Float, right: Float): Int {
        trackRefs[System.identityHashCode(track)] = WeakReference(track)
        return if (isLocalIsolationActive()) track.setStereoVolume(0.0f, 0.0f) else track.setStereoVolume(left, right)
    }

    @JvmStatic fun hookPlay(track: AudioTrack) {
        val id = System.identityHashCode(track)
        trackRefs[id] = WeakReference(track); playingTracks.add(id); primaryTrackId = id; isYouTubePlaying = true
        if (isLocalIsolationActive()) {
            try { track.setVolume(0.0f) } catch (_: Exception) {}
            track.play(); syncStartCurrentVideo()
        } else {
            try { track.setVolume(1.0f) } catch (_: Exception) {}
            track.play(); stopCleanPlayer()
        }
    }

    @JvmStatic fun hookPause(track: AudioTrack) {
        val id = System.identityHashCode(track); playingTracks.remove(id)
        if (id == primaryTrackId && playingTracks.isEmpty()) { isYouTubePlaying = false; pauseCleanPlayer() }
        track.pause()
    }

    @JvmStatic fun hookStop(track: AudioTrack) {
        val id = System.identityHashCode(track); playingTracks.remove(id)
        if (id == primaryTrackId && playingTracks.isEmpty()) { isYouTubePlaying = false; stopCleanPlayer() }
        track.stop()
    }

    @JvmStatic fun hookRelease(track: AudioTrack) {
        val id = System.identityHashCode(track); playingTracks.remove(id); trackRefs.remove(id)
        if (id == primaryTrackId && playingTracks.isEmpty()) { isYouTubePlaying = false; stopCleanPlayer() }
        track.release()
    }

    private fun muteAllActiveTracks() {
        val it = trackRefs.entries.iterator()
        while (it.hasNext()) { val t = it.next().value.get(); if (t == null) it.remove() else try { t.setVolume(0.0f) } catch (_: Exception) {} }
    }

    @JvmStatic fun onPlayerResponseVideoId(videoId: String, isShort: Boolean) {
        if (videoId.isEmpty() || !isLocalIsolationActive()) return
        if (isShort) { shortIds.add(videoId); enqueueIfNeeded(videoId, isShort = true) }
    }

    @JvmStatic fun onVideoIdChanged(videoId: String) {
        if (videoId.isEmpty() || videoId == currentVideoId) return
        currentVideoId = videoId; lastVideoTimeMs = -1L; lastSeekSyncMs = 0L; stopCleanPlayer()
        if (!isLocalIsolationActive()) return
        muteAllActiveTracks(); syncStartCurrentVideo()
    }

    @JvmStatic fun onVideoTime(timeMs: Long) {
        if (!isLocalIsolationActive() || !isYouTubePlaying) return
        muteAllActiveTracks()
        val vid = currentVideoId; val isShort = shortIds.contains(vid); val prev = lastVideoTimeMs; lastVideoTimeMs = timeMs
        synchronized(playerLock) {
            val mp = cleanPlayer ?: return
            if (cleanPlayerVideoId != vid || !mp.isPlaying) return
            val now = System.currentTimeMillis(); val dur = mp.duration
            if (dur <= 0 || timeMs < 0 || timeMs >= dur) return
            if (isShort) {
                val looped = prev > 2500L && timeMs < 450L
                val scrubbed = prev >= 0L && abs(timeMs - prev) > 1500L
                if ((looped || scrubbed) && (now - lastSeekSyncMs > 900L)) { mp.seekTo(if (looped) 0 else timeMs.toInt()); lastSeekSyncMs = now }
            } else {
                if (abs(mp.currentPosition.toLong() - timeMs) > 900L && (now - lastSeekSyncMs > 1500L)) { mp.seekTo(timeMs.toInt()); lastSeekSyncMs = now }
            }
        }
    }

    @JvmStatic fun onStreamingDataFetched(videoId: String, streamingData: StreamingData?) {
        if (videoId.isEmpty() || streamingData == null || !isLocalIsolationActive()) return
        val extracted = extractOriginalAudioUrl(streamingData) ?: return
        audioUrls[videoId] = extracted.first
        val isShort = shortIds.contains(videoId) || (extracted.second in 1L..65_000L)
        if (isShort) shortIds.add(videoId)
        if (videoId == currentVideoId) triggerForegroundIsolation(videoId, isShort, notifyWait = !isShort)
        else enqueueIfNeeded(videoId, isShort)
    }

    private fun enqueueIfNeeded(videoId: String, isShort: Boolean) {
        if (!audioUrls.containsKey(videoId)) return
        val ex = getCleanFile(videoId); if (ex != null && ex.exists() && ex.length() > 44L) return
        val maxQueue = maxOf(5, BaseSettings.NOHARAM_BG_LIMIT.get().toIntOrNull()?.coerceIn(1, 30) ?: 5)
        if (!bgQueue.contains(videoId)) { bgQueue.addLast(videoId); while (bgQueue.size > maxQueue + 5) bgQueue.pollFirst() }
        if (isAppInForeground && ((isShort && BaseSettings.NOHARAM_PRELOAD_SHORTS.get()) || BaseSettings.NOHARAM_BG_ENABLED.get())) {
            preloadExecutor.execute { if (isAppInForeground) { val id = pollNextBackgroundVideoId() ?: return@execute; isolateSynchronously(id, true) } }
        }
    }

    private fun continuePreloadingInForeground() {
        if (!isLocalIsolationActive() || (!BaseSettings.NOHARAM_PRELOAD_SHORTS.get() && !BaseSettings.NOHARAM_BG_ENABLED.get())) return
        val maxRun = if (BaseSettings.NOHARAM_BG_ENABLED.get()) BaseSettings.NOHARAM_BG_LIMIT.get().toIntOrNull()?.coerceIn(1, 20) ?: 5 else 4
        var done = 0
        while (isAppInForeground && done < maxRun) { val id = pollNextBackgroundVideoId() ?: break; if (isolateSynchronously(id, true)) done++ }
    }

    fun hasQueuedWork(): Boolean = bgQueue.any { id -> audioUrls.containsKey(id) && !inProgress.contains(id) && !blockedIds.contains(id) && (getCleanFile(id)?.let { !it.exists() || it.length() <= 44L } ?: true) }
    fun pollNextBackgroundVideoId(): String? {
        while (true) {
            val id = bgQueue.pollFirst() ?: return null
            if (!audioUrls.containsKey(id) || blockedIds.contains(id)) continue
            val f = getCleanFile(id); if (f != null && f.exists() && f.length() > 44L) continue
            return id
        }
    }

    fun isBatteryTooLow(ctx: Context): Boolean {
        if (!BaseSettings.NOHARAM_BATTERY_GUARD.get()) return false
        return try {
            val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
            val lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1); val sc = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val chg = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
            if (chg || lvl < 0 || sc <= 0) false else (lvl * 100 / sc) <= 15
        } catch (_: Throwable) { false }
    }

    fun runBackgroundBatchDirect(ctx: Context) {
        preloadExecutor.execute {
            val limit = BaseSettings.NOHARAM_BG_LIMIT.get().toIntOrNull()?.coerceIn(1, 20) ?: 5; var done = 0
            while (done < limit && !isBatteryTooLow(ctx)) { val id = pollNextBackgroundVideoId() ?: break; if (isolateSynchronously(id, true)) done++ }
        }
    }

    private fun syncStartCurrentVideo() {
        val vid = currentVideoId; if (vid.isEmpty() || blockedIds.contains(vid)) return
        val file = getCleanFile(vid)
        if (file != null && file.exists() && file.length() > 44L) startCleanPlayer(vid, file, shortIds.contains(vid))
        else if (audioUrls.containsKey(vid)) triggerForegroundIsolation(vid, shortIds.contains(vid), !shortIds.contains(vid))
    }

    private fun triggerForegroundIsolation(videoId: String, isShort: Boolean, notifyWait: Boolean) {
        val ex = getCleanFile(videoId)
        if (ex != null && ex.exists() && ex.length() > 44L) { if (videoId == currentVideoId && (isYouTubePlaying || playingTracks.isNotEmpty())) startCleanPlayer(videoId, ex, isShort); return }
        if (!inProgress.add(videoId)) return
        if (notifyWait && videoId == currentVideoId) mainHandler.post { Utils.showToastShort("NoHaram AI: Isolating music locally...") }
        fgPriorityCount.incrementAndGet()
        fgExecutor.execute {
            try {
                val url = audioUrls[videoId] ?: return@execute
                val clean = isolateToWav(videoId, url, false, notifyWait)
                if (clean != null && videoId == currentVideoId && (isYouTubePlaying || playingTracks.isNotEmpty())) {
                    startCleanPlayer(videoId, clean, isShort)
                    if (!isShort && VideoInformation.getVideoTime() in 1L..8000L) mainHandler.post { VideoInformation.seekTo(0L) }
                }
            } catch (ex: Throwable) {
                Logger.printException({ "NoHaram FG error $videoId" }, ex)
                if (videoId == currentVideoId) {
                    val msg = ex.message ?: ex.javaClass.simpleName
                    mainHandler.post { Utils.showToastShort("NoHaram AI: $msg") }
                    if (!BaseSettings.NOHARAM_FAIL_SAFE.get()) {
                        trackRefs[primaryTrackId]?.get()?.let { try { it.setVolume(1.0f) } catch (_: Exception) {} }
                    }
                }
            } finally { fgPriorityCount.decrementAndGet(); inProgress.remove(videoId) }
        }
    }

    fun isolateSynchronously(videoId: String, isBackground: Boolean): Boolean {
        val ex = getCleanFile(videoId); if (ex != null && ex.exists() && ex.length() > 44L) return true
        val url = audioUrls[videoId] ?: return false
        if (!inProgress.add(videoId)) return false
        return try {
            val clean = isolateToWav(videoId, url, isBackground, false)
            if (clean != null && videoId == currentVideoId && (isYouTubePlaying || playingTracks.isNotEmpty())) startCleanPlayer(videoId, clean, shortIds.contains(videoId))
            clean != null
        } catch (ex: Throwable) { Logger.printException({ "NoHaram BG error $videoId" }, ex); false }
        finally { inProgress.remove(videoId) }
    }

    private fun startCleanPlayer(videoId: String, file: File, isShort: Boolean) {
        synchronized(playerLock) {
            try {
                if (cleanPlayerVideoId == videoId && cleanPlayer != null) { if (!cleanPlayer!!.isPlaying) cleanPlayer!!.start(); return }
                releasePlayerLocked()
                val mp = MediaPlayer()
                mp.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                mp.setDataSource(file.absolutePath); mp.isLooping = isShort; mp.prepare()
                val pos = if (isShort) 0 else VideoInformation.getVideoTime().toInt()
                if (pos in 350 until mp.duration) mp.seekTo(pos)
                mp.start(); cleanPlayer = mp; cleanPlayerVideoId = videoId
            } catch (ex: Exception) { Logger.printException({ "NoHaram player failed" }, ex); releasePlayerLocked() }
        }
    }

    private fun pauseCleanPlayer() { synchronized(playerLock) { try { if (cleanPlayer?.isPlaying == true) cleanPlayer?.pause() } catch (_: Exception) {} } }
    private fun stopCleanPlayer() { synchronized(playerLock) { releasePlayerLocked() } }
    private fun releasePlayerLocked() { try { cleanPlayer?.stop() } catch (_: Exception) {}; try { cleanPlayer?.release() } catch (_: Exception) {}; cleanPlayer = null; cleanPlayerVideoId = "" }

    private fun extractOriginalAudioUrl(streamingData: StreamingData): Pair<String, Long>? {
        val list = StreamingDataOuterClassUtils.getAdaptiveFormats(streamingData) ?: return null
        var bestUrl: String? = null; var bestScore = Long.MAX_VALUE; var bestDur = 0L
        for (item in list) {
            if (item == null) continue
            try {
                val cls = item.javaClass
                val mime = cls.getField("g").apply { isAccessible = true }.get(item) as? String ?: continue
                if (!mime.startsWith("audio/")) continue
                val url = cls.getField("f").apply { isAccessible = true }.get(item) as? String ?: continue
                if (!url.startsWith("http")) continue
                val bitrate = (cls.getField("i").apply { isAccessible = true }.get(item) as? Int) ?: (cls.getField("h").apply { isAccessible = true }.get(item) as? Int) ?: 128000
                val dur = (cls.getField("F").apply { isAccessible = true }.get(item) as? Long) ?: 0L
                val xtags = (cls.getField("r").apply { isAccessible = true }.get(item) as? String) ?: ""
                var displayName = ""; var trackId = ""; var isDefault = false; var hasMeta = false
                try {
                    val at = cls.getField("x").apply { isAccessible = true }.get(item)
                    if (at != null) {
                        val c = at.javaClass
                        displayName = (c.getField("c").apply { isAccessible = true }.get(at) as? String) ?: ""
                        trackId = (c.getField("d").apply { isAccessible = true }.get(at) as? String) ?: ""
                        isDefault = (c.getField("e").apply { isAccessible = true }.get(at) as? Boolean) ?: false
                        hasMeta = displayName.isNotEmpty() || trackId.isNotEmpty()
                    }
                } catch (_: Exception) {}
                val xl = xtags.lowercase(); val dl = displayName.lowercase()
                val isDubbed = xl.contains("acont=dubbed") || xl.contains("dubbed") || dl.contains("dubbed")
                val isOrig = !hasMeta || xl.contains("acont=original") || dl.contains("original") || trackId.endsWith(".4")
                val langPen = when { isOrig && !isDubbed -> 0L; isDefault && !isDubbed -> 1_000_000L; !isDubbed -> 2_000_000L; else -> 20_000_000L }
                val score = langPen + (if (mime.contains("mp4")) 0L else 80_000L) + abs(bitrate - 128000).toLong()
                if (score < bestScore) { bestScore = score; bestUrl = url; bestDur = dur }
            } catch (_: Exception) {}
        }
        return bestUrl?.let { Pair(it, bestDur) }
    }

    private fun getCacheDir(): File? = Utils.getContext()?.let { File(it.cacheDir, "noharam_audio_v2").apply { if (!exists()) mkdirs() } }
    private fun getCleanFile(videoId: String): File? = getCacheDir()?.let { File(it, "clean_${sha256("v2|$videoId|${BaseSettings.NOHARAM_MODE.get()}|${BaseSettings.NOHARAM_SENSITIVITY.get()}|${BaseSettings.NOHARAM_VOCAL_BOOST.get()}")}.wav") }
    private fun pruneCache(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) { if (total <= MAX_CACHE_BYTES) break; val l = f.length(); if (f.delete()) total -= l }
    }
    private fun sha256(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(12).joinToString("") { "%02x".format(it) }

    private fun isolateToWav(videoId: String, url: String, isBackground: Boolean, showProgress: Boolean): File? {
        val ctx = Utils.getContext() ?: return null; val dir = getCacheDir() ?: return null; val outFile = getCleanFile(videoId) ?: return null
        if (outFile.exists() && outFile.length() > 44L) return outFile
        val raw = File(dir, "raw_${sha256(videoId)}.tmp"); val wip = File(dir, "wip_${sha256(videoId)}.wav")
        try {
            httpClient.newCall(Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Linux; Android 14)").build()).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                val inp = resp.body?.byteStream() ?: throw IllegalStateException("Empty body"); var total = 0L
                inp.use { s -> FileOutputStream(raw).use { o -> val buf = ByteArray(16384); while (true) { val n = s.read(buf); if (n <= 0) break; total += n; if (total > MAX_AUDIO_BYTES) throw IllegalStateException("Too large"); o.write(buf, 0, n) } } }
            }
            val dec = decodeToStereoFloat(raw); var lastB = 0
            val res = NoHaramOnnxSeparator.separate(ctx, dec.first, dec.second, dec.third, BaseSettings.NOHARAM_VOCAL_BOOST.get(), { isBackground && fgPriorityCount.get() > 0 }) { pct ->
                if (showProgress && videoId == currentVideoId) { val b = pct / 25; if (b > lastB && pct in 25..95) { lastB = b; mainHandler.post { Utils.showToastShort("NoHaram AI: $pct%...") } } }
            }
            val thr = when (BaseSettings.NOHARAM_SENSITIVITY.get()) { "low" -> 0.55; "medium" -> 0.35; else -> 0.18 }
            if (res.musicRatio >= thr && BaseSettings.NOHARAM_MODE.get() == "strict_mute") {
                blockedIds.add(videoId); if (videoId == currentVideoId) mainHandler.post { Utils.showToastShort("NoHaram: Music detected (muted)") }; return null
            }
            writeStereoWav(wip, res.vocalsLeft, res.vocalsRight, res.sampleRate)
            if (outFile.exists()) outFile.delete()
            if (!wip.renameTo(outFile)) { wip.copyTo(outFile, true); wip.delete() }
            pruneCache(dir); return outFile
        } finally { raw.delete(); if (wip.exists()) wip.delete() }
    }

    private fun decodeToStereoFloat(input: File): Triple<FloatArray, FloatArray, Int> {
        val ex = MediaExtractor(); ex.setDataSource(input.absolutePath); var tIdx = -1; var fmt: MediaFormat? = null
        for (i in 0 until ex.trackCount) { val f = ex.getTrackFormat(i); if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) { tIdx = i; fmt = f; break } }
        if (tIdx < 0 || fmt == null) { ex.release(); throw IllegalStateException("No audio track") }
        ex.selectTrack(tIdx); var sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE); var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
        val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!); codec.configure(fmt, null, null, 0); codec.start()
        val lC = ArrayList<FloatArray>(); val rC = ArrayList<FloatArray>(); var total = 0; val info = MediaCodec.BufferInfo(); var inD = false; var outD = false
        try {
            while (!outD) {
                if (!inD) {
                    val ii = codec.dequeueInputBuffer(10_000L)
                    if (ii >= 0) {
                        val sz = ex.readSampleData(codec.getInputBuffer(ii)!!, 0)
                        if (sz < 0) { codec.queueInputBuffer(ii, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inD = true }
                        else { codec.queueInputBuffer(ii, 0, sz, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10_000L)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { val of = codec.outputFormat; sr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1) }
                else if (oi >= 0) {
                    val ob = codec.getOutputBuffer(oi)
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset); ob.limit(info.offset + info.size)
                        val sl = ob.slice().order(ByteOrder.LITTLE_ENDIAN); val frames = (info.size / 2) / ch
                        if (frames > 0) {
                            val lc = FloatArray(frames); val rc = FloatArray(frames)
                            for (f in 0 until frames) { val l = sl.short.toFloat() / 32768f; val r = if (ch >= 2) { val rv = sl.short.toFloat() / 32768f; for (k in 2 until ch) sl.short; rv } else l; lc[f] = l; rc[f] = r }
                            lC.add(lc); rC.add(rc); total += frames
                        }
                    }
                    codec.releaseOutputBuffer(oi, false); if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outD = true
                }
            }
        } finally { try { codec.stop() } catch (_: Exception) {}; codec.release(); ex.release() }
        val left = FloatArray(total); val right = FloatArray(total); var off = 0
        for (i in lC.indices) { System.arraycopy(lC[i], 0, left, off, lC[i].size); System.arraycopy(rC[i], 0, right, off, rC[i].size); off += lC[i].size }
        return Triple(left, right, sr)
    }

    private fun writeStereoWav(outWav: File, left: FloatArray, right: FloatArray, sr: Int) {
        val len = minOf(left.size, right.size); val dataBytes = len.toLong() * 4L
        BufferedOutputStream(FileOutputStream(outWav), 65536).use { out ->
            out.write(ByteArray(44)); val pcm = ByteArray(16384); var p = 0
            for (i in 0 until len) {
                val lv = (left[i] * 32767f).toInt().coerceIn(-32768, 32767); val rv = (right[i] * 32767f).toInt().coerceIn(-32768, 32767)
                pcm[p++] = (lv and 0xFF).toByte(); pcm[p++] = ((lv shr 8) and 0xFF).toByte(); pcm[p++] = (rv and 0xFF).toByte(); pcm[p++] = ((rv shr 8) and 0xFF).toByte()
                if (p >= pcm.size - 4) { out.write(pcm, 0, p); p = 0 }
            }
            if (p > 0) out.write(pcm, 0, p)
        }
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray()); hdr.putInt((36L + dataBytes).toInt()); hdr.put("WAVEfmt ".toByteArray())
        hdr.putInt(16); hdr.putShort(1); hdr.putShort(2); hdr.putInt(sr); hdr.putInt(sr * 4); hdr.putShort(4); hdr.putShort(16); hdr.put("data".toByteArray()); hdr.putInt(dataBytes.toInt())
        RandomAccessFile(outWav, "rw").use { it.seek(0); it.write(hdr.array()) }
    }
}
