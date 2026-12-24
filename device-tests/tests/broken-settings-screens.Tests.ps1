# Offline: the device is a map of files, and any adb call that escapes the handlers throws.
Set-Item -Path Function:\global:adb -Value { throw "Unexpected adb invocation in offline Pester tests: $($args -join ' ')" }

try {
Describe 'Broken settings screens' {
    BeforeEach {
        . "$PSScriptRoot/../lib/device-test-common.ps1"
        . "$PSScriptRoot/../lib/broken-settings-screens.ps1"
        $script:original = '{"appRuleSnapshot":{"rules":[]},"name":"keep"}'
        $script:files = @{ 'files/datastore/settings.json' = $script:original }
        $script:methodOutput = $null
        $script:brokenAtStart = New-Object System.Collections.ArrayList
        $script:commandCount = 0
        $script:failFrom = [int]::MaxValue

        $script:BrokenSettingsStopTimeoutSeconds = 0
        $script:pids = ''
        $script:survivesKill = $false
        $script:truncateCopy = $false

        function Invoke-FakeDevice([string]$Command) {
            $script:commandCount++
            if ($script:commandCount -ge $script:failFrom) { throw 'device disconnected' }
            if ($Command -match '^run-as \S+ ls files$') {
                $names = @($script:files.Keys | Where-Object { $_ -match '^files/[^/]+$' } | ForEach-Object { $_.Substring(6) })
                return (@('datastore') + $names) -join "`n"
            }
            if ($Command -match '^run-as \S+ sha256sum (\S+)$') {
                $path = $Matches[1]
                if (-not $script:files.ContainsKey($path)) { return '' }
                $bytes = [System.Text.Encoding]::UTF8.GetBytes([string]$script:files[$path])
                $hash = [System.Security.Cryptography.SHA256]::Create().ComputeHash($bytes)
                return (($hash | ForEach-Object { $_.ToString('x2') }) -join '') + "  $path"
            }
            if ($Command -match '^run-as \S+ (cp|mv) (\S+) (\S+)$') {
                $verb = $Matches[1]; $from = $Matches[2]; $to = $Matches[3]
                if (-not $script:files.ContainsKey($from)) { throw "missing $from" }
                $script:files[$to] = $script:files[$from]
                if ($script:truncateCopy -and $to -like '*.partial') { $script:files[$to] = ([string]$script:files[$from]).Substring(0, 5) }
                if ($verb -eq 'mv') { $script:files.Remove($from) }
                return ''
            }
            if ($Command -match '^run-as \S+ rm (\S+)$') { $script:files.Remove($Matches[1]); return '' }
            if ($Command -match '^am kill ') { if (-not $script:survivesKill) { $script:pids = '' }; return '' }
            if ($Command -match '^pidof ') { return "$($script:pids)`npidof-done".Trim() }
            if ($Command -match '^settings get secure enabled_accessibility_services; echo (\S+)$') { return $Matches[1] }
            if ($Command -match '^pm path ') { return 'package:/data/app/test/base.apk' }
            if ($Command -match '-e brokenSettings true -e class (\S+)#(\S+) ') {
                $class = $Matches[1]; $method = $Matches[2]
                [void]$script:brokenAtStart.Add($script:files['files/datastore/settings.json'])
                if ($method -like 'mainScreen*') { $script:files['files/datastore/settings.json'] = '{}' }
                if ($script:methodOutput) { return (& $script:methodOutput $class $method) }
                return "INSTRUMENTATION_STATUS: class=$class`r`nINSTRUMENTATION_STATUS: test=$method`r`nINSTRUMENTATION_STATUS_CODE: 1`r`nINSTRUMENTATION_STATUS: class=$class`r`nINSTRUMENTATION_STATUS: test=$method`r`nINSTRUMENTATION_STATUS_CODE: 0`r`n`r`nOK (1 test)"
            }
            return ''
        }
        $script:DeviceTestShellHandler = { param($Command) Invoke-FakeDevice $Command }
        $script:DeviceTestShellOutputHandler = { param($Command) Invoke-FakeDevice $Command }
        $script:DeviceTestTempStringPushHandler = { param($Content, $RemotePath) $script:files[$RemotePath] = $Content }
        # Plain functions: a Pester 3 mock from BeforeEach does not outlive the first test here.
        $script:enabledServices = 'null'
        function Get-DeviceSecureSetting([string]$Name) { $script:enabledServices }
        function Write-Host {}
    }

    function Get-RunError {
        try { Invoke-BrokenSettingsScreens; return '' } catch { return $_.Exception.Message }
    }

    It 'starts each of the four methods over a broken file and leaves the original bytes' {
        Get-RunError | Should Be ''
        $script:brokenAtStart.Count | Should Be 4
        @($script:brokenAtStart | Where-Object { $_ -ceq '{"todoAwardLedger":5}' }).Count | Should Be 4
        $script:files['files/datastore/settings.json'] | Should BeExactly $script:original
        $script:files.ContainsKey('files/e2e-settings-backup.json') | Should Be $false
    }

    It 'fails a skipped method even though the runner prints OK' {
        $saved = [System.IO.File]::ReadAllText("$PSScriptRoot/fixtures/instrumentation-skipped.txt")
        $blocks = [regex]::Split($saved, '(?m)(?<=^INSTRUMENTATION_STATUS_CODE: -?\d+\r?\n)')
        $script:methodOutput = {
            param($class, $method)
            (@($blocks | Where-Object { $_ -match "test=$method\r?\n" }) -join '') + "`nOK (1 test)"
        }.GetNewClosure()
        Get-RunError | Should Match 'did not pass: mainScreenShowsNoContentUntilTheFileCanBeReadAgain, .*appPickerClosesInsteadOfCrashing'
        $script:files['files/datastore/settings.json'] | Should BeExactly $script:original
    }

    It 'fails a crashed method that reports no status code' {
        $script:methodOutput = { "INSTRUMENTATION_RESULT: shortMsg=Process crashed.`nINSTRUMENTATION_CODE: 0" }
        Get-RunError | Should Match 'did not pass'
        $script:files['files/datastore/settings.json'] | Should BeExactly $script:original
    }

    It 'restores a leftover backup before it takes a new one' {
        $script:files['files/e2e-settings-backup.json'] = $script:original
        $script:files['files/datastore/settings.json'] = '{"todoAwardLedger":5}'
        Get-RunError | Should Be ''
        $script:files['files/datastore/settings.json'] | Should BeExactly $script:original
        $script:files.ContainsKey('files/e2e-settings-backup.json') | Should Be $false
    }

    It 'gets the original back after the device is lost at any command and the run repeats' {
        Get-RunError | Out-Null
        $total = $script:commandCount
        $total -gt 20 | Should Be $true
        $lost = @()
        foreach ($k in 1..$total) {
            $script:files = @{ 'files/datastore/settings.json' = $script:original }
            $script:commandCount = 0
            $script:failFrom = $k
            Get-RunError | Out-Null
            $script:failFrom = [int]::MaxValue
            $secondError = Get-RunError
            if ($secondError -or $script:files['files/datastore/settings.json'] -cne $script:original -or
                $script:files.ContainsKey('files/e2e-settings-backup.json')) { $lost += "$k $secondError" }
        }
        ($lost -join '; ') | Should Be ''
    }

    It 'keeps the backup when the restored bytes differ' {
        $script:files['files/e2e-settings-backup.json'] = $script:original
        $script:files['files/datastore/settings.json'] = '{}'
        $script:DeviceTestShellHandler = { param($Command) if ($Command -notmatch ' cp ') { Invoke-FakeDevice $Command } }
        { Restore-DeviceSettingsBackup } | Should Throw 'differs from the backup'
        $script:files.ContainsKey('files/e2e-settings-backup.json') | Should Be $true
    }

    It 'does not touch the file while a Curbox process survives the kill' {
        $script:pids = '4321'
        $script:survivesKill = $true
        Get-RunError | Should Match "still running \(pidof: '4321"
        $script:files['files/datastore/settings.json'] | Should BeExactly $script:original
        $script:files.ContainsKey('files/e2e-settings-backup.json') | Should Be $false
    }

    It 'keeps the backup when a process survives the restore, and the next run restores it' {
        $script:files['files/e2e-settings-backup.json'] = $script:original
        $script:files['files/datastore/settings.json'] = '{"todoAwardLedger":5}'
        $script:pids = '4321'
        $script:survivesKill = $true
        Get-RunError | Should Match 'Run run-broken-settings-screens.ps1 again to restore it'
        $script:files['files/datastore/settings.json'] | Should BeExactly '{"todoAwardLedger":5}'
        $script:files['files/e2e-settings-backup.json'] | Should BeExactly $script:original

        $script:survivesKill = $false
        Get-RunError | Should Be ''
        $script:files['files/datastore/settings.json'] | Should BeExactly $script:original
    }

    It 'breaks nothing when the backup copy does not match the file' {
        $script:truncateCopy = $true
        Get-RunError | Should Match 'does not match'
        $script:brokenAtStart.Count | Should Be 0
        $script:files['files/datastore/settings.json'] | Should BeExactly $script:original
        $script:files.ContainsKey('files/e2e-settings-backup.json') | Should Be $false
    }

    It 'breaks nothing when settings.json is empty' {
        $script:files['files/datastore/settings.json'] = ''
        Get-RunError | Should Match 'is empty'
        $script:brokenAtStart.Count | Should Be 0
    }

    It 'says so when the backup disappears during the run' {
        $script:methodOutput = { $script:files.Remove('files/e2e-settings-backup.json'); '' }
        Get-RunError | Should Match 'is gone, so settings.json was not restored'
    }

    It 'does not break the file when the app files cannot be listed' {
        $script:DeviceTestShellOutputHandler = {
            param($Command) if ($Command -notmatch ' ls files$') { Invoke-FakeDevice $Command }
        }
        Get-RunError | Should Match 'Cannot list'
        $script:files['files/datastore/settings.json'] | Should BeExactly $script:original
    }

    It 'refuses while the Curbox accessibility service is enabled' {
        $script:enabledServices = 'neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService'
        Get-RunError | Should Match 'Disable the Curbox accessibility service'
        $script:commandCount | Should Be 0
    }

    It 'runs when the list of accessibility services is empty' {
        $script:enabledServices = ''
        Get-RunError | Should Be ''
        $script:brokenAtStart.Count | Should Be 4
    }

    It 'breaks nothing when a lost device makes the list look empty' {
        $script:enabledServices = ''
        $script:DeviceTestShellOutputHandler = { '' }
        Get-RunError | Should Match 'Cannot read enabled accessibility services'
        $script:files['files/datastore/settings.json'] | Should BeExactly $script:original
    }

    It 'names every test method of the class' {
        $source = Get-Content -Raw "$PSScriptRoot/../../app/src/androidTest/java/neth/iecal/curbox/ui/activity/SettingsUnreadableScreensTest.kt"
        $declared = @([regex]::Matches($source, '@Test\s+fun (\w+)') | ForEach-Object { $_.Groups[1].Value })
        (@($script:BrokenSettingsMethods | Sort-Object) -join ' ') | Should BeExactly (@($declared | Sort-Object) -join ' ')
    }
}
} finally {
    Remove-Item Function:\global:adb -ErrorAction SilentlyContinue
}
