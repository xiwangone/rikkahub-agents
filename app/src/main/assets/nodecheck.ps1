<#
.SYNOPSIS
  NodeCheck — 节点体检 (IP / 网络质量) (本地运行) / IP network quality check, local only. Public IP lookup needs -AllowPublicIp.
.DESCRIPTION
  默认 IP 面: basic, quality, unlock, ping, route, speed, ipv6, mail.
  机器可选(菜单勾选/-Only): hw, specs 机器规格(宿主机/实际分配), ports, dns, time, security.
  -All=默认集(配置 ~/.nodecheck.conf 的 modules 可改), -Everything=全部含可选.
  菜单 Menu: 多选空格分隔 · a 全部含可选 · c 一键清理 · p 清理+删脚本 · h 帮助 · q 退出 · 回车默认 IP 面.
  -Cleanup 一键清理本机缓存/历史/配置/临时文件 (交互确认 y/N; -Cleanup -Yes 非交互直接清理; 默认不删脚本本体).
  -Cleanup -Purge 连脚本本体一起删 (二次确认并写明脚本路径).
  同一台机器反复测不用重传脚本: 脚本留在本机直接重跑即可, 缓存/历史会自动复用与更新.
  默认仅出口 IP 打码后两段, -Full 显示完整出口 IP; 路由跳点 IP 始终完整显示.
  默认不生成分享报告; 交互选择或显式指定 -Share 后才保存报告. -Share masked 仅打码出口 IP.
  执行回退链: pwsh (PowerShell 7) -> Windows PowerShell 5.1 -> cmd 启动器:
    pwsh -NoProfile -ExecutionPolicy Bypass -File .\nodecheck.ps1 -All
    powershell -NoProfile -ExecutionPolicy Bypass -File .\nodecheck.ps1 -All
    cmd /c "where pwsh >nul 2>nul && (pwsh -NoProfile -ExecutionPolicy Bypass -File .\nodecheck.ps1 -All) || (where powershell >nul 2>nul && (powershell -NoProfile -ExecutionPolicy Bypass -File .\nodecheck.ps1 -All) || echo NodeCheck: 未找到 PowerShell (pwsh/powershell), 无法运行 ps1, 请安装 PowerShell 7 或启用 Windows PowerShell 5.1)"
  cmd 只能做启动器拉起 PowerShell 或打印降级提示, ps1 本体仍需 PowerShell; 报告标注实际走的档位.
  用 5.1 启动且本机装有 pwsh 时, 脚本会自动以 pwsh 重启自身; 报告标注实际运行版本.
  执行策略受限时用 Bypass 运行 (仅本次进程, 不改系统策略).
.EXAMPLE
  pwsh -NoProfile -ExecutionPolicy Bypass -File .\nodecheck.ps1 -All
.EXAMPLE
  .\nodecheck.ps1 -Only basic,specs
.EXAMPLE
  .\nodecheck.ps1 -All -Share masked
.EXAMPLE
  .\nodecheck.ps1 -Cleanup -Yes
#>
# nodecheck.ps1 - IP / network quality report (Windows PowerShell 5.1+ / pwsh 7+)
# Local only. Public IP / attribution lookup is opt-in via -AllowPublicIp
# (interactive runs ask, default No; the lookup services see the public IP). Usage:
#   .\nodecheck.ps1                      interactive module menu (Enter/a = all)
#   .\nodecheck.ps1 -All                 default IP modules
#   .\nodecheck.ps1 -Everything          all incl. optional machine modules
#   .\nodecheck.ps1 -Only basic,route,hw selected modules
#   .\nodecheck.ps1 -InstallDeps         check components, install missing via winget
#   .\nodecheck.ps1 -NoInstall           skip dependency prompt
#   .\nodecheck.ps1 -Help                show help
#   .\nodecheck.ps1 -Cleanup [-Yes] [-Purge]  remove local cache/history/config/temp; -Purge also deletes this script file
# Repeat runs on same machine: keep script locally and rerun directly, no re-upload needed.
# Fallback chain: pwsh 7 -> Windows PowerShell 5.1 -> cmd launcher (cmd only
# launches PowerShell or prints a downgrade notice; the ps1 itself needs PowerShell).
# cmd one-liner:
#   cmd /c "where pwsh >nul 2>nul && (pwsh -NoProfile -ExecutionPolicy Bypass -File .\nodecheck.ps1 -All) || (where powershell >nul 2>nul && (powershell -NoProfile -ExecutionPolicy Bypass -File .\nodecheck.ps1 -All) || echo NodeCheck: no PowerShell found, cannot run ps1)" 
# Started under 5.1 with pwsh installed, the script relaunches itself under pwsh.
# Execution policy blocked? Run with Bypass (this process only):
#   pwsh -NoProfile -ExecutionPolicy Bypass -File .\nodecheck.ps1 -All
param(
  [switch]$All,
  [switch]$Everything,
  [string]$Only = "",
  [switch]$InstallDeps,
  [switch]$NoInstall,
  [ValidateSet("masked","full","none")][string]$Share = "",
  [switch]$Full,
  [switch]$Cleanup,
  [switch]$Purge,
  [switch]$Yes,
  [switch]$AllowPublicIp,
  [switch]$Json,
  [switch]$NoColor,
  [switch]$Version,
  [switch]$InitConfig,
  [int]$FailOnRisk = -1,
  [switch]$Help
)
$ErrorActionPreference = "SilentlyContinue"
try { [Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false) } catch {}
$script:NodeCheckVersion = "0.1.0"
if ($Version) { Write-Output "NodeCheck $script:NodeCheckVersion"; exit 0 }
if ($InitConfig) {
  $initCfg = Join-Path $HOME ".nodecheck.conf"
  if (Test-Path $initCfg) { Write-Host "~/.nodecheck.conf 已存在, 不覆盖: $initCfg"; exit 0 }
  @("modules=basic,quality,unlock,ping,route,speed,ipv6,mail", "history_keep=7") |
    Set-Content -Path $initCfg -Encoding UTF8
  Write-Host "已生成 $initCfg"
  exit 0
}
# quiet / no-color: override Write-Host in script scope
if ($Json) {
  function Write-Host { param([Parameter(ValueFromRemainingArguments=$true)]$Rest) }
} elseif ($NoColor) {
  function Write-Host {
    param([Parameter(Position=0)]$Object, [Parameter(ValueFromRemainingArguments=$true)]$Rest)
    $clean = @(); $skipNext = $false
    foreach ($a in @($Rest)) {
      if ($skipNext) { $skipNext = $false; continue }
      if ("$a" -in @('-ForegroundColor','-BackgroundColor')) { $skipNext = $true; continue }
      $clean += $a
    }
    Microsoft.PowerShell.Utility\Write-Host $Object @clean
  }
}
# --- PowerShell edition self-check: pwsh 7 preferred, 5.1 fallback ---
$script:PsVer = $PSVersionTable.PSVersion
$script:PsEdition = "$($PSVersionTable.PSEdition)"
if ($script:PsVer.Major -ge 6) {
  $script:PsLabel = "PowerShell $($script:PsVer) (pwsh)"
} else {
  $script:PsLabel = "Windows PowerShell $($script:PsVer)"
}
# launcher tier: cmd parent process or explicit env from a cmd launcher
$script:LauncherTier = if ($script:PsVer.Major -ge 6) { "pwsh 7" } else { "Windows PowerShell 5.1" }
try {
  $parentName = ""
  $me = Get-CimInstance Win32_Process -Filter "ProcessId=$PID" -ErrorAction Stop
  if ($me.ParentProcessId) {
    $parentName = (Get-CimInstance Win32_Process -Filter "ProcessId=$($me.ParentProcessId)" -ErrorAction Stop).Name
  }
  if ($env:NODECHECK_LAUNCHER -eq "cmd" -or $parentName -eq "cmd.exe") {
    $script:LauncherTier = "cmd 启动器 -> $script:LauncherTier"
  }
} catch {
  if ($env:NODECHECK_LAUNCHER -eq "cmd") { $script:LauncherTier = "cmd 启动器 -> $script:LauncherTier" }
}
if ($script:PsVer.Major -lt 6 -and $PSCommandPath -and
    $env:NODECHECK_PS_RELAUNCHED -ne "1") {
  $pwshCmd = Get-Command pwsh -ErrorAction SilentlyContinue
  if ($pwshCmd) {
    & $pwshCmd.Source -NoProfile -Command '$PSVersionTable.PSVersion.ToString()' | Out-Null
    if ($LASTEXITCODE -eq 0) {
      $fwd = @()
      foreach ($kv in $PSBoundParameters.GetEnumerator()) {
        if ($kv.Value -is [switch]) {
          if ($kv.Value.IsPresent) { $fwd += "-$($kv.Key)" }
        } elseif ("$($kv.Value)" -ne "") {
          $fwd += "-$($kv.Key)"; $fwd += "$($kv.Value)"
        }
      }
      $env:NODECHECK_PS_RELAUNCHED = "1"
      if ($script:LauncherTier -match "^cmd") { $env:NODECHECK_LAUNCHER = "cmd" }
      Write-Host "NodeCheck: 检测到 pwsh, 以 PowerShell 7 重新运行 (当前为 Windows PowerShell $($script:PsVer))"
      & $pwshCmd.Source -NoProfile -ExecutionPolicy Bypass -File $PSCommandPath @fwd
      exit $LASTEXITCODE
    }
  }
}
$Modules = @(
  @("basic","基础信息"), @("quality","IP 质量"), @("unlock","解锁可达"),
  @("ping","三网延迟"), @("route","回程路由"), @("speed","国内测速"),
  @("ipv6","IPv6"), @("mail","邮箱端口/黑名单"),
  @("hw","硬件跑分*"), @("specs","机器规格*"), @("ports","端口扫描*"),
  @("dns","DNS 检测*"), @("time","时间同步*"), @("security","安全基线*")
)
$AllKeys = $Modules | ForEach-Object { $_[0] }

