import java.io.File
import java.util.Properties
import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.androidx.baselineprofile)
}

/** ABIs shipped with the Rust adblock engine. 32-bit x86 Android TV hardware does not exist. */
val rustAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")

/** Compiles native/adblock-jni (Brave's adblock-rust behind JNI) with the NDK toolchain. */
abstract class BuildRustAdblock : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Internal
    abstract val crateDir: DirectoryProperty

    /** Unset when the SDK has no NDK: the host build does not need one. */
    @get:Internal
    abstract val ndkDirectory: DirectoryProperty

    // Track the selected toolchain without snapshotting the entire NDK directory.
    @get:Input
    @get:Optional
    abstract val ndkVersion: Property<String>

    @get:Input
    abstract val minSdk: Property<Int>

    @get:Input
    abstract val abis: ListProperty<String>

    /** Android libraries by ABI; when [hostLibrary] is set, only the host build runs. */
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Input
    abstract val hostLibrary: Property<Boolean>

    @get:Inject
    abstract val execOperations: ExecOperations

    @TaskAction
    fun build() {
        val script = crateDir.file("build.sh").get().asFile.absolutePath
        val out = outputDir.get().asFile.absolutePath
        val args = if (hostLibrary.get()) listOf(script, "-", "/dev/null", out, minSdk.get().toString())
            else listOf(script, ndk(), out, "-", minSdk.get().toString()) + abis.get()
        execOperations.exec { commandLine(args) }
    }

    /** The NDK AGP resolves, else the one preinstalled on CI runners. */
    private fun ndk(): String {
        val path = ndkDirectory.orNull?.asFile?.absolutePath
            ?: listOf("ANDROID_NDK_HOME", "ANDROID_NDK_LATEST_HOME", "ANDROID_NDK_ROOT")
                .firstNotNullOfOrNull { name -> System.getenv(name)?.takeIf { File(it).isDirectory } }
            ?: throw GradleException("NDK not found: install the version in gradle/libs.versions.toml (android-ndk) with sdkmanager or set ANDROID_NDK_HOME")
        val properties = Properties()
        File(path, "source.properties").inputStream().use { properties.load(it) }
        val actual = properties.getProperty("Pkg.Revision")?.trim()
        val expected = ndkVersion.get()
        if (actual != expected) {
            throw GradleException("NDK revision mismatch at $path: expected $expected, found $actual")
        }
        return path
    }
}

// Opt-in compiler diagnostics; no runtime dependency or production behavior change.
composeCompiler {
    if (providers.gradleProperty("composeQualityReports").orNull == "true") {
        reportsDestination = layout.buildDirectory.dir("reports/compose-quality/reports")
        metricsDestination = layout.buildDirectory.dir("reports/compose-quality/metrics")
    }
}

android {
    namespace = "com.reiniertutoriales.vireolumatv"
    compileSdk {
        version = release(libs.versions.android.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.android.compileSdkMinor.get().toInt()
        }
    }
    ndkVersion = libs.versions.android.ndk.get()
    // Keep gzip payloads opaque to AssetManager and avoid a second APK compression layer.
    androidResources {
        noCompress += "filterdata"
        // Lists the bundled translations to Android 13+, which then offers them as per-app languages.
        generateLocaleConfig = true
    }

    defaultConfig {
        applicationId = "com.reiniertutoriales.vireolumatv"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = 137
        versionName = "3.1.3"
    }

    // Release keys come from the environment (CI secrets); without them the release is unsigned,
    // or signed with the debug key when CI asks for an installable test build.
    signingConfigs {
        create("release") {
            System.getenv("KEYSTORE_PATH")?.let { path ->
                storeFile = file(path)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".test"
        }
        release {
            isMinifyEnabled = true
            // Resources are reached only through R, never by name, so unused ones can go.
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = when {
                System.getenv("KEYSTORE_PATH") != null -> signingConfigs.getByName("release")
                System.getenv("CI_SIGN_RELEASE_WITH_DEBUG_KEY") == "true" -> signingConfigs.getByName("debug")
                else -> null
            }
        }
    }

    splits {
        abi {
            // One APK per ABI avoids bundling native libraries for other architectures.
            isEnable = true
            reset()
            include(*rustAbis.toTypedArray())
            isUniversalApk = false
        }
    }

    // Builds that update themselves from this repository's releases, and store builds that must not.
    flavorDimensions += "distribution"
    productFlavors {
        create("generic") {
            dimension = "distribution"
            buildConfigField("Boolean", "BUILT_IN_AUTO_UPDATE", "true")
        }
        create("google") {
            dimension = "distribution"
            // Same applicationId and code as generic: take generic's baseline profile.
            matchingFallbacks += "generic"
            buildConfigField("Boolean", "BUILT_IN_AUTO_UPDATE", "false")
        }
        create("foss") {
            dimension = "distribution"
            applicationIdSuffix = ".foss"
            buildConfigField("Boolean", "BUILT_IN_AUTO_UPDATE", "false")
        }
    }

    buildFeatures {
        viewBinding = true
        compose = true
        buildConfig = true
    }

    testOptions.unitTests.isIncludeAndroidResources = true
}

// The profile is generated on demand (Baseline profile workflow) into src/main/generated and
// shipped in every APK; profileinstaller compiles it on the TV, which a sideloaded app needs.
baselineProfile {
    mergeIntoMain = true
    automaticGenerationDuringBuild = false
}

// Room's processor: the exported schemas in schemas/ are how schema changes are caught.
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.incremental", "true")
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.tv.material)
    implementation(libs.androidx.core)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    // Installs the bundled baseline profile so Android compiles startup and common paths ahead of time.
    implementation(libs.androidx.profileinstaller)
    implementation(libs.androidx.metrics.performance)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.sqlite.framework)
    ksp(libs.androidx.room.compiler)
    baselineProfile(project(":baselineprofile"))

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.room.sqlite.wrapper)
    // Compose UI tests on Robolectric; the manifest library declares their host activity.
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

