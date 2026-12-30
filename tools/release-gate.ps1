<#
.SYNOPSIS
    红果TV 发版闸门（release-gate.ps1）—— 一条命令判生死。
.DESCRIPTION
    只做编排，不复制任何检查逻辑：按固定顺序调用四个既有脚本，逐个捕获
    退出码 + 输出，汇总各自的 PASS/FAIL/WARN/SKIP，最后给一张表和一个总判定。
    任一阶段出现 FAIL => 整体 FAIL => exit 1。

    阶段：
      S1 结构32   verify_apk32.ps1   32 位 12 项结构自检（dex/747 残留/metasec 资产/abi）
      S2 23项32   verify-apk.ps1     32 位 APK 23 项（注入 dex/so、关键字符串、签名基线、debug 证书）
      S3 23项64   verify-apk.ps1     64 位 APK 23 项（同一个脚本，换 -ExpectedAbi 64）
      S4 发版     verify-release.ps1 update.json ↔ 双包 sha256 ↔ 包内版本号 ↔ 源码版本号
      S5 设备     acceptance-32.ps1  -NoDevice 时 SKIP；否则 DryRun 自检（不连设备）
      S6 源码     （本脚本内）build.gradle.kts 的 versionCode/versionName 与 RC1、update.json 是否一致

    只读：不改任何现有脚本、不改源码、不写 update.json、不 push、不装/卸 APK。
    运行期只往 %TEMP%\hg-release-gate\ 写临时 JSON（每次覆盖，可重复跑）。

    缺参数 / 缺文件 => 该阶段 SKIP（不算 FAIL，但会记账，且全部 SKIP 时判 FAIL，
    因为"什么都没查"不能算绿）。

.PARAMETER Apk32
    32 位 RC / 待发版 APK。默认当前 RC1 路径。
.PARAMETER Apk64
    64 位在线包 APK。默认当前线上 2.1.6.4 arm64 路径。
.PARAMETER UpdateJson
    update.json。默认当前 public 目录里的清单；同时决定 verify-release 的 -LocalDir
    （取其所在目录）。
.PARAMETER ExpectVc
    本次要发的 versionCode（如 221）。给了就同时传给 verify_apk32 / verify-apk /
    verify-release 做严格比对；不给（0）则各脚本按"只要求合法"处理。
.PARAMETER Json
    把机器可读结果以 JSON 写到 stdout（人看的表和明细转到 host，不进管道）。
.PARAMETER NoDevice
    跳过设备验收（S5 = SKIP）。设备被别的 agent 占用时用这个。

.EXAMPLE
    .\release-gate.ps1 -ExpectVc 221 -NoDevice

