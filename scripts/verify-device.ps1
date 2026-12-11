[CmdletBinding()]
param(
    [string]$AdbPath = "C:\utilies\xiaomi\platform-tools\adb.exe",
    [string]$ApkPath = "",
    [string]$DeviceSerial = "",
    [string]$OutputDir = "",
    [string]$TestExclusionPackage = "",
    [switch]$SkipMatrix,
    [switch]$AllowUnactivated,
    [switch]$LaunchLspManagerIfInactive
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

Add-Type -AssemblyName System.Drawing
Add-Type -AssemblyName System.IO.Compression.FileSystem

$ModulePackage = "io.github.originos.globalicons"
$MainActivity = "$ModulePackage/.ui.MainActivity"
$LspCtlPath = "/data/adb/modules/zygisk_lsposed/lspctl"
$LspDbPath = "/data/adb/lspd/config/modules_config.db"

$ExpectedScopePackages = @(
    "com.bbk.launcher2",
    "com.android.systemui",
    "com.vivo.recents",
    "com.vivo.upslide",
    "com.android.settings",
    "com.bbk.theme",
    "com.bbk.lite.theme",
    "com.vivo.smartmultiwindow"
)

$ForbiddenScopePackages = @(
    "android",
    "com.google.android.gms",
    "com.android.vending",
    "com.android.gsf",
    "app.revanced.android.gms",
    "ru.sberbankmobile"
)

$TargetUiProcesses = @(
    "com.bbk.launcher2",
    "com.android.systemui",
    "com.vivo.recents",
    "com.vivo.upslide",
    "com.android.settings",
    "com.bbk.theme",
    "com.bbk.lite.theme",
    "com.vivo.smartmultiwindow",
    $ModulePackage
)

$RepoRoot = Split-Path -Parent $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($OutputDir)) {
    $OutputDir = Join-Path $env:TEMP ("ogicons_verify_" + (Get-Date -Format "yyyyMMdd_HHmmss"))
}
New-Item -ItemType Directory -Path $OutputDir -Force | Out-Null

$Failures = New-Object System.Collections.Generic.List[string]
$Warnings = New-Object System.Collections.Generic.List[string]

function Write-Section([string]$Title) {
    Write-Host ""
    Write-Host "============================================================" -ForegroundColor Cyan
    Write-Host " $Title" -ForegroundColor Cyan
    Write-Host "============================================================" -ForegroundColor Cyan
}

function Add-Failure([string]$Message) {
    $script:Failures.Add($Message)
    Write-Host "[FAIL] $Message" -ForegroundColor Red
}

function Add-WarningMsg([string]$Message) {
    $script:Warnings.Add($Message)
    Write-Host "[WARN] $Message" -ForegroundColor Yellow
}

function Write-Pass([string]$Message) {
    Write-Host "[PASS] $Message" -ForegroundColor Green
}

function Invoke-Adb {
    param(
        [Parameter(Mandatory = $true)]
        [string[]]$Args,
        [switch]$IgnoreExitCode
    )
    $fullArgs = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($script:DeviceSerial)) {
        $fullArgs.Add("-s")
        $fullArgs.Add($script:DeviceSerial)
    }
    foreach ($a in $Args) {
        $fullArgs.Add($a)
    }

    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $rawOutput = & $script:AdbPath @fullArgs 2>&1
        $exitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevEap
    }
    $output = @($rawOutput | ForEach-Object { "$_" })
    if (-not $IgnoreExitCode -and $exitCode -ne 0) {
        $joined = ($output -join "`n").Trim()
        throw "adb $($fullArgs -join ' ') failed (exit $exitCode): $joined"
    }
    return ,$output
}

function Invoke-AdbSu {
    param(
        [Parameter(Mandatory = $true)]
        [string]$ShellCmd,
        [switch]$IgnoreExitCode
    )
    # Pipe base64 into `su -c sh` so the entire pipeline/command runs as uid=0(root).
    $bytes = [System.Text.Encoding]::UTF8.GetBytes($ShellCmd)
    $b64 = [System.Convert]::ToBase64String($bytes)
    $remote = "echo $b64 | base64 -d | su -c sh"
    return Invoke-Adb -Args @("shell", $remote) -IgnoreExitCode:$IgnoreExitCode
}

function Resolve-TargetApk {
    param([string]$RequestedPath)
    if (-not [string]::IsNullOrWhiteSpace($RequestedPath)) {
        if (-not (Test-Path $RequestedPath)) {
            throw "Specified APK not found: $RequestedPath"
        }
        return (Resolve-Path $RequestedPath).Path
    }
    $candidates = @(
        (Join-Path $RepoRoot "app\build\outputs\apk\release\app-release.apk"),
        (Join-Path $RepoRoot "app\build\outputs\apk\debug\app-debug.apk")
    )
    foreach ($c in $candidates) {
        if (Test-Path $c) {
            return (Resolve-Path $c).Path
        }
    }
    throw "No built APK found at app\build\outputs\apk\release\app-release.apk or debug\app-debug.apk. Run .\gradlew.bat assembleDebug assembleRelease first."
}

function Return-ToHomeScreen {
    Invoke-Adb -Args @("shell", "input keyevent KEYCODE_WAKEUP") -IgnoreExitCode | Out-Null
    Invoke-Adb -Args @("shell", "wm dismiss-keyguard") -IgnoreExitCode | Out-Null
    Invoke-Adb -Args @("shell", "am start -W -n com.bbk.launcher2/.Launcher") -IgnoreExitCode | Out-Null
    Start-Sleep -Milliseconds 1200
    Invoke-Adb -Args @("shell", "input keyevent KEYCODE_HOME") -IgnoreExitCode | Out-Null
    Start-Sleep -Milliseconds 1200
}

function Restart-LauncherAndWait {
    Invoke-Adb -Args @("shell", "am broadcast -a $ModulePackage.ACTION_CONFIG_CHANGED") -IgnoreExitCode | Out-Null
    Invoke-Adb -Args @("shell", "am broadcast -a $ModulePackage.ACTION_REFRESH_ICONS") -IgnoreExitCode | Out-Null
    Start-Sleep -Milliseconds 800
    Invoke-AdbSu -ShellCmd "rm -f /data/bbkcore/thirdDarkIcon/*.png 2>/dev/null; am force-stop com.bbk.launcher2; am force-stop com.vivo.recents" -IgnoreExitCode | Out-Null
    Start-Sleep -Milliseconds 500
    Invoke-Adb -Args @("shell", "input keyevent KEYCODE_WAKEUP") -IgnoreExitCode | Out-Null
    Invoke-Adb -Args @("shell", "wm dismiss-keyguard") -IgnoreExitCode | Out-Null
    Invoke-Adb -Args @("shell", "am start -W -n com.bbk.launcher2/.Launcher") -IgnoreExitCode | Out-Null
    Start-Sleep -Milliseconds 2500
    Invoke-Adb -Args @("shell", "input keyevent KEYCODE_HOME") -IgnoreExitCode | Out-Null
    Start-Sleep -Milliseconds 2000
}

function Capture-DeviceScreenshot {
    param([Parameter(Mandatory = $true)][string]$FileName)
    $remotePath = "/data/local/tmp/ogicons_cap.png"
    $localPath = Join-Path $OutputDir $FileName
    Invoke-Adb -Args @("shell", "screencap -p $remotePath") | Out-Null
    Invoke-Adb -Args @("pull", $remotePath, $localPath) | Out-Null
    Invoke-Adb -Args @("shell", "rm -f $remotePath") -IgnoreExitCode | Out-Null
    if (-not (Test-Path $localPath)) {
        throw "Failed to pull screenshot to $localPath"
    }
    return $localPath
}

