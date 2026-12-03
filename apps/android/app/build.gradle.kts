plugins {
    id("com.android.application") version "8.12.0"
    id("org.jetbrains.kotlin.android") version "2.1.20"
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
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // The KoelRelay JNI bridge is built for 64-bit ARM phones and Apple Silicon emulators.
        ndk { abiFilters += "arm64-v8a" }
    }

    if (providers.gradleProperty("isolatedCloudApp").isPresent) {
        buildTypes.getByName("debug") { applicationIdSuffix = ".clouddev" }
    }

    val agentTestLogin = providers.gradleProperty("agentTestLogin").orNull == "true"
    buildTypes.getByName("debug") {
        buildConfigField("boolean", "AGENT_TEST_LOGIN", agentTestLogin.toString())
    }

    buildFeatures { buildConfig = true }

    listOf("debug", "release").forEach { variant ->
        sourceSets[variant].jniLibs.srcDir(layout.buildDirectory.dir("relay-jni/$variant"))
    }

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
    environment("ANDROID_HOME", android.sdkDirectory.absolutePath)
    commandLine(native.resolve("build.sh").absolutePath, output.get().asFile.absolutePath)
}

tasks.matching { it.name == "pre${suffix}Build" }.configureEach { dependsOn(nativeTask) }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    debugImplementation("androidx.credentials:credentials:1.5.0")
    debugImplementation("androidx.credentials:credentials-play-services-auth:1.5.0")
    debugImplementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")
    implementation("org.bouncycastle:bcprov-jdk18on:1.83")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.5.4")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
}
