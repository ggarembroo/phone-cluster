param(
  [string]$JavaHome = $env:JAVA_HOME
)
$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
if ($JavaHome) {
  $javac = Join-Path $JavaHome 'bin\javac.exe'
  $java = Join-Path $JavaHome 'bin\java.exe'
} else {
  $jc = Get-Command javac -ErrorAction SilentlyContinue
  $jv = Get-Command java -ErrorAction SilentlyContinue
  $javac = if ($jc) { $jc.Source } else { $null }
  $java = if ($jv) { $jv.Source } else { $null }
}
if (-not $javac -or -not (Test-Path $javac)) {
  Write-Error 'JDK 17 not found. Set JAVA_HOME (or pass -JavaHome C:\path\to\jdk-17).'
  exit 2
}
$out = Join-Path $repo 'build\pc\classes'
$work = Join-Path $repo 'build\pc\work'
Remove-Item -Recurse -Force $out, $work -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path $out, $work | Out-Null
$sources = @(Get-ChildItem (Join-Path $repo 'app\src\main\java\ai\phonecluster\stand\core\*.java') | ForEach-Object { $_.FullName })
$sources += (Join-Path $repo 'tools\pc\PcHarness.java')
$sources += (Join-Path $repo 'tools\pc\PcServe.java')
& $javac -encoding UTF-8 -nowarn -source 17 -target 17 -d $out @sources
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& $java -cp $out PcHarness $work
exit $LASTEXITCODE