function Get-IconInteriorBoxes {
    param(
        [int]$ScreenWidth,
        [int]$ScreenHeight
    )

    $boxes = New-Object System.Collections.Generic.List[hashtable]

    $dumpRemote = "/data/local/tmp/ogicons_ui.xml"
    $dumpLocal = Join-Path $OutputDir "ui_dump.xml"
    Invoke-Adb -Args @("shell", "uiautomator dump $dumpRemote") -IgnoreExitCode | Out-Null
    Invoke-Adb -Args @("pull", $dumpRemote, $dumpLocal) -IgnoreExitCode | Out-Null
    Invoke-Adb -Args @("shell", "rm -f $dumpRemote") -IgnoreExitCode | Out-Null

    $fullBoxes = New-Object System.Collections.Generic.List[hashtable]

    if (Test-Path $dumpLocal) {
        try {
            [xml]$xml = Get-Content -Raw -Path $dumpLocal -Encoding UTF8
            $closedFolderPrefix = -join ([char[]]@(0x041F,0x0430,0x043F,0x043A,0x0430,0x002C,0x041E,0x0442,0x043A,0x0440,0x044B,0x0442,0x0430))
            $nodes = $xml.SelectNodes("//node[@package='com.bbk.launcher2' and not(ancestor::node[starts-with(@content-desc, '$closedFolderPrefix')])]")
            foreach ($n in $nodes) {
                $cls = [string]$n.class
                $bounds = [string]$n.bounds
                $txt = [string]$n.text
                $desc = [string]$n.'content-desc'
                if ($bounds -match '^\[(\d+),(\d+)\]\[(\d+),(\d+)\]$') {
                    $x1 = [int]$Matches[1]
                    $y1 = [int]$Matches[2]
                    $x2 = [int]$Matches[3]
                    $y2 = [int]$Matches[4]
                    $w = $x2 - $x1
                    $h = $y2 - $y1
                    $isReasonableCell = ($w -ge [int]($ScreenWidth * 0.12) -and $w -le [int]($ScreenWidth * 0.30) -and
                                         $h -ge [int]($ScreenWidth * 0.12) -and $h -le [int]($ScreenHeight * 0.18))
                    $hasLabel = (-not [string]::IsNullOrWhiteSpace($txt)) -or (-not [string]::IsNullOrWhiteSpace($desc))
                    $isTextView = ($cls -like "*TextView*" -or $cls -like "*Icon*")
                    if ($isReasonableCell -and ($hasLabel -or $isTextView) -and $y1 -gt [int]($ScreenHeight * 0.10)) {
                        $iconSquare = [Math]::Min($w, [int]($w * 0.85))
                        $cx = [int](($x1 + $x2) / 2)
                        $halfInner = [int]($iconSquare * 0.24)
                        $topPad = [int]($iconSquare * 0.18)
                        $innerLeft = [Math]::Max(0, $cx - $halfInner)
                        $innerTop = [Math]::Max(0, $y1 + $topPad)
                        $innerSize = [Math]::Max(20, $halfInner * 2)
                        if (($innerLeft + $innerSize) -lt $ScreenWidth -and ($innerTop + $innerSize) -lt $ScreenHeight) {
                            $label = if (-not [string]::IsNullOrWhiteSpace($txt)) { $txt } elseif (-not [string]::IsNullOrWhiteSpace($desc)) { $desc } else { "cell_${x1}_${y1}" }
                            $entry = @{
                                Label = $label
                                X = $innerLeft
                                Y = $innerTop
                                Width = $innerSize
                                Height = $innerSize
                                CellX = $x1
                                CellY = $y1
                                CellWidth = $w
                                CellHeight = $h
                            }
                            $boxes.Add($entry)
                            if ($w -ge [int]($ScreenWidth * 0.17)) {
                                $fullBoxes.Add($entry)
                            }
                        }
                    }
                }
            }
        } catch {
            Add-WarningMsg "Could not parse uiautomator XML; using fallback grid boxes: $($_.Exception.Message)"
        }
    }

    if ($fullBoxes.Count -ge 4) {
        $boxes = $fullBoxes
    }

    if ($boxes.Count -ge 4) {
        $unique = New-Object System.Collections.Generic.List[hashtable]
        foreach ($b in $boxes) {
            $dup = $false
            foreach ($u in $unique) {
                if ([Math]::Abs($u.X - $b.X) -lt 20 -and [Math]::Abs($u.Y - $b.Y) -lt 20) {
                    $dup = $true
                    break
                }
            }
            if (-not $dup) {
                $unique.Add($b)
                if ($unique.Count -ge 32) { break }
            }
        }
        return ,$unique
    }

    $rows = @(0.62, 0.75, 0.88)
    $cols = @(0.14, 0.38, 0.62, 0.86)
    $boxSize = [Math]::Max(36, [int]($ScreenWidth * 0.055))
    $idx = 0
    foreach ($ry in $rows) {
        foreach ($cx in $cols) {
            $idx++
            $boxes.Add(@{
                Label = "grid_$idx"
                X = [int]($ScreenWidth * $cx - ($boxSize / 2))
                Y = [int]($ScreenHeight * $ry - ($boxSize / 2))
                Width = $boxSize
                Height = $boxSize
            })
        }
    }
    return ,$boxes
}

function Compare-BitmapRegions {
    param(
        [Parameter(Mandatory = $true)][string]$ImagePathA,
        [Parameter(Mandatory = $true)][string]$ImagePathB,
        [Parameter(Mandatory = $true)][System.Collections.Generic.List[hashtable]]$Regions
    )

    $bmpA = [System.Drawing.Bitmap]::FromFile($ImagePathA)
    $bmpB = [System.Drawing.Bitmap]::FromFile($ImagePathB)
    try {
        if ($bmpA.Width -ne $bmpB.Width -or $bmpA.Height -ne $bmpB.Height) {
            throw "Screenshot dimensions differ: $($bmpA.Width)x$($bmpA.Height) vs $($bmpB.Width)x$($bmpB.Height)"
        }

        $overallMaxDiff = 0
        $overallSumSq = 0.0
        $overallSamples = 0L
        $perRegion = New-Object System.Collections.Generic.List[psobject]

        foreach ($reg in $Regions) {
            $xStart = [Math]::Max(0, [int]$reg.X)
            $yStart = [Math]::Max(0, [int]$reg.Y)
            $xEnd = [Math]::Min($bmpA.Width - 1, $xStart + [int]$reg.Width - 1)
            $yEnd = [Math]::Min($bmpA.Height - 1, $yStart + [int]$reg.Height - 1)

            $regMaxDiff = 0
            $regSumSq = 0.0
            $regSamples = 0L

            for ($y = $yStart; $y -le $yEnd; $y += 2) {
                for ($x = $xStart; $x -le $xEnd; $x += 2) {
                    $pA = $bmpA.GetPixel($x, $y)
                    $pB = $bmpB.GetPixel($x, $y)
                    $dr = [Math]::Abs([int]$pA.R - [int]$pB.R)
                    $dg = [Math]::Abs([int]$pA.G - [int]$pB.G)
                    $db = [Math]::Abs([int]$pA.B - [int]$pB.B)
                    $maxCh = [Math]::Max($dr, [Math]::Max($dg, $db))
                    if ($maxCh -gt $regMaxDiff) { $regMaxDiff = $maxCh }
                    $regSumSq += ($dr * $dr + $dg * $dg + $db * $db) / 3.0
                    $regSamples++
                }
            }

            if ($regMaxDiff -gt $overallMaxDiff) { $overallMaxDiff = $regMaxDiff }
            $overallSumSq += $regSumSq
            $overallSamples += $regSamples
            $regRmse = if ($regSamples -gt 0) { [Math]::Sqrt($regSumSq / $regSamples) } else { 0.0 }
            $perRegion.Add([pscustomobject]@{
                Label = $reg.Label
                MaxChannelDiff = $regMaxDiff
                Rmse = [Math]::Round($regRmse, 3)
            })
        }

        $overallRmse = if ($overallSamples -gt 0) { [Math]::Sqrt($overallSumSq / $overallSamples) } else { 0.0 }
        return [pscustomobject]@{
            OverallMaxDiff = $overallMaxDiff
            OverallRmse = [Math]::Round($overallRmse, 3)
            Regions = $perRegion
        }
    } finally {
        $bmpA.Dispose()
        $bmpB.Dispose()
    }
}

function Test-ImageContainsColor {
    param(
        [Parameter(Mandatory = $true)][string]$ImagePath,
        [Parameter(Mandatory = $true)][System.Collections.Generic.List[hashtable]]$Regions,
        [Parameter(Mandatory = $true)][int]$TargetR,
        [Parameter(Mandatory = $true)][int]$TargetG,
        [Parameter(Mandatory = $true)][int]$TargetB,
        [int]$Tolerance = 18
    )

    $bmp = [System.Drawing.Bitmap]::FromFile($ImagePath)
    try {
        $matchedPixels = 0
        $minDist = 999
        foreach ($reg in $Regions) {
            $xStart = [Math]::Max(0, [int]$reg.X)
            $yStart = [Math]::Max(0, [int]$reg.Y)
            $xEnd = [Math]::Min($bmp.Width - 1, $xStart + [int]$reg.Width - 1)
            $yEnd = [Math]::Min($bmp.Height - 1, $yStart + [int]$reg.Height - 1)

            for ($y = $yStart; $y -le $yEnd; $y += 2) {
                for ($x = $xStart; $x -le $xEnd; $x += 2) {
                    $p = $bmp.GetPixel($x, $y)
                    $d = [Math]::Max([Math]::Abs($p.R - $TargetR), [Math]::Max([Math]::Abs($p.G - $TargetG), [Math]::Abs($p.B - $TargetB)))
                    if ($d -lt $minDist) { $minDist = $d }
                    if ($d -le $Tolerance) { $matchedPixels++ }
                }
            }
        }
        return [pscustomobject]@{
            MatchedPixels = $matchedPixels
            MinChannelDistance = $minDist
        }
    } finally {
        $bmp.Dispose()
    }
}

