$ErrorActionPreference = 'Stop'
Set-Location (Split-Path -Parent $PSScriptRoot)
$image = 'maven:3.9.11-eclipse-temurin-21'
$runId = (Get-Date).ToUniversalTime().ToString('yyyyMMddTHHmmssfffZ') + '-' + [guid]::NewGuid().ToString('N').Substring(0, 8)
$runDirectory = Join-Path (Join-Path (Get-Location) 'reports/tests') $runId
$reportDirectory = Join-Path $runDirectory 'surefire-reports'
if (Test-Path -LiteralPath $runDirectory) { throw "Test evidence directory already exists: $runDirectory" }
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
$utf8NoBom = [System.Text.UTF8Encoding]::new($false)
function Get-Sha256([byte[]]$Bytes) {
    $hasher = [Security.Cryptography.SHA256]::Create()
    try { return [BitConverter]::ToString($hasher.ComputeHash($Bytes)).Replace('-', '').ToLowerInvariant() }
    finally { $hasher.Dispose() }
}
function Write-JsonNoBom([string]$Path, $Value) {
    $json = $Value | ConvertTo-Json -Depth 8
    [System.IO.File]::WriteAllText($Path, $json + [Environment]::NewLine, $utf8NoBom)
}
function Get-GitFingerprint([string]$OutputPath) {
    $gitStatus = @(& git status --porcelain=v1 --untracked-files=all)
    if ($LASTEXITCODE -ne 0) { throw 'Could not capture Git status' }
    $commit = (& git rev-parse HEAD).Trim()
    if ($LASTEXITCODE -ne 0) { throw 'Could not capture the Git commit' }

    $diffProcessInfo = New-Object System.Diagnostics.ProcessStartInfo
    $diffProcessInfo.FileName = (Get-Command git -ErrorAction Stop).Source
    $diffProcessInfo.Arguments = 'diff --binary HEAD --'
    $diffProcessInfo.WorkingDirectory = (Get-Location).Path
    $diffProcessInfo.UseShellExecute = $false
    $diffProcessInfo.RedirectStandardOutput = $true
    $diffProcess = New-Object System.Diagnostics.Process
    $diffProcess.StartInfo = $diffProcessInfo
    $null = $diffProcess.Start()
    $diffStream = New-Object System.IO.MemoryStream
    $diffProcess.StandardOutput.BaseStream.CopyTo($diffStream)
    $diffProcess.WaitForExit()
    if ($diffProcess.ExitCode -ne 0) { throw 'Could not capture the tracked Git diff' }
    $trackedDiffHash = Get-Sha256 $diffStream.ToArray()
    $diffStream.Dispose()
    $diffProcess.Dispose()

    $pathspec = @('src', 'scripts', 'fixtures', 'pom.xml')
    foreach ($name in @('compose.yaml', 'compose.override.yaml', 'compose.tools.yaml', '.mvn')) {
        if (Test-Path -LiteralPath $name) { $pathspec += $name }
    }
    $listArguments = @('ls-files', '--others', '--exclude-standard', '--') + $pathspec
    $untrackedPaths = @(& git @listArguments)
    if ($LASTEXITCODE -ne 0) { throw 'Could not enumerate untracked source inputs' }
    $untrackedInputs = @()
    foreach ($relativePath in ($untrackedPaths | Sort-Object -Unique)) {
        $fullPath = Join-Path (Get-Location) $relativePath
        if (Test-Path -LiteralPath $fullPath -PathType Leaf) {
            $item = Get-Item -LiteralPath $fullPath
            $untrackedInputs += [ordered]@{
                path = $relativePath
                sizeBytes = $item.Length
                sha256 = (Get-FileHash -LiteralPath $fullPath -Algorithm SHA256).Hash.ToLowerInvariant()
            }
        }
    }
    $capturedAt = [DateTime]::UtcNow.ToString('o')
    $identity = [ordered]@{
        gitCommit = $commit
        workingTreeDirty = ($gitStatus.Count -gt 0)
        gitStatusPorcelain = $gitStatus
        trackedDiffSha256 = $trackedDiffHash
        relevantUntrackedSourceInputs = $untrackedInputs
    }
    $identityJson = $identity | ConvertTo-Json -Depth 8 -Compress
    $fingerprint = [ordered]@{
        gitCommit = $commit
        workingTreeDirty = ($gitStatus.Count -gt 0)
        gitStatusPorcelain = $gitStatus
        trackedDiffSha256 = $trackedDiffHash
        relevantUntrackedSourceInputs = $untrackedInputs
        capturedAtUtc = $capturedAt
        fingerprintSha256 = Get-Sha256 ($utf8NoBom.GetBytes($identityJson))
    }
    Write-JsonNoBom $OutputPath $fingerprint
    return $fingerprint
}
$startedAt = [DateTime]::UtcNow.ToString('o')
$preFingerprintPath = Join-Path $runDirectory 'pre-execution-fingerprint.json'
$postFingerprintPath = Join-Path $runDirectory 'post-execution-fingerprint.json'
$preFingerprint = Get-GitFingerprint $preFingerprintPath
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
$postFingerprint = Get-GitFingerprint $postFingerprintPath
$sourceInputsChanged = $preFingerprint.fingerprintSha256 -ne $postFingerprint.fingerprintSha256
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
$evidenceComplete = ($testExitCode -eq 0 -and $xmlFiles.Count -gt 0 -and $totals.failed -eq 0 `
    -and $totals.errored -eq 0 -and $totals.skipped -eq 0 -and $totals.postgresExecuted -eq 9)
$metadata = [ordered]@{
    executionId = $runId
    gitCommit = $preFingerprint.gitCommit
    preExecutionFingerprintFile = 'pre-execution-fingerprint.json'
    preExecutionFingerprint = $preFingerprint
    postExecutionFingerprintFile = 'post-execution-fingerprint.json'
    postExecutionFingerprint = $postFingerprint
    sourceInputsChangedDuringExecution = $sourceInputsChanged
    executionEvidencePotentiallyInconsistent = $sourceInputsChanged
    executionEvidenceComplete = $evidenceComplete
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
    testCommandExitCode = $testExitCode
    exitCode = if ($evidenceComplete) { 0 } else { 1 }
}
Write-JsonNoBom (Join-Path $runDirectory 'execution.json') $metadata
Write-Output ("Test evidence: reports/tests/{0}" -f $runId)
Write-Output ("Tests={0}, failures={1}, errors={2}, skipped={3}, PostgreSQL={4}" -f `
    $totals.executed, $totals.failed, $totals.errored, $totals.skipped, $totals.postgresExecuted)
if (-not $evidenceComplete) {
    throw 'Test suite failed or its isolated evidence is incomplete'
}
