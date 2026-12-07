import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "EroMe Videos"
    versionCode = 6
    pkgName = "hko.eromevideos"
    contentWarning = ContentWarning.NSFW
    libVersion = "1.6"

    source {
        name = "EroMe Videos"
        lang = "es"
        baseUrl = "https://www.erome.com"
        id = 913000000006L
    }
}

dependencies {
    compileOnly(files("libs/media-source-api.jar"))
}
