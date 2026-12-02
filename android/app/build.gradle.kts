import java.util.Properties
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Push notifications switch on when the Firebase config is present (Firebase console → Project
// settings → Your apps → google-services.json, saved as android/app/google-services.json).
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

// Release signing key, kept outside the repository. The properties file holds storeFile,
// storePassword, keyAlias and keyPassword. Without it, release builds fall back to the debug key.
val releaseSigning = file(
    providers.gradleProperty("kuantum.signing")
        .getOrElse("${System.getProperty("user.home")}/.config/kuantum/release-signing.properties"),
).takeIf { it.exists() }?.let { f -> Properties().apply { f.inputStream().use(::load) } }

android {
    namespace = "app.kuantum"
    compileSdk = 37

    defaultConfig {
        applicationId = "app.kuantum"
        minSdk = 26
        targetSdk = 37
        versionCode = 2
        versionName = "0.1.0-alpha.2"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }

    signingConfigs {
        if (releaseSigning != null) {
            create("release") {
                storeFile = file(releaseSigning.getProperty("storeFile"))
                storePassword = releaseSigning.getProperty("storePassword")
                keyAlias = releaseSigning.getProperty("keyAlias")
                keyPassword = releaseSigning.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // Run `adb reverse tcp:8080 tcp:8080` so the emulator or a USB phone reaches the PC's server.
            buildConfigField("String", "DEFAULT_SERVER", "\"http://127.0.0.1:8080\"")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Set kuantum.server in gradle.properties to your deployed server (see deploy/README.md).
            val server = providers.gradleProperty("kuantum.server").getOrElse("https://kuantum.example.com")
            buildConfigField("String", "DEFAULT_SERVER", "\"$server\"")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging { jniLibs { useLegacyPackaging = false } }
}

kotlin {
    compilerOptions {
        optIn.addAll(
            "androidx.compose.material3.ExperimentalMaterial3Api",
            "androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
        )
    }
}

/** Compiles the Rust protocol for Android and generates its Kotlin bindings (scripts/build-android.sh). */
abstract class BuildRustTask @Inject constructor(private val exec: ExecOperations) : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val script: RegularFileProperty

    @get:Input
    abstract val sdkDir: Property<String>

    @get:OutputDirectory
    abstract val jniLibsDir: DirectoryProperty

    @get:OutputDirectory
    abstract val kotlinDir: DirectoryProperty

    @TaskAction
    fun build() {
        val out = temporaryDir
        exec.exec {
            commandLine(script.get().asFile.absolutePath, out.absolutePath)
            // Android Studio doesn't inherit the shell PATH, so add cargo explicitly.
            environment("PATH", "${System.getProperty("user.home")}/.cargo/bin:${System.getenv("PATH")}")
            environment("ANDROID_HOME", sdkDir.get())
        }
        listOf(out.resolve("jniLibs") to jniLibsDir, out.resolve("kotlin") to kotlinDir).forEach { (from, to) ->
            to.get().asFile.deleteRecursively()
            from.copyRecursively(to.get().asFile, overwrite = true)
        }
    }
}

val buildRust = tasks.register<BuildRustTask>("buildRust") {
    val root = rootProject.projectDir.parentFile
    sources.from(
        root.resolve("crates/protocol/src"),
        root.resolve("crates/protocol/Cargo.toml"),
        root.resolve("crates/ffi"),
        root.resolve("Cargo.lock"),
        root.resolve(".cargo/config.toml"),
    )
    script.set(root.resolve("scripts/build-android.sh"))
    sdkDir.set(androidComponents.sdkComponents.sdkDirectory.map { it.asFile.absolutePath })
}

androidComponents {
    onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(buildRust, BuildRustTask::jniLibsDir)
        variant.sources.kotlin?.addGeneratedSourceDirectory(buildRust, BuildRustTask::kotlinDir)
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.graphics.shapes)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)

    implementation(libs.sqlcipher)
    implementation(libs.androidx.sqlite)
    implementation(libs.okhttp)
    // Safety-number QR codes: ZXing draws and decodes them, CameraX scans.
    implementation(libs.zxing.core)
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation(libs.camerax.view)
    implementation(libs.jna) { artifact { type = "aar" } }
}
