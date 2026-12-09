import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Mangahere"
    versionCode = 4
    contentWarning = ContentWarning.MIXED

    source {
        lang = "en"
        baseUrl = "https://www.mangahere.cc"
        id = 2L
    }
}