function Invoke-NodeCheckCleanup {
  # One-click cleanup: cache/history/config/temp; -Purge also deletes this script file.
  # Repeat runs on same machine: rerun the local script directly, no re-upload.
  $cacheBase = if ($env:LOCALAPPDATA) { $env:LOCALAPPDATA } else { Join-Path $HOME ".cache" }
  $cacheDir = Join-Path $cacheBase "nodecheck"
  if ((Split-Path $cacheDir -Leaf) -ne "nodecheck") {
    Write-Host "NodeCheck: 缓存路径异常, 拒绝清理: $cacheDir" -ForegroundColor Red
    return 2
  }
  $targets = @()
  foreach ($p in @($cacheDir, (Join-Path $HOME ".nodecheck.conf"))) {
    if (Test-Path $p) { $targets += $p }
  }
  $tempDir = [IO.Path]::GetTempPath()
  $targets += @(Get-ChildItem -Path $tempDir -Filter "nodecheck-transcript-*.txt" -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName })
  $selfPath = $PSCommandPath
  if ($Purge -and (-not $selfPath -or -not (Test-Path $selfPath))) {
    Write-Host "NodeCheck: 无法确定脚本本体路径 (粘贴到控制台运行?), 拒绝 -Purge, 未做任何清理" -ForegroundColor Red
    return 2
  }
  if ($Purge) {
    Write-Host "NodeCheck 一键清理 + 删除脚本本体 (-Purge)"
  } else {
    Write-Host "NodeCheck 一键清理 (只清本机数据, 默认不删脚本本体; 同机反复测直接重跑脚本即可, 不用重传)"
  }
  if ($targets.Count -eq 0 -and -not $Purge) {
    Write-Host "无可清理项 (缓存/历史/配置/临时文件均不存在)"
    return 0
  }
  Write-Host "将清理:"
  foreach ($p in $targets) { Write-Host "  $p" }
  if ($Purge) { Write-Host "  $selfPath (脚本本体)" }
  if (-not $Yes) {
    if ([Environment]::UserInteractive -and -not [Console]::IsInputRedirected) {
      $ans = Read-Host "确认清理以上内容? [y/N]"
      if ($ans -notmatch '^(y|Y|yes|YES)$') { Write-Host "已取消清理"; return 0 }
      if ($Purge) {
        $ans2 = Read-Host "再次确认: 删除脚本本体 $selfPath ? 删除后本机无此脚本, 需重传才能再测 [y/N]"
        if ($ans2 -notmatch '^(y|Y|yes|YES)$') { Write-Host "已取消, 未删除任何内容"; return 0 }
      }
    } else {
      if ($Purge) {
        Write-Host "非交互环境未清理; 确认清理并删除脚本本体 $selfPath 请加 -Yes: .\nodecheck.ps1 -Cleanup -Purge -Yes" -ForegroundColor Yellow
      } else {
        Write-Host "非交互环境未清理; 确认清理请加 -Yes: .\nodecheck.ps1 -Cleanup -Yes" -ForegroundColor Yellow
      }
      return 2
    }
  }
  foreach ($p in $targets) {
    try { Remove-Item $p -Recurse -Force -ErrorAction Stop }
    catch { Write-Host "  清理失败 $p : $($_.Exception.Message)" -ForegroundColor Yellow }
  }
  if ($Purge) {
    try { Remove-Item $selfPath -Force -ErrorAction Stop }
    catch { Write-Host "脚本本体删除失败 $selfPath : $($_.Exception.Message)" -ForegroundColor Red; return 1 }
    Write-Host "清理完成: 缓存/历史(last.json)/ASN 缓存/配置/临时文件已删除, 脚本本体已删除: $selfPath"
  } else {
    Write-Host "清理完成: 缓存/历史(last.json)/ASN 缓存/配置/临时文件已删除, 脚本本体保留可直接重跑"
  }
  return 0
}
if ($Cleanup -or $Purge) { exit (Invoke-NodeCheckCleanup) }
if ($Help) {
  Write-Host "NodeCheck 节点体检 v0.1.0 (本地运行)"
  Write-Host "-AllowPublicIp 允许向第三方查询公网 IP/归属 (服务方会看到公网 IP); 不加则交互询问、默认不查, 非交互不查"
  Write-Host "用法: .\nodecheck.ps1 [-All|-Everything|-Only basic,route] [-Full] [-Share masked|full|none]"
  Write-Host "执行回退链 pwsh 7 -> Windows PowerShell 5.1 -> cmd 启动器 (cmd 只能拉起 PowerShell 或降级提示); 当前运行: $script:PsLabel · 启动档 $script:LauncherTier"
  Write-Host "  pwsh -NoProfile -ExecutionPolicy Bypass -File .\nodecheck.ps1 -All"
  Write-Host "  powershell -NoProfile -ExecutionPolicy Bypass -File .\nodecheck.ps1 -All"
  Write-Host "  (Bypass 仅对本次进程生效, 不修改系统执行策略)"
  Write-Host "可选模块: $($AllKeys -join ', ') (另: -Only all=全部, -Only default=默认集)"
  Write-Host "-Full 显示完整出口 IP; -Share masked 强制打码, 不受 -Full 影响"
  Write-Host "-Json 输出机器可读 JSON (核心字段与 Linux 版 --json 对齐); -NoColor 去色; -Version 版本; -InitConfig 生成默认配置"
  Write-Host "-FailOnRisk N 风险分达到 N 时退出码 3 (CI 巡检用); 风险口径与 Linux 版一致: 代理/VPN 75 · 机房 45 · 移动 15 · 未检出机房特征 20 · Tor 95 (仅供参考, 非安全评级)"
  Write-Host "-Cleanup 一键清理缓存/历史/配置/临时文件 (交互确认 y/N); -Cleanup -Yes 非交互直接清理; 默认不删脚本本体"
  Write-Host "-Cleanup -Purge 连脚本本体一起删 (二次确认并写明脚本路径)"
  Write-Host "同一台机器反复测不用重传脚本: 脚本留在本机直接重跑即可, 缓存/历史会自动复用与更新"
  Write-Host "菜单里按 c 一键清理, 按 p 清理+删脚本"
  exit 0
}
$DefaultKeys = @("basic","quality","unlock","ping","route","speed","ipv6","mail")
# config ~/.nodecheck.conf modules= redefines the default set
$script:HistoryKeep = 7
$script:ConfPingNodes = @(); $script:ConfSpeedNodes = @()
$confPath = Join-Path $HOME ".nodecheck.conf"
if (Test-Path $confPath) {
  foreach ($line in Get-Content $confPath) {
    if ($line -match '^\s*modules\s*=\s*(.+)$') {
      $cfg = $Matches[1] -split "[,\s]+" | Where-Object { $AllKeys -contains $_ }
      if ($cfg) { $DefaultKeys = @($cfg) }
    } elseif ($line -match '^\s*history_keep\s*=\s*(\d+)\s*$') {
      $script:HistoryKeep = [Math]::Max(0, [int]$Matches[1])
    } elseif ($line -match '^\s*(ping_nodes|speed_nodes)\s*=\s*(.+)$') {
      $which = $Matches[1]
      $pairs = @()
      foreach ($part in ($Matches[2] -split ',')) {
        $kv = $part.Trim() -split '\|', 2
        if ($kv.Count -eq 2 -and $kv[0].Trim() -and $kv[1].Trim()) { $pairs += ,@($kv[0].Trim(), $kv[1].Trim()) }
      }
      if ($pairs.Count -gt 0) {
        if ($which -eq 'ping_nodes') { $script:ConfPingNodes = $pairs } else { $script:ConfSpeedNodes = $pairs }
      }
    }
  }
}
if ($Only) {
  if ($Only -eq "all") { $Selected = $AllKeys }
  elseif ($Only -eq "default") { $Selected = $DefaultKeys }
  else {
    $toks = @($Only -split "[,\s]+" | Where-Object { $_ })
    $bad = @($toks | Where-Object { $AllKeys -notcontains $_ })
    if ($bad.Count -gt 0 -or $toks.Count -eq 0) {
      Write-Host "NodeCheck: -Only 未知模块: $($bad -join ', ')" -ForegroundColor Red
      Write-Host "可选模块: $($AllKeys -join ', ') (另: all=全部, default=默认集)"
      Write-Host "示例: pwsh -NoProfile -ExecutionPolicy Bypass -File .\nodecheck.ps1 -Only basic,route"
      exit 2
    }
    $Selected = $toks
  }
} elseif ($Everything) {
  $Selected = $AllKeys
} elseif ($All) {
  $Selected = $DefaultKeys
} elseif ([Environment]::UserInteractive -and -not [Console]::IsInputRedirected) {
  Write-Host ("═" * 46) -ForegroundColor Cyan
  Write-Host "  NodeCheck 模块选择（回车=默认 IP 面，a=全部含机器可选，*为可选）"
  for ($i=0; $i -lt $Modules.Count; $i++) {
    Write-Host ("    {0}. {1,-12} {2}" -f ($i+1), $Modules[$i][1], $Modules[$i][0])
  }
  Write-Host "  多选空格分隔 · a 全部含可选 · c 一键清理 · p 清理+删脚本 · h 帮助 · q 退出 · 回车默认 IP 面"
  do {
    $choice = Read-Host "  选择 [a]"
    if ($choice -in @("h","help","?")) {
      Get-Help $PSCommandPath | Out-Host
    } elseif ($choice -in @("c","cleanup")) {
      exit (Invoke-NodeCheckCleanup)
    } elseif ($choice -in @("p","purge")) {
      $script:Purge = $true
      exit (Invoke-NodeCheckCleanup)
    } elseif ($choice -in @("q","quit","exit")) {
      Write-Host "已退出"; exit 0
    }
  } while ($choice -in @("h","help","?"))
  if ($choice -eq "a") { $Selected = $AllKeys }
  elseif (-not $choice) { $Selected = $DefaultKeys }
  else {
    $Selected = @()
    foreach ($tok in ($choice -split "[,\s]+")) {
      if ($tok -match '^\d+$' -and [int]$tok -ge 1 -and [int]$tok -le $Modules.Count) {
        $Selected += $Modules[[int]$tok-1][0]
      } elseif ($AllKeys -contains $tok) { $Selected += $tok }
      elseif ($tok) {
        Write-Host "  未知选择: $tok (可选: 编号 1-$($Modules.Count) 或 $($AllKeys -join ', '))" -ForegroundColor Yellow
      }
    }
    if (-not $Selected) { $Selected = $DefaultKeys }
  }
} else { $Selected = $DefaultKeys }
function On($k) { return $Selected -contains $k }

# ---- dependency check (never installs silently) ----
$script:NcWarnings = @()
$Missing = @()
foreach ($c in @("curl.exe","ping.exe","tracert.exe")) {
  if (-not (Get-Command $c -ErrorAction SilentlyContinue)) { $Missing += $c }
}
if ($Missing.Count -gt 0) {
  $script:NcWarnings += "缺少组件: $($Missing -join ', ')"
  Write-Host "NodeCheck: 缺少组件: $($Missing -join ', ')（相关模块将降级/跳过）" -ForegroundColor Yellow
  $doInstall = $false
  if ($InstallDeps) { $doInstall = $true }
  elseif (-not $NoInstall -and [Environment]::UserInteractive) {
    $ans = Read-Host "是否用 winget 补全? [y/N]"
    if ($ans -match '^[yY]') { $doInstall = $true }
  }
  if ($doInstall) {
    if (Get-Command winget -ErrorAction SilentlyContinue) {
      # multi-source: winget official source, then msstore fallback
      winget install --id cURL.cURL -e --accept-source-agreements --accept-package-agreements
      if ($LASTEXITCODE -ne 0) {
        Write-Host "winget 官方源失败, 尝试 msstore 源..." -ForegroundColor Yellow
        winget install --id cURL.cURL -e --source msstore --accept-source-agreements --accept-package-agreements
      }
      foreach ($c in $Missing) {
        if (Get-Command $c -ErrorAction SilentlyContinue) { Write-Host "  $c OK" }
        else { Write-Host "  $c 仍缺失（ping/tracert 为系统组件, 需在可选功能中启用）" -ForegroundColor Yellow }
      }
    } else {
      Write-Host "未找到 winget, 无法自动补全; 请从 https://aka.ms/getwinget 安装后重试" -ForegroundColor Yellow
    }
  }
}

function MaskIp($ip, [switch]$Force) {
  # -Force: masked share text always masks, even with -Full
  if (($Full -and -not $Force) -or -not $ip) { return $ip }
  $p = $ip -split "\."
  if ($p.Count -eq 4) { return "$($p[0]).$($p[1]).*.*" }
  return $ip
}
function MaskIpv6($a, [switch]$Force) {
  if (($Full -and -not $Force) -or -not $a) { return $a }
  return (($a -split ":")[0..1] -join ":") + ":*:*:*:*"
}
function GetJson($url) {
  try { return Invoke-RestMethod -Uri $url -TimeoutSec 6 -Headers @{"User-Agent"="nodecheck/0.1.0"} }
  catch { return $null }
}

