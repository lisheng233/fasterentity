# Launch the modpack client on the isolated test gameDir with quickPlaySingleplayer (ASCII only).
param(
    [string]$World = "yvhuizai",
    [switch]$NoLaunch
)
$ErrorActionPreference = 'Stop'
$pack = 'D:\programs\mc\.minecraft\versions\The Immortal Path Of Yvanchu 1.20.1-1.0pre'
$gameDir = 'D:\programs\coding\yvanchu\1.20.1fasterentity\_test\huizai_client'
$libraries = 'D:\programs\mc\.minecraft\libraries'
$assets = 'D:\programs\mc\.minecraft\assets'
$versionName = (Split-Path $pack -Leaf)

$v = Get-Content -LiteralPath (Join-Path $pack ($versionName + '.json')) -Raw -Encoding UTF8 | ConvertFrom-Json

function Test-Rules($rules) {
    if (-not $rules) { return $true }
    $ok = $false
    foreach ($r in $rules) {
        if ($r.action -eq 'allow') {
            if (-not $r.os -or $r.os.name -eq 'windows') { $ok = $true }
        } elseif ($r.action -eq 'disallow') {
            if ($r.os -and $r.os.name -eq 'windows') { $ok = $false }
        }
    }
    return $ok
}

$cp = New-Object System.Collections.Generic.List[string]
foreach ($lib in $v.libraries) {
    if (-not (Test-Rules $lib.rules)) { continue }
    $rel = $lib.downloads.artifact.path
    if (-not $rel) {
        $parts = $lib.name -split ':'
        $rel = ($parts[0] -replace '\.','/') + '/' + $parts[1] + '/' + $parts[2] + '/' + $parts[1] + '-' + $parts[2] + '.jar'
    }
    $full = Join-Path $libraries ($rel -replace '/','\')
    if (Test-Path -LiteralPath $full) { $cp.Add($full) }
}
$cp.Add((Join-Path $pack ($versionName + '.jar')))
$script:cpString = ($cp -join ';')
$script:natives = Join-Path $pack 'natives-windows-x86_64'

function Resolve-PH([string]$text) {
    return $text.
        Replace('${natives_directory}', $script:natives).
        Replace('${launcher_name}', 'PCL').
        Replace('${launcher_version}', '0').
        Replace('${classpath}', $script:cpString).
        Replace('${version_name}', $versionName).
        Replace('${primary_jar_name}', ($versionName + '.jar')).
        Replace('${library_directory}', $libraries).
        Replace('${classpath_separator}', ';').
        Replace('${game_directory}', $gameDir).
        Replace('${assets_root}', $assets).
        Replace('${assets_index_name}', $v.assetIndex.id).
        Replace('${auth_player_name}', 'lisheng').
        Replace('${auth_uuid}', '00000000000000000000000000000000').
        Replace('${auth_access_token}', '0').
        Replace('${clientid}', '0').
        Replace('${auth_xuid}', '0').
        Replace('${user_type}', 'legacy').
        Replace('${version_type}', $v.type)
}

function Expand-List($list) {
    $out = @()
    foreach ($item in $list) {
        if ($item -is [string]) { $out += (Resolve-PH $item); continue }
        if (Test-Rules $item.rules) {
            $vals = if ($item.value -is [array]) { $item.value } else { @($item.value) }
            foreach ($x in $vals) { $out += (Resolve-PH $x) }
        }
    }
    return $out
}

$jvmArgs = @(Expand-List $v.arguments.jvm) + @('-Djava.library.path=' + $script:natives, '-Xms4G', '-Xmx8G')
$gameArgs = @(Expand-List $v.arguments.game)
# drop flags with unresolved placeholders (and their value) plus bare demo flag
function Clean-Args($list) {
    $clean = New-Object System.Collections.Generic.List[string]
    foreach ($a in $list) {
        if ($a -eq '--demo') { continue }
        if ($a -like '*${*') {
            if ($clean.Count -gt 0 -and $clean[$clean.Count - 1] -like '--*') {
                $clean.RemoveAt($clean.Count - 1)
            }
            continue
        }
        $clean.Add($a)
    }
    return $clean
}
$cleanGame = @(Clean-Args $gameArgs)
foreach ($bare in @('--quickPlaySingleplayer', '--quickPlayMultiplayer', '--quickPlayRealms', '--quickPath')) {
    $idx = [Array]::IndexOf($cleanGame, $bare)
    if ($idx -ge 0 -and $idx + 1 -lt $cleanGame.Count) {
        $cleanGame = $cleanGame[0..($idx-1)] + $cleanGame[($idx+2)..($cleanGame.Count-1)]
    }
}
$allGame = $cleanGame + @('--quickPlaySingleplayer', $World, '--width', '854', '--height', '480')
$allJvm = @(Clean-Args $jvmArgs)

$java = 'D:\programs\java\jdk-17\bin\java.exe'
if (-not (Test-Path $java)) { $java = 'java' }

$argList = $allJvm + @('cpw.mods.bootstraplauncher.BootstrapLauncher') + $allGame
if ($NoLaunch) { 'CP entries: ' + $cp.Count; return }

Push-Location $gameDir
try {
    & $java @argList
    'exit=' + $LASTEXITCODE
} finally {
    Pop-Location
}
