// Compila sulla JVM del PC gli stessi file puri del disegno della lente (flavor glasses di :mobile)
// e li fa disegnare su Graphics2D: anteprime PNG senza telefono. Nessuna dipendenza da Android:
// l'unico tipo Android citato da quei file (Bitmap, nelle interfacce) è sostituito da uno stub.
plugins {
    kotlin("jvm") version "2.3.0"
    application
}

val androidDir = rootDir.resolve("../..")
val navMain = androidDir.resolve("mobile/src/glasses/kotlin/com/jarvis/voice/mobile/glasses/nav")
val navTest = androidDir.resolve("mobile/src/testGlasses/kotlin/com/jarvis/voice/mobile/glasses/nav")

/** I file del disegno senza Android (Canvas e Bitmap stanno in NavMapAndroidPainter e NavMapRenderer). */
val navSources by tasks.registering(Sync::class) {
    from(navMain) {
        include(
            "NavModel.kt", "NavFrameSource.kt", "MapTileSource.kt", "TileMath.kt", "NavMapZoom.kt",
            "NavMapText.kt", "ManeuverGlyphs.kt", "NavMapPainter.kt", "NavMapComposer.kt",
            "NavMapTilesClient.kt", "GroundProjection.kt",
        )
    }
    from(navTest) { include("NavSampleScenes.kt") }
    into(layout.buildDirectory.dir("nav-src"))
}

kotlin {
    jvmToolchain(17)
    sourceSets.main {
        kotlin.srcDir(navSources)
        kotlin.srcDir("src/stub/kotlin")
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.json:json:20240303")
}

application {
    mainClass.set("com.jarvis.voice.mobile.glasses.nav.NavSamplesKt")
}

tasks.named<JavaExec>("run") {
    workingDir = rootDir
    systemProperty("java.awt.headless", "true")
    systemProperty("nav.localProperties", androidDir.resolve("local.properties").absolutePath)
}
