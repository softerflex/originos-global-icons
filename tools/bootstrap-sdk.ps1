[CmdletBinding()]
param()

$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"

$ProjectRoot = Split-Path -Parent $PSScriptRoot
$ToolchainRoot = Join-Path $env:LOCALAPPDATA "OriginOSGlobalIconsToolchain"
$JdkDir = Join-Path $ToolchainRoot "jdk-17"
$AndroidSdkDir = Join-Path $env:LOCALAPPDATA "Android\Sdk"
$TempDir = Join-Path $ToolchainRoot "tmp"

New-Item -ItemType Directory -Force -Path $ToolchainRoot | Out-Null
New-Item -ItemType Directory -Force -Path $AndroidSdkDir | Out-Null
New-Item -ItemType Directory -Force -Path $TempDir | Out-Null

function Download-WithFallback {
    param(
        [string[]]$Urls,
        [string]$OutFile,
        [string]$Description
    )
    if (Test-Path $OutFile) {
        if ((Get-Item $OutFile).Length -eq 0) {
            Remove-Item -Force $OutFile -ErrorAction SilentlyContinue
        }
    }
    foreach ($url in $Urls) {
        Write-Host "  Trying $Description from $url ..."
        & curl.exe -fsSL -L --connect-timeout 15 --speed-time 20 --speed-limit 10240 -o $OutFile $url
        if ($LASTEXITCODE -eq 0 -and (Test-Path $OutFile) -and ((Get-Item $OutFile).Length -gt 1048576)) {
            return
        }
        Remove-Item -Force $OutFile -ErrorAction SilentlyContinue
    }
    throw "Failed to download $Description from all candidate URLs."
}

Write-Host "=== OriginOS Global Icons Toolchain Bootstrap ==="
Write-Host "ProjectRoot: $ProjectRoot"
Write-Host "ToolchainRoot: $ToolchainRoot"
Write-Host "AndroidSdkDir: $AndroidSdkDir"

# 1. Portable OpenJDK 17
$JavaExe = Join-Path $JdkDir "bin\java.exe"
$JavacExe = Join-Path $JdkDir "bin\javac.exe"
if (-not (Test-Path $JavacExe)) {
    Write-Host "[1/5] Downloading OpenJDK 17..."
    $JdkZip = Join-Path $TempDir "openjdk-17.zip"
    Download-WithFallback -Urls @(
        "https://corretto.aws/downloads/latest/amazon-corretto-17-x64-windows-jdk.zip",
        "https://aka.ms/download-jdk/microsoft-jdk-17-windows-x64.zip",
        "https://api.adoptium.net/v3/binary/latest/17/ga/windows/x64/jdk/hotspot/normal/eclipse"
    ) -OutFile $JdkZip -Description "OpenJDK 17"

    $JdkExtractTmp = Join-Path $TempDir "jdk-extract"
    if (Test-Path $JdkExtractTmp) { Remove-Item -Recurse -Force $JdkExtractTmp }
    New-Item -ItemType Directory -Force -Path $JdkExtractTmp | Out-Null

    Write-Host "Extracting OpenJDK 17..."
    & tar.exe -xf $JdkZip -C $JdkExtractTmp
    if ($LASTEXITCODE -ne 0) { throw "Failed to extract OpenJDK 17" }

    $ExtractedSub = Get-ChildItem -Path $JdkExtractTmp -Directory | Select-Object -First 1
    if (-not $ExtractedSub) { throw "No directory found in extracted OpenJDK archive" }
    if (Test-Path $JdkDir) { Remove-Item -Recurse -Force $JdkDir }
    Move-Item -Path $ExtractedSub.FullName -Destination $JdkDir
    Remove-Item -Force $JdkZip -ErrorAction SilentlyContinue
    Remove-Item -Recurse -Force $JdkExtractTmp -ErrorAction SilentlyContinue
} else {
    Write-Host "[1/5] OpenJDK 17 already installed at $JdkDir"
}

$env:JAVA_HOME = $JdkDir
$env:PATH = "$JdkDir\bin;$env:PATH"
& $JavaExe -version
if ($LASTEXITCODE -ne 0) { throw "Java verification failed" }

# 2. Android SDK Command-line Tools & Packages
$CmdlineLatestDir = Join-Path $AndroidSdkDir "cmdline-tools\latest"
$SdkManager = Join-Path $CmdlineLatestDir "bin\sdkmanager.bat"
if (-not (Test-Path $SdkManager)) {
    Write-Host "[2/5] Downloading Android SDK Command-line Tools..."
    $CmdZip = Join-Path $TempDir "commandlinetools-win.zip"
    Download-WithFallback -Urls @(
        "https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip"
    ) -OutFile $CmdZip -Description "Android cmdline-tools"

    $CmdExtractTmp = Join-Path $TempDir "cmdline-extract"
    if (Test-Path $CmdExtractTmp) { Remove-Item -Recurse -Force $CmdExtractTmp }
    New-Item -ItemType Directory -Force -Path $CmdExtractTmp | Out-Null
    & tar.exe -xf $CmdZip -C $CmdExtractTmp
    if ($LASTEXITCODE -ne 0) { throw "Failed to extract Android cmdline-tools" }

    $CmdToolsParent = Join-Path $AndroidSdkDir "cmdline-tools"
    New-Item -ItemType Directory -Force -Path $CmdToolsParent | Out-Null
    if (Test-Path $CmdlineLatestDir) { Remove-Item -Recurse -Force $CmdlineLatestDir }
    Move-Item -Path (Join-Path $CmdExtractTmp "cmdline-tools") -Destination $CmdlineLatestDir
    Remove-Item -Force $CmdZip -ErrorAction SilentlyContinue
    Remove-Item -Recurse -Force $CmdExtractTmp -ErrorAction SilentlyContinue
} else {
    Write-Host "[2/5] Android cmdline-tools already installed at $CmdlineLatestDir"
}

