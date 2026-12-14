$ErrorActionPreference='Stop'
$key=(Get-Content (Join-Path $PSScriptRoot '../.local/internal.key') -Raw).Trim()
Invoke-RestMethod -Method Post 'http://127.0.0.1:8120/internal/rebuild' -Headers @{'X-Internal-Key'=$key}
