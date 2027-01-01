package nxovaeng

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.UUID

/**
 * 央视频直播 provider：63 个公开频道匿名取流，免费 1080p，零账号零配置。
 *
 * 取流算法移植自 akiralereal/iptv（GPL-3.0）的 extractors/yangshipin 原方案：
 * 冒充 iPhone 客户端，以腾讯 TEA 封装的 cKey 票据向 bkliveinfo 接口取票，
 * 换回明文 HLS 主备入口，清单与分片由播放器直连官方 CDN。
 * 会员频道（网页加扰）与投屏档（服务端转发）不在此列。
 *
 * 长挂一个台是主要场景：每次现取票不复用入口，失败冷却 30 秒不连环打官方
 * （取票有 IP 限频），只给一条拍平后的媒体清单链。
 */
data class YspChannel(
    val id: String,
    val name: String,
    val channelId: String,
    val livePid: String,
    val defn: String = "fhd",
    val group: String,
)

object YangshipinApi {
    private const val API_URL = "https://bkliveinfo.ysp.cctv.cn/"
    private const val PLATFORM = 4330403
    private const val APP_VERSION = "V8.22.1035.3031"

    // 只声明 AVC/H.264 能力，不向接口申报 HEVC（上游同参数）
    private val H264_CAPABILITY = Base64.encodeToString(
        "H(30:1080,60:1080|30:1080,60:1080)".toByteArray(), Base64.NO_WRAP
    )

