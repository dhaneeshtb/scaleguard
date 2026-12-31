<#
.SYNOPSIS
  Build ScaleGuard from this checkout and run it for development (Windows / PowerShell). What dev.sh does elsewhere.

.DESCRIPTION
  .\dev.ps1        build what is missing, then run on http://localhost:8080/adminui/
  .\dev.ps1 -Ui    rebuild the admin UI too (after changing admin-ui\)

  Settings, certificates and databases go to .\.dev-home, never to your user folder's .scaleguard, so a development
  run cannot touch a real installation. Delete .dev-home to start clean. DEV_PORT and DEV_HTTPS_PORT change the ports.

  If Windows refuses to run the script: powershell -ExecutionPolicy Bypass -File .\dev.ps1
#>
[CmdletBinding()]
param([switch]$Ui)

$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

function Stop-With($Message) {
    Write-Host "dev.ps1: $Message" -ForegroundColor Red
    exit 1
}

function Need($Name, $Hint) {
    if (-not (Get-Command $Name -ErrorAction SilentlyContinue)) { Stop-With "$Name is required ($Hint)" }
}

# a program that ends with an error must stop the script, as "set -e" does in dev.sh
function Check($What) {
    if ($LASTEXITCODE -ne 0) { Stop-With "$What failed" }
}

if ($env:JAVA_HOME) { $env:PATH = "$env:JAVA_HOME\bin;$env:PATH" }
Need java 'Java 25, for example from https://adoptium.net'
Need mvn 'https://maven.apache.org'

# java prints its version on the error stream; through cmd so PowerShell does not take that for a failure
$first = cmd /c 'java -version 2>&1' | Select-Object -First 1
$major = 0
if ("$first" -match 'version "(\d+)') { $major = [int]$Matches[1] }
if ($major -lt 25) { Stop-With "Java 25 or newer is required, found $first" }

if ($Ui -or -not (Test-Path 'adminui\index.html')) {
    Need npm 'Node.js 22, https://nodejs.org'
    Write-Host 'Building the admin UI...'
    Push-Location 'admin-ui'
    try {
        # the steps of admin-ui/build.sh, which needs a Unix shell
        if (-not (Test-Path 'node_modules')) { npm ci --no-audit --no-fund; Check 'npm ci' }
        $env:PUBLIC_URL = '/adminui'
        $env:GENERATE_SOURCEMAP = 'false'
        npm run build
        Check 'The admin UI build'
    } finally {
        Pop-Location
    }
    New-Item -ItemType Directory -Force -Path 'adminui' | Out-Null
    if (Test-Path 'adminui\static') { Remove-Item -Recurse -Force 'adminui\static' }
    Copy-Item -Recurse -Force 'admin-ui\build\*' 'adminui\'
}

Write-Host 'Building the server...'
mvn -q -B package -DskipTests
Check 'The server build'

New-Item -ItemType Directory -Force -Path '.dev-home' | Out-Null
$passwordFile = '.dev-home\admin-password'
if (-not (Test-Path $passwordFile) -or (Get-Item $passwordFile).Length -eq 0) {
    $bytes = New-Object byte[] 9
    [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
    [System.IO.File]::WriteAllText((Join-Path $PWD $passwordFile), (($bytes | ForEach-Object { $_.ToString('x2') }) -join ''))
}
$password = (Get-Content $passwordFile -Raw).Trim()
$port = if ($env:DEV_PORT) { $env:DEV_PORT } else { '8080' }
$httpsPort = if ($env:DEV_HTTPS_PORT) { $env:DEV_HTTPS_PORT } else { '8443' }

Write-Host ''
Write-Host "  Admin UI  http://localhost:$port/adminui/"
Write-Host "  Sign in   admin / $password"
Write-Host '  Stop      Ctrl+C'
Write-Host ''

$env:SCALEGUARD_ADMIN_USER = 'admin'
$env:SCALEGUARD_ADMIN_PASSWORD = $password
# each -D option in quotes: PowerShell would split one that has a dot in its name
java "-Duser.home=$PWD\.dev-home" "-Dport=$port" "-Dsport=$httpsPort" -jar 'target\scaleguard-1.0-SNAPSHOT.jar'
exit $LASTEXITCODE
