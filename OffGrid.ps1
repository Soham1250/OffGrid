param([switch]$Simulate)

$ErrorActionPreference = 'Stop'

function Invoke-Tool {
    param([string]$Executable, [string[]]$Arguments, [int]$TimeoutSeconds = 15)

    $info = New-Object System.Diagnostics.ProcessStartInfo
    $info.FileName = $Executable
    $info.Arguments = ($Arguments | ForEach-Object { '"' + $_ + '"' }) -join ' '
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    $process = [Diagnostics.Process]::Start($info)
    try {
        $output = $process.StandardOutput.ReadToEndAsync()
        $errors = $process.StandardError.ReadToEndAsync()
        if (!$process.WaitForExit($TimeoutSeconds * 1000)) {
            $process.Kill()
            throw "$(Split-Path $Executable -Leaf) timed out."
        }
        [pscustomobject]@{
            Code = $process.ExitCode
            Text = ($output.GetAwaiter().GetResult() + [Environment]::NewLine + $errors.GetAwaiter().GetResult()).Trim()
        }
    } finally {
        $process.Dispose()
    }
}

function Invoke-Adb {
    param([string[]]$Arguments, [int]$TimeoutSeconds = 15)

    $result = Invoke-Tool -Executable $script:adb -Arguments $Arguments -TimeoutSeconds $TimeoutSeconds
    if ($result.Code -ne 0) {
        throw "ADB could not run '$($Arguments -join ' ')'. $($result.Text)"
    }
    $result.Text
}

function Get-Emulators {
    $devices = Invoke-Adb -Arguments @('devices')
    foreach ($line in ($devices -split '\r?\n')) {
        if ($line -match '^(emulator-\d+)\s+') {
            $serial = $Matches[1]
            $info = Invoke-Tool -Executable $script:adb -Arguments @('-s', $serial, 'emu', 'avd', 'name')
            $name = if ($info.Code -eq 0) { ($info.Text -split '\r?\n')[0].Trim() }
            [pscustomobject]@{ Serial = $serial; Name = $name }
        }
    }
}

function Test-PortAvailable([int]$Port) {
    $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, $Port)
    $listener.ExclusiveAddressUse = $true
    try {
        $listener.Start()
        return $true
    } catch [Net.Sockets.SocketException] {
        return $false
    } finally {
        $listener.Stop()
    }
}