.EXAMPLE
    .\release-gate.ps1 -Apk32 D:\hongguo\_dist\hongguo-2.1.7.0-32bit-RC1.apk `
                       -Apk64 D:\hongguo\hongguoTV-release\public\hongguo-2.1.6.4-arm64.apk `
                       -UpdateJson D:\hongguo\hongguoTV-release\public\update.json `
                       -ExpectVc 221 -NoDevice

.NOTES
    退出码：0 = 无 FAIL（可能含 WARN/SKIP）；1 = 有 FAIL（禁止发版）。
    工具脚本查找顺序：本脚本同目录 → <仓库父目录>\tools → D:\hongguo\tools。
#>
#requires -Version 5.1
[CmdletBinding()]
param(
    [string]$Apk32 = 'D:\hongguo\_dist\hongguo-2.1.7.0-32bit-RC1.apk',
    [string]$Apk64 = 'D:\hongguo\hongguoTV-release\public\hongguo-2.1.6.4-arm64.apk',
    [string]$UpdateJson = 'D:\hongguo\hongguoTV-release\public\update.json',
    [int]$ExpectVc = 0,
    [switch]$Json,
    [switch]$NoDevice
)

$ErrorActionPreference = 'Continue'
$ProgressPreference = 'SilentlyContinue'
try { [Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false) } catch { }

$script:ToolName    = 'release-gate.ps1'
$script:ToolVersion = '1.0.0'
$script:StartTime   = Get-Date

function Say {
    param([string]$Text = '')
    if ($Json) { Write-Host $Text } else { Write-Output $Text }
}

# ---------------------------------------------------------------- 路径解析
$script:RepoRoot  = Split-Path -Parent $PSScriptRoot                  # D:\hongguo\HougTime
$script:WorkRoot  = Split-Path -Parent $script:RepoRoot               # D:\hongguo
$script:ToolRoots = @($PSScriptRoot, (Join-Path $script:WorkRoot 'tools'), 'D:\hongguo\tools')
$script:GradleKts = Join-Path (Join-Path $script:RepoRoot 'app') 'build.gradle.kts'
$script:RunDir    = Join-Path $env:TEMP 'hg-release-gate'
if (-not (Test-Path -LiteralPath $script:RunDir)) {
    [void](New-Item -ItemType Directory -Path $script:RunDir -Force)
}

function Resolve-Tool {
    param([string]$Name)
    foreach ($r in $script:ToolRoots) {
        if (-not $r) { continue }
        $p = Join-Path $r $Name
        if (Test-Path -LiteralPath $p -PathType Leaf) { return $p }
    }
    return ''
}

function Resolve-FilePath {
    param([string]$Path)
    if (-not $Path) { return '' }
    if (Test-Path -LiteralPath $Path -PathType Leaf) { return (Resolve-Path -LiteralPath $Path).Path }
    return ''
}

# ---------------------------------------------------------------- 子进程调用
function Invoke-Child {
    param([string]$ScriptPath, [string[]]$ArgList)
    $exe = 'powershell.exe'
    $cand = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'
    if (Test-Path -LiteralPath $cand) { $exe = $cand }
    $full = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $ScriptPath) + @($ArgList)
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $text = ''
    $code = -1
    try {
        $raw  = & $exe @full 2>&1
        $code = $LASTEXITCODE
        $text = (@($raw) | ForEach-Object { if ($null -eq $_) { '' } else { $_.ToString() } }) -join "`n"
    }
    catch {
        $code = -3
        $text = '调用异常：' + $_.Exception.Message
    }
    $sw.Stop()
    [pscustomobject]@{
        Output   = $text
        ExitCode = $code
        Seconds  = [math]::Round($sw.Elapsed.TotalSeconds, 1)
    }
}

# ---------------------------------------------------------------- 输出解析
function Get-StageCounts {
    param([string]$Text)
    $h = @{ PASS = 0; FAIL = 0; WARN = 0; SKIP = 0; NOTE = 0 }
    foreach ($line in ($Text -split "`r?`n")) {
        if ($line -match '摘要[：:]|汇总[：:]') {
            foreach ($m in [regex]::Matches($line, '(PASS|FAIL|WARN|SKIP|NOTE)\s*[:：]?\s*(\d+)')) {
                $h[$m.Groups[1].Value] = [int]$m.Groups[2].Value
            }
        }
    }
    return $h
}

function Get-IssueList {
    param([string]$Text)
    $items = New-Object System.Collections.ArrayList
    $seen  = @{}
    $mode  = ''
    foreach ($raw in ($Text -split "`r?`n")) {
        $line = $raw.TrimEnd()
        if ([string]::IsNullOrWhiteSpace($line)) { continue }

        if ($line -match '失败项[：:]') { $mode = 'FAIL'; continue }
        if ($line -match '跳过项')      { $mode = 'SKIP'; continue }
        if ($line -match '基线/交叉校验提示') { $mode = 'WARN'; continue }

        $kind = ''; $id = ''; $msg = ''

        if ($line -match '^\s*\[(FAIL|WARN|NOTE|PASS)\]\s+(\S+)\s+(.+)$') {
            $kind = $Matches[1]; $id = $Matches[2]; $msg = $Matches[3].Trim()
            $mode = ''
        }
        elseif ($line -match '^\s*\[\s*([0-9A-Za-z]{1,3})\s*\]\s*(.+?)\s*(?:——|--)\s*(.+)$') {
            $id   = $Matches[1].Trim()
            $msg  = ($Matches[2].Trim() + ' — ' + $Matches[3].Trim())
            $kind = if ($mode) { $mode } else { 'FAIL' }
        }
        elseif ($mode -eq 'WARN' -and $line -match '^\s*-\s+(.+)$') {
            $kind = 'WARN'; $msg = $Matches[1].Trim()
        }
        elseif ($line -match '结果[：:]\s*(PASS|FAIL)') {
            $kind = $Matches[1]; $id = 'ACCEPT'; $msg = $line.Trim()
        }

        if (-not $kind -or $kind -eq 'PASS' -or $kind -eq 'NOTE') { continue }
        $key = $kind + '|' + $id + '|' + $msg
        if ($seen.ContainsKey($key)) { continue }
        $seen[$key] = 1
        [void]$items.Add([pscustomobject]@{ Kind = $kind; Id = $id; Text = $msg })
    }
    return @($items)
}