val rustCrate = rootProject.layout.projectDirectory.dir("native/adblock-jni")
fun BuildRustAdblock.configureCrate() {
    crateDir.set(rustCrate)
    sources.from(rootProject.layout.projectDirectory.file("rust-toolchain.toml"), rustCrate.file("Cargo.toml"), rustCrate.file("Cargo.lock"), rustCrate.file("build.sh"), rustCrate.dir("src"))
    val ndk = androidComponents.sdkComponents.ndkDirectory
    ndkDirectory.set(providers.provider { runCatching { ndk.get() }.getOrNull() })
    minSdk.set(libs.versions.android.minSdk.get().toInt())
    abis.set(rustAbis)
}

val buildRustAdblock = tasks.register<BuildRustAdblock>("buildRustAdblock") {
    configureCrate()
    hostLibrary.set(false)
    ndkVersion.set(libs.versions.android.ndk)
    outputDir.set(layout.buildDirectory.dir("rust/jniLibs"))
}

// Host build of the same engine: JVM unit tests load it instead of a fake.
val buildRustAdblockHost = tasks.register<BuildRustAdblock>("buildRustAdblockHost") {
    configureCrate()
    hostLibrary.set(true)
    outputDir.set(layout.buildDirectory.dir("rust/host"))
}

// Generated license copies are synchronized so removed assets cannot remain in incremental APKs.
val duplicatedAssetsDir = layout.buildDirectory.dir("generated/duplicatedAssets")
val copyDuplicatedAssets = tasks.register<Sync>("copyDuplicatedAssets") {
    into(duplicatedAssetsDir)
    from(rootProject.file("LICENSE.md")) { into("licenses"); rename { "APP-LICENSE.txt" } }
    from(rootProject.file("NOTICE.md")) { into("licenses") }
    from(rootProject.file("licenses")) { include("Apache-2.0.txt", "MPL-2.0.txt", "GPL-3.0.txt"); into("licenses") }
}

android.sourceSets.getByName("main").assets.directories.add(duplicatedAssetsDir.get().asFile.absolutePath)
tasks.named("preBuild").configure { dependsOn(copyDuplicatedAssets) }

androidComponents {
    onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(buildRustAdblock, BuildRustAdblock::outputDir)
    }
}

tasks.withType<Test>().configureEach {
    // Robolectric keeps one Android environment per SDK level in the same JVM; 512 MB is no longer enough.
    maxHeapSize = "1g"
    // Robolectric SDK 37 initializes file descriptors through OpenJDK SharedSecrets.
    jvmArgs("--add-opens=java.base/jdk.internal.access=ALL-UNNAMED")
    dependsOn(buildRustAdblockHost)
    val hostLib = buildRustAdblockHost.flatMap { it.outputDir.file("libvireoadblock.so") }
    inputs.files(hostLib)
    doFirst { systemProperty("vireo.adblock.hostLib", hostLib.get().asFile.absolutePath) }
    // AdblockListDownloader accepts plain-HTTP loopback test servers only with this property.
    systemProperty("vireo.test.loopbackFilters", "true")
}
