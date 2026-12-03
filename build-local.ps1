$ErrorActionPreference = 'Stop'
if ($PSScriptRoot -match '[^\x20-\x7e]' -and !$env:POCKETUSB_ASCII_BUILD_ROOT) {
    # Windows releases of the JDK and NDK can fail to load their runtime
    # files from a path with non-ASCII characters.
    $buildDrive = $null
    foreach ($letter in 'Z','Y','X','W','V','U','T') {
        if (Get-PSDrive -Name $letter -ErrorAction SilentlyContinue) { continue }
        & subst.exe "${letter}:" $PSScriptRoot
        if ($LASTEXITCODE -eq 0) { $buildDrive = "${letter}:"; break }
    }
    if (!$buildDrive) { throw 'No free drive letter for a temporary build path.' }
    try {
        $env:POCKETUSB_ASCII_BUILD_ROOT = "$buildDrive\"
        $mappedScript = Join-Path $env:POCKETUSB_ASCII_BUILD_ROOT 'build-local.ps1'
        & "$PSHOME\powershell.exe" -NoProfile -ExecutionPolicy Bypass -File $mappedScript
        $buildStatus = $LASTEXITCODE
    } finally {
        Remove-Item Env:POCKETUSB_ASCII_BUILD_ROOT
        & subst.exe $buildDrive /D
    }
    exit $buildStatus
}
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
    $ndkPath = Join-Path $env:ANDROID_HOME "ndk/$ndk"
    $ndkBin = Join-Path $ndkPath 'toolchains/llvm/prebuilt/windows-x86_64/bin'
    $clang = Join-Path $ndkBin 'clang.exe'
    if (!(Test-Path $clang) -or !(Test-Path "$env:ANDROID_HOME/platforms/android-35/android.jar") -or
        !(Test-Path "$env:ANDROID_HOME/build-tools/35.0.0/aapt2.exe")) {
        Run $manager @("--sdk_root=$env:ANDROID_HOME",'platforms;android-35','build-tools;35.0.0',"ndk;$ndk",'platform-tools')
    }
    if (!(Test-Path $clang)) { throw 'Android NDK missing. Review the SDK license prompt and retry.' }
    if (!(Get-Command py.exe -ErrorAction SilentlyContinue)) {
        throw 'Install Python 3.12 or newer from python.org with the Windows Python launcher (py.exe).'
    }
    $pythonPath = & py.exe -3 -c 'import sys; assert sys.version_info >= (3, 12); print(sys.executable)'
    if ($LASTEXITCODE -ne 0) { throw 'Python 3.12 or newer is required.' }
    Run $pythonPath @('native/media/build.py','--ndk',$ndkPath)
    $env:RUSTUP_HOME = Join-Path $cache 'rustup'
    $env:CARGO_HOME = Join-Path $cache 'cargo'
    $env:Path = "$env:CARGO_HOME\bin;$env:Path"
    $rustup = Join-Path $env:CARGO_HOME 'bin/rustup.exe'
    $hostToolchain = 'stable-x86_64-pc-windows-gnu'
    if (!(Test-Path $rustup)) {
        $installer = Fetch 'https://static.rust-lang.org/rustup/dist/x86_64-pc-windows-gnu/rustup-init.exe' 'rustup-init.exe'
        Run $installer @('-y','--no-modify-path','--profile','minimal','--default-host','x86_64-pc-windows-gnu','--default-toolchain',$hostToolchain)
    }
    $rustLib = & rustc.exe "+$hostToolchain" --print target-libdir
    if ($LASTEXITCODE -ne 0) { throw 'Rust host toolchain is missing.' }
    $hostTools = Join-Path $cache 'rust-host-link'
    New-Item -ItemType Directory -Force $hostTools | Out-Null
    $env:POCKETUSB_HOST_LLD = Join-Path $ndkBin 'ld.lld.exe'
    $env:POCKETUSB_HOST_RUST_LIB = Join-Path $rustLib 'self-contained'
    $env:POCKETUSB_BUILD_PYTHON = $pythonPath
    $env:POCKETUSB_HOST_LINK_SCRIPT = Join-Path $PSScriptRoot 'native/media/windows-rust-link.py'
    $env:CARGO_TARGET_X86_64_PC_WINDOWS_GNU_LINKER = Join-Path $hostTools 'link.cmd'
    Set-Content -Encoding ascii -LiteralPath $env:CARGO_TARGET_X86_64_PC_WINDOWS_GNU_LINKER -Value '@"%POCKETUSB_BUILD_PYTHON%" "%POCKETUSB_HOST_LINK_SCRIPT%" %*'
    Copy-Item (Join-Path $ndkBin 'llvm-dlltool.exe') (Join-Path $hostTools 'dlltool.exe') -Force
    $env:Path = "$hostTools;$ndkBin;$env:Path"
    $targets = @(
        @{ Rust = 'aarch64-linux-android'; Ndk = 'aarch64-linux-android26'; Abi = 'arm64-v8a'; Runtime = 'aarch64' },
        @{ Rust = 'armv7-linux-androideabi'; Ndk = 'armv7a-linux-androideabi26'; Abi = 'armeabi-v7a'; Runtime = 'arm' }
    )
    Run $rustup (@('target','add','--toolchain',$hostToolchain) + @($targets | ForEach-Object { $_.Rust }))
    Run cargo.exe @("+$hostToolchain",'test','--lib','--locked','--manifest-path','native/Cargo.toml')
    foreach ($target in $targets) {
        $envPrefix = 'CARGO_TARGET_' + $target.Rust.ToUpperInvariant().Replace('-', '_')
        Set-Item -LiteralPath "Env:${envPrefix}_LINKER" -Value $clang
        # Clang 18 for Windows can miss the bundled unwind library when its
        # installation directory contains Unicode characters.
        $runtime = Join-Path $ndkBin "../lib/clang/18/lib/linux/$($target.Runtime)"
        $env:CARGO_ENCODED_RUSTFLAGS = @('-C',"link-arg=--target=$($target.Ndk)",
            '-C','link-arg=-no-canonical-prefixes','-C','link-arg=-Wl,-z,max-page-size=16384',
            '-L',"native=$runtime") -join [char]31
        Run cargo.exe @("+$hostToolchain",'build','--locked','--manifest-path','native/Cargo.toml',
            '--features','media-native','--target',$target.Rust,'--release')
        $jni = "app/src/main/jniLibs/$($target.Abi)"
        New-Item -ItemType Directory -Force $jni | Out-Null
        Copy-Item "native/target/$($target.Rust)/release/pocketusb-engine" "$jni/libpocketusb.so" -Force
        Copy-Item "native/target/$($target.Rust)/release/pocketusb-windows" "$jni/libpocketusb_windows.so" -Force
    }
    Remove-Item Env:CARGO_ENCODED_RUSTFLAGS

    $gradle = Join-Path $cache 'gradle-8.9/bin/gradle.bat'
    if (!(Test-Path $gradle)) {
        $zip = Fetch 'https://downloads.gradle.org/distributions/gradle-8.9-bin.zip' 'gradle-8.9.zip'
        Run tar.exe @('-xf',$zip,'-C',$cache)
    }
    $env:GRADLE_USER_HOME = Join-Path $cache 'gradle-cache'
    Run $gradle @('--no-daemon',':app:testDebugUnitTest',':app:assembleDebug')
    $apk = 'app/build/outputs/apk/debug/app-universal-debug.apk'
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $archive = [IO.Compression.ZipFile]::OpenRead((Resolve-Path $apk).Path)
    try {
        foreach ($target in $targets) {
            foreach ($binary in @('libpocketusb.so','libpocketusb_windows.so')) {
                $entry = $archive.GetEntry("lib/$($target.Abi)/$binary")
                if (!$entry -or $entry.Length -eq 0) { throw "Missing $($target.Abi) $binary in APK" }
            }
        }
    } finally { $archive.Dispose() }
    Copy-Item $apk 'PocketUSB-debug.apk' -Force
    Write-Host "APK ready: $PSScriptRoot\PocketUSB-debug.apk"
} catch {
    Write-Host "Build failed: $_" -ForegroundColor Red
    exit 1
} finally { Stop-Transcript }
