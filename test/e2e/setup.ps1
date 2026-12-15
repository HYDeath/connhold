# ConnHold e2e 环境启动脚本（Windows PowerShell）
# 用法：.\setup.ps1 -Velocity 3.4.0 [-NoPlugin]
param([string]$Velocity = "3.4.0", [switch]$NoPlugin)
$ErrorActionPreference = "Stop"
$e = $PSScriptRoot
$root = Split-Path (Split-Path $e)
$run = Join-Path $e "run"
$vdir = Join-Path $run "velocity-$Velocity"
$pdir = Join-Path $run "paper"

# Paper 后端
New-Item -ItemType Directory -Force "$pdir\config" | Out-Null
Set-Content "$pdir\eula.txt" "eula=true"
@"
server-port=25678
server-ip=127.0.0.1
online-mode=false
level-type=minecraft\:flat
spawn-monsters=false
generate-structures=false
view-distance=4
simulation-distance=4
max-players=50
"@ | Set-Content "$pdir\server.properties"
@"
proxies:
  velocity:
    enabled: true
    online-mode: false
    secret: 'connhold-e2e'
"@ | Set-Content "$pdir\config\paper-global.yml"

# Velocity
New-Item -ItemType Directory -Force "$vdir\plugins\connhold" | Out-Null
Copy-Item "$e\velocity.toml" "$vdir\velocity.toml" -Force
Set-Content "$vdir\forwarding.secret" "connhold-e2e" -NoNewline
Remove-Item "$vdir\plugins\connhold-velocity-*.jar" -ErrorAction SilentlyContinue
if (-not $NoPlugin) {
  Copy-Item "$root\velocity\build\libs\connhold-velocity-0.1.0.jar" "$vdir\plugins\" -Force
  Copy-Item "$e\connhold-config.properties" "$vdir\plugins\connhold\config.properties" -Force
}
$vjar = Join-Path $root ".tools\velocity-$Velocity.jar"
"Velocity dir: $vdir"
"Velocity jar: $vjar"
