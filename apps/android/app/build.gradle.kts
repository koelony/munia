import com.android.build.api.artifact.SingleArtifact
import groovy.json.JsonSlurper
import java.net.URI
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.zip.ZipFile

plugins {
    id("com.android.application") version "8.12.0"
    id("org.jetbrains.kotlin.android") version "2.1.20"
}

abstract class BundleKoelRelayCa : DefaultTask() {
    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val certificate: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun bundle() {
        val output = outputDirectory.file("raw/koel_relay_ca.der").get().asFile
        output.parentFile.mkdirs()
        val bytes = certificate.orNull?.asFile?.inputStream()?.use { input ->
            val ca = CertificateFactory.getInstance("X.509").generateCertificate(input) as X509Certificate
            require(ca.basicConstraints >= 0) { "KOEL_RELAY_CA must be an X.509 CA certificate." }
            ca.encoded
        } ?: byteArrayOf()
        output.writeBytes(bytes)
    }
}

fun koelSetting(name: String) = providers.gradleProperty(name).orElse(providers.environmentVariable(name))

fun koelOrigin(name: String, default: String, allowEmulatorHttp: Boolean = false): String {
    val value = koelSetting(name).getOrElse(default).trim().trimEnd('/')
    val uri = runCatching { URI(value) }.getOrNull()
    require(uri?.host != null && uri.rawUserInfo == null && uri.rawQuery == null &&
        uri.rawFragment == null && uri.rawPath.isNullOrEmpty() &&
        (uri.scheme == "https" || (allowEmulatorHttp && uri.scheme == "http" &&
            uri.host in setOf("10.0.2.2", "127.0.0.1")))
    ) { "$name must be an HTTPS origin or an allowed local emulator API origin." }
    return value
}

val koelApiUrl = koelOrigin("KOEL_API_URL", "https://api-dev.koelony.com", allowEmulatorHttp = true)
val koelRelayUrl = koelOrigin("KOEL_RELAY_URL", "https://relay-dev.koelony.com")
val koelRelayCa = koelSetting("KOEL_RELAY_CA").orNull?.takeIf { it.isNotBlank() }?.let { file(it) }
val bundleKoelRelayCa = tasks.register<BundleKoelRelayCa>("bundleKoelRelayCa") {
    if (koelRelayCa != null) certificate.set(koelRelayCa)
    outputDirectory.set(layout.buildDirectory.dir("generated/res/koelRelayCa"))
}

val featureFile = rootProject.layout.projectDirectory.file("../../features.json")
val featureText = providers.fileContents(featureFile).asText.getOrElse("{}")
val features = try {
    JsonSlurper().parseText(featureText) as? Map<*, *>
} catch (error: Exception) {
    throw GradleException("features.json must contain a JSON object of feature names and booleans.", error)
} ?: throw GradleException("features.json must contain a JSON object of feature names and booleans.")
val knownFeatures = setOf("floatingBubble")
features.forEach { (name, value) ->
    require(name in knownFeatures) { "Unknown feature '$name' in features.json." }
    require(value is Boolean) { "Feature '$name' in features.json must be true or false." }
}
val floatingBubble = features["floatingBubble"] == true
val diagnosticsLog = providers.gradleProperty("diagnosticsLog").orNull == "true"

androidComponents {
    onVariants { variant ->
        if (floatingBubble) {
            variant.sources.manifests.addStaticManifestFile("src/floatingBubble/AndroidManifest.xml")
        }
        val apkDirectory = variant.artifacts.get(SingleArtifact.APK)
        val expectsDiagnostics = variant.buildType == "debug" && diagnosticsLog
        val variantTaskName = variant.name.replaceFirstChar { it.uppercase() }
        tasks.register("verify" + variantTaskName + "DiagnosticsPackaging") {
            description = "Checks the APK for the expected presence or absence of diagnostics code and sharing."
            inputs.dir(apkDirectory)
            doLast {
                val apks = apkDirectory.get().asFile.listFiles { file -> file.extension == "apk" }.orEmpty()
                check(apks.isNotEmpty()) { "No APK to verify" }
                apks.forEach { apk ->
                    ZipFile(apk).use { zip ->
                        fun contains(entry: String, value: String): Boolean =
                            zip.getEntry(entry)?.let {
                                val contents = zip.getInputStream(it).use { stream -> stream.readBytes() }
                                contents.toString(Charsets.ISO_8859_1).contains(value) ||
                                    contents.toString(Charsets.UTF_16LE).contains(value)
                            } == true

                        val containsStore = zip.entries().asSequence()
                            .filter { it.name.startsWith("classes") && it.name.endsWith(".dex") }
                            .any { contains(it.name, "Ldev/munia/android/DiagnosticsStore;") }
                        val containsProvider = contains("AndroidManifest.xml", "dev.munia.android.DiagnosticsFileProvider")
                        val containsUi = contains("resources.arsc", "diagnostics_share")
                        val containsReplay = contains("resources.arsc", "diagnostics_onboarding_replay")
                        val containsNativeSink = contains("lib/arm64-v8a/librelay_jni.so",
                            "Java_dev_munia_android_DiagnosticsBridge_registerNativeLog")
                        check(listOf(containsStore, containsProvider, containsUi, containsReplay, containsNativeSink).all { it == expectsDiagnostics }) {
                            "Unexpected diagnostics in " + apk.name +
                                " (expected=$expectsDiagnostics code=$containsStore provider=$containsProvider ui=$containsUi replay=$containsReplay native=$containsNativeSink)"
                        }
                        logger.lifecycle(apk.name + " diagnostics enabled=" + expectsDiagnostics)
                    }
                }
            }
        }
    }
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.sources.res?.addGeneratedSourceDirectory(bundleKoelRelayCa, BundleKoelRelayCa::outputDirectory)
        if (diagnosticsLog) variant.sources.manifests.addStaticManifestFile("src/diagnosticsLog/AndroidManifest.xml")
    }
}

