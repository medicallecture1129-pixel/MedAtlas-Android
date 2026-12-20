package com.medatlas.app

import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class OkDownloader : Downloader() {
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()

    override fun execute(request: Request): Response {
        val b = okhttp3.Request.Builder().url(request.url())
        request.headers().forEach { (k, v) -> v.forEach { b.addHeader(k, it) } }
        if (b.build().header("User-Agent") == null) b.header("User-Agent", UA)
        val data = request.dataToSend()
        when (request.httpMethod()) {
            "POST" -> b.post((data ?: ByteArray(0)).toRequestBody("application/json".toMediaTypeOrNull()))
            "GET" -> {}
            else -> b.method(request.httpMethod(), data?.toRequestBody())
        }
        client.newCall(b.build()).execute().use { r ->
            val h = mutableMapOf<String, MutableList<String>>()
            r.headers.forEach { (k, v) -> h.getOrPut(k) { mutableListOf() }.add(v) }
            return Response(r.code, r.message, h, r.body?.string() ?: "", r.request.url.toString())
        }
    }

    companion object {
        const val UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
    }
}

data class Quality(val label: String, val height: Int, val videoUrl: String, val audioUrl: String?)

data class CachedStreams(val title: String, val qualities: List<Quality>, val fetchedAt: Long)

/**
 * Stream URL preload + cache.
 * Class page খুললেই MainActivity preload() ডাকে, ফলে play চাপ দিলে
 * extraction-এর জন্য অপেক্ষা করতে হয় না — cached URL দিয়ে সাথে সাথে চলে।
 * googlevideo URL ~৬ ঘণ্টায় expire হয়, তাই ৪ ঘণ্টা পর cache ফেলে দেওয়া হয়।
 */
object StreamCache {
    private val cache = mutableMapOf<String, CachedStreams>()
    private val inFlight = mutableSetOf<String>()
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var initialized = false
    private const val TTL_MS = 4L * 60 * 60 * 1000

    @Synchronized
    fun get(videoId: String): CachedStreams? {
        val c = cache[videoId] ?: return null
        if (System.currentTimeMillis() - c.fetchedAt > TTL_MS) {
            cache.remove(videoId); return null
        }
        return c
    }

    @Synchronized
    fun invalidate(videoId: String) { cache.remove(videoId) }

    /** Background-এ stream URL বের করে রেখে দেয় (একই video একবারই)। */
    fun preload(videoId: String) {
        if (get(videoId) != null) return
        synchronized(inFlight) { if (!inFlight.add(videoId)) return }
        executor.execute {
            try { fetch(videoId) } catch (_: Exception) {
            } finally { synchronized(inFlight) { inFlight.remove(videoId) } }
        }
    }

    /** Blocking fetch — background thread থেকে ডাকতে হবে। */
    fun fetch(videoId: String): CachedStreams {
        get(videoId)?.let { return it }
        ensureInit()
        val info = StreamInfo.getInfo(
            ServiceList.YouTube, "https://www.youtube.com/watch?v=$videoId")
        val audio = info.audioStreams.maxByOrNull { it.averageBitrate }?.content
        val list = mutableListOf<Quality>()
        info.videoStreams.forEach { s ->
            if (s.height > 0) list.add(Quality("${s.height}p", s.height, s.content, null))
        }
        if (audio != null) info.videoOnlyStreams.forEach { s ->
            if (s.height > 0) list.add(Quality("${s.height}p", s.height, s.content, audio))
        }
        // শুধু server-এ সত্যি থাকা quality, প্রতি height-এ একটা
        val qualities = list.groupBy { it.height }
            .map { (_, v) -> v.maxByOrNull { if (it.audioUrl != null) 1 else 0 }!! }
            .sortedByDescending { it.height }
        if (qualities.isEmpty()) throw Exception("কোনো stream পাওয়া যায়নি")
        val result = CachedStreams(info.name ?: "", qualities, System.currentTimeMillis())
        synchronized(cache) {
            cache[videoId] = result
            // cache ছোট রাখা: সর্বোচ্চ ১২টা video
            while (cache.size > 12) cache.remove(cache.keys.first())
        }
        return result
    }

    @Synchronized
    private fun ensureInit() {
        if (!initialized) {
            NewPipe.init(OkDownloader(), Localization.DEFAULT)
            initialized = true
        }
    }
}