function Test-ApkXposedMetadata {
    param([Parameter(Mandatory = $true)][string]$ApkFilePath)

    $zip = [System.IO.Compression.ZipFile]::OpenRead($ApkFilePath)
    try {
        $readEntry = {
            param([string]$EntryName)
            $entry = $zip.GetEntry($EntryName)
            if ($null -eq $entry) { return $null }
            $stream = $entry.Open()
            try {
                $reader = New-Object System.IO.StreamReader($stream, [System.Text.Encoding]::UTF8)
                try {
                    return $reader.ReadToEnd()
                } finally {
                    $reader.Dispose()
                }
            } finally {
                $stream.Dispose()
            }
        }

        $xposedInit = & $readEntry "assets/xposed_init"
        $javaInit = & $readEntry "META-INF/xposed/java_init.list"
        $moduleProp = & $readEntry "META-INF/xposed/module.prop"
        $scopeRaw = & $readEntry "META-INF/xposed/scope.list"

        $expectedEntry = "io.github.originos.globalicons.xposed.GlobalIconsEntry"
        $ok = $true

        if ($null -eq $xposedInit -or $xposedInit.Trim() -ne $expectedEntry) {
            Add-Failure "APK entry assets/xposed_init missing or invalid: '$xposedInit'"
            $ok = $false
        }
        if ($null -eq $javaInit -or $javaInit.Trim() -ne $expectedEntry) {
            Add-Failure "APK entry META-INF/xposed/java_init.list missing or invalid: '$javaInit'"
            $ok = $false
        }
        if ($null -eq $moduleProp -or ($moduleProp -notmatch "minApiVersion=") -or ($moduleProp -notmatch "targetApiVersion=")) {
            Add-Failure "APK entry META-INF/xposed/module.prop missing or invalid"
            $ok = $false
        }
        if ($null -eq $scopeRaw) {
            Add-Failure "APK entry META-INF/xposed/scope.list is missing"
            return @{ Passed = $false; ExcludesSystemAndAndroid = $false }
        }

        $apkScopeLines = @($scopeRaw -split "\r?\n" | ForEach-Object { $_.Trim() } | Where-Object { $_ -ne "" })
        $excludesSystemAndAndroid = (-not ($apkScopeLines -contains "system")) -and (-not ($apkScopeLines -contains "android"))

        foreach ($forb in ($ForbiddenScopePackages + @("system"))) {
            if ($apkScopeLines -contains $forb) {
                Add-Failure "APK META-INF/xposed/scope.list contains forbidden package: $forb"
                $ok = $false
            }
        }

        $missing = @($ExpectedScopePackages | Where-Object { $apkScopeLines -notcontains $_ })
        $extra = @($apkScopeLines | Where-Object { $ExpectedScopePackages -notcontains $_ })
        if ($missing.Count -gt 0 -or $extra.Count -gt 0) {
            Add-Failure "APK META-INF/xposed/scope.list mismatch. Missing=[$($missing -join ', ')], Extra=[$($extra -join ', ')]"
            $ok = $false
        } elseif ($ok) {
            Write-Pass "APK Xposed metadata & META-INF/xposed/scope.list verified (exact 8 UI packages, zero system/android/GMS/Play/banking)"
        }

        return @{
            Passed = $ok
            ExcludesSystemAndAndroid = $excludesSystemAndAndroid
        }
    } finally {
        $zip.Dispose()
    }
}

function Test-RegionIsMonochrome {
    param(
        [Parameter(Mandatory = $true)][string]$ImagePath,
        [Parameter(Mandatory = $true)][hashtable]$Region,
        [int]$ChromaThreshold = 30,
        [double]$MinHueCoherence = 0.90,
        [int]$MaxHueBuckets = 2
    )

    $bmp = [System.Drawing.Bitmap]::FromFile($ImagePath)
    try {
        $xStart = [Math]::Max(0, [int]$Region.X)
        $yStart = [Math]::Max(0, [int]$Region.Y)
        $xEnd = [Math]::Min($bmp.Width - 1, $xStart + [int]$Region.Width - 1)
        $yEnd = [Math]::Min($bmp.Height - 1, $yStart + [int]$Region.Height - 1)

        $total = 0
        $chromatic = 0
        $maxChroma = 0
        $sumSin = 0.0
        $sumCos = 0.0
        $hueBuckets = @{}
        for ($y = $yStart; $y -le $yEnd; $y += 2) {
            for ($x = $xStart; $x -le $xEnd; $x += 2) {
                $p = $bmp.GetPixel($x, $y)
                $maxC = [Math]::Max($p.R, [Math]::Max($p.G, $p.B))
                $minC = [Math]::Min($p.R, [Math]::Min($p.G, $p.B))
                $chroma = $maxC - $minC
                if ($chroma -gt $maxChroma) { $maxChroma = $chroma }
                if ($chroma -gt $ChromaThreshold) {
                    $chromatic++
                    $hue = $p.GetHue()
                    $rad = $hue * [Math]::PI / 180.0
                    $sumSin += [Math]::Sin($rad)
                    $sumCos += [Math]::Cos($rad)
                    $bkt = [int]([Math]::Floor($hue / 45.0))
                    $hueBuckets[$bkt] = $true
                }
                $total++
            }
        }
        $ratio = if ($total -gt 0) { $chromatic / [double]$total } else { 0.0 }
        $hueCoherence = if ($chromatic -gt 0) {
            [Math]::Sqrt($sumSin * $sumSin + $sumCos * $sumCos) / [double]$chromatic
        } else {
            1.0
        }
        $bucketCount = $hueBuckets.Count
        $isMono = ($chromatic -lt 10) -or ($hueCoherence -ge $MinHueCoherence -and $bucketCount -le $MaxHueBuckets)
        return [pscustomobject]@{
            TotalSamples = $total
            ChromaticPixels = $chromatic
            ChromaticRatio = [Math]::Round($ratio, 4)
            MaxChroma = $maxChroma
            HueCoherence = [Math]::Round($hueCoherence, 4)
            DistinctHueBuckets = $bucketCount
            IsMonochrome = $isMono
        }
    } finally {
        $bmp.Dispose()
    }
}

function Test-ClockBoundaryOverflow {
    param(
        [Parameter(Mandatory = $true)][string]$CustomGreenImagePath,
        [Parameter(Mandatory = $true)][string]$BaselineImagePath,
        [Parameter(Mandatory = $true)][hashtable]$ClockRegion
    )

    $cx = [int]$ClockRegion.CellX
    $cy = [int]$ClockRegion.CellY
    $cw = [int]$ClockRegion.CellWidth
    $ch = [int]$ClockRegion.CellHeight
    if ($cw -le 0 -or $ch -le 0) {
        return [pscustomobject]@{ Verified = $false; OverflowPixels = -1; Reason = "Missing Clock cell bounds" }
    }

    # Squircle occupies ~7.4%..92.6% horizontally inside cell; sample strictly outside squircle slot
    $cornerW = [Math]::Max(5, [int]($cw * 0.095))
    $cornerH = [Math]::Max(5, [int]($ch * 0.055))
    $edgeW = [Math]::Max(4, [int]($cw * 0.055))
    $edgeH = [Math]::Max(16, [int]($ch * 0.85))

    $strips = @(
        @{ Name = "TopLeftCorner"; X = $cx + 2; Y = $cy + 2; Width = $cornerW; Height = $cornerH },
        @{ Name = "TopRightCorner"; X = $cx + $cw - $cornerW - 2; Y = $cy + 2; Width = $cornerW; Height = $cornerH },
        @{ Name = "LeftVerticalMargin"; X = $cx + 2; Y = $cy + 2; Width = $edgeW; Height = $edgeH },
        @{ Name = "RightVerticalMargin"; X = $cx + $cw - $edgeW - 2; Y = $cy + 2; Width = $edgeW; Height = $edgeH }
    )

    $bmpGreen = [System.Drawing.Bitmap]::FromFile($CustomGreenImagePath)
    $bmpBase = [System.Drawing.Bitmap]::FromFile($BaselineImagePath)
    try {
        $overflowCount = 0
        $fgHits = 0
        $bgNewHits = 0
        $totalSamples = 0
        foreach ($st in $strips) {
            $xStart = [Math]::Max(0, [int]$st.X)
            $yStart = [Math]::Max(0, [int]$st.Y)
            $xEnd = [Math]::Min($bmpGreen.Width - 1, $xStart + [int]$st.Width - 1)
            $yEnd = [Math]::Min($bmpGreen.Height - 1, $yStart + [int]$st.Height - 1)

            for ($y = $yStart; $y -le $yEnd; $y += 2) {
                for ($x = $xStart; $x -le $xEnd; $x += 2) {
                    $pg = $bmpGreen.GetPixel($x, $y)
                    $pb = $bmpBase.GetPixel($x, $y)
                    $totalSamples++

                    $dFg = [Math]::Max([Math]::Abs($pg.R - 0x1B), [Math]::Max([Math]::Abs($pg.G - 0x5E), [Math]::Abs($pg.B - 0x20)))
                    $dBg = [Math]::Max([Math]::Abs($pg.R - 0xE8), [Math]::Max([Math]::Abs($pg.G - 0xF5), [Math]::Abs($pg.B - 0xE9)))
                    $dBase = [Math]::Max([Math]::Abs($pg.R - $pb.R), [Math]::Max([Math]::Abs($pg.G - $pb.G), [Math]::Abs($pg.B - $pb.B)))

                    if ($dFg -le 24) {
                        $fgHits++
                        $overflowCount++
                    } elseif ($dBg -le 20 -and $dBase -ge 15) {
                        $bgNewHits++
                        $overflowCount++
                    }
                }
            }
        }
        return [pscustomobject]@{
            Verified = ($overflowCount -eq 0)
            OverflowPixels = $overflowCount
            FgGreenPixels = $fgHits
            NewBgGreenPixels = $bgNewHits
            TotalSamples = $totalSamples
            Reason = ""
        }
    } finally {
        $bmpGreen.Dispose()
        $bmpBase.Dispose()
    }
}

