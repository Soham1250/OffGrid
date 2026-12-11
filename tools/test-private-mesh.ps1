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
    do {
        $seen = @(Read-Screen $peer)
        if ($seen | Where-Object { $_.text -like '*responding*' }) {
            $wait = $seen | Where-Object text -eq 'Wait' | Select-Object -First 1
            if ($wait) { Tap-Node $peer $wait }
        }
        $found = $seen | Where-Object $match | Select-Object -First 1
        if ($found) { return $found }
        Start-Sleep -Milliseconds 300
    } while ([DateTime]::UtcNow -lt $deadline)
    $states = $seen | Where-Object { $_.text -and $_.text.Length -lt 100 } | ForEach-Object text
    throw "$peer did not show $label. State: $($states -join ' | ')"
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
function Seen($peer,$pattern){(Wait-Node $peer { $_.text -match $pattern } $pattern 90).text}
function OpenMesh($peer){
Invoke-Adb $peer @('shell','am','start','-W','-n','dev.relay/.MainActivity') | Out-Null
$screen=Seen $peer '^(Accept and continue|Open mesh test)$'
if($screen -eq 'Accept and continue'){Tap-Text $peer $screen}
Tap-Text $peer 'Open mesh test'
}
function Edge($hostPhone,$client){
Tap-Text $hostPhone 'Host mesh link'
Seen $hostPhone '^Advertising mesh'
Tap-Text $client 'Find mesh host'
Seen $client '^Mesh inventory synchronized'
}
foreach($peer in $a,$b,$c){
$end=[datetime]::UtcNow.AddMinutes(4)
while((& $adb -s $peer shell getprop sys.boot_completed 2>$null) -ne '1'){if([datetime]::UtcNow -gt $end){throw "boot timeout $peer"};Start-Sleep -Seconds 2}
Invoke-Adb $peer @('install','-r','-g','app/build/outputs/apk/debug/app-debug.apk')
Invoke-Adb $peer @('shell','cmd','connectivity','airplane-mode','enable') | Out-Null
Start-Sleep -Seconds 4
foreach($cmd in 'svc wifi disable','cmd bluetooth_manager enable','wm size 720x1280','wm density 150','svc power stayon true','input keyevent KEYCODE_WAKEUP','wm dismiss-keyguard'){ Invoke-Adb $peer (@('shell')+$cmd.Split(' ')) | Out-Null }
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
Checkpoint $a trust @('-e','card',$cc)
Checkpoint $c trust @('-e','card',$ac)
$probe=Checkpoint $a send @('-e','peer',$cc.Split(':')[0])
"Queued $probe"
foreach($peer in $a,$b){OpenMesh $peer}
Edge $a $b
Invoke-Adb $a @('shell','am','force-stop','dev.relay')
Checkpoint $b relay @('-e','probe',$probe)
OpenMesh $b
OpenMesh $c
Edge $c $b
Checkpoint $c receive @('-e','probe',$probe)
Invoke-Adb $b @('shell','am','force-stop','dev.relay')
OpenMesh $b
OpenMesh $a
Edge $a $b
Checkpoint $a receipt @('-e','probe',$probe,'-e','peer',$cc.Split(':')[0])
"PASS $probe"