    val channels: List<YspChannel> = listOf(
        // 央视
        YspChannel("cctv1", "CCTV1综合", "2024078201", "600001859", group = "央视"),
        YspChannel("cctv2", "CCTV2财经", "2024075401", "600001800", group = "央视"),
        YspChannel("cctv3", "CCTV3综艺", "2024068501", "600001801", group = "央视"),
        YspChannel("cctv4", "CCTV4中文国际", "2029797101", "600001814", group = "央视"),
        YspChannel("cctv5", "CCTV5体育", "2024078401", "600001818", group = "央视"),
        YspChannel("cctv5p", "CCTV5+体育赛事", "2024078001", "600001817", group = "央视"),
        YspChannel("cctv6", "CCTV6电影", "2013693901", "600108442", group = "央视"),
        YspChannel("cctv7", "CCTV7国防军事", "2024072001", "600004092", group = "央视"),
        YspChannel("cctv8", "CCTV8电视剧", "2029793001", "600001803", group = "央视"),
        YspChannel("cctv9", "CCTV9纪录", "2024078601", "600004078", group = "央视"),
        YspChannel("cctv10", "CCTV10科教", "2024078701", "600001805", group = "央视"),
        YspChannel("cctv11", "CCTV11戏曲", "2027248701", "600001806", group = "央视"),
        YspChannel("cctv12", "CCTV12社会与法", "2027248801", "600001807", group = "央视"),
        YspChannel("cctv13", "CCTV13新闻", "2029797201", "600001811", group = "央视"),
        YspChannel("cctv14", "CCTV14少儿", "2027248901", "600001809", group = "央视"),
        YspChannel("cctv15", "CCTV15音乐", "2027249001", "600001815", group = "央视"),
        YspChannel("cctv16", "CCTV16奥林匹克", "2027249101", "600098637", group = "央视"),
        YspChannel("cctv164k", "CCTV16 4K", "2027249301", "600099502", group = "央视"),
        YspChannel("cctv17", "CCTV17农业农村", "2027249401", "600001810", group = "央视"),
        YspChannel("cctv4k", "CCTV4K超高清", "2029810301", "600002264", group = "央视"),
        YspChannel("cctv8k", "CCTV8K超高清", "2026774101", "600156816", group = "央视"),
        YspChannel("cgtn", "CGTN", "2024181701", "600014550", group = "央视"),
        YspChannel("cgtnfy", "CGTN法语", "2024181801", "600084704", group = "央视"),
        YspChannel("cgtney", "CGTN俄语", "2024181901", "600084758", group = "央视"),
        YspChannel("cgtnalby", "CGTN阿拉伯语", "2024182001", "600084782", group = "央视"),
        YspChannel("cgtnxby", "CGTN西班牙语", "2024182101", "600084744", group = "央视"),
        YspChannel("cgtnwyjl", "CGTN纪录", "2024182301", "600084781", group = "央视"),
        YspChannel("cctvfyjc", "CCTV风云剧场", "2025637103", "600099658", "shd", "央视"),
        YspChannel("cctvdyjc", "CCTV第一剧场", "2026874203", "600099655", "shd", "央视"),
        YspChannel("cctvhjjc", "CCTV怀旧剧场", "2026874303", "600099620", "shd", "央视"),
        YspChannel("cetv1", "CETV1", "2022823801", "600171827", group = "央视"),
        YspChannel("gxpd", "国学频道", "2029360403", "600213139", group = "央视"),
        // 卫视
        YspChannel("bjws", "北京卫视", "2024052703", "600002309", group = "卫视"),
        YspChannel("jsws", "江苏卫视", "2024171103", "600002521", group = "卫视"),
        YspChannel("dfws", "东方卫视", "2024054503", "600002483", group = "卫视"),
        YspChannel("zjws", "浙江卫视", "2024054703", "600002520", group = "卫视"),
        YspChannel("hnws", "湖南卫视", "2024054803", "600002475", group = "卫视"),
        YspChannel("hbws", "湖北卫视", "2024171203", "600002508", group = "卫视"),
        YspChannel("gdws", "广东卫视", "2024060903", "600002485", group = "卫视"),
        YspChannel("gxws", "广西卫视", "2024060703", "600002509", group = "卫视"),
        YspChannel("hljws", "黑龙江卫视", "2029797003", "600002498", group = "卫视"),
        YspChannel("hnws2", "海南卫视", "2024055603", "600002506", group = "卫视"),
        YspChannel("cqws", "重庆卫视", "2024061103", "600002531", group = "卫视"),
        YspChannel("szws", "深圳卫视", "2024061303", "600002481", group = "卫视"),
        YspChannel("scws", "四川卫视", "2024061403", "600002516", group = "卫视"),
        YspChannel("henanws", "河南卫视", "2029797303", "600002525", group = "卫视"),
        YspChannel("fjdnhz", "东南卫视", "2024061503", "600002484", group = "卫视"),
        YspChannel("gzhws", "贵州卫视", "2024061603", "600002490", group = "卫视"),
        YspChannel("jxws", "江西卫视", "2024061703", "600002503", group = "卫视"),
        YspChannel("lnws", "辽宁卫视", "2024171303", "600002505", group = "卫视"),
        YspChannel("ahws", "安徽卫视", "2024171403", "600002532", group = "卫视"),
        YspChannel("hbws2", "河北卫视", "2024171503", "600002493", group = "卫视"),
        YspChannel("sdws", "山东卫视", "2029787903", "600002513", group = "卫视"),
        YspChannel("tjws", "天津卫视", "2019927003", "600152137", group = "卫视"),
        YspChannel("jlws", "吉林卫视", "2025561503", "600190405", group = "卫视"),
        YspChannel("shanxiws", "陕西卫视", "2029795103", "600190400", group = "卫视"),
        YspChannel("nxws", "宁夏卫视", "2025608503", "600190737", group = "卫视"),
        YspChannel("nmgws", "内蒙古卫视", "2025561203", "600190401", group = "卫视"),
        YspChannel("ynws", "云南卫视", "2025561303", "600190402", group = "卫视"),
        YspChannel("shanxiws2", "山西卫视", "2025560803", "600190407", group = "卫视"),
        YspChannel("qhws", "青海卫视", "2025559103", "600190406", group = "卫视"),
        YspChannel("xzws", "西藏卫视", "2025558003", "600190403", group = "卫视"),
        YspChannel("xjws", "新疆卫视", "2019927403", "600152138", group = "卫视"),
    )

    private data class CachedUrls(val urls: List<String>, val expiresAt: Long)
    private val urlCache = mutableMapOf<String, CachedUrls>()

    private fun isOfficialMediaUrl(value: String): Boolean {
        val host = value.substringAfter("://", "").substringBefore("/").substringBefore(":")
        return value.startsWith("https://") && (
            host == "cctv.cn" || host.endsWith(".cctv.cn") ||
                host == "cctv.com" || host.endsWith(".cctv.com")
            )
    }

    /**
     * 取一条可播的媒体清单地址。每次现取票、不复用入口：官方 CDN 对同一
     * 入口地址重复取清单会回 403（上游实测），缓存复用或主备双链被播放器
     * 探活各取一次，都会把入口用掉、正式播放时 2004 退出。
     * 预取主清单并拍平到子清单（媒体清单），与上游中继下发的是同一层。
     * 失败冷却 30 秒，期间不打官方（取票 IP 限频）。
     */
    suspend fun playUrl(channel: YspChannel): String {
        urlCache[channel.id]?.let {
            if (it.urls.isEmpty() && it.expiresAt > System.currentTimeMillis()) return ""
        }
        val entries = try {
            requestPlayUrls(channel)
        } catch (e: Exception) {
            emptyList()
        }
        var result = ""
        for (entry in entries) {
            result = resolveMediaPlaylist(entry)
            if (result.isNotEmpty()) break
        }
        // 预取拍平失败不等于播不了：回退直给入口，让播放器自己取清单，
        // 总好过一条链都不给（v8 实测全台「未找到链接」）。
        if (result.isEmpty() && entries.isNotEmpty()) result = entries.first()
        if (result.isEmpty()) {
            urlCache[channel.id] = CachedUrls(emptyList(), System.currentTimeMillis() + 30_000L)
        }
        return result
    }