# ---------------------------------------------------------------- 阶段登记
$script:Stages = New-Object System.Collections.ArrayList

function Add-ExecutedStage {
    param(
        [string]$No, [string]$Name, [string]$Tool, [string]$ScriptPath,
        [string[]]$ArgList, $Child
    )
    $counts = Get-StageCounts $Child.Output
    $issues = Get-IssueList $Child.Output

    $parsed = (($counts.PASS + $counts.FAIL + $counts.WARN + $counts.SKIP) -gt 0)
    $failN  = [int]$counts.FAIL
    $warnN  = [int]$counts.WARN
    if (-not $parsed) { $failN = if ($Child.ExitCode -eq 0) { 0 } else { 1 } }
    if ($warnN -eq 0) {
        $warnN = @($issues | Where-Object { $_.Kind -eq 'WARN' }).Count
    }
    if ($failN -eq 0 -and $Child.ExitCode -ne 0) {
        $note = ('退出码 {0} 但未解析到 FAIL（多为脚本把 WARN/SKIP 计入阻塞，见该阶段明细）' -f $Child.ExitCode)
        $issues = @($issues) + @([pscustomobject]@{ Kind = 'WARN'; Id = ''; Text = $note })
        if ($warnN -eq 0) { $warnN = 1 }
    }
    if (-not $parsed -and $Child.ExitCode -ne 0) {
        $issues = @($issues) + @([pscustomobject]@{ Kind = 'FAIL'; Id = 'OUT'; Text = ('无法解析汇总行且退出码 {0}' -f $Child.ExitCode) })
        $failN = 1
    }

    $verdict = if ($failN -gt 0) { 'FAIL' } elseif ($warnN -gt 0) { 'WARN' } else { 'PASS' }

    $st = [pscustomobject]@{
        No       = $No
        Name     = $Name
        Tool     = $Tool
        Path     = $ScriptPath
        ArgLine  = ($ArgList -join ' ')
        Pass     = [int]$counts.PASS
        Fail     = $failN
        Warn     = $warnN
        Skip     = [int]$counts.SKIP
        ExitCode = $Child.ExitCode
        Verdict  = $verdict
        Seconds  = $Child.Seconds
        Issues   = @($issues)
        Note     = ''
        Output   = $Child.Output
    }
    [void]$script:Stages.Add($st)
    return $st
}

function Add-SkippedStage {
    param([string]$No, [string]$Name, [string]$Tool, [string]$ScriptPath, [string]$Reason)
    $st = [pscustomobject]@{
        No       = $No
        Name     = $Name
        Tool     = $Tool
        Path     = $ScriptPath
        ArgLine  = ''
        Pass     = 0
        Fail     = 0
        Warn     = 0
        Skip     = 1
        ExitCode = '-'
        Verdict  = 'SKIP'
        Seconds  = 0
        Issues   = @()
        Note     = $Reason
        Output   = ''
    }
    [void]$script:Stages.Add($st)
    return $st
}

# ---------------------------------------------------------------- 输入检查
$apk32 = Resolve-FilePath $Apk32
$apk64 = Resolve-FilePath $Apk64
$mf    = Resolve-FilePath $UpdateJson
$tool32  = Resolve-Tool 'verify_apk32.ps1'
$tool23  = Resolve-Tool 'verify-apk.ps1'
$toolRel = Resolve-Tool 'verify-release.ps1'
$toolAcc = Resolve-Tool 'acceptance-32.ps1'

