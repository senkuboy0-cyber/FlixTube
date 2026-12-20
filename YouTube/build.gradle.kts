version = 6

android {
    // The root build sets namespace "com.anime" for every module; override it so the
    // plugin classes live in their own package.
    namespace = "com.flixtube"
}

cloudstream {
    language = "en"
    description = "YouTube Provider - search, browse and stream YouTube videos, with a Muse India category"
    authors = listOf("senkuboy0-cyber")

    /**
     * Status int as the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta only
     * */
    status = 1 // will be 3 if unspecified
    tvTypes = listOf(
        "Movie"
    )

    iconUrl = "https://raw.githubusercontent.com/senkuboy0-cyber/FlixTube/refs/heads/main/YouTube/icon.png"
}
