package nxovaeng

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.net.URI
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Interceptor 代理拉流共享件：播放器只看到假地址清单，拦截器内部取票/
 * 签名、刷新官方清单、合成清单正文返回；分片请求经拦截器改写请求头
 * 代拉。取票、清单、分片全走播放器同一 OkHttp 连接池（chain.proceed），
 * 出口形态一致，且不递归拦截（proceed 直接进网络层）。
 *
 * 形态照上游 akiralereal/iptv（GPL-3.0）resolver 的中继语义搬进插件，
 * 免后端常驻服务。
 */

/** 拦截器内部同步取数：经 chain.proceed 发请求，共享播放器连接池。 */
interface Fetcher {
    fun get(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 3000): ChainFetcher.Result
}

class ChainFetcher(private val chain: Interceptor.Chain) : Fetcher {
    data class Result(val status: Int, val text: String, val finalUrl: String)

    override fun get(
        url: String,
        headers: Map<String, String>,
        timeoutMs: Int,
    ): Result {
        val builder = Request.Builder().url(url)
        headers.forEach { (k, v) -> builder.header(k, v) }
        val response = chain
            .withConnectTimeout(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            .withReadTimeout(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            .proceed(builder.build())
        response.use {
            return Result(it.code, it.body?.string() ?: "", it.request.url.toString())
        }
    }
}

/** 合成清单响应：播放器轮询假地址，拿到的是拦截器刷新的官方清单正文。 */
fun syntheticManifest(request: Request, text: String): Response =
    Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .header("Content-Type", "application/vnd.apple.mpegurl")
        .body(text.toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
        .build()

fun syntheticError(request: Request, code: Int, message: String): Response =
    Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(message)
        .body(message.toResponseBody("text/plain".toMediaType()))
        .build()

object ManifestUtil {
    fun isManifest(text: String): Boolean = text.trimStart().startsWith("#EXTM3U")

    fun hasSegments(text: String): Boolean =
        text.lines().any { val t = it.trim(); t.isNotEmpty() && !t.startsWith("#") }

    /** 主清单第一个子清单地址（绝对化）；本身是媒体清单返回 null。 */
    fun firstVariant(text: String, baseUrl: String): String? {
        val lines = text.lines()
        for (i in lines.indices) {
            if (!lines[i].trim().startsWith("#EXT-X-STREAM-INF")) continue
            for (j in i + 1 until lines.size) {
                val v = lines[j].trim()
                if (v.isEmpty() || v.startsWith("#")) continue
                return try { URI(baseUrl).resolve(v).toString() } catch (e: Exception) { null }
            }
        }
        return null
    }

    /** 分片/KEY 等相对地址改写为绝对地址，播放器经拦截器代拉。 */
    fun absolutize(text: String, baseUrl: String): String {
        val base = try { URI(baseUrl) } catch (e: Exception) { return text }
        return text.lines().joinToString("\n") { line ->
            val t = line.trim()
            when {
                t.isEmpty() -> line
                t.startsWith("#") -> Regex("""URI="([^"]+)"""").replace(line) { m ->
                    val v = m.groupValues[1]
                    try { "URI=\"${base.resolve(v)}\"" } catch (e: Exception) { m.value }
                }
                else -> try { base.resolve(t).toString() } catch (e: Exception) { line }
            }
        }
    }

    fun targetDuration(text: String): Int =
        Regex("^#EXT-X-TARGETDURATION:\\s*(\\d+)", RegexOption.MULTILINE)
            .find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
}

/**
 * 清单历史累积 + 跳片接回 + 分片 URL pin，形态照上游 akiralereal/iptv
 * 的 playlist-history.js / resolver.js（keep/backfillSkipped/pinSegmentUrls），
 * 央视频拦截器代理使用；咪咕清单形态不同，不套此逻辑。
 *
 * 官方媒体清单只有 3 片窗口、每几秒滚动；原样下发时播放器缓冲只有十几秒，
 * 一次刷新 403/超时就断流退出（ExoPlayer 尤其严格）。这里把历次刷新见到的
 * 分片并入历史，下发约 90 秒窗口；同序号分片 URL pin 住首次见到的地址
 * （换入口/换票会换主机令牌，播放器逐片比对新旧清单，对不上就拒收新清单）；
 * 新清单首片跳过了已下发尾片时把缺片从历史或按序号规律接回，避免时间线
 * 断裂。刷新失败时调用方拿 lastText 无限期顶住，绝不回错误给在播频道。
 */
class PlaylistHistory {
    companion object {
        const val HISTORY_SECONDS = 60.0
        const val HISTORY_MAX_SEGMENTS = 20
        const val HISTORY_MIN_SEGMENTS = 6
        const val HISTORY_IDLE_MS = 30_000L
        const val LAG_TOLERANCE = 10L
        const val PIN_MARGIN = 30L
        const val BACKFILL_MAX_GAP = 20L
        // 有状态标签的清单不做历史合并（加密/不连续/字节范围），原样下发只 pin
        private val UNSUPPORTED = Regex(
            "^#EXT-X-(?!VERSION:|MEDIA-SEQUENCE:|TARGETDURATION:|ALLOW-CACHE:|INDEPENDENT-SEGMENTS\\s*$|START:|PROGRAM-DATE-TIME:)",
            RegexOption.MULTILINE
        )
        private val SEGMENT_TAG = Regex(
            "^#(?:EXTINF|EXT-QQHLS-MACHINEID|EXT-QQHLS-START-TIME|EXT-SID|EXT-X-PROGRAM-DATE-TIME)\\b"
        )
    }

    private data class Segment(
        val seq: Long,
        val duration: Double,
        val lines: List<String>,
        val url: String,
        val fileName: String,
    )

    private data class Parsed(
        val header: List<String>,
        val segments: List<Segment>,
        val keptFrom: Long,
        val identity: String,
        val declaredTarget: Int,
    )

    private val entries = sortedMapOf<Long, Segment>()
    private val pins = mutableMapOf<Long, String>()

    /** 换票/作废入口时清钉，旧入口 token 分片不再下发。 */
    fun clearPins() { pins.clear() }
    private var identity: String = ""
    private var tail: Long = -1
    private var servedTail: Long = -1
    private var updatedAt: Long = Long.MIN_VALUE / 2
    private var target: Int = 0

    /** 最后一份成功下发的清单（带历史），刷新失败/冷却时无限期顶住。 */
    var lastText: String = ""
        private set

    fun clear() {
        entries.clear(); pins.clear(); identity = ""; tail = -1
        servedTail = -1; updatedAt = Long.MIN_VALUE / 2; target = 0
        // lastText 保留：清历史不等于放弃顶住在播频道
    }

    private fun fileName(url: String): String =
        try { URI(url).path.substringAfterLast('/') } catch (e: Exception) { url.substringAfterLast('/') }

    private fun parse(text: String): Parsed? {
        val body = text.replace("\r", "")
        if (UNSUPPORTED.containsMatchIn(body)) return null
        val first = Regex("^#EXT-X-MEDIA-SEQUENCE:\\s*(\\d+)", RegexOption.MULTILINE)
            .find(body)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        val range = Regex("^#EXT-QQHLS-SEGMENT_RANGE:\\s*(\\d+)-(\\d+)", RegexOption.MULTILINE)
            .find(body) ?: return null
        val keptFrom = range.groupValues[1].toLong()
        val keptTo = range.groupValues[2].toLong()
        val header = mutableListOf<String>()
        val segments = mutableListOf<Segment>()
        var tags = mutableListOf<String>()
        var duration: Double? = null
        for (line in body.trimEnd().lines()) {
            val t = line.trim()
            when {
                SEGMENT_TAG.containsMatchIn(t) -> {
                    tags.add(line)
                    if (t.startsWith("#EXTINF:")) {
                        duration = t.removePrefix("#EXTINF:").substringBefore(',').toDoubleOrNull()
                    }
                }
                t.isNotEmpty() && !t.startsWith("#") -> {
                    val d = duration ?: return null
                    if (!(d > 0 && d <= 15)) return null
                    val seq = first + segments.size
                    // 文件名必须带 -序号.ts（央视频形态）；认不出就透传，
                    // 咪咕等其它源不套历史，避免序号错位下发陈旧清单
                    if (!fileName(t).endsWith("-$seq.ts")) return null
                    segments.add(Segment(seq, d, tags + line, t, fileName(t)))
                    tags = mutableListOf(); duration = null
                }
                t.isNotEmpty() && segments.isEmpty() && tags.isEmpty() -> header.add(line)
                t.isNotEmpty() -> return null
            }
        }
        if (segments.isEmpty() || tags.isNotEmpty()) return null
        if (keptFrom > first || keptTo < segments.last().seq) return null
        val declared = header.firstOrNull { it.startsWith("#EXT-X-TARGETDURATION:") }
            ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
        // 流身份：文件名去掉序号后缀；认不出序号规律时用目录路径
        val identity = segments[0].fileName.removeSuffix("-${segments[0].seq}.ts")
        return Parsed(header, segments, keptFrom, identity, declared)
    }

    /** 同序号只下发首次见到的分片地址（文件名相同才沿用，换流以新为准）。 */
    private fun pin(segment: Segment): Segment {
        val previous = pins[segment.seq]
        if (previous != null && fileName(previous) == segment.fileName) {
            if (previous == segment.url) return segment
            return segment.copy(url = previous, lines = segment.lines.dropLast(1) + previous)
        }
        pins[segment.seq] = segment.url
        return segment
    }

    /**
     * 跳片接回：新清单首片序号跳过了已下发尾片、且缺片不在历史里时，
     * 按「同主机同令牌只换文件名序号」规律合成缺片（上游 backfillSkipped）。
     * 时长用 EXT-QQHLS-START-TIME 两头相减平摊，认不出标签时用相邻片时长。
     */
    private fun backfill(parsed: Parsed) {
        if (servedTail < 0) return
        val first = parsed.segments[0]
        val missing = first.seq - servedTail - 1
        if (missing < 1 || missing > BACKFILL_MAX_GAP) return
        if (servedTail + 1 < parsed.keptFrom) return // 缺片已被 CDN 回收
        if (!first.fileName.endsWith("-${first.seq}.ts")) return
        val prev = entries[servedTail]
        val startOf = { seg: Segment ->
            seg.lines.firstOrNull { it.startsWith("#EXT-QQHLS-START-TIME:") }
                ?.substringAfter(':')?.trim()?.toDoubleOrNull()
        }
        val firstStart = startOf(first)
        val prevStart = prev?.let { startOf(it) }
        val each = if (firstStart != null && prevStart != null && prev != null) {
            (firstStart - prevStart - prev.duration) / missing
        } else first.duration
        if (!(each >= 1 && each <= 15)) return
        for (seq in servedTail + 1 until first.seq) {
            if (entries.containsKey(seq)) continue
            val url = first.url.replace("-${first.seq}.ts", "-$seq.ts")
            val lines = mutableListOf<String>()
            if (firstStart != null) {
                lines.add("#EXT-QQHLS-START-TIME:${(firstStart - (first.seq - seq) * each).toLong()}")
            }
            lines.add("#EXTINF:${"%.3f".format(each)},")
            lines.add(url)
            entries[seq] = Segment(seq, each, lines, url, fileName(url))
            pins.putIfAbsent(seq, url)
        }
    }

    /**
     * 并入一份新取回的媒体清单（已绝对化），返回下发给播放器的清单文本。
     * 落后于手里清单的（慢节点）当作无新内容，沿用上一份不回退。
     */
    fun extend(text: String, now: Long = System.currentTimeMillis()): String {
        val parsed = parse(text)
        if (parsed == null) {
            // 认不出的清单原样下发（仍 pin 分片地址），历史清空防串流
            val pinned = pinRaw(text)
            clear()
            lastText = pinned
            return pinned
        }
        val end = parsed.segments.last().seq
        if (tail >= 0 && end < tail && tail - end <= LAG_TOLERANCE && lastText.isNotEmpty()) {
            return lastText
        }
        if (identity != parsed.identity || end < tail || now - updatedAt > HISTORY_IDLE_MS) {
            clear()
        }
        identity = parsed.identity
        tail = end
        updatedAt = now

        // 不合成缺片 URL：猜错地址会让播放器整流失败，缺口靠历史自然填
        for (segment in parsed.segments) {
            val pinned = pin(segment)
            if (!entries.containsKey(pinned.seq)) entries[pinned.seq] = pinned
        }
        // 剪掉 CDN 已回收的与窗口外的 pin
        val iter = entries.keys.iterator()
        while (iter.hasNext()) {
            val seq = iter.next()
            if (seq < parsed.keptFrom || seq > end) iter.remove()
        }
        pins.keys.removeAll { it < parsed.segments[0].seq - PIN_MARGIN || it > end + PIN_MARGIN }

        // 从尾片往回取连续窗口，约 90 秒
        val window = mutableListOf<Segment>()
        var seconds = 0.0
        var seq = end
        while (entries.containsKey(seq) && window.size < HISTORY_MAX_SEGMENTS) {
            val seg = entries.getValue(seq)
            window.add(0, seg)
            seconds += seg.duration
            if (seconds >= HISTORY_SECONDS && window.size >= max(HISTORY_MIN_SEGMENTS, parsed.segments.size)) break
            seq--
        }
        entries.keys.removeAll { it < window[0].seq }

        target = max(
            max(target, parsed.declaredTarget),
            window.maxOf { ceil(it.duration).toInt() }
        )
        // 窗口还没超过官方清单时原样下发官方文本（上游同守卫）：
        // 第一轮就改写加 EXT-X-START 会让 ExoPlayer 起播即拒
        if (window.size == parsed.segments.size && target == parsed.declaredTarget) {
            servedTail = end
            lastText = text
            return text
        }
        val header = parsed.header
            .filter { !it.startsWith("#EXT-X-START:") }
            .map { line ->
                when {
                    line.startsWith("#EXT-X-MEDIA-SEQUENCE:") ->
                        "#EXT-X-MEDIA-SEQUENCE:${window[0].seq}"
                    line.startsWith("#EXT-X-TARGETDURATION:") ->
                        "#EXT-X-TARGETDURATION:$target"
                    else -> line
                }
            }
            .toMutableList()
        if (!header.any { it.startsWith("#EXT-X-MEDIA-SEQUENCE:") }) {
            header.add("#EXT-X-MEDIA-SEQUENCE:${window[0].seq}")
        }
        if (!header.any { it.startsWith("#EXT-X-TARGETDURATION:") }) {
            header.add("#EXT-X-TARGETDURATION:$target")
        }
        header.add(
            "#EXT-X-START:TIME-OFFSET=-${"%.3f".format(java.util.Locale.US, min(HISTORY_SECONDS, seconds - window.last().duration))},PRECISE=NO"
        )
        val out = (header + window.flatMap { it.lines }).joinToString("\n") + "\n"
        servedTail = end
        lastText = out
        return out
    }

    /** 不可合并清单的 pin：按 MEDIA-SEQUENCE 逐片替换为首次见到的地址。 */
    private fun pinRaw(text: String): String {
        val first = Regex("^#EXT-X-MEDIA-SEQUENCE:\\s*(\\d+)", RegexOption.MULTILINE)
            .find(text)?.groupValues?.get(1)?.toLongOrNull() ?: return text
        var seq = first
        return text.lines().joinToString("\n") { line ->
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) line
            else {
                val current = seq++
                val previous = pins[current]
                if (previous != null && fileName(previous) == fileName(t)) previous
                else { pins[current] = t; line }
            }
        }
    }
}


/** 后台主动刷新用：自带 OkHttp 客户端，不依赖拦截器 chain。 */
class DirectFetcher : Fetcher {
    companion object { private val sharedClient = okhttp3.OkHttpClient() }

    override fun get(url: String, headers: Map<String, String>, timeoutMs: Int): ChainFetcher.Result {
        val builder = Request.Builder().url(url)
        headers.forEach { (k, v) -> builder.header(k, v) }
        val client = sharedClient.newBuilder()
            .connectTimeout(timeoutMs.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
            .build()
        client.newCall(builder.build()).execute().use {
            return ChainFetcher.Result(it.code, it.body?.string() ?: "", it.request.url.toString())
        }
    }
}