function Get-SurfaceIconRegions {
    param(
        [Parameter(Mandatory = $true)][string]$DumpName,
        [Parameter(Mandatory = $true)][string]$PackageFilter,
        [Parameter(Mandatory = $true)][int]$ScreenWidth,
        [Parameter(Mandatory = $true)][int]$ScreenHeight,
        [Parameter(Mandatory = $true)][hashtable]$FallbackBox
    )

    $regions = New-Object System.Collections.Generic.List[hashtable]
    $dumpRemote = "/data/local/tmp/$DumpName"
    $dumpLocal = Join-Path $OutputDir $DumpName
    Invoke-Adb -Args @("shell", "uiautomator dump $dumpRemote") -IgnoreExitCode | Out-Null
    Invoke-Adb -Args @("pull", $dumpRemote, $dumpLocal) -IgnoreExitCode | Out-Null
    Invoke-Adb -Args @("shell", "rm -f $dumpRemote") -IgnoreExitCode | Out-Null

    if (Test-Path $dumpLocal) {
        try {
            [xml]$xml = Get-Content -Raw -Path $dumpLocal -Encoding UTF8
            $nodes = $xml.SelectNodes("//node[@package='$PackageFilter' and (@class='android.widget.ImageView' or contains(@resource-id, 'icon'))]")
            foreach ($n in $nodes) {
                $bounds = [string]$n.bounds
                if ($bounds -match '^\[(\d+),(\d+)\]\[(\d+),(\d+)\]$') {
                    $x1 = [int]$Matches[1]; $y1 = [int]$Matches[2]
                    $x2 = [int]$Matches[3]; $y2 = [int]$Matches[4]
                    $w = $x2 - $x1; $h = $y2 - $y1
                    if ($w -ge 40 -and $w -le [int]($ScreenWidth * 0.25) -and
                        $h -ge 40 -and $h -le [int]($ScreenWidth * 0.25) -and
                        $y1 -gt [int]($ScreenHeight * 0.10) -and $y2 -lt [int]($ScreenHeight * 0.94)) {
                        $regions.Add(@{
                            Label = "${PackageFilter}_${x1}_${y1}"
                            X = $x1 + 4
                            Y = $y1 + 4
                            Width = [Math]::Max(16, $w - 8)
                            Height = [Math]::Max(16, $h - 8)
                        })
                    }
                }
            }
        } catch {
            Add-WarningMsg "Could not parse $DumpName for ${PackageFilter}: $($_.Exception.Message)"
        }
    }

    if ($regions.Count -eq 0) {
        $regions.Add($FallbackBox)
    }
    return ,$regions
}

function Resolve-ModulePrefsXmlPath {
    # LSPosed XSharedPreferences reads ONLY from /data/misc/*/prefs/$ModulePackage/global_icons_config.xml
    $findDirCmd = "find /data/misc -type d -path '*/prefs/$ModulePackage' 2>/dev/null | head -n 1"
    $prefsDir = (Invoke-AdbSu -ShellCmd $findDirCmd -IgnoreExitCode | Out-String).Trim()

    if ([string]::IsNullOrWhiteSpace($prefsDir)) {
        $prefsRootCmd = "find /data/misc -type d -name 'prefs' 2>/dev/null | head -n 1"
        $prefsRoot = (Invoke-AdbSu -ShellCmd $prefsRootCmd -IgnoreExitCode | Out-String).Trim()
        if ([string]::IsNullOrWhiteSpace($prefsRoot)) {
            throw "Could not locate LSPosed /data/misc/*/prefs directory. Ensure module is activated in LSPosed and MainActivity has launched."
        }
        $prefsDir = "$prefsRoot/$ModulePackage"
        $mkCmd = "OWNER=`$(stat -c '%u:%g' /data/data/$ModulePackage 2>/dev/null || echo '1000:1000'); mkdir -p '$prefsDir' && chown `"`$OWNER`" '$prefsDir' && chmod 755 '$prefsDir' && restorecon '$prefsDir' 2>/dev/null || true"
        Invoke-AdbSu -ShellCmd $mkCmd | Out-Null
    }

    return "$prefsDir/global_icons_config.xml"
}

function Write-ModuleConfigXml {
    param(
        [Parameter(Mandatory = $true)][string]$RemoteXmlPath,
        [bool]$Enabled = $true,
        [string]$IconMode = "HYBRID",
        [string]$PalettePreset = "SYSTEM_DEFAULT",
        [int]$CustomBackColor = -1,
        [int]$CustomForeColor = -12303292,
        [string[]]$ExcludedPackages = @(),
        [long]$ConfigVersion = 100
    )

    $excludedXml = ""
    if ($ExcludedPackages.Count -gt 0) {
        $items = ($ExcludedPackages | ForEach-Object { "        <string>$_</string>" }) -join "`n"
        $excludedXml = @"
    <set name="excluded_packages">
$items
    </set>
"@
    } else {
        $excludedXml = '    <set name="excluded_packages" />'
    }

    $enabledStr = if ($Enabled) { "true" } else { "false" }
    $xmlContent = @"
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="enabled" value="$enabledStr" />
    <string name="icon_mode">$IconMode</string>
    <string name="palette_preset">$PalettePreset</string>
    <int name="custom_back_color" value="$CustomBackColor" />
    <int name="custom_fore_color" value="$CustomForeColor" />
$excludedXml
    <long name="config_version" value="$ConfigVersion" />
</map>
"@
    $localTmp = Join-Path $OutputDir "tmp_config.xml"
    [System.IO.File]::WriteAllText($localTmp, $xmlContent, (New-Object System.Text.UTF8Encoding($false)))
    $remoteTmp = "/data/local/tmp/ogicons_tmp_config.xml"
    Invoke-Adb -Args @("push", $localTmp, $remoteTmp) | Out-Null

    $dir = $RemoteXmlPath.Substring(0, $RemoteXmlPath.LastIndexOf('/'))
    # Preserve parent directory UID:GID and SELinux context (lsposed_file) so platform_app (launcher) never gets EACCES.
    $applyCmd = @"
OWNER=`$(stat -c '%u:%g' '$dir' 2>/dev/null || stat -c '%u:%g' /data/data/$ModulePackage 2>/dev/null || echo '1000:1000')
CTX=`$(stat -c '%C' '$dir' 2>/dev/null || echo 'u:object_r:lsposed_file:s0')
cp '$remoteTmp' '$RemoteXmlPath'
chown "`$OWNER" '$RemoteXmlPath'
chmod 664 '$RemoteXmlPath'
chcon "`$CTX" '$RemoteXmlPath' 2>/dev/null || chcon u:object_r:lsposed_file:s0 '$RemoteXmlPath' 2>/dev/null || true
rm -f '$remoteTmp'
"@
    Invoke-AdbSu -ShellCmd $applyCmd | Out-Null
}

function Resolve-ExclusionCandidate {
    param([System.Collections.Generic.List[hashtable]]$Regions)

    if (-not [string]::IsNullOrWhiteSpace($script:TestExclusionPackage)) {
        return @{ Package = $script:TestExclusionPackage; LabelHint = "" }
    }

    $knownMap = [ordered]@{
        "Discord" = "com.discord"
        "ChatGPT" = "com.openai.chatgpt"
        "Claude" = "com.anthropic.claude"
        "Chrome" = "com.android.chrome"
        "YouTube" = "com.google.android.youtube"
        "exteraGram" = "com.exteragram.messenger"
        "Telegram" = "org.telegram.messenger"
        "Minesweeper Go" = "com.EvolveGames.MinesweeperGo"
        "Maps" = "ru.yandex.yandexmaps"
    }

    foreach ($reg in $Regions) {
        $lbl = [string]$reg.Label
        foreach ($k in $knownMap.Keys) {
            if ($lbl -like "*$k*") {
                $pkg = $knownMap[$k]
                $pmPath = (Invoke-Adb -Args @("shell", "pm path $pkg") -IgnoreExitCode | Out-String).Trim()
                if ($pmPath -match "package:") {
                    return @{ Package = $pkg; LabelHint = $lbl }
                }
            }
        }
    }

    $fallbackPkgs = @("com.discord", "com.openai.chatgpt", "com.android.chrome", "com.google.android.youtube", "com.EvolveGames.MinesweeperGo")
    foreach ($cand in $fallbackPkgs) {
        $pmPath = (Invoke-Adb -Args @("shell", "pm path $cand") -IgnoreExitCode | Out-String).Trim()
        if ($pmPath -match "package:") {
            return @{ Package = $cand; LabelHint = "" }
        }
    }
    return $null
}

