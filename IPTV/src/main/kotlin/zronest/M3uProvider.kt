package nxovaeng

import android.content.Context
import android.content.SharedPreferences
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink

/**
 * m3u 订阅直播 provider：填订阅地址导入频道表（分组/台标），
 * 默认指向本机 TV 常驻后端生成的订阅（央视频+咪咕清单中继）。
 * 也可填任何现成 m3u 订阅。
 */
object M3uSettings {
    private var prefs: SharedPreferences? = null
    const val DEFAULT_URL = "http://127.0.0.1:18080/playlist.m3u"

    fun init(context: Context) {
        prefs = context.getSharedPreferences("iptv_m3u", Context.MODE_PRIVATE)
    }

    var subscriptionUrl: String
        get() = prefs?.getString("url", DEFAULT_URL)?.trim().orEmpty()
            .ifEmpty { DEFAULT_URL }
        set(value) {
            prefs?.edit()?.putString("url", value.trim())?.apply()
            M3uProvider.invalidateCache()
        }
}

data class M3uChannel(
    val name: String,
    val url: String,
    val logo: String?,
    val group: String,
)

class M3uProvider : MainAPI() {
    override var mainUrl = "http://127.0.0.1:18080"
    override var name = "直播订阅"
    override var lang = "zh"
    override val hasMainPage = true
    override val hasDownloadSupport = false
    override val supportedTypes = setOf(TvType.Live)

    companion object {
        @Volatile
        private var cache: Pair<Long, List<M3uChannel>>? = null

        fun invalidateCache() {
            cache = null
        }
    }

    private suspend fun channels(): List<M3uChannel> {
        cache?.let {
            if (System.currentTimeMillis() - it.first < 5 * 60_000L) return it.second
        }
        val text = try {
            app.get(M3uSettings.subscriptionUrl).text
        } catch (e: Exception) {
            ""
        }
        val parsed = parseM3u(text, M3uSettings.subscriptionUrl)
        if (parsed.isNotEmpty()) cache = System.currentTimeMillis() to parsed
        return parsed.ifEmpty { cache?.second ?: emptyList() }
    }

    private fun parseM3u(text: String, baseUrl: String): List<M3uChannel> {
        val result = mutableListOf<M3uChannel>()
        var name = ""
        var logo: String? = null
        var group = "直播"
        for (raw in text.lines()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXTINF") -> {
                    name = line.substringAfterLast(",").trim()
                    logo = Regex("""tvg-logo="([^"]*)"""").find(line)
                        ?.groupValues?.get(1)?.ifEmpty { null }
                    group = Regex("""group-title="([^"]*)"""").find(line)
                        ?.groupValues?.get(1)?.ifEmpty { "直播" } ?: "直播"
                }
                line.isNotEmpty() && !line.startsWith("#") -> {
                    val url = try {
                        java.net.URI(baseUrl).resolve(line).toString()
                    } catch (e: Exception) {
                        line
                    }
                    if (name.isNotEmpty()) {
                        result.add(M3uChannel(name, url, logo, group))
                    }
                    name = ""; logo = null; group = "直播"
                }
            }
        }
        return result
    }

    // 分组动态来自订阅，首页先拉一次频道表再组装
    override val mainPage = mainPageOf("全部" to "全部")

    private fun M3uChannel.toSearchResponse() =
        newMovieSearchResponse(name, url, TvType.Live, fix = false) {
            posterUrl = logo
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val all = channels()
        val lists = all.groupBy { it.group }.map { (group, list) ->
            HomePageList(group, list.map { it.toSearchResponse() }, isHorizontalImages = true)
        }
        return newHomePageResponse(
            lists.ifEmpty {
                listOf(HomePageList("直播订阅", emptyList(), isHorizontalImages = true))
            },
            hasNext = false
        )
    }

    override suspend fun search(query: String): List<SearchResponse> =
        channels().filter { it.name.contains(query, ignoreCase = true) }
            .map { it.toSearchResponse() }

    override suspend fun load(url: String): LoadResponse {
        val all = channels()
        val channel = all.firstOrNull { it.url == url }
            ?: return newMovieLoadResponse("直播频道", url, TvType.Live, url)
        val groupChannels = all.filter { it.group == channel.group }
        val episodes = groupChannels.mapIndexed { index, ch ->
            newEpisode(ch.url, fix = false, initializer = {
                this.name = ch.name
                this.episode = index + 1
                this.posterUrl = ch.logo
            })
        }
        return newTvSeriesLoadResponse(channel.name, url, TvType.TvSeries, episodes) {
            plot = "${channel.group} · 共 ${episodes.size} 个频道"
            posterUrl = channel.logo
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (data.isEmpty()) return false
        callback.invoke(
            newExtractorLink(name, name, data, ExtractorLinkType.M3U8)
        )
        return true
    }
}