Say '================================================================'
Say ('{0} {1}  —  红果TV 发版闸门' -f $script:ToolName, $script:ToolVersion)
Say '================================================================'
Say ('时间     : {0}' -f $script:StartTime.ToString('yyyy-MM-dd HH:mm:ss'))
Say ('Apk32    : {0}' -f $(if ($apk32) { ('{0} ({1:N0} B)' -f $apk32, (Get-Item -LiteralPath $apk32).Length) } else { '未提供 / 不存在：' + $Apk32 }))
Say ('Apk64    : {0}' -f $(if ($apk64) { ('{0} ({1:N0} B)' -f $apk64, (Get-Item -LiteralPath $apk64).Length) } else { '未提供 / 不存在：' + $Apk64 }))
Say ('清单     : {0}' -f $(if ($mf) { $mf } else { '未提供 / 不存在：' + $UpdateJson }))
Say ('期望VC   : {0}' -f $(if ($ExpectVc -gt 0) { $ExpectVc } else { '（未指定，各脚本只校验合法）' }))
Say ('设备     : {0}' -f $(if ($NoDevice) { '跳过（-NoDevice）' } else { 'DryRun 自检（不连设备）' }))
Say ('工具目录 : {0}' -f (($script:ToolRoots | Where-Object { $_ -and (Test-Path -LiteralPath $_) }) -join ' | '))
Say ''

# ---------------------------------------------------------------- S1..S5
$json32 = Join-Path $script:RunDir '32-structure.json'

# S1 32 位结构自检
$s1Args = @('-Apk', $apk32, '-OutJson', $json32)
if ($mf) { $s1Args += @('-Manifest', $mf) }
if ($ExpectVc -gt 0) { $s1Args += @('-ExpectVersionCode', "$ExpectVc") }
if (-not $apk32) {
    Add-SkippedStage 'S1' '32 位结构自检' 'verify_apk32.ps1' $tool32 ('APK 缺失：' + $Apk32) | Out-Null
} elseif (-not $tool32) {
    Add-SkippedStage 'S1' '32 位结构自检' 'verify_apk32.ps1' '' '未找到 verify_apk32.ps1' | Out-Null
} else {
    Add-ExecutedStage 'S1' '32 位结构自检' 'verify_apk32.ps1' $tool32 $s1Args (Invoke-Child $tool32 $s1Args) | Out-Null
}

# S2 32 位 23 项
$s2Args = @('-Apk', $apk32, '-ExpectedAbi', '32')
if ($ExpectVc -gt 0) { $s2Args += @('-ExpectedVc', "$ExpectVc") }
if (-not $apk32) {
    Add-SkippedStage 'S2' '32 位 23 项' 'verify-apk.ps1' $tool23 ('APK 缺失：' + $Apk32) | Out-Null
} elseif (-not $tool23) {
    Add-SkippedStage 'S2' '32 位 23 项' 'verify-apk.ps1' '' '未找到 verify-apk.ps1' | Out-Null
} else {
    Add-ExecutedStage 'S2' '32 位 23 项' 'verify-apk.ps1' $tool23 $s2Args (Invoke-Child $tool23 $s2Args) | Out-Null
}

# 先读清单，S3 的期望 VC 以清单为准（线上 64 位包应与清单自洽）
$manifestObj = $null
if ($mf) {
    try {
        $manifestObj = (Get-Content -LiteralPath $mf -Raw -Encoding UTF8) | ConvertFrom-Json
    } catch { $manifestObj = $null }
}

# S3 64 位 23 项
$s3Args = @('-Apk', $apk64, '-ExpectedAbi', '64')
$mfVc = 0
if ($manifestObj) { [void][int]::TryParse([string]$manifestObj.versionCode, [ref]$mfVc) }
if ($mfVc -gt 0) { $s3Args += @('-ExpectedVc', "$mfVc") }
if (-not $apk64) {
    Add-SkippedStage 'S3' '64 位 23 项' 'verify-apk.ps1' $tool23 ('APK 缺失：' + $Apk64) | Out-Null
} elseif (-not $tool23) {
    Add-SkippedStage 'S3' '64 位 23 项' 'verify-apk.ps1' '' '未找到 verify-apk.ps1' | Out-Null
} else {
    Add-ExecutedStage 'S3' '64 位 23 项' 'verify-apk.ps1' $tool23 $s3Args (Invoke-Child $tool23 $s3Args) | Out-Null
}

