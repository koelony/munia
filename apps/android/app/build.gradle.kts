import com.android.build.api.artifact.SingleArtifact
import java.net.URI
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.zip.ZipFile

plugins {
    id("com.android.application") version "8.12.0"
    id("org.jetbrains.kotlin.android") version "2.1.20"
}

abstract class BundleDictionaries : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val catalogue: DirectoryProperty

    @get:OutputDirectory
    abstract val destination: DirectoryProperty

    @TaskAction
    fun bundle() {
        val target = destination.dir("dictionaries").get().asFile
        target.mkdirs()
        for (name in listOf("hk-places.json", "hk-mtr.json", "tech-terms.json", "README.md")) {
            catalogue.file(name).get().asFile.copyTo(target.resolve(name), overwrite = true)
        }
    }
}

val bundleDictionaries = tasks.register<BundleDictionaries>("bundleDictionaries") {
    catalogue.set(rootProject.layout.projectDirectory.dir("../../presets/dictionaries"))
    destination.set(layout.buildDirectory.dir("generated/assets/dictionaries"))
}

/** The speech detector's network and feature scales are the desktop app's own files. */
abstract class BundleSpeechDetector : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val model: DirectoryProperty

    @get:OutputDirectory
    abstract val destination: DirectoryProperty

    @TaskAction
    fun bundle() {
        val target = destination.dir("speech-detector").get().asFile
        for (name in listOf("firered_aed_int8.onnx", "cmvn.json")) {
            model.file(name).get().asFile.copyTo(target.resolve(name), overwrite = true)
        }
    }
}

