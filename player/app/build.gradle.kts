import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Properties
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.serialization)
}

val packageTrial = providers.gradleProperty("auloudPackageTrial").orNull
val tabEBuild = providers.gradleProperty("auloudTabE").isPresent
val nativeAudio = when (providers.gradleProperty("auloudNativeAudio").orNull?.lowercase()) {
    null, "false" -> false
    "", "true" -> true
    else -> error("auloudNativeAudio expects true, false or a bare flag")
}
val isolatedTests = providers.gradleProperty("auloudIsolatedTests").isPresent
val readerBenchmark = providers.gradleProperty("auloudReaderBenchmark").isPresent
val speechBenchmark = providers.gradleProperty("auloudSpeechBenchmark").isPresent
val tierBenchmark = providers.gradleProperty("auloudTierBenchmark").isPresent
val streamBenchmark = providers.gradleProperty("auloudStreamBenchmark").isPresent
val voiceBenchmark = providers.gradleProperty("auloudVoiceBenchmark").isPresent
val performanceBenchmark = providers.gradleProperty("auloudPerformanceBenchmark").isPresent
val pdfReleaseTrial = providers.gradleProperty("auloudPdfReleaseTrial").isPresent
val searchBenchmark = providers.gradleProperty("auloudSearchBenchmark").isPresent
val audioBenchmark = providers.gradleProperty("auloudAudioBenchmark").isPresent
val endurance = providers.gradleProperty("auloudEndurance").isPresent
val hostAudio = providers.gradleProperty("auloudHostAudio").orNull
val pdfiumBenchmark = providers.gradleProperty("auloudPdfiumBenchmark").isPresent
val ingestJniAbis = if (tabEBuild) listOf("armeabi-v7a") else listOf("armeabi-v7a", "arm64-v8a")
val ingestJni = providers.gradleProperty("auloudIngestJni").orNull?.let { raw ->
    require(
        performanceBenchmark && packageTrial == null && !nativeAudio && !isolatedTests &&
            !readerBenchmark && !speechBenchmark && !tierBenchmark && !streamBenchmark &&
            !voiceBenchmark && !searchBenchmark && !audioBenchmark && !endurance &&
            hostAudio == null && !pdfiumBenchmark
    ) {
        "auloudIngestJni requires -PauloudPerformanceBenchmark and cannot be combined with conflicting flags"
    }
    require(raw.isNotBlank()) { "auloudIngestJni requires an absolute jniLibs directory path" }
    val dir = File(raw)
    require(dir.isAbsolute && dir.isDirectory) {
        "auloudIngestJni must point to an existing absolute directory: $raw"
    }
    for (abi in ingestJniAbis) {
        require(dir.resolve("$abi/libauloud_p10_seg.so").isFile) {
            "auloudIngestJni missing $abi/libauloud_p10_seg.so under $dir"
        }
    }
    dir
}
val pdfGoldenSource = if (pdfiumBenchmark) {
    require(
        performanceBenchmark && packageTrial == null && !nativeAudio && !isolatedTests &&
            !readerBenchmark && !speechBenchmark && !tierBenchmark && !streamBenchmark &&
            !voiceBenchmark && !searchBenchmark && !audioBenchmark && !endurance &&
            hostAudio == null && ingestJni == null
    ) {
        "auloudPdfiumBenchmark requires -PauloudPerformanceBenchmark and cannot be combined with conflicting flags"
    }
    rootProject.file("../spec/fixtures/pdf-golden/source/book.pdf").also { file ->
        require(file.isFile) {
            "auloudPdfiumBenchmark missing golden PDF fixture: $file"
        }
    }
} else {
    null
}
val audioDir = layout.buildDirectory.dir("generated/audio/" + if (tabEBuild) "tabE" else "arm")
val ingestJniDir = layout.buildDirectory.dir("generated/ingestJni/" + if (tabEBuild) "tabE" else "arm")
val pdfiumAssetsDir = layout.buildDirectory.dir("generated/pdfiumAssets")

