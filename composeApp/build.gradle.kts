import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties
import java.security.MessageDigest
import com.google.firebase.crashlytics.buildtools.gradle.CrashlyticsExtension

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.kotlinSerialization)
    // Crashlytics: adds the build id crash reports need and uploads R8 mapping files (when Firebase is configured).
    alias(libs.plugins.firebaseCrashlytics)
}

// Firebase app config: composeApp/google-services.json (public app values for project "arcade-clash").
// With the file, Google's plugin sets up Firebase and Crashlytics can upload R8 mapping files.
val hasGoogleServicesJson = file("google-services.json").exists()
if (hasGoogleServicesJson) apply(plugin = "com.google.gms.google-services")

// ---------- Backend configuration ----------
// Public values (Supabase URL + anon key) live in config/backend.properties.
// Empty SUPABASE_URL = the app runs on the built-in demo backend.
fun loadProps(path: String) = Properties().apply {
    val file = rootProject.file(path)
    if (file.exists()) file.inputStream().use { load(it) }
}
val localProps = loadProps("local.properties")          // your machine, never committed
val sharedProps = loadProps("config/backend.properties") // public values, committed
// FPN_DEMO_BACKEND=true builds against the built-in demo backend (e.g. for the in-chat web preview).
val forceDemoBackend = System.getenv("FPN_DEMO_BACKEND") == "true"

// Priority: environment variable → local.properties → config/backend.properties → default.
fun configValue(key: String, default: String = ""): String {
    if (forceDemoBackend && key.startsWith("SUPABASE_")) return ""
    return System.getenv(key)?.takeIf { it.isNotBlank() }
        ?: localProps.getProperty(key)?.takeIf { it.isNotBlank() }
        ?: sharedProps.getProperty(key)?.takeIf { it.isNotBlank() }
        ?: default
}

val firebaseConfigured = listOf("FIREBASE_PROJECT_ID", "FIREBASE_API_KEY", "FIREBASE_ANDROID_APP_ID").all { configValue(it).isNotBlank() }

// AdMob: real ids only for the store build (ADMOB_LIVE=true); otherwise Google's public test ids.
val admobLive = configValue("ADMOB_LIVE") == "true"
// ./gradlew :composeApp:bundleRelease -PforPlayBundle  → unsigned .aab for Play Console
val forPlayBundle = project.hasProperty("forPlayBundle")
fun admob(key: String, test: String) = if (admobLive) configValue(key, test) else test

val backendConfigValues = linkedMapOf(
    "SUPABASE_URL" to configValue("SUPABASE_URL"),
    "SUPABASE_ANON_KEY" to configValue("SUPABASE_ANON_KEY"),
    // Where WebGL game builds are served from (Cloudflare R2 later). Relative = same host as the web app.
    "GAMES_BASE_URL" to configValue("GAMES_BASE_URL", "games/"),
    // Sign-in options that are set up in Supabase: guest,username,google,apple,phone
    "AUTH_METHODS" to configValue("AUTH_METHODS", "guest,username"),
    "FIREBASE_PROJECT_ID" to configValue("FIREBASE_PROJECT_ID"),
    "FIREBASE_API_KEY" to configValue("FIREBASE_API_KEY"),
    "FIREBASE_ANDROID_APP_ID" to configValue("FIREBASE_ANDROID_APP_ID"),
    "FIREBASE_SENDER_ID" to configValue("FIREBASE_SENDER_ID"),
    "ADMOB_BANNER" to admob("ADMOB_BANNER", "ca-app-pub-3940256099942544/9214589741"),
    "ADMOB_INTERSTITIAL" to admob("ADMOB_INTERSTITIAL", "ca-app-pub-3940256099942544/1033173712"),
    "ADMOB_REWARDED" to admob("ADMOB_REWARDED", "ca-app-pub-3940256099942544/5224354917"),
)