val bundleSpeechDetector = tasks.register<BundleSpeechDetector>("bundleSpeechDetector") {
    model.set(rootProject.layout.projectDirectory.dir("../desktop/src-tauri/assets/mvad"))
    destination.set(layout.buildDirectory.dir("generated/assets/speechDetector"))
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

val isolatedCloudApp = providers.gradleProperty("isolatedCloudApp").orNull == "true"
val cloudIntegration = providers.gradleProperty("cloudIntegration").orNull
    ?.let { it.toBooleanStrict() } ?: isolatedCloudApp
val koelRelayCa = if (cloudIntegration) {
    koelSetting("KOEL_RELAY_CA").orNull?.takeIf { it.isNotBlank() }?.let { file(it) }
} else null
val bundleKoelRelayCa = tasks.register<BundleKoelRelayCa>("bundleKoelRelayCa") {
    if (koelRelayCa != null) certificate.set(koelRelayCa)
    outputDirectory.set(layout.buildDirectory.dir("generated/res/koelRelayCa"))
}
// Release builds trust only the public WebPKI roots, so their relay CA resource is always empty.
val emptyKoelRelayCa = tasks.register<BundleKoelRelayCa>("emptyKoelRelayCa") {
    outputDirectory.set(layout.buildDirectory.dir("generated/res/emptyKoelRelayCa"))
}

val diagnosticsLog = providers.gradleProperty("diagnosticsLog").orNull == "true"
// Release builds include Koel Cloud only for a named hosted environment, so they never fall back
// to dev origins. Only staging releases may carry diagnostics.
val koelEnvironment = providers.gradleProperty("koelEnvironment").orNull?.also {
    require(it in setOf("staging", "production")) { "koelEnvironment must be staging or production." }
}
require(!(diagnosticsLog && koelEnvironment == "production")) {
    "Production builds never include diagnostics. Leave out -PdiagnosticsLog."
}
// The services and the app identity are separate switches. koelEnvironment picks the services.
// appIdentity picks the release package and name: `staging` is Munia Staging
// (dev.munia.android.staging, the default for staging) and `munia` is Munia (dev.munia.android,
// the default otherwise). Munia's first closed test on Google Play runs Munia against staging.
val appIdentity = providers.gradleProperty("appIdentity").orNull?.also {
    require(it in setOf("munia", "staging")) { "appIdentity must be munia or staging." }
} ?: if (koelEnvironment == "staging") "staging" else "munia"
require(appIdentity == "munia" || koelEnvironment == "staging") {
    "Munia Staging uses only the staging services. Build appIdentity=staging with -PkoelEnvironment=staging."
}
// Every Cloud build that isn't on production names its service in About.
val serviceEnvironment = koelEnvironment ?: "dev"
val releaseCloud = cloudIntegration && koelEnvironment != null
require(!(releaseCloud && koelRelayCa != null)) {
    "KOEL_RELAY_CA is for debug builds against a private relay. Hosted builds use public TLS."
}
fun cloudIn(buildType: String?) = cloudIntegration && (buildType == "debug" || releaseCloud)
fun diagnosticsIn(buildType: String?) = diagnosticsLog && (buildType == "debug" || releaseCloud)
fun serviceLabelIn(buildType: String?) = cloudIn(buildType) && serviceEnvironment != "production"
val defaultApiOrigin = when (koelEnvironment) {
    "staging" -> "https://api-staging.koelony.com"
    "production" -> "https://api.koelony.com"
    else -> "https://api-dev.koelony.com"
}
// The Worker verifies Google ID tokens against the web clients it accepts, so each hosted build
// names one. Only dev has a built-in default.
val devGoogleWebClientId = "387296637240-ntfkl0c6bep5ddqilkltihushg5dfb28.apps.googleusercontent.com"
val googleWebClientId = koelSetting("KOEL_GOOGLE_WEB_CLIENT_ID").orNull?.trim()?.takeIf { it.isNotEmpty() }
    ?: if (koelEnvironment == null) devGoogleWebClientId else null
require(!cloudIntegration || koelEnvironment == null || googleWebClientId != null) {
    "Set KOEL_GOOGLE_WEB_CLIENT_ID to the $koelEnvironment Google web client for Koel Cloud builds."
}
require(googleWebClientId == null || Regex("^[0-9]+-[a-z0-9]+\\.apps\\.googleusercontent\\.com$").matches(googleWebClientId)) {
    "KOEL_GOOGLE_WEB_CLIENT_ID must be a Google OAuth client ID."
}
// Google registers each package and signing certificate pair in one Cloud project. Munia's
// release clients are in the production project at every stage, even while it tests against
// staging. Munia Staging's are in the dev and staging project. The web client must come from
// the same project, or Google sign-in fails on the device.
if (releaseCloud) {
    val devProject = googleWebClientId?.substringBefore('-') == devGoogleWebClientId.substringBefore('-')
    require(devProject == (appIdentity == "staging")) {
        if (devProject) "Munia signs in through the production Google Cloud project. Set KOEL_GOOGLE_WEB_CLIENT_ID to its web client."
        else "Munia Staging signs in through the dev and staging Google Cloud project. Set KOEL_GOOGLE_WEB_CLIENT_ID to the staging web client."
    }
}
val defaultRelayOrigin = when (koelEnvironment) {
    "staging" -> "https://relay-staging.koelony.com"
    "production" -> "https://relay.koelony.com"
    else -> "https://relay-dev.koelony.com"
}

// Where people get the build: `ghos` is the open-source APK from GitHub (the default) and
// `google-play` is the bundle for Google Play. The app reads it through Distribution.kt.
val distribution = providers.gradleProperty("distribution").getOrElse("ghos").also {
    require(it in setOf("ghos", "google-play")) { "distribution must be ghos or google-play." }
}
gradle.taskGraph.whenReady {
    require(distribution == "google-play" || allTasks.none { it.name in setOf("bundleRelease", "bundleDebug") }) {
        "App bundles are for Google Play. Add -Pdistribution=google-play."
    }
}
val accountSite = koelOrigin("KOEL_APP_URL", when (koelEnvironment) {
    "staging" -> "https://app-staging.koelony.com"
    "production" -> "https://app.koelony.com"
    else -> "https://app-dev.koelony.com"
})
// Names the newest Android release and the oldest one still supported. Only production builds of
// Munia check it. A debug build can point it at a test file.
fun updateUrlIn(buildType: String): String = when {
    !cloudIn(buildType) -> ""
    buildType == "debug" -> koelSetting("MUNIA_UPDATE_URL").getOrElse("")
    koelEnvironment == "production" -> "https://koelony.com/munia/android.json"
    else -> ""
}
// Every Cloud build links here: Google Play asks apps to offer account deletion.
val deleteAccountUrl = if (cloudIntegration) "$accountSite/delete-account" else ""
// Google Play doesn't allow a link to a payment page outside Play, so its builds don't contain one.
val planUrl = if (cloudIntegration && distribution == "ghos") "$accountSite/account" else ""

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(bundleDictionaries, BundleDictionaries::destination)
        variant.sources.assets?.addGeneratedSourceDirectory(bundleSpeechDetector, BundleSpeechDetector::destination)
        val expectsCloud = cloudIn(variant.buildType)
        if (expectsCloud) {
            variant.sources.manifests.addStaticManifestFile("src/cloudIntegration/AndroidManifest.xml")
        }
        if (expectsCloud && variant.buildType == "debug") {
            variant.sources.manifests.addStaticManifestFile("src/cloudIntegrationDebug/AndroidManifest.xml")
        }
        val apkDirectory = variant.artifacts.get(SingleArtifact.APK)
        val expectsDiagnostics = diagnosticsIn(variant.buildType)
        val expectsServiceLabel = serviceLabelIn(variant.buildType)
        val variantTaskName = variant.name.replaceFirstChar { it.uppercase() }
        tasks.register("verify" + variantTaskName + "DiagnosticsPackaging") {
            description = "Checks APK contents for diagnostics, Relay, floating bubble services and the service label."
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
                        val relayBridge = "lib/arm64-v8a/librelay_jni.so"
                        check((zip.getEntry(relayBridge) != null) == expectsCloud) {
                            "Unexpected Relay bridge in " + apk.name + " (expected=$expectsCloud)"
                        }
                        for (entry in listOf(
                            "dev.munia.android.MuniaFloatingService",
                            "dev.munia.android.FloatingMicForegroundService",
                            "android.permission.FOREGROUND_SERVICE_MICROPHONE",
                            "android.permission.RECORD_AUDIO",
                        )) {
                            check(contains("AndroidManifest.xml", entry) == expectsCloud) {
                                "Unexpected manifest entry $entry in ${apk.name} (expected=$expectsCloud)"
                            }
                        }
                        val containsNativeSink = contains(relayBridge,
                            "Java_dev_munia_android_DiagnosticsBridge_registerNativeLog")
                        check(listOf(containsStore, containsProvider, containsUi, containsReplay).all { it == expectsDiagnostics } &&
                            containsNativeSink == (expectsDiagnostics && expectsCloud)) {
                            "Unexpected diagnostics in " + apk.name +
                                " (expected=$expectsDiagnostics code=$containsStore provider=$containsProvider ui=$containsUi replay=$containsReplay native=$containsNativeSink)"
                        }
                        val containsPlayUpdates = zip.entries().asSequence()
                            .filter { it.name.startsWith("classes") && it.name.endsWith(".dex") }
                            .any { contains(it.name, "Lcom/google/android/play/core/appupdate/AppUpdateManager;") }
                        check(containsPlayUpdates == (distribution == "google-play")) {
                            "Unexpected Google Play update library in " + apk.name + " (distribution=$distribution)"
                        }
                        // Production builds don't ship the service label's code or strings at all.
                        val containsServiceLabel = contains("resources.arsc", "service_label_staging")
                        check(containsServiceLabel == expectsServiceLabel) {
                            "Unexpected service label in " + apk.name + " (expected=$expectsServiceLabel)"
                        }
                        logger.lifecycle(apk.name + " diagnostics enabled=" + expectsDiagnostics +
                            " service label=" + expectsServiceLabel)
                    }
                }
            }
        }
    }
    onVariants(selector().withBuildType("debug")) { variant ->
        if (cloudIntegration) {
            variant.sources.res?.addGeneratedSourceDirectory(bundleKoelRelayCa, BundleKoelRelayCa::outputDirectory)
        }
        if (diagnosticsLog) variant.sources.manifests.addStaticManifestFile("src/diagnosticsLog/AndroidManifest.xml")
    }
    onVariants(selector().withBuildType("release")) { variant ->
        // Keep defaultConfig as the source version for preflight and for debug builds.
        val code = koelSetting("MUNIA_ANDROID_VERSION_CODE").map { raw ->
            raw.toIntOrNull()?.takeIf { it in 1..2_100_000_000 && it.toString() == raw }
                ?: throw GradleException("MUNIA_ANDROID_VERSION_CODE must be an integer from 1 to 2100000000.")
        }
        val name = koelSetting("MUNIA_ANDROID_VERSION_NAME").map { raw ->
            require(Regex("""(0|[1-9][0-9]*)([.](0|[1-9][0-9]*)){2}""").matches(raw)) {
                "MUNIA_ANDROID_VERSION_NAME must be X.Y.Z."
            }
            raw
        }
        variant.outputs.forEach { output ->
            if (code.isPresent) output.versionCode.set(code)
            if (name.isPresent) output.versionName.set(name)
        }
        if (cloudIn("release")) {
            variant.sources.res?.addGeneratedSourceDirectory(emptyKoelRelayCa, BundleKoelRelayCa::outputDirectory)
        }
        if (diagnosticsIn("release")) {
            variant.sources.manifests.addStaticManifestFile("src/diagnosticsLog/AndroidManifest.xml")
        }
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
        versionName = "0.2.3"
        buildConfigField("boolean", "CLOUD_INTEGRATION", "false")
        buildConfigField("boolean", "DIAGNOSTICS_LOG", "false")
        buildConfigField("String", "DISTRIBUTION", "\"$distribution\"")
        buildConfigField("String", "PLAN_URL", "\"$planUrl\"")
        buildConfigField("String", "DELETE_ACCOUNT_URL", "\"$deleteAccountUrl\"")
        manifestPlaceholders["appLabel"] = "Munia"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The KoelRelay JNI bridge is built for 64-bit ARM phones and Apple Silicon emulators.
        ndk { abiFilters += "arm64-v8a" }
    }

    // Munia Dev and Munia Staging install next to Munia. Their names and dark icons tell them apart.
    fun testApp(buildType: String, suffix: String, label: String) {
        buildTypes.getByName(buildType) {
            applicationIdSuffix = suffix
            manifestPlaceholders["appLabel"] = label
        }
        sourceSets[buildType].res.srcDir("src/testApp/res")
    }
    if (isolatedCloudApp) testApp("debug", ".clouddev", "Munia Dev")
    // Munia Staging is a separate app with its own data, sign-in and Google client registration.
    // dev.munia.android is the app on Google Play's closed and public tracks.
    if (appIdentity == "staging") testApp("release", ".staging", "Munia Staging")

    listOf("debug", "release").forEach { type ->
        buildTypes.getByName(type) {
            val cloud = cloudIn(type)
            val debug = type == "debug"
            buildConfigField("boolean", "DIAGNOSTICS_LOG", diagnosticsIn(type).toString())
            buildConfigField("boolean", "CLOUD_INTEGRATION", cloud.toString())
            buildConfigField("String", "UPDATE_URL", "\"${updateUrlIn(type)}\"")
            if (cloud) {
                // Test logins, emulator HTTP and a private relay CA exist only in debug builds.
                val agentTestLogin = debug && providers.gradleProperty("agentTestLogin").orNull == "true"
                val koelApiUrl = koelOrigin("KOEL_API_URL", defaultApiOrigin, allowEmulatorHttp = debug)
                val koelRelayUrl = koelOrigin("KOEL_RELAY_URL", defaultRelayOrigin)
                buildConfigField("boolean", "AGENT_TEST_LOGIN", agentTestLogin.toString())
                buildConfigField("String", "KOEL_ENVIRONMENT", "\"$serviceEnvironment\"")
                buildConfigField("String", "KOEL_API_URL", "\"$koelApiUrl\"")
                buildConfigField("String", "KOEL_RELAY_URL", "\"$koelRelayUrl\"")
                buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", "\"$googleWebClientId\"")
                buildConfigField("boolean", "KOEL_RELAY_CA", (debug && koelRelayCa != null).toString())
            }
        }
    }

    buildFeatures { buildConfig = true }
    testOptions.unitTests.isIncludeAndroidResources = true
    // Desktop's recordings and reference values, which the speech detector must match here too.
    sourceSets["test"].resources.srcDir(rootProject.file("../desktop/src-tauri/tests/fixtures/mvad"))
    sourceSets["test"].resources.srcDir(rootProject.file("../desktop/src-tauri/assets/mvad"))

    listOf("debug", "release").forEach { variant ->
        val hooks = if (diagnosticsIn(variant)) "diagnosticsLog" else "standard"
        sourceSets[variant].java.srcDir("src/$hooks/java")
        if (hooks == "diagnosticsLog") sourceSets[variant].res.srcDir("src/$hooks/res")
        val integration = if (cloudIn(variant)) "cloudIntegration" else "cloudIntegrationOff"
        sourceSets[variant].java.srcDir("src/$integration/java")
        val store = if (distribution == "google-play") "googlePlay" else "otherStores"
        sourceSets[variant].java.srcDir("src/$store/java")
        val label = if (serviceLabelIn(variant)) "serviceLabel" else "serviceLabelOff"
        sourceSets[variant].java.srcDir("src/$label/java")
        if (serviceLabelIn(variant)) sourceSets[variant].res.srcDir("src/serviceLabel/res")
    }
    if (cloudIntegration) {
        sourceSets["debug"].res.srcDir("src/cloudIntegration/res")
        sourceSets["debug"].jniLibs.srcDir(layout.buildDirectory.dir("relay-jni/debug"))
        sourceSets["testDebug"].java.srcDir("src/testDebugCloudIntegration/java")
        sourceSets["androidTest"].java.srcDir("src/androidTestCloudIntegration/java")
    }
    if (releaseCloud) {
        sourceSets["release"].res.srcDir("src/cloudIntegration/res")
        sourceSets["release"].jniLibs.srcDir(layout.buildDirectory.dir("relay-jni/release"))
    }

    if (distribution == "google-play") sourceSets["testDebug"].java.srcDir("src/testGooglePlay/java")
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

