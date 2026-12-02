# Starts the Firestore emulator with docs/firestore.rules, runs the rules cases,
# then stops it. See README.md.
$ErrorActionPreference = 'Stop'

$root = Resolve-Path (Join-Path $PSScriptRoot '..\..')
$rules = Join-Path $root 'docs\firestore.rules'
$test = Join-Path $PSScriptRoot 'rules.test.cjs'
$port = 8081

$jar = $env:FIRESTORE_EMULATOR_JAR
if (-not $jar) {
    $jar = Join-Path $env:TEMP 'voicechat-firestore-emulator.jar'
    if (-not (Test-Path $jar)) {
        $url = 'https://storage.googleapis.com/firebase-preview-drop/emulator/cloud-firestore-emulator-v1.19.8.jar'
        Write-Host "Downloading the Firestore emulator to $jar ..."
        Invoke-WebRequest $url -OutFile $jar -TimeoutSec 900
    }
}

$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' } else { 'java' }
if (-not (Get-Command $java -ErrorAction SilentlyContinue) -and -not (Test-Path $java)) {
    throw "No Java found. Set JAVA_HOME to a JDK (the Gradle Adoptium 21 toolchain works)."
}

$emu = Start-Process -FilePath $java -PassThru -WindowStyle Hidden -ArgumentList @(
    '-jar', $jar, '--host', '127.0.0.1', '--port', "$port", '--rules', $rules
) -RedirectStandardOutput (Join-Path $env:TEMP 'fsemu-out.log') `
  -RedirectStandardError (Join-Path $env:TEMP 'fsemu-err.log')

try {
    $deadline = (Get-Date).AddMinutes(3)
    $ready = $false
    while (-not $ready -and (Get-Date) -lt $deadline) {
        Start-Sleep -Milliseconds 700
        try {
            $response = Invoke-WebRequest "http://127.0.0.1:$port/" -UseBasicParsing -TimeoutSec 3
            $ready = $response.StatusCode -eq 200
        } catch {
            $ready = $false
        }
    }
    if (-not $ready) { throw "The emulator did not start on port $port." }

    Push-Location $PSScriptRoot
    try {
        $env:FIRESTORE_EMULATOR_HOST = "127.0.0.1:$port"
        # The Firestore SDK logs an expected PERMISSION_DENIED to stderr for every
        # denied case; with ErrorActionPreference=Stop that would abort the run.
        $previous = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        & node $test 2> (Join-Path $env:TEMP 'voicechat-rules-node.err.log')
        $code = $LASTEXITCODE
        $ErrorActionPreference = $previous
        exit $code
    } finally {
        Pop-Location
    }
} finally {
    if ($emu -and -not $emu.HasExited) { Stop-Process -Id $emu.Id -Force }
}
