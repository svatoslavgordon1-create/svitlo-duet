# Copies ..\index.html into this GitHub Pages repo and pushes it (site updates in ~1 minute).
# ASCII only on purpose. Usage: powershell -File publish.ps1 "what changed"
param([string]$msg = 'Update animations')
$env:Path = [Environment]::GetEnvironmentVariable('Path','Machine') + ';' + [Environment]::GetEnvironmentVariable('Path','User')
Set-Location $PSScriptRoot
Copy-Item (Join-Path (Split-Path $PSScriptRoot) 'index.html') (Join-Path $PSScriptRoot 'index.html') -Force
git add index.html
git commit -q -m "$msg`n`nCo-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
# the build bot commits apps.json after every iOS build: take those first
git pull -q --rebase origin main
git push -q
'pushed: https://svatoslavgordon1-create.github.io/svitlo-duet/'
