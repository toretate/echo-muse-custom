import groovy.json.JsonSlurper
import java.net.URI
import java.security.MessageDigest

plugins {
    id("com.android.application")
}

val museGadgetSdkVersion = "v0.5.0"
val ortVersion = "1.24.3"

// Fetch immutable inputs at build time. Nothing is fetched by the device or the training page.
val wakeAssets = layout.buildDirectory.dir("generated/wakeAssets")
val prepareWakeAssets = tasks.register("prepareWakeAssets") {
    val base = "https://github.com/dscripka/openWakeWord/releases/download/v0.5.1"
    val ort = "https://raw.githubusercontent.com/microsoft/onnxruntime/v$ortVersion"
    val notices = rootProject.file("THIRD_PARTY_NOTICES.md")
    val files = mapOf(
        "melspectrogram.onnx" to ("$base/melspectrogram.onnx" to
            "ba2b0e0f8b7b875369a2c89cb13360ff53bac436f2895cced9f479fa65eb176f"),
        "embedding_model.onnx" to ("$base/embedding_model.onnx" to
            "70d164290c1d095d1d4ee149bc5e00543250a7316b59f31d056cff7bd3075c1f"),
        "tf.min.js" to ("https://cdn.jsdelivr.net/npm/@tensorflow/tfjs@4.22.0/dist/tf.min.js" to
            "300dfae273d20b4046f46a06d735688f03675a807561e9bcb5f664eb2f3d2831"),
        "tfjs-LICENSE.txt" to ("https://raw.githubusercontent.com/tensorflow/tfjs/tfjs-v4.22.0/LICENSE" to
            "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"),
        "onnxruntime-LICENSE.txt" to ("$ort/LICENSE" to
            "2f07c72751aed99790b8a4869cf2311df85a860b22ded05fa22803587a48922c"),
        "onnxruntime-ThirdPartyNotices.txt" to ("$ort/ThirdPartyNotices.txt" to
            "0e07b95f3a8d6230037707c5c4a2b554d12c4cb67369669ac255635528ffcee2"),
    )
    val offline = gradle.startParameter.isOffline
    val dir = wakeAssets.get().dir("wake").asFile
    val cache = rootProject.file(".gradle/wake-assets")
    inputs.file(notices)
    inputs.property("assets", files.toString())
    outputs.dir(dir)
    doLast {
        dir.mkdirs()
        cache.mkdirs()
        notices.copyTo(dir.resolve(notices.name), overwrite = true)
        for ((name, source) in files) {
            val (url, sha) = source
            val cached = cache.resolve(sha)
            val bytes = if (cached.isFile) cached.readBytes() else {
                check(!offline) { "Build once online to acquire $name" }
                URI(url).toURL().openConnection().apply {
                    connectTimeout = 15000
                    readTimeout = 60000
                }.getInputStream().use { it.readBytes() }
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            check(digest.joinToString("") { "%02x".format(it) } == sha) { "Invalid SHA-256 for $name" }
            if (!cached.isFile) cached.writeBytes(bytes)
            dir.resolve(name).writeBytes(bytes)
        }
    }
}

val komeDir = rootProject.file("downloads/kome-tts")
val withKomeTts = komeDir.isDirectory

val komeAssets = layout.buildDirectory.dir("generated/komeAssets")
val prepareKomeTts = tasks.register<Sync>("prepareKomeTts") {
    val downloads = komeDir
    val manifest = rootProject.file("third_party/kome-tts/manifest.json")
    val entries = JsonSlurper().parse(manifest) as List<*>
    val hashes = entries.associate { entry ->
        val file = entry as Map<*, *>
        (file["name"] as String) to (file["sha256"] as String)
    }
    inputs.file(manifest)
    into(komeAssets)
    into("kome-tts") {
        from("src/main/kome-tts/index.html")
        from(downloads) { include(hashes.keys) }
    }
    doFirst {
        val sha256 = MessageDigest.getInstance("SHA-256")
        hashes.forEach { (name, expected) ->
            val file = downloads.resolve(name)
            check(file.isFile && sha256.digest(file.readBytes()).toHexString() == expected) {
                "Missing or invalid Kome-TTS file: $name. Run scripts/setup-kome-tts.ps1 again."
            }
        }
    }
}

tasks.named("preBuild") {
    dependsOn(prepareWakeAssets)
    if (withKomeTts) dependsOn(prepareKomeTts)
}

android {
    namespace = "jp.nuits.echomuse"
    compileSdk = 35
    sourceSets["main"].assets.directories.apply {
        add(wakeAssets.get().asFile.path)
        if (withKomeTts) add(komeAssets.get().asFile.path)
    }

    defaultConfig {
        applicationId = "jp.nuits.echomuse"
        minSdk = 30
        targetSdk = 34
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "MUSE_GADGET_SDK_VERSION", "\"$museGadgetSdkVersion\"")
        buildConfigField("boolean", "KOME_TTS_ENABLED", withKomeTts.toString())
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("com.google.code.gson:gson:2.15.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:$ortVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.github.nuitsjp.muse-gadget-android:media-rtc:$museGadgetSdkVersion")
    implementation("com.github.nuitsjp.muse-gadget-android:wakeword:$museGadgetSdkVersion")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