android {
    namespace = "app.auloud.player"
    compileSdk = 36
    if (pdfReleaseTrial) {
        require(performanceBenchmark && !readerBenchmark && packageTrial == null && !speechBenchmark &&
            !tierBenchmark && !streamBenchmark && !voiceBenchmark && !pdfiumBenchmark &&
            !searchBenchmark && !audioBenchmark && !isolatedTests && !endurance) {
            "PDF release trials require the isolated performance app only"
        }
        testBuildType = "release"
    }

    defaultConfig {
        applicationId = "app.auloud.player"
        if (packageTrial != null) applicationIdSuffix = ".packbench"
        else if (readerBenchmark) applicationIdSuffix = ".readerbench"
        else if (speechBenchmark) applicationIdSuffix = ".speechbench"
        else if (tierBenchmark) applicationIdSuffix = ".tierbench"
        else if (streamBenchmark) applicationIdSuffix = ".streambench"
        else if (voiceBenchmark) applicationIdSuffix = ".voicesbench"
        else if (performanceBenchmark) applicationIdSuffix = ".performance"
        else if (searchBenchmark) applicationIdSuffix = ".phase4"
        else if (isolatedTests) applicationIdSuffix = ".phase3"
        buildConfigField("String", "SPEECH_ENGINE_VERSION", "\"${libs.versions.sherpa.onnx.get()}\"")
        buildConfigField("boolean", "NATIVE_AUDIO", nativeAudio.toString())
        minSdk = 24
        targetSdk = 36
        versionCode = 12
        versionName = "2.3.0"

        testInstrumentationRunner = if (packageTrial == "probe") {
            "app.auloud.player.FootprintProbe"
        } else {
            "androidx.test.runner.AndroidJUnitRunner"
        }

        // VC2 (D-129): ARM-only native packaging. The sherpa-onnx AAR
        // ships four ABIs; x86/x86_64 are emulator-only and cost about
        // 73 MB raw. The Tab E needs armeabi-v7a. Standard APKs also
        // include arm64-v8a for modern devices (D-129).
        ndk {
            if (packageTrial != "arm64") abiFilters += "armeabi-v7a"
            if (!tabEBuild && packageTrial != "arm32") abiFilters += "arm64-v8a"
        }
    }

    // PDFBox uses neither Picnic nor SIKE. Keep the provider and all other resources.
    if (packageTrial == null || packageTrial == "tables") {
        val pqc = "org/bouncycastle/pqc/crypto"
        packaging.resources.excludes += "$pqc/picnic/lowmc.properties"
        for (table in listOf("p434", "p503", "p610", "p751")) {
            packaging.resources.excludes += "$pqc/sike/$table.properties"
        }
    }

    if (packageTrial != null) {
        require(!tabEBuild && !nativeAudio && !isolatedTests && !readerBenchmark && !speechBenchmark &&
            !tierBenchmark && !streamBenchmark && !voiceBenchmark && !performanceBenchmark &&
            !searchBenchmark && !audioBenchmark)
        sourceSets.getByName("androidTest").apply {
            java.srcDir("src/packageDevice/java")
            assets.srcDir("src/packageDevice/assets")
        }
        when (packageTrial) {
            "base", "arm32", "arm64", "tables", "probe" -> Unit
            "compressed" -> packaging.jniLibs.useLegacyPackaging = true
            else -> error("Unknown auloudPackageTrial: $packageTrial")
        }
    }

    // USER: release signing (CP8). Generate your key ONCE (see
    // docs/ReleaseSigning.md), keep the .keystore file OUTSIDE the repo with
    // a backup, and point these four keys at it in player/local.properties
    // (gitignored, never commit). Without them the release build falls back
    // to debug signing with a loud warning, so CI/JVM tests never break.
    val localProps = Properties().apply {
        val f = rootProject.file("local.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    fun releaseKey(name: String): String? =
        localProps.getProperty(name)?.takeIf { it.isNotBlank() }
    val keystorePath = releaseKey("auloud.keystore.path")
    val keystoreStorePassword = releaseKey("auloud.keystore.storePassword")
    val keystoreKeyAlias = releaseKey("auloud.keystore.keyAlias")
    val keystoreKeyPassword =
        releaseKey("auloud.keystore.keyPassword") ?: keystoreStorePassword
    val hasReleaseKey = !keystorePath.isNullOrBlank() &&
        !keystoreStorePassword.isNullOrBlank() &&
        !keystoreKeyAlias.isNullOrBlank() &&
        rootProject.file(keystorePath).exists()
    if (!hasReleaseKey) {
        println(
            "WARNING: [Auloud] no release keystore configured " +
                "(auloud.keystore.* in local.properties) — " +
                "signing the release APK with the debug key instead."
        )
    }
    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = rootProject.file(keystorePath!!)
                storePassword = keystoreStorePassword
                keyAlias = keystoreKeyAlias
                keyPassword = keystoreKeyPassword
            }
        }
    }

    sourceSets.getByName("test").java.srcDir("src/searchBenchmark/java")
    if (performanceBenchmark) {
        require(!searchBenchmark && !audioBenchmark && !isolatedTests)
        sourceSets.getByName("androidTest").java.srcDir("src/performanceDevice/java")
    }
    if (pdfiumBenchmark) {
        sourceSets.getByName("androidTest").apply {
            java.srcDir("src/pdfiumDevice/java")
            assets.srcDir("src/packageDevice/assets")
            assets.srcDir(pdfiumAssetsDir)
        }
    }
    if (searchBenchmark) {
        require(!audioBenchmark && !isolatedTests)
        sourceSets.getByName("androidTest").java.srcDirs("src/searchBenchmark/java", "src/searchDevice/java")
    }

    buildTypes {
        if (endurance) {
            require(streamBenchmark && tabEBuild && nativeAudio)
            getByName("debug").isDebuggable = false
        }
        if (readerBenchmark || searchBenchmark || performanceBenchmark) getByName("debug").isDebuggable = false
        if (audioBenchmark) {
            require(isolatedTests && nativeAudio)
            getByName("debug").isDebuggable = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (pdfReleaseTrial) {
                proguardFiles("pdf-trial.pro")
                testProguardFiles("pdf-trial-test.pro")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = if (hasReleaseKey && !pdfReleaseTrial) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            if (tabEBuild) {
                signingConfig?.enableV1Signing = true
                signingConfig?.enableV2Signing = true
            }
        }
    }
    // VC1 (D-126 option A): two licensed flavors on one dimension. `core`
    // is the main Apache-2.0 release and ships no
    // sherpa-onnx/onnxruntime/espeak code; `full` adds the bundled Piper
    // tier (sherpa-onnx with static espeak-ng) and is distributed under
    // GPL-3.0 (see player/LICENSE.full plus the in-APK assets). Both
    // flavors keep the same applicationId and version, so either one
    // upgrades a v1 install in place. minSdk 24, no new permission, no
    // new dependency on either flavor.
    flavorDimensions += "license"
    productFlavors {
        create("core") {
            dimension = "license"
        }
        create("full") {
            dimension = "license"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Slice 9 IN4 (D-079, D-085): jsoup needs core library desugaring
        // with the NIO spec on Android (see https://jsoup.org/download).
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        buildConfig = true
        compose = true
    }
    if (readerBenchmark) {
        require(!speechBenchmark && !tierBenchmark && !streamBenchmark && !voiceBenchmark &&
            !performanceBenchmark && !searchBenchmark && !audioBenchmark && !isolatedTests)
        sourceSets.getByName("debug").apply {
            java.srcDir("src/readerHost/java")
            manifest.srcFile("src/readerHost/AndroidManifest.xml")
        }
        sourceSets.getByName("androidTest").java.srcDir("src/readerDevice/java")
    }
    if (speechBenchmark) {
        require(!tierBenchmark && !streamBenchmark && !voiceBenchmark && !performanceBenchmark && !searchBenchmark && !audioBenchmark && !isolatedTests)
        sourceSets.getByName("androidTestFull").java.srcDir("src/speechDevice/java")
    }
    if (tierBenchmark) {
        require(!streamBenchmark && !voiceBenchmark && !performanceBenchmark && !searchBenchmark && !audioBenchmark && !isolatedTests)
        sourceSets.getByName("debug").apply {
            java.srcDir("src/tierHost/java")
            manifest.srcFile("src/tierHost/AndroidManifest.xml")
        }
        sourceSets.getByName("androidTest").java.srcDir("src/tierDevice/java")
    }
    if (streamBenchmark) {
        require(!voiceBenchmark && !performanceBenchmark && !searchBenchmark && !audioBenchmark && !isolatedTests)
        sourceSets.getByName("androidTestFull").java.srcDir("src/streamDevice/java")
    }
    if (voiceBenchmark) {
        require(!performanceBenchmark && !searchBenchmark && !audioBenchmark && !isolatedTests)
        sourceSets.getByName("androidTestFull").java.srcDir("src/voiceDevice/java")
    }
    if (nativeAudio) sourceSets["main"].jniLibs.srcDir(audioDir)
    if (ingestJni != null) sourceSets.getByName("debug").jniLibs.srcDir(ingestJniDir)
    if (audioBenchmark) {
        sourceSets["androidTest"].java.srcDirs("src/audioBenchmark/java", "build/generated/phase1")
    }
}

if (audioBenchmark) {
    val baseline = providers.exec {
        commandLine("git", "show", "8d78be0:player/app/src/main/java/app/auloud/player/render/ChapterAssembler.kt")
    }.standardOutput.asText
    val generateBaseline by tasks.registering {
        val output = layout.buildDirectory.file("generated/phase1/PhaseOneAssembler.kt")
        inputs.property("source", baseline)
        outputs.file(output)
        doLast {
            val original = baseline.get()
            val body = original.substring(original.indexOf("object ChapterAssembler {"))
            output.get().asFile.apply {
                parentFile.mkdirs()
                writeText(original.substringBefore("/**") +
                    body.replaceFirst("object ChapterAssembler", "object PhaseOneAssembler"))
            }
        }
    }
    tasks.named("preBuild").configure { dependsOn(generateBaseline) }
}

if (nativeAudio) {
    val buildAudio by tasks.registering(Exec::class) {
        val script = rootProject.file("tools/build_audio.py")
        val rust = rootProject.file("../scribe-rs")
        inputs.files(script, file("src/main/cpp/sentence.c"), rust.resolve("Cargo.lock"),
            rust.resolve("rust-toolchain.toml"), rust.resolve("player-audio"))
        outputs.dir(audioDir)
        commandLine("uv", "run", "--no-project", "--python", "3.13", "python",
            script, "--out", audioDir.get().asFile)
        if (tabEBuild) args("--tab-e")
    }
    tasks.named("preBuild").configure { dependsOn(buildAudio) }
}

if (ingestJni != null) {
    val stageIngestJni by tasks.registering(Sync::class) {
        from(ingestJni) {
            for (abi in ingestJniAbis) include("$abi/libauloud_p10_seg.so")
        }
        includeEmptyDirs = false
        into(ingestJniDir)
    }
    tasks.matching {
        it.name in setOf(
            "preCoreDebugBuild",
            "preFullDebugBuild",
            "mergeCoreDebugJniLibFolders",
            "mergeFullDebugJniLibFolders"
        )
    }.configureEach { dependsOn(stageIngestJni) }
}

if (pdfGoldenSource != null) {
    val stagePdfiumAssets by tasks.registering(Sync::class) {
        from(pdfGoldenSource) {
            into("p10")
            rename("^book\\.pdf$", "pdf-golden.pdf")
        }
        includeEmptyDirs = false
        into(pdfiumAssetsDir)
    }
    tasks.matching {
        it.name in setOf(
            "preCoreDebugAndroidTestBuild",
            "preFullDebugAndroidTestBuild",
            "generateCoreDebugAndroidTestAssets",
            "generateFullDebugAndroidTestAssets",
            "mergeCoreDebugAndroidTestAssets",
            "mergeFullDebugAndroidTestAssets"
        )
    }.configureEach { dependsOn(stagePdfiumAssets) }
}

hostAudio?.let { directory ->
    tasks.withType<Test>().configureEach {
        systemProperty("auloud.testNativeAudio", "true")
        systemProperty("java.library.path", directory)
        inputs.file(file("$directory/auloud_audio.dll"))
    }
}

// IN1: export the Room schema so migrations have history to diff against.
// Schemas land in player/app/schemas/<db>/<version>.json and are committed.
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons.core)
    implementation(libs.activity.compose)
    implementation(libs.navigation.compose)

    // Slice 1 playback + storage stack (WP1 pins, WP6/WP3 use them later).
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.coil.compose)
    implementation(libs.coroutines.android)
    // Slice 9 IN4: jsoup HTML walker for on-device EPUB ingestion (D-079).
    implementation(libs.jsoup)
    // Slice 20 TR1 (user-approved dependency): NanoHTTPD core for the
    // Wi-Fi bundle receiver (BSD-3-Clause, Java 6+ bytecode so minSdk 24
    // is above the baseline; Maven Central latest 2.3.1 checked
    // 2026-10-14). Ships in both flavors (core stays Apache-2.0: BSD is
    // allow-listed); licenseScan's sherpa/onnx/espeak markers are
    // unaffected.
    implementation(libs.nanohttpd)
    // PDF1 (user-approved dependency 2026-10-16): PdfBox-Android for
    // on-device PDF text extraction (Apache-2.0, API 19+ per its readme
    // so minSdk 24 is above the baseline; Maven Central 2.0.27.0 checked
    // 2026-10-16). Text extraction only (no JPX module). Ships in both
    // flavors (core stays Apache-2.0).
    implementation(libs.pdfbox.android)
    // Build-time only: desugared Java 8 + NIO classes for the jsoup pin
    // (D-085). Never referenced from source; AGP bundles what is needed.
    coreLibraryDesugaring(libs.desugar.nio)
    // PW7b (Slice 7 S7B approval covers this artifact): sherpa-onnx JitPack
    // AAR for the Piper tier (minSdk 21, Apache-2.0 POM). Native libs
    // statically link espeak-ng (D-126: option A - full ships GPL-3.0).
    // VC1: full-flavor only, so `core` builds with zero sherpa files.
    // Pin: com.github.k2-fsa.sherpa-onnx:sherpa-onnx:1.13.8 via JitPack.
    // String form (not the type-safe accessor) so the script compiles
    // without a prior sync generating the flavor configuration.
    "fullImplementation"(libs.sherpa.onnx)
    "fullImplementation"("org.apache.commons:commons-compress:1.28.0")
    if (pdfiumBenchmark) {
        // Goal #75 P10: approved benchmark dependency isolated to the debug host
        // APK under -PauloudPdfiumBenchmark; never ships in standard or release.
        debugImplementation("io.legere:pdfiumandroid:1.0.20")
    }
    ksp(libs.room.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.turbine)
    testImplementation(libs.mockk)
    // VC5: virtual time for the reader debounce tests (test-only).
    testImplementation(libs.coroutines.test)
    androidTestImplementation(libs.test.runner)
    androidTestImplementation(libs.test.junit.ext)
}