    /** 取主清单，拍平到第一个子清单；本身已是媒体清单则原样返回。 */
    private suspend fun resolveMediaPlaylist(entry: String): String {
        return try {
            val text = app.get(
                entry,
                headers = mapOf(
                    "Accept" to "application/vnd.apple.mpegurl,application/json,*/*",
                    "Referer" to "https://live.cctv.cn/",
                    "User-Agent" to "qqlive",
                )
            ).text
            if (!text.trimStart().startsWith("#EXTM3U")) return ""
            val lines = text.lines()
            for (i in lines.indices) {
                if (!lines[i].trim().startsWith("#EXT-X-STREAM-INF")) continue
                for (j in i + 1 until lines.size) {
                    val value = lines[j].trim()
                    if (value.isEmpty() || value.startsWith("#")) continue
                    val variant = java.net.URI(entry).resolve(value).toString()
                    return if (isOfficialMediaUrl(variant)) variant else ""
                }
            }
            entry
        } catch (e: Exception) {
            ""
        }
    }

    private suspend fun requestPlayUrls(channel: YspChannel): List<String> {
        val ticket = createCKey(channel.channelId)
        val params = linkedMapOf(
            "atime" to "120",
            "livepid" to channel.livePid,
            "cnlid" to channel.channelId,
            "appVer" to APP_VERSION,
            "app_version" to "300090",
            "caplv" to "1",
            "cmd" to "2",
            "defn" to channel.defn,
            "device" to "iPhone",
            "encryptVer" to "4.2",
            "getpreviewinfo" to "0",
            "hevclv" to "0",
            "lang" to "zh-Hans_CN",
            "livequeue" to "0",
            "logintype" to "1",
            "nettype" to "1",
            "newnettype" to "1",
            "newplatform" to PLATFORM.toString(),
            "platform" to PLATFORM.toString(),
            "sdtfrom" to "v3021",
            "spacode" to "23",
            "spaudio" to "1",
            "spdemuxer" to "6",
            "spdrm" to "2",
            "spdynamicrange" to "1",
            "spflv" to "1",
            "spflvaudio" to "1",
            "sphdrfps" to "60",
            "sphttps" to "1",
            "spvcode" to H264_CAPABILITY,
            "spvideo" to "4",
            "stream" to "1",
            "system" to "1",
            "sysver" to "ios18.2.1",
            "uhd_flag" to "0",
            "cKey" to ticket.cKey,
            "guid" to ticket.guid,
            "fntick" to ticket.timestamp.toString(),
            "flowid" to ticket.flowId,
            "playbacktime" to "0",
        )
        val query = params.entries.joinToString("&") { (k, v) ->
            "$k=${java.net.URLEncoder.encode(v, "UTF-8")}"
        }
        val resp = JSONObject(
            app.get(
                "$API_URL?$query",
                headers = mapOf("User-Agent" to "qqlive", "Accept" to "application/json")
            ).text
        )
        if (resp.optInt("iretcode", -1) != 0) return emptyList()
        val urls = mutableListOf<String>()
        resp.optString("playurl").takeIf { it.isNotEmpty() }?.let { urls.add(it) }
        val backups = resp.optJSONArray("backurl_list")
        if (backups != null) {
            for (i in 0 until backups.length()) {
                val item = backups.opt(i)
                val url = when (item) {
                    is String -> item
                    is JSONObject -> item.optString("url").ifEmpty { item.optString("playurl") }
                    else -> ""
                }
                if (url.isNotEmpty()) urls.add(url)
            }
        }
        return urls.distinct().filter { isOfficialMediaUrl(it) }
    }

    // ---- cKey 票据（腾讯 TEA 封装，移植自上游 ckey.js） ----