# ---------------------------------------------------------------------------
# Main Verification Flow
# ---------------------------------------------------------------------------

Write-Section "1. Device & APK Preflight"
if (-not (Test-Path $AdbPath)) {
    throw "ADB not found at $AdbPath"
}

$devicesOut = Invoke-Adb -Args @("devices") | Out-String
Write-Host $devicesOut.Trim()
if ($devicesOut -notmatch "\s+device(\r|\n|$)") {
    throw "No authorized ADB device connected."
}

$resolvedApk = Resolve-TargetApk -RequestedPath $ApkPath
$apkMetaResult = Test-ApkXposedMetadata -ApkFilePath $resolvedApk
$script:ApkScopeExcludesSystemAndAndroid = $apkMetaResult.ExcludesSystemAndAndroid
$script:DbHasSystemScopeRow = $false

Write-Host "Installing APK via root pm install (bypasses CN OriginOS PackageInterceptActivity): $resolvedApk"
Invoke-Adb -Args @("push", $resolvedApk, "/data/local/tmp/og_icons.apk") | Out-Null
$installOut = (Invoke-AdbSu -ShellCmd "pm install -r -d /data/local/tmp/og_icons.apk && rm -f /data/local/tmp/og_icons.apk" -IgnoreExitCode | Out-String).Trim()
Write-Host $installOut
if ($installOut -match "Success") {
    Write-Pass "APK installed cleanly via pm install -r -d"
} else {
    Add-Failure "APK install did not report Success: $installOut"
}

Write-Section "2. LSPosed Status & Read-Only Scope Inspection"
$lspStatus = (Invoke-AdbSu -ShellCmd "$LspCtlPath status" -IgnoreExitCode | Out-String).Trim()
Write-Host $lspStatus
if ($lspStatus -match "System server:\s*connected") {
    Write-Pass "LSPosed daemon connected"
} else {
    Add-Failure "LSPosed daemon not connected: $lspStatus"
}

# Read-only query on modules_config.db (PRAGMA query_only=ON; NEVER write directly while lspd is running)
$dbCheck = (Invoke-AdbSu -ShellCmd "if [ -f '$LspDbPath' ]; then echo EXISTS; else echo MISSING; fi" -IgnoreExitCode | Out-String).Trim()
$moduleActiveInLsp = $false
$scopePackages = @()

if ($dbCheck -eq "EXISTS") {
    $stateQuery = "sqlite3 '$LspDbPath' `"PRAGMA query_only=ON; SELECT user_id || '|' || enabled || '|' || scope_request_blocked FROM modules_state WHERE module_pkg_name='$ModulePackage';`""
    $stateOut = (Invoke-AdbSu -ShellCmd $stateQuery -IgnoreExitCode | Out-String).Trim()
    Write-Host "modules_state: $stateOut"

    $scopeQuery = "sqlite3 '$LspDbPath' `"PRAGMA query_only=ON; SELECT app_pkg_name FROM scope WHERE module_pkg_name='$ModulePackage' ORDER BY app_pkg_name;`""
    $scopeOutRaw = (Invoke-AdbSu -ShellCmd $scopeQuery -IgnoreExitCode | Out-String).Trim()
    if (-not [string]::IsNullOrWhiteSpace($scopeOutRaw)) {
        $scopePackages = $scopeOutRaw -split "\r?\n" | ForEach-Object { $_.Trim() } | Where-Object { $_ -ne "" }
    }
    Write-Host "Configured scope ($($scopePackages.Count) packages): $($scopePackages -join ', ')"

    if ($stateOut -match "^\d+\|1\|") {
        $moduleActiveInLsp = $true
        Write-Pass "Module is enabled in LSPosed modules_state"
    } else {
        Add-WarningMsg "Module is NOT enabled in LSPosed modules_state yet."
    }

    foreach ($forbidden in $ForbiddenScopePackages) {
        if ($scopePackages -contains $forbidden) {
            Add-Failure "FORBIDDEN package found in LSPosed scope: $forbidden"
        }
    }

    $missingScope = @()
    foreach ($expected in $ExpectedScopePackages) {
        if ($scopePackages -notcontains $expected) {
            $missingScope += $expected
        }
    }

    if ($scopePackages -contains "system") {
        $script:DbHasSystemScopeRow = $true
        if ($script:ApkScopeExcludesSystemAndAndroid) {
            Write-Host "[INFO] LSPosed 2.2.2 auto-recorded 'system' in modules_config.db; APK scope.list strictly omits system/android (will confirm 0 system_server OGIcons hooks in Section 6)." -ForegroundColor Cyan
        } else {
            Add-Failure "modules_config.db contains 'system' AND APK scope.list does not strictly omit system/android."
        }
    }

    $extraScope = @()
    foreach ($actual in $scopePackages) {
        if ($ExpectedScopePackages -notcontains $actual) {
            if ($actual -eq "system" -and $script:ApkScopeExcludesSystemAndAndroid) {
                continue
            }
            $extraScope += $actual
        }
    }

    if ($moduleActiveInLsp -and $missingScope.Count -eq 0 -and $extraScope.Count -eq 0) {
        Write-Pass "LSPosed scope matches exact 8 UI-only packages with zero forbidden packages"
    } elseif ($moduleActiveInLsp) {
        if ($missingScope.Count -gt 0) {
            Add-Failure "Missing expected UI packages in LSPosed scope: $($missingScope -join ', ')"
        }
        if ($extraScope.Count -gt 0) {
            Add-Failure "Unexpected extra packages in LSPosed scope: $($extraScope -join ', ')"
        }
    }
} else {
    Add-WarningMsg "LSPosed config DB not found at $LspDbPath"
}

if (-not $moduleActiveInLsp) {
    Write-Host ""
    Write-Host "ACTION REQUIRED: Enable '$ModulePackage' in LSPosed Manager and verify only the 8 UI packages are checked:" -ForegroundColor Yellow
    $ExpectedScopePackages | ForEach-Object { Write-Host "  - $_" -ForegroundColor Yellow }
    if ($LaunchLspManagerIfInactive) {
        Write-Host "Launching LSPosed Manager via SECRET_CODE broadcast..."
        Invoke-AdbSu -ShellCmd "am broadcast -a android.telephony.action.SECRET_CODE -d android_secret_code://5776733 android" -IgnoreExitCode | Out-Null
    }
    if (-not $AllowUnactivated) {
        Add-Failure "Module is not active in LSPosed yet. Activate in LSPosed Manager and re-run verify-device.ps1 (or pass -AllowUnactivated)."
    }
}

# Launch MainActivity once so Companion UI smoke-checks and initializes /data/misc/*/prefs/
Write-Section "3. Companion UI Launch Smoke Check"
Invoke-Adb -Args @("shell", "am start -W -n $MainActivity") | Out-Null
Start-Sleep -Milliseconds 1200
$uiCap = Capture-DeviceScreenshot -FileName "00_companion_ui.png"
Write-Pass "Companion MainActivity launched and captured ($uiCap)"
# Force-stop companion UI so it cannot pop back to foreground when launcher restarts during matrix checks.
Invoke-Adb -Args @("shell", "am force-stop $ModulePackage") -IgnoreExitCode | Out-Null

# Save original device settings to restore unconditionally in finally {}
$origNightMode = (Invoke-Adb -Args @("shell", "settings get secure ui_night_mode") -IgnoreExitCode | Out-String).Trim()
$origDimIcon = (Invoke-Adb -Args @("shell", "settings get secure dimming_icon_at_darkui_mode") -IgnoreExitCode | Out-String).Trim()
$prefsXmlPath = Resolve-ModulePrefsXmlPath
Write-Host "Module LSPosed prefs path: $prefsXmlPath"
$prefsBackupLocal = Join-Path $OutputDir "backup_global_icons_config.xml"
$hadOriginalPrefs = $false

$prefsExists = (Invoke-AdbSu -ShellCmd "if [ -f '$prefsXmlPath' ]; then echo YES; else echo NO; fi" -IgnoreExitCode | Out-String).Trim()
if ($prefsExists -eq "YES") {
    $tmpBackupRemote = "/data/local/tmp/ogicons_prefs_bak.xml"
    Invoke-AdbSu -ShellCmd "cp '$prefsXmlPath' '$tmpBackupRemote' && chmod 644 '$tmpBackupRemote'" -IgnoreExitCode | Out-Null
    Invoke-Adb -Args @("pull", $tmpBackupRemote, $prefsBackupLocal) -IgnoreExitCode | Out-Null
    Invoke-Adb -Args @("shell", "rm -f $tmpBackupRemote") -IgnoreExitCode | Out-Null
    if (Test-Path $prefsBackupLocal) {
        $hadOriginalPrefs = $true
    }
}

