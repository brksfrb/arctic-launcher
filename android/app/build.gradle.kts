// The Arctic Launcher APK. Native parts come from android/scripts (see docs/android-plan.md):
// build/jniLibs (our JNI libraries + libc++_shared.so) and build/runtime-assets (runtime.zip:
// the JDK, LWJGL natives, our GLFW and Mesa), both made by scripts/package-runtime.sh.
import java.util.Properties

plugins {
    id("com.android.application")
}

// Version = the Cargo workspace version, so the APK and the desktop launcher move together.
// versionCode = major*10000 + minor*100 + patch (0.6.17 -> 617): monotonic as long as the workspace
// version only grows, and minor/patch stay below 100.
val workspaceVersion: String = Regex("""(?m)^version\s*=\s*"([^"]+)"""")
    .find(rootProject.file("../Cargo.toml").readText())!!.groupValues[1]
val workspaceVersionCode: Int = workspaceVersion.substringBefore('-').split('.').map { it.toInt() }
    .let { (major, minor, patch) -> major * 10000 + minor * 100 + patch }

// Release signing: env vars, or the untracked android/keystore.properties (never commit either).
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}
fun signingValue(env: String, key: String): String? = System.getenv(env)?.takeIf { it.isNotEmpty() } ?: keystoreProps.getProperty(key)

android {
    namespace = "com.arcticlauncher.android"
    compileSdk = 36
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.arcticlauncher.android"
        // Android 10. Every native lib is checked against the NDK API 29 stubs; see the plan.
        minSdk = 29
        targetSdk = 36
        versionCode = workspaceVersionCode
        versionName = workspaceVersion
        ndk { abiFilters += "arm64-v8a" }
    }

    // "sideload" (default) can update itself from GitHub releases; "play" has no updater code path
    // and does not declare REQUEST_INSTALL_PACKAGES.
    flavorDimensions += "dist"
    productFlavors {
        create("sideload") {
            dimension = "dist"
            isDefault = true
            buildConfigField("boolean", "SELF_UPDATE", "true")
        }
        create("play") {
            dimension = "dist"
            buildConfigField("boolean", "SELF_UPDATE", "false")
        }
    }
    buildFeatures { buildConfig = true }

    val keystore = signingValue("ARCTIC_KEYSTORE", "storeFile")
    signingConfigs {
        if (keystore != null) {
            create("release") {
                storeFile = file(keystore)
                storePassword = signingValue("ARCTIC_KEYSTORE_PASSWORD", "storePassword")
                keyAlias = signingValue("ARCTIC_KEY_ALIAS", "keyAlias") ?: "arctic"
                keyPassword = signingValue("ARCTIC_KEY_PASSWORD", "keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            isDebuggable = false
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }
    testOptions { unitTests.all { it.useJUnit() } }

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
    testImplementation("junit:junit:4.13.2")
    // Real org.json for the JVM unit tests (the android.jar one is a stub).
    testImplementation("org.json:json:20240303")
}

// The desktop launcher's texts and fonts, so both say and look the same (ui/Strings.kt, ui/Theme.kt).
val uiAssets = tasks.register<Sync>("uiAssets") {
    val app = rootProject.file("../crates/arctic-app")
    into(layout.buildDirectory.dir("ui-assets"))
    from(File(app, "locales")) { into("locales"); include("*/*.json") }
    from(File(app, "assets/fonts")) { into("fonts"); include("DejaVuSans-Subset.ttf", "DejaVuSansMono-Subset.ttf") }
}
tasks.named("preBuild") { dependsOn(uiAssets) }
