import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "JAV.GURU"
    versionCode = 1
    pkgName = "hko.javguru"
    contentWarning = ContentWarning.NSFW

    source {
        name = "JAV.GURU"
        lang = "en"
        baseUrl = "https://jav.guru"
        id = 913000000007L
    }
}

dependencies {
    compileOnly(files("libs/media-source-api.jar"))
}
