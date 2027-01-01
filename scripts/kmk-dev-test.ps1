<#
Komikku .dev 测试包 —— 安装 / 推文件 / 查状态 辅助脚本

用法（在 PowerShell 里，项目根目录执行）：
    .\scripts\kmk-dev-test.ps1 status            # 看设备与已装 .dev 版本
    .\scripts\kmk-dev-test.ps1 prepare           # 推样本 + 复制出多个大文件
    .\scripts\kmk-dev-test.ps1 install old       # 装"旧"包（会话版，基线）
    .\scripts\kmk-dev-test.ps1 install new       # 装"新"包（ZIP 直读）
    .\scripts\kmk-dev-test.ps1 cleanup           # 卸载 .dev 包 + 删测试文件

前提：手机已开 USB 调试并与电脑连接；.dev 包与正式版并存，互不影响。
#>
param(
    [Parameter(Mandatory = $true, Position = 0)]
    [ValidateSet('status', 'prepare', 'install', 'cleanup')]
    [string]$Action,

    [Parameter(Position = 1)]
    [ValidateSet('old', 'new')]
    [string]$Which = 'new'
)

$ErrorActionPreference = 'Stop'

$SdkRoot = if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } elseif ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { 'D:\Android\Sdk' }
$Adb = Join-Path $SdkRoot 'platform-tools\adb.exe'
if (-not (Test-Path $Adb)) { $Adb = 'adb' }

$Root = Split-Path -Parent $PSScriptRoot
$Local = Join-Path $Root '.local'
$Artifacts = Join-Path $Local 'artifacts'
$Samples = Join-Path $Local 'samples'
$Base = '/sdcard/KomikkuDev'
$MangaDir = "$Base/local/TestManga"

$Apks = @{
    old = Join-Path $Artifacts 'komikku-debug-arm64-92e88c25a2.apk'   # 会话版（修复前）
    new = Join-Path $Artifacts 'komikku-debug-arm64-75d43c619d.apk'   # ZIP 中央目录直读（修复后）
}

function Invoke-Adb {
    param([Parameter(ValueFromRemainingArguments = $true)][string[]]$AdbArgs)
    & $Adb @AdbArgs
    if ($LASTEXITCODE -ne 0) { throw "adb $($AdbArgs -join ' ') 失败（退出码 $LASTEXITCODE）" }
}

function Assert-Device {
    $devices = & $Adb devices | Select-Object -Skip 1 | Where-Object { $_ -match '\sdevice$' }
    if (-not $devices) {
        throw '没有检测到已授权的设备。请确认：USB 调试已开、手机上点了"允许"、连接模式是文件传输。'
    }
    Write-Host "设备: $($devices -join ', ')" -ForegroundColor Green
}

function Get-DevVersion {
    $dump = & $Adb shell dumpsys package app.komikku.dev 2>$null
    if (-not $dump) { return $null }
    ($dump | Select-String 'versionName=' | Select-Object -First 1).Line.Trim()
}

switch ($Action) {
    'status' {
        Assert-Device
        $v = Get-DevVersion
        if ($v) {
            Write-Host "已安装 .dev: $v"
        } else {
            Write-Host '未安装 .dev 包（app.komikku.dev）'
        }
        Write-Host ''
        Write-Host '版本号对照：'
        Write-Host '  1.14.1-10619 = 旧包（会话版，补丁前的取流实现）'
        Write-Host '  1.14.1-10628 = 新包（ZIP 中央目录直读）'
        Write-Host '  1.14.1      = 你手机上的正式版（app.komikku，不受影响）'
    }

    'prepare' {
        Assert-Device
        $sources = @(
            @{ Path = Join-Path $Samples '单章节.cbz'; Name = 'a-212mb.cbz' },
            @{ Path = Join-Path $Samples '第1話.cbz';  Name = 'b-97mb.cbz'  }
        )
        foreach ($s in $sources) {
            if (-not (Test-Path $s.Path)) { throw "缺少样本文件：$($s.Path)" }
        }

        Invoke-Adb shell mkdir -p $MangaDir
        foreach ($s in $sources) {
            Write-Host "推送 $($s.Name) ..."
            Invoke-Adb push $s.Path "$MangaDir/$($s.Name)"
        }

        # 再复制几个"大文件"，模拟"连着打开好几本"的场景（不占电脑磁盘、也不用下载）
        foreach ($n in 'c-212mb.cbz', 'd-212mb.cbz', 'e-212mb.cbz') {
            Invoke-Adb shell cp "$MangaDir/a-212mb.cbz" "$MangaDir/$n"
        }

        Write-Host ''
        Write-Host "已就绪：$MangaDir" -ForegroundColor Green
        Invoke-Adb shell ls -l $MangaDir
        Write-Host ''
        Write-Host '下一步：打开 .dev 应用 → 设置 → 数据与存储 → 存储位置 → 选择 KomikkuDev 文件夹'
        Write-Host '  然后 浏览 → 本地源 → TestManga，逐个打开测试。'
    }

    'install' {
        Assert-Device
        $apk = $Apks[$Which]
        if (-not (Test-Path $apk)) { throw "找不到 APK：$apk" }
        Write-Host "安装 $Which 包：$(Split-Path -Leaf $apk)"
        Invoke-Adb install -r $apk
        Start-Sleep -Seconds 2
        Write-Host "现在已装：$(Get-DevVersion)" -ForegroundColor Green
    }

    'cleanup' {
        Assert-Device
        Write-Host '卸载 .dev 包（不影响正式版与你原有数据）...'
        & $Adb uninstall app.komikku.dev
        Write-Host "删除测试文件 $Base ..."
        Invoke-Adb shell rm -rf $Base
            Write-Host '完成。' -ForegroundColor Green
    }
}
