# Build with .\gradlew.bat installDist first. Stop the processes with Ctrl+C.
$ErrorActionPreference = 'Stop'
$labRoot = Split-Path -Parent $PSScriptRoot
$labDistribution = Join-Path $labRoot 'build/install/ebike-repair-microservices-lab4/lib'
if (-not (Test-Path $labDistribution)) {
    throw 'Build the distribution first: .\gradlew.bat installDist'
}
$labJava = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin/java.exe' } else { (Get-Command java.exe).Source }
$labLogs = Join-Path $labRoot 'build/service-logs'
New-Item -ItemType Directory -Force $labLogs | Out-Null
$labProcesses = @()
try {
    foreach ($labService in 'broker','catalog','schedule','orders','payment','notification','masters','gateway') {
        $labArguments = '-XX:ActiveProcessorCount=2 -cp "{0}/*" ru.ebike.lab4.MicroserviceRuntime {1}' -f $labDistribution, $labService
        $labProcesses += Start-Process -FilePath $labJava -ArgumentList $labArguments -PassThru -WindowStyle Hidden `
            -RedirectStandardOutput (Join-Path $labLogs "$labService.out.log") `
            -RedirectStandardError (Join-Path $labLogs "$labService.err.log")
    }
    Start-Sleep -Seconds 2
    if (@($labProcesses | Where-Object HasExited).Count -gt 0) { throw "A component stopped. Check $labLogs" }
    Write-Host "API Gateway: http://127.0.0.1:3000"
    Write-Host "Logs: $labLogs. Press Ctrl+C to stop."
    while (@($labProcesses | Where-Object HasExited).Count -eq 0) { Start-Sleep -Seconds 1 }
    throw "A component stopped. Check $labLogs"
} finally {
    $labProcesses | Where-Object { -not $_.HasExited } | Stop-Process
}
