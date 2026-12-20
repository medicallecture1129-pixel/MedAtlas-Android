package com.medatlas.app

import android.content.Context
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class DownloadedVideo(
    val videoId: String, val title: String, val height: Int,
    val dir: File, val sizeBytes: Long, val downloadedAt: Long
) {
    val videoFile: File get() = File(dir, "video.mp4")
    val audioFile: File get() = File(dir, "audio.m4a")
    val hasAudio: Boolean get() = audioFile.exists() && audioFile.length() > 0
}

/**
 * Offline download: video (+ আলাদা audio থাকলে সেটাও) app-এর private
 * storage-এ (filesDir/downloads) নামে — বাইরের কোনো app/gallery দেখতে
 * পায় না, শুধু MedAtlas-এর ভেতরেই offline চলে।
 */
object DownloadManager {
    data class Active(val videoId: String, val title: String, val height: Int,
                      @Volatile var percent: Int = 0, @Volatile var cancelled: Boolean = false)

    private val executor = Executors.newFixedThreadPool(2)
    private val active = mutableMapOf<String, Active>()
    private val listeners = mutableSetOf<() -> Unit>()
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()

    fun addListener(l: () -> Unit) { synchronized(listeners) { listeners.add(l) } }
    fun removeListener(l: () -> Unit) { synchronized(listeners) { listeners.remove(l) } }
    private fun notifyListeners() {
        val copy = synchronized(listeners) { listeners.toList() }
        android.os.Handler(android.os.Looper.getMainLooper()).post { copy.forEach { it() } }
    }

    private fun root(ctx: Context) = File(ctx.filesDir, "downloads").apply {
        mkdirs()
        // .nomedia + private filesDir: file manager/gallery/media scan-এ
        // downloaded video কোনোভাবেই দেখা যাবে না, শুধু app-এর ভেতরে চলবে
        try { File(this, ".nomedia").apply { if (!exists()) createNewFile() } }
        catch (_: Exception) {}
    }

    fun list(ctx: Context): List<DownloadedVideo> {
        val dirs = root(ctx).listFiles()?.filter { it.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            try {
                val meta = JSONObject(File(dir, "meta.json").readText())
                val v = File(dir, "video.mp4")
                if (!v.exists() || v.length() == 0L) return@mapNotNull null
                DownloadedVideo(
                    meta.getString("videoId"), meta.optString("title"),
                    meta.optInt("height"), dir,
                    dir.walkTopDown().filter { it.isFile }.sumOf { it.length() },
                    meta.optLong("at"))
            } catch (_: Exception) { null }
        }.sortedByDescending { it.downloadedAt }
    }

    fun find(ctx: Context, videoId: String): DownloadedVideo? =
        list(ctx).firstOrNull { it.videoId == videoId }

    fun activeList(): List<Active> = synchronized(active) { active.values.toList() }
    fun activeFor(videoId: String): Active? = synchronized(active) { active[videoId] }

    fun delete(ctx: Context, videoId: String) {
        cancel(videoId)
        list(ctx).filter { it.videoId == videoId }.forEach { it.dir.deleteRecursively() }
        notifyListeners()
    }

    fun cancel(videoId: String) {
        synchronized(active) { active[videoId]?.cancelled = true }
    }

    /** Download শুরু; progress listener দিয়ে জানা যায়, শেষে meta লিখে complete। */
    fun start(ctx: Context, videoId: String, title: String, q: Quality,
              onDone: (Boolean, String) -> Unit) {
        if (activeFor(videoId) != null) { onDone(false, "আগেই download হচ্ছে"); return }
        val job = Active(videoId, title, q.height)
        synchronized(active) { active[videoId] = job }
        notifyListeners()
        executor.execute {
            val dir = File(root(ctx), "${videoId}_${q.height}")
            try {
                dir.mkdirs()
                // video ৮৫% + audio ১৫% ধরে progress
                downloadFile(q.videoUrl, File(dir, "video.part"), job) { p ->
                    job.percent = (p * 0.85).toInt(); notifyListeners()
                }
                if (job.cancelled) throw Exception("cancelled")
                if (q.audioUrl != null) {
                    downloadFile(q.audioUrl, File(dir, "audio.part"), job) { p ->
                        job.percent = 85 + (p * 0.15).toInt(); notifyListeners()
                    }
                    File(dir, "audio.part").renameTo(File(dir, "audio.m4a"))
                }
                if (job.cancelled) throw Exception("cancelled")
                File(dir, "video.part").renameTo(File(dir, "video.mp4"))
                File(dir, "meta.json").writeText(JSONObject().apply {
                    put("videoId", videoId); put("title", title)
                    put("height", q.height); put("at", System.currentTimeMillis())
                }.toString())
                job.percent = 100
                finish(videoId); onDone(true, "Download হয়ে গেছে — offline দেখা যাবে")
            } catch (e: Exception) {
                dir.deleteRecursively()
                finish(videoId)
                onDone(false, if (job.cancelled) "Download বন্ধ করা হয়েছে"
                    else "Download হলো না: ${e.message ?: "network সমস্যা"}")
            }
        }
    }

    private fun finish(videoId: String) {
        synchronized(active) { active.remove(videoId) }
        notifyListeners()
    }

    private fun downloadFile(url: String, dest: File, job: Active, onProgress: (Int) -> Unit) {
        val req = okhttp3.Request.Builder().url(url)
            .header("User-Agent", OkDownloader.UA).build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw Exception("HTTP ${r.code}")
            val body = r.body ?: throw Exception("খালি response")
            val total = body.contentLength()
            var done = 0L
            body.byteStream().use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (job.cancelled) throw Exception("cancelled")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n); done += n
                        if (total > 0) onProgress((done * 100 / total).toInt())
                    }
                }
            }
        }
    }
}
