fn main() {
    if std::env::var_os("CARGO_FEATURE_MEDIA_NATIVE").is_none() {
        return;
    }
    let target = std::env::var("TARGET").expect("Cargo provides the target");
    let manifest = std::path::PathBuf::from(std::env::var_os("CARGO_MANIFEST_DIR").unwrap());
    let build_dir = std::env::var_os("POCKETUSB_MEDIA_BUILD_DIR")
        .map(std::path::PathBuf::from)
        .unwrap_or_else(|| manifest.join("../.tools/media"));
    let platform = if target.ends_with("android") || target.ends_with("androideabi") {
        target.as_str()
    } else {
        "host"
    };
    let libraries = build_dir.join(platform);
    let archive = libraries.join("libpocketmedia.a");
    println!("cargo:rerun-if-env-changed=POCKETUSB_MEDIA_BUILD_DIR");
    println!("cargo:rerun-if-changed={}", archive.display());
    assert!(
        archive.is_file(),
        "Build native media libraries with native/media/build.py before enabling media-native"
    );
    println!("cargo:rustc-link-search=native={}", libraries.display());
}