try {
    if (-not $SkipMatrix) {
        Write-Section "4. Light vs Dark Invariance & Mode/Palette/Exclusion Matrix"

        # 4.1 Baseline: HYBRID + SYSTEM_DEFAULT + Light mode
        Write-ModuleConfigXml -RemoteXmlPath $prefsXmlPath -Enabled $true -IconMode "HYBRID" -PalettePreset "SYSTEM_DEFAULT" -ConfigVersion 101
        Invoke-Adb -Args @("shell", "cmd uimode night no") | Out-Null
        Invoke-Adb -Args @("shell", "settings delete secure dimming_icon_at_darkui_mode") -IgnoreExitCode | Out-Null
        Restart-LauncherAndWait

        $hybridLightPng = Capture-DeviceScreenshot -FileName "01_hybrid_light.png"
        $probeBmp = [System.Drawing.Bitmap]::FromFile($hybridLightPng)
        $screenW = $probeBmp.Width
        $screenH = $probeBmp.Height
        $probeBmp.Dispose()

        $regions = Get-IconInteriorBoxes -ScreenWidth $screenW -ScreenHeight $screenH
        $ruClockLabel = -join ([char[]]@(0x0427,0x0430,0x0441,0x044B))
        $staticRegions = New-Object System.Collections.Generic.List[hashtable]
        foreach ($r in $regions) {
            $lbl = [string]$r.Label
            if ($lbl -ne $ruClockLabel -and $lbl -ne "Clock") {
                $staticRegions.Add($r)
            }
        }
        if ($staticRegions.Count -lt 4) { $staticRegions = $regions }
        Write-Host "Inspecting $($regions.Count) Home Screen icon interior regions ($($staticRegions.Count) static for R3) (${screenW}x${screenH})"

        # 4.2 R3 HYBRID Light vs Dark + dimming_icon_at_darkui_mode=2
        Invoke-Adb -Args @("shell", "settings put secure dimming_icon_at_darkui_mode 2") | Out-Null
        Invoke-Adb -Args @("shell", "cmd uimode night yes") | Out-Null
        Restart-LauncherAndWait
        $hybridDarkPng = Capture-DeviceScreenshot -FileName "02_hybrid_dark_dim2.png"

        $cmpHybrid = Compare-BitmapRegions -ImagePathA $hybridLightPng -ImagePathB $hybridDarkPng -Regions $staticRegions
        Write-Host "HYBRID Light vs Dark+Dim2 -> MaxChannelDiff=$($cmpHybrid.OverallMaxDiff), RMSE=$($cmpHybrid.OverallRmse)"
        if ($cmpHybrid.OverallRmse -le 2.0 -and $cmpHybrid.OverallMaxDiff -le 8) {
            Write-Pass "R3 HYBRID Light vs Dark icon interior invariance verified (RMSE=$($cmpHybrid.OverallRmse))"
        } else {
            Add-Failure "R3 HYBRID Light vs Dark icon difference exceeded threshold (MaxDiff=$($cmpHybrid.OverallMaxDiff), RMSE=$($cmpHybrid.OverallRmse))"
        }

        # 4.3 FULL_MONOCHROME + SYSTEM_DEFAULT (Light vs Dark)
        Invoke-Adb -Args @("shell", "settings delete secure dimming_icon_at_darkui_mode") -IgnoreExitCode | Out-Null
        Invoke-Adb -Args @("shell", "cmd uimode night no") | Out-Null
        Write-ModuleConfigXml -RemoteXmlPath $prefsXmlPath -Enabled $true -IconMode "FULL_MONOCHROME" -PalettePreset "SYSTEM_DEFAULT" -ConfigVersion 102
        Restart-LauncherAndWait
        $fullLightPng = Capture-DeviceScreenshot -FileName "03_full_mono_light.png"

        $cmpHybridVsFull = Compare-BitmapRegions -ImagePathA $hybridLightPng -ImagePathB $fullLightPng -Regions $regions
        Write-Host "HYBRID vs FULL_MONOCHROME -> MaxChannelDiff=$($cmpHybridVsFull.OverallMaxDiff), RMSE=$($cmpHybridVsFull.OverallRmse)"
        if ($cmpHybridVsFull.OverallRmse -gt 1.0 -and $cmpHybridVsFull.OverallMaxDiff -ge 15) {
            Write-Pass "FULL_MONOCHROME visually updated system/Chinese/Play Store icons relative to HYBRID (RMSE=$($cmpHybridVsFull.OverallRmse), MaxDiff=$($cmpHybridVsFull.OverallMaxDiff))"
        } else {
            Add-Failure "HYBRID vs FULL_MONOCHROME showed insufficient icon delta on Home Screen (RMSE=$($cmpHybridVsFull.OverallRmse), MaxDiff=$($cmpHybridVsFull.OverallMaxDiff))"
        }

        # 4.3b Play Store (com.android.vending) Hybrid Mode Monochrome Check
        $playRegions = New-Object System.Collections.Generic.List[hashtable]
        foreach ($r in $regions) {
            if ([string]$r.Label -match "Play|Google Play|\u041C\u0430\u0440\u043A\u0435\u0442") {
                $playRegions.Add($r)
            }
        }
        if ($playRegions.Count -gt 0) {
            $cmpPlay = Compare-BitmapRegions -ImagePathA $hybridLightPng -ImagePathB $fullLightPng -Regions $playRegions
            $monoPlay = Test-RegionIsMonochrome -ImagePath $hybridLightPng -Region $playRegions[0] -ChromaThreshold 30 -MinHueCoherence 0.90 -MaxHueBuckets 2
            Write-Host "Play Store Hybrid check ('$($playRegions[0].Label)') -> vs FULL RMSE=$($cmpPlay.OverallRmse), MaxDiff=$($cmpPlay.OverallMaxDiff), HueCoherence=$($monoPlay.HueCoherence), HueBuckets=$($monoPlay.DistinctHueBuckets)"
            if ($cmpPlay.OverallRmse -le 5.0 -and $cmpPlay.OverallMaxDiff -le 25 -and $monoPlay.IsMonochrome) {
                Write-Pass "Play Store renders monochrome in HYBRID mode (RMSE=$($cmpPlay.OverallRmse), MaxDiff=$($cmpPlay.OverallMaxDiff), HueCoherence=$($monoPlay.HueCoherence), HueBuckets=$($monoPlay.DistinctHueBuckets))"
            } else {
                Add-Failure "Play Store was not monochrome in HYBRID mode (RMSE=$($cmpPlay.OverallRmse), MaxDiff=$($cmpPlay.OverallMaxDiff), HueCoherence=$($monoPlay.HueCoherence), HueBuckets=$($monoPlay.DistinctHueBuckets))"
            }
        } else {
            Add-Failure "Play Store icon region not found in Home Screen regions for HYBRID monochrome check"
        }

        Invoke-Adb -Args @("shell", "settings put secure dimming_icon_at_darkui_mode 2") | Out-Null
        Invoke-Adb -Args @("shell", "cmd uimode night yes") | Out-Null
        Restart-LauncherAndWait
        $fullDarkPng = Capture-DeviceScreenshot -FileName "04_full_mono_dark_dim2.png"

        $cmpFullDark = Compare-BitmapRegions -ImagePathA $fullLightPng -ImagePathB $fullDarkPng -Regions $staticRegions
        Write-Host "FULL_MONOCHROME Light vs Dark+Dim2 -> MaxChannelDiff=$($cmpFullDark.OverallMaxDiff), RMSE=$($cmpFullDark.OverallRmse)"
        if ($cmpFullDark.OverallRmse -le 2.0 -and $cmpFullDark.OverallMaxDiff -le 8) {
            Write-Pass "R3 FULL_MONOCHROME Light vs Dark icon interior invariance verified (RMSE=$($cmpFullDark.OverallRmse))"
        } else {
            Add-Failure "R3 FULL_MONOCHROME Light vs Dark icon difference exceeded threshold (MaxDiff=$($cmpFullDark.OverallMaxDiff), RMSE=$($cmpFullDark.OverallRmse))"
        }

        # Restore Light mode for palette & exclusion checks
        Invoke-Adb -Args @("shell", "settings delete secure dimming_icon_at_darkui_mode") -IgnoreExitCode | Out-Null
        Invoke-Adb -Args @("shell", "cmd uimode night no") | Out-Null

        # 4.4 MATERIAL_YOU palette assertion (non-zero delta vs SYSTEM_DEFAULT)
        Write-ModuleConfigXml -RemoteXmlPath $prefsXmlPath -Enabled $true -IconMode "FULL_MONOCHROME" -PalettePreset "MATERIAL_YOU" -ConfigVersion 103
        Restart-LauncherAndWait
        $matYouPng = Capture-DeviceScreenshot -FileName "05_palette_material_you.png"
        $cmpMatYou = Compare-BitmapRegions -ImagePathA $fullLightPng -ImagePathB $matYouPng -Regions $regions
        Write-Host "MATERIAL_YOU vs SYSTEM_DEFAULT -> MaxChannelDiff=$($cmpMatYou.OverallMaxDiff), RMSE=$($cmpMatYou.OverallRmse)"
        if ($cmpMatYou.OverallRmse -gt 1.0 -and $cmpMatYou.OverallMaxDiff -ge 10) {
            Write-Pass "MATERIAL_YOU palette changed icon colors vs SYSTEM_DEFAULT (RMSE=$($cmpMatYou.OverallRmse), MaxDiff=$($cmpMatYou.OverallMaxDiff))"
        } else {
            Add-Failure "MATERIAL_YOU palette did not produce expected icon color change vs SYSTEM_DEFAULT (RMSE=$($cmpMatYou.OverallRmse), MaxDiff=$($cmpMatYou.OverallMaxDiff))"
        }

        # 4.5 CUSTOM green palette (#FFE8F5E9 bg / #FF1B5E20 fg)
        $customBack = [Convert]::ToInt32("FFE8F5E9", 16)
        $customFore = [Convert]::ToInt32("FF1B5E20", 16)
        Write-ModuleConfigXml -RemoteXmlPath $prefsXmlPath -Enabled $true -IconMode "FULL_MONOCHROME" -PalettePreset "CUSTOM" -CustomBackColor $customBack -CustomForeColor $customFore -ConfigVersion 104
        Restart-LauncherAndWait
        $customPng = Capture-DeviceScreenshot -FileName "06_palette_custom_green.png"

        $bgMatch = Test-ImageContainsColor -ImagePath $customPng -Regions $regions -TargetR 0xE8 -TargetG 0xF5 -TargetB 0xE9 -Tolerance 20
        $fgMatch = Test-ImageContainsColor -ImagePath $customPng -Regions $regions -TargetR 0x1B -TargetG 0x5E -TargetB 0x20 -Tolerance 24
        Write-Host "CUSTOM green palette check -> bgMatches=$($bgMatch.MatchedPixels) (minDist=$($bgMatch.MinChannelDistance)), fgMatches=$($fgMatch.MatchedPixels) (minDist=$($fgMatch.MinChannelDistance))"
        if ($bgMatch.MatchedPixels -gt 0 -and $fgMatch.MatchedPixels -gt 0) {
            Write-Pass "CUSTOM palette (#FFE8F5E9 / #FF1B5E20) verified in icon pixels"
        } else {
            Add-Failure "CUSTOM palette colors (#FFE8F5E9 / #FF1B5E20) were not detected inside sampled Home Screen icons"
        }

        # 4.5b Dynamic Clock (Clock / Часы) Boundary Overflow Check (Starburst Regression)
        $clockRegions = New-Object System.Collections.Generic.List[hashtable]
        foreach ($r in $regions) {
            if ([string]$r.Label -eq "Clock" -or [string]$r.Label -eq $ruClockLabel) {
                $clockRegions.Add($r)
            }
        }
        if ($clockRegions.Count -gt 0) {
            $clockOverflow = Test-ClockBoundaryOverflow -CustomGreenImagePath $customPng -BaselineImagePath $hybridLightPng -ClockRegion $clockRegions[0]
            Write-Host "Clock boundary overflow check ('$($clockRegions[0].Label)') -> overflowPixels=$($clockOverflow.OverflowPixels) (fg=$($clockOverflow.FgGreenPixels), newBg=$($clockOverflow.NewBgGreenPixels), samples=$($clockOverflow.TotalSamples))"
            if ($clockOverflow.Verified) {
                Write-Pass "Dynamic Clock has zero starburst/green overflow outside squircle margins"
            } else {
                Add-Failure "Dynamic Clock overflowed outside squircle boundary ($($clockOverflow.OverflowPixels) green pixels in outer margins; $($clockOverflow.Reason))"
            }
        } else {
            Add-Failure "Clock / $ruClockLabel icon region not found in Home Screen regions for starburst regression check"
        }

        # 4.5c Multi-Surface Check: com.android.settings (Apps list) + com.vivo.recents
        Write-Host "Checking Multi-Surface monochrome rendering in com.android.settings & com.vivo.recents..."
        Invoke-Adb -Args @("shell", "am force-stop com.android.settings") -IgnoreExitCode | Out-Null
        Invoke-Adb -Args @("shell", "am start -W -a android.settings.MANAGE_ALL_APPLICATIONS_SETTINGS") -IgnoreExitCode | Out-Null
        Start-Sleep -Milliseconds 2500
        $settingsPng = Capture-DeviceScreenshot -FileName "06b_settings_apps_custom_green.png"
        $settingsFallback = @{
            Label = "settings_left_icons"
            X = [int]($screenW * 0.03)
            Y = [int]($screenH * 0.18)
            Width = [int]($screenW * 0.18)
            Height = [int]($screenH * 0.70)
        }
        $settingsRegions = Get-SurfaceIconRegions -DumpName "ui_dump_settings.xml" -PackageFilter "com.android.settings" -ScreenWidth $screenW -ScreenHeight $screenH -FallbackBox $settingsFallback
        $settingsFg = Test-ImageContainsColor -ImagePath $settingsPng -Regions $settingsRegions -TargetR 0x1B -TargetG 0x5E -TargetB 0x20 -Tolerance 28
        $settingsBg = Test-ImageContainsColor -ImagePath $settingsPng -Regions $settingsRegions -TargetR 0xE8 -TargetG 0xF5 -TargetB 0xE9 -Tolerance 24
        Write-Host "Settings Apps list custom green -> regions=$($settingsRegions.Count), bgMatches=$($settingsBg.MatchedPixels), fgMatches=$($settingsFg.MatchedPixels)"
        if ($settingsFg.MatchedPixels -gt 0 -and $settingsBg.MatchedPixels -gt 0) {
            Write-Pass "Multi-surface com.android.settings Apps list renders custom green monochrome icons"
        } else {
            Add-Failure "Multi-surface com.android.settings Apps list did not show custom green monochrome icon pixels (bg=$($settingsBg.MatchedPixels), fg=$($settingsFg.MatchedPixels))"
        }

        # Open Recents while Settings (and previously Launcher/Companion) is in recent tasks
        Invoke-Adb -Args @("shell", "input keyevent KEYCODE_HOME") -IgnoreExitCode | Out-Null
        Start-Sleep -Milliseconds 700
        Invoke-Adb -Args @("shell", "input keyevent KEYCODE_APP_SWITCH") -IgnoreExitCode | Out-Null
        Start-Sleep -Milliseconds 1800
        $recentsPng = Capture-DeviceScreenshot -FileName "06c_recents_custom_green.png"
        $recentsFallback = @{
            Label = "recents_task_icons"
            X = [int]($screenW * 0.08)
            Y = [int]($screenH * 0.12)
            Width = [int]($screenW * 0.84)
            Height = [int]($screenH * 0.72)
        }
        $recentsRegions = Get-SurfaceIconRegions -DumpName "ui_dump_recents.xml" -PackageFilter "com.vivo.recents" -ScreenWidth $screenW -ScreenHeight $screenH -FallbackBox $recentsFallback
        $recentsFg = Test-ImageContainsColor -ImagePath $recentsPng -Regions $recentsRegions -TargetR 0x1B -TargetG 0x5E -TargetB 0x20 -Tolerance 28
        $recentsBg = Test-ImageContainsColor -ImagePath $recentsPng -Regions $recentsRegions -TargetR 0xE8 -TargetG 0xF5 -TargetB 0xE9 -Tolerance 24
        Write-Host "Recents custom green -> regions=$($recentsRegions.Count), bgMatches=$($recentsBg.MatchedPixels), fgMatches=$($recentsFg.MatchedPixels)"
        if ($recentsFg.MatchedPixels -gt 0 -and $recentsBg.MatchedPixels -gt 0) {
            Write-Pass "Multi-surface com.vivo.recents renders custom green monochrome icons"
        } else {
            Add-Failure "Multi-surface com.vivo.recents did not show custom green monochrome icon pixels (bg=$($recentsBg.MatchedPixels), fg=$($recentsFg.MatchedPixels))"
        }

        Invoke-Adb -Args @("shell", "am force-stop com.android.settings") -IgnoreExitCode | Out-Null
        Return-ToHomeScreen

        # 4.6 Exclusion restoration assertion
        $exclCandidate = Resolve-ExclusionCandidate -Regions $regions
        if ($null -ne $exclCandidate) {
            $exclPkg = $exclCandidate.Package
            $exclHint = $exclCandidate.LabelHint
            Write-ModuleConfigXml -RemoteXmlPath $prefsXmlPath -Enabled $true -IconMode "FULL_MONOCHROME" -PalettePreset "CUSTOM" -CustomBackColor $customBack -CustomForeColor $customFore -ExcludedPackages @($exclPkg) -ConfigVersion 105
            Restart-LauncherAndWait
            $exclPng = Capture-DeviceScreenshot -FileName "07_excluded_$exclPkg.png"

            $targetRegions = $regions
            if (-not [string]::IsNullOrWhiteSpace($exclHint)) {
                $matchedReg = New-Object System.Collections.Generic.List[hashtable]
                foreach ($r in $regions) {
                    if ($r.Label -eq $exclHint) { $matchedReg.Add($r) }
                }
                if ($matchedReg.Count -gt 0) { $targetRegions = $matchedReg }
            }

            $cmpExcl = Compare-BitmapRegions -ImagePathA $customPng -ImagePathB $exclPng -Regions $targetRegions
            $exclGreenStill = Test-ImageContainsColor -ImagePath $exclPng -Regions $targetRegions -TargetR 0x1B -TargetG 0x5E -TargetB 0x20 -Tolerance 16
            $otherRegions = New-Object System.Collections.Generic.List[hashtable]
            foreach ($r in $regions) {
                if ([string]::IsNullOrWhiteSpace($exclHint) -or $r.Label -ne $exclHint) { $otherRegions.Add($r) }
            }
            $otherGreenStill = if ($otherRegions.Count -gt 0) {
                Test-ImageContainsColor -ImagePath $exclPng -Regions $otherRegions -TargetR 0x1B -TargetG 0x5E -TargetB 0x20 -Tolerance 24
            } else {
                [pscustomobject]@{ MatchedPixels = 1; MinChannelDistance = 0 }
            }

            Write-Host "Exclusion check ($exclPkg) -> MaxChannelDiff=$($cmpExcl.OverallMaxDiff), RMSE=$($cmpExcl.OverallRmse), excludedFgGreenPixels=$($exclGreenStill.MatchedPixels), otherFgGreenPixels=$($otherGreenStill.MatchedPixels)"
            if ($cmpExcl.OverallMaxDiff -ge 20 -and $cmpExcl.OverallRmse -ge 2.0 -and $otherGreenStill.MatchedPixels -gt 0) {
                Write-Pass "Exclusion restored original non-monochrome icon for $exclPkg while other icons stayed monochrome green"
            } else {
                Add-Failure "Exclusion check for $exclPkg did not show expected icon restoration vs monochrome green (MaxDiff=$($cmpExcl.OverallMaxDiff), RMSE=$($cmpExcl.OverallRmse), otherGreen=$($otherGreenStill.MatchedPixels))"
            }
        } else {
            Add-Failure "No TestExclusionPackage specified or auto-detected on device for exclusion restoration verification."
        }
    }
} finally {
    Write-Section "5. Restoring Original Device Theme & Module Config"
    try {
        if ($origNightMode -eq "2") {
            Invoke-Adb -Args @("shell", "cmd uimode night yes") -IgnoreExitCode | Out-Null
        } else {
            Invoke-Adb -Args @("shell", "cmd uimode night no") -IgnoreExitCode | Out-Null
        }

        if ([string]::IsNullOrWhiteSpace($origDimIcon) -or $origDimIcon -eq "null") {
            Invoke-Adb -Args @("shell", "settings delete secure dimming_icon_at_darkui_mode") -IgnoreExitCode | Out-Null
        } else {
            Invoke-Adb -Args @("shell", "settings put secure dimming_icon_at_darkui_mode $origDimIcon") -IgnoreExitCode | Out-Null
        }

        if ($hadOriginalPrefs) {
            $tmpRestore = "/data/local/tmp/ogicons_prefs_restore.xml"
            Invoke-Adb -Args @("push", $prefsBackupLocal, $tmpRestore) -IgnoreExitCode | Out-Null
            $dir = $prefsXmlPath.Substring(0, $prefsXmlPath.LastIndexOf('/'))
            $restoreCmd = @"
OWNER=`$(stat -c '%u:%g' '$dir' 2>/dev/null || stat -c '%u:%g' /data/data/$ModulePackage 2>/dev/null || echo '1000:1000')
CTX=`$(stat -c '%C' '$dir' 2>/dev/null || echo 'u:object_r:lsposed_file:s0')
cp '$tmpRestore' '$prefsXmlPath'
chown "`$OWNER" '$prefsXmlPath'
chmod 664 '$prefsXmlPath'
chcon "`$CTX" '$prefsXmlPath' 2>/dev/null || chcon u:object_r:lsposed_file:s0 '$prefsXmlPath' 2>/dev/null || true
rm -f '$tmpRestore'
"@
            Invoke-AdbSu -ShellCmd $restoreCmd -IgnoreExitCode | Out-Null
        } else {
            Write-ModuleConfigXml -RemoteXmlPath $prefsXmlPath -Enabled $true -IconMode "HYBRID" -PalettePreset "SYSTEM_DEFAULT" -ConfigVersion 1
        }
        Restart-LauncherAndWait
        Write-Host "Restored original UI night mode ($origNightMode) and module defaults."
    } catch {
        Add-WarningMsg "Error during state restoration: $($_.Exception.Message)"
    }
}