# S4 发版一致性
$s4Args = @()
if ($mf) {
    $s4Args += @('-Manifest', $mf, '-LocalDir', (Split-Path -Parent $mf), '-Strict')
    if ($ExpectVc -gt 0) { $s4Args += @('-ExpectVersionCode', "$ExpectVc") }
}
if (-not $mf) {
    Add-SkippedStage 'S4' '发版一致性' 'verify-release.ps1' $toolRel ('清单缺失：' + $UpdateJson) | Out-Null
} elseif (-not $toolRel) {
    Add-SkippedStage 'S4' '发版一致性' 'verify-release.ps1' '' '未找到 verify-release.ps1' | Out-Null
} else {
    Add-ExecutedStage 'S4' '发版一致性' 'verify-release.ps1' $toolRel $s4Args (Invoke-Child $toolRel $s4Args) | Out-Null
}

# S5 设备验收
if ($NoDevice) {
    Add-SkippedStage 'S5' '设备验收' 'acceptance-32.ps1' $toolAcc '-NoDevice（设备被占用，未连设备）' | Out-Null
} elseif (-not $apk32) {
    Add-SkippedStage 'S5' '设备验收' 'acceptance-32.ps1' $toolAcc ('APK 缺失：' + $Apk32) | Out-Null
} elseif (-not $toolAcc) {
    Add-SkippedStage 'S5' '设备验收' 'acceptance-32.ps1' '' '未找到 acceptance-32.ps1' | Out-Null
} else {
    $accOut = Join-Path $script:RunDir 'accept'
    $s5Args = @('-Serial', 'PORTS', '-Apk', $apk32, '-DryRun', '-OutDir', $accOut)
    $s5 = Add-ExecutedStage 'S5' '设备验收(DryRun)' 'acceptance-32.ps1' $toolAcc $s5Args (Invoke-Child $toolAcc $s5Args)
    $s5.Note = 'DryRun 自检，未连设备；真机验收请单独跑 acceptance-32.ps1 -Serial <sn> -Apk <apk>'
}

# ---------------------------------------------------------------- 事实核对
$facts = [ordered]@{
    GradleVc = $null; GradleVn = ''
    Rc1Vc = $null; Rc1Vn = ''; Rc1Pkg = ''; Rc1Sha = ''
    MfVc = $null; MfVn = ''; MfApk = ''; MfApk64 = ''
    Dex = @(); So = @()
    CertSha = ''; CertDn = ''
    SrcDex4 = $null; SrcMetasec = $null
}

if (Test-Path -LiteralPath $script:GradleKts) {
    $gt = Get-Content -LiteralPath $script:GradleKts -Raw -Encoding UTF8
    if ($gt -match 'versionCode\s*=\s*(\d+)')      { $facts.GradleVc = [int]$Matches[1] }
    if ($gt -match 'versionName\s*=\s*"([^"]+)"')  { $facts.GradleVn = $Matches[1] }
}
if ($manifestObj) {
    $facts.MfVc    = $manifestObj.versionCode
    $facts.MfVn    = [string]$manifestObj.versionName
    $facts.MfApk   = [string]$manifestObj.apk
    $facts.MfApk64 = [string]$manifestObj.apk64
}
if (Test-Path -LiteralPath $json32) {
    try {
        $js = (Get-Content -LiteralPath $json32 -Raw -Encoding UTF8) | ConvertFrom-Json
        $facts.Rc1Sha = [string]$js.sha256
        $c4 = @($js.checks | Where-Object { [string]$_.id -eq '4' })[0]
        if ($c4) {
            $joined = (@($c4.lines) -join "`n")
            if ($joined -match 'versionCode\s*:\s*(\d+)')     { $facts.Rc1Vc = [int]$Matches[1] }
            if ($joined -match 'versionName\s*:\s*([\d.]+)')  { $facts.Rc1Vn = $Matches[1] }
            if ($joined -match 'package\s*:\s*([\w.]+)')      { $facts.Rc1Pkg = $Matches[1] }
        }
    } catch { }
}
if ($apk32) {
    try {
        Add-Type -AssemblyName System.IO.Compression.FileSystem -ErrorAction Stop
        $zip = [System.IO.Compression.ZipFile]::OpenRead($apk32)
        try { $entryNames = @($zip.Entries | ForEach-Object { $_.FullName }) } finally { $zip.Dispose() }
        $facts.Dex = @($entryNames | Where-Object { $_ -match '^classes(\d*)\.dex$' } | Sort-Object)
        $facts.So  = @($entryNames | Where-Object { $_ -match '^lib/.+\.so$' } | Sort-Object)
        $facts.SrcDex4    = ($facts.Dex -contains 'classes4.dex')
        $facts.SrcMetasec = (@($facts.So | Where-Object { $_ -eq 'lib/armeabi-v7a/libmetasec_ml.so' }).Count -gt 0)
    } catch { }
}
$s2Out = ''
if ($script:Stages.Count -ge 2) { $s2Out = $script:Stages[1].Output }
if ($s2Out -match '(?m)^\s*DN\s*:\s*(.+)$')      { $facts.CertDn  = $Matches[1].Trim() }
if ($s2Out -match '(?m)^\s*SHA-256\s*:\s*([0-9a-fA-F]{64})') { $facts.CertSha = $Matches[1].ToLower() }