// VC1 (D-126 option A): license scan over the built core/full archives.
// Run: .\gradlew.bat --no-daemon :app:assembleCoreDebug :app:assembleFullDebug :app:licenseScan
// (from player/; release archives under outputs/bundle are scanned too when present).
// Core must carry no sherpa/onnxruntime/espeak files or library markers;
// full must carry the sherpa files plus its notices (GPL text, source
// offer, NOTICE assets). App-level prose mentions (own class names, help
// text, Scribe-side license rows) are not library code: entry names and
// the com/k2fsa + onnxruntime dex markers below are what prove the native
// libs ship. espeak-ng-data is not a dex marker: core's own pack-folder
// constants (tts/KittenPack.kt, tts/ModelPacks.kt) carry that string.
// Uses only the JDK zip API (no dependency).
tasks.register("licenseScan") {
    // Wait for requested builds, while still allowing scans of existing archives.
    mustRunAfter(
        "assembleCoreDebug", "assembleFullDebug", "assembleCoreRelease", "assembleFullRelease",
        "bundleCoreDebug", "bundleFullDebug", "bundleCoreRelease", "bundleFullRelease",
    )
    group = "verification"
    description = "VC1: fail when core ships sherpa/onnxruntime/espeak files or markers, or full lacks its notices."
    doLast {
        val outputs = layout.buildDirectory.dir("outputs").get().asFile
        val fileMarkers = listOf("sherpa", "onnx", "espeak")
        val dexMarkers = listOf("com/k2fsa", "onnxruntime")
        val fullAssets = listOf("assets/gpl-3.0.txt", "assets/SOURCE_OFFER.txt", "assets/NOTICE.txt")
        fun archives(flavor: String): List<File> {
            val roots = listOf(outputs.resolve("apk/$flavor"), outputs.resolve("bundle/$flavor"))
            return roots.filter { it.isDirectory }.flatMap { root ->
                root.walkTopDown().filter { it.isFile && (it.extension == "apk" || it.extension == "aab") }.toList()
            }
        }
        fun entriesOf(archive: File): Pair<List<String>, ByteArray> {
            val names = mutableListOf<String>()
            val dex = ByteArrayOutputStream()
            ZipFile(archive).use { zip ->
                val enumeration = zip.entries()
                while (enumeration.hasMoreElements()) {
                    val e = enumeration.nextElement()
                    names.add(e.name)
                    if (!e.isDirectory && e.name.endsWith(".dex")) {
                        zip.getInputStream(e).use { it.copyTo(dex) }
                    }
                }
            }
            return names to dex.toByteArray()
        }
        // Latin-1 keeps every byte readable for marker search (no decode fail).
        fun ByteArray.asSearchable(): String = String(this, Charsets.ISO_8859_1)
        val requestedFlavor = providers.gradleProperty("auditFlavor").orNull
        val flavors = when (requestedFlavor) {
            null -> listOf("core", "full")
            "core", "full" -> listOf(requestedFlavor)
            else -> throw GradleException("licenseScan: auditFlavor must be 'core' or 'full', got '$requestedFlavor'")
        }
        var failures = 0
        for (flavor in flavors) {
            val found = archives(flavor)
            if (found.isEmpty()) {
                logger.error(
                    "licenseScan: no .apk/.aab for flavor '$flavor' under ${outputs.path}. " +
                        "Build first: :app:assembleCoreRelease :app:assembleFullRelease (or the Debug pair)"
                )
                failures++
                continue
            }
            for (archive in found) {
                val (names, dexBytes) = entriesOf(archive)
                val dexText = dexBytes.asSearchable()
                if (flavor == "core") {
                    val badEntries = names.filter { n -> fileMarkers.any { n.contains(it, ignoreCase = true) } }
                    val badDex = dexMarkers.filter { dexText.contains(it) }
                    val fullNotice = names.filter { it.startsWith("assets/") &&
                        (it.endsWith("gpl-3.0.txt") || it.endsWith("SOURCE_OFFER.txt")) }
                    if (badEntries.isNotEmpty() || badDex.isNotEmpty() || fullNotice.isNotEmpty()) {
                        logger.error("licenseScan FAIL core ${archive.name}: entries=$badEntries dex=$badDex notices=$fullNotice")
                        failures++
                    } else {
                        logger.lifecycle("licenseScan PASS core ${archive.name} (${names.size} entries, no lib markers)")
                    }
                } else {
                    val libEntries = names.filter { n -> fileMarkers.any { n.contains(it, ignoreCase = true) } }
                    val missingAssets = fullAssets.filter { want -> names.none { it == want } }
                    if (libEntries.isEmpty() || missingAssets.isNotEmpty()) {
                        logger.error("licenseScan FAIL full ${archive.name}: libEntries=${libEntries.size} missing=$missingAssets")
                        failures++
                    } else {
                        logger.lifecycle("licenseScan PASS full ${archive.name} (${libEntries.size} lib entries, notices present)")
                    }
                }
            }
        }
        if (failures > 0) throw GradleException("licenseScan: $failures failing archive(s), see errors above")
    }
}

