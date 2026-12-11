$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$powershell = (Get-Command powershell.exe -ErrorAction Stop).Source
$started = @()
$skipped = @()

function Start-ServiceWindow {
    param(
        [string]$Name,
        [string]$Directory,
        [string]$Command
    )

    $escapedDirectory = $Directory.Replace("'", "''")
    $childCommand = "Set-Location -LiteralPath '$escapedDirectory'; $Command"
    $process = Start-Process -FilePath $powershell `
        -ArgumentList @('-NoExit', '-Command', $childCommand) `
        -WorkingDirectory $Directory `
        -PassThru
    $script:started += [pscustomobject]@{
        Name = $Name
        ProcessId = $process.Id
    }
}

$frontendPath = Join-Path $root 'frontend-react'
if (-not (Test-Path -LiteralPath $frontendPath -PathType Container)) {
    $skipped += 'Frontend: no existe frontend-react.'
} else {
    $frontendPackage = Join-Path $frontendPath 'package.json'
    if (-not (Test-Path -LiteralPath $frontendPackage -PathType Leaf)) {
        $skipped += 'Frontend: falta frontend-react\package.json.'
    } else {
        $frontendConfig = Get-Content -LiteralPath $frontendPackage -Raw | ConvertFrom-Json
        $frontendScript = if ($frontendConfig.scripts.dev) { 'dev' } elseif ($frontendConfig.scripts.start) { 'start' } else { $null }
        if ($frontendScript) {
            if (Get-Command npm.cmd -ErrorAction SilentlyContinue) {
                Start-ServiceWindow 'Frontend' $frontendPath "npm.cmd run $frontendScript"
            } else {
                $skipped += 'Frontend: npm.cmd no está disponible en PATH.'
            }
        } else {
            $skipped += 'Frontend: package.json no define script dev ni start.'
        }
    }
}

$backendPath = Join-Path $root 'core-java'
if (-not (Test-Path -LiteralPath $backendPath -PathType Container)) {
    $skipped += 'Backend: no existe core-java.'
} elseif (-not (Test-Path -LiteralPath (Join-Path $backendPath 'pom.xml') -PathType Leaf)) {
    $skipped += 'Backend: falta core-java\pom.xml.'
} else {
    $mavenCommand = Get-Command mvn.cmd -ErrorAction SilentlyContinue
    if ($mavenCommand) {
        Start-ServiceWindow 'Backend' $backendPath 'mvn.cmd spring-boot:run'
    } else {
        $mavenHome = Join-Path $HOME '.maven'
        $mavenExecutables = @(Get-ChildItem -LiteralPath $mavenHome -Directory -ErrorAction SilentlyContinue |
            Sort-Object LastWriteTime -Descending |
            ForEach-Object { Join-Path $_.FullName 'bin\mvn.cmd' } |
            Where-Object { Test-Path -LiteralPath $_ -PathType Leaf })
        if ($mavenExecutables) {
            Start-ServiceWindow 'Backend' $backendPath "& '$($mavenExecutables[0].Replace("'", "''"))' spring-boot:run"
        } else {
            $skipped += 'Backend: mvn.cmd no está disponible en PATH ni en %USERPROFILE%\.maven.'
        }
    }
}

$workerPath = Join-Path $root 'ai-worker-ts'
if (-not (Test-Path -LiteralPath $workerPath -PathType Container)) {
    $skipped += 'Worker: no existe ai-worker-ts.'
} else {
    $workerPackage = Join-Path $workerPath 'package.json'
    if (-not (Test-Path -LiteralPath $workerPackage -PathType Leaf)) {
        $skipped += 'Worker: falta ai-worker-ts\package.json.'
    } else {
        $workerConfig = Get-Content -LiteralPath $workerPackage -Raw | ConvertFrom-Json
        $workerScript = if ($workerConfig.scripts.dev) { 'dev' } elseif ($workerConfig.scripts.start) { 'start' } else { $null }
        if ($workerScript) {
            if (Get-Command npm.cmd -ErrorAction SilentlyContinue) {
                Start-ServiceWindow 'Worker' $workerPath "npm.cmd run $workerScript"
            } else {
                $skipped += 'Worker: npm.cmd no está disponible en PATH.'
            }
        } else {
            $skipped += 'Worker: package.json no define script dev ni start.'
        }
    }
}

foreach ($service in $started) {
    Write-Host "Iniciado $($service.Name) (PID $($service.ProcessId))."
}
foreach ($message in $skipped) {
    Write-Warning $message
}
if ($started.Count -eq 0) {
    throw 'No se pudo iniciar ningún servicio. Revisa las rutas y herramientas indicadas.'
}
