$ErrorActionPreference = "Stop"
$sdk = "$env:LOCALAPPDATA\Android\Sdk"
$bt = "$sdk\build-tools\36.0.0"
$androidJar = "$sdk\platforms\android-36\android.jar"
$proj = "C:\Users\endif\AppData\Local\Temp\opencode\margin-tts-bridge"
$jdk = "C:\Program Files\Eclipse Adoptium\jdk-17.0.20.101-hotspot\bin"
$build = "$proj\build"
Remove-Item $build -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Path "$build\classes", "$build\dex", "$proj\dist" -Force | Out-Null

Write-Host "aapt2 compile..."
& "$bt\aapt2.exe" compile --dir "$proj\res" -o "$build\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

Write-Host "aapt2 link..."
& "$bt\aapt2.exe" link -o "$build\base.apk" -I $androidJar -R "$build\res.zip" --java "$build\gen" --manifest "$proj\AndroidManifest.xml" --min-sdk-version 26 --target-sdk-version 34 --version-code 29 --version-name 1.28
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "javac..."
$srcs = @()
$srcs += Get-ChildItem "$proj\src" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$srcs += Get-ChildItem "$build\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
& "$jdk\javac.exe" -encoding UTF-8 -source 8 -target 8 -classpath $androidJar -d "$build\classes" $srcs
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "d8..."
$classes = Get-ChildItem "$build\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& "$bt\d8.bat" --lib $androidJar --min-api 26 --output "$build\dex" $classes
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "package..."
& "$jdk\jar.exe" uf "$build\base.apk" -C "$build\dex" classes.dex
if ($LASTEXITCODE -ne 0) { throw "jar failed" }

Write-Host "zipalign..."
& "$bt\zipalign.exe" -f 4 "$build\base.apk" "$build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

$ks = "$proj\bridge.keystore"
if (-not (Test-Path $ks)) {
  Write-Host "keystore..."
  & "$jdk\keytool.exe" -genkeypair -keystore $ks -alias bridge -keyalg RSA -keysize 2048 -validity 10000 -storepass marginbridge -keypass marginbridge -dname "CN=Margin TTS Bridge, O=Endif, C=CN"
  if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

Write-Host "sign..."
$out = "$proj\dist\margin-tts-bridge-1.28.apk"
& "$bt\apksigner.bat" sign --ks $ks --ks-pass pass:marginbridge --key-pass pass:marginbridge --out $out "$build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }
& "$bt\apksigner.bat" verify --print-certs $out | Select-Object -First 2
Write-Host "APK: $out"
