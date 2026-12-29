// Read the same product names and identifiers as the bundle step. Direct Cargo
// tests also need the chosen identity, even without the Tauri CLI's TAURI_CONFIG.
fn desktop_flavor() {
    let staging = cfg!(feature = "cloud-staging");
    let production = cfg!(feature = "cloud-production");
    let relay_dev = cfg!(feature = "relay-dev");
    let dev = cfg!(feature = "dev-build");
    assert!(!(staging && production), "Choose one Cloud environment");
    if staging || production {
        assert!(
            !dev && !cfg!(feature = "relay-poc") && !cfg!(feature = "devtools"),
            "Hosted releases cannot include development features"
        );
    } else if cfg!(feature = "cloud-integration") {
        assert!(
            std::env::var("PROFILE").as_deref() != Ok("release"),
            "Choose cloud-staging or cloud-production for a Cloud release"
        );
    }

    let config = if relay_dev {
        let dev_config: serde_json::Value =
            serde_json::from_str(include_str!("tauri.dev-build.conf.json")).unwrap();
        println!(
            "cargo:rustc-env=MUNIA_DEV_NAME={}",
            dev_config["productName"].as_str().unwrap()
        );
        include_str!("tauri.relay-dev.conf.json")
    } else if staging {
        include_str!("tauri.staging.conf.json")
    } else if dev {
        include_str!("tauri.dev-build.conf.json")
    } else {
        include_str!("tauri.conf.json")
    };
    let identity: serde_json::Value = serde_json::from_str(config).unwrap();
    for (key, field) in [("APP_NAME", "productName"), ("BUNDLE_ID", "identifier")] {
        println!(
            "cargo:rustc-env=MUNIA_{key}={}",
            identity[field].as_str().unwrap()
        );
    }

    if !cfg!(feature = "cloud-integration") {
        return;
    }
    let environment = if staging {
        "staging"
    } else if production {
        "production"
    } else {
        "dev"
    };
    // Only the selected public client ID belongs in the native browser flow.
    // The matching secret stays on the account service.
    const DEV_CLIENT: &str =
        "387296637240-t7npao8l5s3i9h7bm6v9ogli1m4up01t.apps.googleusercontent.com";
    const STAGING_CLIENT: &str =
        "387296637240-iqilu1q2ektgv815rhlo3kglrc4ff3c3.apps.googleusercontent.com";
    let client = if production {
        const KEY: &str = "KOEL_GOOGLE_DESKTOP_CLIENT_ID_PRODUCTION";
        println!("cargo:rerun-if-env-changed={KEY}");
        let value = std::env::var(KEY).unwrap_or_default();
        let value = value.trim();
        if !value.is_empty() || std::env::var("PROFILE").as_deref() == Ok("release") {
            assert!(
                value != DEV_CLIENT
                    && value != STAGING_CLIENT
                    && value
                        .strip_suffix(".apps.googleusercontent.com")
                        .is_some_and(|id| {
                            !id.is_empty()
                                && id.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'-')
                        }),
                "Set {KEY} to a dedicated production desktop client ID"
            );
        }
        value.to_owned()
    } else if staging {
        STAGING_CLIENT.to_owned()
    } else {
        DEV_CLIENT.to_owned()
    };
    println!("cargo:rustc-env=MUNIA_GOOGLE_DESKTOP_CLIENT_ID={client}");
    let origins: serde_json::Value =
        serde_json::from_str(include_str!("../cloud-origins.json")).unwrap();
    let defaults = &origins[environment];
    for (name, value) in defaults.as_object().unwrap() {
        println!("cargo:rerun-if-env-changed={name}");
        let origin = value.as_str().unwrap();
        assert!(origin.starts_with("https://"));
        let supplied = std::env::var(name).unwrap_or_default();
        let supplied = supplied.trim();
        if (staging || production) && !supplied.is_empty() && supplied != origin {
            panic!("{name} does not match {environment}");
        }
        // Local dev may override the relay. Google login always uses the
        // selected hosted API and never forwards a grant to a local Worker.
        if name == "VITE_KOEL_RELAY_URL" {
            let relay = if supplied.is_empty() {
                origin
            } else {
                supplied
            };
            assert!(relay.starts_with("https://"), "The relay requires HTTPS");
            println!("cargo:rustc-env=MUNIA_RELAY_URL={relay}");
        } else if name == "VITE_KOEL_API_URL" {
            println!("cargo:rustc-env=MUNIA_API_URL={origin}");
        }
    }
}