// VC2 (D-129) plus Slice 20 TR1: merged-manifest network guard for the
// signed flavors. TR1 inverts the old rule: the Wi-Fi bundle receiver
// needs INTERNET (LAN only, no cloud), so this task now FAILS when a
// merged release manifest LACKS it. The unit test (ReleaseManifestTest)
// only sees the manifest source; this task reads the merged release
// manifests instead. Only the core/full flavor outputs count: a
// pre-flavor release/processReleaseMainManifest can linger and
// false-fail a correct TR1 build. Run after the release assembles
// (from player/):
// .\gradlew.bat --no-daemon :app:assembleCoreRelease :app:assembleFullRelease :app:releaseManifestCheck
tasks.register("releaseManifestCheck") {
    mustRunAfter("assembleCoreRelease", "assembleFullRelease", "bundleCoreRelease", "bundleFullRelease")
    group = "verification"
    description = "VC2/TR1: fail when a merged core/full release manifest lacks INTERNET (Wi-Fi receive needs it)."
    doLast {
        val requestedFlavor = providers.gradleProperty("auditFlavor").orNull
        val wantedTokens = when (requestedFlavor) {
            null -> listOf("coreRelease", "fullRelease")
            "core", "full" -> listOf("${requestedFlavor}Release")
            else -> throw GradleException("releaseManifestCheck: auditFlavor must be 'core' or 'full', got '$requestedFlavor'")
        }
        val merged = layout.buildDirectory.dir("intermediates/merged_manifest").get().asFile
        val manifests = if (merged.isDirectory) {
            merged.walkTopDown().filter {
                it.isFile && it.name == "AndroidManifest.xml" &&
                    wantedTokens.any { token -> it.path.contains(token) }
            }.toList()
        } else {
            emptyList()
        }
        if (manifests.isEmpty()) {
            throw GradleException(
                "releaseManifestCheck: no merged core/full release manifest under ${merged.path}. " +
                    "Build first: :app:assembleCoreRelease :app:assembleFullRelease"
            )
        }
        var failures = 0
        for (manifest in manifests) {
            if (!manifest.readText().contains("android.permission.INTERNET")) {
                logger.error("releaseManifestCheck FAIL ${manifest.parentFile.name}: INTERNET missing (TR1 Wi-Fi receive)")
                failures++
            } else {
                logger.lifecycle("releaseManifestCheck PASS ${manifest.parentFile.name} (INTERNET present for TR1)")
            }
        }
        if (failures > 0) throw GradleException("releaseManifestCheck: $failures failing manifest(s)")
    }
}
