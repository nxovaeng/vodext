package nxovaeng

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.UUID

/**
 * 央视频直播 provider：63 个公开频道匿名取流，免费 1080p，零账号零配置。
 *
 * 取流算法移植自 akiralereal/iptv（GPL-3.0）的 extractors/yangshipin 原方案：
 * 冒充 iPhone 客户端，以腾讯 TEA 封装的 cKey 票据向 bkliveinfo 接口取票，
 * 换回明文 HLS 主备入口。会员频道（网页加扰）与投屏档不在此列。
 *
 * 播放走 Interceptor 代理拉流（免后端）：播放器只看到假地址清单，拦截器
 * 内部按上游 resolver 语义主备入口轮换刷新清单（成功入口下轮优先、单个
 * 403 换下一个、主备全 403 才冷却 30 秒、从不把重定向后的媒体清单地址
 * 当唯一刷新目标），分片经拦截器代拉，取票/清单/分片同一连接池。
 * 直连官方清单实测几分钟被 403 退出，此形态为躲开那一层。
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


    // 官方台标（央视频官网电视页图标，144×72 横图，内容寻址 PNG；
    // 国学频道官网无图标留空）。CCTV 系是透明底黑字，深色界面上偏暗，
    // 与上游给官方地址一致，暂不做卡片底图。
    private const val LOGO_BASE = "https://resources.yangshipin.cn/assets/oms/image/"
    private val LOGOS = mapOf(
        "600001859" to "202306/d57905b93540bd15f0c48230dbbbff7ee0d645ff539e38866e2d15c8b9f7dfcd",
        "600001800" to "202306/20115388de0207131af17eac86c33049b95d69eaff064e55653a1b941810a006",
        "600001801" to "202306/7b7a65c712450da3deb6ca66fbacf4f9aee00d3f20bd80eafb5ada01ec63eb3a",
        "600001814" to "202306/f357e58fdbcc076a3d65e1f958c942b2e14f14342c60736ceed98b092d35356a",
        "600001818" to "202306/0a6a7138952675983a3d854df7688557b286d59aa06166edae51506f9204d655",
        "600001817" to "202306/649ad76a90bfef55b05db9fe52e006487280f619089099d5dc971e387fc6eff0",
        "600108442" to "202306/741515efda91f03f455df8a7da4ee11fa9329139c276435cf0a9e2af398d5bf2",
        "600004092" to "202306/b29af94e295ebdf646cefb68122c429b9cd921f498ca20d2d8070252536f9ff9",
        "600001803" to "202306/ad51de94426a0ba039e6dd6a8534ea98ecc813a6176bde87b4f18cc34d6d7590",
        "600004078" to "202306/2ed1b4deeca179d5db806bb941790f82eb92a1b7299c1c38fe027f95a5caee5e",
        "600001805" to "202306/aa6157ec65188cd41826e5a2f088c3d6d153205f5f6428258d12c59999e221aa",
        "600001806" to "202306/ed12ed7c7a1034dae4350011fe039284c5d5a836506b28c9e32e3c75299625c0",
        "600001807" to "202306/484083cffaa40df7e659565e8cb4d1cc740158a185512114167aa21fa0c59240",
        "600001811" to "202306/266da7b43c03e2312186b4a999e0f060e8f15b10d2cc2c9aa32171819254cf1a",
        "600001809" to "202306/af6b603896938dc346fbb16abfc63c12cba54b0ec9d18770a15d347d115f12d5",
        "600001815" to "202306/2ceee92188ef684efe0d8b90839c4f3ad450d179dc64d59beff417059453af47",
        "600098637" to "202306/53793fa7bacd3a93ff6dc5d2758418985e1f952a316c335d663b572d8bdcd74d",
        "600099502" to "202306/53793fa7bacd3a93ff6dc5d2758418985e1f952a316c335d663b572d8bdcd74d",
        "600001810" to "202306/ddef563072f8bad2bea5b9e52674cb7b4ed50efb20c26e61994dfbdf05c1e3c0",
        "600002264" to "202306/3e9d06fd7244d950df5838750f1c6ac3456e172b51caca2c16d2282125b111e8",
        "600156816" to "202503/df543dd2e337be8bf6aa06342d8d790992f7ae47b89403606253436e40409031",
        "600014550" to "202306/a72dff758ca1c17cd0ecc8cedc11b893d208f409d5e6302faa0e9d298848abc3",
        "600084704" to "202306/a8d0046a47433d952bf6ed17062deb8bd2184ba9aec0f7781df6bf9487a3ffcf",
        "600084758" to "202306/bf0a820893cbaf20dd0333e27042e1ef9c8806e5b602b6a8c95af399db0bc77a",
        "600084782" to "202306/2e44e2aa3e7a1cedf07fd0ae59fe69e86a60a2632660a006e3e9e7397b2d107e",
        "600084744" to "202309/7c337e3dbe64402ec7e4678a619a4a6d95144e42f35161181ff78e143b7cf67a",
        "600084781" to "202309/74d3ac436a7e374879578de1d87a941fbf566d39d5632b027c5097891ed32bd5",
        "600099658" to "202306/4d549e53e6d0f632d5a633d1945280797b153e588f919221a07faa869812cc89",
        "600099655" to "202306/a556bd7d93ce65e18f243a8892b5604f4faa994a4897315914216a710a706208",
        "600099620" to "202306/5661bd04fecdb6e899f801147a22ab5d3a475bf2b62e30aec2c0023190ebc9b1",
        "600002309" to "202306/f4f23633c578beea49a3841d88d3490100f029ee349059fa532869db889872c5",
        "600002521" to "202306/380ad685c0c1d5b2c902246b8d2df6d3f9b45e2837abcfe493075bbded597a31",
        "600002483" to "202306/9bd372ca292a82ce3aa08772b07efc4af1f85c21d1f268ea33440c49e9a0a488",
        "600002520" to "202306/a66c836bd98ba3e41a2e9a570d4b9c50dedc6839e9de333e2e78212ad505f37e",
        "600002475" to "202306/4120e89d3079d08aa17d382f69a2308ec70839b278367763c34a34666c75cb88",
        "600002508" to "202306/7a6be5a2bb1dc53a945c016ff1f525dc4a84c51db371c15c89aa55404b0ba784",
        "600002485" to "202306/28886880a4dc0f06fb7e0a528a1def0591d61a65870e29176ede0cc92033bbfd",
        "600002509" to "202306/54b7e97cb816bb223fe05f3fc44da2c7820eb66e8550c19d23100f2c414ecc38",
        "600002498" to "202306/d8273ae9be698ce2db21f5b886ecac95a73429593f93713c60ed8c12c38bf0d3",
        "600002506" to "202306/6e060391fde0469801fc3d84dbf204b4f8d650d251f17d7595a6964c0bb99e81",
        "600002531" to "202306/657651f411de2673d1770d9a78b44c1265704f7468cc41d4be7f51d630768494",
        "600002481" to "202306/d59fec04c902e3581c617136d02d4b9b8c4cbe64272781ddd3525e80c823edb7",
        "600002516" to "202306/3276a414ae0eaa0f116f2045cd913367967d0c7c1e978e8621ac3879436c6ed7",
        "600002525" to "202306/74925962148a6d31c85808b6cd4e444c2a54bab393d2c5fc85e960b50e22fa86",
        "600002484" to "202306/3208fe6564a293c21b711333fb3edb05bb5b406cff840573c9a8d839680a1579",
        "600002490" to "202306/4eb45f4781d33d872af027dc01c941559aab55667dd99cc5c22bef7037807b13",
        "600002503" to "202306/3c760d0d00463855890e8a1864ea4a6b6dd66b90c29b4ac714a4b17c16519871",
        "600002505" to "202306/ac4ed6058a87c101ae7147ebc38905d0cae047fb73fd277ee5049b84f52bda36",
        "600002532" to "202306/f35fa04b51b1ee4984b03578b65403570868ebca03c6c01e11b097f999a58d9b",
        "600002493" to "202306/d545becdc81c60197b08c7f47380705e4665ed3fe55efc8b855e486f6e655378",
        "600002513" to "202306/22d403f07a7cf5410b3ad3ddb65a11aa229a32475fac213f5344c9f0ec330ca1",
        "600152137" to "202411/2642bf96eaf49fdc6b08db2cf6a3d8a7c30824bbcc199985e70e8b8846c5d14d",
        "600190405" to "202411/cfe6b0f01c7e381471b774f5a9f615e1bb70b946ad658da9ed6fcae28d752881",
        "600190400" to "202411/b63ce6fd91a92076273ea2d4679bfbe367ece51a114b54b79a66bc8de5831fa0",
        "600190737" to "202411/8392c1ee75dca2a13f6dc0efa37519be4284764fecd65415a1a9f55b11534c5b",
        "600190401" to "202411/fe60396ae9ead3125d763146d8bc1e9b51ed8e19e8dc61600e28cc0b2f2d28c7",
        "600190402" to "202411/907600c544719ffdaa6b6fa177d91b530dc9ce38e3dfd43a14ea7c805a7df97d",
        "600190407" to "202411/d9fe4441f6adcfe9fd7ee2e45bf46d2a355b0fa48ff10dbba12978d2f8cf9780",
        "600190406" to "202411/182e779878c85642049514a6e033f6be41aa8bf5f489fadc6f63dfc50863c36d",
        "600190403" to "202411/37f9668cded5cc19848cfe7dcaf717de4acc47667dde656ba2646aba372eebbe",
        "600171827" to "202412/2b9301a4795c7f23b7ec7ed651d8c7df002ce8c608168970485999b03d29f783",
        "600152138" to "202412/005fd504f809ab28ec8cdd5d34d3886f0611ddefa20ebcc0f3f7dc176ad528c7",
        "600099637" to "202306/bb3c6c9e145d698137f5bb64a582021a01b51344b929003630eb769ea65832a9",
        "600099660" to "202306/bbf1d024c5228b8dd128b0e3cb1717d173fab4ee84c3a4c8a57b1a215362ca3b",
        "600099649" to "202306/4c6b6a6d3839889f34d33db3c2f80233b26b74d3489b393487635f8704e70796",
        "600099636" to "202306/cd1e2bb52b06a991de168733e5ff0f1d85adc8042d40c8f393f723543e5dd08a",
        "600099659" to "202306/cdd1b31ede7a5ad049ed53d9a072422f829e72dd062ed2c19e077fdd01699071",
        "600099650" to "202306/fa28955ce8b2539d728bf4c6a13a46ff57ad76eae46627f7bcfb1ed8a613d3fc",
        "600099653" to "202306/14ac5ce40482cacd3d4b37435222bfe86af2b452a2f04ecbfc1d13d76edd7c57",
        "600099652" to "202306/10e14a92478011aa6c3c8562e62127f3b1908e29fcd78e4b2b24b9e6d3ec2fbc",
        "600099656" to "202306/244d72c0eb1615ed7d51c2f5db5a67f306aa3f58c05bc2d34de3aa7e956dc8c9",
        "600099651" to "202306/54a6863656fdfd8f803be193ddf22441c5000a108833889816fd2d8911715ce8"
    )

    fun logoUrl(channel: YspChannel): String? =
        LOGOS[channel.livePid]?.let { "$LOGO_BASE$it.png" }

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

    val UPSTREAM_HEADERS = mapOf(
        "Accept" to "application/vnd.apple.mpegurl,application/json,*/*",
        "Referer" to "https://live.cctv.cn/",
        "User-Agent" to "qqlive",
    )

    private fun isOfficialMediaUrl(value: String): Boolean {
        val host = value.substringAfter("://", "").substringBefore("/").substringBefore(":")
        return value.startsWith("https://") && (
            host == "cctv.cn" || host.endsWith(".cctv.cn") ||
                host == "cctv.com" || host.endsWith(".cctv.com")
            )
    }

    // ---- Interceptor 中继状态（按频道隔离，请求驱动、无后台线程） ----

    private class ChannelState {
        val lock = Any()
        var entries: List<String> = emptyList() // 主备入口，成功者排首位
        var entriesAt: Long = 0
        var manifest: String = ""
        var manifestAt: Long = 0
        var refreshMs: Long = 5_000
        var cooldownUntil: Long = 0
        @Volatile var lastAccessAt: Long = 0
        @Volatile var refresherRunning: Boolean = false
        val history = PlaylistHistory()
    }

    /** 最近错误（设置页可见）：区分接口没给地址与给了但清单 403。 */
    @Volatile var lastError: String = ""
        private set

    /** 记录最近错误，带本地时间（HH:mm:ss），设置页可见。 */
    fun recordError(message: String) {
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA)
            .format(java.util.Date())
        lastError = "[$time] $message"
    }

    private val states = mutableMapOf<String, ChannelState>()
    private val ticketTimes = ArrayDeque<Long>()

    private fun state(id: String): ChannelState =
        synchronized(states) { states.getOrPut(id) { ChannelState() } }

    /** 冷启动取票令牌桶：整机每分钟 20 张新票（上游量级，防出口限频）。 */
    private fun takeTicketBudget(): Boolean = synchronized(ticketTimes) {
        val now = System.currentTimeMillis()
        while (ticketTimes.isNotEmpty() && now - ticketTimes.first() > 60_000) {
            ticketTimes.removeFirst()
        }
        if (ticketTimes.size >= 20) false else { ticketTimes.addLast(now); true }
    }

    /**
     * 取一份下发清单。共享缓存按片长 4-10 秒；主备轮换；全 403 冷却
     * 30 秒；失败旧清单顶住（返回 lastText），从未成功才返回 null。
     */
    /** 播放期间后台主动刷新清单，不等播放器轮询；2 分钟无访问自停。 */
    private fun ensureRefresher(channel: YspChannel, st: ChannelState) {
        if (st.refresherRunning) return
        st.refresherRunning = true
        Thread {
            try {
                val fetcher = DirectFetcher()
                while (System.currentTimeMillis() - st.lastAccessAt < 120_000) {
                    Thread.sleep(st.refreshMs.coerceIn(3_000, 10_000))
                    if (System.currentTimeMillis() - st.lastAccessAt >= 120_000) break
                    synchronized(st.lock) {
                        val now = System.currentTimeMillis()
                        if (now < st.cooldownUntil) return@synchronized
                        var result = fetchRound(channel, st, fetcher, coldStart = false)
                        if (result == null && st.entries.isNotEmpty()) {
                            st.entries = emptyList()
                            st.history.clearPins()
                            result = fetchRound(channel, st, fetcher, coldStart = false)
                        }
                        if (result != null) {
                            st.manifest = result
                            st.manifestAt = System.currentTimeMillis()
                        }
                    }
                }
            } catch (e: Exception) {
                recordError("${channel.name} 后台刷新异常：${e.javaClass.simpleName} ${e.message}")
            } finally {
                st.refresherRunning = false
            }
        }.apply { isDaemon = true; name = "ysp-refresh-${channel.id}" }.start()
    }

    /** 分片 403 时作废入口缓存，下一轮清单强制换票、轮换 CDN 节点。 */
    fun invalidateEntries() {
        synchronized(states) {
            states.values.forEach { st ->
                synchronized(st.lock) {
                    st.entries = emptyList()
                    st.manifestAt = 0
                    st.history.clearPins()
                }
            }
        }
    }

    fun relayManifest(channel: YspChannel, fetch: Fetcher): String? {
        val st = state(channel.id)
        st.lastAccessAt = System.currentTimeMillis()
        ensureRefresher(channel, st)
        synchronized(st.lock) {
            val now = System.currentTimeMillis()
            if (st.manifest.isNotEmpty() && now - st.manifestAt < st.refreshMs) {
                return st.manifest
            }
            if (now < st.cooldownUntil) {
                st.manifestAt = now
                return st.history.lastText.ifEmpty { null }
            }
            val coldStart = st.manifestAt == 0L || now - st.manifestAt > 30_000
            var result = fetchRound(channel, st, fetch, coldStart)
            if (result == null && st.entries.isNotEmpty()) {
                // 缓存入口全失败：换票重取一轮（上游 acquire 两次尝试）
                st.entries = emptyList()
                result = fetchRound(channel, st, fetch, coldStart = false)
            }
            if (result != null) {
                st.manifest = result
                st.manifestAt = System.currentTimeMillis()
                return result
            }
            st.manifestAt = System.currentTimeMillis()
            return st.history.lastText.ifEmpty { null }
        }
    }

    /** 一轮：必要时取票，按入口顺序试（成功入口已排首位），单 403 换下一个。 */
    private fun fetchRound(
        channel: YspChannel, st: ChannelState, fetch: Fetcher, coldStart: Boolean,
    ): String? {
        val now = System.currentTimeMillis()
        var freshTicket = false
        if (st.entries.isEmpty() || now - st.entriesAt > 4 * 60_000L) {
            freshTicket = true
            if (coldStart && !takeTicketBudget()) return null
            val entries = try {
                requestPlayUrls(channel, fetch)
            } catch (e: Exception) {
                emptyList()
            }
            if (entries.isEmpty()) return null
            st.entries = entries
            st.entriesAt = now
        }
        var forbidden = 0
        val forbiddenAddrs = mutableListOf<String>()
        for (entry in st.entries) {
            try {
                var resp = fetch.get(entry, UPSTREAM_HEADERS)
                if (resp.status == 403) {
                    forbidden++; forbiddenAddrs.add(entry)
                    recordError("${channel.name} 清单 403：$entry")
                    continue
                }
                if (resp.status != 200 || !ManifestUtil.isManifest(resp.text)) continue
                val variant = ManifestUtil.firstVariant(resp.text, resp.finalUrl)
                if (variant != null) {
                    if (!isOfficialMediaUrl(variant)) continue
                    resp = fetch.get(variant, UPSTREAM_HEADERS)
                    if (resp.status == 403) {
                        forbidden++; forbiddenAddrs.add(variant)
                        recordError("${channel.name} 子清单 403：$variant")
                        continue
                    }
                    if (resp.status != 200 || !ManifestUtil.isManifest(resp.text)) continue
                }
                if (!ManifestUtil.hasSegments(resp.text)) continue
                // 成功入口下轮优先；媒体清单地址只作本轮结果，不单独缓存刷新
                st.cooldownUntil = 0
                st.entries = listOf(entry) + st.entries.filter { it != entry }
                val td = ManifestUtil.targetDuration(resp.text)
                st.refreshMs = (td.coerceIn(4, 10) * 1000L).coerceAtLeast(4_000L)
                return st.history.extend(ManifestUtil.absolutize(resp.text, resp.finalUrl))
            } catch (e: Exception) {
                // 单入口失败换下一个
            }
        }
        if (st.entries.isNotEmpty() && forbidden == st.entries.size) {
            if (freshTicket) {
                // 新票仍全 403：疑似出口被限，这时才冷却
                recordError("${channel.name} 新票主备清单全部 403，冷却 10 秒：" + forbiddenAddrs.joinToString(" | "))
                st.cooldownUntil = System.currentTimeMillis() + 10_000L
            } else {
                // 缓存入口失效：当场换票重取，不进冷却（调用方第二轮）
                recordError("${channel.name} 缓存入口全部 403，换票重取：" + forbiddenAddrs.joinToString(" | "))
            }
            st.entries = emptyList()
            st.history.clearPins()
        }
        return null
    }

    private fun requestPlayUrls(channel: YspChannel, fetch: Fetcher): List<String> {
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
            fetch.get(
                "$API_URL?$query",
                headers = mapOf("User-Agent" to "qqlive", "Accept" to "application/json"),
                timeoutMs = 5000,
            ).text
        )
        val iret = resp.optInt("iretcode", -1)
        if (iret != 0) {
            recordError(("${channel.name} 取票接口 iretcode=$iret " + resp.optString("errinfo")).trim())
            return emptyList()
        }
        // 与上游 collectUrls 逐项对齐：playurl + backurl_list/backurlList/backurl
        // 三种形态（数组元素字符串或 {url/playurl}，或分号/逗号分隔字符串）
        val values = mutableListOf(resp.optString("playurl"))
        val backups = resp.opt("backurl_list") ?: resp.opt("backurlList") ?: resp.opt("backurl")
        when (backups) {
            is org.json.JSONArray -> for (i in 0 until backups.length()) {
                val item = backups.opt(i)
                values.add(
                    when (item) {
                        is String -> item
                        is JSONObject -> item.optString("url").ifEmpty { item.optString("playurl") }
                        else -> ""
                    }
                )
            }
            is String -> values.addAll(backups.split(';', ','))
        }
        val urls = values.map { it.trim() }.distinct().filter { isOfficialMediaUrl(it) }
        if (urls.isEmpty()) {
            recordError("${channel.name} 取票接口未返回可用 HLS 地址（iretcode=0）")
        }
        return urls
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
        newMovieSearchResponse(name, id, TvType.Live, fix = false) {
            posterUrl = YangshipinApi.logoUrl(this@toSearchResponse)
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val channels = YangshipinApi.channels.filter { it.group == request.data }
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
        return YangshipinApi.channels
            .filter { it.name.contains(query, ignoreCase = true) }
            .map { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        val id = url.substringAfterLast("/")
        val channel = YangshipinApi.channels.firstOrNull { it.id == id }
            ?: return newMovieLoadResponse("直播频道", id, TvType.Live, id)
        // 直播点开直接播，不套剧集选集；换台回频道列表
        return newMovieLoadResponse(channel.name, id, TvType.Live, id) {
            plot = "央视频${channel.group} · 免费 1080p"
            posterUrl = YangshipinApi.logoUrl(channel)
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
        // 假地址：拦截器认领后内部取票刷新；source 必须是 provider 名，
        // 播放器靠它找回 provider 取拦截器（ApiCMS 传名教训）
        callback.invoke(
            newExtractorLink(name, name, "https://ysp.local/${channel.id}.m3u8", ExtractorLinkType.M3U8)
        )
        return true
    }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor =
        YangshipinInterceptor()
}

/** 认领 ysp.local 假清单；其余请求（分片）加官方头代拉。 */
class YangshipinInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        if (url.host == "ysp.local") {
            val id = url.pathSegments.firstOrNull()?.removeSuffix(".m3u8") ?: ""
            val channel = YangshipinApi.channels.firstOrNull { it.id == id }
                ?: return syntheticError(request, 404, "unknown channel")
            val text = YangshipinApi.relayManifest(channel, ChainFetcher(chain))
                ?: return syntheticError(request, 502, "yangshipin manifest unavailable")
            return syntheticManifest(request, text)
        }
        // 分片原样透传：docker 中继里分片由播放器直拉、不带 qqlive 头；
        // 给分片加 UA/Referer 实测阿里 CDN 回 403（湖南卫视）。
        val response = chain.proceed(request)
        if (response.code != 403) return response
        YangshipinApi.recordError("分片 403：${request.url}")
        // 去掉 Referer 再试一次（播放器默认可能带清单地址作 Referer）
        response.close()
        val retry = request.newBuilder().removeHeader("Referer").build()
        val second = chain.proceed(retry)
        if (second.code == 403) {
            YangshipinApi.recordError("分片去Referer仍403：${request.url}")
            YangshipinApi.invalidateEntries()
        }
        return second
    }
}
