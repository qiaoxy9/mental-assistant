param([string]$BaseUrl = 'http://127.0.0.1:8080')
$ErrorActionPreference = 'Stop'
# Local mock integration checks.
function Check-Route($name, $message, $risk, $searches, $tools, $expected) {
    $before = Invoke-RestMethod -TimeoutSec 10 "$BaseUrl/mock/stats"
    $id = if ($name -eq 'alert-failure') { 'mock-alert-fail-' + [guid]::NewGuid() } else { 'mock-' + [guid]::NewGuid() }
    $file = [System.IO.Path]::GetTempFileName()
    try {
        $body = @{sessionId=$id; message=$message} | ConvertTo-Json
        [System.IO.File]::WriteAllText($file, $body, (New-Object System.Text.UTF8Encoding($false)))
        $output = (& curl.exe -sS -N --connect-timeout 3 --max-time 30 "$BaseUrl/api/chat/stream" -H 'Content-Type: application/json' --data-binary "@$file") -join "`n"
        if ($LASTEXITCODE -ne 0) { throw "curl failed: $name" }
        $requestId = $null
        foreach ($line in ($output -split "`n")) {
            if ($line.StartsWith('data:')) {
                $event = $line.Substring(5) | ConvertFrom-Json
                if (-not $event.requestId -or -not $event.type -or -not $event.code -or -not ($event.PSObject.Properties.Name -contains 'payload')) { throw "$name invalid JSON envelope" }
                if ($null -eq $requestId) { $requestId = $event.requestId }
                if ($requestId -ne $event.requestId) { throw "$name inconsistent request ID" }
            }
        }
        if ($output -notmatch ('"risk":"' + $risk + '"')) { throw "$name assessment mismatch" }
        if ($output -notmatch $expected) { throw "$name missing expected event" }
        if ($name -eq 'generation-failure') {
            if ($output -match 'event:done') { throw 'Failed generation must not send done' }
        } elseif ($output -notmatch 'event:done' -or $output -match 'event:error') { throw "$name did not finish normally" }
        if ($name -eq 'chat' -and ([regex]::Matches($output, 'event:token')).Count -lt 2) { throw 'Expected multiple streamed chunks' }
        $after = Invoke-RestMethod -TimeoutSec 10 "$BaseUrl/mock/stats"
        if (($after.searches-$before.searches) -ne $searches -or ($after.toolCalls-$before.toolCalls) -ne $tools) { throw "$name unexpected retrieval/tool count" }
        Write-Host "PASS $name"
    } finally {
        Remove-Item -LiteralPath $file -ErrorAction SilentlyContinue
        Invoke-RestMethod -TimeoutSec 10 -Method Delete "$BaseUrl/api/sessions/$id" | Out-Null
    }
}
# Local mock integration checks.
Invoke-RestMethod -TimeoutSec 10 "$BaseUrl/mock/stats" | Out-Null
Check-Route 'chat' '[CHAT] hello' 'NORMAL' 0 0 'event:token'
Check-Route 'consult' '[CONSULT] test' 'NORMAL' 1 0 'mock-doc-1'
Check-Route 'low' '[LOW] test' 'LOW' 1 0 'event:token'
Check-Route 'high' '[HIGH] test' 'HIGH' 1 1 'TOOL_ACCEPTED'
Check-Route 'unknown' 'unmarked test' 'UNKNOWN' 1 0 'mock-doc-1'
Check-Route 'retry' '[CONSULT] [RETRY]' 'NORMAL' 2 0 'mock-doc-1'
Check-Route 'empty' '[CONSULT] [EMPTY]' 'NORMAL' 2 0 '"payload":\[\]'
Check-Route 'search-failure' '[CONSULT] [SEARCH_FAIL]' 'NORMAL' 1 0 'UNAVAILABLE'
Check-Route 'alert-failure' '[HIGH] test' 'HIGH' 1 1 'FAILED_REQUIRES_REVIEW'
Check-Route 'generation-failure' '[CHAT] [GEN_FAIL]' 'NORMAL' 0 0 'event:error'
Write-Host 'All 10 mock scenarios passed.'
# Additional bounded real HTTP checks; Node 22+ is required for the regression runner.
$previousBaseUrl = $env:TEST_BASE_URL
try {
    $env:TEST_BASE_URL = $BaseUrl
    node --test (Join-Path $PSScriptRoot '../tests/http-regression.mjs')
    if ($LASTEXITCODE -ne 0) { throw 'HTTP regression checks failed' }
} finally { $env:TEST_BASE_URL = $previousBaseUrl }
