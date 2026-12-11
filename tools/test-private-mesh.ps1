# Run from the repository root against three dedicated, disposable test emulators.
param(
    [Parameter(Mandatory)][ValidatePattern('^emulator-[0-9]+$')][string]$a,
    [Parameter(Mandatory)][ValidatePattern('^emulator-[0-9]+$')][string]$b,
    [Parameter(Mandatory)][ValidatePattern('^emulator-[0-9]+$')][string]$c
)
if (@(@($a,$b,$c) | Select-Object -Unique).Count -ne 3) { throw "Specify three distinct devices." }
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$adb = "$env:USERPROFILE/AppData/Local/Android/Sdk/platform-tools/adb.exe"

function Invoke-Adb($peer, [string[]]$arguments) {
    $output = & $adb -s $peer @arguments
    if ($LASTEXITCODE -ne 0) { throw "ADB failed on $peer ($LASTEXITCODE) running $($arguments[0]) $($arguments[1])." }
    $output
}
function Read-Screen($peer) {
    $dump = Invoke-Adb $peer @('shell','uiautomator','dump','/data/local/tmp/relay-secure-ui.xml')
    if ($dump -notmatch 'dumped to') { return }
    $screen = Invoke-Adb $peer @('exec-out','cat','/data/local/tmp/relay-secure-ui.xml')
    ([xml]($screen -join [Environment]::NewLine)).SelectNodes('//node')
}
function Wait-Node($peer, [scriptblock]$match, $label, [int]$seconds = 45) {
    $deadline = [DateTime]::UtcNow.AddSeconds($seconds)
    $attempt = 0
    do {
        $seen = @(Read-Screen $peer)
        if ($seen | Where-Object { $_.text -like '*responding*' }) {
            $wait = $seen | Where-Object text -eq 'Wait' | Select-Object -First 1
            if ($wait) { Tap-Node $peer $wait }
        }
        $found = $seen | Where-Object $match | Select-Object -First 1
        if ($found) { return $found }
        # The field UI scrolls on compact displays. Search both ends of the screen.
        $attempt++
        if ($attempt % 3 -eq 0) {
            $points = if ($attempt % 6 -eq 0) { '400','400','400','1300' } else { '400','1300','400','400' }
            Invoke-Adb $peer (@('shell','input','swipe') + $points + @('400')) | Out-Null
        }
        Start-Sleep -Milliseconds 300
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "$peer did not show the expected control or status ($label)."
}
function Tap-Node($peer, $node) {
    if ($node.bounds -notmatch '^\[(\d+),(\d+)\]\[(\d+),(\d+)\]$') { throw "Invalid bounds on $peer." }
    $x = [string][int](([int]$Matches[1] + [int]$Matches[3]) / 2)
    $y = [string][int](([int]$Matches[2] + [int]$Matches[4]) / 2)
    Invoke-Adb $peer @('shell','input','tap',$x,$y) | Out-Null
}
function Tap-Text($peer, $label) {
    Tap-Node $peer (Wait-Node $peer { $_.text -eq $label } $label)
}
function Seen($peer, $pattern, $label = $pattern) {
    (Wait-Node $peer { $_.text -match $pattern } $label 90).text
}
function OpenMesh($peer){
Invoke-Adb $peer @('shell','am','start','-W','-n','dev.relay/.MainActivity') | Out-Null
$screen=Seen $peer '^(Accept and continue|Open mesh)$'
if($screen -eq 'Accept and continue'){Tap-Text $peer $screen}
Tap-Text $peer 'Open mesh'
Tap-Text $peer 'Test'
}
function Select-Destination($serial,$id) {
    $field = Wait-Node $serial { $_.class -eq 'android.widget.EditText' } 'destination input'
    Tap-Node $serial $field
    Invoke-Adb $serial @('shell','input','text',$id) | Out-Null
    Invoke-Adb $serial @('shell','input','keyevent','4') | Out-Null
}
function Edge($hostPhone,$client){
Tap-Text $hostPhone 'Host mesh link'
Seen $hostPhone '^Advertising mesh'
Tap-Text $client 'Find mesh host'
Seen $client '^Mesh inventory synchronized'
}
function Check-ServiceControls($serial) {
    function Assert-Stopped {
        $state = Invoke-Adb $serial @('shell','dumpsys','activity','services','dev.relay/.MeshService')
        if ($state -match 'isForeground=true') { throw 'Mesh service is still running' }
    }
    Invoke-Adb $serial @('shell','am','force-stop','dev.relay') | Out-Null
    OpenMesh $serial
    Tap-Text $serial 'Host mesh link'
    Seen $serial '^Advertising mesh'
    Invoke-Adb $serial @('shell','cmd','bluetooth_manager','disable') | Out-Null
    Seen $serial '^Bluetooth is off'
    Assert-Stopped
    Invoke-Adb $serial @('shell','cmd','bluetooth_manager','enable') | Out-Null
    Tap-Text $serial 'Test'
    Tap-Text $serial 'Host mesh link'
    Seen $serial '^Advertising mesh'
    Tap-Text $serial 'Withdraw mesh participation'
    Seen $serial '^Accept and continue$'
    Assert-Stopped
    Tap-Text $serial 'Accept and continue'
    Tap-Text $serial 'Test'
    Tap-Text $serial 'Host mesh link'
    Seen $serial '^Advertising mesh'
    try {
        Invoke-Adb $serial @('shell','pm','revoke','dev.relay','android.permission.BLUETOOTH_SCAN') | Out-Null
        Invoke-Adb $serial @('shell','am','start','-W','-n','dev.relay/.MainActivity') | Out-Null
        Seen $serial '^Allow Nearby devices$'
        Assert-Stopped
    } finally {
        foreach ($permission in 'BLUETOOTH_SCAN','BLUETOOTH_CONNECT','BLUETOOTH_ADVERTISE') {
            Invoke-Adb $serial @('shell','pm','grant','dev.relay',"android.permission.$permission") | Out-Null
        }
    }
    'PASS radio off, restart, consent withdrawal and permission loss'
}

foreach($peer in $a,$b,$c){
$end=[datetime]::UtcNow.AddMinutes(4)
while((& $adb -s $peer shell getprop sys.boot_completed 2>$null) -ne '1'){if([datetime]::UtcNow -gt $end){throw "boot timeout $peer"};Start-Sleep -Seconds 2}
Invoke-Adb $peer @('install','-r','-g','app/build/outputs/apk/debug/app-debug.apk')
Invoke-Adb $peer @('shell','cmd','connectivity','airplane-mode','enable') | Out-Null
Start-Sleep -Seconds 4
foreach($cmd in 'svc wifi disable','cmd bluetooth_manager enable','wm size 800x1600','wm density 130','svc power stayon true','input keyevent KEYCODE_WAKEUP','wm dismiss-keyguard'){ Invoke-Adb $peer (@('shell')+$cmd.Split(' ')) | Out-Null }
Invoke-Adb $peer @('install','-r','app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk')
}

function Checkpoint($serial,$step,$extra=@()){
 $out=Invoke-Adb $serial (@('shell','am','instrument','-w','-r','-e','class','dev.relay.database.MeshDeviceTest','-e','meshStep',$step)+$extra+@('dev.relay.test/androidx.test.runner.AndroidJUnitRunner'))
 $line=$out | Where-Object { $_ -match '^INSTRUMENTATION_STATUS: meshResult=' } | Select-Object -Last 1
 if(!$line -or ($out -match 'FAILURES!!!')){throw ($out -join [Environment]::NewLine)}
 $line.Substring($line.IndexOf('=')+1).Trim()
}
$ac=Checkpoint $a card
$cc=Checkpoint $c card
$relayId=(Checkpoint $b card).Split(':')[0]
Checkpoint $a trust @('-e','card',$cc)
Checkpoint $c trust @('-e','card',$ac)
$destination=$cc.Split(':')[0]
$runId=[guid]::NewGuid().ToString('N').Substring(0,12)
$message="Offline across two hops $runId"
foreach($peer in $a,$b,$c){OpenMesh $peer}
# B keeps its outgoing connection to C while accepting A on its peripheral role.
Tap-Text $b 'Relay'
Tap-Text $c 'Recipient'
Select-Destination $a $destination
Edge $c $b
Tap-Text $b 'Host mesh link'
Seen $b '^Advertising mesh'
Tap-Text $a 'Nearby'
Tap-Text $a 'Scan for nearby peers'
Seen $a '^Scan finished .* [1-9][0-9]* advertisers observed'
Tap-Text $a 'Test'
Tap-Text $a 'Find mesh host'
Seen $a "^Reported route: 2 hops via $relayId"
$check = Seen $a '^(Check reachability before sending|Waiting for signed reachability reply|Recipient replied to the recent check)$'
if ($check -eq 'Check reachability before sending') { Tap-Text $a 'Check reachability' }
Seen $a '^Recipient replied to the recent check'

function Assert-SleepingRelay {
    $power = Invoke-Adb $b @('shell','dumpsys','power')
    if (-not ($power -match 'mWakefulness=Asleep')) { throw "Relay is awake" }
    $service = Invoke-Adb $b @('shell','dumpsys','activity','services','dev.relay/.MeshService')
    if (-not ($service -match 'isForeground=true')) { throw "Relay foreground service unavailable" }
}
Tap-Text $b 'Nearby'
Seen $b '^Mesh service running'
Seen $b '^Peer .*MTU .*Last sync'
try {
    Invoke-Adb $b @('shell','svc','power','stayon','false') | Out-Null
    Invoke-Adb $b @('shell','input','keyevent','KEYCODE_SLEEP') | Out-Null
    Start-Sleep -Seconds 3
    Assert-SleepingRelay
    Tap-Text $a 'Chat'
    $inputNode = Wait-Node $a { $_.class -eq 'android.widget.EditText' } 'chat composer'
    Tap-Node $a $inputNode
    Invoke-Adb $a @('shell','input','text',$message.Replace(' ','%s')) | Out-Null
    Invoke-Adb $a @('shell','input','keyevent','4') | Out-Null
    Tap-Text $a 'Send encrypted mesh message'
    Seen $a '^Encrypted message queued$'
    Seen $a '^Delivered$'
    Select-Destination $c ($ac.Split(':')[0])
    Tap-Text $c 'Chat'
    Seen $c ('^' + [regex]::Escape($message) + '$') 'recipient chat text' | Out-Null
    $probe=Checkpoint $c latestReceived @('-e','peer',$ac.Split(':')[0])
    Checkpoint $c receive @('-e','probe',$probe,'-e','runId',$runId)
    Tap-Text $a 'Test'
    Seen $a '^No current route report'
    Checkpoint $a receipt @('-e','probe',$probe,'-e','peer',$destination,'-e','runId',$runId)
    Assert-SleepingRelay
    'PASS screen-off relay: recipient opened the new message and sender verified its receipt while relay asleep'
} finally {
    Invoke-Adb $b @('shell','input','keyevent','KEYCODE_WAKEUP') | Out-Null
    Invoke-Adb $b @('shell','wm','dismiss-keyguard') | Out-Null
}
Tap-Text $b 'Activity'
Seen $b '^Encrypted packet stored for relay$'
Checkpoint $b relay @('-e','probe',$probe)
Check-ServiceControls $c
"PASS $probe"
