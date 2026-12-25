# couchside.ps1: the Windows launcher, doing what bin/couchside does on Linux (see README.md).
#
#   couchside                                  list the projects it knows
#   couchside add NAME SOURCE [BRANCH] [DIR]   remember a project: SOURCE is a folder or a git URL; BRANCH (default main)
#                                              and DIR (the Gradle project's folder inside the repo, default .) for a URL
#   couchside menu NAME [ICON]                 add Couchside to the Start menu, opening NAME
#   couchside NAME [flags]                     update NAME (a git source is pulled), rebuild it if anything changed, open it
#     --no-update     open what's built without pulling or building
#     --rebuild       build now even if nothing changed, then exit
#     anything else goes to the simulator: --app, --fire-tv, --light, --fullscreen, --set NAME=VALUE, --control=N
#
# Projects are listed in ~\.config\couchside\projects (NAME SOURCE [BRANCH] [DIR] per line), as on Linux. A git source
# gets its own clone in ~\.local\share\couchside\src\NAME, each built app lives in ~\.local\share\couchside\apps\NAME
# with its logs next to it, and what the app saves (sign-in, settings) in %APPDATA%\Couchside\data\NAME.
$ErrorActionPreference = 'Stop'
$Sim = Split-Path -Parent $PSScriptRoot
$Config = if ($env:XDG_CONFIG_HOME) { "$env:XDG_CONFIG_HOME\couchside" } else { "$HOME\.config\couchside" }
$Data = if ($env:XDG_DATA_HOME) { "$env:XDG_DATA_HOME\couchside" } else { "$HOME\.local\share\couchside" }
$Projects = "$Config\projects"
if (-not $env:JAVA_HOME) {
  $env:JAVA_HOME = Get-ChildItem "$env:ProgramFiles\Eclipse Adoptium" -Directory -Filter 'jdk-21*' -ErrorAction SilentlyContinue |
    Sort-Object Name | Select-Object -Last 1 -ExpandProperty FullName
}
if (-not $env:ANDROID_HOME) { $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk" }
New-Item -ItemType Directory -Force $Config, "$Data\apps", "$Data\src" | Out-Null
if (-not (Test-Path $Projects)) { New-Item -ItemType File $Projects | Out-Null }

function Notify($text) {
  Write-Host $text
  try {
    Add-Type -AssemblyName System.Windows.Forms, System.Drawing
    $n = New-Object System.Windows.Forms.NotifyIcon
    $n.Icon = [System.Drawing.SystemIcons]::Information
    $n.Visible = $true
    $n.ShowBalloonTip(8000, 'Couchside', $text, 'Info')
    Start-Sleep -Milliseconds 200
  } catch {}
}
function Project($name) { Get-Content $Projects | Where-Object { ($_ -split '\s+')[0] -eq $name } | Select-Object -First 1 }
function Gitq { $ErrorActionPreference = 'Continue'; & git.exe @args 2>$null }

switch ($args[0]) {
  $null {
    if ((Get-Item $Projects).Length -eq 0) { 'No projects yet: couchside add NAME SOURCE [BRANCH] [DIR]' } else { Get-Content $Projects }
    exit 0
  }
  'add' {
    if ($args.Count -lt 3) { 'couchside add NAME SOURCE [BRANCH] [DIR]'; exit 1 }
    $src = $args[2]; if (Test-Path $src -PathType Container) { $src = (Resolve-Path $src).Path }
    $branch = if ($args.Count -ge 4) { $args[3] } else { 'main' }
    $dir = if ($args.Count -ge 5) { $args[4] } else { '.' }
    $lines = @(Get-Content $Projects | Where-Object { ($_ -split '\s+')[0] -ne $args[1] }) + "$($args[1]) $src $branch $dir"
    Set-Content -Encoding ascii $Projects $lines
    "Added $($args[1]). Open it with: couchside $($args[1])"; exit 0
  }
  'menu' {
    if ($args.Count -lt 2 -or -not (Project $args[1])) { 'couchside menu NAME [ICON], for a project couchside knows'; exit 1 }
    $name = $args[1]
    $icon = if ($args.Count -ge 3) { $args[2] } else { "$Sim\art\couchside.ico" }
    $lnk = "$env:APPDATA\Microsoft\Windows\Start Menu\Programs\Couchside.lnk"
    $s = (New-Object -ComObject WScript.Shell).CreateShortcut($lnk)
    $s.TargetPath = "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe"
    $s.Arguments = "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$PSCommandPath`" $name"
    $s.WorkingDirectory = $Sim
    if (Test-Path $icon) { $s.IconLocation = $icon }
    $s.Description = "$name on a simulated TV, updated and rebuilt when you open it"
    $s.Save()
    "Added Couchside (opening $name) to the Start menu."; exit 0
  }
}

$name = $args[0]
$line = Project $name
if (-not $line) { "couchside doesn't know `"$name`". Add it: couchside add $name SOURCE [BRANCH] [DIR]"; exit 1 }
$null, $source, $branch, $subdir = $line -split '\s+'
$app = "$Data\apps\$name"

$update = $true; $rebuild = $false; $rest = @()
foreach ($a in $args[1..($args.Count)]) {
  switch ($a) { '--no-update' { $update = $false } '--rebuild' { $rebuild = $true } $null {} default { $rest += $a } }
}

# The project's checkout: the folder itself, or couchside's own clone of the repo.
if (Test-Path $source -PathType Container) { $repo = $source } else {
  $repo = "$Data\src\$name"
  if (-not (Test-Path "$repo\.git")) { git clone -q --branch $branch $source $repo }
  if ($update) {
    Gitq -C $repo fetch -q origin $branch
    if ($LASTEXITCODE -eq 0 -and (Gitq -C $repo rev-parse HEAD) -ne (Gitq -C $repo rev-parse FETCH_HEAD)) {
      Gitq -C $repo reset -q --hard FETCH_HEAD
      Notify "Updating $name to $((Gitq -C $repo log -1 --format=%s) | ForEach-Object { $_.Substring(0, [Math]::Min(80, $_.Length)) })..."
    }
  }
}
$target = (Resolve-Path (Join-Path $repo ($subdir, '.' -ne $null)[0])).Path

# What a build is of: the project's commit and edits, couchside's, and the project's profile. A change to any rebuilds.
$profileDir = "$(if ($env:COUCHSIDE_PROFILES) { $env:COUCHSIDE_PROFILES } else { "$Config\profiles" })\$name"
function Stamp {
  $parts = foreach ($d in @($repo, $Sim) + @($profileDir | Where-Object { Test-Path $_ })) {
    if (Gitq -C $d rev-parse -q --show-toplevel | Where-Object { (Resolve-Path $_).Path -eq (Resolve-Path $d).Path }) {
      Gitq -C $d rev-parse HEAD; (Gitq -C $d diff HEAD -- .) -join "`n"; (Gitq -C $d ls-files -o --exclude-standard) -join "`n"
    } else {
      Get-ChildItem -Recurse -File $d | Where-Object FullName -notmatch '\\build\\' | ForEach-Object { "$($_.FullName) $($_.LastWriteTimeUtc.Ticks)" }
    }
  }
  $sha = [System.Security.Cryptography.SHA1]::Create()
  ($sha.ComputeHash([Text.Encoding]::UTF8.GetBytes(($parts -join "`n"))) | ForEach-Object { $_.ToString('x2') }) -join ''
}

# Build and swap the result in whole, so a failed build leaves the last good one in place.
function Build {
  Remove-Item -Recurse -Force "$app.new" -ErrorAction SilentlyContinue
  $log = "$Data\apps\$name.build.log"
  # Waited on by hand: Start-Process -Wait also waits for the Gradle daemon the build starts, which never exits.
  $p = Start-Process "$Sim\gradlew.bat" -WorkingDirectory $Sim -NoNewWindow -PassThru `
    -ArgumentList '--console=plain', '-q', ':app:stage', "`"-Ptarget=$target`"", "`"-Pstage=$app.new`"" `
    -RedirectStandardOutput $log -RedirectStandardError "$log.err"
  $null = $p.Handle # Kept open, or ExitCode comes back empty.
  $p.WaitForExit()
  Get-Content "$log.err" | Add-Content $log; Remove-Item "$log.err"
  if ($p.ExitCode -ne 0) { return $false }
  Set-Content -Encoding ascii "$app.new\stamp" (Stamp)
  if (-not (Swap)) { Notify "$name is open, so the new build takes over when you next open it." }
  return $true
}

# Puts a finished build in place of the one in use. Windows won't move a folder whose files the app has open, so while
# it runs the new build waits beside it, and the next launch swaps it in.
function Swap {
  if (-not (Test-Path "$app.new\stamp")) { return $true }
  Remove-Item -Recurse -Force "$app.old" -ErrorAction SilentlyContinue
  try {
    if (Test-Path $app) { Move-Item $app "$app.old" -ErrorAction Stop }
  } catch { return $false }
  Move-Item "$app.new" $app
  Remove-Item -Recurse -Force "$app.old" -ErrorAction SilentlyContinue
  return $true
}

$null = Swap
if (($update -or $rebuild) -and ($rebuild -or -not (Test-Path $app) -or (Stamp) -ne (Get-Content "$app\stamp" -ErrorAction SilentlyContinue))) {
  if (-not (Test-Path $app)) { Notify "Building $name for the first time (a few minutes)..." }
  if (-not (Build)) {
    Notify "$name didn't build (see $Data\apps\$name.build.log).$(if (Test-Path $app) { ' Opening the last one.' })"
    if (-not (Test-Path $app)) { exit 1 }
  }
}
if ($rebuild) { exit 0 }
if (-not (Test-Path $app)) { Notify "$name isn't built yet (see $Data\apps\$name.build.log)."; exit 1 }

# COUCHSIDE_JAVA_OPTS adds JVM flags (-Dskiko.fps.enabled=true logs the frame rate). JavaCPP (FFmpeg's bindings) stalls
# every allocation once the process uses more than twice the heap, which a window, Skia and the GPU reach: maxPhysicalBytes=0.
$cp = (Get-Content "$app\classpath.txt" | Where-Object { $_ }) -join ';'
$jvm = @('-Xmx1g', '-XX:+UseZGC', '-Dsun.java2d.uiScale.enabled=true', '-Dorg.bytedeco.javacpp.maxPhysicalBytes=0') + @(($env:COUCHSIDE_JAVA_OPTS -split '\s+') | Where-Object { $_ }) +
  @('--enable-native-access=ALL-UNNAMED', '-cp', "`"$cp`"", 'couchside.MainKt') + ($rest | ForEach-Object { "`"$_`"" })
$p = Start-Process -FilePath "$env:JAVA_HOME\bin\javaw.exe" -ArgumentList $jvm -WorkingDirectory $app -PassThru -Wait `
  -RedirectStandardOutput "$Data\apps\$name.log" -RedirectStandardError "$Data\apps\$name.err.log"
exit $p.ExitCode