$script:PublicIpAllowed = [bool]$AllowPublicIp
if (-not $script:PublicIpAllowed -and [Environment]::UserInteractive -and -not [Console]::IsInputRedirected) {
  $ansIp = Read-Host "允许向第三方查询公网 IP/归属? 服务方会看到你的公网 IP [y/N]"
  if ($ansIp -match '^[yY]') { $script:PublicIpAllowed = $true }
}
$ip = ""; $script:IpSourcesTried = 0; $info = $null; $who = $null; $co = $null
if ($script:PublicIpAllowed) {
foreach ($u in @("https://api.ipify.org","https://ident.me","https://ifconfig.me/ip",
                 "https://icanhazip.com","https://api.ip.sb/ip")) {
  $script:IpSourcesTried++
  try {
    $cand = (Invoke-RestMethod -Uri $u -TimeoutSec 6).Trim()
    if ($cand -match '^\d+\.\d+\.\d+\.\d+$') { $ip = $cand; break }
  } catch {}
}
$info = $null; $who = $null; $co = $null
if ($ip) {
  $script:IpSourcesTried++; $info = GetJson "http://ip-api.com/json/$($ip)?fields=status,country,regionName,city,isp,org,as,hosting,proxy,mobile,query"
  $script:IpSourcesTried++; $who = GetJson "https://ipwho.is/$ip"
  $script:IpSourcesTried++; $co = GetJson "https://ipapi.co/$ip/json/"
}
if (-not $ip -or -not ($info -or $who -or $co)) {
  foreach ($u in @("https://ipwho.is/","https://ipapi.co/json/",
                   "http://ip-api.com/json/?fields=status,country,regionName,city,isp,org,as,hosting,proxy,mobile,query")) {
    $script:IpSourcesTried++
    $d = GetJson $u
    if (-not $d) { continue }
    if ($d.query -and -not $info) { $info = $d }
    elseif ($d.ip -and $d.connection -and -not $who) { $who = $d }
    elseif ($d.ip -and -not $co) { $co = $d }
    if (-not $ip) { $ip = if ($d.query) { $d.query } else { $d.ip } }
    if ($ip -and ($info -or $who -or $co)) { break }
  }
}
}
# a source that answered with an error payload is not evidence:
# drop it so type/risk fall back to unknown instead of a fake conclusion
if ($info -and $info.status -and $info.status -ne "success") { $info = $null }
if ($info -and -not $info.query -and -not $info.country) { $info = $null }
if ($who -and $who.success -eq $false) { $who = $null }
if ($who -and -not $who.ip -and -not $who.connection) { $who = $null }
if ($co -and $co.error) { $co = $null }
if ($co -and -not $co.ip -and -not $co.org -and -not $co.country_name) { $co = $null }
# merge fields across sources (single-source gaps filled by others)
$asnTxt = if ($info.as) { $info.as } elseif ($who.connection.asn) { "AS$($who.connection.asn)" } else { "-" }
$orgTxt = if ($info.org) { $info.org } elseif ($info.isp) { $info.isp }
          elseif ($who.connection.org) { $who.connection.org } elseif ($co.org) { $co.org } else { "-" }
$countryTxt = if ($info.country) { $info.country } elseif ($co.country_name) { $co.country_name }
              elseif ($who.country) { $who.country } else { "-" }
$regionTxt = if ($info.regionName) { $info.regionName } elseif ($co.region) { $co.region } else { "-" }
$cityTxt = if ($info.city) { $info.city } elseif ($co.city) { $co.city } elseif ($who.city) { $who.city } else { "-" }
$ipQueryOk = [bool]($ip -and ($info -or $who -or $co))
# 与 bash 版同口径：多源 hosting 投票 + 组织关键词 + ASN 名单 + Tor
$hostingVotes = @()
if ($info -and ($info.PSObject.Properties.Name -contains "hosting")) { $hostingVotes += [bool]$info.hosting }
if ($who -and $who.security -and ($who.security.PSObject.Properties.Name -contains "hosting")) { $hostingVotes += [bool]$who.security.hosting }
$orgText = (@("$($co.org)", "$($info.org)", "$($info.isp)", "$($info.as)", "$($who.connection.org)") -join " ").ToLower()
if ($orgText.Trim()) {
  $hostingVotes += [bool]($orgText -match 'hosting|host|nap|colo|cloud|server|datacenter|data center|vps|dedicated|amazon|google|microsoft|ovh|hetzner|digitalocean|linode|vultr|frantech|psychz|cogent')
}
$asnNum = $null
if ("$($info.as)" -match 'AS(\d+)') { $asnNum = [int]$Matches[1] }
elseif ($who -and $who.connection -and $null -ne $who.connection.asn) { $asnNum = [int]$who.connection.asn }
$dcAsns = @(53340,53667,16509,14618,15169,8075,14061,16276,24940,20473,63949,51167,9009,212238,60781,136787)
if ($null -ne $asnNum -and $dcAsns -contains $asnNum) { $hostingVotes += $true }
$hostingTrue = @($hostingVotes | Where-Object { $_ }).Count
$hostingFalse = @($hostingVotes | Where-Object { -not $_ }).Count
$proxyFlag = [bool]$info.proxy -or [bool]$who.security.proxy -or [bool]$who.security.vpn -or [bool]$who.security.tor
$mobileFlag = [bool]$info.mobile
$hosting = ($hostingTrue -ge 1) -and ($hostingTrue -ge $hostingFalse)
$proxy = $proxyFlag
$blListed = $null; $blValid = 0; $script:BlZoneTotal = 6
$script:BlSoft = 0; $script:BlDetail = @()
if ((On "mail") -and $ip) {
  $rev = ($ip -split "\.")[3..0] -join "."
  $listed = 0; $valid = 0; $soft = 0
  # 6 库与 bash 版一致; 1.0.0.127 = 127.0.0.1 反写, 应不命中, 命中说明该库泛解析/已失效
  $script:BlZoneTotal = 6
  foreach ($z in @("zen.spamhaus.org","bl.spamcop.net","dnsbl.sorbs.net",
                   "b.barracudacentral.org","psbl.surriel.com","dnsbl-1.uceprotect.net")) {
    try { Resolve-DnsName "1.0.0.127.$z" -ErrorAction Stop | Out-Null; continue } catch {}
    $valid++
    $ans = @()
    try {
      $ans = @(Resolve-DnsName "$rev.$z" -Type A -ErrorAction Stop |
        Where-Object { $_.Type -eq 'A' } | ForEach-Object { $_.IPAddress })
    } catch { $ans = @() }
    if (-not $ans) { continue }
    # 127.255.255.0/24 = 该库拒绝回答本次查询 (公共解析器被限流/需注册), 不是命中
    $ans = @($ans | Where-Object { $_ -notmatch '^127\.255\.255\.' })
    if (-not $ans) { $script:BlDetail += "$z=拒绝查询"; continue }
    # Spamhaus PBL (127.0.0.10/11) = ISP 维护的动态/共享地址池, 住宅宽带常态, 只作软提示
    $pbl = @($ans | Where-Object { $_ -match '^127\.0\.0\.(10|11)$' })
    $hard = @($ans | Where-Object { $_ -notmatch '^127\.0\.0\.(10|11)$' })
    if ($hard.Count -gt 0) {
      $labs = @()
      foreach ($a in $hard) {
        $labs += switch -Regex ($a) {
          '^127\.0\.0\.2$' { 'SBL' }
          '^127\.0\.0\.3$' { 'SBL-CSS' }
          '^127\.0\.0\.[4-7]$' { 'XBL' }
          '^127\.0\.0\.9$' { 'SBL-DROP' }
          default { $a }
        }
      }
      $listed++
      $script:BlDetail += "$z=$($labs -join '/')"
    } elseif ($pbl.Count -gt 0) {
      $soft++
      $script:BlDetail += "$z=PBL(动态/共享池)"
    }
  }
  $blListed = $listed; $blValid = $valid; $script:BlSoft = $soft
}
if (-not $script:PublicIpAllowed) { $ipType = "未知 (未查询公网 IP, 未授权)"; $risk = $null }
elseif (-not $ipQueryOk -or $hostingVotes.Count -eq 0) { $ipType = "未知 (IP 查询失败)"; $risk = $null }
elseif ($proxyFlag) { $ipType = "代理/VPN 特征"; $risk = 75 }
elseif ($hosting) { $ipType = "机房 IP"; $risk = 45 }
elseif ($mobileFlag) { $ipType = "移动网络"; $risk = 15 }
else { $ipType = "未检出机房特征"; $risk = 20 }
if ($who -and $who.security -and [bool]$who.security.tor -and $null -ne $risk) { $risk = 95 }

# completeness sub-item tracking (mirrors bash版: 子项计 + 部分标注)
$script:UnlockBad = @(); $script:UnlockOkN = 0
$script:PingBad = @(); $script:PingHits = 0
$script:RouteBad = @(); $script:RoutePartial = @(); $script:RouteHops = 0
$script:SpeedBad = @(); $script:SpeedOk = $false; $script:SpeedBest = $null
$script:Ipv6Full = ""; $script:HwOk = $false; $script:PortsOk = $false
$script:DnsBad = @(); $script:DnsOk = $false; $script:TimeOk = $false
$script:SecurityOk = $false; $script:SecurityNotes = @()
$script:SpecsOk = $false; $script:HostVisible = $false
$script:TranscriptPath = $null
if (-not $Share -and [Environment]::UserInteractive -and -not [Console]::IsInputRedirected) {
  $c = Read-Host "分享方式: 1 打码版文本  2 不打码版文本  3 不分享 [3]"
  $Share = switch ($c) { "1" {"masked"} "2" {"full"} default {"none"} }
}
if ($Share -eq "masked" -or $Share -eq "full") {
  try {
    $script:TranscriptPath = Join-Path ([IO.Path]::GetTempPath()) "nodecheck-transcript-$([guid]::NewGuid().ToString('N')).txt"
    Start-Transcript -Path $script:TranscriptPath | Out-Null
  } catch { $script:TranscriptPath = $null }
}
Write-Host ("═" * 62) -ForegroundColor Cyan
Write-Host "  NodeCheck 节点体检   v0.1.0 · 本地运行 · 无在线报告" -ForegroundColor White
Write-Host "  运行环境   $script:PsLabel · 启动档 $script:LauncherTier" -ForegroundColor DarkGray
Write-Host ("═" * 62) -ForegroundColor Cyan
# vendor cloud PC / NAT environment label (CIM model + local vs public IP)
$envVendor = ""
try {
  $cs = Get-CimInstance Win32_ComputerSystem -ErrorAction Stop
  $bios = Get-CimInstance Win32_BIOS -ErrorAction SilentlyContinue
  $idTxt = "$($cs.Manufacturer) $($cs.Model) $($bios.Manufacturer) $($bios.SMBIOSBIOSVersion) $env:COMPUTERNAME"
  foreach ($kw in @(@("CUCLOUD","CUCLOUD 云电脑"),@("顺网","顺网云电脑"),@("达龙","达龙云电脑"),
                    @("云电脑","厂商云电脑"),@("Alibaba","阿里云"),@("Tencent","腾讯云"),
                    @("Amazon","AWS"),@("Google","Google Cloud"),@("Microsoft","Azure/Hyper-V"),
                    @("VMware","VMware"),@("VirtualBox","VirtualBox"),@("QEMU","QEMU/KVM"))) {
    if ($idTxt -match [regex]::Escape($kw[0])) { $envVendor = $kw[1]; break }
  }
} catch {}
$localIp = ""
try {
  $localIp = (Get-NetIPAddress -AddressFamily IPv4 -ErrorAction Stop |
    Where-Object { $_.IPAddress -notmatch '^(127\.|169\.254\.)' } |
    Select-Object -First 1).IPAddress
} catch {}
$natEgress = [bool]($localIp -and $ip -and $localIp -ne $ip -and
  $localIp -match '^(10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.|100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.)')
