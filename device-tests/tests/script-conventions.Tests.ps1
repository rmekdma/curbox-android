# Source scan only. The scanned scripts are parsed and never run, because running one drives a real device.

Describe 'Device script conventions' {
    $root = (Resolve-Path "$PSScriptRoot/..").Path

    $parsed = @(Get-ChildItem -LiteralPath $root -Filter '*.ps1' -File -Recurse | ForEach-Object {
        $tokens = $null
        $errors = $null
        $ast = [System.Management.Automation.Language.Parser]::ParseFile($_.FullName, [ref]$tokens, [ref]$errors)
        [pscustomobject]@{
            Name = $_.FullName.Substring($root.Length + 1).Replace('\', '/')
            Ast = $ast
            # Walked once; a FindAll per check and type made this file take far longer.
            Nodes = @($ast.FindAll({ $true }, $true))
            Errors = @($errors)
        }
    })
    $scenarios = @($parsed | Where-Object { $_.Name -like 'test-device-*.ps1' })

    function Find-Ast($Script, [type]$Type) {
        foreach ($node in $Script.Nodes) { if ($node -is $Type) { $node } }
    }

    function Test-Calls($Ast, [string]$Command) {
        $null -ne $Ast.Find({
            param($node) $node -is [System.Management.Automation.Language.CommandAst] -and $node.GetCommandName() -eq $Command
        }.GetNewClosure(), $true)
    }

    # The variables an assignment target writes. An index or member target only reads its variables.
    function Get-AssignedVariable($Target) {
        if ($Target -is [System.Management.Automation.Language.VariableExpressionAst]) { return $Target }
        if ($Target -is [System.Management.Automation.Language.AttributedExpressionAst]) { return Get-AssignedVariable $Target.Child }
        if ($Target -is [System.Management.Automation.Language.ArrayLiteralAst]) {
            $Target.Elements | ForEach-Object { Get-AssignedVariable $_ }
        }
    }

    It 'finds scripts to scan and all of them parse' {
        $scenarios.Count | Should BeGreaterThan 0
        (@($parsed | Where-Object { $_.Errors.Count -gt 0 } | ForEach-Object { "$($_.Name): $($_.Errors[0].Message)" }) -join "`n") | Should BeNullOrEmpty
    }

    It 'never declares or assigns the read only PID variable' {
        $found = foreach ($script in $parsed) {
            $written = @()
            $written += Find-Ast $script ([System.Management.Automation.Language.ParameterAst]) | ForEach-Object { $_.Name }
            $written += Find-Ast $script ([System.Management.Automation.Language.ForEachStatementAst]) | ForEach-Object { $_.Variable }
            $written += Find-Ast $script ([System.Management.Automation.Language.AssignmentStatementAst]) | ForEach-Object { Get-AssignedVariable $_.Left }
            $written | Where-Object { ($_.VariablePath.UserPath -replace '^\w+:', '') -eq 'PID' } | ForEach-Object {
                "$($script.Name):$($_.Extent.StartLineNumber) writes `$PID, the PowerShell host process id. Use `$TargetPid or `$ServicePid."
            }
        }
        ($found -join "`n") | Should BeNullOrEmpty
    }

    It 'stops on errors, loads the common harness, and checks for a device in every scenario' {
        $found = foreach ($script in $scenarios) {
            $stops = @($script.Ast.EndBlock.Statements | Where-Object {
                $_ -is [System.Management.Automation.Language.AssignmentStatementAst] -and
                $_.Left.Extent.Text -eq '$ErrorActionPreference' -and
                $_.Right.Extent.Text -match '^["'']Stop["'']$'
            }).Count -gt 0
            if (-not $stops) { "$($script.Name): add a top level `$ErrorActionPreference = `"Stop`"." }

            $loads = @(Find-Ast $script ([System.Management.Automation.Language.CommandAst]) | Where-Object {
                $_.InvocationOperator -eq 'Dot' -and $_.Extent.Text -match 'lib[/\\]device-test-common\.ps1'
            }).Count -gt 0
            if (-not $loads) { "$($script.Name): add . `"`$PSScriptRoot/lib/device-test-common.ps1`"." }

            if (-not (Test-Calls $script.Ast 'Assert-AdbDevice')) { "$($script.Name): call Assert-AdbDevice before touching the device." }
        }
        ($found -join "`n") | Should BeNullOrEmpty
    }

    It 'backs up settings and tears every scenario down with Complete-DeviceTest in a finally block' {
        $found = foreach ($script in $scenarios) {
            if (-not (Test-Calls $script.Ast 'Backup-DeviceSettings')) {
                "$($script.Name): call Backup-DeviceSettings before changing settings. Complete-DeviceTest restores only a backup that Backup-DeviceSettings made in the same run."
            }
            $tornDown = @(Find-Ast $script ([System.Management.Automation.Language.TryStatementAst]) |
                Where-Object { $_.Finally -and (Test-Calls $_.Finally 'Complete-DeviceTest') }).Count -gt 0
            if (-not $tornDown) {
                "$($script.Name): call Complete-DeviceTest in a finally block. It restores settings, clears test overrides, stops the apps, and goes Home."
            }
        }
        ($found -join "`n") | Should BeNullOrEmpty
    }

    It 'keeps the device awake in every scenario that needs the screen' {
        # deep-sleep measures a sleeping device, so a wake lock would defeat it.
        $sleeps = @('test-device-deep-sleep.ps1')
        $found = foreach ($script in ($scenarios | Where-Object { $sleeps -notcontains $_.Name })) {
            $wakes = @(Find-Ast $script ([System.Management.Automation.Language.CommandAst]) | Where-Object {
                $_.GetCommandName() -eq 'Set-DeviceAwake' -and $_.Extent.Text -notmatch '\$false'
            }).Count -gt 0
            if (-not $wakes) { "$($script.Name): call Set-DeviceAwake `$true. Complete-DeviceTest releases it." }
        }
        ($found -join "`n") | Should BeNullOrEmpty
    }

    It 'touches the app data store only through the harness' {
        $found = foreach ($script in ($parsed | Where-Object { $_.Name -notmatch '^(lib|tests)/' })) {
            $strings = @(Find-Ast $script ([System.Management.Automation.Language.StringConstantExpressionAst]))
            $strings += @(Find-Ast $script ([System.Management.Automation.Language.ExpandableStringExpressionAst]))
            $strings | Where-Object { $_.Value -match 'files/datastore' } | ForEach-Object {
                "$($script.Name):$($_.Extent.StartLineNumber) uses files/datastore directly. Read with Get-DeviceSettings -AsObject; write with Set-DeviceSettingsFields, Restore-DeviceSettings, or another lib/ helper."
            }
        }
        ($found -join "`n") | Should BeNullOrEmpty
    }

    # Pester 3.4.0 reads Contain as "this file contains", so "Should Not Contain" on an array element can pass without testing anything.
    It 'does not use Should Contain in harness tests' {
        $found = foreach ($script in ($parsed | Where-Object { $_.Name -like 'tests/*' })) {
            Find-Ast $script ([System.Management.Automation.Language.CommandAst]) | Where-Object {
                $_.GetCommandName() -eq 'Should' -and
                (@($_.CommandElements | Select-Object -Skip 1 -First 2 | ForEach-Object { $_.Extent.Text }) -match '^Contain(Exactly)?$')
            } | ForEach-Object {
                "$($script.Name):$($_.Extent.StartLineNumber) uses Should Contain. For arrays use (`$array -contains `$item) | Should Be `$true; for file text use (Get-Content -Raw `$path) -match."
            }
        }
        ($found -join "`n") | Should BeNullOrEmpty
    }
}
