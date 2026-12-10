import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Ikigai Mangas"
    versionCode = 60
    contentWarning = ContentWarning.MIXED

    source {
        lang = "es"
        baseUrl = "https://ikigaimangas.com"
        versionId = 2
    }
}

layout.buildDirectory.set(file(System.getProperty("user.home") + "/.aeternum-ext-build/${project.path.replace(':', '_')}"))
