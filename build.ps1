$ErrorActionPreference = "Stop"

$ModuleName = "GeminiLiveTweaks"
$MinSdk = if ($env:MIN_SDK) { $env:MIN_SDK } else { "26" }
$TargetSdk = if ($env:TARGET_SDK) { $env:TARGET_SDK } else { "36" }
$Out = if ($env:OUT) { $env:OUT } else { "build" }
$Manifest = "AndroidManifest.xml"
$XposedJar = "libs\api-82.jar"
$Keystore = "keystore\debug.keystore"
$KsPass = "android"
$KeyAlias = "androiddebugkey"
$KeyPass = "android"

$JavaBin = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin" } else { "" }
$Javac = if ($JavaBin) { Join-Path $JavaBin "javac.exe" } else { "javac" }
$Jar = if ($JavaBin) { Join-Path $JavaBin "jar.exe" } else { "jar" }
$Keytool = if ($JavaBin) { Join-Path $JavaBin "keytool.exe" } else { "keytool" }

$AndroidHome = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { throw "ANDROID_HOME not set" }
$AndroidJar = if ($env:ANDROID_JAR) { $env:ANDROID_JAR } else { Join-Path $AndroidHome "platforms\android-$TargetSdk\android.jar" }
if (-not (Test-Path $AndroidJar)) { throw "android.jar not found: $AndroidJar" }

$BuildTools = if ($env:BUILD_TOOLS) {
    $env:BUILD_TOOLS
} else {
    $btDirs = Get-ChildItem (Join-Path $AndroidHome "build-tools") -Directory | Sort-Object Name
    if (-not $btDirs) { throw "No build-tools found under $AndroidHome\build-tools" }
    $btDirs[-1].FullName
}

$Aapt2 = Join-Path $BuildTools "aapt2.exe"
$D8 = Join-Path $BuildTools "d8.bat"
$Zipalign = Join-Path $BuildTools "zipalign.exe"
$Apksigner = Join-Path $BuildTools "apksigner.bat"

if (Test-Path $Out) { Remove-Item -Recurse -Force $Out }
New-Item -ItemType Directory -Force -Path "$Out\classes", "$Out\dex" | Out-Null

$Sources = Get-ChildItem -Path "src" -Filter "*.java" -Recurse | Sort-Object FullName | ForEach-Object { $_.FullName }
if (-not $Sources) { throw "No Java sources found under src/" }

& $Javac -source 8 -target 8 -encoding UTF-8 -classpath "$AndroidJar;$XposedJar" -d "$Out\classes" $Sources
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

& $Jar cf "$Out\classes.jar" -C "$Out\classes" .
if ($LASTEXITCODE -ne 0) { throw "jar failed" }

& $D8 --lib $AndroidJar --lib $XposedJar --min-api $MinSdk --output "$Out\dex" "$Out\classes.jar"
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

& $Aapt2 compile --dir res -o "$Out\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

& $Aapt2 link -o "$Out\base.apk" -I $AndroidJar --manifest $Manifest -A assets --min-sdk-version $MinSdk --target-sdk-version $TargetSdk "$Out\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

python -c "import sys, zipfile; z = zipfile.ZipFile(sys.argv[1], 'a'); z.write(sys.argv[2], 'classes.dex'); z.close()" "$Out\base.apk" "$Out\dex\classes.dex"
if ($LASTEXITCODE -ne 0) { throw "Adding classes.dex failed" }

& $Zipalign -f 4 "$Out\base.apk" "$Out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

if (-not (Test-Path $Keystore)) {
    New-Item -ItemType Directory -Force -Path (Split-Path $Keystore) | Out-Null
    & $Keytool -genkeypair -v -keystore $Keystore -storepass $KsPass -keypass $KeyPass -alias $KeyAlias -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

$OutApk = Join-Path $Out "$ModuleName.apk"
if (Test-Path $OutApk) { Remove-Item -Force $OutApk }

& $Apksigner sign --ks $Keystore --ks-pass "pass:$KsPass" --key-pass "pass:$KeyPass" --ks-key-alias $KeyAlias --out $OutApk "$Out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

& $Apksigner verify --print-certs $OutApk
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

$hash = (Get-FileHash -Algorithm SHA256 $OutApk).Hash.ToLower()
Write-Host ""
Write-Host "built: $OutApk"
Write-Host "sha256: $hash"