    private val CKEY_TEA_KEY = hex("59b2f7cf725ef43c34fdd7c123411ed3")
    private val GUARD_TEA_KEY = hex("110dbec10c23e7d2e56a1cad6914ef1b")
    private val CKEY_XOR = byteArrayOf(
        0x84.toByte(), 0x2e, 0xed.toByte(), 0x08, 0xf0.toByte(), 0x66, 0xe6.toByte(), 0xea.toByte(),
        0x48, 0xb4.toByte(), 0xca.toByte(), 0xa9.toByte(), 0x91.toByte(), 0xed.toByte(), 0x6f, 0xf3.toByte()
    )
    private val GUARD_XOR = byteArrayOf(
        0xb3.toByte(), 0xc9.toByte(), 0x53, 0xa0.toByte(), 0x69, 0x13, 0xad.toByte(), 0x4d
    )

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun teaEncryptBlock(block: ByteArray, key: ByteArray): ByteArray {
        fun u32At(b: ByteArray, off: Int): Long =
            ((b[off].toLong() and 0xff) shl 24) or ((b[off + 1].toLong() and 0xff) shl 16) or
                ((b[off + 2].toLong() and 0xff) shl 8) or (b[off + 3].toLong() and 0xff)
        var y = u32At(block, 0)
        var z = u32At(block, 4)
        val k = LongArray(4) { u32At(key, it * 4) }
        var sum = 0L
        val mask = 0xffffffffL
        repeat(16) {
            sum = (sum + 0x9e3779b9L) and mask
            y = (y + ((((z shl 4) + k[0]) and mask) xor ((z + sum) and mask) xor (((z ushr 5) + k[1]) and mask))) and mask
            z = (z + ((((y shl 4) + k[2]) and mask) xor ((y + sum) and mask) xor (((y ushr 5) + k[3]) and mask))) and mask
        }
        val out = ByteArray(8)
        for (i in 0 until 4) {
            out[i] = (y ushr (24 - i * 8)).toByte()
            out[4 + i] = (z ushr (24 - i * 8)).toByte()
        }
        return out
    }

    private fun checksum(buffer: ByteArray): Long {
        var value = 0L
        for (byte in buffer) {
            value = (0x83L * value + (byte.toLong() and 0xff)) and 0x7fffffffL
        }
        return value
    }

    /** 腾讯/QQ TEA 的八字节反馈模式。 */
    private fun encryptTeaPacket(input: ByteArray, key: ByteArray, random: SecureRandom): ByteArray {
        val padLength = (8 - ((input.size + 10) % 8)) % 8
        val plain = ByteArrayOutputStream().apply {
            write((random.nextInt(256) and 0xf8) or padLength)
            write(ByteArray(padLength).also { random.nextBytes(it) })
            write(ByteArray(2).also { random.nextBytes(it) })
            write(input)
            write(ByteArray(7))
        }.toByteArray()
        val output = ByteArrayOutputStream()
        var previousPlain = ByteArray(8)
        var previousCipher = ByteArray(8)
        var offset = 0
        while (offset < plain.size) {
            val source = plain.copyOfRange(offset, offset + 8)
            val mixed = ByteArray(8) { (source[it].toInt() xor previousCipher[it].toInt()).toByte() }
            val encrypted = teaEncryptBlock(mixed, key)
            val cipher = ByteArray(8) { (encrypted[it].toInt() xor previousPlain[it].toInt()).toByte() }
            output.write(cipher)
            previousPlain = mixed
            previousCipher = cipher
            offset += 8
        }
        return output.toByteArray()
    }

    private fun lengthPrefixed(value: String): ByteArray {
        val data = value.toByteArray(Charsets.UTF_8)
        return byteArrayOf((data.size ushr 8).toByte(), data.size.toByte()) + data
    }

    private fun uint32(value: Long): ByteArray =
        ByteArray(4) { (value ushr (24 - it * 8)).toByte() }

    private fun createGuard(timestamp: Long, guid: String, random: SecureRandom): String {
        fun tail(value: String) = if (value.length >= 5) value.takeLast(5) else ""
        val body = uint32(timestamp) +
            lengthPrefixed(tail(guid)) +
            lengthPrefixed(tail("null")) +
            lengthPrefixed(tail("null")) +
            lengthPrefixed("-1")
        val plain = lengthPrefixedBytes(body)
        val encrypted = encryptTeaPacket(plain, GUARD_TEA_KEY, random) + uint32(checksum(plain))
        for (i in encrypted.indices) {
            encrypted[i] = (encrypted[i].toInt() xor GUARD_XOR[i and 7].toInt()).toByte()
        }
        return encrypted.joinToString("") { "%02X".format(it) }
    }

    private fun lengthPrefixedBytes(data: ByteArray): ByteArray =
        byteArrayOf((data.size ushr 8).toByte(), data.size.toByte()) + data

