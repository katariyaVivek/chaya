import java.net.URI
import java.security.MessageDigest
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.chaquopy)
}

// Buildscript classpath import: Gradle Kotlin DSL scripts do not resolve
// fully-qualified java.util references without it.
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The Python packages the engine is made of, pinned. Chaquopy installs them into the app (below), and the
// app is told these versions (BuildConfig.ENGINE_PACKAGES), so it fetches only newer ones from PyPI
// (EngineUpdater). They are pure Python, so no Android-specific builds are involved. yt-dlp and yt-dlp-ejs go
// together: yt-dlp checks its challenge-solver scripts against the yt-dlp-ejs release it shipped with.
// gallery-dl finds the pictures in Instagram and X posts and Pinterest pins, which yt-dlp does not see (chaya_engine/posts.py).
// engine.yml reads the quoted pins from this list.
val enginePythonVersion = "3.13"

val enginePackages = listOf(
    "yt-dlp==2026.12.12",
    "yt-dlp-ejs==0.9.0",
    "gallery-dl==1.32.23",
)

// The processor types (ABIs) named by -Pchaya.abis (comma-separated), or null for every one the app supports.
val chayaAbis: Set<String>? = providers.gradleProperty("chaya.abis").orNull
    ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()

android {
    namespace = "com.chaya.app"
    // quickjs-kt (the YouTube solver's JavaScript engine) only allows apps compiled against API 36. This is the
    // API the code is compiled against; targetSdk, which changes how the app behaves on a phone, stays at 35.
    compileSdk = 36

    defaultConfig {
        applicationId = "com.chaya.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 4
        versionName = "0.6.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "ENGINE_PACKAGES", "\"${enginePackages.joinToString(",")}\"")
        buildConfigField("String", "ENGINE_PYTHON_VERSION", "\"$enginePythonVersion\"")

        // The Python runtime, ONNX Runtime and whisper.cpp each ship a native build per ABI. Phones are arm64;
        // x86_64 is for emulators (and the CI walkthrough) and Intel Chromebooks. 32-bit ABIs are left out.
        // Each ABI is about 43 MB, so a release is built once per ABI (-Pchaya.abis=arm64-v8a, build.yml) and a
        // phone downloads only its own; without the property, as in development and tests, an APK carries both.
        // ABI splits cannot do this: they split lib/ but not Chaquopy's per-ABI assets.
        ndk {
            // Written out here, so Lint sees that x86_64 (ChromeOS) is supported; chaya.abis only picks among them.
            abiFilters += listOf("arm64-v8a", "x86_64").filter { chayaAbis == null || it in chayaAbis }
            val unknown = chayaAbis.orEmpty() - abiFilters
            if (chayaAbis?.isEmpty() == true || unknown.isNotEmpty()) {
                throw GradleException("chaya.abis must name some of arm64-v8a and x86_64, not ${unknown.ifEmpty { chayaAbis }}")
            }
        }

        // whisper.cpp for "Make subtitles", built for the phone's processor (src/main/cpp)
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_static", "-DCMAKE_BUILD_TYPE=Release")
                cFlags += listOf("-O3")
                cppFlags += listOf("-O3")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // sherpa-onnx's native library and ONNX Runtime, for Make subtitles with Parakeet (fetchSherpaOnnx, below)
    sourceSets {
        getByName("main") {
            jniLibs.srcDir(layout.buildDirectory.dir("sherpa-onnx/jniLibs"))
            // What search plugins run in (fetchPyodide, below)
            assets.srcDir(layout.buildDirectory.dir("pyodide/assets"))
        }
    }

    // The JFK sample whisper.cpp's on-device test listens to: Chaya for Windows' own test fixture, one copy for both.
    sourceSets {
        getByName("androidTest") {
            assets.srcDir("../desktop/core/tests/fixtures")
        }
        // What the unit tests and the on-device tests both use
        listOf("test", "androidTest").forEach { getByName(it).kotlin.srcDir("src/sharedTest/java") }
    }

    // Release signing (Phase 5.1): credentials never live in the repo.
    // Local: copy keystore.properties.example to keystore.properties
    // (gitignored) and fill in your key. CI: KEYSTORE_* secrets, see build.yml.
    // True when either source provides a keystore path (checked at
    // configuration time; assembleRelease falls back to debug signing).
    fun hasReleaseKey(): Boolean {
        val propsFile = rootProject.file("keystore.properties")
        if (propsFile.exists()) {
            val props = Properties()
            propsFile.inputStream().use { props.load(it) }
            if (!props.getProperty("storeFile").isNullOrBlank()) return true
        }
        return !System.getenv("KEYSTORE_PATH").isNullOrBlank()
    }
    signingConfigs {
        create("release") {
            val props = Properties()
            val propsFile = rootProject.file("keystore.properties")
            if (propsFile.exists()) propsFile.inputStream().use { props.load(it) }
            storeFile = (props.getProperty("storeFile") ?: System.getenv("KEYSTORE_PATH"))
                ?.let { file(it) }
            storePassword = props.getProperty("storePassword") ?: System.getenv("KEYSTORE_PASSWORD")
            keyAlias = props.getProperty("keyAlias") ?: System.getenv("KEY_ALIAS")
            keyPassword = props.getProperty("keyPassword") ?: System.getenv("KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Unsigned until credentials exist (local keystore.properties or
            // CI secrets); assembleRelease still works for verification.
            signingConfig = signingConfigs.findByName(
                if (hasReleaseKey()) "release" else "debug"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        // Generates com.chaya.app.BuildConfig (DEBUG/ VERSION_NAME) used by
        // diagnostics gating (StrictMode) and crash-report app-version field.
        buildConfig = true
    }

    // Android Lint (`gradle lintDebug`, run by CI): any finding fails it, warnings included, except those
    // listed in lint-baseline.xml, which were there when Lint started running. Fixing one of those means
    // taking it out of the baseline too, so the list only shrinks.
    lint {
        baseline = file("lint-baseline.xml")
        warningsAsErrors = true
        abortOnError = true
        // Whether a newer library, plugin or SDK exists depends on the day, not on the code: these would fail
        // every pull request the day something is released. Upgrading is its own deliberate change (CLAUDE.md).
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi")
    }
}

// Kotlin 2.2 and later reject the old android { kotlinOptions { } } block.
kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        // A warning fails the build, the app's code and its tests alike, as clippy's -D warnings does for Chaya
        // for Windows: a deprecation or a needless !! is fixed when it appears, not left to pile up.
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    // Core
    implementation(libs.androidx.core.ktx)
    // Document-start scripts in every frame, for media in players embedded from another server.
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)

    // Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.navigation.compose)

    // Room
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // OkHttp
    implementation(libs.okhttp)

    // Coil: poster/page thumbnails in the media sheet. Its own OkHttp client
    // carries no WebView cookies, so thumbnails load anonymously.
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    // QuickJS: runs yt-dlp's YouTube challenge solver inside the app (no separate JS runtime to ship).
    implementation(libs.quickjs.kt)

    // libtorrent: downloads torrents. Each native library is an artifact of its own.
    implementation(libs.libtorrent4j)
    implementation(libs.libtorrent4j.android.arm64)
    implementation(libs.libtorrent4j.android.x8664)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    // Media3 (HLS / DASH streaming downloads + in-app playback)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.exoplayer.dash)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.session)
    // Saves a finished stream download, which lives in Media3's cache, as an MP4 file (StreamExporter).
    implementation(libs.androidx.media3.transformer)
    // A clip's subtitles drawn on as it is saved (OverlayEffect), and its picture made smaller to fit a size
    implementation(libs.androidx.media3.effect)
    // Its MP4 writer (InAppMuxer's Muxer type), which Transformer keeps to itself; also builds the HLS stream the
    // on-device export test downloads.
    implementation(libs.androidx.media3.muxer)

    // LeakCanary runs only in debug builds; release APKs are unaffected.
    debugImplementation(libs.leakcanary)

    // Unit tests (JVM, no device/emulator needed — Robolectric hosts Compose)
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
    testImplementation(libs.robolectric)
    testImplementation(libs.mockwebserver)
    // The same torrent library for the computer the tests run on, so two of them can share a file there.
    testRuntimeOnly(libs.libtorrent4j.linux)
    testImplementation(libs.androidx.room.testing)
    // Compose test APIs resolve via the BOM; ui-test-manifest supplies the
    // required test activity for createComposeRule under Robolectric.
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    // On-device tests (androidTest): what a plain JVM cannot run — Python and yt-dlp inside the app, the
    // QuickJS engine and the real MediaMuxer join. They run in a cloud emulator; see device-tests.yml.
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.mockwebserver)

    // Compose UI tests (androidTest, emulator/CI only)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

// Python on Android (Chaquopy) runs yt-dlp, which finds what a YouTube, Instagram, TikTok, X or
// Pinterest link points to; the packages are pinned in enginePackages at the top of this file.
chaquopy {
    defaultConfig {
        version = enginePythonVersion
        pip {
            enginePackages.forEach { install(it) }
        }
    }
}

// Robolectric needs the resource-merged classpath for ApplicationProvider-style
// context access even when tests don't inflate layouts.
android {
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}

// Pre-resolve the Robolectric instrumented SDK jars through Gradle so they live in ~/.gradle/caches
// instead of being downloaded from Maven Central at unit-test runtime. Each SDK gets its own
// non-transitive configuration so Gradle does not conflict-resolve two versions of the same artifact.
val robolectricSdkConfigs = listOf(
    "robolectricSdkApi35" to libs.robolectric.android.all.api35,
    "robolectricSdkApi28" to libs.robolectric.android.all.api28,
).map { (configName, sdkDep) ->
    configurations.create(configName) {
        isCanBeConsumed = false
        isCanBeResolved = true
        isTransitive = false
    }.also { config ->
        dependencies.add(config.name, sdkDep)
    }
}

val robolectricSdksDir = layout.buildDirectory.dir("robolectric-sdks")
val syncRobolectricSdks by tasks.registering(Sync::class) {
    description = "Syncs pinned Robolectric SDK jars from Gradle's cache for offline unit tests"
    from(robolectricSdkConfigs)
    into(robolectricSdksDir)
}

// Pre-resolve AGP's Unified Test Platform configurations into ~/.gradle/caches before booting an emulator, so
// connectedDebugAndroidTest can run --offline without hitting Maven Central (HTTP 429) during the test step.
val resolveUtpDependencies by tasks.registering {
    description = "Pre-resolves AGP Unified Test Platform configurations into Gradle's cache for offline device tests"
    doLast {
        val utpConfigs = configurations
            .filter { it.name.startsWith("_internal-unified-test-platform-") && it.isCanBeResolved }
            .sortedBy { it.name }
        check(utpConfigs.isNotEmpty()) {
            "No resolvable _internal-unified-test-platform-* configurations found"
        }
        utpConfigs.forEach { config ->
            config.resolve()
        }
        logger.lifecycle("Pre-resolved ${utpConfigs.size} UTP configurations into Gradle cache")
    }
}

// CI logs show why a unit test failed (its message and stack), not just which line it failed on.
tasks.withType<Test>().configureEach {
    dependsOn(syncRobolectricSdks)
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", robolectricSdksDir.get().asFile.absolutePath)
    systemProperty("chaya.benchmarks", providers.gradleProperty("chaya.benchmarks").orElse("false").get())
    // SharedFixtures reads the Windows core's JSON fixtures at run time: declare them so a fixture-only change
    // reruns the tests instead of coming back UP-TO-DATE or FROM-CACHE.
    inputs.dir(rootProject.file("desktop/core/tests/fixtures"))
        .withPropertyName("sharedFixtures")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // libtorrent puts its own handler of SIGSEGV in the place of Java's, which stops its threads with that signal, so
    // the tests would crash at some garbage collection. Java's libjsig keeps both. Android's runtime does so by itself.
    listOf("lib/libjsig.so", "lib/server/libjsig.so").map { File(System.getProperty("java.home"), it) }
        .firstOrNull(File::isFile)?.let { environment("LD_PRELOAD", it.path) }
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showCauses = true
        showStackTraces = true
    }
}