fn main() {
    desktop_flavor();
    let target_os = std::env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    let target_env = std::env::var("CARGO_CFG_TARGET_ENV").unwrap_or_default();
    if target_os == "macos" {
        let source = "src/meeting/capture/macos.m";
        println!("cargo:rerun-if-changed={source}");
        cc::Build::new()
            .file(source)
            .flag("-fobjc-arc")
            .compile("munia_meeting_audio");
        println!("cargo:rustc-link-lib=framework=CoreMedia");
        println!("cargo:rustc-link-lib=framework=Foundation");
        // Older systems should still launch Munia. Audio capture requires macOS 13.
        println!("cargo:rustc-link-arg=-Wl,-weak_framework,ScreenCaptureKit");
    }
    if target_os == "windows" && target_env == "msvc" {
        println!(
            "cargo:rustc-link-arg=/MANIFESTDEPENDENCY:type='win32' name='Microsoft.Windows.Common-Controls' version='6.0.0.0' processorArchitecture='*' publicKeyToken='6595b64144ccf1df' language='*'"
        );
    } else if target_os == "windows" && target_env == "gnu" {
        // ggml-cpu.cpp calls RegOpenKeyExA/RegQueryValueExA/RegCloseKey directly, while
        // windows-targets uses raw-dylib and omits -ladvapi32 from the GNU linker line.
        println!("cargo:rustc-link-arg=-ladvapi32");
        println!("cargo:rerun-if-env-changed=MUNIA_WIN_VULKAN_SDK");
        if let Some(sdk_dir) = std::env::var_os("MUNIA_WIN_VULKAN_SDK").filter(|v| !v.is_empty()) {
            let sdk_lib = std::path::Path::new(&sdk_dir).join("lib");
            if sdk_lib.join("libvulkan.dll.a").is_file() {
                println!("cargo:rustc-link-search=native={}", sdk_lib.display());
            }
        }
    }

    #[cfg(target_os = "macos")]
    link_clang_runtime();

    // Plan `ai-polish-setup`: the built-in AI server binary is named after the target triple
    // (`llama-server-aarch64-apple-darwin`), as Tauri external binaries are.
    println!(
        "cargo:rustc-env=MUNIA_TARGET_TRIPLE={}",
        std::env::var("TARGET").unwrap_or_default()
    );

    tauri_build::build()
}

/// Plan `quick-speech-setup`: whisper.cpp's Metal code uses Objective-C `@available(...)` checks.
/// When the app is built for an older macOS than the one it is built on (the release bundle targets
/// `minimumSystemVersion`), clang turns those checks into calls to
/// `__isPlatformVersionAtLeast`, which lives in clang's runtime library `libclang_rt.osx.a`.
/// Rust links with `-nodefaultlibs`, so that library is added here by hand.
#[cfg(target_os = "macos")]
fn link_clang_runtime() {
    let output = std::process::Command::new("cc")
        .arg("--print-runtime-dir")
        .output();
    let Ok(output) = output else {
        println!("cargo:warning=could not ask cc for the clang runtime directory");
        return;
    };
    let dir = String::from_utf8_lossy(&output.stdout).trim().to_string();
    if dir.is_empty()
        || !std::path::Path::new(&dir)
            .join("libclang_rt.osx.a")
            .is_file()
    {
        println!("cargo:warning=libclang_rt.osx.a not found in {dir:?}");
        return;
    }
    println!("cargo:rustc-link-search=native={dir}");
    println!("cargo:rustc-link-lib=static=clang_rt.osx");
}
