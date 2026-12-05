import java.net.URI
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "py.amigo.coach"
    compileSdk = 35

    defaultConfig {
        applicationId = "py.amigo.coach"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        ndk {
            // Real phones only; the emulator ABI adds ~10 MB: ./gradlew assembleDebug -Pemulator
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            if (project.hasProperty("emulator")) abiFilters += "x86_64"
        }
    }

    signingConfigs {
        // A fixed key, so that every build can be installed over the previous one without
        // losing the learning progress. It protects nothing: this is a personal, sideloaded app.
        getByName("debug") {
            storeFile = file("amigo-debug.keystore")
            storePassword = "android"
            keyAlias = "amigo"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    packaging {
        // The speech engine is loaded through JNA, which wants its native libraries unpacked on disk.
        jniLibs.useLegacyPackaging = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Offline speech recognition.
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    implementation("com.alphacephei:vosk-android:0.3.75") {
        exclude(group = "net.java.dev.jna", module = "jna")
    }

    testImplementation("junit:junit:4.13.2")
}

// ---------------------------------------------------------------------------------------------
// Offline speech models (about 155 MB in total) are not kept in git. They are downloaded once
// from alphacephei.com, verified by checksum and unpacked into src/main/assets/models/<lang>.
// ---------------------------------------------------------------------------------------------
val voskModels = mapOf(
    "ru" to ("vosk-model-small-ru-0.22" to "961d5ff98a17f4aa6de69864d0aa71fa5bac682301d2b5d17a3f24c5c99a46d4"),
    "es" to ("vosk-model-small-es-0.42" to "09b239888f633ef2f0b4e09736e3d9936acfd810bc65d53fad45261762c6511f"),
    "pt" to ("vosk-model-small-pt-0.3" to "6e1ce909032e1afa7a88e68a3d628ecafff302bdf195befab308826c395e93b7"),
    "en" to ("vosk-model-small-en-us-0.15" to "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498"),
)

fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

val downloadVoskModels by tasks.registering {
    val modelsDir = layout.projectDirectory.dir("src/main/assets/models").asFile
    val cacheDir = layout.projectDirectory.dir("vosk-cache").asFile
    outputs.dir(modelsDir)
    doLast {
        cacheDir.mkdirs()
        for ((lang, spec) in voskModels) {
            val (name, checksum) = spec
            val target = File(modelsDir, lang)
            val marker = File(cacheDir, "$lang.unpacked")
            if (target.isDirectory && marker.exists() && marker.readText() == name) continue
            val zip = File(cacheDir, "$name.zip")
            if (!zip.exists() || sha256(zip) != checksum) {
                logger.lifecycle("Downloading speech model $name …")
                URI("https://alphacephei.com/vosk/models/$name.zip").toURL().openStream().use { input ->
                    zip.outputStream().use { input.copyTo(it, 1 shl 16) }
                }
            }
            check(sha256(zip) == checksum) { "Checksum mismatch for ${zip.name}: delete it and build again" }
            target.deleteRecursively()
            copy {
                from(zipTree(zip))
                into(target)
                includeEmptyDirs = false
                // Drop the top-level folder of the archive: vosk-model-small-es-0.42/am/… -> am/…
                eachFile { relativePath = RelativePath(true, *relativePath.segments.drop(1).toTypedArray()) }
            }
            marker.writeText(name)
        }
    }
}

tasks.named("preBuild") { dependsOn(downloadVoskModels) }