if (-not $envVendor) {
  # MAC OUI + egress ASN org signals; no hit -> suspected, never invented
  try {
    $mac = (Get-NetAdapter -ErrorAction Stop | Where-Object Status -eq "Up" |
      Select-Object -First 1).MacAddress
    $oui = @{ "00-0C-29"="VMware"; "00-50-56"="VMware"; "08-00-27"="VirtualBox";
              "00-15-5D"="Hyper-V"; "00-16-3E"="Xen"; "52-54-00"="QEMU/KVM"; "00-1C-42"="Parallels" }
    if ($mac -and $oui.ContainsKey($mac.Substring(0,8).ToUpper())) {
      $envVendor = $oui[$mac.Substring(0,8).ToUpper()] + " 虚拟化"
    }
  } catch {}
}
if (-not $envVendor -and "$orgTxt $asnTxt" -match 'CUCLOUD|顺网|达龙|云电脑|Alibaba|Tencent|Amazon|Google|Microsoft|Oracle') {
  $envVendor = "出口 ASN 厂商段: $orgTxt"
}
$envNotes = @()
if ($envVendor) { $envNotes += $envVendor }
elseif ($natEgress) { $envNotes += "疑似云电脑/NAT 环境（厂商未知）" }
if ($natEgress) { $envNotes += "NAT 出口 (本机 $(MaskIp $localIp))" }
$envLabel = $envNotes -join " · "
Write-Host "结论  $ipType · 风险($(if ($null -eq $risk) {'-'} else {$risk})) · $countryTxt $cityTxt"
if ($envLabel) { Write-Host "  环境提示   $envLabel · 出口为厂商 NAT/策略转发时, 路由/端口结果受厂商策略影响" -ForegroundColor Yellow }

if ((On "basic") -or (On "quality") -or (On "ipv6") -or (On "mail")) {
  $secTitle = if ((On "basic") -or (On "quality")) { "▎基础信息" }
    elseif ((On "ipv6") -and (On "mail")) { "▎IPv6 / 邮箱" }
    elseif (On "ipv6") { "▎IPv6" } else { "▎邮箱端口/黑名单" }
  Write-Host "`n$secTitle" -ForegroundColor Cyan
  if (-not $ipQueryOk -and ((On "basic") -or (On "quality"))) {
    Write-Host $(if (-not $script:PublicIpAllowed) { "  公网 IP 未查询 (未授权): 加 -AllowPublicIp 或交互答 y 后可查, 类型/风险未知" } else { "  IP 查询失败: 网络/源不可达 (已试 $script:IpSourcesTried 源), 类型/风险未知" }) -ForegroundColor Yellow
  }
  if (On "basic") {
    Write-Host "  出口 IP    $(if ($ip) { MaskIp $ip } else { '-' })"
    Write-Host "  ASN        $asnTxt"
    Write-Host "  组织       $orgTxt"
    Write-Host "  地区       $countryTxt / $regionTxt / $cityTxt"
  }
  if (On "quality") {
    $filled = if ($null -eq $risk) { 0 } else { [int][Math]::Round($risk/100*24) }
    $bar = ("█" * $filled) + ("░" * (24-$filled))
    Write-Host "  类型判定   $ipType"
    Write-Host "  风险评分   $bar $(if ($null -eq $risk) {'-'} else {$risk})/100"
    $factors = @(
      @("机房/托管", $hosting, "ip-api hosting"),
      @("代理", $proxy, "ip-api proxy"),
      @("VPN/Tor", ([bool]$who.security.vpn -or [bool]$who.security.tor), "ipwho.is security"),
      @("移动网络", [bool]$info.mobile, "ip-api mobile"),
      @("滥用/黑名单", [bool]$blListed,
        $(if ($null -ne $blListed) { "DNSBL $blListed/$blValid 命中 (硬指标)" + $(if ($script:BlSoft -gt 0) { "; 另 $($script:BlSoft) 库仅 PBL 动态池(住宅常态, 不计)" } else { "" }) }
          else { "未检测 (mail 模块未跑) (硬指标)" }))
    )
    $hitNames = @($factors | Where-Object { $_[1] } | ForEach-Object { $_[0] })
    if (-not $ipQueryOk) {
      Write-Host $(if (-not $script:PublicIpAllowed) { "  主要风险   未知 (未查询公网 IP, 不下结论)" } else { "  主要风险   未知 (IP 查询失败, 不下结论)" }) -ForegroundColor Yellow
    } elseif ($hitNames.Count -gt 0) {
      Write-Host "  主要风险   $($hitNames -join ' · ')" -ForegroundColor Red
    } else {
      Write-Host "  主要风险   无主要风险因子" -ForegroundColor Green
    }
    foreach ($f in $factors) {
      $mark = if (-not $ipQueryOk) { "未知" } elseif ($f[1]) { "命中" } else { "未命中" }
      Write-Host ("    {0} {1}  {2}" -f $f[0].PadRight(8), $mark, $f[2]) -ForegroundColor DarkGray
    }
    Write-Host "    评分口径: 类型判定加权估算, 仅供参考; 黑名单命中为硬指标" -ForegroundColor DarkGray
  }
  if (On "ipv6") {
    $v6 = ""
    if ($script:PublicIpAllowed) { try { $v6 = (Invoke-RestMethod -Uri "https://api6.ipify.org" -TimeoutSec 6).Trim() } catch {} }
    $script:Ipv6Full = $v6
    Write-Host "  IPv6       $(if ($v6) { MaskIpv6 $v6 } elseif (-not $script:PublicIpAllowed) {'未查询 (未授权)'} else {'无 / 不通'})"
  }
  if (On "mail") {
    if (-not (Get-Command Test-NetConnection -ErrorAction SilentlyContinue)) {
      Write-Host "  25端口 未检测: 缺 Test-NetConnection cmdlet (NetTCPIP 模块未装/被精简), 跳过端口检测; 补装 NetTCPIP/RSAT 后重试" -ForegroundColor Yellow
    } else {
      foreach ($h in @(@("Gmail MX","gmail-smtp-in.l.google.com"),
                       @("Outlook MX","outlook-com.olc.protection.outlook.com"),
                       @("QQ MX","mx1.qq.com"))) {
        $ok = Test-NetConnection -ComputerName $h[1] -Port 25 -InformationLevel Quiet -WarningAction SilentlyContinue
        Write-Host "  25端口 $($h[0])  $(if ($ok) {'可达'} else {'不通/被封'})"
      }
    }
    if ($null -ne $blListed) {
      Write-Host "  邮箱黑名单 $blListed/$blValid 个黑名单(硬)命中$(if ($script:BlSoft -gt 0) { " · 另 $($script:BlSoft) 库为 PBL 动态池 (住宅常态, 不计)" })"
      if ($script:BlDetail.Count -gt 0) {
        Write-Host "  黑名单明细 $($script:BlDetail -join ' · ')" -ForegroundColor DarkGray
      }
    }
  }
}

if (On "unlock") {
  Write-Host "`n▎流媒体 / AI 可达性  (HTTP 状态判定)" -ForegroundColor Cyan
  foreach ($u in @(@("TikTok","https://www.tiktok.com/"),
                   @("Netflix","https://www.netflix.com/title/80018499"),
                   @("YouTube","https://www.youtube.com/"),
                   @("ChatGPT","https://chatgpt.com/"),
                   @("Disney+","https://www.disneyplus.com/"),
                   @("Spotify","https://open.spotify.com/"))) {
    try {
      $r = Invoke-WebRequest -Uri $u[1] -TimeoutSec 7 -UseBasicParsing
      $script:UnlockOkN++
      Write-Host ("  {0,-10} 可达  {1}" -f $u[0], $r.StatusCode)
    } catch {
      $code = $_.Exception.Response.StatusCode.value__
      if (-not $code) { $script:UnlockBad += $u[0] }
      Write-Host ("  {0,-10} {1}  {2}" -f $u[0], $(if ($code) {"受限/异常"} else {"不可达"}), $code)
    }
  }
}

$Nets = @(if ($script:ConfPingNodes.Count -gt 0) { $script:ConfPingNodes } else { @(@("电信","202.96.209.5"), @("联通","202.106.0.20"), @("移动","211.136.112.50")) })
if (On "ping") {
  Write-Host "`n▎三网延迟" -ForegroundColor Cyan
  foreach ($n in $Nets) {
    $r = Test-Connection -ComputerName $n[1] -Count 3 -ErrorAction SilentlyContinue
    $times = @()
    foreach ($x in @($r)) {
      if ($null -eq $x) { continue }
      $props = $x.PSObject.Properties.Name
      if (($props -contains "Status") -and "$($x.Status)" -ne "Success") { continue }
      $v = $null
      if ($props -contains "ResponseTime") { $v = $x.ResponseTime }
      elseif ($props -contains "Latency") { $v = $x.Latency }
      if ($null -ne $v) { $times += [double]$v }
    }
    if ($times.Count -gt 0) {
      $avg = [int](($times | Measure-Object -Average).Average)
      $script:PingHits++
      Write-Host "  $($n[0])  $($n[1])  $avg ms"
    } else {
      $script:PingBad += $n[0]
      Write-Host "  $($n[0])  $($n[1])  超时/无响应" -ForegroundColor Yellow
    }
  }
}