function Wait-ForAndroid([string]$Serial) {
    $deadline = [DateTime]::UtcNow.AddMinutes(4)
    do {
        $boot = Invoke-Tool -Executable $script:adb -Arguments @('-s', $Serial, 'shell', 'getprop', 'sys.boot_completed')
        if ($boot.Code -eq 0 -and $boot.Text -eq '1') { return }
        Start-Sleep -Seconds 2
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "$Serial did not finish booting. Check build\offgrid for emulator logs."
}

function Start-Simulation {
    $mutex = [Threading.Mutex]::new($false, 'Local\OffGrid.EmulatorLauncher')
    $ownsMutex = $false
    try {
        try { $ownsMutex = $mutex.WaitOne(0) } catch [Threading.AbandonedMutexException] { $ownsMutex = $true }
        if (!$ownsMutex) { throw 'OffGrid is already starting a simulation.' }

        $apk = Join-Path $PSScriptRoot 'app\build\outputs\apk\debug\app-debug.apk'
        if (!(Test-Path -LiteralPath $apk -PathType Leaf)) {
            throw 'The Relay APK is missing. Run .\gradlew.bat :app:assembleDebug and try again.'
        }

        $sdk = @(
            $env:ANDROID_HOME
            $env:ANDROID_SDK_ROOT
            (Join-Path $env:LOCALAPPDATA 'Android\Sdk')
            (Join-Path $env:USERPROFILE 'AppData\Local\Android\Sdk')
        ) | Where-Object {
            $_ -and (Test-Path -LiteralPath (Join-Path $_ 'emulator\emulator.exe')) -and
                (Test-Path -LiteralPath (Join-Path $_ 'platform-tools\adb.exe'))
        } | Select-Object -First 1
        if (!$sdk) { throw 'Install Android Emulator and Platform-Tools in Android Studio, then set ANDROID_HOME to the SDK folder.' }
        $env:ANDROID_HOME = $sdk
        $env:ANDROID_SDK_ROOT = $sdk
        $emulator = Join-Path $sdk 'emulator\emulator.exe'
        $script:adb = Join-Path $sdk 'platform-tools\adb.exe'

        $names = @('Relay_A', 'Relay_B')
        $workspaceAvds = Join-Path $PSScriptRoot '.relay-avd'
        if ((Test-Path -LiteralPath (Join-Path $workspaceAvds 'Relay_A.ini')) -and
            (Test-Path -LiteralPath (Join-Path $workspaceAvds 'Relay_B.ini'))) {
            $env:ANDROID_AVD_HOME = $workspaceAvds
        }
        $listed = Invoke-Tool -Executable $emulator -Arguments @('-list-avds')
        if ($listed.Code -ne 0 -or @($names | Where-Object { $_ -notin ($listed.Text -split '\r?\n') }).Count) {
            throw 'Create Android 14 Google APIs virtual devices named Relay_A and Relay_B in Android Studio Device Manager.'
        }

        $ports = @(5554, 5556)
        $targets = @($ports | ForEach-Object { "emulator-$_" })
        $running = @(Get-Emulators)
        $conflict = $running | Where-Object { $_.Serial -in $targets -and $_.Name -notin $names } | Select-Object -First 1
        if ($conflict) {
            throw "$($conflict.Serial) is in use by another or unrecognized emulator. Free that port before running OffGrid."
        }

        Write-Output 'Stopping previous Relay emulators...'
        foreach ($device in $running | Where-Object { $_.Name -in $names }) {
            Invoke-Adb -Arguments @('-s', $device.Serial, 'emu', 'kill') | Out-Null
        }
        $deadline = [DateTime]::UtcNow.AddSeconds(30)
        do {
            $busy = @(5554..5557 | Where-Object { !(Test-PortAvailable $_) })
            if (!$busy.Count) { break }
            Start-Sleep -Seconds 1
        } while ([DateTime]::UtcNow -lt $deadline)
        if ($busy.Count) { throw "Emulator ports are still in use ($($busy -join ', ')). Close the instances using them and try again." }

        $logs = Join-Path $PSScriptRoot 'build\offgrid'
        New-Item -ItemType Directory -Path $logs -Force | Out-Null
        for ($index = 0; $index -lt $names.Count; $index++) {
            $name = $names[$index]
            $serial = $targets[$index]
            Write-Output "Cold booting $name. This can take a few minutes..."
            $launch = @{
                FilePath = $emulator
                ArgumentList = @("@$name", '-port', "$($ports[$index])", '-no-snapshot',
                    '-packet-streamer-endpoint', 'default', '-gpu', 'swiftshader_indirect', '-no-audio', '-cores', '2')
                WindowStyle = 'Normal'
                RedirectStandardOutput = Join-Path $logs "$name.stdout.log"
                RedirectStandardError = Join-Path $logs "$name.stderr.log"
            }
            Start-Process @launch
            Wait-ForAndroid $serial
            Write-Output "Installing Relay and enabling Bluetooth on $name..."
            Invoke-Adb -Arguments @('-s', $serial, 'install', '-r', '-g', $apk) -TimeoutSeconds 90 | Out-Null
            Invoke-Adb -Arguments @('-s', $serial, 'shell', 'cmd', 'connectivity', 'airplane-mode', 'enable') | Out-Null
            Invoke-Adb -Arguments @('-s', $serial, 'shell', 'svc', 'wifi', 'disable') | Out-Null
            Invoke-Adb -Arguments @('-s', $serial, 'shell', 'cmd', 'bluetooth_manager', 'enable') | Out-Null
            Invoke-Adb -Arguments @('-s', $serial, 'shell', 'input', 'keyevent', '82') | Out-Null
            Invoke-Adb -Arguments @('-s', $serial, 'shell', 'am', 'start', '-W', '-n', 'dev.relay/.MainActivity') -TimeoutSeconds 60 | Out-Null
        }

        Write-Output 'Waiting for Bluetooth to finish starting on both emulators...'
        $deadline = [DateTime]::UtcNow.AddMinutes(3)
        do {
            $ready = $true
            foreach ($serial in $targets) {
                $bluetooth = Invoke-Adb -Arguments @('-s', $serial, 'shell', 'dumpsys', 'bluetooth_manager')
                if ($bluetooth -notmatch '(?m)^\s*state: ON\s*$') { $ready = $false }
            }
            if ($ready) {
                Write-Output 'Ready. Complete Relay setup, then host on Relay_A and find the host on Relay_B.'
                return
            }
            Start-Sleep -Seconds 2
        } while ([DateTime]::UtcNow -lt $deadline)
        throw 'Relay is open, but Bluetooth did not turn on in both emulators. Check Bluetooth in Android Settings.'
    } finally {
        if ($ownsMutex) { $mutex.ReleaseMutex() }
        $mutex.Dispose()
    }
}

if ($Simulate) {
    Start-Simulation
    return
}

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
[Windows.Forms.Application]::EnableVisualStyles()

$form = New-Object Windows.Forms.Form
$form.Text = 'OffGrid'
$form.ClientSize = [Drawing.Size]::new(480, 156)
$form.FormBorderStyle = 'FixedDialog'
$form.MaximizeBox = $false
$form.StartPosition = 'CenterScreen'
$form.Font = [Drawing.Font]::new('Segoe UI', 10)

$button = New-Object Windows.Forms.Button
$button.Text = 'Simulate'
$button.FlatStyle = 'System'
$button.Location = [Drawing.Point]::new(20, 18)
$button.Size = [Drawing.Size]::new(110, 36)
$form.AcceptButton = $button
$form.Controls.Add($button)

$status = New-Object Windows.Forms.Label
$status.Text = 'Restart both Relay emulators for a Bluetooth test.'
$status.Location = [Drawing.Point]::new(20, 70)
$status.Size = [Drawing.Size]::new(440, 68)
$form.Controls.Add($status)

$timer = New-Object Windows.Forms.Timer
$timer.Interval = 300
$launcherPath = $PSCommandPath
$script:job = $null
$button.Add_Click({
    $button.Enabled = $false
    $status.Text = 'Preparing simulation...'
    try {
        $script:job = Start-Job -ScriptBlock { param($file) & $file -Simulate } -ArgumentList $launcherPath
        $timer.Start()
    } catch {
        $status.Text = $_.Exception.Message
        $button.Enabled = $true
    }
})
$timer.Add_Tick({
    $messages = @(Receive-Job -Job $script:job -ErrorAction SilentlyContinue)
    if ($messages.Count) { $status.Text = [string]$messages[-1] }
    if ($script:job.State -in @('Completed', 'Failed', 'Stopped')) {
        if ($script:job.State -eq 'Failed') {
            $status.Text = $script:job.ChildJobs[0].JobStateInfo.Reason.Message
        }
        $timer.Stop()
        Remove-Job -Job $script:job
        $script:job = $null
        $button.Enabled = $true
    }
})

try {
    [Windows.Forms.Application]::Run($form)
} finally {
    $timer.Dispose()
    $form.Dispose()
}
