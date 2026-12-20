$ErrorActionPreference = "Stop"

$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$Src = Join-Path $Root "src"
$Tmp = Join-Path $Root "build_tmp"
$Classes = Join-Path $Tmp "classes"
$JarPath = Join-Path $Root "ServerManager.jar"
$StagedPath = Join-Path $Root "ServerManager.jar.new"

if (Test-Path $Tmp) {
    Remove-Item -Recurse -Force $Tmp
}
New-Item -ItemType Directory -Force -Path $Classes | Out-Null

$Files = @(Get-ChildItem -Path $Src -Recurse -Filter "*.java" | ForEach-Object { $_.FullName })
if ($Files.Count -eq 0) {
    throw "No Java sources under $Src"
}

Write-Host "Compiling $($Files.Count) files (--release 25, -Werror)..."
& javac --release 25 -Xlint:deprecation -Xlint:unchecked -Werror -encoding UTF-8 -d $Classes $Files
if ($LASTEXITCODE -ne 0) {
    throw "Compilation failed with exit code $LASTEXITCODE"
}

if (Test-Path $StagedPath) {
    Remove-Item -Force $StagedPath
}
Write-Host "Packaging JAR..."
& jar --create --file $StagedPath --main-class dev.hsm.manager.ServerManagerMain -C $Classes .
if ($LASTEXITCODE -ne 0) {
    throw "Jar packaging failed with exit code $LASTEXITCODE"
}

$OutPath = $JarPath
try {
    Move-Item -Force -Path $StagedPath -Destination $JarPath
} catch {
    $OutPath = $StagedPath
    Write-Warning "ServerManager.jar is locked by a running process; staged build at $StagedPath"
}

Remove-Item -Recurse -Force $Tmp
Write-Host "Built: $OutPath"
