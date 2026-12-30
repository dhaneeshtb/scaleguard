<#
.SYNOPSIS
  ScaleGuard local development launcher (Windows / PowerShell).

.DESCRIPTION
  PowerShell counterpart of dev.sh: loads .env, installs frontend
  dependencies, builds the backend (skipping tests), starts it, waits for
  the health check, then runs the admin UI dev server. Press Ctrl+C to
  stop both.

.EXAMPLE
  .\dev.ps1
  .\dev.ps1 -FrontendOnly
  .\dev.ps1 -SkipBuild
#>
[CmdletBinding()]
param(
    [switch]$FrontendOnly,
    [switch]$SkipBuild,
    [switch]$Help
)

$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

if ($Help) {
    Get-Help $PSCommandPath -Detailed
    exit 0
}

# Load .env (KEY=value lines) into the environment, like dev.sh does.
if (Test-Path '.env') {
    Get-Content '.env' | ForEach-Object {
        if ($_ -match '^\s*([^#=]+)=(.*)$') {
            [Environment]::SetEnvironmentVariable($Matches[1].Trim(), $Matches[2].Trim(), 'Process')
        }
    }
}

$env:SERVER_PORT = if ($env:SERVER_PORT) { $env:SERVER_PORT } else { '8080' }
$env:FRONTEND_PORT = if ($env:FRONTEND_PORT) { $env:FRONTEND_PORT } else { '5173' }

function Require-Command($Name, $Hint) {
    if (-not (Get-Command $Name -ErrorAction SilentlyContinue)) {
        Write-Error "$Name not found. $Hint"
        exit 1
    }
}

Require-Command 'node' 'Install Node.js 20+ from https://nodejs.org'
Require-Command 'npm' 'Install Node.js 20+ from https://nodejs.org'

Write-Host 'Installing frontend dependencies (admin-ui)...'
Push-Location 'admin-ui'
try { npm install } finally { Pop-Location }
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$backend = $null
try {
    if (-not $FrontendOnly) {
        Require-Command 'java' 'Install a JDK 25 and make sure java is on PATH.'
        $javaVersion = (java -version 2>&1 | Select-Object -First 1)
        Write-Host "Java: $javaVersion"

        if (-not $SkipBuild) {
            Write-Host 'Building backend (skipping tests)...'
            if (Test-Path '.\mvnw.cmd') { .\mvnw.cmd package -DskipTests }
            else { Require-Command 'mvn' 'Install Maven or add the Maven wrapper.'; mvn package -DskipTests }
            if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
        }

        $jar = Get-ChildItem 'target\*.jar' -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -notmatch 'sources|javadoc' } |
            Select-Object -First 1
        if (-not $jar) {
            Write-Error 'No backend jar found in target\. Run without -SkipBuild first.'
            exit 1
        }

        Write-Host "Starting backend on port $env:SERVER_PORT..."
        $backend = Start-Process java -ArgumentList @('-jar', $jar.FullName) -NoNewWindow -PassThru

        $healthUrl = "http://localhost:$env:SERVER_PORT/actuator/health"
        Write-Host "Waiting for backend health check at $healthUrl ..."
        $deadline = (Get-Date).AddSeconds(120)
        while ((Get-Date) -lt $deadline) {
            if ($backend.HasExited) {
                Write-Error "Backend exited early with code $($backend.ExitCode)."
                exit $backend.ExitCode
            }
            try {
                $response = Invoke-WebRequest -Uri $healthUrl -UseBasicParsing -TimeoutSec 2
                if ($response.StatusCode -eq 200) { break }
            } catch {
                Start-Sleep -Seconds 2
            }
        }
    }

    Write-Host "Starting admin UI on port $env:FRONTEND_PORT (Ctrl+C stops everything)..."
    Push-Location 'admin-ui'
    try {
        npm run dev -- --port $env:FRONTEND_PORT
    } finally {
        Pop-Location
    }
} finally {
    if ($backend -and -not $backend.HasExited) {
        Write-Host 'Stopping backend...'
        Stop-Process -Id $backend.Id -Force -ErrorAction SilentlyContinue
    }
}