android {
    namespace = "dev.munia.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.munia.android"
        minSdk = 33
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("boolean", "FLOATING_BUBBLE", floatingBubble.toString())
        buildConfigField("boolean", "DIAGNOSTICS_LOG", "false")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The KoelRelay JNI bridge is built for 64-bit ARM phones and Apple Silicon emulators.
        ndk { abiFilters += "arm64-v8a" }
    }

    if (providers.gradleProperty("isolatedCloudApp").isPresent) {
        buildTypes.getByName("debug") { applicationIdSuffix = ".clouddev" }
    }

    val agentTestLogin = providers.gradleProperty("agentTestLogin").orNull == "true"
    buildTypes.getByName("debug") {
        buildConfigField("boolean", "DIAGNOSTICS_LOG", diagnosticsLog.toString())
        buildConfigField("boolean", "AGENT_TEST_LOGIN", agentTestLogin.toString())
        buildConfigField("String", "KOEL_API_URL", "\"$koelApiUrl\"")
        buildConfigField("String", "KOEL_RELAY_URL", "\"$koelRelayUrl\"")
        buildConfigField("boolean", "KOEL_RELAY_CA", (koelRelayCa != null).toString())
    }

    buildFeatures { buildConfig = true }
    testOptions.unitTests.isIncludeAndroidResources = true

    listOf("debug", "release").forEach { variant ->
        val hooks = if (variant == "debug" && diagnosticsLog) "diagnosticsLog" else "standard"
        sourceSets[variant].java.srcDir("src/$hooks/java")
        if (hooks == "diagnosticsLog") sourceSets[variant].res.srcDir("src/$hooks/res")
        sourceSets[variant].jniLibs.srcDir(layout.buildDirectory.dir("relay-jni/$variant"))
    }

    if (diagnosticsLog) sourceSets["testDebug"].java.srcDir("src/testDiagnosticsLog/java")

    lint {
        // The Relay bridge ships for arm64-v8a only; RelayNative reports it as unavailable elsewhere.
        disable += "ChromeOsAbiSupport"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

for (variant in listOf("debug", "release")) {
val suffix=variant.replaceFirstChar { it.uppercase() }
val nativeTask = tasks.register<Exec>("buildRelayJni$suffix") {
    description = "Builds the KoelRelay JNI bridge (native/) for arm64-v8a with Cargo and the NDK."
    val native = rootProject.file("native")
    val output = layout.buildDirectory.dir("relay-jni/$variant")
    inputs.dir(native.resolve("src"))
    inputs.files(
        native.resolve("Cargo.toml"), native.resolve("Cargo.lock"),
        native.resolve("build.sh"), native.resolve(".cargo/config.toml"),
    )
    outputs.dir(output)
    environment("MUNIA_CLOUD_DEBUG", if (variant == "debug") "1" else "0")
    val nativeDiagnostics = variant == "debug" && diagnosticsLog
    inputs.property("diagnosticsLog", nativeDiagnostics)
    environment("MUNIA_DIAGNOSTICS_LOG", if (nativeDiagnostics) "1" else "0")
    environment("ANDROID_HOME", android.sdkDirectory.absolutePath)
    commandLine(native.resolve("build.sh").absolutePath, output.get().asFile.absolutePath)
}

tasks.matching { it.name == "pre${suffix}Build" }.configureEach { dependsOn(nativeTask) }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("androidx.dynamicanimation:dynamicanimation:1.1.0")
    debugImplementation("androidx.credentials:credentials:1.5.0")
    debugImplementation("androidx.credentials:credentials-play-services-auth:1.5.0")
    debugImplementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")
    debugImplementation("com.squareup.okhttp3:okhttp:4.12.1")
    implementation("org.bouncycastle:bcprov-jdk18on:1.83")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.5.4")
    testImplementation("junit:junit:4.13.2")
    testDebugImplementation("org.robolectric:robolectric:4.16.1")
    androidTestImplementation("androidx.test:runner:1.7.0")
}