if (On "route") {
  Write-Host "`n▎回程路由  (本机 → 三网代表节点; 运营商为跳点 ASN 批量查询+本地缓存, 查不到显示 -; 跳点 IP 不打码)" -ForegroundColor Cyan
  $rules = @(@("59.43.","电信 CN2 (AS4809)"), @("202.97.","电信 163 (AS4134)"),
             @("210.22.","联通 9929 (AS9929)"), @("218.105.","联通 9929 (AS9929)"),
             @("219.158.","联通 4837 (AS4837)"), @("223.118.","移动 CMI (AS58453)"),
             @("223.120.","移动 CMI (AS58453)"), @("211.136.","移动 CMNET (AS9808)"))
  function PadW($t, $w) {
    $t = [string]$t
    $dw = 0
    foreach ($ch in $t.ToCharArray()) {
      if ([int]$ch -ge 0x1100) { $dw += 2 } else { $dw += 1 }
    }
    if ($dw -gt $w) {
      while ($t.Length -gt 0 -and $dw -gt ($w - 2)) {
        $last = $t[$t.Length-1]
        $dw -= $(if ([int]$last -ge 0x1100) {2} else {1})
        $t = $t.Substring(0, $t.Length-1)
      }
      $t = $t.TrimEnd() + "… "; $dw += 2
    }
    return $t + (" " * ($w - $dw))
  }
  function IsPrivateIp($addr) {
    # 100.64.0.0/10 = 运营商级 NAT (CGNAT), 不是公网, 不能拿去查 ASN
    return $addr -match '^(10\.|127\.|192\.168\.|169\.254\.|172\.(1[6-9]|2\d|3[01])\.|0\.|22[4-9]\.|23\d\.|100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.|198\.1[89]\.|203\.0\.113\.|192\.0\.2\.|198\.51\.100\.)'
  }
  # collect all routes first so operators can be batch-queried once;
  # progress per node + hard total cap (process killed at the cap)
  $routeData = @()
  $routeCapSec = 135
  # 每网独立预算: 否则第一条网络 ICMP 过滤多、耗满 90s 后, 后两条直接被跳过
  $routePerNetSec = 45
  $routeSw = [Diagnostics.Stopwatch]::StartNew()
  $routeTimedOut = @{}
  $routeIdx = 0
  foreach ($n in $Nets) {
    $routeIdx++
    $hops = @()
    $remainSec = $routeCapSec - $routeSw.Elapsed.TotalSeconds
    if ($remainSec -le 0) {
      $routeTimedOut[$n[0]] = $true
      Write-Host "  回程路由 $routeIdx/$($Nets.Count) $($n[0]) 已达总上限 ${routeCapSec}s, 跳过" -ForegroundColor Yellow
      $routeData += ,@($n[0], $hops, $true)
      continue
    }
    $netCap = [Math]::Min($routePerNetSec, $remainSec)
    Write-Host "  回程路由 $routeIdx/$($Nets.Count) $($n[0]) $($n[1]) 探测中... (本网上限 ${netCap}s, 总剩余 $([int]$remainSec)s, 已用 $([int]$routeSw.Elapsed.TotalSeconds)s; ICMP 被过滤时跳点可能全为 *)" -ForegroundColor DarkGray
    if (Get-Command tracert.exe -ErrorAction SilentlyContinue) {
      $tmpOut = [IO.Path]::GetTempFileName()
      $out = @()
      try {
        $proc = Start-Process tracert.exe -ArgumentList @("-d","-h","20","-w","1000",$n[1]) `
          -NoNewWindow -PassThru -RedirectStandardOutput $tmpOut
        if (-not $proc.WaitForExit([int]($netCap * 1000))) {
          try { $proc.Kill() } catch {}
          $routeTimedOut[$n[0]] = $true
          Write-Host "  $($n[0]) 回程路由超过本网上限 ${netCap}s, 已终止并保留已探跳点" -ForegroundColor Yellow
        }
        $out = Get-Content $tmpOut -ErrorAction SilentlyContinue
      } catch { $out = @() }
      Remove-Item $tmpOut -ErrorAction SilentlyContinue
      foreach ($line in $out) {
        if ($line -notmatch '^\s*\d+\s+') { continue }
        $ipm = [regex]::Matches($line, '\d+\.\d+\.\d+\.\d+')
        $times = [regex]::Matches($line, '<?(\d+)\s*ms') |
          ForEach-Object { [int]$_.Groups[1].Value }
        $hopIp = if ($ipm.Count -gt 0) { $ipm[$ipm.Count-1].Value } else { $null }
        $lat = if ($hopIp -and $times.Count -gt 0) {
          [Math]::Round(($times | Measure-Object -Average).Average, 1)
        } else { $null }
        $hops += ,@($hopIp, $lat)
      }
      $routeData += ,@($n[0], $hops, $true)
    } else {
      $routeData += ,@($n[0], $hops, $false)
    }
  }
  # operator (ASN) lookup: one batch request + 7-day local cache;
  # any failure/timeout degrades to IP-only display ("-")
  $operators = @{}; $regions = @{}
  $want = @()
  foreach ($rd in $routeData) {
    foreach ($h in $rd[1]) {
      if ($h[0] -and -not $operators.ContainsKey($h[0])) {
        if (IsPrivateIp $h[0]) { $operators[$h[0]] = "内网/保留地址"; $regions[$h[0]] = "-" }
        elseif ($want -notcontains $h[0]) { $want += $h[0] }
      }
    }
  }
  if ($want.Count -gt 0) {
    $cacheDir = Join-Path $env:LOCALAPPDATA "nodecheck"
    $cachePath = Join-Path $cacheDir "asn-cache.json"
    $cache = @{}
    if (Test-Path $cachePath) {
      try {
        $raw = Get-Content $cachePath -Raw | ConvertFrom-Json
        # 旧版本曾把内网/CGNAT 地址也拿去查 ASN, 缓存里可能存着垃圾数据, 载入时剔除
        foreach ($prop in $raw.PSObject.Properties) {
          if (-not (IsPrivateIp $prop.Name)) { $cache[$prop.Name] = $prop.Value }
        }
      } catch {}
    }
    $now = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
    $todo = @()
    foreach ($addr in $want) {
      $ent = $cache[$addr]
      if ($ent -and $ent.op -and $ent.region -and ($now - [long]$ent.ts) -lt 7*86400) {
        $operators[$addr] = $ent.op; $regions[$addr] = $ent.region
      } else { $todo += $addr }
    }
    if ($todo.Count -gt 0 -and $script:PublicIpAllowed) {
      try {
        $payload = @($todo | ForEach-Object {
          @{ query = $_; fields = "status,query,as,org,isp,countryCode,regionName,city" } }) | ConvertTo-Json
        $rows = Invoke-RestMethod -Uri "http://ip-api.com/batch" -Method Post `
          -Body $payload -ContentType "application/json" -TimeoutSec 6 `
          -Headers @{"User-Agent"="nodecheck/0.1.0"}
        foreach ($row in @($rows)) {
          if ($row.status -ne "success") { continue }
          $asn = ($row.as -split " ")[0]
          $name = if ($row.org) { $row.org } elseif ($row.isp) { $row.isp }
                  else { ($row.as -replace "^$asn\s*","") }
          $op = ("$asn $name").Trim()
          $region = (@($row.countryCode, $(if ($row.city) {$row.city} else {$row.regionName})) |
            Where-Object { $_ }) -join " "
          if (-not $region) { $region = "-" }
          if ($row.query -and $op) {
            $operators[$row.query] = $op; $regions[$row.query] = $region
            $cache[$row.query] = @{ op = $op; region = $region; ts = $now }
          }
        }
        New-Item -ItemType Directory -Force $cacheDir | Out-Null
        $cache | ConvertTo-Json | Set-Content $cachePath -Encoding UTF8
      } catch {}
    }
  }
  # ASN 数据自检: 时延 <= 10ms 的跳点基本都在本省/国内, 若 ip-api 报成境外,
  # 说明它对这个地址的 ASN/地区是错的(邻居库污染), 按"不明"处理并告知, 避免误导线路结论
  $asnSuspect = @{}
  foreach ($rd in $routeData) {
    foreach ($h in $rd[1]) {
      if (-not $h[0]) { continue }
      $rg = $regions[$h[0]]
      if (-not $rg -or $rg -eq "-" -or $rg -match '^CN') { continue }
      if ($null -ne $h[1] -and [double]$h[1] -le 10) {
        $asnSuspect[$h[0]] = "本跳 $($h[1])ms 却报 $rg"
        $operators[$h[0]] = "不明 (ASN 存疑)"; $regions[$h[0]] = "-"
      }
    }
  }
  # 完成口径: 自然跑完且有跳点 = 完整; 被本网上限截断但有 >=3 个应答跳点 = 部分;
  # 无 tracert / 全 * = 无数据
  $script:RoutePartial = @()
  foreach ($rd in $routeData) {
    $responding = @($rd[1] | Where-Object { $_[0] }).Count
    if (-not $rd[2] -or $responding -eq 0) {
      $script:RouteBad += $rd[0]
    } elseif ($routeTimedOut[$rd[0]] -and $responding -ge 3) {
      $script:RoutePartial += $rd[0]
    } elseif ($routeTimedOut[$rd[0]]) {
      $script:RouteBad += $rd[0]
    }
  }
  $script:RouteHops = $Nets.Count - $script:RouteBad.Count - $script:RoutePartial.Count
  foreach ($rd in $routeData) {
    $netName = $rd[0]; $hops = $rd[1]
    if (-not $rd[2]) {
      Write-Host "  $netName  无 tracert, 跳过（可选功能中启用）" -ForegroundColor Yellow
      continue
    }
    $lines = @()
    foreach ($h in $hops) {
      if (-not $h[0]) { continue }
      foreach ($r in $rules) {
        if ($h[0].StartsWith($r[0]) -and $lines -notcontains $r[1]) { $lines += $r[1] }
      }
    }
    if (-not $lines) {
      $ops = @()
      foreach ($h in $hops) {
        $op = if ($h[0]) { $operators[$h[0]] } else { $null }
        if ($op -and $op -notmatch '内网' -and $ops -notcontains $op) { $ops += $op }
      }
      $lineTxt = if ($ops) { "未识别骨干 · 运营商: " + (($ops | Select-Object -First 4) -join ' → ') }
                 else { "未识别" }
    } else { $lineTxt = $lines -join ' → ' }
    if ($routeTimedOut[$netName] -and $hops.Count -eq 0) {
      Write-Host "  $netName  超时跳过 (超过本网上限 ${routePerNetSec}s 或总上限 ${routeCapSec}s)" -ForegroundColor Yellow
      continue
    }
    $noResp = @($hops | Where-Object { -not $_[0] }).Count
    if ($hops.Count -gt 0 -and $noResp -eq $hops.Count) {
      Write-Host "  $netName  跳点全部无响应: 可能 ICMP 被过滤/运营商不回 TTL 超时, 不代表链路不通" -ForegroundColor Yellow
      # ICMP fully filtered (common on vendor cloud PCs): TCP reachability fallback
      $tcpOk = $false; $tcpMs = $null
      foreach ($port in @(443, 80, 53)) {
        try {
          $sw2 = [Diagnostics.Stopwatch]::StartNew()
          $client = New-Object Net.Sockets.TcpClient
          $iar = $client.BeginConnect(($Nets | Where-Object { $_[0] -eq $netName } | Select-Object -First 1)[1], $port, $null, $null)
          if ($iar.AsyncWaitHandle.WaitOne(3000)) {
            $client.EndConnect($iar); $sw2.Stop()
            $tcpOk = $true; $tcpMs = $sw2.ElapsedMilliseconds; $client.Close(); break
          }
          $client.Close()
        } catch {}
      }
      if ($tcpOk) { Write-Host "  $netName  TCP 探测可达 ($tcpMs ms), 链路通, 仅 ICMP 路由被过滤" -ForegroundColor Green }
      else { Write-Host "  $netName  TCP 探测亦无响应, 可能厂商策略限制出站" -ForegroundColor Yellow }
    } elseif ($hops.Count -ge 3 -and $noResp * 2 -ge $hops.Count) {
      Write-Host "  $netName  部分跳点无响应 ($noResp/$($hops.Count)), 可能 ICMP 过滤" -ForegroundColor DarkGray
    }
    Write-Host "  $netName  线路: $lineTxt  (tracert, $($hops.Count) 跳)"
    $opW = 12; $rgW = 8
    foreach ($h in $hops) {
      if ($h[0] -and $operators[$h[0]]) {
        $opW = [Math]::Min(28, [Math]::Max($opW, $operators[$h[0]].Length))
      }
      if ($h[0] -and $regions[$h[0]]) {
        $rgW = [Math]::Min(18, [Math]::Max($rgW, $regions[$h[0]].Length))
      }
    }
    Write-Host ("    " + (PadW "跳" 4) + (PadW "IP" 16) + (PadW "运营商" ($opW+2)) + (PadW "地区" ($rgW+2)) + "延迟") -ForegroundColor DarkGray
    for ($i=0; $i -lt $hops.Count; $i++) {
      $hopIp = if ($hops[$i][0]) { $hops[$i][0] } else { "*" }
      $op = if ($hops[$i][0] -and $operators[$hops[$i][0]]) { $operators[$hops[$i][0]] } else { "-" }
      $rg = if ($hops[$i][0] -and $regions[$hops[$i][0]]) { $regions[$hops[$i][0]] } else { "-" }
      $latTxt = if ($null -ne $hops[$i][1]) { "$($hops[$i][1]) ms" } else { "-" }
      Write-Host ("    " + (PadW ($i+1) 4) + (PadW $hopIp 16) + (PadW $op ($opW+2)) + (PadW $rg ($rgW+2)) + $latTxt)
    }
  }
  if ($asnSuspect.Count -gt 0) {
    foreach ($k in @($asnSuspect.Keys | Sort-Object)) {
      Write-Host "  提示   $k 的 ASN/地区存疑: $($asnSuspect[$k]), 已按不明处理" -ForegroundColor Yellow
    }
  }
  # 三网若前几跳完全一致, 说明都从同一出口出去, 对比意义有限
  $prefixes = @()
  foreach ($rd in $routeData) {
    $first3 = @($rd[1] | Select-Object -First 3 | ForEach-Object { $_[0] })
    if ($rd[2] -and $first3.Count -ge 3 -and @($first3 | Where-Object { $_ }).Count -eq 3) {
      $prefixes += ($first3 -join ">")
    }
  }
  if ($prefixes.Count -ge 2 -and @($prefixes | Sort-Object -Unique).Count -eq 1) {
    Write-Host "  提示   三网前 3 跳完全一致, 本机都从同一 (云内网) 出口出去, 三网对比代表性有限" -ForegroundColor Yellow
  }
  if ($script:RouteBad.Count -gt 0) {
    Write-Host "  提示   回程路由 完整 $($script:RouteHops)/$($Nets.Count)$(if ($script:RoutePartial.Count -gt 0) { " · 被截断但有跳点 $($script:RoutePartial -join '/')" })$(if ($script:RouteBad.Count -gt 0) { " · 无数据 $($script:RouteBad -join '/')" }) (本网上限 ${routePerNetSec}s, 总上限 ${routeCapSec}s)" -ForegroundColor Yellow
  }
  Write-Host "  去程需在本地测: tracert <本机IP>, 本机只能测回程" -ForegroundColor DarkGray
}
if (On "speed") {
  Write-Host "`n▎国内下载测速  (镜像站 Range 下载 8MiB)" -ForegroundColor Cyan
  $SpeedNodes = @(if ($script:ConfSpeedNodes.Count -gt 0) { $script:ConfSpeedNodes } else { @(@("清华镜像","https://mirrors.tuna.tsinghua.edu.cn/ubuntu-releases/24.04/"), @("南大镜像","https://mirror.nju.edu.cn/ubuntu-releases/24.04/"), @("中科大镜像","https://mirrors.ustc.edu.cn/ubuntu-releases/24.04/")) })
  foreach ($m in $SpeedNodes) {
    try {
      # directory URL -> latest live-server ISO in the listing;
      # the point-release version is never hard-coded (old ones 404)
      $url = $m[1]
      if ($url.EndsWith("/")) {
        $names = @()
        try {
          $listing = (Invoke-WebRequest -Uri $url -TimeoutSec 6 -UseBasicParsing -Headers @{"User-Agent"="nodecheck/0.1.0"}).Content
          if ($listing) {
            $names = [regex]::Matches($listing, 'ubuntu-\d+\.\d+(?:\.\d+)?-live-server-amd64\.iso') |
              ForEach-Object { $_.Value } | Sort-Object -Unique
          }
        } catch {}
        # 目录页取不到(403/改版)不等于文件不存在: 用兜底候选名继续逐个探测
        if (-not $names) {
          Write-Host "  $($m[0])  目录页不可用, 改用兜底候选名探测" -ForegroundColor DarkGray
          $names = @("ubuntu-24.04.5-live-server-amd64.iso","ubuntu-24.04.4-live-server-amd64.iso",
                     "ubuntu-24.04.3-live-server-amd64.iso","ubuntu-24.04.2-live-server-amd64.iso",
                     "ubuntu-24.04.1-live-server-amd64.iso","ubuntu-24.04-live-server-amd64.iso")
        }
        # 目录页里的版本号不等于文件真实存在: 逐个探测, 取第一个真正返回 200/206 的
        $cands = @($names | Sort-Object {
            [version]($_ -replace '^ubuntu-','' -replace '-live-server-amd64\.iso$','') } -Descending)
        $picked = $null; $lastErr = ""
        foreach ($cn in $cands) {
          $probe = $url + $cn
          try {
            $hreq = [Net.HttpWebRequest]::Create($probe)
            $hreq.Method = "GET"; $hreq.AddRange(0, 1023); $hreq.Timeout = 6000
            # .NET 默认 UA 是 IE7, 镜像站 WAF 会直接 403; 必须显式给一个非浏览器 UA
            $hreq.UserAgent = "nodecheck/0.1.0"
            $hresp = $hreq.GetResponse(); $hresp.Close()
            $picked = $probe; break
          } catch {
            $code = $_.Exception.Response.StatusCode.value__
            $lastErr = if ($code) { "HTTP $code" } else {
              $inner = $_.Exception.InnerException
              if ($inner -is [Net.WebException]) { "连接失败 (端口被拦/域名不可达): $($inner.Message -replace '\s+',' ')" }
              else { $_.Exception.Message }
            }
            # 只有 404 是"该版本文件不存在", 换候选名才有意义;
            # 连接/重定向失败 (如阿里 302 跳 http) 换文件名结果一样, 直接停并如实报
            if ($code -ne 404) { break }
            continue
          }
        }
        if (-not $picked) { throw "候选 ISO 全部不可用 ($($cands.Count) 个, 最近一次: $lastErr)" }
        $url = $picked
      }
      $sw = [Diagnostics.Stopwatch]::StartNew()
      $req = [Net.HttpWebRequest]::Create($url)
      $req.AddRange(0, 8MB-1); $req.Timeout = 20000
      $req.UserAgent = "nodecheck/0.1.0"
      $resp = $req.GetResponse(); $stream = $resp.GetResponseStream()
      $buf = New-Object byte[] 262144; $got = 0
      # 服务器忽略 Range 时只读满 8MiB 就停, 不把整个 ISO 下完
      while ($got -lt 8MB -and ($n = $stream.Read($buf, 0, $buf.Length)) -gt 0) { $got += $n }
      $sw.Stop()
      $mbps = $got / $sw.Elapsed.TotalSeconds / 1MB
      Write-Host ("  {0}  {1:N1} MB/s ({2:N0} Mbps)" -f $m[0], $mbps, ($mbps*8))
      $script:SpeedOk = $true
      if ($null -eq $script:SpeedBest -or $mbps -gt $script:SpeedBest) {
        $script:SpeedBest = [Math]::Round($mbps,1)
      }
    } catch {
      $code = $_.Exception.Response.StatusCode.value__
      $reason = if ($code) { "HTTP $code" } else {
        $inner = $_.Exception.InnerException
        if ($inner -is [Net.WebException]) { "连接失败 (端口被拦/域名不可达): $($inner.Message -replace '\s+',' ')" }
        else { $_.Exception.Message }
      }
      $script:SpeedBad += $m[0]
      Write-Host "  $($m[0])  失败: $reason" -ForegroundColor Yellow
    }
  }
}

if (On "hw") {
  Write-Host "`n▎硬件跑分  (轻量版)" -ForegroundColor Cyan
  $sha = [Security.Cryptography.SHA256]::Create()
  $data = [Text.Encoding]::UTF8.GetBytes("x" * 1024)
  $sw = [Diagnostics.Stopwatch]::StartNew()
  for ($i=0; $i -lt 60000; $i++) { $data = $sha.ComputeHash($data) }
  $sw.Stop()
  $cpuOps = [int](60000/$sw.Elapsed.TotalSeconds)
  $script:HwOk = $cpuOps -gt 0
  Write-Host "  CPU 单核   $cpuOps ops/s"
  $tmp = [IO.Path]::GetTempFileName()
  $chunk = New-Object byte[] 1MB
  $sw = [Diagnostics.Stopwatch]::StartNew()
  $fs = [IO.File]::Create($tmp)
  for ($i=0; $i -lt 64; $i++) { $fs.Write($chunk, 0, $chunk.Length) }
  $fs.Flush($true); $fs.Close(); $sw.Stop()
  Write-Host "  磁盘 IO    写 $([int](64/$sw.Elapsed.TotalSeconds)) MB/s"
  Remove-Item $tmp -ErrorAction SilentlyContinue
}

if (On "ports") {
  Write-Host "`n▎端口扫描  (本机监听判定, 不代表公网可达)" -ForegroundColor Cyan
  $listen = @()
  try {
    $listen = Get-NetTCPConnection -State Listen -ErrorAction Stop |
      Select-Object -ExpandProperty LocalPort -Unique
    $script:PortsOk = $true
  } catch { Write-Host "  监听表读取失败 (Get-NetTCPConnection 不可用), 下表不可信" -ForegroundColor Yellow }
  foreach ($pp in @(@(22,"SSH"),@(53,"DNS"),@(80,"HTTP"),@(443,"HTTPS"),@(3306,"MySQL"),
                    @(5432,"PostgreSQL"),@(6379,"Redis"),@(8080,"HTTP-alt"),@(8443,"HTTPS-alt"),
                    @(27017,"MongoDB"),@(3389,"RDP"),@(25,"SMTP"),@(110,"POP3"),@(143,"IMAP"))) {
    $isOpen = $listen -contains $pp[0]
    Write-Host ("  {0,-6} {1,-12} {2}" -f $pp[0], $pp[1], $(if ($isOpen) {"开放"} else {"关闭"}))
  }
}
if (On "dns") {
  Write-Host "`n▎DNS 检测  (example.com 解析 + 随机域名 NXDOMAIN 判定)" -ForegroundColor Cyan
  $dnsAny = $false; $dnsSets = @()
  foreach ($srv in @(@("系统 DNS",$null),@("阿里 223.5.5.5","223.5.5.5"),@("Google 8.8.8.8","8.8.8.8"))) {
    try {
      $sw = [Diagnostics.Stopwatch]::StartNew()
      if ($srv[1]) { $ans = Resolve-DnsName example.com -Type A -Server $srv[1] -ErrorAction Stop }
      else { $ans = Resolve-DnsName example.com -Type A -ErrorAction Stop }
      $sw.Stop()
      $ips = @($ans | Where-Object IPAddress | ForEach-Object IPAddress)
      if ($ips.Count) { $dnsAny = $true; $dnsSets += ,($ips -join ",") }
      else { $script:DnsBad += $srv[0] }
      Write-Host ("  {0,-16} {1} ms  {2}" -f $srv[0], $sw.ElapsedMilliseconds, ($ips -join ", "))
    } catch {
      $script:DnsBad += $srv[0]
      Write-Host "  $($srv[0])  无响应/不可用" -ForegroundColor Yellow
    }
  }
  $randName = "nx-" + (-join ((97..122) | Get-Random -Count 12 | ForEach-Object {[char]$_})) + ".example.com"
  $polluted = $null
  try {
    $r = Resolve-DnsName $randName -Type A -Server 223.5.5.5 -ErrorAction Stop
    if (@($r | Where-Object IPAddress).Count) { $polluted = $true } else { $polluted = $false }
  } catch { if ($_.Exception.Message -match "DNS name does not exist|NXDOMAIN|Non-existent") { $polluted = $false } }
  if ($null -eq $polluted) { Write-Host "  污染判定     未能判定 (DNS 源无响应)" -ForegroundColor Yellow }
  elseif ($polluted) { Write-Host "  污染判定     随机域名被解析, 疑似 DNS 污染/泛解析" -ForegroundColor Red }
  else { Write-Host "  污染判定     随机域名正常 NXDOMAIN, 未见污染" -ForegroundColor Green }
  $script:DnsOk = $dnsAny
}
if (On "time") {
  Write-Host "`n▎时间同步" -ForegroundColor Cyan
  $offset = $null; $timeSrc = "-"
  foreach ($srv in @("ntp.aliyun.com","pool.ntp.org","time.cloudflare.com")) {
    try {
      $udp = New-Object Net.Sockets.UdpClient
      $udp.Client.ReceiveTimeout = 4000
      $pkt = New-Object byte[] 48; $pkt[0] = 0x1B
      $t0 = [DateTime]::UtcNow
      [void]$udp.Send($pkt, 48, $srv, 123)
      $ep = New-Object Net.IPEndPoint([Net.IPAddress]::Any, 0)
      $data = $udp.Receive([ref]$ep); $t1 = [DateTime]::UtcNow; $udp.Close()
      $sec = [BitConverter]::ToUInt32(($data[43..40]), 0) - 2208988800
      $frac = [BitConverter]::ToUInt32(($data[47..44]), 0) / [Math]::Pow(2,32)
      $serverT = [DateTimeOffset]::FromUnixTimeSeconds($sec).UtcDateTime.AddSeconds($frac)
      $offset = [Math]::Round(($serverT - $t0.AddTicks(($t1-$t0).Ticks/2)).TotalSeconds, 3)
      $timeSrc = $srv; break
    } catch {}
  }
  if ($null -eq $offset) { Write-Host "  时钟偏差   查询失败 (NTP 不可达)" -ForegroundColor Yellow }
  else { Write-Host ("  时钟偏差   {0:+0.000;-0.000} 秒  (源 {1}, 正=本机慢)" -f $offset, $timeSrc) }
  $script:TimeOk = ($null -ne $offset)
}
if (On "security") {
  Write-Host "`n▎安全基线  (只提示不修改)" -ForegroundColor Cyan
  $sshListen = $false
  try { $sshListen = [bool](Get-NetTCPConnection -State Listen -LocalPort 22 -ErrorAction Stop) } catch {}
  Write-Host "  SSH 端口     $(if ($sshListen) {'22 监听中'} else {'22 未监听/未装 OpenSSH'})"
  try {
    foreach ($prof in Get-NetFirewallProfile) {
      Write-Host "  防火墙 $($prof.Name)  $(if ($prof.Enabled) {'开启'} else {'关闭 (建议开启)'})"
    }
  } catch {
    $script:SecurityNotes += "防火墙状态不可读"
    Write-Host "  防火墙       读取失败" -ForegroundColor Yellow
  }
  try {
    $admins = Get-LocalGroupMember -Group "Administrators" | ForEach-Object Name
    Write-Host "  管理员账号   $($admins -join ', ')"
    # PasswordNeverExpires 属性在部分 Windows 10 上返回空; 直接读 SAM 标志位 UF_DONT_EXPIRE_PASSWD(0x10000)
    $noExpire = @()
    $pwFlagOk = $false
    try {
      Add-Type -Namespace NC -Name Net -ErrorAction SilentlyContinue -MemberDefinition @'
[StructLayout(LayoutKind.Sequential, CharSet=CharSet.Unicode)] public struct USER_INFO_1 {
  public string usri1_name; public string usri1_password; public int usri1_password_age;
  public int usri1_priv; public string usri1_home_dir; public string usri1_comment;
  public int usri1_flags; public string usri1_script_path; }
[DllImport("netapi32.dll", CharSet=CharSet.Unicode)] public static extern int NetUserGetInfo(string srv, string user, int level, out IntPtr buf);
[DllImport("netapi32.dll")] public static extern int NetApiBufferFree(IntPtr buf);
'@
      foreach ($u in (Get-LocalUser | Where-Object { $_.Enabled })) {
        $ptr = [IntPtr]::Zero
        if ([NC.Net]::NetUserGetInfo($null, $u.Name, 1, [ref]$ptr) -eq 0 -and $ptr -ne [IntPtr]::Zero) {
          try {
            $ui = [Runtime.InteropServices.Marshal]::PtrToStructure($ptr, [type]'NC.Net+USER_INFO_1')
            if ($ui.usri1_flags -band 0x10000) { $noExpire += $u.Name }
            $pwFlagOk = $true
          } finally { [void][NC.Net]::NetApiBufferFree($ptr) }
        }
      }
    } catch {}
    if (-not $pwFlagOk) {
      $noExpire = @(Get-LocalUser | Where-Object { $_.Enabled -and $_.PasswordNeverExpires } | ForEach-Object Name)
    }
    if (-not $pwFlagOk) { $script:SecurityNotes += "密码永不过期属性读取受限, 结果可能不全" }
    Write-Host "  密码永不过期 $(if ($noExpire) {$noExpire -join ', '} else {'无'})$(if (-not $pwFlagOk) {' (属性读取受限, 结果可能不全)'})"
  } catch {
    $script:SecurityNotes += "本地账号不可读"
    Write-Host "  本地账号     读取失败 (权限?)" -ForegroundColor Yellow
  }
  $script:SecurityOk = $true
}
if (On "specs") {
  Write-Host "`n▎机器规格" -ForegroundColor Cyan
  $os = Get-CimInstance Win32_OperatingSystem
  $cs = Get-CimInstance Win32_ComputerSystem
  $cpus = @(Get-CimInstance Win32_Processor)
  $cpu0 = $cpus[0]
  $physCores = ($cpus | Measure-Object NumberOfCores -Sum).Sum
  $logical = ($cpus | Measure-Object NumberOfLogicalProcessors -Sum).Sum
  # 虚拟化判定: SMBIOS 厂商/机型白名单 (含各云厂商) + HypervisorPresent 佐证
  $vmModelHits = "Virtual|VMware|Hyper-V|QEMU|KVM|VirtualBox|OpenStack|Nova|Bochs|Parallels|Xen|HVM domU|EC2|Aliyun"
  # HypervisorPresent 单独为真也可能是物理机开了 Hyper-V/VBS, 不能单独判虚拟机;
  # 须 SMBIOS 机型/厂商命中白名单才确认 (Microsoft/Huawei/Google/Red Hat 另有物理机, 要机型佐证)
  $smbiosVm = ($cs.Model -match $vmModelHits) -or
              ($cs.Manufacturer -match "VMware|QEMU|innotek|OpenStack|Amazon|Alibaba|Aliyun|Tencent|Xen|Parallels|Bochs") -or
              ($cs.Manufacturer -match "Microsoft" -and $cs.Model -match "Virtual") -or
              ($cs.Manufacturer -match "Huawei" -and $cs.Model -match "ECS|Cloud|Virtual") -or
              ($cs.Manufacturer -match "Google" -and $cs.Model -match "Compute Engine|Virtual") -or
              ($cs.Manufacturer -match "Red Hat" -and $cs.Model -match "KVM|Virtual")
  $hyperOnly = ([bool]$cs.HypervisorPresent) -and (-not $smbiosVm)
  $isVm = $smbiosVm
  $vmPlatform = if ($cs.Model -match 'OpenStack') { "OpenStack (Nova/KVM)" }
                elseif ($cs.Model -match 'VMware') { "VMware" }
                elseif ($cs.Model -match 'VirtualBox') { "VirtualBox" }
                elseif ($cs.Model -match 'HVM domU' -or $cs.Manufacturer -match 'Xen') { "Xen" }
                elseif ($cs.Manufacturer -match 'Amazon') { "AWS EC2 (Nitro/Xen)" }
                elseif ($cs.Manufacturer -match 'Alibaba|Aliyun') { "阿里云 ECS" }
                elseif ($cs.Manufacturer -match 'Tencent') { "腾讯云 CVM" }
                elseif ($cs.Manufacturer -match 'Huawei') { "华为云 ECS" }
                elseif ($cs.Manufacturer -match 'Microsoft') { "Hyper-V" }
                elseif ($cs.Model -match 'QEMU|KVM') { "QEMU/KVM" }
                elseif ($isVm) { "$($cs.Manufacturer) $($cs.Model)".Trim() }
                else { "" }
  $boot = $os.LastBootUpTime
  $up = (Get-Date) - $boot
  Write-Host "  主机       $env:COMPUTERNAME"
  Write-Host "  系统       $($os.Caption) $($os.Version) (build $($os.BuildNumber))"
  Write-Host "  虚拟化     $(if ($isVm) {"存在 · 平台 $vmPlatform"} elseif ($hyperOnly) {'未确认 · HypervisorPresent=True (物理机开启 Hyper-V/VBS 亦如此, SMBIOS 未命中虚拟机白名单)'} else {'物理机/未检出虚拟化'})"
  Write-Host "  判定依据   HypervisorPresent=$($cs.HypervisorPresent) · SMBIOS $($cs.Manufacturer) / $($cs.Model)" -ForegroundColor DarkGray
  Write-Host "  — 宿主机（云厂商侧）—" -ForegroundColor DarkGray
  if ($isVm) {
    Write-Host "  物理规格   不可见（虚拟化隔离）: guest 内只能读到分配值, 拿不到宿主真实物理核/内存/磁盘" -ForegroundColor Yellow
    try {
      $bios = Get-CimInstance Win32_BIOS
      Write-Host "  平台线索   BIOS $($bios.Manufacturer) $($bios.SMBIOSBIOSVersion) · 序列号 $($bios.SerialNumber)" -ForegroundColor DarkGray
    } catch {}
    Write-Host "  CPU 型号   $($cpu0.Name)" -ForegroundColor DarkGray
    Write-Host "  说明       CPU 型号被虚拟化层抽象, 不能据此反推宿主真实 CPU 型号/主频" -ForegroundColor DarkGray
  } else {
    Write-Host "  CPU        $($cpu0.Name)"
    Write-Host "  核数       $logical 线程 / $physCores 物理核 · $([Math]::Round($cpu0.MaxClockSpeed/1000,2)) GHz"
    Write-Host "  内存总量   $([int]($cs.TotalPhysicalMemory/1MB)) MiB"
    try {
      $pd = Get-PhysicalDisk
      $diskTot = [int](($pd | Measure-Object Size -Sum).Sum / 1GB)
      $media = ($pd | ForEach-Object { "$($_.MediaType)/$($_.BusType)" }) -join ", "
      Write-Host "  磁盘总量   $diskTot GiB · $media"
    } catch { Write-Host "  磁盘总量   未知 (Get-PhysicalDisk 不可读)" }
  }
  Write-Host "  — 本机实际分配 —" -ForegroundColor DarkGray
  Write-Host "  CPU        $logical 核可用 · 负载 $($cpu0.LoadPercentage)%"
  Write-Host "  内存       $([int]($os.TotalVisibleMemorySize/1KB)) MiB 分配 · 可用 $([int]($os.FreePhysicalMemory/1KB)) MiB"
  try {
    $c = Get-CimInstance Win32_LogicalDisk -Filter "DeviceID='C:'"
    Write-Host "  磁盘 C:    $([int]($c.Size/1GB)) GiB 分配 · 可用 $([int]($c.FreeSpace/1GB)) GiB"
  } catch {}
  Write-Host "  开机时长   $($up.Days) 天 $($up.Hours) 小时 $($up.Minutes) 分"
  if (-not $isVm -and $logical -gt $physCores * 2) {
    Write-Host "  超售判定   逻辑核明显多于物理核, 注意超线程/超售" -ForegroundColor Yellow
  } elseif ($isVm) {
    Write-Host "  超售判定   不可测 (guest 内没有 steal time, 看不到宿主争抢)" -ForegroundColor DarkGray
  } else {
    Write-Host "  超售判定   未见明显超售迹象 (Windows 无 steal time 指标)" -ForegroundColor Green
  }
  $script:SpecsOk = [bool]$cpu0.Name
  $script:HostVisible = -not $isVm
}

# history (local JSON)
$histDir = Join-Path $env:LOCALAPPDATA "nodecheck"
$histPath = Join-Path $histDir "last-v2.json"
$legacyHistPath = Join-Path $histDir "last.json"
$readHistPath = if (Test-Path $histPath) { $histPath } elseif (Test-Path $legacyHistPath) { $legacyHistPath } else { $null }
if ((On "basic") -or (On "quality")) {
  if ($readHistPath) {
    try {
      $prev = Get-Content $readHistPath -Raw | ConvertFrom-Json
      Write-Host "  历史对比   上次 $($prev.ts) · 风险 $($prev.risk)" -ForegroundColor DarkGray
    } catch {}
  } elseif (@($DefaultKeys | Where-Object { $Selected -notcontains $_ }).Count -eq 0) {
    Write-Host "  历史对比   首次运行, 已存 $histPath" -ForegroundColor DarkGray
  }
}
if (@($DefaultKeys | Where-Object { $Selected -notcontains $_ }).Count -eq 0) {
  $canWriteHistory = $true
  if (Test-Path $histPath) {
    try {
      $existingHistory = Get-Content $histPath -Raw | ConvertFrom-Json
      if ($existingHistory.schema -ne "nodecheck-history-v2") { $canWriteHistory = $false }
    } catch { $canWriteHistory = $false }
  }
  if ($canWriteHistory) {
    New-Item -ItemType Directory -Force $histDir | Out-Null
    $histObj = @{ schema = "nodecheck-history-v2"; platform = "windows"
       ts = Get-Date -Format "yyyy-MM-dd HH:mm"; risk = $risk; ip_type = $ipType
       asn = $asnTxt
       unlock_ok = [int]$script:UnlockOkN
       ping_hits = [int]$script:PingHits; route_done = [int]$script:RouteHops
       speed_ok = [bool]$script:SpeedOk; speed_mbps = $script:SpeedBest
       bl = $blListed }
    $histObj | ConvertTo-Json | Set-Content $histPath -Encoding UTF8
    try {
      $histObj | ConvertTo-Json | Set-Content (Join-Path $histDir ("history-{0}.json" -f (Get-Date -Format "yyyyMMddHHmmss"))) -Encoding UTF8
      $keepN = [int]$script:HistoryKeep
      $allHist = @(Get-ChildItem -Path $histDir -Filter 'history-*.json' -ErrorAction SilentlyContinue | Sort-Object Name)
      if ($keepN -ge 0 -and $allHist.Count -gt $keepN) {
        $allHist[0..($allHist.Count - $keepN - 1)] | Remove-Item -Force -ErrorAction SilentlyContinue
      }
    } catch {}
  }
}
# data completeness (selected modules only; 子项计 + 部分标注, 与 bash 版统一口径:
# 全子项齐=齐全, 部分子项缺=部分(不计齐全), 全缺=缺)
$fields = @()
function AddField($name, $ok, $reason, $partialReason = "") {
  $status = if ($ok) { "ok" } elseif ($partialReason) { "partial" } else { "missing" }
  $script:fields += ,@($name, $status, $(if ($status -eq "partial") { $partialReason } else { $reason }))
}
if ((On "basic") -or (On "quality")) {
  AddField "出口IP" ([bool]$ip) $(if (-not $script:PublicIpAllowed) { "未查询 (未授权)" } else { "已试 $script:IpSourcesTried 源" })
  AddField "ASN" ($asnTxt -ne "-") $(if (-not $script:PublicIpAllowed) { "未查询 (未授权)" } else { "已试 $script:IpSourcesTried 源" })
  AddField "组织" ($orgTxt -ne "-") $(if (-not $script:PublicIpAllowed) { "未查询 (未授权)" } else { "已试 $script:IpSourcesTried 源" })
  AddField "地区" ($countryTxt -ne "-" -and $cityTxt -ne "-") $(if (-not $script:PublicIpAllowed) { "未查询 (未授权)" } else { "已试 $script:IpSourcesTried 源" })
}
if (On "quality") {
  AddField "IP类型" ($null -ne $risk) $(if (-not $script:PublicIpAllowed) { "未查询 (未授权)" } else { "查询失败标未知" })
  AddField "风险评分" ($null -ne $risk) $(if (-not $script:PublicIpAllowed) { "未查询 (未授权)" } else { "查询失败标未知" })
}
if (On "unlock") {
  $bad = @($script:UnlockBad)
  AddField "解锁可达" ($bad.Count -eq 0) "6 站均不可达" `
    $(if ($bad.Count -gt 0 -and $bad.Count -lt 6) { "$($bad.Count)/6 站不可达: $($bad -join '/')" } else { "" })
}
if (On "ping") {
  $bad = @($script:PingBad)
  AddField "三网延迟" ($bad.Count -eq 0) "三节点均超时" `
    $(if ($bad.Count -gt 0 -and $bad.Count -lt 3) { "$($bad -join '/') 超时" } else { "" })
}
if (On "route") {
  $bad = @($script:RouteBad)
  AddField "回程路由" ($bad.Count -eq 0 -and $script:RoutePartial.Count -eq 0) "三网均无路由数据" `
    $(if ($bad.Count -gt 0 -and $bad.Count -lt 3) { "$($bad -join '/') 无路由数据" } elseif ($bad.Count -eq 0 -and $script:RoutePartial.Count -gt 0) { "$($script:RoutePartial -join '/') 被本网上限截断(有跳点)" } elseif ($bad.Count -gt 0) { "三网均无路由数据" } else { "" })
}
if (On "speed") {
  $bad = @($script:SpeedBad)
  AddField "国内测速" ($bad.Count -eq 0) "镜像均失败" `
    $(if ($bad.Count -gt 0 -and $bad.Count -lt 3) { "$($bad -join '/') 失败" } else { "" })
}
if (On "ipv6") { AddField "IPv6" ([bool]$script:Ipv6Full) $(if (-not $script:PublicIpAllowed) { "未查询 (未授权)" } else { "无 IPv6/不通" }) }
if (On "mail") {
  AddField "邮箱黑名单" ($null -ne $blListed -and $blValid -ge $script:BlZoneTotal) "DNSBL 无有效库" `
    $(if ($null -ne $blListed -and $blValid -lt $script:BlZoneTotal) {
        "仅 $blValid/$script:BlZoneTotal 库有效" } else { "" })
}
if (On "hw") { AddField "硬件跑分" ([bool]$script:HwOk) "跑分失败" }
if (On "specs") {
  AddField "机器规格" ([bool]$script:SpecsOk) "CIM 不可读"
  # 虚拟化隔离下宿主规格本就不可见: 标部分(仅分配规格), 不算缺, 与 bash 版一致
  AddField "宿主机规格" ([bool]$script:HostVisible) "" `
    $(if (-not $script:HostVisible) { "宿主信息不可见（虚拟化隔离）, 仅分配规格" } else { "" })
}
if (On "ports") { AddField "端口扫描" ([bool]$script:PortsOk) "扫描失败" }
if (On "dns") {
  $bad = @($script:DnsBad)
  AddField "DNS检测" ($bad.Count -eq 0) "各 DNS 源无响应" `
    $(if ($bad.Count -gt 0 -and $bad.Count -lt 3) { "$($bad -join '/') 无响应" } else { "" })
}
if (On "time") { AddField "时间同步" ([bool]$script:TimeOk) "NTP 不可达" }
if (On "security") {
  AddField "安全基线" ([bool]$script:SecurityOk -and $script:SecurityNotes.Count -eq 0) "配置不可读" `
    $(if ($script:SecurityOk -and $script:SecurityNotes.Count -gt 0) {
        $script:SecurityNotes -join "; " } else { "" })
}
$okN = @($fields | Where-Object { $_[1] -eq "ok" }).Count
$partN = @($fields | Where-Object { $_[1] -eq "partial" }).Count
$missing = @($fields | Where-Object { $_[1] -eq "missing" } | ForEach-Object {
  "$($_[0])($($_[2]))" })
$partials = @($fields | Where-Object { $_[1] -eq "partial" } | ForEach-Object {
  "$($_[0])($($_[2]))" })
# 风险评分只按类型加权, 黑名单命中是硬指标, 单独提示避免"低分=干净"的误读
if ($blListed) {
  Write-Host "  结论复核   黑名单 $blListed/$blValid 命中 (硬指标), 风险评分 $risk 仅按类型加权, 实际风险高于评分" -ForegroundColor Yellow
}
$compTxt = "数据完整度 $okN/$($fields.Count) 字段齐全" +
  $(if ($partials) { " · 部分 $($partials.Count) 项: " + ($partials -join "、") } else { "" }) +
  $(if ($missing) { " · 缺 " + ($missing -join "、") } else { "" }) +
  $(if (-not $partials -and -not $missing) { "  全齐" } else { "" })
Write-Host "  $compTxt"
Write-Host ("═" * 62) -ForegroundColor Cyan

if ($Json) {
  $compMissing = @($fields | Where-Object { $_[1] -ne "ok" } | ForEach-Object {
    [ordered]@{ field = $_[0]; reason = $_[2]; partial = ($_[1] -eq "partial") } })
  $j = [ordered]@{
    version = $script:NodeCheckVersion
    platform = "windows"
    selected = @($Selected)
    ip = $(if ($ip) { MaskIp $ip } else { $null })
    ip_type = $ipType
    risk = $risk
    country = $countryTxt; city = $cityTxt; asn = $asnTxt; org = $orgTxt
    ipv6 = $(if ($script:Ipv6Full) { MaskIpv6 $script:Ipv6Full } else { $null })
    unlock_ok = [int]$script:UnlockOkN
    ping_hits = [int]$script:PingHits
    route_done = [int]$script:RouteHops
    speed_ok = [bool]$script:SpeedOk
    speed_mbps = $script:SpeedBest
    bl_listed = $blListed
    ip_query_status = $(if (-not $script:PublicIpAllowed) { "not_consented" } elseif ($ipQueryOk) { "success" } else { "failed" })
    ip_query_skipped = (-not $script:PublicIpAllowed)
    ip_query_reason = $(if (-not $script:PublicIpAllowed) { "未授权，未发起第三方查询" } elseif ($ipQueryOk) { "查询成功" } else { "已授权但多源查询均无有效响应" })
    ip_query_hint = $(if (-not $script:PublicIpAllowed) { "未授权；未联系公网 IP 查询服务" } elseif (-not $ipQueryOk) { "查询失败，不要将其当作有效结果；检查网络或服务后再重试" } else { "查询成功" })
    warnings = @($script:NcWarnings)
    errors = @($(if ($script:PublicIpAllowed -and -not $ipQueryOk) { "公网 IP/归属查询失败：多源回退均无有效响应" }))
    completeness = [ordered]@{ ok = $okN; partial = $partN; total = $fields.Count; missing = $compMissing }
    pings = $null; speeds = $null; routes = @(); ports = @(); risk_factors = @()
  }
  $j | ConvertTo-Json -Depth 8 -Compress
  if ($FailOnRisk -ge 0 -and $null -ne $risk -and $risk -ge $FailOnRisk) { exit 3 }
  exit 0
}


# share: local text file only, never uploads; report capture starts only after explicit selection.
# Report text is the captured console output, so every selected module
# is included; masked share force-masks the egress IP even with -Full.
$shareText = $null
if ($script:TranscriptPath) {
  try { Stop-Transcript | Out-Null } catch {}
  try {
    # 过滤 Start-Transcript 额外记下的错误流行 (PS>TerminatingError(...)), 否则分享文件里会带一堆原始报错
    $rawLines = @(Get-Content $script:TranscriptPath -ErrorAction Stop |
      Where-Object { $_ -notmatch '^PS>' -and $_ -notmatch 'TerminatingError' })
    $startIdx = -1; $endIdx = -1
    for ($i = 0; $i -lt $rawLines.Count; $i++) {
      if ($rawLines[$i] -match '═') {
        if ($startIdx -lt 0) { $startIdx = $i }
        $endIdx = $i
      }
    }
    if ($startIdx -ge 0 -and $endIdx -gt $startIdx) {
      $shareText = ($rawLines[$startIdx..$endIdx] -join "`r`n")
    }
  } catch {}
  Remove-Item $script:TranscriptPath -ErrorAction SilentlyContinue
}
if ($Share -eq "masked" -or $Share -eq "full") {
  $out = Join-Path (Get-Location) "nodecheck-report-$Share.txt"
  if ($shareText) {
    $text = $shareText
    if ($Share -eq "masked") {
      if ($ip) { $text = $text.Replace($ip, (MaskIp $ip -Force)) }
      if ($script:Ipv6Full) { $text = $text.Replace($script:Ipv6Full, (MaskIpv6 $script:Ipv6Full -Force)) }
    } else {
      if ($ip) { $text = $text.Replace((MaskIp $ip -Force), $ip) }
      if ($script:Ipv6Full) { $text = $text.Replace((MaskIpv6 $script:Ipv6Full -Force), $script:Ipv6Full) }
    }
    Set-Content $out $text -Encoding UTF8
  } else {
    # transcript unavailable (some hosts): summary fallback
    $shownIp = if ($Share -eq "full") { $ip } else { MaskIp $ip -Force }
    @("NodeCheck 节点体检 v0.1.0 (本地运行)", "运行环境  $script:PsLabel · 启动档 $script:LauncherTier",
      "结论  $ipType · 风险($(if ($null -eq $risk) {'-'} else {$risk})) · $countryTxt $cityTxt",
      $(if (-not $script:PublicIpAllowed) { "公网 IP 未查询 (未授权)" } elseif (-not $ipQueryOk) { "IP 查询失败: 网络/源不可达 (已试 $script:IpSourcesTried 源)" }),
      "出口 IP  $(if ($shownIp) {$shownIp} else {'-'})", "ASN  $asnTxt", "组织  $orgTxt",
      $compTxt) | Where-Object { $_ } |
      Set-Content $out -Encoding UTF8
  }
  Write-Host "已生成$(if ($Share -eq 'masked') {'打码'} else {'不打码'})版报告: $out (仅本地文件, 未上传)"
}

if ($FailOnRisk -ge 0 -and $null -ne $risk -and $risk -ge $FailOnRisk) { exit 3 }
