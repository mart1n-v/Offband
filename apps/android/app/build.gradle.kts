import java.util.Locale
import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "dev.offlineconnect"
    compileSdk = 37
    ndkVersion = "27.3.13750724"

    defaultConfig {
        applicationId = "dev.offlineconnect.demo"
        minSdk = 26
        targetSdk = 36
        versionCode = 20
        versionName = "0.7.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

abstract class BuildInternetGateway @Inject constructor(private val commands: ExecOperations) : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val source: DirectoryProperty

    @get:Internal
    abstract val ndk: DirectoryProperty

    @get:LocalState
    abstract val cargoTarget: DirectoryProperty

    @get:OutputDirectory
    abstract val libraries: DirectoryProperty

    @TaskAction
    fun build() {
        val system = System.getProperty("os.name").lowercase(Locale.ROOT)
        val windows = system.startsWith("windows")
        val host = when {
            windows -> "windows-x86_64"
            system.startsWith("mac") -> "darwin-x86_64"
            else -> "linux-x86_64"
        }
        val toolchain = ndk.dir("toolchains/llvm/prebuilt/$host/bin").get().asFile
        val targets = mapOf(
            "arm64-v8a" to ("aarch64-linux-android" to "aarch64-linux-android"),
            "armeabi-v7a" to ("armv7-linux-androideabi" to "armv7a-linux-androideabi"),
            "x86" to ("i686-linux-android" to "i686-linux-android"),
            "x86_64" to ("x86_64-linux-android" to "x86_64-linux-android"),
        )
        val targetDir = cargoTarget.get().asFile
        commands.exec {
            workingDir = source.get().asFile
            commandLine("cargo", "build", "--release", "--locked", "--target-dir", targetDir.absolutePath)
            targets.values.forEach { (target, clang) ->
                val linker = toolchain.resolve("${clang}26-clang" + if (windows) ".cmd" else "")
                check(linker.isFile) { "Android NDK compiler missing at $linker" }
                environment("CARGO_TARGET_${target.replace('-', '_').uppercase(Locale.ROOT)}_LINKER", linker.absolutePath)
                args("--target", target)
            }
            environment("CARGO_ENCODED_RUSTFLAGS", "-Clink-arg=-Wl,-z,max-page-size=16384")
        }
        targets.forEach { (abi, tools) ->
            val name = "liboffline_connect_gateway.so"
            targetDir.resolve("${tools.first}/release/$name")
                .copyTo(libraries.get().asFile.resolve("$abi/$name"), overwrite = true)
        }
    }
}

val buildInternetGateway = tasks.register<BuildInternetGateway>("buildInternetGateway") {
    source.set(rootProject.layout.projectDirectory.dir("native/gateway"))
    ndk.set(androidComponents.sdkComponents.ndkDirectory)
    cargoTarget.set(layout.buildDirectory.dir("cargo/gateway"))
    libraries.set(layout.buildDirectory.dir("generated/meshGateway/jniLibs"))
}

androidComponents.onVariants { variant ->
    variant.sources.jniLibs?.addGeneratedSourceDirectory(buildInternetGateway, BuildInternetGateway::libraries)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)

    testImplementation(libs.junit)
    // org.json is part of the Android framework; JVM unit tests need a real implementation.
    testImplementation(libs.org.json)
}
