import java.io.FileInputStream
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Credenziali di firma lette da keystore.properties (gitignored). Se il file manca
// (es. build di debug o CI senza segreti) la release resta non firmata ma compila.
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) FileInputStream(keystorePropsFile).use { load(it) }
}

// Credenziali DAT (occhiali Meta) da local.properties, mai nel repo (è pubblico). In Developer
// Mode valgono entrambe "0" (build-integration-android), che è il default.
val localPropsFile = rootProject.file("local.properties")
val localProps = Properties().apply {
    if (localPropsFile.exists()) FileInputStream(localPropsFile).use { load(it) }
}

// Valori del progetto Firebase (vedi il flavor "glasses"), stessi nomi in local.properties.
val FCM_KEYS = listOf("fcm_project_id", "fcm_application_id", "fcm_api_key", "fcm_sender_id")

// Immagini delle schermate (ScreenshotTest) e test con Robolectric (*RobolectricTest), flavor
// "glasses": solo a richiesta, con la cartella di uscita. Senza, i test di sempre non caricano
// Robolectric né le risorse dell'app.
//   ./gradlew :mobile:testGlassesDebugUnitTest --tests '*ScreenshotTest' --tests '*RobolectricTest' -Pscreenshots=/cartella
val screenshotsDir = providers.gradleProperty("screenshots").orNull

android {
    namespace = "com.jarvis.voice.mobile"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.jarvis.voice"
        minSdk = 28
        targetSdk = 35
        versionCode = 23
        versionName = "0.10.0"
    }

    // Due build dalla stessa base di codice:
    //  - "standard": l'app di sempre, per qualsiasi telefono. Nessun modulo :glasses, nessun DAT.
    //  - "glasses": in più gli occhiali Meta Ray-Ban Display (DAT), sempre attivi, senza
    //    interruttore. Stesso applicationId: è la stessa app (stessi dati, stesso device_id del
    //    telefono, relay del watch che si accoppia per applicationId e firma), installata al
    //    posto della standard sul telefono di chi ha gli occhiali.
    flavorDimensions += "target"
    productFlavors {
        create("standard") {
            dimension = "target"
            isDefault = true
        }
        create("glasses") {
            dimension = "target"
            // minSdk dei moduli DAT 1.1.1
            minSdk = 29
            versionNameSuffix = "-glasses"
            manifestPlaceholders["mwdat_application_id"] = localProps.getProperty("mwdat_application_id", "0")
            manifestPlaceholders["mwdat_client_token"] = localProps.getProperty("mwdat_client_token", "0")
            // Firebase Cloud Messaging (telecomando degli occhiali): niente plugin google-services e
            // niente google-services.json nel repo pubblico. I quattro valori del progetto arrivano
            // da local.properties (fcm_project_id, fcm_application_id, fcm_api_key, fcm_sender_id;
            // in CI dai secret FCM_*) e diventano stringhe di risorsa lette da FirebaseInit.
            // Mancanti = stringhe vuote: la build riesce, Firebase resta spento e il telecomando lo dice.
            for (key in FCM_KEYS) {
                resValue("string", "jarvis_$key", localProps.getProperty(key, "").trim())
            }
            // Navigazione sulla lente (DESIGN-navigazione.md, 4.3): chiave Google Maps Platform
            // (Navigation SDK, Map Tiles, Places New) da local.properties `maps_api_key`, in CI dal
            // secret MAPS_API_KEY. Stringa di risorsa del solo flavor, letta da NavKeys e passata a
            // NavigationApi.setApiKey(): niente API_KEY nel manifest, la standard non la contiene.
            // Mancante = stringa vuota: la build riesce e la navigazione dice "chiave mancante".
            resValue("string", "jarvis_maps_api_key", localProps.getProperty("maps_api_key", "").trim())
            // Navigation SDK 7.x: l'app deve puntare ad Android 16 (set-up-project). Solo qui: la
            // standard resta a 35.
            targetSdk = 36
            // L'AAR del Navigation SDK porta libgmm-jni.so per quattro ABI (circa 37 MB): il telefono
            // degli occhiali è arm64, il resto è peso inutile nell'APK.
            ndk {
                abiFilters += "arm64-v8a"
            }
        }
    }

    signingConfigs {
        create("release") {
            if (keystorePropsFile.exists()) {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Richiesto dal Navigation SDK (flavor "glasses"); vale per tutto il modulo perché
        // compileOptions non si imposta per flavor. Alla standard aggiunge solo la libreria desugar.
        isCoreLibraryDesugaringEnabled = true
    }
    testOptions {
        // android.util.Log nei test JVM del controller: no-op invece di "Method not mocked"
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = screenshotsDir != null
        unitTests.all { t ->
            if (screenshotsDir == null) {
                t.exclude("**/*ScreenshotTest*", "**/*RobolectricTest*")
            } else {
                t.systemProperty("jarvis.screenshots", screenshotsDir)
                t.maxHeapSize = "1g"
                // Le immagini vanno rifatte a ogni richiesta, anche senza modifiche
                t.outputs.upToDateWhen { false }
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
}

// Kotlin 2.3: compilerOptions al posto di android { kotlinOptions }, deprecato
kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

// Build "glasses": Rive e fbjni (dal DAT) portano entrambi libc++_shared.so, dello stesso NDK
// r27; se ne tiene uno. Solo per questo flavor: il packaging della standard non cambia.
androidComponents {
    onVariants(selector().withFlavor("target" to "glasses")) { variant ->
        variant.packaging.jniLibs.pickFirsts.add("lib/**/libc++_shared.so")
    }
}

dependencies {
    implementation(project(":shared"))
    // Occhiali Meta (DAT): solo nella build "glasses"
    "glassesImplementation"(project(":glasses"))
    // Firebase Cloud Messaging: risveglio del telefono dal telecomando degli occhiali, solo "glasses"
    "glassesImplementation"(platform(libs.firebase.bom))
    "glassesImplementation"(libs.firebase.messaging)
    // Posizione del telefono per Jarvis (offer `geo` della live), solo "glasses": fused location di
    // Play services, che la build "glasses" richiede già (FCM, Wearable). Dà un fix a basso consumo
    // da Wi-Fi e celle in meno di un secondo dove LocationManager aspetterebbe il GPS.
    "glassesImplementation"(libs.play.services.location)
    // Navigazione sulla lente: Navigation SDK senza mappa a schermo (headless), solo "glasses"
    "glassesImplementation"(libs.google.navigation)
    coreLibraryDesugaring(libs.desugar.jdk.libs.nio)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.service)

    // Compose
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    // WebSocket
    implementation(libs.okhttp)

    // Coroutines + Play Services (Wearable Task.await())
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.play.services)

    // Wearable Data Layer (relay verso lo watch)
    implementation(libs.play.services.wearable)

    // Home-screen widget
    implementation(libs.glance.appwidget)
    implementation(libs.glance.material3)

    // Opus decode (TTS downlink) — pure Java, no NDK
    implementation(libs.concentus)

    // Rive — avatar animato interattivo (state machine) per il volto centrale
    implementation(libs.rive.android)

    // Test JVM del controller (sessione hub contro orchestrator e hub finti).
    // org.json reale: quello di android.jar è uno stub.
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    testImplementation(libs.okhttp.mockwebserver)
    // Schermate in JVM (ScreenshotTest)
    "testGlassesImplementation"(platform(libs.compose.bom))
    "testGlassesImplementation"(libs.compose.ui.test.junit4)
    "testGlassesImplementation"(libs.robolectric)
}
