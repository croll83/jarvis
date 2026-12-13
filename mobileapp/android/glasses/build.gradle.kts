import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

// Occhiali Meta Ray-Ban Display via Wearables Device Access Toolkit (DAT). Lo usa SOLO il
// flavor "glasses" di :mobile: la build "standard" non contiene né questo modulo né il DAT.
// I tipi DAT restano interni (implementation): :mobile vede solo l'API di questo modulo.
android {
    namespace = "com.jarvis.voice.glasses"
    compileSdk = 36

    defaultConfig {
        // minSdk dei moduli DAT (mwdat-core 1.1.1)
        minSdk = 29
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        // android.util.Log nei test JVM: no-op invece di "Method not mocked"
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

dependencies {
    implementation(project(":shared"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity)
    implementation(libs.kotlinx.coroutines.android)

    // DAT 1.1.1: registrazione e sessione, lente, fotocamera (hook, fase 2)
    implementation(libs.mwdat.core)
    implementation(libs.mwdat.display)
    implementation(libs.mwdat.camera)
    // Inputs (Beta, solo canali development e beta: Developer Mode va bene): touchpad, Neural Band,
    // tasto di cattura come eventi Nav, Select, Capture
    implementation(libs.mwdat.inputs)

    // Test JVM della logica pura (card della lente, versioni, spegnimento della lente, attesa del
    // collegamento, comandi degli occhiali)
    testImplementation(libs.junit)
    // org.json reale per LensContent: quello di android.jar è uno stub
    testImplementation(libs.org.json)
}
