param(
    [string]$OutName = "VivoPipFix",
    [string]$JbrHome = "C:\Program Files\Android\Android Studio\jbr",
    [string]$Sdk = "",
    # 默认用 Android 17 / API 37 平台编译
    [string]$Platform = "android-37.0",
    [string]$BuildTools = "36.0.0"
)
$ErrorActionPreference = "Stop"

$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$OnWindows = [Environment]::OSVersion.Platform -eq [PlatformID]::Win32NT
if (-not $Sdk) { $Sdk = $env:ANDROID_HOME }
if (-not $Sdk -and $OnWindows) { $Sdk = Join-Path $env:LOCALAPPDATA "Android/Sdk" }
if (-not $Sdk) { throw "Set ANDROID_HOME or pass -Sdk." }
$JbrBin     = Join-Path $JbrHome "bin"
$Bt         = Join-Path $Sdk "build-tools/$BuildTools"
$AndroidJar = Join-Path $Sdk "platforms/$Platform/android.jar"
$ApiJar     = Join-Path $Root "libs/libxposed-api.jar"
$ExeSuffix  = if ($OnWindows) { ".exe" } else { "" }
$BatSuffix  = if ($OnWindows) { ".bat" } else { "" }

foreach ($p in @($JbrBin, $Bt, $AndroidJar, $ApiJar)) {
    if (-not (Test-Path $p)) {
        throw "缺少依赖: $p（可用 -JbrHome / -Sdk / -Platform / -BuildTools 指定实际路径）"
    }
}
Write-Host ("== platform: " + $Platform + "  build-tools: " + $BuildTools) -ForegroundColor Cyan

$Build = Join-Path $Root "build"
$Dist  = Join-Path $Root "dist"
$SigningFile = Join-Path $Root "keystore.properties"
if (-not (Test-Path -LiteralPath $SigningFile -PathType Leaf)) {
    throw "Create keystore.properties using the example in README.md."
}
$Signing = @{}
foreach ($Line in Get-Content -LiteralPath $SigningFile -Encoding UTF8) {
    if ($Line -match '^\s*(storeFile|storePassword|keyAlias|keyPassword)\s*=(.*)$') {
        $Signing[$Matches[1]] = $Matches[2]
    }
}
foreach ($Field in @("storeFile", "storePassword", "keyAlias", "keyPassword")) {
    if ([string]::IsNullOrEmpty($Signing[$Field])) {
        throw "Missing $Field in keystore.properties."
    }
}
$Ks = $Signing["storeFile"]
if (-not [IO.Path]::IsPathRooted($Ks)) { $Ks = Join-Path $Root $Ks }
if (-not (Test-Path -LiteralPath $Ks -PathType Leaf)) { throw "Keystore file not found: $Ks" }

Write-Host "== clean" -ForegroundColor Cyan
if (Test-Path $Build) { Remove-Item -Recurse -Force $Build }
New-Item -ItemType Directory -Force $Build, $Dist | Out-Null

$env:JAVA_HOME = $JbrHome
$env:Path = $JbrBin + [IO.Path]::PathSeparator + $env:Path

Write-Host "== javac" -ForegroundColor Cyan
$Sources = @(Get-ChildItem -Recurse -Filter *.java (Join-Path $Root "src") | ForEach-Object { $_.FullName })
$Classes = Join-Path $Build "classes"
New-Item -ItemType Directory -Force $Classes | Out-Null
$Classpath = $ApiJar + [IO.Path]::PathSeparator + $AndroidJar
& (Join-Path $JbrBin "javac$ExeSuffix") --release 17 -nowarn -encoding UTF-8 `
    -cp $Classpath -d $Classes $Sources
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "== d8" -ForegroundColor Cyan
$Dex = Join-Path $Build "dex"
New-Item -ItemType Directory -Force $Dex | Out-Null
$ClassFiles = @(Get-ChildItem -Recurse -Filter *.class $Classes | ForEach-Object { $_.FullName })
& (Join-Path $Bt "d8$BatSuffix") --release --lib $AndroidJar --classpath $ApiJar --min-api 29 --output $Dex @ClassFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "== aapt2" -ForegroundColor Cyan
$ResZip = Join-Path $Build "res.zip"
& (Join-Path $Bt "aapt2$ExeSuffix") compile --dir (Join-Path $Root "res") -o $ResZip
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }
$BaseApk = Join-Path $Build "base.apk"
& (Join-Path $Bt "aapt2$ExeSuffix") link -o $BaseApk -I $AndroidJar `
    --manifest (Join-Path $Root "AndroidManifest.xml") -R $ResZip --auto-add-overlay
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "== pack dex + META-INF/xposed" -ForegroundColor Cyan
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
function Add-ZipEntry([string]$ZipPath, [string]$SrcFile, [string]$EntryName, $Level) {
    $zip = [System.IO.Compression.ZipFile]::Open($ZipPath, 'Update')
    try {
        $old = $zip.GetEntry($EntryName)
        if ($old) { $old.Delete() }
        $entry = $zip.CreateEntry($EntryName, $Level)
        $out = $entry.Open()
        $in = [System.IO.File]::OpenRead($SrcFile)
        try { $in.CopyTo($out) } finally { $in.Close(); $out.Close() }
    } finally { $zip.Dispose() }
}
Add-ZipEntry $BaseApk (Join-Path $Dex "classes.dex") "classes.dex" ([System.IO.Compression.CompressionLevel]::Optimal)
foreach ($f in Get-ChildItem (Join-Path $Root "META-INF/xposed") -File) {
    Add-ZipEntry $BaseApk $f.FullName ("META-INF/xposed/" + $f.Name) ([System.IO.Compression.CompressionLevel]::Optimal)
}

Write-Host "== zipalign" -ForegroundColor Cyan
$Unaligned = Join-Path $Build "unaligned.apk"
$Aligned = Join-Path $Build "aligned.apk"
Move-Item $BaseApk $Unaligned
& (Join-Path $Bt "zipalign$ExeSuffix") -f -p 4 $Unaligned $Aligned
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

Write-Host "== sign" -ForegroundColor Cyan
$Out = Join-Path $Dist "$OutName.apk"
$ApkSigner = Join-Path $Bt "apksigner$BatSuffix"
$env:VIVOPIPFIX_STORE_PASSWORD = $Signing["storePassword"]
$env:VIVOPIPFIX_KEY_PASSWORD = $Signing["keyPassword"]
try {
    & $ApkSigner sign --ks $Ks --ks-key-alias $Signing["keyAlias"] `
        --ks-pass env:VIVOPIPFIX_STORE_PASSWORD --key-pass env:VIVOPIPFIX_KEY_PASSWORD `
        --out $Out $Aligned
    if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }
} finally {
    $env:VIVOPIPFIX_STORE_PASSWORD = $null
    $env:VIVOPIPFIX_KEY_PASSWORD = $null
}
& $ApkSigner verify $Out
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

Write-Host ("== OK: " + $Out + " (" + (Get-Item $Out).Length + " bytes)") -ForegroundColor Green
