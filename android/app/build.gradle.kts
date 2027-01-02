plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Explicit local validation comparison only. Default release/validation builds
// keep the previously reviewed CPU settings. Each experimental APK carries
// its profile in the version name so a measurement cannot silently mix profiles.
val asrCpuProfile = providers.gradleProperty("openrayneo.asrCpuProfile").orNull?.let { raw ->
    val parts = raw.split(',').map { it.trim().toIntOrNull() }
    require(parts.size == 3 && parts[0] in setOf(2, 3, 4) &&
        parts[1] in setOf(1, 2, 4) && parts[2] in setOf(2, 4, 8)) {
        "openrayneo.asrCpuProfile must be Nemotron(2/3/4),SenseVoice(1/2/4),ZipformerBeam(2/4/8)"
    }
    parts.map { requireNotNull(it) }
}

// A same-source CPU baseline and explicit CPU profiles must use the local
// experiment package, never the separately signed distribution validation app.
val cpuTrialRequested = providers.gradleProperty("openrayneo.asrTrial").orNull?.let {
    require(it == "true") { "openrayneo.asrTrial accepts true only" }
    true
} ?: false
val cpuTrial = cpuTrialRequested || asrCpuProfile != null
if (cpuTrial) {
    require(System.getenv("OPENRAYNEO_QNN_LOCAL_ONLY") == "1" &&
        System.getenv("CI").isNullOrEmpty() && System.getenv("GITHUB_ACTIONS").isNullOrEmpty() &&
        System.getenv("OPENRAYNEO_SIGNING_KEYSTORE").isNullOrEmpty() &&
        System.getenv("OPENRAYNEO_FIXED_SIGNING") != "true") {
        "CPU ASR comparison is local only; CI/distribution is forbidden"
    }
}

// An official alternate Nemotron archive is materialized and metadata-checked
// by the existing speech asset script, then overlays only the validation variant.
val nemotronTrialMs = providers.gradleProperty("openrayneo.nemotronTrialMs").orNull?.also {
    require(it in setOf("80", "160", "560")) { "Unsupported Nemotron trial chunk" }
    require(System.getenv("OPENRAYNEO_QNN_LOCAL_ONLY") == "1" &&
        System.getenv("CI").isNullOrEmpty() && System.getenv("GITHUB_ACTIONS").isNullOrEmpty() &&
        System.getenv("OPENRAYNEO_SIGNING_KEYSTORE").isNullOrEmpty() &&
        System.getenv("OPENRAYNEO_FIXED_SIGNING") != "true") { "ASR model trial is local only" }
}
val nemotronTrialAssets = nemotronTrialMs?.let { ms ->
    file("../../.build/nemotron-trial/$ms").also { root ->
        require(root.resolve("bundled-speech/asr/nemotron-3.5-streaming-560ms-int8/manifest.json").isFile) {
            "Run scripts/prepare-android-bundled-speech.py prepare-trial before assembling"
        }
    }
}

// Local hardware experiment only: one rebuilt AAR replaces the stock
// AAR for the separately identified validation app. Never distribute it.
val qnnTrialAar = providers.gradleProperty("openrayneo.qnnTrialAar").orNull?.let { raw ->
    require(System.getenv("OPENRAYNEO_QNN_LOCAL_ONLY") == "1" &&
        System.getenv("CI").isNullOrEmpty() && System.getenv("GITHUB_ACTIONS").isNullOrEmpty() &&
        System.getenv("OPENRAYNEO_SIGNING_KEYSTORE").isNullOrEmpty() &&
        System.getenv("OPENRAYNEO_FIXED_SIGNING") != "true") {
        "QNN trial requires locally authorized SDK use; CI/distribution is forbidden"
    }
    require(providers.gradleProperty("openrayneo.abis").orElse("arm64-v8a").get() == "arm64-v8a")
    file(raw).canonicalFile.also { require(it.isFile && it.name == "sherpa-onnx-2.0.1-qnn-trial.aar") }
}

