$ErrorActionPreference = 'Stop'
$device = 'emulator-5574'
if ((adb.exe -s $device shell getprop ro.kernel.qemu).Trim() -ne '1') { throw 'CrownTest emulator required' }
Push-Location (Join-Path $PSScriptRoot '..\..')
try {
    $out = 'app\build\outputs\crown-host'
    New-Item -ItemType Directory -Force $out | Out-Null
    $log = Join-Path $out 'build.log'
    $build = '.\gradlew.bat --offline --console=plain --no-parallel --max-workers=3 ' +
        '--init-script tools/crown-host/build.gradle.init -PdebugAppIdSuffix=.crown_host_test ' +
        '-PdebugMinify=false -PenableX86TestAbi=true -Pkotlin.incremental=false ' +
        '-Pkotlin.compiler.execution.strategy=in-process ' +
        ':app:assembleNonRootDebug :app:assembleNonRootDebugAndroidTest'
    & cmd.exe /d /c "$build > `"$log`" 2>&1"
    if ($LASTEXITCODE) {
        Select-String -Path $log -Pattern '^e: |error:|FAILED|^\* What went wrong:|^> ' | Select-Object -Last 22 | ForEach-Object { $_.Line }
        throw "Build failed. See $log"
    }
    Get-Content $log -Tail 4
    foreach ($kind in 'app', 'tests') {
        $folder = if ($kind -eq 'app') { 'nonRoot\debug' } else { 'androidTest\nonRoot\debug' }
        $id = if ($kind -eq 'app') { 'com.limelight.crown_host_test' } else { 'com.limelight.crown_host_test.test' }
        $dir = Join-Path 'app\build\outputs\apk' $folder
        $meta = Get-Content (Join-Path $dir 'output-metadata.json') -Raw | ConvertFrom-Json
        if ($meta.applicationId -ne $id) { throw 'Unexpected package name' }
        $apk = Join-Path $out "$kind.apk"
        Copy-Item (Join-Path $dir $meta.elements[0].outputFile) $apk
        Write-Output $id
        adb.exe -s $device install -r -t $apk
        if ($LASTEXITCODE) { throw "Failed to install $id" }
    }
} finally {
    Pop-Location
}