Write-Section "6. Logcat Crash & OGIcons Inspection"
$logPath = Join-Path $OutputDir "logcat_dump.txt"
$logLines = Invoke-AdbSu -ShellCmd "logcat -d -v time" -IgnoreExitCode
$logLines | Out-File -FilePath $logPath -Encoding UTF8

$ogLines = @($logLines | Where-Object { $_ -match "OGIcons" })
$ogPath = Join-Path $OutputDir "logcat_ogicons.txt"
$ogLines | Out-File -FilePath $ogPath -Encoding UTF8
Write-Host "Saved $($ogLines.Count) OGIcons log lines to $ogPath"

$fatalMatches = New-Object System.Collections.Generic.List[string]
$targetRegex = ($TargetUiProcesses | ForEach-Object { [regex]::Escape($_) }) -join "|"
$logTextLines = @($logLines)
for ($i = 0; $i -lt $logTextLines.Count; $i++) {
    $line = [string]$logTextLines[$i]
    if ($line -match "FATAL EXCEPTION|UnsatisfiedLinkError|NoSuchMethodError") {
        $windowEnd = [Math]::Min($logTextLines.Count - 1, $i + 8)
        $block = ($logTextLines[$i..$windowEnd] -join "`n")
        if ($block -match $targetRegex -or $line -match "OGIcons") {
            $fatalMatches.Add($line)
        }
    }
}

