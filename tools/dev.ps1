# Builds Shadow. CLion's run configurations (.run) use it.
#
#   tools\dev.ps1 plugin   the module, and copies it into TeamSpeak
#   tools\dev.ps1 server   the server, copies nothing
#   tools\dev.ps1 test     builds everything and runs all tests, copies nothing
#
# -BuildOnly copies nothing. -Target is another folder than %APPDATA%\TS3Client\plugins.
param(
    [Parameter(Mandatory = $true)][ValidateSet('plugin', 'server', 'test')][string]$What,
    [switch]$BuildOnly,
    [string]$Target = "$env:APPDATA\TS3Client\plugins"
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot
$copies = -not $BuildOnly -and $What -eq 'plugin'

function Stop-With([string]$text) {
    Write-Host ''
    Write-Host $text -ForegroundColor Red
    exit 1
}

function Assert-Closed {
    if ($copies -and (Get-Process 'ts3client*' -ErrorAction SilentlyContinue)) {
        Stop-With 'TeamSpeak is running. Close it completely (also in the tray), then click again. Nothing was copied.'
    }
}

function Find-First([string[]]$patterns) {
    foreach ($p in $patterns) {
        $found = Get-Item $p -ErrorAction SilentlyContinue | Sort-Object { [regex]::Replace($_.FullName, '\d+', { $args[0].Value.PadLeft(6, '0') }) } | Select-Object -Last 1
        if ($found) { return $found.FullName }
    }
}

function Invoke-Tool([string]$exe, [string[]]$arguments) {
    & $exe @arguments
    if ($LASTEXITCODE -ne 0) { Stop-With "That did not work, see above. Nothing was copied." }
}

function Set-Java {
    $wanted = @($env:JAVA_HOME, "$env:ProgramFiles\Java\jdk-25*", "$env:ProgramFiles\Eclipse Adoptium\jdk-25*", "$env:USERPROFILE\.jdks\*25*") | Where-Object { $_ }
    foreach ($w in $wanted) {
        $java = Find-First @($w)
        if ($java -and (Test-Path "$java\release") -and (Select-String -Path "$java\release" -Pattern 'JAVA_VERSION="25' -Quiet)) {
            $env:JAVA_HOME = $java
            return
        }
    }
    Stop-With 'No JDK 25 found. Install one, or set JAVA_HOME.'
}

function Invoke-Maven([string[]]$arguments, [string]$project = $root) {
    Set-Java
    $mvn = (Get-Command mvn.cmd -ErrorAction SilentlyContinue).Source
    if (-not $mvn) { $mvn = Find-First @("$env:USERPROFILE\.m2\wrapper\dists\apache-maven-3.9*\*\apache-maven-*\bin\mvn.cmd") }
    if (-not $mvn) { Stop-With 'Maven 3.9 was not found. Install it, or put it into PATH.' }
    Invoke-Tool $mvn (@('-B', '-ntp', '-q', '-T', '1C', '-f', "$project\pom.xml") + $arguments)
}

function Copy-Checked([string]$from, [string]$folder) {
    New-Item -ItemType Directory -Force $folder | Out-Null
    $to = Join-Path $folder (Split-Path $from -Leaf)
    Copy-Item $from $to -Force
    if ((Get-FileHash $from).Hash -ne (Get-FileHash $to).Hash) { Stop-With "$to could not be copied correctly." }
    Write-Host "  copied $(Split-Path $from -Leaf)"
}

# Neither the SDK nor the modules that Shadow uses are in a public Maven repository. Both projects are expected next to this one.
function Install-Needed([string]$project, [string]$parts, [string]$sign) {
    $folder = Join-Path (Split-Path $root) $project
    if (Test-Path "$folder\pom.xml") {
        Write-Host "Building $parts of $project"
        Invoke-Maven @('install', '-DskipTests', '-pl', $parts, '-am') $folder
    } elseif (-not (Test-Path "$env:USERPROFILE\.m2\repository\com\github\ozanaaslan\$sign")) {
        Stop-With "$parts is missing. Put the project $project next to this folder."
    }
}

$start = Get-Date
Assert-Closed
if ($copies -and -not (Test-Path "$Target\ts3jbridge_win64.dll")) {
    Stop-With "ts3jbridge is not installed in $Target yet. Install it first with 'Install plugin' in the project ts3jbridge. Nothing was copied."
}
Install-Needed 'ts3jbridge' 'ts3jbridge-sdk' 'ts3jbridge-sdk'
Install-Needed 'ts3jbridge-modules' 'ts3jbridge-direct,ts3jbridge-files' 'ts3jbridge-files'
Write-Host "Building: $What"
switch ($What) {
    'plugin' { Invoke-Maven @('package', '-DskipTests', '-pl', 'plugin', '-am') }
    'server' {
        Invoke-Maven @('package', '-DskipTests')
        Write-Host "Start it with: java -jar $root\server\target\server\shadow-server.jar"
    }
    'test' {
        Write-Host 'With all tests this takes a few minutes'
        Invoke-Maven @('package')
    }
}
if ($copies) {
    Assert-Closed # it may have been started in the meantime
    Write-Host "Copying to $Target"
    Copy-Checked "$root\plugin\target\shadow.jar" "$Target\ts3jbridge\modules"
    if (-not (Test-Path "$Target\ts3jbridge\modules\direct.jar")) { Write-Host 'Shadow also needs the module Direct connections, from ts3jbridge-modules.' -ForegroundColor Yellow }
}
Write-Host ''
Write-Host ("Done in {0:n0} s.{1}" -f ((Get-Date) - $start).TotalSeconds, $(if ($copies) { ' You can start TeamSpeak now.' })) -ForegroundColor Green
exit 0
