# Lockphone v20 装机脚本（PowerShell，供家长在自己电脑上运行）
#
# 用法（在 APK 所在目录打开 PowerShell）：
#   powershell -ExecutionPolicy Bypass -File .\install-v20.ps1 -Apk .\lockphone-v20-2026-08-17.apk
#
# 前提：家长已在手机上点过「家长模式 → 临时退出锁定」。
# 脚本会先校验这一点，没解锁会直接停下而不是把 pm install 卡死。

param(
    [string]$Apk = ".\lockphone-v20-2026-08-17.apk",
    [string]$Adb = ""
)

# 不能用 Stop：adb 会把 "daemon not running; starting now" 写到 stderr，
# 配合 2>&1 会被 PowerShell 当成终止错误抛出来（NativeCommandError）。
# 本脚本的错误处理靠下面显式的 Fail() 和 $LASTEXITCODE 检查。
$ErrorActionPreference = "Continue"

function Fail($msg) {
    Write-Host ""
    Write-Host "✗ $msg" -ForegroundColor Red
    exit 1
}

function Step($msg) {
    Write-Host ""
    Write-Host "==> $msg" -ForegroundColor Cyan
}

# ---------- 0. 找 adb ----------
Step "查找 adb"
if ($Adb -eq "") {
    $candidates = @(
        "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
        "$env:USERPROFILE\AppData\Local\Android\Sdk\platform-tools\adb.exe",
        "$env:ProgramFiles\Android\platform-tools\adb.exe",
        "${env:ProgramFiles(x86)}\Android\platform-tools\adb.exe",
        ".\platform-tools\adb.exe"
    )
    $Adb = $candidates | Where-Object { Test-Path $_ } | Select-Object -First 1
    if (-not $Adb) {
        $inPath = Get-Command adb.exe -ErrorAction SilentlyContinue
        if ($inPath) { $Adb = $inPath.Source }
    }
}
if (-not $Adb -or -not (Test-Path $Adb)) {
    Fail @"
找不到 adb.exe。请先装 platform-tools：
  https://dl.google.com/android/repository/platform-tools-latest-windows.zip
解压后把整个 platform-tools 文件夹放到本脚本旁边，再重跑。
或者手动指定：.\install-v20.ps1 -Adb "D:\path\to\adb.exe"
"@
}
Write-Host "adb: $Adb"

if (-not (Test-Path $Apk)) { Fail "找不到 APK：$Apk" }
$apkFull = (Resolve-Path $Apk).Path
Write-Host "APK: $apkFull"

# ---------- 1. 设备连接 ----------
Step "检查设备连接"
& $Adb start-server 2>&1 | Out-Null   # 先预热 daemon，免得启动噪音混进 devices 输出
$devices = & $Adb devices -l 2>&1 | Out-String
Write-Host $devices
if ($devices -match "unauthorized") {
    Fail "手机显示未授权：请在手机上勾选「始终允许这台计算机」再确定，然后重跑。"
}
if ($devices -notmatch "\sdevice(\s|$)") {
    Fail "没有检测到手机。检查数据线、把 USB 模式设为「传输文件」、确认已开启 USB 调试。"
}

# ---------- 2. 必须已解开 lock task ----------
Step "检查锁定是否已解开（必须 NONE）"
$lockLine = (& $Adb shell dumpsys activity activities 2>&1 |
             Select-String -Pattern "mLockTaskModeState" |
             Select-Object -First 1).ToString()
Write-Host $lockLine
if ($lockLine -notmatch "NONE") {
    Fail @"
锁定仍生效（当前不是 NONE），装不上去。
请在手机上操作：打开 APP → 家长模式 → 输入 PIN → 临时退出锁定，然后重跑本脚本。

注意：如果现在是晚上 22:30 之后，当前已装的 v18 有个 bug，临时退出会在 5 秒内被自动撤销
（v19 修的就是这条）。这种情况请等到 8:30-22:30 之间再装。
"@
}

# ---------- 3. 备份配置（二进制安全） ----------
Step "备份当前配置"
$backupDir = Join-Path $env:USERPROFILE "lockphone-backup"
New-Item -ItemType Directory -Force -Path $backupDir | Out-Null
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"

# 必须用 cmd 做重定向：PowerShell 的 > 会按文本处理外部程序的 stdout，
# 给二进制文件插入 BOM / 改写换行 → 备份文件损坏，恢复时会触发 DataStore CorruptionException
foreach ($store in @("lockphone_settings", "lockphone_audit")) {
    $out = Join-Path $backupDir "$store-$stamp.pb"
    cmd /c "`"$Adb`" exec-out run-as com.lockphone cat files/datastore/$store.preferences_pb > `"$out`"" 2>$null
    if ((Test-Path $out) -and ((Get-Item $out).Length -gt 0)) {
        Write-Host "  ✓ $out  ($((Get-Item $out).Length) 字节)"
    } else {
        Write-Host "  ! $store 备份为空（首次安装时正常）" -ForegroundColor Yellow
    }
}

# ---------- 4. 安装 ----------
Step "推送并安装（-t 必须有：这是 testOnly APK）"
& $Adb push $apkFull /data/local/tmp/lp.apk
if ($LASTEXITCODE -ne 0) { Fail "push 失败" }

