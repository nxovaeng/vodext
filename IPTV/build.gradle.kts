// use an integer for version numbers
version = 13


cloudstream {
    language = "zh"
    // All of these properties are optional, you can safely remove them

    description = "央视频直播（免费1080p）+ 咪咕直播（地方台全，游客540p，登录后高清），央视频拦截器代理拉流免后端"
    authors = listOf("nxovaeng")

    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     * */
    status = 1 // will be 3 if unspecified
    tvTypes = listOf(
        "Live",
    )

    iconUrl = "https://vod.zrocf.qzz.io/static/tvlogo.png"
}