$env:ANDROID_HOME = $AndroidSdkDir
$env:ANDROID_SDK_ROOT = $AndroidSdkDir

$Platform35 = Join-Path $AndroidSdkDir "platforms\android-35\android.jar"
$BuildTools35 = Join-Path $AndroidSdkDir "build-tools\35.0.0\aapt2.exe"
$PlatformToolsAdb = Join-Path $AndroidSdkDir "platform-tools\adb.exe"

if (-not ((Test-Path $Platform35) -and (Test-Path $BuildTools35) -and (Test-Path $PlatformToolsAdb))) {
    Write-Host "[2/5] Accepting Android SDK licenses and installing android-35, build-tools;35.0.0, platform-tools..."
    ("y`n" * 30) | & $SdkManager "--sdk_root=$AndroidSdkDir" --licenses | Out-Null
    & $SdkManager "--sdk_root=$AndroidSdkDir" "platforms;android-35" "build-tools;35.0.0" "platform-tools"
    if ($LASTEXITCODE -ne 0) { throw "sdkmanager failed to install required SDK packages" }
} else {
    Write-Host "[2/5] Android SDK platforms;android-35, build-tools;35.0.0, platform-tools already installed"
}

# 3. Write local.properties
Write-Host "[3/5] Writing local.properties..."
$EscapedSdkDir = $AndroidSdkDir -replace '\\', '/'
$LocalPropsPath = Join-Path $ProjectRoot "local.properties"
$LocalPropsContent = "sdk.dir=$EscapedSdkDir`r`n"
[System.IO.File]::WriteAllText($LocalPropsPath, $LocalPropsContent, [System.Text.UTF8Encoding]::new($false))

# 4. Install Gradle 8.9 wrapper if missing
$WrapperJar = Join-Path $ProjectRoot "gradle\wrapper\gradle-wrapper.jar"
$WrapperProps = Join-Path $ProjectRoot "gradle\wrapper\gradle-wrapper.properties"
$GradlewBat = Join-Path $ProjectRoot "gradlew.bat"
if (-not ((Test-Path $WrapperJar) -and (Test-Path $WrapperProps) -and (Test-Path $GradlewBat))) {
    Write-Host "[4/5] Bootstrapping Gradle 8.9 wrapper..."
    $GradleBinDir = Join-Path $ToolchainRoot "gradle-8.9"
    $GradleExe = Join-Path $GradleBinDir "bin\gradle.bat"
    $GradleDistUrl = "https://mirrors.cloud.tencent.com/gradle/gradle-8.9-bin.zip"
    if (-not (Test-Path $GradleExe)) {
        $GradleZip = Join-Path $TempDir "gradle-8.9-bin.zip"
        Download-WithFallback -Urls @(
            $GradleDistUrl,
            "https://services.gradle.org/distributions/gradle-8.9-bin.zip"
        ) -OutFile $GradleZip -Description "Gradle 8.9"

        $GradleExtractTmp = Join-Path $TempDir "gradle-extract"
        if (Test-Path $GradleExtractTmp) { Remove-Item -Recurse -Force $GradleExtractTmp }
        New-Item -ItemType Directory -Force -Path $GradleExtractTmp | Out-Null
        & tar.exe -xf $GradleZip -C $GradleExtractTmp
        if ($LASTEXITCODE -ne 0) { throw "Failed to extract Gradle 8.9" }

        if (Test-Path $GradleBinDir) { Remove-Item -Recurse -Force $GradleBinDir }
        Move-Item -Path (Join-Path $GradleExtractTmp "gradle-8.9") -Destination $GradleBinDir
        Remove-Item -Force $GradleZip -ErrorAction SilentlyContinue
        Remove-Item -Recurse -Force $GradleExtractTmp -ErrorAction SilentlyContinue
    }

    Push-Location $ProjectRoot
    try {
        & $GradleExe wrapper --gradle-distribution-url $GradleDistUrl --no-daemon
        if ($LASTEXITCODE -ne 0) { throw "Gradle wrapper generation failed" }
    } finally {
        Pop-Location
    }
} else {
    Write-Host "[4/5] Gradle wrapper already present"
}

# 5. Deterministic local release keystore
$KeystoreDir = Join-Path $ProjectRoot "keystore"
$KeystorePath = Join-Path $KeystoreDir "release.jks"
if (-not (Test-Path $KeystorePath)) {
    Write-Host "[5/5] Generating deterministic release keystore at $KeystorePath..."
    New-Item -ItemType Directory -Force -Path $KeystoreDir | Out-Null
    $KeytoolExe = Join-Path $JdkDir "bin\keytool.exe"
    & $KeytoolExe -genkeypair -v `
        -keystore $KeystorePath `
        -storetype PKCS12 `
        -alias "release" `
        -keyalg RSA `
        -keysize 2048 `
        -validity 10000 `
        -storepass "originos_global_icons" `
        -keypass "originos_global_icons" `
        -dname "CN=OriginOS Global Icons, OU=Android, O=OriginOSCommunity, L=Local, ST=Local, C=US"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed to generate release.jks" }
} else {
    Write-Host "[5/5] Release keystore already exists at $KeystorePath"
}

Write-Host "=== Bootstrap complete! ==="
Write-Host "JAVA_HOME=$JdkDir"
Write-Host "ANDROID_HOME=$AndroidSdkDir"
Write-Host "Keystore=$KeystorePath"