// ---------- Native games (Unity as a Library) ----------
// composeApp/unity/ holds the game library built on the Mac from a Unity "Export Project"
// ("Build for FunPixelNest App.command"): unityLibrary-release.aar + unity-classes.jar.
// Without these files the app builds as before and every game uses its WebGL build.
val unityAar = file("unity/unityLibrary-release.aar")
val unityClassesJar = file("unity/unity-classes.jar")

// The AAR is larger than GitHub allows for one file, so git stores it in pieces (unity/parts/*.partNN, each
// < 50 MB, plus a .sha256). The pieces are joined here into unity/unityLibrary-release.aar (not in git) when
// it is missing or older than the pieces. Use tools/split-unity-library.sh to replace the library.
run {
    val parts = file("unity/parts").listFiles { f -> f.name.startsWith("unityLibrary-release.aar.part") }
        ?.sortedBy { it.name }.orEmpty()
    val sumFile = file("unity/parts/unityLibrary-release.aar.sha256")
    if (parts.isNotEmpty()) {
        val expected = if (sumFile.exists()) sumFile.readText().trim().substringBefore(" ") else null
        fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { input ->
                val buf = ByteArray(1 shl 20)
                while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
            }
            return md.digest().joinToString("") { b -> "%02x".format(b) }
        }
        val upToDate = unityAar.exists() && (expected == null || sha256(unityAar) == expected)
        if (!upToDate) {
            unityAar.outputStream().use { out -> parts.forEach { p -> p.inputStream().use { it.copyTo(out) } } }
            if (expected != null && sha256(unityAar) != expected) {
                unityAar.delete()
                throw GradleException("Unity library pieces in composeApp/unity/parts don't match the .sha256 file")
            }
            logger.lifecycle("FunPixelNest: joined ${parts.size} pieces into composeApp/unity/unityLibrary-release.aar")
        }
    }
}
val hasUnityLibrary = unityAar.exists() && unityClassesJar.exists()
if (hasUnityLibrary) logger.lifecycle("FunPixelNest: native Unity games ON (composeApp/unity/)")

val generateBackendConfig by tasks.registering {
    val values = backendConfigValues
    val outDir = layout.buildDirectory.dir("generated/backendConfig/kotlin")
    inputs.properties(values)
    outputs.dir(outDir)
    doLast {
        fun literal(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$") + "\""
        val body = values.entries.joinToString("\n") { (key, value) -> "    const val $key: String = ${literal(value)}" }
        val file = outDir.get().file("com/funpixelnest/mgp/config/BackendConfig.kt").asFile
        file.parentFile.mkdirs()
        file.writeText(
            "package com.funpixelnest.mgp.config\n\n" +
                "/** Generated by Gradle from env vars / local.properties. Do not edit. */\n" +
                "object BackendConfig {\n$body\n}\n",
        )
    }
}

kotlin {
    // ---------- Android ----------
    androidTarget {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_11)
        }
    }

    // ---------- iOS ----------
    // Produces ComposeApp.framework, embedded by the Xcode project in /iosApp.
    listOf(
        iosArm64(),
        iosSimulatorArm64(),
    ).forEach { iosTarget ->
        iosTarget.binaries.framework {
            baseName = "ComposeApp"
            isStatic = true
        }
    }

    // ---------- Web (Kotlin/Wasm) ----------
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        outputModuleName.set("composeApp")
        browser {
            commonWebpackConfig {
                outputFileName = "composeApp.js"
            }
        }
        binaries.executable()
    }

    sourceSets {
        commonMain {
            kotlin.srcDir(generateBackendConfig)
        }
        if (hasUnityLibrary) {
            androidMain {
                kotlin.srcDir("src/androidUnity/kotlin")
            }
        }
        commonMain.dependencies {
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
            implementation(compose.components.resources)
            // Rounded/outlined icon sets for the bottom bar (unused icons are stripped from builds).
            implementation(compose.materialIconsExtended)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(project.dependencies.platform(libs.supabase.bom))
            implementation(libs.supabase.auth)
            implementation(libs.supabase.postgrest)
            implementation(libs.supabase.realtime)
            implementation(libs.supabase.functions)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
        androidMain.dependencies {
            implementation(libs.androidx.activity.compose)
            // Play services (AdMob, Billing, Firebase) still pull androidx.fragment 1.1.0, which Google Play
            // reports as outdated; use the current release instead.
            implementation("androidx.fragment:fragment:1.9.1")
            implementation(libs.kotlinx.coroutines.android)
            implementation(libs.ktor.client.okhttp)
            implementation(project.dependencies.platform(libs.firebase.bom))
            implementation(libs.firebase.messaging)
            implementation(libs.firebase.analytics)
            implementation(libs.firebase.crashlytics)
            implementation(libs.firebase.config)
            implementation(libs.play.billing)
            implementation(libs.play.services.ads)
            implementation(libs.admob.mediation.liftoff)
            implementation(libs.admob.mediation.unity)
            implementation(libs.admob.mediation.mintegral)
        }
        iosMain.dependencies {
            implementation(libs.ktor.client.darwin)
        }
        wasmJsMain.dependencies {
            implementation(libs.ktor.client.js)
        }
    }
}

