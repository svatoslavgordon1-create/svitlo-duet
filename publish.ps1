# Copies ..\index.html into this GitHub Pages repo and pushes it (site updates in ~1 minute).
# Stamps APP_VERSION with the publish time, so open apps notice the update and offer "Оновити".
# ASCII only on purpose. Usage: powershell -File publish.ps1 "what changed"
param([string]$msg = 'Update animations')
$env:Path = [Environment]::GetEnvironmentVariable('Path','Machine') + ';' + [Environment]::GetEnvironmentVariable('Path','User')
Set-Location $PSScriptRoot
$utf8 = New-Object System.Text.UTF8Encoding $false
$src = [System.IO.File]::ReadAllText((Join-Path (Split-Path $PSScriptRoot) 'index.html'), $utf8)
$stamp = (Get-Date).ToUniversalTime().ToString('yyyy-MM-dd.HHmmss')
$src = [regex]::Replace($src, "(?m)^const APP_VERSION='[0-9.-]*';", "const APP_VERSION='$stamp';")
[System.IO.File]::WriteAllText((Join-Path $PSScriptRoot 'index.html'), $src, $utf8)
git add -A
git commit -q -m "$msg`n`nCo-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
git pull -q --rebase origin main
git push -q
"pushed: https://svatoslavgordon1-create.github.io/svitlo-duet/ (version $stamp)"
