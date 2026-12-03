$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
Set-Location $repoRoot

$image = 'maven:3.9.11-eclipse-temurin-21'
$runId = (Get-Date).ToUniversalTime().ToString('yyyyMMddTHHmmssfffZ') + '-' +
    [guid]::NewGuid().ToString('N').Substring(0, 8)
$testRunDirectory = Join-Path (Join-Path $repoRoot 'reports/tests') $runId
$testReportDirectory = Join-Path $testRunDirectory 'surefire-reports'
$privateRunDirectory = Join-Path (Join-Path $repoRoot 'reports/phase3/semantic-replays') $runId
New-Item -ItemType Directory -Path $testReportDirectory -Force | Out-Null
New-Item -ItemType Directory -Path $privateRunDirectory -Force | Out-Null

$account = if ($env:USERDOMAIN) { "$($env:USERDOMAIN)\$($env:USERNAME)" } else { $env:USERNAME }
$grant = $account + ':(OI)(CI)F'
foreach ($directory in @($testRunDirectory, $privateRunDirectory)) {
    & icacls $directory /inheritance:r /grant:r $grant 'SYSTEM:(OI)(CI)F' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Could not restrict evidence directory permissions: $directory" }
}

$productionConfigPath = Join-Path $privateRunDirectory 'production-config.json'
& (Join-Path $PSScriptRoot 'Capture-WorkerConfig.ps1') `
    -ContainerName 'mcp-api-gateway-agent-worker-1' -OutputPath $productionConfigPath | Out-Null
$productionConfigHash = (Get-FileHash -LiteralPath $productionConfigPath -Algorithm SHA256).Hash.ToLowerInvariant()

$priorErrorActionPreference = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
$javaOutput = & docker run --rm $image java -version 2>&1
$javaExitCode = $LASTEXITCODE
$mavenOutput = & docker run --rm $image mvn -version 2>&1
$mavenExitCode = $LASTEXITCODE
$ErrorActionPreference = $priorErrorActionPreference
if ($javaExitCode -ne 0) { throw 'Could not identify the Java replay runtime' }
if ($mavenExitCode -ne 0) { throw 'Could not identify the Maven replay runtime' }
$javaRuntime = ($javaOutput | ForEach-Object { $_.ToString() }) -join [Environment]::NewLine
$mavenVersion = ($mavenOutput | ForEach-Object { $_.ToString() }) -join [Environment]::NewLine
$gitCommit = (git rev-parse HEAD).Trim()
$diffText = @(& git diff --binary HEAD --)
$diffHash = [System.Security.Cryptography.SHA256]::Create()
try {
    $diffSha256 = [BitConverter]::ToString($diffHash.ComputeHash(
        [System.Text.Encoding]::UTF8.GetBytes(($diffText -join "`n")))).Replace('-', '').ToLowerInvariant()
}
finally {
    $diffHash.Dispose()
}

$startedAt = [DateTime]::UtcNow
$startedAtText = $startedAt.ToString('o')
$outputFile = Join-Path $testRunDirectory 'maven-output.log'
$containerEvidencePath = "/workspace/reports/phase3/semantic-replays/$runId"
$containerProductionConfigPath = "$containerEvidencePath/production-config.json"
$containerArguments = @(
    'run', '--rm',
    '-v', "$($repoRoot):/workspace",
    '-v', "$($testReportDirectory):/workspace/target/surefire-reports",
    '-v', 'mcp-review-m2:/root/.m2',
    '-w', '/workspace',
    '-e', "VERIFIER_REPLAY_DIR=$containerEvidencePath",
    '-e', "VERIFIER_REPLAY_STARTED_AT_UTC=$startedAtText",
    '-e', "VERIFIER_REPLAY_GIT_COMMIT=$gitCommit",
    '-e', "VERIFIER_REPLAY_DIFF_SHA256=$diffSha256",
    '-e', "VERIFIER_REPLAY_MAVEN_VERSION=$mavenVersion",
    '-e', "VERIFIER_REPLAY_PRODUCTION_CONFIG=$containerProductionConfigPath",
    $image, 'mvn', '--batch-mode', '--offline',
    '-Dtest=VerifierCorpusReplay',
    '-Dsurefire.failIfNoSpecifiedTests=true',
    'test'
)
$priorErrorActionPreference = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
$output = & docker @containerArguments 2>&1
$testExitCode = $LASTEXITCODE
$ErrorActionPreference = $priorErrorActionPreference
$output | Tee-Object -FilePath $outputFile
$endedAt = [DateTime]::UtcNow
$xmlFiles = @(Get-ChildItem -LiteralPath $testReportDirectory -Filter 'TEST-*.xml' -File)
$totals = [ordered]@{ executed = 0; failed = 0; errored = 0; skipped = 0 }
foreach ($file in $xmlFiles) {
    [xml]$document = Get-Content -LiteralPath $file.FullName -Raw
    if ($document.DocumentElement.LocalName -eq 'testsuite') {
        $suites = @($document.DocumentElement)
    } else {
        $suites = @($document.SelectNodes('//testsuite'))
    }
    foreach ($suite in $suites) {
        $totals.executed += [int]$suite.GetAttribute('tests')
        $totals.failed += [int]$suite.GetAttribute('failures')
        $totals.errored += [int]$suite.GetAttribute('errors')
        $totals.skipped += [int]$suite.GetAttribute('skipped')
    }
}
$outputHash = if (Test-Path -LiteralPath $outputFile) {
    (Get-FileHash -LiteralPath $outputFile -Algorithm SHA256).Hash.ToLowerInvariant()
} else { $null }
$metadata = [ordered]@{
    executionId = $runId
    gitCommit = $gitCommit
    gitDiffSha256 = $diffSha256
    javaRuntime = $javaRuntime
    mavenVersion = $mavenVersion
    productionConfigurationSnapshot = "../phase3/semantic-replays/$runId/production-config.json"
    productionConfigurationSnapshotSha256 = $productionConfigHash
    startedAtUtc = $startedAtText
    endedAtUtc = $endedAt.ToString('o')
    durationSeconds = [Math]::Round(($endedAt - $startedAt).TotalSeconds, 3)
    command = 'docker run maven:3.9.11-eclipse-temurin-21 mvn --batch-mode --offline -Dtest=VerifierCorpusReplay test'
    mavenOutput = 'maven-output.log'
    mavenOutputSha256 = $outputHash
    surefireReportsDirectory = 'surefire-reports'
    xmlReports = @($xmlFiles | ForEach-Object { $_.Name })
    totals = $totals
    replayArtifactsDirectory = "../phase3/semantic-replays/$runId"
    evidencePermissions = 'Restricted to current user and SYSTEM'
    exitCode = $testExitCode
}
$metadata | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath (
    Join-Path $testRunDirectory 'execution.json') -Encoding UTF8
Write-Output ("Frozen verifier evidence: reports/phase3/semantic-replays/{0}" -f $runId)
Write-Output ("Test execution evidence: reports/tests/{0}" -f $runId)
Write-Output ("Tests={0}, failures={1}, errors={2}, skipped={3}" -f `
    $totals.executed, $totals.failed, $totals.errored, $totals.skipped)
if ($testExitCode -ne 0 -or $xmlFiles.Count -eq 0 -or $totals.executed -ne 1 `
        -or $totals.failed -ne 0 -or $totals.errored -ne 0 -or $totals.skipped -ne 0) {
    throw 'Frozen verifier replay failed or its isolated evidence is incomplete'
}
