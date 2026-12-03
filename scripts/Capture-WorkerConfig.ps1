param(
    [string]$ContainerName = 'mcp-api-gateway-agent-worker-1',
    [string]$OutputPath = ''
)
$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
Set-Location $repoRoot

$snapshotId = (Get-Date).ToUniversalTime().ToString('yyyyMMddTHHmmssfffZ') + '-' +
    [guid]::NewGuid().ToString('N').Substring(0, 8)
if ([string]::IsNullOrWhiteSpace($OutputPath)) {
    $snapshotDirectory = Join-Path (Join-Path $repoRoot 'reports/runtime-config-snapshots') $snapshotId
    New-Item -ItemType Directory -Path $snapshotDirectory -Force | Out-Null
    $OutputPath = Join-Path $snapshotDirectory 'production-config.json'
}
else {
    $OutputPath = [System.IO.Path]::GetFullPath($OutputPath)
    $snapshotDirectory = Split-Path -Parent $OutputPath
    New-Item -ItemType Directory -Path $snapshotDirectory -Force | Out-Null
}
if (Test-Path -LiteralPath $OutputPath) { throw "Refusing to overwrite an existing runtime snapshot: $OutputPath" }

$account = if ($env:USERDOMAIN) { "$($env:USERDOMAIN)\$($env:USERNAME)" } else { $env:USERNAME }
$grant = $account + ':(OI)(CI)F'
& icacls $snapshotDirectory /inheritance:r /grant:r $grant 'SYSTEM:(OI)(CI)F' | Out-Null
if ($LASTEXITCODE -ne 0) { throw "Could not restrict snapshot directory permissions: $snapshotDirectory" }

$inspectOutput = & docker inspect $ContainerName 2>$null
if ($LASTEXITCODE -ne 0) { throw "Could not inspect running worker container: $ContainerName" }
$container = @($inspectOutput | ConvertFrom-Json)[0]
$allowed = @(
    'MODEL_PROVIDER', 'OLLAMA_MODEL', 'OLLAMA_THINK', 'OLLAMA_CONTEXT_LENGTH',
    'OLLAMA_MAX_OUTPUT_TOKENS', 'REVIEW_OUTPUT_TOKENS', 'RECOVERY_OUTPUT_TOKENS',
    'VERIFIER_PROVIDER', 'VERIFIER_MODEL', 'VERIFIER_THINK', 'VERIFIER_OUTPUT_TOKENS',
    'REVIEW_MODE', 'REVIEW_EXECUTION_MODE', 'REVIEW_FILES_PER_BATCH',
    'REVIEW_PUBLICATION_GATE', 'REVIEW_INVESTIGATION', 'REVIEW_DISCOVERY_PASS'
)
$effective = [ordered]@{}
$sources = [ordered]@{}
foreach ($entry in $container.Config.Env) {
    $separator = $entry.IndexOf('=')
    if ($separator -lt 1) { continue }
    $key = $entry.Substring(0, $separator)
    if ($allowed -contains $key) {
        $effective[$key] = $entry.Substring($separator + 1)
        $sources[$key] = 'running container Config.Env'
    }
}
foreach ($key in $allowed) {
    if (-not $effective.Contains($key)) { throw "Required allowlisted setting is missing: $key" }
}
$effective['OLLAMA_TEMPERATURE'] = 0
$sources['OLLAMA_TEMPERATURE'] = 'OllamaModelClient request option, hard-coded'

$priorErrorActionPreference = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
$runtimeOutput = & docker exec $ContainerName java -version 2>&1
$runtimeExitCode = $LASTEXITCODE
$jarOutput = & docker exec $ContainerName sha256sum /app/mcp-api-gateway.jar 2>$null
$jarExitCode = $LASTEXITCODE
$ErrorActionPreference = $priorErrorActionPreference
if ($runtimeExitCode -ne 0) { throw 'Could not identify the Java runtime in the running worker' }
if ($jarExitCode -ne 0) { throw 'Could not fingerprint the application executable in the running worker' }
$jarHash = (($jarOutput | Select-Object -First 1).ToString().Trim() -split '\s+')[0]
if ($jarHash -notmatch '^[0-9a-fA-F]{64}$') { throw 'The worker executable returned an invalid SHA-256 fingerprint' }

$snapshot = [ordered]@{
    snapshotId = $snapshotId
    capturedAtUtc = [DateTime]::UtcNow.ToString('o')
    captureMethod = 'Allowlisted docker inspect Config.Env plus docker exec JAR SHA-256'
    container = [ordered]@{
        id = $container.Id
        name = $container.Name.TrimStart('/')
        createdAt = $container.Created
        imageReference = $container.Config.Image
        imageId = $container.Image
    }
    applicationExecutable = [ordered]@{
        path = '/app/mcp-api-gateway.jar'
        algorithm = 'SHA-256'
        sha256 = $jarHash.ToLowerInvariant()
    }
    javaRuntime = ($runtimeOutput | ForEach-Object { $_.ToString() }) -join [Environment]::NewLine
    effectiveRelevantConfiguration = $effective
    configurationSources = $sources
}
$json = $snapshot | ConvertTo-Json -Depth 8
$encoding = [System.Text.UTF8Encoding]::new($false)
[System.IO.File]::WriteAllText($OutputPath, $json + [Environment]::NewLine, $encoding)
Write-Output $OutputPath
