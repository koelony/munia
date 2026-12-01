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

    buildFeatures { buildConfig = true }

    sourceSets["main"].assets.srcDirs("local-jyutping", "local-shape")
    providers.gradleProperty("typingBenchmarkAssets").orNull?.let {
        sourceSets["androidTest"].assets.srcDir(file(it))
    }
    providers.gradleProperty("typingBundleAssets").orNull?.let {
        sourceSets["debug"].assets.srcDir(file(it))
    }
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("relay-jni"))

    lint {
        // The Relay bridge ships for arm64-v8a only; RelayNative reports it as unavailable elsewhere.
        disable += "ChromeOsAbiSupport"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val buildRelayJni by tasks.registering(Exec::class) {
    description = "Builds the KoelRelay JNI bridge (native/) for arm64-v8a with Cargo and the NDK."
    val native = rootProject.file("native")
    val output = layout.buildDirectory.dir("relay-jni")
    inputs.dir(native.resolve("src"))
    inputs.files(
        native.resolve("Cargo.toml"), native.resolve("Cargo.lock"),
        native.resolve("build.sh"), native.resolve(".cargo/config.toml"),
    )
    outputs.dir(output)
    environment("ANDROID_HOME", android.sdkDirectory.absolutePath)
    commandLine(native.resolve("build.sh").absolutePath, output.get().asFile.absolutePath)
}

tasks.named("preBuild") { dependsOn(buildRelayJni) }

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("org.bouncycastle:bcprov-jdk18on:1.83")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.5.4")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
}