if ($fatalMatches.Count -eq 0) {
    Write-Pass "Zero FATAL EXCEPTION / UnsatisfiedLinkError / NoSuchMethodError in scoped UI processes or OGIcons"
} else {
    Add-Failure "Detected $($fatalMatches.Count) crash/linkage error(s) in logcat (see $logPath):`n$($fatalMatches -join "`n")"
}

$ogErrorLines = @($ogLines | Where-Object { $_ -match "\sE\s+OGIcons" })
if ($ogErrorLines.Count -gt 0) {
    Add-WarningMsg "Found $($ogErrorLines.Count) error-level OGIcons log entries; inspect $ogPath"
}

$sysServerPid = (Invoke-AdbSu -ShellCmd "pidof system_server" -IgnoreExitCode | Out-String).Trim()
$sysServerOgHits = @($ogLines | Where-Object {
    ($_ -match "system_server") -or
    ($_ -match "package[=:]\s*android\b") -or
    ((-not [string]::IsNullOrWhiteSpace($sysServerPid)) -and ($sysServerPid -match "^\d+$") -and ($_ -match "\(\s*$sysServerPid\)"))
})
if ($script:DbHasSystemScopeRow) {
    if ($script:ApkScopeExcludesSystemAndAndroid -and $sysServerOgHits.Count -eq 0) {
        Write-Pass "LSPosed 2.2.2 'system' row in modules_config.db confirmed benign (APK scope.list omits system/android AND logcat shows 0 OGIcons hooks in system_server)"
    } else {
        Add-Failure "modules_config.db has 'system' row and safety gate failed (ApkExcludes=$($script:ApkScopeExcludesSystemAndAndroid), sysServerOgHits=$($sysServerOgHits.Count))"
    }
} elseif ($sysServerOgHits.Count -eq 0) {
    Write-Pass "Zero OGIcons hooks in system_server"
} else {
    Add-Failure "Detected $($sysServerOgHits.Count) OGIcons log entries in system_server!"
}

Write-Section "Verification Summary"
Write-Host "Artifacts saved in: $OutputDir"
if ($Warnings.Count -gt 0) {
    Write-Host "Warnings ($($Warnings.Count)):" -ForegroundColor Yellow
    $Warnings | ForEach-Object { Write-Host "  - $_" -ForegroundColor Yellow }
}
if ($Failures.Count -gt 0) {
    Write-Host "Failures ($($Failures.Count)):" -ForegroundColor Red
    $Failures | ForEach-Object { Write-Host "  - $_" -ForegroundColor Red }
    exit 1
}

Write-Host "ALL CHECKS PASSED." -ForegroundColor Green
exit 0