listOf("debug", "release").filter { cloudIn(it) }.forEach { type ->
    val name = type.replaceFirstChar { it.uppercase() }
    val diagnostics = diagnosticsIn(type)
    val buildRelayJni = tasks.register<Exec>("buildRelayJni$name") {
        description = "Builds the KoelRelay JNI bridge (native/) for arm64-v8a with Cargo and the NDK."
        val native = rootProject.file("native")
        val output = layout.buildDirectory.dir("relay-jni/$type")
        inputs.dir(native.resolve("src"))
        inputs.files(
            native.resolve("Cargo.toml"), native.resolve("Cargo.lock"),
            native.resolve("build.sh"), native.resolve(".cargo/config.toml"),
        )
        outputs.dir(output)
        inputs.property("diagnosticsLog", diagnostics)
        environment("MUNIA_DIAGNOSTICS_LOG", if (diagnostics) "1" else "0")
        environment("ANDROID_HOME", android.sdkDirectory.absolutePath)
        commandLine(native.resolve("build.sh").absolutePath, output.get().asFile.absolutePath)
    }
    tasks.matching { it.name == "pre${name}Build" }.configureEach { dependsOn(buildRelayJni) }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    listOf("debug", "release").forEach { type ->
        if (diagnosticsIn(type)) {
            // Diagnostics sharing uses the FileProvider overload that accepts a display name.
            add("${type}Implementation", "androidx.core:core:1.15.0")
        }
        if (cloudIn(type)) {
            add("${type}Implementation", "androidx.credentials:credentials:1.5.0")
            add("${type}Implementation", "androidx.credentials:credentials-play-services-auth:1.5.0")
            add("${type}Implementation", "com.google.android.libraries.identity.googleid:googleid:1.1.1")
            add("${type}Implementation", "com.squareup.okhttp3:okhttp:4.12.1")
            add("${type}Implementation", "com.google.zxing:core:3.5.4")
            add("${type}Implementation", "com.journeyapps:zxing-android-embedded:4.3.0")
        }
    }
    if (cloudIntegration) testDebugImplementation("com.squareup.okhttp3:mockwebserver:4.12.1")
    // Google's own library, so only the Google Play build has it.
    if (distribution == "google-play") implementation("com.google.android.play:app-update:2.1.0")
    implementation("androidx.dynamicanimation:dynamicanimation:1.1.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.83")
    testImplementation("junit:junit:4.13.2")
    testDebugImplementation("org.robolectric:robolectric:4.16.1")
    androidTestImplementation("androidx.test:runner:1.7.0")
}