compose.resources {
    // Generated accessors: com.funpixelnest.mgp.resources.Res.drawable.<file name>
    packageOfResClass = "com.funpixelnest.mgp.resources"
    publicResClass = false
    generateResClass = always
}

android {
    namespace = "com.funpixelnest.mgp"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.funpixelnest.mgp"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = 11
        versionName = "1.0.2"
        manifestPlaceholders["admobAppId"] = admob("ADMOB_APP_ID", "ca-app-pub-3940256099942544~3347511713")
        // Standard Firebase resources (only when Firebase is configured): Crashlytics uploads R8 mapping files for
        // this app id, and Firebase starts with the app.
        if (firebaseConfigured && !hasGoogleServicesJson) {
            resValue("string", "google_app_id", configValue("FIREBASE_ANDROID_APP_ID"))
            resValue("string", "google_api_key", configValue("FIREBASE_API_KEY"))
            resValue("string", "project_id", configValue("FIREBASE_PROJECT_ID"))
            if (configValue("FIREBASE_SENDER_ID").isNotBlank()) resValue("string", "gcm_defaultSenderId", configValue("FIREBASE_SENDER_ID"))
        }
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // Unity loads its native libraries from disk.
        if (hasUnityLibrary) jniLibs.useLegacyPackaging = true
    }
    // Unity reads these asset types uncompressed.
    if (hasUnityLibrary) {
        androidResources {
            noCompress += listOf(".unity3d", ".ress", ".resource", ".obb", ".bundle", ".unityexp")
        }
    }
    buildFeatures { resValues = true }
    buildTypes {
        getByName("release") {
            // Smaller app: R8 removes unused code and resources (rules in proguard-rules.pro).
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Test APKs are signed with the debug key. The Play Store bundle (-PforPlayBundle) is left unsigned and
            // signed on the owner's computer with the upload key (its password never leaves that computer).
            signingConfig = if (forPlayBundle) null else signingConfigs.getByName("debug")
            // Readable Crashlytics stack traces need the R8 mapping file, uploaded only when Firebase is configured.
            configure<CrashlyticsExtension> { mappingFileUploadEnabled = firebaseConfigured }
        }
    }
    // One APK per phone CPU type (a phone only downloads the Unity engine it can run) plus one universal APK.
    // Play Store uploads use an app bundle (bundleRelease), which Google Play splits the same way.
    splits {
        abi {
            // Off for the Play bundle: Google Play makes the per-CPU downloads itself.
            isEnable = !forPlayBundle
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    testOptions {
        // JVM unit tests: Android logging calls (used by libraries) return defaults instead of failing.
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    if (hasUnityLibrary) {
        // The AAR already carries unity-classes.jar (libs/) for the app; the separate copy is for compiling only.
        add("implementation", files(unityAar))
        add("compileOnly", files(unityClassesJar))
    }
}