# ---------------------------------------------------------------- S6 源码/清单一致性
$s6Issues = New-Object System.Collections.ArrayList
$s6Pass   = 0
$s6Skip   = 0

if ($null -eq $facts.GradleVc -or $null -eq $facts.Rc1Vc) {
    $s6Skip++
    [void]$s6Issues.Add([pscustomobject]@{ Kind = 'WARN'; Id = 'SRC'; Text = '取不到 build.gradle.kts 或 RC1 的 versionCode，未做源码比对' })
} elseif ($facts.GradleVc -eq $facts.Rc1Vc -and $facts.GradleVn -eq $facts.Rc1Vn) {
    $s6Pass++
} else {
    [void]$s6Issues.Add([pscustomobject]@{
        Kind = 'FAIL'; Id = 'SRC'
        Text = ('源码 build.gradle.kts 是 {0}/{1}，RC1 是 {2}/{3} —— 源码版本号未随包提升' -f $facts.GradleVc, $facts.GradleVn, $facts.Rc1Vc, $facts.Rc1Vn)
    })
}

if ($manifestObj -and $null -ne $facts.Rc1Vc) {
    $mm = 0
    [void][int]::TryParse([string]$facts.MfVc, [ref]$mm)
    if ($mm -eq $facts.Rc1Vc -and [string]$facts.MfVn -eq $facts.Rc1Vn) { $s6Pass++ }
    else {
        [void]$s6Issues.Add([pscustomobject]@{
            Kind = 'FAIL'; Id = 'MF'
            Text = ('update.json 仍是 {0}/{1}（apk={2} / apk64={3}），未指向 RC1 {4}/{5}' -f $facts.MfVc, $facts.MfVn, $facts.MfApk, $facts.MfApk64, $facts.Rc1Vc, $facts.Rc1Vn)
        })
    }
} else {
    $s6Skip++
}

$s6Fail   = @($s6Issues | Where-Object { $_.Kind -eq 'FAIL' }).Count
$s6Warn   = @($s6Issues | Where-Object { $_.Kind -eq 'WARN' }).Count
$s6Script = $script:GradleKts
[void]$script:Stages.Add([pscustomobject]@{
    No       = 'S6'
    Name     = '源码/清单版本一致性'
    Tool     = '(内置)'
    Path     = $s6Script
    ArgLine  = ('build.gradle.kts versionCode vs RC1 vs update.json')
    Pass     = $s6Pass
    Fail     = $s6Fail
    Warn     = $s6Warn
    Skip     = $s6Skip
    ExitCode = '-'
    Verdict  = $(if ($s6Fail -gt 0) { 'FAIL' } elseif ($s6Warn -gt 0) { 'WARN' } elseif ($s6Pass -gt 0) { 'PASS' } else { 'SKIP' })
    Seconds  = 0
    Issues   = @($s6Issues)
    Note     = ''
    Output   = ''
})