android {
    namespace = "com.openrayneo.android"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.openrayneo.android"
        manifestPlaceholders["appLabel"] = "OpenRayneo"
        minSdk = 33
        targetSdk = 36
        // CI builds count up with the workflow run so every APK installs over the previous one; local builds stay at 37.
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()?.let { 1000 + it } ?: 37
        // CI passes the next minor version per build (see android-apk.yml); local builds keep the base name.
        versionName = System.getenv("OPENRAYNEO_VERSION_NAME") ?: "1.2.0-beta.4"
        buildConfigField("String", "GIT_COMMIT", "\"" + (System.getenv("GITHUB_SHA")?.take(7) ?: "local") + "\"")
        buildConfigField("boolean", "ASR_QNN_FINAL_TRIAL", "false")
        buildConfigField("String", "ASR_NEMOTRON_VARIANT", "\"baseline-560ms\"")
        buildConfigField("int", "ASR_NEMOTRON_THREADS", "4")
        buildConfigField("int", "ASR_SENSEVOICE_THREADS", "0") // 0 = existing device-dependent default
        buildConfigField("int", "ASR_ZIPFORMER_BEAM_PATHS", "8")
        ndk { abiFilters += providers.gradleProperty("openrayneo.abis").orElse("arm64-v8a").get().split(',') }
    }
    val distributionSigningPath = System.getenv("OPENRAYNEO_SIGNING_KEYSTORE")
    val fixedDistributionSigning = if (distributionSigningPath.isNullOrBlank()) null else {
        signingConfigs.create("fixedDistribution") {
            storeFile = file(distributionSigningPath)
            require(storeFile?.isFile == true) { "Fixed distribution keystore does not exist" }
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    check(System.getenv("OPENRAYNEO_FIXED_SIGNING") != "true" || fixedDistributionSigning != null) {
        "Distribution requires the verified explicit keystore path"
    }
    buildTypes {
        getByName("release") {
            // Never let a distribution build fall back to a generated debug keystore.
            signingConfig = fixedDistributionSigning ?: signingConfigs.getByName("debug")
            isDebuggable = false
        }
        create("validation") {
            // Side-by-side device testing without uninstalling the user's separately signed trial build.
            initWith(getByName("release"))
            applicationIdSuffix = ".validation"
            versionNameSuffix = "-validation"
            manifestPlaceholders["appLabel"] = "OpenRayneo (검증용)"
            if (cpuTrial) {
                applicationIdSuffix = ".validation.asrtrial"
                versionNameSuffix = "-validation-asrtrial-baseline"
                manifestPlaceholders["appLabel"] = "OpenRayneo (ASR 실험)"
            }
            asrCpuProfile?.let { (nemotron, senseVoice, beam) ->
                buildConfigField("int", "ASR_NEMOTRON_THREADS", nemotron.toString())
                buildConfigField("int", "ASR_SENSEVOICE_THREADS", senseVoice.toString())
                buildConfigField("int", "ASR_ZIPFORMER_BEAM_PATHS", beam.toString())
                versionNameSuffix = "-validation-asrtrial-cpu-n${nemotron}-s${senseVoice}-b${beam}"
            }
            manifestPlaceholders["qnnTrialEnabled"] = "false"
            nemotronTrialMs?.let { ms ->
                applicationIdSuffix = ".validation.asrtrial"
                versionNameSuffix = (versionNameSuffix ?: "-validation") + "-nemotron${ms}ms"
                buildConfigField("String", "ASR_NEMOTRON_VARIANT", "\"official-${ms}ms\"")
                manifestPlaceholders["appLabel"] = "OpenRayneo (ASR 실험)"
            }
            if (qnnTrialAar != null) {
                // Never overwrite the ordinary validation installation or its signer.
                applicationIdSuffix = ".validation.qnntrial"
                versionNameSuffix = (versionNameSuffix ?: "-validation") + "-htp-v73"
                manifestPlaceholders["appLabel"] = "OpenRayneo (HTP 실험)"
                manifestPlaceholders["qnnTrialEnabled"] = "true"
                buildConfigField("boolean", "ASR_QNN_FINAL_TRIAL", "true")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true; aidl = true }
    androidResources { noCompress += "onnx" }
    // QNN dynamically opens real host library paths; the skel is a DSP asset,
    // not an Android arm64 shared object.
    if (qnnTrialAar != null) {
        packaging.jniLibs.useLegacyPackaging = true
        // Runtime verifies the locally licensed host SDK binaries' exact hashes.
        packaging.jniLibs.keepDebugSymbols += "**/libQnn*.so"
    }
    nemotronTrialAssets?.let { sourceSets.getByName("validation").assets.srcDir(it) }
    sourceSets.getByName("main").assets.srcDir("../../ThirdParty/SherpaOnnx")
    sourceSets.getByName("main").jniLibs.srcDir(layout.buildDirectory.dir("generated/mozilla/jni"))
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/mozilla/assets"))
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/bundled-speech-assets"))
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/bundled-translation-assets"))
}

val prepareVoiceModels by tasks.registering(Exec::class) {
    commandLine("sh", rootProject.file("../scripts/prepare-android-voice.sh"))
    outputs.files(file("libs/sherpa-onnx-2.0.1.aar"), file("src/main/assets/voice-models/campplus-zh-16k.onnx"),
        file("src/main/assets/voice-models/silero-vad.onnx"), file("src/main/assets/voice-models/gtcrn-simple.onnx"),
        file("src/main/assets/voice-models/segmentation.int8.onnx"))
}
tasks.named("preBuild") { dependsOn(prepareVoiceModels) }
if (nemotronTrialAssets != null && nemotronTrialMs != null) {
    val verifyNemotronTrial by tasks.registering(Exec::class) {
        commandLine("python3", rootProject.file("../scripts/prepare-android-bundled-speech.py").absolutePath,
            "verify-trial", nemotronTrialMs, nemotronTrialAssets.absolutePath)
    }
    tasks.matching { it.name == "mergeValidationAssets" }.configureEach { dependsOn(verifyNemotronTrial) }
}

// All four existing speech models are shipped in every installation APK, not fetched by the phone.
val prepareBundledSpeech by tasks.registering(Exec::class) {
    val script = rootProject.file("../scripts/prepare-android-bundled-speech.py")
    val output = layout.buildDirectory.dir("generated/bundled-speech-assets")
    inputs.file(script)
    inputs.file(rootProject.file("../ThirdParty/SherpaOnnx/LICENSE"))
    outputs.dir(output)
    commandLine("python3", script.absolutePath, "prepare", output.get().asFile.absolutePath)
}

// Package the existing pinned Mozilla model catalog at build time.
val prepareBundledTranslation by tasks.registering(Exec::class) {
    val script = rootProject.file("../scripts/prepare-android-bundled-translation.py")
    val catalog = file("src/main/assets/mozilla-media-models.json")
    val license = rootProject.file("../ThirdParty/MozillaTranslation/LICENSE")
    val output = layout.buildDirectory.dir("generated/bundled-translation-assets")
    inputs.files(script, catalog, license)
    outputs.dir(output)
    commandLine("python3", script.absolutePath, "prepare", output.get().asFile.absolutePath)
}
// Both the APK asset merger and AGP lint model writers consume these generated
// source-set directories. Declare dependencies explicitly, including lintVital
// (assembleValidation reached generateValidationLintVitalReportModel in #188).
// Compile-only jobs do not need gigabytes of model data.
tasks.matching {
    (it.name.startsWith("merge") && it.name.endsWith("Assets")) ||
        it.name.contains("Lint", ignoreCase = true)
}.configureEach {
    dependsOn(prepareBundledSpeech, prepareBundledTranslation)
}

// Build exact upstream native source; translation weights are included in the APK.
val mozillaAbis = providers.gradleProperty("openrayneo.abis").orElse("arm64-v8a")
val prepareMozillaNative by tasks.registering(Exec::class) {
    val script = rootProject.file("../scripts/prepare-android-mozilla.py")
    val output = layout.buildDirectory.dir("generated/mozilla")
    inputs.file(script)
    inputs.property("abis", mozillaAbis)
    outputs.dir(output)
    commandLine("python3", script.absolutePath, "--cache", rootProject.file("../.build/android-mozilla").absolutePath,
        "--output", output.get().asFile.absolutePath, "--abis", mozillaAbis.get())
}
tasks.named("preBuild") { dependsOn(prepareMozillaNative) }

dependencies {
    if (qnnTrialAar == null) {
        implementation(files("libs/sherpa-onnx-2.0.1.aar"))
    } else {
        add("releaseImplementation", files("libs/sherpa-onnx-2.0.1.aar"))
        add("debugImplementation", files("libs/sherpa-onnx-2.0.1.aar"))
        add("validationImplementation", files(qnnTrialAar))
    }
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.mapsforge:mapsforge-map-reader:0.25.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    implementation(platform("androidx.compose:compose-bom:2025.04.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
