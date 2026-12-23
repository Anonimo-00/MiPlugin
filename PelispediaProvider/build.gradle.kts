android {
    namespace = "com.anonimo00.pelispedia"
    // Codigo comun a todos los proveedores (busqueda inteligente, respuestas).
    sourceSets["main"].java.srcDir("../shared/src/main/kotlin")
}

cloudstream {
    description = "Peliculas y series en espanol desde pelispedia.is"
    authors = listOf("Anonimo-00")
    status = 1
    tvTypes = listOf(
        "Movie",
        "TvSeries",
    )
    language = "es"
    iconUrl = "https://pelispedia.is/wp-content/uploads/2022/01/cropped-pelispediafavicon-e1642201982676-192x192.png"
}
