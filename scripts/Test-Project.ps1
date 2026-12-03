$ErrorActionPreference = 'Stop'
Set-Location (Split-Path -Parent $PSScriptRoot)
$image = 'maven:3.9.11-eclipse-temurin-21'
$runId = (Get-Date).ToUniversalTime().ToString('yyyyMMddTHHmmssfffZ') + '-' + [guid]::NewGuid().ToString('N').Substring(0, 8)
$runDirectory = Join-Path (Join-Path (Get-Location) 'reports/tests') $runId
$reportDirectory = Join-Path $runDirectory 'surefire-reports'
New-Item -ItemType Directory -Path $reportDirectory -Force | Out-Null
$priorErrorActionPreference = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
$javaOutput = & docker run --rm $image java -version 2>&1
$javaExitCode = $LASTEXITCODE
$mavenOutput = & docker run --rm $image mvn -version 2>&1
$mavenExitCode = $LASTEXITCODE
$ErrorActionPreference = $priorErrorActionPreference
if ($javaExitCode) { throw 'Could not identify the Java test runtime' }
if ($mavenExitCode) { throw 'Could not identify the Maven test runtime' }
$javaRuntime = ($javaOutput | ForEach-Object { $_.ToString() }) -join [Environment]::NewLine
$mavenVersion = ($mavenOutput | ForEach-Object { $_.ToString() }) -join [Environment]::NewLine
$gitCommit = (git rev-parse HEAD).Trim()
$startedAt = [DateTime]::UtcNow.ToString('o')
$outputFile = Join-Path $runDirectory 'maven-output.log'
$priorRunId = $env:TEST_RUN_ID
$composeFiles = @('-f', 'compose.yaml')
if (Test-Path 'compose.override.yaml') { $composeFiles += @('-f', 'compose.override.yaml') }
$env:TEST_RUN_ID = $runId
try {
    $composeArguments = @('compose') + $composeFiles + @('-f', 'compose.tools.yaml', 'run', '--rm', 'checks')
    $priorErrorActionPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $composeOutput = & docker @composeArguments 2>&1
    $testExitCode = $LASTEXITCODE
}
finally {
    $ErrorActionPreference = $priorErrorActionPreference
    if ($null -eq $priorRunId) { Remove-Item Env:TEST_RUN_ID -ErrorAction SilentlyContinue }
    else { $env:TEST_RUN_ID = $priorRunId }
}
$composeOutput | Tee-Object -FilePath $outputFile
$endedAt = [DateTime]::UtcNow.ToString('o')
$totals = [ordered]@{ executed = 0; failed = 0; errored = 0; skipped = 0; postgresExecuted = 0 }
$xmlFiles = @(Get-ChildItem -LiteralPath $reportDirectory -Filter 'TEST-*.xml' -File)
foreach ($file in $xmlFiles) {
    [xml]$document = Get-Content -LiteralPath $file.FullName -Raw
    if ($document.DocumentElement.LocalName -eq 'testsuite') { $suites = @($document.DocumentElement) }
    else { $suites = @($document.SelectNodes('//testsuite')) }
    foreach ($suite in $suites) {
        $tests = [int]$suite.GetAttribute('tests')
        $totals.executed += $tests
        $totals.failed += [int]$suite.GetAttribute('failures')
        $totals.errored += [int]$suite.GetAttribute('errors')
        $totals.skipped += [int]$suite.GetAttribute('skipped')
        if ($suite.GetAttribute('name') -eq 'com.prreview.persistence.repository.PostgresJobRepositoryTest') {
            $totals.postgresExecuted += $tests
        }
    }
}
$outputHash = if (Test-Path -LiteralPath $outputFile) { (Get-FileHash -LiteralPath $outputFile -Algorithm SHA256).Hash.ToLowerInvariant() } else { $null }
$metadata = [ordered]@{
    executionId = $runId
    gitCommit = $gitCommit
    javaRuntime = $javaRuntime
    mavenVersion = $mavenVersion
    startedAtUtc = $startedAt
    endedAtUtc = $endedAt
    command = 'docker compose run --rm checks'
    mavenOutput = 'maven-output.log'
    mavenOutputSha256 = $outputHash
    surefireReportsDirectory = 'surefire-reports'
    xmlReports = @($xmlFiles | ForEach-Object { $_.Name })
    totals = $totals
    exitCode = $testExitCode
}
$metadata | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath (Join-Path $runDirectory 'execution.json') -Encoding UTF8
Write-Output ("Test evidence: reports/tests/{0}" -f $runId)
Write-Output ("Tests={0}, failures={1}, errors={2}, skipped={3}, PostgreSQL={4}" -f `
    $totals.executed, $totals.failed, $totals.errored, $totals.skipped, $totals.postgresExecuted)
if ($testExitCode -ne 0 -or $xmlFiles.Count -eq 0 -or $totals.failed -ne 0 -or $totals.errored -ne 0 `
        -or $totals.skipped -ne 0 -or $totals.postgresExecuted -ne 9) {
    throw 'Test suite failed or its isolated evidence is incomplete'
}
