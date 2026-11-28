plugins {
    alias(libs.plugins.android.application)
}

// Documented switch for WebView remote debugging (SPEC.md section 9). Off unless the build is
// started with -Pdrawshell.webviewDebugging=true (or the value in gradle.properties is changed).
val webviewDebugging: Boolean =
    providers.gradleProperty("drawshell.webviewDebugging").map { it.toBoolean() }.getOrElse(false)

// The shared policy vectors live at the repo root, outside the Gradle project.
val policyVectors = rootProject.layout.projectDirectory.file("../shared/navigation-policy-vectors.json")

android {
    // The Kotlin package and R class stay in the original internal namespace. The installed
    // package name is the applicationId below.
    namespace = "dev.tlconde.drawshell"
    compileSdk = 36
    sourceSets["main"].assets.srcDir("../../ios/Drawshell/PageScripts")
    sourceSets["main"].assets.srcDir("../../shared/PageScripts")

    defaultConfig {
        applicationId = "dev.tlconde.tldrawhome"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("boolean", "WEBVIEW_DEBUGGING", webviewDebugging.toString())
    }

    buildTypes {
        // Debug APK only (SPEC.md section 10). No release signing config exists on purpose.
        debug {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = false
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(libs.androidx.activity)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.core)
    implementation(libs.androidx.webkit)

    testImplementation(libs.junit)
}

tasks.withType<Test>().configureEach {
    val vectors = policyVectors.asFile
    inputs.file(vectors).withPropertyName("policyVectors")
    systemProperty("drawshell.policyVectors", vectors.absolutePath)
}