    private fun buildPacket(
        channelId: String, timestamp: Long, guid: String, guard: String, uid: String
    ): ByteArray {
        val body = ByteArrayOutputStream().apply {
            write(hex("0000004200000004000004d2"))
            write(uint32(PLATFORM.toLong()))
            write(uint32(0))
            write(uint32(timestamp))
            write(lengthPrefixed("dcgh"))
            write(lengthPrefixed("_zj1A5Gh6QYcxWjIUGos2w=="))
            write(lengthPrefixed(APP_VERSION))
            write(lengthPrefixed(channelId))
            write(lengthPrefixed(guid))
            write(uint32(1))
            write(uint32(1))
            write(lengthPrefixed(uid))
            write(lengthPrefixed("nil"))
            write(lengthPrefixed("57eab0c4-2c58-44c6-8ae9-dd2757525dc5"))
            write(lengthPrefixed("nil"))
            write(lengthPrefixed("v0.1.000"))
            write(lengthPrefixed("com.cctv.yangshipin.app.iphone"))
            write(lengthPrefixed(PLATFORM.toString()))
            write(lengthPrefixed("ex_json_bus"))
            write(lengthPrefixed("ex_json_vs"))
            write(lengthPrefixed(guard))
        }.toByteArray()
        val packet = ByteArray(body.size + 2)
        packet[0] = (body.size ushr 8).toByte()
        packet[1] = body.size.toByte()
        body.copyInto(packet, 2)
        val sum = checksum(packet)
        for (i in 0 until 4) packet[18 + i] = (sum ushr (24 - i * 8)).toByte()
        return packet
    }

    data class Ticket(val cKey: String, val guid: String, val timestamp: Long, val flowId: String)

    fun createCKey(channelId: String): Ticket {
        val random = SecureRandom()
        val timestamp = System.currentTimeMillis() / 1000
        val guid = ByteArray(16).also { random.nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
        val guard = createGuard(timestamp, guid, random)
        // uid 服务端不校验（上游实测），每次随机不留固定特征
        val uid = ByteArray(4).also { random.nextBytes(it) }
            .joinToString("") { "%02X".format(it) }
        val packet = buildPacket(channelId, timestamp, guid, guard, uid)
        val encrypted = encryptTeaPacket(packet, CKEY_TEA_KEY, random) + uint32(checksum(packet))
        for (i in encrypted.indices) {
            encrypted[i] = (encrypted[i].toInt() xor CKEY_XOR[i and 15].toInt()).toByte()
        }
        val encoded = Base64.encodeToString(encrypted, Base64.NO_WRAP)
            .replace('+', '_').replace('/', '-').trimEnd('=')
        return Ticket(
            cKey = "--01$encoded",
            guid = guid,
            timestamp = timestamp,
            flowId = "${UUID.randomUUID().toString().uppercase()}_$PLATFORM",
        )
    }
}

class YangshipinProvider : MainAPI() {
    override var mainUrl = "https://www.yangshipin.cn"
    override var name = "央视频直播"
    override var lang = "zh"
    override val hasMainPage = true
    override val hasDownloadSupport = false
    override val supportedTypes = setOf(TvType.Live)

    override val mainPage = mainPageOf(
        "央视" to "央视",
        "卫视" to "卫视",
    )

    private fun YspChannel.toSearchResponse() =
        newMovieSearchResponse(name, id, TvType.Live, fix = false)

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val channels = YangshipinApi.channels.filter { it.group == request.data }
        return newHomePageResponse(
            listOf(HomePageList(request.name, channels.map { it.toSearchResponse() })),
            hasNext = false
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return YangshipinApi.channels
            .filter { it.name.contains(query, ignoreCase = true) }
            .map { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        val id = url.substringAfterLast("/")
        val channel = YangshipinApi.channels.firstOrNull { it.id == id }
            ?: return newMovieLoadResponse("直播频道", id, TvType.Live, id)
        val groupChannels = YangshipinApi.channels.filter { it.group == channel.group }
        val episodes = groupChannels.mapIndexed { index, ch ->
            newEpisode(ch.id, fix = false, initializer = {
                this.name = ch.name
                this.episode = index + 1
            })
        }
        return newTvSeriesLoadResponse(channel.name, id, TvType.TvSeries, episodes) {
            plot = "央视频${channel.group} · 共 ${episodes.size} 个频道 · 免费 1080p"
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = data.substringAfterLast("/")
        val channel = YangshipinApi.channels.firstOrNull { it.id == id } ?: return false
        val url = YangshipinApi.playUrl(channel)
        if (url.isEmpty()) return false
        callback.invoke(
            newExtractorLink(name, name, url, ExtractorLinkType.M3U8) {
                referer = "https://live.cctv.cn/"
                headers = mapOf("User-Agent" to "qqlive")
            }
        )
        return true
    }
}
