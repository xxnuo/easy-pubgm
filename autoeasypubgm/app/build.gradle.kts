import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

plugins {
    id("com.android.application")
}

abstract class FetchRapidOcrRuntimeTask : DefaultTask() {
    @get:Input
    abstract val apkUrl: Property<String>

    @get:Input
    abstract val expectedSha256: Property<String>

    @get:Internal
    abstract val cachedApkFile: RegularFileProperty

    @get:OutputDirectory
    abstract val jniLibsOutputDir: DirectoryProperty

    @get:OutputDirectory
    abstract val assetsOutputDir: DirectoryProperty

    private val nativeLibs = listOf("libRapidOcr.so", "libonnxruntime.so", "libc++_shared.so")
    private val models = listOf(
        "PP-OCRv6_det_small.onnx",
        "ch_ppocr_mobile_v2.0_cls_mobile.onnx",
        "PP-OCRv6_rec_small.onnx",
        "ppocrv6_dict.txt",
    )

    init {
        outputs.upToDateWhen {
            val apk = cachedApkFile.get().asFile
            if (!apk.isFile || sha256Hex(apk) != expectedSha256.get()) return@upToDateWhen false
            val jniOut = jniLibsOutputDir.get().asFile.resolve("arm64-v8a")
            val modelOut = assetsOutputDir.get().asFile.resolve("models")
            nativeLibs.all { jniOut.resolve(it).let { f -> f.isFile && f.length() > 0L } } &&
                models.all { modelOut.resolve(it).let { f -> f.isFile && f.length() > 0L } }
        }
    }

    @TaskAction
    fun fetchAndExtract() {
        val apkFile = cachedApkFile.get().asFile
        val expectedHash = expectedSha256.get()
        apkFile.parentFile.mkdirs()

        val needDownload = !apkFile.isFile || sha256Hex(apkFile) != expectedHash
        if (needDownload) {
            if (apkFile.exists()) apkFile.delete()
            val partFile = File(apkFile.parentFile, "${apkFile.name}.part")
            if (partFile.exists()) partFile.delete()
            logger.lifecycle("Downloading RapidOCR PP-OCRv6 runtime APK...")
            downloadFile(apkUrl.get(), partFile)
            val actualHash = sha256Hex(partFile)
            if (actualHash != expectedHash) {
                partFile.delete()
                throw GradleException(
                    "RapidOCR APK SHA-256 mismatch: expected $expectedHash, got $actualHash"
                )
            }
            if (!partFile.renameTo(apkFile)) {
                partFile.copyTo(apkFile, overwrite = true)
                partFile.delete()
            }
        } else {
            logger.lifecycle("Using cached RapidOCR runtime APK (SHA-256 verified).")
        }

        val jniOutDir = jniLibsOutputDir.get().asFile.resolve("arm64-v8a")
        val modelOutDir = assetsOutputDir.get().asFile.resolve("models")
        jniLibsOutputDir.get().asFile.deleteRecursively()
        assetsOutputDir.get().asFile.deleteRecursively()
        jniOutDir.mkdirs()
        modelOutDir.mkdirs()

        ZipFile(apkFile).use { zip ->
            nativeLibs.forEach { name ->
                val entryName = "lib/arm64-v8a/$name"
                val entry = zip.getEntry(entryName)
                    ?: throw GradleException("Missing $entryName in ${apkFile.name}")
                val dest = jniOutDir.resolve(name)
                zip.getInputStream(entry).use { input ->
                    dest.outputStream().use { output -> input.copyTo(output, bufferSize = 64 * 1024) }
                }
            }
            models.forEach { name ->
                val entryName = "assets/models/$name"
                val entry = zip.getEntry(entryName)
                    ?: throw GradleException("Missing $entryName in ${apkFile.name}")
                val dest = modelOutDir.resolve(name)
                zip.getInputStream(entry).use { input ->
                    dest.outputStream().use { output -> input.copyTo(output, bufferSize = 64 * 1024) }
                }
            }
        }
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun downloadFile(url: String, target: File) {
        var currentUrl = url
        var redirects = 0
        while (redirects < 10) {
            val conn = URI.create(currentUrl).toURL().openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 30_000
            conn.readTimeout = 120_000
            conn.setRequestProperty("User-Agent", "autoeasypubgm-gradle")
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                    ?: throw GradleException("Redirect ($code) without Location header from $currentUrl")
                conn.disconnect()
                currentUrl = URI.create(currentUrl).resolve(location).toString()
                redirects++
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                throw GradleException("Failed to download $currentUrl (HTTP $code)")
            }
            try {
                conn.inputStream.use { input ->
                    target.outputStream().use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                }
            } finally {
                conn.disconnect()
            }
            return
        }
        throw GradleException("Too many redirects downloading $url")
    }
}

val fetchRapidOcrRuntime = tasks.register<FetchRapidOcrRuntimeTask>("fetchRapidOcrRuntime") {
    apkUrl.set(
        "https://github.com/SuperMonster003/AutoJs6-Plugin-Rapid-OCR-PP-OCRv6/releases/download/v1.0.7/autojs6-plugin-rapid-ocr-pp-ocrv6-v1.0.7-arm64-v8a-5588AD92.apk"
    )
    expectedSha256.set("d4d32174cb81c42e666caf100f10290c43d003d03c448eb7126565c39c92d4bd")
    cachedApkFile.set(rootProject.layout.buildDirectory.file("rapidocr-cache/rapidocr-v6-v1.0.7-arm64-v8a.apk"))
    jniLibsOutputDir.set(layout.buildDirectory.dir("generated/rapidocr/jniLibs"))
    assetsOutputDir.set(layout.buildDirectory.dir("generated/rapidocr/assets"))
}

android {
    namespace = "com.easypubgm.autoeasypubgm"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    defaultConfig {
        applicationId = "com.easypubgm.autoeasypubgm"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
        aidl = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

androidComponents {
    onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(
            fetchRapidOcrRuntime,
            FetchRapidOcrRuntimeTask::jniLibsOutputDir,
        )
        variant.sources.assets?.addGeneratedSourceDirectory(
            fetchRapidOcrRuntime,
            FetchRapidOcrRuntimeTask::assetsOutputDir,
        )
    }
}

tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(fetchRapidOcrRuntime)
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("com.google.android.material:material:1.13.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation("junit:junit:4.13.2")
}
