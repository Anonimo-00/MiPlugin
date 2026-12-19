android {
    namespace = "com.anonimo00.dlnacaster"

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        // La misma version que se publica en plugins.json; no hay que
        // mantener una constante manual en el codigo Kotlin.
        buildConfigField("int", "PLUGIN_VERSION", project.version.toString())
    }
}

cloudstream {
    description = "Transmite las descargas a televisores DLNA/UPnP de la red local"
    authors = listOf("Anonimo-00")
    status = 1
    language = "es"
}
