import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "EroMe"
    versionCode = 1
    pkgName = "hko.erome"
    contentWarning = ContentWarning.NSFW
    libVersion = "1.6"

    source {
        name = "EroMe"
        lang = "es"
        baseUrl = "https://www.erome.com"
        id = 913000000005L
    }
}
