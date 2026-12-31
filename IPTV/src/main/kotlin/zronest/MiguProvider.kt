package nxovaeng

import android.content.Context
import android.content.SharedPreferences
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 咪咕视频直播 provider。
 *
 * 取流算法移植自 akiralereal/iptv（GPL-3.0）的 extractors/migu：
 * 频道表走 program-sc 接口，播放时按 android 客户端签名（MD5 salt/sign +
 * ddCalcu）向 play.miguvideo.com 取调度地址，清单与分片由播放器直连咪咕
 * CDN，无服务端转发。游客走旧版 720p 签名路线；填了账号（插件设置）后按
 * 画质档位取流，超出权益时自动降档，Token 失效时咪咕静默按游客给流。
 */
object MiguSettings {
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        prefs = context.getSharedPreferences("migu_iptv", Context.MODE_PRIVATE)
    }

    var userId: String
        get() = prefs?.getString("userId", "")?.trim() ?: ""
        set(value) { prefs?.edit()?.putString("userId", value.trim())?.apply() }

    var token: String
        get() = prefs?.getString("token", "")?.trim() ?: ""
        set(value) { prefs?.edit()?.putString("token", value.trim())?.apply() }

    /** 画质档位：2 标清 / 3 高清720 / 4 蓝光1080 / 7 原画 / 9 4K，后三档需 VIP。 */
    var rateType: Int
        get() = prefs?.getInt("rateType", 4) ?: 4
        set(value) { prefs?.edit()?.putInt("rateType", value)?.apply() }

    /** 老电视盒子 H.265 硬解不稳，默认关；画质档位本身不受影响。 */
    var enableH265: Boolean
        get() = prefs?.getBoolean("enableH265", false) ?: false
        set(value) { prefs?.edit()?.putBoolean("enableH265", value)?.apply() }

    val hasAccount: Boolean
        get() = isHeaderValue(userId) && isHeaderValue(token)

    // 账号走请求头，含空格/中文等字符会让请求发不出去，按未登录处理（上游同规则）
    private fun isHeaderValue(value: String): Boolean =
        value.isNotEmpty() && value.all { it.code in 0x21..0x7e }

    /**
     * Token 失效发现（上游 account.js 同机制）：咪咕对过期/被顶掉的 Token
     * 不报错，取流照样回可播地址，只是按游客给（body.auth.logined=false，
     * 上游 2026-10-06 实测）。播放时记下登录结果，设置页据此提示，
     * 否则画质静默掉档没人察觉。状态只绑当前账号摘要，换账号自动失效。
     */
    private fun accountKey(userId: String, token: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest("$userId\n$token".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(12)

    fun noteAuth(userId: String, token: String, logined: Boolean?) {
        if (logined == null || userId.isEmpty() || token.isEmpty()) return
        prefs?.edit()
            ?.putString("authAccountKey", accountKey(userId, token))
            ?.putBoolean("authLogined", logined)
            ?.apply()
    }

    /** 设置页顶部状态行：让配账号的人一眼看出当前是游客、未验证还是 Token 已失效。 */
    fun statusText(): String {
        val id = userId
        val tk = token
        if (id.isEmpty() && tk.isEmpty()) return "当前：游客模式（720p），填账号后可看高清"
        if (id.isEmpty() || tk.isEmpty()) return "当前：账号只填了一半，按游客播放，请补全 ID 和 Token"
        if (!hasAccount) return "当前：账号含空格/中文等非法字符，发不出去，按游客播放，请重新填写"
        val verified = prefs?.getString("authAccountKey", "") == accountKey(id, tk)
        if (!verified) return "当前：已填账号，尚未验证（播一个频道后这里会显示结果）"
        return if (prefs?.getBoolean("authLogined", false) == true) {
            "当前：账号登录正常（上次取流已登录）"
        } else {
            "当前：Token 已被咪咕拒绝（过期或已在别处退出），正按游客播放，请重新获取 Token"
        }
    }
}

data class MiguChannel(
    val name: String,
    val pid: String,
    val logo: String,
    val group: String,
)

object MiguApi {
    private const val CATE_URL =
        "https://program-sc.miguvideo.com/live/v2/tv-data/1ff892f2b5ab4a79be6e25b69d2f5d05"
    private const val DATA_URL = "https://program-sc.miguvideo.com/live/v2/tv-data/"
    private const val PLAY_URL = "https://play.miguvideo.com/playurl/v1/play/playurl"
    private const val EPG_URL = "https://program-sc.miguvideo.com/live/v2/tv-programs-data/"

    private val EXCLUDED = setOf("中国天气", "新动力量创一流")

    private var cachedGroups: List<Pair<String, List<MiguChannel>>>? = null
    private var cacheTime: Long = 0
    private const val CACHE_MS = 6 * 60 * 60 * 1000L

    // 播放地址缓存：签名有效期 3 小时，失败 1 分钟后重试（上游同规则）。
    // 键含账号与档位，改设置后不串旧流。
    private data class CachedUrl(val url: String, val expiresAt: Long)
    private val urlCache = mutableMapOf<String, CachedUrl>()

    /** 设置保存后清缓存，否则改了账号/画质三小时内仍下发旧流（上游同规则）。 */
    fun clearUrlCache() = urlCache.clear()

    /**
     * 取流请求统一入口：咪咕回 BLACK_APP_OR_TERMINAL 时切换 appCode 头
     * 重试一次（上游 2026-12-15 实测带 appCode 会被拒、个别频道又需要，
     * 两种形态都存在）。只在命中该 rid 时多发一次请求，其余零变化。
     */
    private suspend fun playRequest(url: String, headers: Map<String, String>): JSONObject {
        val resp = JSONObject(app.get(url, headers = headers).text)
        if (resp.optString("rid") != "BLACK_APP_OR_TERMINAL") return resp
        val retryHeaders = headers + ("appCode" to "miguvideo_default_android")
        return JSONObject(app.get(url, headers = retryHeaders).text)
    }

    suspend fun groups(): List<Pair<String, List<MiguChannel>>> {
        val now = System.currentTimeMillis()
        cachedGroups?.let { if (now - cacheTime < CACHE_MS) return it }

        val cateResp = JSONObject(app.get(CATE_URL).text)
        val liveList = cateResp.optJSONObject("body")?.optJSONArray("liveList")
            ?: throw ErrorLoadingException("咪咕分类接口无响应")

        val cates = mutableListOf<Pair<String, String>>()
        for (i in 0 until liveList.length()) {
            val item = liveList.optJSONObject(i) ?: continue
            val name = item.optString("name")
            val vomsId = item.optString("vomsID")
            if (name.isEmpty() || name == "热门" || vomsId.isEmpty()) continue
            cates.add(name to vomsId)
        }

        val fetched = cates.amap { (cateName, vomsId) ->
            val channels = try {
                val resp = JSONObject(app.get(DATA_URL + vomsId).text)
                val dataList = resp.optJSONObject("body")?.optJSONArray("dataList")
                val list = mutableListOf<MiguChannel>()
                if (dataList != null) {
                    for (i in 0 until dataList.length()) {
                        val item = dataList.optJSONObject(i) ?: continue
                        val name = item.optString("name").trim()
                        val pid = item.optString("pID")
                        if (name.isEmpty() || pid.isEmpty() || name in EXCLUDED) continue
                        val logo = item.optJSONObject("pics")?.optString("highResolutionH") ?: ""
                        list.add(MiguChannel(name, pid, logo, cateName))
                    }
                }
                list
            } catch (e: Exception) {
                emptyList()
            }
            cateName to channels
        }

        val deduped = dedupe(fetched.filter { it.second.isNotEmpty() })
        if (deduped.isEmpty()) throw ErrorLoadingException("咪咕频道列表为空")
        cachedGroups = deduped
        cacheTime = now
        return deduped
    }

    /**
     * 跨分组去重：同一 pID 只留在最先出现的分组（咪咕分类顺序即优先级）；
     * CCTV5 / CCTV5+ 例外，体育与央视各留一份。
     */
    private fun dedupe(
        groups: List<Pair<String, List<MiguChannel>>>
    ): List<Pair<String, List<MiguChannel>>> {
        val seen = mutableSetOf<String>()
        val seenExceptions = mutableSetOf<String>()
        return groups.mapNotNull { (groupName, channels) ->
            val kept = channels.filter { channel ->
                val keepInBoth = (groupName == "体育" || groupName == "央视") &&
                    (channel.name == "CCTV5体育" || channel.name == "CCTV5+体育赛事")
                if (keepInBoth) {
                    val key = "${channel.pid}::$groupName"
                    if (key in seenExceptions) false
                    else { seenExceptions.add(key); seen.add(channel.pid); true }
                } else if (channel.pid in seen) false
                else { seen.add(channel.pid); true }
            }
            if (kept.isEmpty()) null else groupName to kept
        }
    }

    /** 当前节目名（节目单接口），取不到返回空串，不影响播放。 */
    suspend fun currentProgram(pid: String): String {
        return try {
            val day = SimpleDateFormat("yyyyMMdd", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("Asia/Shanghai")
            }.format(Date())
            val resp = JSONObject(app.get("$EPG_URL$pid/$day").text)
            val content = resp.optJSONObject("body")
                ?.optJSONArray("program")?.optJSONObject(0)
                ?.optJSONArray("content") ?: return ""
            val now = System.currentTimeMillis()
            var next = ""
            for (i in 0 until content.length()) {
                val item = content.optJSONObject(i) ?: continue
                val start = item.optLong("startTime")
                val end = item.optLong("endTime")
                val title = item.optString("contName")
                if (title.isEmpty()) continue
                if (now in start until end) return "正在播：$title"
                if (start > now && next.isEmpty()) {
                    val time = SimpleDateFormat("HH:mm", Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("Asia/Shanghai")
                    }.format(Date(start))
                    next = "下一档 $time：$title"
                }
            }
            next
        } catch (e: Exception) {
            ""
        }
    }

    /**
     * 取播放地址。游客（未填账号）走旧版 720p 路线；有账号按设置档位，
     * 超出权益（TIPS_NEED_MEMBER）按上游规则降档重试。
     * 返回调度地址本身，播放器就近分配 CDN 节点，不在本地解析 302。
     */
    suspend fun playUrl(pid: String): String {
        val userId = if (MiguSettings.hasAccount) MiguSettings.userId else ""
        val token = if (MiguSettings.hasAccount) MiguSettings.token else ""
        val rateType = MiguSettings.rateType
        // 键含 Token 摘要：同账号换 Token 不串旧流（摘要只在内存里，不落盘）
        val tokenKey = if (token.isEmpty()) "" else md5(token).take(8)
        val cacheKey = "$pid|$userId|$tokenKey|$rateType|${MiguSettings.enableH265}"
        urlCache[cacheKey]?.let {
            if (it.expiresAt > System.currentTimeMillis()) return it.url
        }

        val url = try {
            if (userId.isEmpty() || token.isEmpty()) {
                if (rateType >= 3) guest720p(pid) else androidUrl("", "", pid, rateType)
            } else {
                androidUrl(userId, token, pid, rateType)
            }
        } catch (e: Exception) {
            ""
        }
        urlCache[cacheKey] = CachedUrl(
            url,
            System.currentTimeMillis() + if (url.isEmpty()) 60_000L else 3 * 60 * 60 * 1000L
        )
        return url
    }

    private suspend fun androidUrl(userId: String, token: String, pid: String, rateType: Int): String {
        if (rateType <= 1) return ""
        val timestamp = System.currentTimeMillis()
        val appVersion = "26000370"
        val md5 = md5("$timestamp$pid$appVersion")
        val salt = 1230024
        val sign = md5(md5 + "3ce941cc3cbc40528bfd1c64f9fdf6c0migu0123")

        val headers = mutableMapOf(
            "AppVersion" to "2600037000",
            "TerminalId" to "android",
            "X-UP-CLIENT-CHANNEL-ID" to "2600037000-99000-200300220100002",
        )
        // 标清一律按游客要（上游规则），其余档位带账号
        if (rateType != 2 && userId.isNotEmpty() && token.isNotEmpty()) {
            headers["UserId"] = userId
            headers["UserToken"] = token
        }

        suspend fun request(rt: Int): JSONObject {
            val h265 = if (MiguSettings.enableH265) "&h265N=true" else ""
            val url = "$PLAY_URL?sign=$sign&rateType=$rt&contId=$pid&timestamp=$timestamp" +
                "&salt=$salt&flvEnable=true&super4k=true$h265"
            return playRequest(url, headers)
        }

        var resp = request(rateType)
        if (resp.optString("rid") == "TIPS_NEED_MEMBER") {
            val offered = resp.optJSONObject("body")?.optJSONObject("urlInfo")
                ?.optString("rateType")?.toIntOrNull() ?: 0
            val fallback = if (offered >= 4) 4 else 3
            resp = request(fallback)
            if (resp.optString("rid") == "TIPS_NEED_MEMBER" && fallback != 3) {
                resp = request(3)
            }
        }
        val body = resp.optJSONObject("body") ?: return ""
        // 带账号取流时记下登录结果供设置页提示；标清不带账号，回的必然未登录，不算数
        if (rateType != 2 && userId.isNotEmpty() && token.isNotEmpty()) {
            val auth = body.optJSONObject("auth")
            if (auth != null && auth.has("logined")) {
                MiguSettings.noteAuth(userId, token, auth.optBoolean("logined"))
            }
        }
        val url = body.optJSONObject("urlInfo")?.optString("url") ?: ""
        if (url.isEmpty()) return ""
        val contId = body.optJSONObject("content")?.optString("contId")?.ifEmpty { pid } ?: pid
        return ddCalcuUrl(url, contId, rateType, userId)
    }

    /** 旧版 720p 路线：游客用它能拿到 720p，签名盐为随机 6 位 + "25"。 */
    private suspend fun guest720p(pid: String): String {
        val timestamp = System.currentTimeMillis().toString()
        val appVersion = "2600034600"
        val md5 = md5(timestamp + pid + appVersion.substring(0, 8))
        val salt = (0..999999).random().toString().padStart(6, '0') + "25"
        val sign = md5(md5 + "2cac4f2c6c3346a5b34e085725ef7e33migu" + salt.substring(0, 4))
        val h265 = if (MiguSettings.enableH265) "&h265N=true" else ""
        val url = "$PLAY_URL?sign=$sign&rateType=3&contId=$pid&timestamp=$timestamp" +
            "&salt=$salt&flvEnable=true&super4k=true$h265"
        val headers = mapOf(
            "AppVersion" to appVersion,
            "TerminalId" to "android",
            "X-UP-CLIENT-CHANNEL-ID" to "$appVersion-99000-201600010010028",
        )
        val resp = playRequest(url, headers)
        val body = resp.optJSONObject("body") ?: return ""
        val streamUrl = body.optJSONObject("urlInfo")?.optString("url") ?: ""
        if (streamUrl.isEmpty()) return ""
        val contId = body.optJSONObject("content")?.optString("contId")?.ifEmpty { pid } ?: pid
        return ddCalcuUrl720p(streamUrl, contId)
    }

    private fun md5(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * ddCalcu：把 puData 首尾交错重排，中间插入 4 个校验字符。
     * words[0] 由 userId 第 8 位决定（标清固定 'v'，短 ID 固定 'e'）。
     */
    private fun ddCalcuUrl(url: String, pid: String, rateType: Int, userId: String): String {
        val puData = url.substringAfter("&puData=", "")
        if (puData.isEmpty() || pid.length <= 6) return url
        val keys = "cdabyzwxkl"
        val words = charArrayOf('v', 'a', '0', 'a')
        if (userId.length > 7 && userId[7].isDigit()) {
            words[0] = keys[userId[7].digitToInt()]
        }
        if (rateType == 2) words[0] = 'v'
        if (userId.length in 4..8) words[0] = 'e'

        val yearFirstDigit = SimpleDateFormat("yyyy", Locale.US).format(Date())[0].digitToInt()
        val sb = StringBuilder()
        for (i in 0 until puData.length / 2) {
            sb.append(puData[puData.length - i - 1])
            sb.append(puData[i])
            when (i) {
                1 -> sb.append(words[0])
                2 -> sb.append(keys[yearFirstDigit])
                3 -> if (pid[6].isDigit()) sb.append(keys[pid[6].digitToInt()])
                4 -> sb.append(words[3])
            }
        }
        return "$url&ddCalcu=$sb&sv=10004&ct=android"
    }

    private fun ddCalcuUrl720p(url: String, pid: String): String {
        val puData = url.substringAfter("&puData=", "")
        if (puData.isEmpty() || pid.length <= 6) return url
        val keys = "cdabyzwxkl"
        val dateThirdDigit = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())[2].digitToInt()
        val sb = StringBuilder()
        for (i in 0 until puData.length / 2) {
            sb.append(puData[puData.length - i - 1])
            sb.append(puData[i])
            when (i) {
                1 -> sb.append('v')
                2 -> sb.append(keys[dateThirdDigit])
                3 -> if (pid[6].isDigit()) sb.append(keys[pid[6].digitToInt()])
                4 -> sb.append('a')
            }
        }
        return "$url&ddCalcu=$sb&sv=10004&ct=android"
    }
}

class MiguProvider : MainAPI() {
    override var mainUrl = "https://www.miguvideo.com"
    override var name = "咪咕视频"
    override var lang = "zh"
    override val hasMainPage = true
    override val hasDownloadSupport = false
    override val supportedTypes = setOf(TvType.Live)

    // 老人常用顺序在前；分组名与咪咕分类接口一致，接口没有的分组显示为空
    override val mainPage = mainPageOf(
        "央视" to "央视",
        "卫视" to "卫视",
        "地方" to "地方",
        "影视" to "影视",
        "新闻" to "新闻",
        "少儿" to "少儿",
        "体育" to "体育",
        "教育" to "教育",
        "纪实" to "纪实",
        "综艺" to "综艺",
        "熊猫" to "熊猫",
    )

    private fun MiguChannel.toSearchResponse() =
        newMovieSearchResponse(name, pid, TvType.Live, fix = false) {
            posterUrl = logo.ifEmpty { null }
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val channels = MiguApi.groups()
            .firstOrNull { it.first == request.data }?.second ?: emptyList()
        return newHomePageResponse(
            listOf(
                HomePageList(
                    request.name,
                    channels.map { it.toSearchResponse() },
                    isHorizontalImages = true
                )
            ),
            hasNext = false
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return MiguApi.groups().flatMap { it.second }
            .filter { it.name.contains(query, ignoreCase = true) }
            .distinctBy { it.pid }
            .map { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        // url 是频道 pID（内部 ID，fix=false 传入）
        val pid = url.substringAfterLast("/")
        val groups = MiguApi.groups()
        val group = groups.firstOrNull { g -> g.second.any { it.pid == pid } }
        val channel = group?.second?.firstOrNull { it.pid == pid }
            ?: return newMovieLoadResponse("直播频道", pid, TvType.Live, pid)

        // 同组频道作换台列表，点哪个播哪个
        val episodes = group.second.mapIndexed { index, ch ->
            newEpisode(ch.pid, fix = false, initializer = {
                this.name = ch.name
                this.episode = index + 1
                this.posterUrl = ch.logo.ifEmpty { null }
            })
        }
        val program = MiguApi.currentProgram(pid)
        return newTvSeriesLoadResponse(channel.name, pid, TvType.TvSeries, episodes) {
            posterUrl = channel.logo.ifEmpty { null }
            plot = listOf(program, "咪咕${channel.group} · 共 ${episodes.size} 个频道")
                .filter { it.isNotEmpty() }.joinToString("\n")
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pid = data.substringAfterLast("/")
        val url = MiguApi.playUrl(pid)
        if (url.isEmpty()) return false
        callback.invoke(
            newExtractorLink(name, name, url, ExtractorLinkType.M3U8) {
                referer = mainUrl
            }
        )
        return true
    }
}
