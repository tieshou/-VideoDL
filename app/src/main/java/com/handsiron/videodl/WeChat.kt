package com.handsiron.videodl

import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 微信公众号文章（mp.weixin.qq.com）里的视频。yt-dlp 不支持，这里自己解析：
 * 文章页面的 mp_video_trans_info 里直接带有 mpvideo.qpic.cn 的 mp4 直链（音视频合一，不用合并）。
 * 100xx 是 H.264，101xx 是 H.265；优先 H.264，兼容性好。
 */
object WeChat {
    private const val UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

    class Variant(val formatId: String, val width: Int, val height: Int, val url: String, val duration: Double?)
    class Video(val key: String, val variants: MutableList<Variant> = mutableListOf(), var cover: String? = null)
    class Article(val title: String, val videos: List<Video>)

    fun isWeChat(link: String) =
        Regex("^https?://mp\\.weixin\\.qq\\.com/", RegexOption.IGNORE_CASE).containsMatchIn(link)

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
        c.connectTimeout = 15000; c.readTimeout = 30000
        c.instanceFollowRedirects = true
        return c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun unescape(s: String) = s
        .replace("\\x26amp;", "&").replace("\\x26", "&").replace("&amp;", "&")
        .replace("\\x22", "\"").replace("\\/", "/")

    fun parse(link: String): Article {
        val html = get(link)
        val title = Regex("msg_title\\s*=\\s*(?:window\\.title\\s*=\\s*)?'([^']*)'").find(html)?.groupValues?.get(1)
            ?: Regex("<meta\\s+property=\"og:title\"\\s+content=\"([^\"]*)\"").find(html)?.groupValues?.get(1)
            ?: "微信视频"
        val videos = LinkedHashMap<String, Video>()
        val block = Regex(
            "format_id:\\s*'(\\d+)'.*?width:\\s*'(\\d+)'.*?height:\\s*'(\\d+)'.*?(?:duration:\\s*'(\\d+)'.*?)?url:\\s*'(https?://mpvideo\\.qpic\\.cn/[^']+)'",
            RegexOption.DOT_MATCHES_ALL
        )
        for (m in block.findAll(html)) {
            val (fid, w, h, dur, u) = m.destructured
            if (u.contains(".mp4").not()) continue
            val url = unescape(u).replaceFirst("http://", "https://")
            val key = Regex("qpic\\.cn/([0-9a-zA-Z]+)\\.").find(url)?.groupValues?.get(1) ?: url
            val v = videos.getOrPut(key) { Video(key) }
            if (v.variants.none { it.formatId == fid })
                v.variants += Variant(fid, w.toInt(), h.toInt(), url, dur.toDoubleOrNull())
        }
        if (videos.isEmpty()) {
            // 兜底：只找得到裸的直链
            for (m in Regex("(https?://mpvideo\\.qpic\\.cn/([0-9a-zA-Z]+)\\.f(\\d+)\\.mp4[^'\"\\s<]*)").findAll(html)) {
                val url = unescape(m.groupValues[1]).replaceFirst("http://", "https://")
                val v = videos.getOrPut(m.groupValues[2]) { Video(m.groupValues[2]) }
                if (v.variants.none { it.formatId == m.groupValues[3] })
                    v.variants += Variant(m.groupValues[3], 0, 0, url, null)
            }
        }
        // 封面：按文章里 iframe 的顺序对应
        val covers = Regex("data-cover=\"([^\"]+)\"").findAll(html)
            .map { java.net.URLDecoder.decode(it.groupValues[1], "UTF-8").replaceFirst("http://", "https://") }.toList()
        val single = Regex("cover_url:\\s*'([^']+)'").find(html)?.groupValues?.get(1)?.replaceFirst("http://", "https://")
        videos.values.forEachIndexed { i, v -> v.cover = covers.getOrNull(i) ?: if (videos.size == 1) single else null }
        return Article(unescape(title).trim().ifBlank { "微信视频" }, videos.values.toList())
    }

    /** 按清晰度挑一个：优先 H.264（100xx），maxShort 为短边上限（null = 最高） */
    fun pick(v: Video, maxShort: Int?): Variant? {
        val h264 = v.variants.filter { it.formatId.startsWith("100") }.ifEmpty { v.variants }
        val sorted = h264.sortedByDescending { it.width * it.height }
        if (maxShort == null) return sorted.firstOrNull()
        return sorted.firstOrNull { minOf(it.width, it.height) in 1..maxShort } ?: sorted.lastOrNull()
    }

    fun download(url: String, out: File, cancelled: () -> Boolean, progress: (Float) -> Unit) {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Referer", "https://mp.weixin.qq.com/")
        c.connectTimeout = 15000; c.readTimeout = 60000
        val total = c.contentLengthLong
        c.inputStream.use { ins ->
            out.outputStream().use { os ->
                val buf = ByteArray(256 * 1024)
                var done = 0L
                while (true) {
                    if (cancelled()) throw com.yausername.youtubedl_android.YoutubeDL.CanceledException()
                    val n = ins.read(buf)
                    if (n < 0) break
                    os.write(buf, 0, n)
                    done += n
                    if (total > 0) progress(done.toFloat() / total)
                }
            }
        }
        if (out.length() == 0L) throw IllegalStateException("下载到的文件是空的")
    }

    /** 用系统 MediaMuxer 只抽出音轨存成 m4a（不需要 ffmpeg） */
    fun extractAudio(video: File, out: File) {
        val ex = android.media.MediaExtractor().apply { setDataSource(video.absolutePath) }
        var track = -1
        for (i in 0 until ex.trackCount) {
            if (ex.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { track = i; break }
        }
        if (track < 0) { ex.release(); throw IllegalStateException("视频里没有音轨") }
        ex.selectTrack(track)
        val muxer = android.media.MediaMuxer(out.absolutePath, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val idx = muxer.addTrack(ex.getTrackFormat(track))
            muxer.start()
            val buf = java.nio.ByteBuffer.allocate(1024 * 1024)
            val info = android.media.MediaCodec.BufferInfo()
            var last = -1L
            while (true) {
                buf.clear()
                val size = ex.readSampleData(buf, 0)
                if (size < 0) break
                var t = ex.sampleTime.coerceAtLeast(0)
                if (t <= last) t = last + 1
                last = t
                info.set(0, size, t, android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME)
                muxer.writeSampleData(idx, buf, info)
                ex.advance()
            }
            muxer.stop()
        } finally {
            try { muxer.release() } catch (_: Throwable) {}
            ex.release()
        }
    }
}