Write-Host "安装中…（解开锁定后通常 1-3 秒返回；若超过 2 分钟没动静，按 Ctrl+C 后见文档 §6）"
$installOut = & $Adb shell pm install -r -t /data/local/tmp/lp.apk 2>&1 | Out-String
Write-Host $installOut
if ($installOut -notmatch "Success") {
    & $Adb shell rm -f /data/local/tmp/lp.apk 2>$null
    Fail @"
安装失败。常见原因：
  - vivo 的 USB 安装授权失效 → 改用手动安装：
      & "$Adb" push "$apkFull" /sdcard/Download/lockphone-v19.apk
    然后让家长在手机「文件管理 → 下载」里点它安装。
  - INSTALL_FAILED_TEST_ONLY → 漏了 -t 参数（本脚本已带，若报这个说明 adb 太旧，请更新 platform-tools）
"@
}

# ---------- 5. 重做授权（重装会清掉 appops） ----------
Step "重做 adb 授权"
& $Adb shell appops set com.lockphone GET_USAGE_STATS allow
& $Adb shell appops set com.lockphone SYSTEM_ALERT_WINDOW allow
& $Adb shell dumpsys deviceidle whitelist +com.lockphone
Write-Host "  ✓ 三项授权已重做"
& $Adb shell pm grant com.lockphone android.permission.WRITE_SECURE_SETTINGS
& $Adb shell settings put secure enabled_accessibility_services com.lockphone/com.lockphone.paste.PasteGuardService
& $Adb shell settings put secure accessibility_enabled 1
& $Adb shell run-as com.lockphone rm -f files/paste_probe.log 2>$null
Write-Host "  ✓ 粘贴管控无障碍已授权"

# ---------- 6. 拉起 APP，自动恢复锁定 ----------
Step "拉起 APP（会自动复位 guard_paused 并重新进入 lock task）"
& $Adb shell am start -n com.lockphone/.MainActivity | Out-Null
& $Adb shell rm -f /data/local/tmp/lp.apk 2>$null
Write-Host "  等待 20 秒让守护接管…"
Start-Sleep -Seconds 20

# ---------- 7. 验收 ----------
Step "验收"
$pass = 0; $fail = 0
function Check($name, $actual, $pattern, $hint) {
    if ($actual -match $pattern) {
        Write-Host "  ✓ $name" -ForegroundColor Green
        $script:pass++
    } else {
        Write-Host "  ✗ $name — $hint" -ForegroundColor Red
        Write-Host "     实际: $($actual -replace "`r?`n", ' | ')" -ForegroundColor DarkGray
        $script:fail++
    }
}

$lock = (& $Adb shell dumpsys activity activities 2>&1 | Select-String "mLockTaskModeState" | Select-Object -First 1) | Out-String
Check "锁定已恢复 (LOCKED)" $lock "LOCKED" "再跑一次 am start，或重启手机"

$svc = & $Adb shell dumpsys activity services com.lockphone 2>&1 | Out-String
Check "时间守护在跑" $svc "TimeGuardService" "重启手机"
Check "音量守护在跑" $svc "VolumeGuardService" "等 5 分钟让心跳拉起它，或重启手机"

$ops = & $Adb shell appops get com.lockphone 2>&1 | Out-String
Check "使用情况访问权限" $ops "GET_USAGE_STATS: allow" "重跑第 5 步"
Check "悬浮窗权限" $ops "SYSTEM_ALERT_WINDOW: allow" "重跑第 5 步"

$policy = & $Adb shell dumpsys device_policy 2>&1 | Out-String
Check "访客模式已禁 (v19 新增)" $policy "no_user_switch" "进一次家长设置页再退出，触发策略重套"
Check "输入法准入清单生效" $policy "permittedInputMethods=\[com\.qianwen\.ime\]" "见交接文档 §2.5 ⑱"

$alarm = & $Adb shell dumpsys alarm 2>&1 | Out-String
Check "心跳闹钟已排" $alarm "GuardAlarmReceiver" "重启手机"

$mic = & $Adb shell dumpsys package com.qianwen.ime 2>&1 | Out-String
Check "输入法麦克风锁死" $mic "RECORD_AUDIO: granted=false" "进一次设置页再退出"

$acc = & $Adb shell settings get secure enabled_accessibility_services 2>&1 | Out-String
Check "粘贴管控无障碍已启用" $acc "com\.lockphone/com\.lockphone\.paste\.PasteGuardService" "重跑第 5 步"

$susp = & $Adb shell dumpsys package 2>&1 | Select-String -Pattern "suspended=true|hidden=true" | Out-String
if ($susp.Trim() -eq "") {
    Write-Host "  ✓ 无挂起/隐藏残留" -ForegroundColor Green; $pass++
} else {
    Write-Host "  ✗ 有挂起/隐藏残留 — 进一次设置页再退出让守护自己解挂" -ForegroundColor Red; $fail++
}

Write-Host ""
if ($fail -eq 0) {
    Write-Host "全部 $pass 项通过，装机完成。" -ForegroundColor Green
} else {
    Write-Host "$pass 项通过，$fail 项需要处理（见上面每条的提示）。" -ForegroundColor Yellow
}

Write-Host @"

--- 还要在手机上肉眼确认 3 件事 ---
1. 桌面出现「电话」和「联系人」图标，点开能拨号
2. 长按电源键【没有】关机菜单 —— 这是 v19 有意改的，家长要关机请先「临时退出锁定」
3. 打开一个限时应用（如多邻国），屏幕下方会弹出 Toast 提示剩余分钟数

--- 另外请亲手做一次检查（重要）---
打开千问输入法的键盘，翻一遍工具栏、长按符号键、键盘内设置，
看有没有「AI 搜索 / 浏览网页 / 打开千问 App」这类能出网页的入口。
原因和处置见 docs/装机指导-v19-2026-08-13.md 第 5 节。

备份已存到: $backupDir
"@ -ForegroundColor Cyan
