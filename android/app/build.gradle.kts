// The Arctic Launcher APK. Native parts come from android/scripts (see docs/android-plan.md):
// build/jniLibs (our JNI libraries + libc++_shared.so) and build/runtime-assets (runtime.zip:
// the JDK, LWJGL natives, our GLFW and Mesa), both made by scripts/package-runtime.sh.
plugins {
    id("com.android.application")
}

android {
    namespace = "com.arcticlauncher.android"
    compileSdk = 36
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.arcticlauncher.android"
        // Android 10. Every native lib is checked against the NDK API 29 stubs; see the plan.
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0-dev"
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }

    sourceSets["main"].jniLibs.directories.add(rootProject.file("build/jniLibs").path)
    sourceSets["main"].assets.directories.add(rootProject.file("build/runtime-assets").path)
    sourceSets["main"].assets.directories.add(layout.buildDirectory.dir("ui-assets").get().asFile.path)

    androidResources {
        // runtime.zip is already compressed.
        noCompress += "zip"
    }
    packaging {
        jniLibs { useLegacyPackaging = true }
    }
}

dependencies {
    // Must match the rustls-platform-verifier-android crate in Cargo.lock (0.2.0).
    implementation("org.rustls:rustls-platform-verifier:0.2.0")
}

// The desktop launcher's texts and fonts, so both say and look the same (ui/Strings.kt, ui/Theme.kt).
val uiAssets = tasks.register<Sync>("uiAssets") {
    val app = rootProject.file("../crates/arctic-app")
    into(layout.buildDirectory.dir("ui-assets"))
    from(File(app, "locales")) { into("locales"); include("*/*.json") }
    from(File(app, "assets/fonts")) { into("fonts"); include("DejaVuSans-Subset.ttf", "DejaVuSansMono-Subset.ttf") }
}
tasks.named("preBuild") { dependsOn(uiAssets) }
