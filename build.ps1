# Echo 2.0 Windows 构建脚本（aapt2 + javac + R8 + zipalign + apksigner）
# 前置（都不入库）：
#   deps\         litertlm/sherpa 解包后的 AAR、kotlin/gson/coroutines jar、r8.jar
#   debug.keystore 调试签名，缺失时自建：
#     keytool -genkeypair -keystore debug.keystore -alias echo -keyalg RSA -keysize 2048 -validity 10000 -storepass android -keypass android -dname "CN=Android Debug,O=Android,C=US"
#     注意：换证书后无法覆盖安装旧版本（需先卸载，会丢数据）。
#   运行：pwsh -NoProfile -File build.ps1   （Windows PowerShell 5.1 读不了无 BOM 的中文脚本）
$ErrorActionPreference = "Stop"
$Sdk   = "D:\Android\Sdk"
$BT    = "$Sdk\build-tools\33.0.2"
$AJ    = "$Sdk\platforms\android-33\android.jar"
$JDK   = "C:\Program Files\Java\jdk-21\bin"
$Deps  = Join-Path $PSScriptRoot "deps"
$env:JAVA_HOME = "C:\Program Files\Java\jdk-21"

# javac/d8 classpath 依赖（Windows 分隔符为 ;）
$CpJars = @(
    "$Deps\litertlm\classes.jar",
    "$Deps\sherpa\classes.jar",
    "$Deps\kotlin-stdlib.jar",
    "$Deps\kotlin-reflect.jar",
    "$Deps\coroutines-core.jar",
    "$Deps\coroutines-android.jar",
    "$Deps\gson.jar"
)

New-Item -ItemType Directory -Force -Path "$PSScriptRoot\build\classes",
                                         "$PSScriptRoot\build\dex",
                                         "$PSScriptRoot\build\lib\arm64-v8a" | Out-Null

Write-Host "[1/5] aapt2 compile + link"
& "$BT\aapt2.exe" compile --dir "$PSScriptRoot\res" -o "$PSScriptRoot\build\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }
# assets/ 放外置提示词（assets/prompts/*.txt），不打包进 APK 模型就读不到
& "$BT\aapt2.exe" link -o "$PSScriptRoot\build\base.apk" -I $AJ `
    --manifest "$PSScriptRoot\AndroidManifest.xml" -A "$PSScriptRoot\assets" `
    --java "$PSScriptRoot\build\gen" --custom-package dev.echo.app "$PSScriptRoot\build\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "[2/5] javac"
# src/test 是 JUnit 单元测试，由 Gradle / CI 跑，不进 APK
$sources = @(Get-ChildItem "$PSScriptRoot\src\dev" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$sources += @(Get-ChildItem "$PSScriptRoot\build\gen" -Recurse -Filter *.java -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName })
$cp = ($CpJars + $AJ) -join ";"
& "$JDK\javac.exe" --release 11 -encoding UTF-8 -classpath $cp -d "$PSScriptRoot\build\classes" @sources
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "[3/5] R8 (shrink + dex)"
if (Test-Path "$PSScriptRoot\build\dex") {
    Get-ChildItem "$PSScriptRoot\build\dex" -Filter *.dex | Remove-Item -Force
}
$classes = @(Get-ChildItem "$PSScriptRoot\build\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName })
# 注：build-tools 33.0.2 的 R8 3.3 不支持 litertlm 0.18.1 的 Java 21 字节码，
# 改用新版独立 R8 (8.13.25)。用 release 模式做代码收缩：
# 依赖里的 kotlin-reflect(2382 类)/coroutines 大半用不到，以前只是 D8 原样打进 dex。
# 保留规则见 r8-rules.pro（litertlm / sherpa 经 JNI 按名访问，必须 keep）。
& "$JDK\java.exe" -Xmx4g -cp "$Deps\r8.jar" com.android.tools.r8.R8 --release --lib $AJ --min-api 26 `
    --pg-conf "$PSScriptRoot\r8-rules.pro" --pg-conf "$Deps\sherpa\proguard.txt" `
    --output "$PSScriptRoot\build\dex" ($classes + $CpJars)
if ($LASTEXITCODE -ne 0) { throw "r8 failed" }

Write-Host "[4/5] pack native libs + dex"
Copy-Item "$Deps\litertlm\jni\arm64-v8a\*.so" "$PSScriptRoot\build\lib\arm64-v8a\" -Force
Copy-Item "$Deps\sherpa\jni\arm64-v8a\*.so"   "$PSScriptRoot\build\lib\arm64-v8a\" -Force

Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$apkPath = "$PSScriptRoot\build\base.apk"
$apk = [System.IO.Compression.ZipFile]::Open($apkPath, 'Update')
try {
    foreach ($f in (Get-ChildItem "$PSScriptRoot\build\dex" -Filter *.dex)) {
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($apk, $f.FullName, $f.Name) | Out-Null
    }
    foreach ($f in (Get-ChildItem "$PSScriptRoot\build\lib" -Recurse -Filter *.so)) {
        $entry = "lib/" + $f.Directory.Name + "/" + $f.Name
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($apk, $f.FullName, $entry) | Out-Null
    }
} finally { $apk.Dispose() }

Write-Host "[5/5] zipalign + sign"
& "$BT\zipalign.exe" -f 4 "$PSScriptRoot\build\base.apk" "$PSScriptRoot\build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }
& "$BT\apksigner.bat" sign --ks "$PSScriptRoot\debug.keystore" `
    --ks-pass pass:android --key-pass pass:android --ks-key-alias echo `
    --out "$PSScriptRoot\echo.apk" "$PSScriptRoot\build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }
& "$BT\apksigner.bat" verify --print-certs "$PSScriptRoot\echo.apk"

$out = Get-Item "$PSScriptRoot\echo.apk"
Write-Host ("BUILD OK -> {0}  ({1:N1} MB)" -f $out.FullName, ($out.Length / 1MB))