/** A file fetched once into Gradle's home, and only as it was when it was pinned. */
object PinnedFile {
    fun fetch(url: String, sha256: String, file: File) {
        if (file.isFile && sha256Of(file) == sha256) return
        file.parentFile.mkdirs()
        val part = File(file.path + ".part")
        URI(url).toURL().openStream().use { input -> part.outputStream().use { output -> input.copyTo(output) } }
        val got = sha256Of(part)
        if (got != sha256) {
            part.delete()
            throw GradleException("$url is not the file that was pinned (SHA-256 $got)")
        }
        part.renameTo(file)
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

// sherpa-onnx (https://github.com/k2-fsa/sherpa-onnx) runs NVIDIA's Parakeet TDT 0.6B v3 for "Make subtitles": its
// prebuilt Android libraries, from its author's own copy of the release on Hugging Face, pinned by SHA-256 and
// fetched once into Gradle's home, never committed. Only what the offline recognizer needs is packaged: its JNI
// library and ONNX Runtime, for the ABIs the app ships. Its Kotlin API is vendored in
// src/main/java/com/k2fsa/sherpa/onnx at the same release. Change the three together.
val sherpaOnnxVersion = "1.12.21"
val sherpaOnnxSha256 = "e7651c7ddee3c32b4d5f7cac97dd418d65d8d2ee5330a62cf36a5aa580c45215"
val sherpaOnnxUrl =
    "https://huggingface.co/csukuangfj/sherpa-onnx-libs/resolve/da78432ea90a1fda33002e933825e3cbf3a5ac78/" +
        "sherpa-onnx-v$sherpaOnnxVersion-android.tar.bz2"

val fetchSherpaOnnx by tasks.registering {
    description = "Fetches sherpa-onnx's Android libraries (pinned by SHA-256) for Make subtitles with Parakeet"
    val out = layout.buildDirectory.dir("sherpa-onnx/jniLibs")
    val archive = File(gradle.gradleUserHomeDir, "caches/chaya/sherpa-onnx-v$sherpaOnnxVersion-android.tar.bz2")
    inputs.property("sha256", sherpaOnnxSha256)
    outputs.dir(out)
    doLast {
        PinnedFile.fetch(sherpaOnnxUrl, sherpaOnnxSha256, archive)
        val target = out.get().asFile
        target.deleteRecursively()
        copy {
            from(tarTree(resources.bzip2(archive)))
            include("jniLibs/arm64-v8a/libsherpa-onnx-jni.so", "jniLibs/arm64-v8a/libonnxruntime.so")
            include("jniLibs/x86_64/libsherpa-onnx-jni.so", "jniLibs/x86_64/libonnxruntime.so")
            eachFile { path = path.removePrefix("jniLibs/") }
            includeEmptyDirs = false
            into(target)
        }
    }
}

// Pyodide (https://github.com/pyodide/pyodide) is Python compiled to WebAssembly: what search plugins run in
// (plugins/PluginBox.kt), so they never run in the app. Its npm package, pinned by SHA-256, fetched as above. A new version
// changes `lockFileContents` in assets/plugins/worker.js too, which says what its pyodide-lock.json says of itself.
val pyodideVersion = "314.0.8"
val pyodideSha256 = "9a52704e0ae5b07aaacb8e4fed9f1658e8024694a078695ea45ac79dee4cefcb"

val fetchPyodide by tasks.registering {
    description = "Fetches Pyodide (pinned by SHA-256), which search plugins run in"
    val out = layout.buildDirectory.dir("pyodide/assets")
    val url = "https://registry.npmjs.org/pyodide/-/pyodide-$pyodideVersion.tgz"
    val sha256 = pyodideSha256
    val archive = File(gradle.gradleUserHomeDir, "caches/chaya/pyodide-$pyodideVersion.tgz")
    inputs.property("sha256", sha256)
    outputs.dir(out)
    doLast {
        PinnedFile.fetch(url, sha256, archive)
        val target = out.get().asFile
        target.deleteRecursively()
        copy {
            from(tarTree(resources.gzip(archive)))
            listOf("pyodide.mjs", "pyodide.asm.mjs", "pyodide.asm.wasm", "python_stdlib.zip").forEach { include("package/$it") }
            eachFile { path = path.replace("package/", "plugins/pyodide/") }
            includeEmptyDirs = false
            into(target)
        }
    }
}

tasks.named("preBuild") { dependsOn(fetchSherpaOnnx, fetchPyodide) }
