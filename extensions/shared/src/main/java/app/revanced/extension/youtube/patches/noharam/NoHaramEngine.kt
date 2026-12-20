package app.revanced.extension.youtube.patches.noharam

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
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
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

@Suppress("unused", "DEPRECATION")
object NoHaramEngine {
    private const val CHUNK_SECONDS = 5
    private const val MAX_AUDIO_BYTES = 55L * 1024L * 1024L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val streamExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "NoHaram-5s-Stream") }
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(35, TimeUnit.SECONDS).callTimeout(90, TimeUnit.SECONDS).followRedirects(true).build()
    }
    private val audioUrls = ConcurrentHashMap<String, String>()
    private val shortIds = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val failedIds = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val bgQueue = ConcurrentLinkedDeque<String>()
    private val playingTracks = Collections.newSetFromMap(ConcurrentHashMap<Int, Boolean>())
    private val trackRefs = ConcurrentHashMap<Int, WeakReference<AudioTrack>>()
    @Volatile private var primaryTrackId: Int = 0
    @Volatile private var currentVideoId: String = ""
    @Volatile private var isAppInForeground: Boolean = true
    @Volatile private var isYouTubePlaying: Boolean = false
    @Volatile private var streamTrack: AudioTrack? = null
    @Volatile private var streamVideoId: String = ""
    @Volatile private var lastVideoTimeMs: Long = -1L
    private val sessionToken = AtomicInteger(0)
    private val pendingSeekMs = AtomicLong(-1L)
    private val trackLock = Any()

    private fun isLocalIsolationActive(): Boolean {
        if (!IS_YOUTUBE) return false
        checkCacheClearTrigger()
        return BaseSettings.NOHARAM_ENABLED.get() && BaseSettings.NOHARAM_MODE.get() != "fast"
    }

    private fun isVideoFailed(vid: String): Boolean =
        vid.isNotEmpty() && failedIds.contains(vid) && !BaseSettings.NOHARAM_FAIL_SAFE.get()

    private fun checkCacheClearTrigger() {
        if (BaseSettings.NOHARAM_CLEAR_CACHE.get()) {
            BaseSettings.NOHARAM_CLEAR_CACHE.save(false)
            streamExecutor.execute {
                getCacheDir()?.listFiles()?.forEach { if (it.isFile) it.delete() }
                failedIds.clear()
                mainHandler.post { Utils.showToastShort("NoHaram: Cache cleared") }
            }
        }
    }

    @JvmStatic fun onMainActivityStart(activity: Activity) {
        isAppInForeground = true
        NoHaramBackgroundService.stopService(activity.applicationContext)
        NoHaramOnboarding.maybeShowPrompt(activity)
    }

    @JvmStatic fun onMainActivityStop(activity: Activity) {
        isAppInForeground = false
        stopCleanStream()
    }

    @JvmStatic fun hookSetVolume(track: AudioTrack, gain: Float): Int {
        trackRefs[System.identityHashCode(track)] = WeakReference(track)
        val mute = isLocalIsolationActive() && !isVideoFailed(currentVideoId)
        return track.setVolume(if (mute) 0.0f else gain)
    }

    @JvmStatic fun hookSetStereoVolume(track: AudioTrack, left: Float, right: Float): Int {
        trackRefs[System.identityHashCode(track)] = WeakReference(track)
        val mute = isLocalIsolationActive() && !isVideoFailed(currentVideoId)
        return if (mute) track.setStereoVolume(0.0f, 0.0f) else track.setStereoVolume(left, right)
    }

    @JvmStatic fun hookPlay(track: AudioTrack) {
        val id = System.identityHashCode(track)
        trackRefs[id] = WeakReference(track); playingTracks.add(id); primaryTrackId = id; isYouTubePlaying = true
        if (isLocalIsolationActive() && !isVideoFailed(currentVideoId)) {
            try { track.setVolume(0.0f) } catch (_: Exception) {}
            track.play()
            resumeOrStartCurrentVideo()
        } else {
            try { track.setVolume(1.0f) } catch (_: Exception) {}
            track.play(); stopCleanStream()
        }
    }

    @JvmStatic fun hookPause(track: AudioTrack) {
        val id = System.identityHashCode(track); playingTracks.remove(id)
        if (id == primaryTrackId && playingTracks.isEmpty()) { isYouTubePlaying = false; pauseStreamTrack() }
        track.pause()
    }

    @JvmStatic fun hookStop(track: AudioTrack) {
        val id = System.identityHashCode(track); playingTracks.remove(id)
        if (id == primaryTrackId && playingTracks.isEmpty()) { isYouTubePlaying = false; stopCleanStream() }
        track.stop()
    }

    @JvmStatic fun hookRelease(track: AudioTrack) {
        val id = System.identityHashCode(track); playingTracks.remove(id); trackRefs.remove(id)
        if (id == primaryTrackId && playingTracks.isEmpty()) { isYouTubePlaying = false; stopCleanStream() }
        track.release()
    }

    private fun muteAllActiveTracks() {
        val it = trackRefs.entries.iterator()
        while (it.hasNext()) { val t = it.next().value.get(); if (t == null) it.remove() else try { t.setVolume(0.0f) } catch (_: Exception) {} }
    }

    private fun unmuteAllActiveTracks() {
        val it = trackRefs.entries.iterator()
        while (it.hasNext()) { val t = it.next().value.get(); if (t == null) it.remove() else try { t.setVolume(1.0f) } catch (_: Exception) {} }
    }

    private fun markFailed(vid: String, reason: String) {
        if (vid.isNotEmpty()) failedIds.add(vid)
        if (vid == currentVideoId) {
            mainHandler.post { Utils.showToastShort("NoHaram: $reason") }
            if (!BaseSettings.NOHARAM_FAIL_SAFE.get()) unmuteAllActiveTracks()
        }
    }

    @JvmStatic fun onPlayerResponseVideoId(videoId: String, isShort: Boolean) {
        if (videoId.isEmpty() || !isLocalIsolationActive()) return
        if (isShort) shortIds.add(videoId)
    }

    @JvmStatic fun onVideoIdChanged(videoId: String) {
        if (videoId.isEmpty() || videoId == currentVideoId) return
        currentVideoId = videoId; lastVideoTimeMs = -1L; failedIds.remove(videoId)
        stopCleanStream()
        if (!isLocalIsolationActive()) return
        muteAllActiveTracks()
        if (audioUrls.containsKey(videoId)) start5SecStream(videoId)
        else scheduleUrlWatchdog(videoId)
    }

    @JvmStatic fun onVideoTime(timeMs: Long) {
        if (!isLocalIsolationActive() || !isYouTubePlaying) return
        val vid = currentVideoId
        if (isVideoFailed(vid)) return
        muteAllActiveTracks()
        val prev = lastVideoTimeMs; lastVideoTimeMs = timeMs
        if (streamVideoId == vid && prev >= 0L) {
            val jumped = abs(timeMs - prev) > 2500L
            val looped = shortIds.contains(vid) && prev > 2500L && timeMs < 500L
            if (jumped || looped) pendingSeekMs.set(if (looped) 0L else timeMs)
        }
    }

    @JvmStatic fun onStreamingDataFetched(videoId: String, streamingData: StreamingData?) {
        if (videoId.isEmpty() || streamingData == null || !isLocalIsolationActive()) return
        val extracted = extractOriginalAudioUrl(streamingData) ?: return
        audioUrls[videoId] = extracted.first
        if (extracted.second in 1L..65_000L) shortIds.add(videoId)
        if (videoId == currentVideoId && streamVideoId != videoId) start5SecStream(videoId)
    }

    private fun scheduleUrlWatchdog(vid: String) {
        mainHandler.postDelayed({
            if (vid == currentVideoId && isYouTubePlaying && !audioUrls.containsKey(vid) && streamVideoId != vid) {
                markFailed(vid, "No audio stream URL (enable Spoof Streaming Data)")
            }
        }, 4000L)
    }

    private fun resumeOrStartCurrentVideo() {
        val vid = currentVideoId
        if (vid.isEmpty() || isVideoFailed(vid)) return
        synchronized(trackLock) {
            if (streamVideoId == vid && streamTrack != null) {
                try { streamTrack?.play() } catch (_: Exception) {}
                return
            }
        }
        if (audioUrls.containsKey(vid)) start5SecStream(vid)
        else scheduleUrlWatchdog(vid)
    }

    private fun start5SecStream(videoId: String) {
        val url = audioUrls[videoId] ?: return
        val myToken = sessionToken.incrementAndGet()
        streamVideoId = videoId
        pendingSeekMs.set(-1L)
        streamExecutor.execute {
            runStreaming5Sec(videoId, url, myToken)
        }
    }

    private fun runStreaming5Sec(videoId: String, url: String, myToken: Int) {
        val ctx = Utils.getContext() ?: return
        var ex: MediaExtractor? = null
        var codec: MediaCodec? = null
        var tempFile: File? = null
        var track: AudioTrack? = null
        try {
            val fe = NoHaramFastEnhancer.newStream(ctx)
            ex = MediaExtractor()
            try {
                ex.setDataSource(url, mapOf("User-Agent" to "Mozilla/5.0 (Linux; Android 14)"))
            } catch (_: Throwable) {
                val dir = getCacheDir() ?: throw IllegalStateException("No cache dir")
                tempFile = File(dir, "s_${sha256(videoId)}.tmp")
                downloadAudio(url, tempFile)
                ex.release(); ex = MediaExtractor(); ex.setDataSource(tempFile.absolutePath)
            }

            var tIdx = -1; var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) { tIdx = i; fmt = f; break }
            }
            if (tIdx < 0 || fmt == null) throw IllegalStateException("No audio track")
            ex.selectTrack(tIdx)
            var sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(fmt, null, null, 0); codec.start()

            val minBuf = AudioTrack.getMinBufferSize(NoHaramFastEnhancer.TARGET_SR, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val bufBytes = maxOf(minBuf * 4, NoHaramFastEnhancer.TARGET_SR * 4 * 2)
            track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(NoHaramFastEnhancer.TARGET_SR).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setBufferSizeInBytes(bufBytes).setTransferMode(AudioTrack.MODE_STREAM).build()

            synchronized(trackLock) {
                if (sessionToken.get() != myToken) return
                releaseTrackLocked(); streamTrack = track; streamVideoId = videoId
            }

            val startPosMs = VideoInformation.getVideoTime()
            if (startPosMs > 1500L && !shortIds.contains(videoId)) ex.seekTo(startPosMs * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

            val info = MediaCodec.BufferInfo()
            var inDone = false; var outDone = false; var chunkNum = 0
            val lList = ArrayList<FloatArray>(); val rList = ArrayList<FloatArray>()

            while (!outDone && sessionToken.get() == myToken) {
                val seekTo = pendingSeekMs.getAndSet(-1L)
                if (seekTo >= 0L) {
                    ex.seekTo(seekTo * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    codec.flush(); fe.reset(); lList.clear(); rList.clear(); inDone = false; outDone = false
                    try { track.pause(); track.flush(); if (isYouTubePlaying) track.play() } catch (_: Exception) {}
                }

                // Decode ONLY 5 seconds at a time
                val targetFrames = sr * CHUNK_SECONDS
                var accFrames = 0
                lList.clear(); rList.clear()

                while (accFrames < targetFrames && !outDone && sessionToken.get() == myToken && pendingSeekMs.get() < 0L) {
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
                        sr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                    } else if (oi >= 0) {
                        val ob = codec.getOutputBuffer(oi)
                        if (ob != null && info.size > 0) {
                            ob.position(info.offset); ob.limit(info.offset + info.size)
                            val sl = ob.slice().order(ByteOrder.LITTLE_ENDIAN)
                            val frames = (info.size / 2) / ch
                            if (frames > 0) {
                                val lc = FloatArray(frames); val rc = FloatArray(frames)
                                for (f in 0 until frames) {
                                    val lv = sl.short.toFloat() / 32768f
                                    val rv = if (ch >= 2) { val v = sl.short.toFloat() / 32768f; for (k in 2 until ch) sl.short; v } else lv
                                    lc[f] = lv; rc[f] = rv
                                }
                                lList.add(lc); rList.add(rc); accFrames += frames
                            }
                        }
                        codec.releaseOutputBuffer(oi, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true
                    }
                }

                if (accFrames <= 0 || sessionToken.get() != myToken) continue
                val chunkL = FloatArray(accFrames); val chunkR = FloatArray(accFrames); var off = 0
                for (i in lList.indices) {
                    System.arraycopy(lList[i], 0, chunkL, off, lList[i].size)
                    System.arraycopy(rList[i], 0, chunkR, off, rList[i].size)
                    off += lList[i].size
                }

                // Isolate ONLY these 5 seconds with FastEnhancer
                val clean = fe.processChunk(chunkL, chunkR, sr, BaseSettings.NOHARAM_VOCAL_BOOST.get()) {
                    sessionToken.get() != myToken || pendingSeekMs.get() >= 0L
                }
                if (sessionToken.get() != myToken || pendingSeekMs.get() >= 0L) continue

                if (chunkNum == 0) {
                    if (isYouTubePlaying) {
                        track.play()
                        if (!shortIds.contains(videoId) && VideoInformation.getVideoTime() in 500L..8000L) {
                            mainHandler.post { VideoInformation.seekTo(0L) }
                        }
                    }
                }
                chunkNum++

                // Stream 5s PCM to AudioTrack in responsive slices
                val len = minOf(clean.first.size, clean.second.size)
                val pcm = ShortArray(4096)
                var idx = 0
                while (idx < len && sessionToken.get() == myToken && pendingSeekMs.get() < 0L) {
                    while (!isYouTubePlaying && sessionToken.get() == myToken && pendingSeekMs.get() < 0L) {
                        try { Thread.sleep(60L) } catch (_: InterruptedException) { break }
                    }
                    if (sessionToken.get() != myToken || pendingSeekMs.get() >= 0L) break
                    val frames = minOf(pcm.size / 2, len - idx)
                    var p = 0
                    for (k in 0 until frames) {
                        pcm[p++] = (clean.first[idx + k] * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                        pcm[p++] = (clean.second[idx + k] * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                    }
                    track.write(pcm, 0, frames * 2)
                    idx += frames
                }

                // Loop Shorts seamlessly
                if (outDone && shortIds.contains(videoId) && sessionToken.get() == myToken) {
                    ex.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    codec.flush(); fe.reset(); inDone = false; outDone = false
                }
            }
        } catch (err: Throwable) {
            Logger.printException({ "NoHaram 5s stream error $videoId" }, err)
            if (sessionToken.get() == myToken) markFailed(videoId, err.message ?: err.javaClass.simpleName)
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { ex?.release() } catch (_: Exception) {}
            tempFile?.delete()
            synchronized(trackLock) { if (streamTrack === track) releaseTrackLocked() }
        }
    }

    private fun downloadAudio(url: String, dst: File) {
        httpClient.newCall(Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Linux; Android 14)").build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val inp = resp.body?.byteStream() ?: throw IllegalStateException("Empty body")
            var total = 0L
            inp.use { s -> FileOutputStream(dst).use { o -> val buf = ByteArray(16384); while (true) { val n = s.read(buf); if (n <= 0) break; total += n; if (total > MAX_AUDIO_BYTES) break; o.write(buf, 0, n) } } }
        }
    }

    private fun pauseStreamTrack() { synchronized(trackLock) { try { streamTrack?.pause() } catch (_: Exception) {} } }
    private fun stopCleanStream() { sessionToken.incrementAndGet(); synchronized(trackLock) { releaseTrackLocked() } }
    private fun releaseTrackLocked() {
        try { streamTrack?.pause() } catch (_: Exception) {}
        try { streamTrack?.flush() } catch (_: Exception) {}
        try { streamTrack?.release() } catch (_: Exception) {}
        streamTrack = null; streamVideoId = ""
    }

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
    private fun sha256(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(12).joinToString("") { "%02x".format(it) }

    // Compatibility stubs for NoHaramBackgroundService
    fun hasQueuedWork(): Boolean = false
    fun pollNextBackgroundVideoId(): String? = null
    fun isolateSynchronously(videoId: String, isBackground: Boolean): Boolean = false
    fun runBackgroundBatchDirect(ctx: Context) {}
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
}
