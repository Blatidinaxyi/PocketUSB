$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot
$cache = Join-Path $PSScriptRoot '.tools'
New-Item -ItemType Directory -Force $cache | Out-Null
Start-Transcript -Path (Join-Path $PSScriptRoot 'build-local.log') -Force
function Fetch($url, $filename) {
    Write-Host "Downloading $filename"
    $target = Join-Path $cache $filename
    if (!(Test-Path -LiteralPath $target)) {
        Invoke-WebRequest -UseBasicParsing -Uri $url -OutFile "$target.part" -TimeoutSec 300
        Move-Item -LiteralPath "$target.part" -Destination $target -Force
    }
    return $target
}
function Run($program, [string[]]$arguments) {
    & $program @arguments
    if ($LASTEXITCODE -ne 0) { throw "$program exited with $LASTEXITCODE" }
}
try {
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    $env:JAVA_HOME = Join-Path $cache 'jdk'
    if (!(Test-Path "$env:JAVA_HOME/bin/java.exe")) {
        $zip = Fetch 'https://aka.ms/download-jdk/microsoft-jdk-17-windows-x64.zip' 'jdk17.zip'
        New-Item -ItemType Directory -Force $env:JAVA_HOME | Out-Null
        Run tar.exe @('-xf',$zip,'--strip-components','1','-C',$env:JAVA_HOME)
    }
    $env:Path = "$env:JAVA_HOME\bin;$env:Path"
    $env:ANDROID_HOME = Join-Path $cache 'sdk'
    $env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
    $sdktools = Join-Path $env:ANDROID_HOME 'cmdline-tools/latest'
    $manager = Join-Path $sdktools 'bin/sdkmanager.bat'
    if (!(Test-Path $manager)) {
        $zip = Fetch 'https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip' 'sdk-tools.zip'
        New-Item -ItemType Directory -Force $sdktools | Out-Null
        Run tar.exe @('-xf',$zip,'--strip-components','1','-C',$sdktools)
    }
    $ndk = '27.2.12479018'
    Run $manager @("--sdk_root=$env:ANDROID_HOME",'platforms;android-35','build-tools;35.0.0',"ndk;$ndk",'platform-tools')
    $clang = Join-Path $env:ANDROID_HOME "ndk/$ndk/toolchains/llvm/prebuilt/windows-x86_64/bin/clang.exe"
    if (!(Test-Path $clang)) { throw 'Android NDK missing. Review the SDK license prompt and retry.' }
    $env:RUSTUP_HOME = Join-Path $cache 'rustup'
    $env:CARGO_HOME = Join-Path $cache 'cargo'
    $env:Path = "$env:CARGO_HOME\bin;$env:Path"
    $rustup = Join-Path $env:CARGO_HOME 'bin/rustup.exe'
    $hostToolchain = 'stable-x86_64-pc-windows-gnu'
    if (!(Test-Path $rustup)) {
        $installer = Fetch 'https://static.rust-lang.org/rustup/dist/x86_64-pc-windows-gnu/rustup-init.exe' 'rustup-init.exe'
        Run $installer @('-y','--no-modify-path','--profile','minimal','--default-host','x86_64-pc-windows-gnu','--default-toolchain',$hostToolchain)
    }
    $targets = @(
        @{ Rust = 'aarch64-linux-android'; Ndk = 'aarch64-linux-android26'; Abi = 'arm64-v8a' },
        @{ Rust = 'armv7-linux-androideabi'; Ndk = 'armv7a-linux-androideabi26'; Abi = 'armeabi-v7a' }
    )
    Run $rustup (@('target','add','--toolchain',$hostToolchain) + @($targets | ForEach-Object { $_.Rust }))
    foreach ($target in $targets) {
        $envPrefix = 'CARGO_TARGET_' + $target.Rust.ToUpperInvariant().Replace('-', '_')
        Set-Item -LiteralPath "Env:${envPrefix}_LINKER" -Value $clang
        Set-Item -LiteralPath "Env:${envPrefix}_RUSTFLAGS" -Value "-C link-arg=--target=$($target.Ndk) -C link-arg=-no-canonical-prefixes -C link-arg=-Wl,-z,max-page-size=16384"
        Run cargo.exe @("+$hostToolchain",'build','--locked','--manifest-path','native/Cargo.toml','--target',$target.Rust,'--release')
        $jni = "app/src/main/jniLibs/$($target.Abi)"
        New-Item -ItemType Directory -Force $jni | Out-Null
        Copy-Item "native/target/$($target.Rust)/release/pocketusb-engine" "$jni/libpocketusb.so" -Force
    }

    $gradle = Join-Path $cache 'gradle-8.9/bin/gradle.bat'
    if (!(Test-Path $gradle)) {
        $zip = Fetch 'https://downloads.gradle.org/distributions/gradle-8.9-bin.zip' 'gradle-8.9.zip'
        Run tar.exe @('-xf',$zip,'-C',$cache)
    }
    $env:GRADLE_USER_HOME = Join-Path $cache 'gradle-cache'
    Run $gradle @('--no-daemon',':app:testDebugUnitTest',':app:assembleDebug')
    $apk = 'app/build/outputs/apk/debug/app-debug.apk'
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $archive = [IO.Compression.ZipFile]::OpenRead((Resolve-Path $apk).Path)
    try {
        foreach ($target in $targets) {
            $entry = $archive.GetEntry("lib/$($target.Abi)/libpocketusb.so")
            if (!$entry -or $entry.Length -eq 0) { throw "Missing $($target.Abi) engine in APK" }
        }
    } finally { $archive.Dispose() }
    Copy-Item $apk 'PocketUSB-debug.apk' -Force
    Write-Host "APK ready: $PSScriptRoot\PocketUSB-debug.apk"
} catch {
    Write-Host "Build failed: $_" -ForegroundColor Red
    exit 1
} finally { Stop-Transcript }
