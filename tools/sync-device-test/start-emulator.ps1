param(
    [Parameter(Mandatory = $true)][string]$SdkRoot,
    [Parameter(Mandatory = $true)][string]$BaseAvdConfig,
    [Parameter(Mandatory = $true)][string]$WorkDirectory,
    [Parameter(Mandatory = $true)][string]$EmulatorHome,
    [int]$Port = 5556,
    [int]$AdbServerPort = 5038
)
$ErrorActionPreference = 'Stop'
$work = [IO.Path]::GetFullPath($WorkDirectory)
$alreadyRunning = Get-CimInstance Win32_Process | Where-Object {
    $_.Name -match '^emulator|^qemu' -and $_.CommandLine -match '-avd MaterialFilesSyncTest' -and
    $_.CommandLine -match ('-port ' + $Port + '( |$)')
}
if ($alreadyRunning) { throw 'The isolated test emulator is already running. Reuse it or stop its owned processes first.' }
$avdHome = Join-Path $work 'avds'
$avdName = 'MaterialFilesSyncTest'
$avdDirectory = Join-Path $avdHome ($avdName + '.avd')
New-Item -ItemType Directory -Path $avdDirectory -Force | Out-Null
New-Item -ItemType Directory -Path $EmulatorHome -Force | Out-Null
$config = Get-Content -Raw -LiteralPath $BaseAvdConfig
$changes = @{
    'AvdId' = $avdName
    'avd.ini.displayname' = 'Material Files isolated sync tests'
    'image.sysdir.1' = Join-Path $SdkRoot 'system-images/android-36.1/google_apis_playstore/x86_64/'
    'disk.dataPartition.size' = '3G'
    'hw.cpu.ncore' = '2'
    'hw.ramSize' = '2048'
    'hw.sdCard' = 'no'
    'hw.camera.back' = 'none'
    'hw.camera.front' = 'none'
    'showDeviceFrame' = 'no'
    'fastboot.forceColdBoot' = 'yes'
    'fastboot.forceFastBoot' = 'no'
}
foreach ($entry in $changes.GetEnumerator()) {
    $pattern = '(?m)^' + [regex]::Escape($entry.Key) + '=.*$'
    $replacement = $entry.Key + '=' + $entry.Value
    if ([regex]::IsMatch($config, $pattern)) {
        $config = [regex]::Replace($config, $pattern, [System.Text.RegularExpressions.MatchEvaluator]{ param($match) $replacement })
    } else { $config += "`n$replacement`n" }
}
Set-Content -LiteralPath (Join-Path $avdDirectory 'config.ini') -Value $config -Encoding utf8NoBOM
Set-Content -LiteralPath (Join-Path $avdHome ($avdName + '.ini')) -Encoding utf8NoBOM -Value @(
    'avd.ini.encoding=UTF-8', ('path=' + $avdDirectory), 'target=android-36.1'
)
$env:ANDROID_AVD_HOME = $avdHome
# Give the disposable emulator its own ADB server and keys. A shared ADB server
# may run under a different Windows account and cannot authenticate with these.
$env:ANDROID_EMULATOR_HOME = [IO.Path]::GetFullPath($EmulatorHome)
$env:ANDROID_USER_HOME = $env:ANDROID_EMULATOR_HOME
$env:ADB_VENDOR_KEYS = Join-Path $env:ANDROID_EMULATOR_HOME 'adbkey'
$env:ANDROID_ADB_SERVER_PORT = "$AdbServerPort"
$env:ANDROID_SDK_ROOT = [IO.Path]::GetFullPath($SdkRoot)
$adb = Join-Path $SdkRoot 'platform-tools/adb.exe'
& $adb -P $AdbServerPort start-server
if ($LASTEXITCODE -ne 0) { throw 'Could not start the dedicated test ADB server.' }
$emulator = Join-Path $SdkRoot 'emulator/emulator.exe'
$process = Start-Process -FilePath $emulator -WindowStyle Hidden -PassThru -ArgumentList @(
    '-avd', $avdName, '-port', $Port, '-no-window', '-no-snapshot', '-no-boot-anim',
    '-no-audio', '-gpu', 'swiftshader', '-camera-back', 'none', '-camera-front', 'none', '-skip-adb-auth'
) -RedirectStandardOutput (Join-Path $work 'emulator.stdout.log') -RedirectStandardError (Join-Path $work 'emulator.stderr.log')
Set-Content -LiteralPath (Join-Path $work 'emulator.pid') -Value $process.Id
[PSCustomObject]@{ pid = $process.Id; serial = "emulator-$Port"; adbServerPort = $AdbServerPort; avdDirectory = $avdDirectory } | ConvertTo-Json -Compress
