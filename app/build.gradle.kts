import groovy.json.JsonSlurper
import java.security.MessageDigest

plugins {
    id("com.android.application")
}

val museGadgetSdkVersion = "v0.5.0"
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

android {
    namespace = "jp.nuits.echomuse"
    compileSdk = 35

    if (withKomeTts) {
        sourceSets.getByName("main").assets.directories.add(komeAssets.get().asFile.path)
        tasks.named("preBuild") { dependsOn(prepareKomeTts) }
    }

    defaultConfig {
        applicationId = "jp.nuits.echomuse"
        minSdk = 30
        targetSdk = 34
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
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.github.nuitsjp.muse-gadget-android:media-rtc:$museGadgetSdkVersion")
    implementation("com.github.nuitsjp.muse-gadget-android:wakeword:$museGadgetSdkVersion")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