# ---------------------------------------------------------------- 打印
Say '----------------------------------------------------------------'
Say '执行命令'
Say '----------------------------------------------------------------'
foreach ($s in $script:Stages) {
    if ($s.ArgLine) { Say ('  {0}  {1} {2}' -f $s.No, $s.Tool, $s.ArgLine) }
    else            { Say ('  {0}  {1}  （SKIP：{2}）' -f $s.No, $s.Tool, $s.Note) }
}
Say ''

Say '----------------------------------------------------------------'
Say '汇总表'
Say '----------------------------------------------------------------'
$table = @($script:Stages | Select-Object `
    @{ L = '#'; E = { $_.No } },
    @{ L = '阶段'; E = { $_.Name } },
    @{ L = '脚本'; E = { $_.Tool } },
    @{ L = 'PASS'; E = { $_.Pass } },
    @{ L = 'FAIL'; E = { $_.Fail } },
    @{ L = 'WARN'; E = { $_.Warn } },
    @{ L = 'SKIP'; E = { $_.Skip } },
    @{ L = '退出码'; E = { $_.ExitCode } },
    @{ L = '判定'; E = { $_.Verdict } },
    @{ L = '耗时(s)'; E = { $_.Seconds } })
Say (($table | Format-Table -AutoSize | Out-String -Width 200).TrimEnd())

Say ''
Say '----------------------------------------------------------------'
Say '关键事实'
Say '----------------------------------------------------------------'
Say ('  源码 app/build.gradle.kts : versionCode={0}  versionName={1}' -f $(if ($null -ne $facts.GradleVc) { $facts.GradleVc } else { '?' }), $(if ($facts.GradleVn) { $facts.GradleVn } else { '?' }))
Say ('  RC1 APK                  : versionCode={0}  versionName={1}  package={2}' -f $(if ($null -ne $facts.Rc1Vc) { $facts.Rc1Vc } else { '?' }), $(if ($facts.Rc1Vn) { $facts.Rc1Vn } else { '?' }), $(if ($facts.Rc1Pkg) { $facts.Rc1Pkg } else { '?' }))
Say ('  RC1 sha256               : {0}' -f $(if ($facts.Rc1Sha) { $facts.Rc1Sha } else { '?' }))
Say ('  RC1 dex                  : {0}' -f $(if (@($facts.Dex).Count -gt 0) { ($facts.Dex -join ', ') } else { '?' }))
Say ('  含 classes4.dex          : {0}' -f $(if ($null -eq $facts.SrcDex4) { '?' } elseif ($facts.SrcDex4) { 'YES' } else { 'NO' }))
Say ('  含 libmetasec_ml.so(v7a) : {0}' -f $(if ($null -eq $facts.SrcMetasec) { '?' } elseif ($facts.SrcMetasec) { 'YES' } else { 'NO' }))
Say ('  RC1 签名证书             : {0}' -f $(if ($facts.CertSha) { ('sha256={0}  DN={1}' -f $facts.CertSha, $(if ($facts.CertDn) { $facts.CertDn } else { '?' })) } else { '（未取到，见 S2 E1/E2）' }))
Say ('  update.json              : versionCode={0}  versionName={1}  apk={2}  apk64={3}' -f $facts.MfVc, $facts.MfVn, $facts.MfApk, $facts.MfApk64)
Say ''

$allFails = New-Object System.Collections.ArrayList
$allWarns = New-Object System.Collections.ArrayList
foreach ($s in $script:Stages) {
    foreach ($i in @($s.Issues)) {
        if ($i.Kind -eq 'FAIL') { [void]$allFails.Add([pscustomobject]@{ Stage = $s.No; Id = $i.Id; Text = $i.Text }) }
        elseif ($i.Kind -eq 'WARN') { [void]$allWarns.Add([pscustomobject]@{ Stage = $s.No; Id = $i.Id; Text = $i.Text }) }
    }
}

$totalFail = 0
$totalWarn = 0
foreach ($s in $script:Stages) { $totalFail += [int]$s.Fail; $totalWarn += [int]$s.Warn }
$executed = @($script:Stages | Where-Object { $_.Verdict -ne 'SKIP' }).Count

Say '----------------------------------------------------------------'
Say ('FAIL 明细（{0} 条）' -f $totalFail)
Say '----------------------------------------------------------------'
if ($totalFail -eq 0) { Say '  （无）' }
else {
    foreach ($f in $allFails) { Say ('  [{0}] {1}{2}' -f $f.Stage, $(if ($f.Id) { '[' + $f.Id + '] ' } else { '' }), $f.Text) }
}
Say ''
Say '----------------------------------------------------------------'
Say ('WARN 明细（{0} 条）' -f $totalWarn)
Say '----------------------------------------------------------------'
if ($allWarns.Count -eq 0) { Say '  （无）' }
else {
    foreach ($w in $allWarns) { Say ('  [{0}] {1}{2}' -f $w.Stage, $(if ($w.Id) { '[' + $w.Id + '] ' } else { '' }), $w.Text) }
}

$verdict = 'PASS'
$exitCode = 0
if ($totalFail -gt 0) { $verdict = 'FAIL'; $exitCode = 1 }
elseif ($executed -eq 0) {
    $verdict = 'FAIL'
    $exitCode = 1
    $allWarns.Insert(0, [pscustomobject]@{ Stage = '-'; Id = ''; Text = '所有阶段都 SKIP：没有任何有效证据，不能判绿' })
}

$secondsTotal = [math]::Round(((Get-Date) - $script:StartTime).TotalSeconds, 1)
Say ''
Say '================================================================'
if ($exitCode -eq 0) {
    Say ('总判定：{0}（0 FAIL / {1} WARN / {2} 阶段未覆盖）→ exit 0' -f $verdict, $totalWarn, @($script:Stages | Where-Object { $_.Verdict -eq 'SKIP' }).Count)
} else {
    Say ('总判定：{0}（{1} FAIL）→ exit {2}' -f $verdict, $totalFail, $exitCode)
}
Say ('耗时：{0:N1}s' -f $secondsTotal)
Say '================================================================'
Say 'QQ群：120018071 ｜ QQ：563105696'

if ($Json) {
    $payload = [pscustomobject]@{
        tool       = $script:ToolName
        version    = $script:ToolVersion
        time       = $script:StartTime.ToString('yyyy-MM-dd HH:mm:ss')
        apk32      = $apk32
        apk64      = $apk64
        updateJson = $mf
        expectVc   = $ExpectVc
        noDevice   = [bool]$NoDevice
        stages     = @($script:Stages | ForEach-Object {
            [pscustomobject]@{
                no = $_.No; name = $_.Name; tool = $_.Tool; args = $_.ArgLine
                pass = $_.Pass; fail = $_.Fail; warn = $_.Warn; skip = $_.Skip
                exitCode = $_.ExitCode; verdict = $_.Verdict; seconds = $_.Seconds; note = $_.Note
                issues = @($_.Issues | ForEach-Object { [pscustomobject]@{ kind = $_.Kind; id = $_.Id; text = $_.Text } })
            }
        })
        facts      = [pscustomobject]@{
            gradleVersionCode = $facts.GradleVc
            gradleVersionName = $facts.GradleVn
            rc1VersionCode    = $facts.Rc1Vc
            rc1VersionName    = $facts.Rc1Vn
            rc1Package        = $facts.Rc1Pkg
            rc1Sha256         = $facts.Rc1Sha
            rc1Dex            = @($facts.Dex)
            rc1HasClasses4Dex = $facts.SrcDex4
            rc1HasMetasecSo   = $facts.SrcMetasec
            certSha256        = $facts.CertSha
            certDn            = $facts.CertDn
            manifestVersionCode = $facts.MfVc
            manifestVersionName = $facts.MfVn
            manifestApk       = $facts.MfApk
            manifestApk64     = $facts.MfApk64
        }
        fails      = @($allFails | ForEach-Object { [pscustomobject]@{ stage = $_.Stage; id = $_.Id; text = $_.Text } })
        warns      = @($allWarns | ForEach-Object { [pscustomobject]@{ stage = $_.Stage; id = $_.Id; text = $_.Text } })
        failCount  = $totalFail
        warnCount  = $totalWarn
        verdict    = $verdict
        exitCode   = $exitCode
    }
    $payload | ConvertTo-Json -Depth 8 | Write-Output
}

exit $exitCode
