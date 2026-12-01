$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$service = Join-Path $project 'knowledge-service'
if (-not $env:CHROMA_PATH) {
    $env:CHROMA_PATH = Join-Path $service 'data/project-knowledge-qwen3'
}
Push-Location $service
try {
    & ./.venv/Scripts/python.exe -m uvicorn app:app --host 127.0.0.1 --port 9002 --workers 1
    if ($LASTEXITCODE -ne 0) { throw "Knowledge service exited with code $LASTEXITCODE" }
} finally {
    Pop-Location
}
