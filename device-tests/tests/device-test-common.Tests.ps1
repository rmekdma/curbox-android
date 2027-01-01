# Tests for device-test-common.ps1 functions

# Run the harness tests in an offline command scope. Remove every adb.exe search
# directory from this Pester process before loading the helpers, then shadow adb
# with a throwing function in the test script scope. Restore the caller's command
# environment when this test file finishes.
$script:OfflineAdbOriginalPath = $env:PATH
$script:OfflineAdbHadGlobalFunction = Test-Path Function:\global:adb
$script:OfflineAdbGlobalFunction = if ($script:OfflineAdbHadGlobalFunction) {
    (Get-Item Function:\global:adb).ScriptBlock
} else { $null }
$script:OfflineAdbHadScriptFunction = Test-Path Function:\adb
$script:OfflineAdbScriptFunction = if ($script:OfflineAdbHadScriptFunction) {
    (Get-Item Function:\adb).ScriptBlock
} else { $null }
$script:OfflineAdbHadGlobalCounter = Test-Path Variable:\global:DeviceTestUnexpectedAdbCalls
$script:OfflineAdbGlobalCounter = if ($script:OfflineAdbHadGlobalCounter) {
    $global:DeviceTestUnexpectedAdbCalls
} else { $null }
$adbDirectories = @(Get-Command adb.exe -All -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandType -eq "Application" -and $_.Source } |
    ForEach-Object { Split-Path $_.Source -Parent } |
    Select-Object -Unique)
$pathEntries = @($env:PATH -split [regex]::Escape([string][System.IO.Path]::PathSeparator) |
    Where-Object { $_ -and ($adbDirectories -notcontains $_) })
$env:PATH = $pathEntries -join [System.IO.Path]::PathSeparator
$global:DeviceTestUnexpectedAdbCalls = 0
$offlineAdbStub = {
    $global:DeviceTestUnexpectedAdbCalls++
    throw "Unexpected adb invocation in offline Pester tests: $($args -join ' ')"
}
Set-Item -Path Function:\global:adb -Value $offlineAdbStub -Force
Set-Item -Path Function:\adb -Value $offlineAdbStub -Force

try {
Describe "Device Test Common Helpers" {
    BeforeEach {
        if (Test-Path "$PSScriptRoot/../lib/device-test-common.ps1") {
            . "$PSScriptRoot/../lib/device-test-common.ps1"
        }
        $global:DeviceTestUnexpectedAdbCalls = 0
        $ErrorActionPreference = "Continue"
    }
    Context "Activity task state parsing" {
        It "reads each activity state from its own history record" {
            $dump = @'
ACTIVITY MANAGER ACTIVITIES (dumpsys activity activities)
  * Task{abc #3567}
    * Hist  #1: ActivityRecord{111 u0 neth.iecal.curbox.debug/neth.iecal.curbox.api.ApiPermissionActivity t3567}
      state=RESUMED stopped=false
    * Hist  #0: ActivityRecord{222 u0 neth.iecal.curbox.debug/.ui.activity.GuardianApprovalActivity t3567}
      state=PAUSED stopped=false
'@
            $guardian = Get-ActivityTaskStateFromDump $dump 'neth.iecal.curbox.debug' 'neth.iecal.curbox.ui.activity.GuardianApprovalActivity'
            $permission = Get-ActivityTaskStateFromDump $dump 'neth.iecal.curbox.debug' 'neth.iecal.curbox.api.ApiPermissionActivity'
            $guardian.TaskId | Should Be '3567'
            $guardian.State | Should Be 'PAUSED'
            $permission.TaskId | Should Be '3567'
            $permission.State | Should Be 'RESUMED'
        }
        It "reads Android 16 activity records with wrapped extra fields" {
            $dump = @'
  * Task{abc #3567}
    * Hist  #1: ActivityRecord{111 u0 neth.iecal.curbox.debug/neth.iecal.curbox.api.ApiPermissionActivity t3567, isEmbedded=true}
      state=RESUMED stopped=false
    * Hist  #0: ActivityRecord{222 u0 neth.iecal.curbox.debug/neth.iecal.curbox.ui.activity.GuardianApprovalActivity t3567,
 isEmbedded=false}
      state=PAUSED stopped=false
'@
            $guardian = Get-ActivityTaskStateFromDump $dump 'neth.iecal.curbox.debug' 'neth.iecal.curbox.ui.activity.GuardianApprovalActivity'
            $permission = Get-ActivityTaskStateFromDump $dump 'neth.iecal.curbox.debug' 'neth.iecal.curbox.api.ApiPermissionActivity'
            $guardian.TaskId | Should Be '3567'
            $guardian.State | Should Be 'PAUSED'
            $permission.TaskId | Should Be '3567'
            $permission.State | Should Be 'RESUMED'
        }
        It "rejects absent, truncated, and unheaded activity records" {
            $name = 'neth.iecal.curbox.ui.activity.GuardianApprovalActivity'
            $package = 'neth.iecal.curbox.debug'
            $truncated = "* Hist  #0: ActivityRecord{222 u0 $package/.ui.activity.GuardianApprovalActivity t3567}`n* Task{other #2}`n state=RESUMED"
            (Get-ActivityTaskStateFromDump ($truncated.Replace('t3567}', 't3567,')) $package $name) | Should BeNullOrEmpty
            (Get-ActivityTaskStateFromDump $truncated $package $name) | Should BeNullOrEmpty
            (Get-ActivityTaskStateFromDump 'state=RESUMED' $package $name) | Should BeNullOrEmpty
            (Get-ActivityTaskStateFromDump "ActivityRecord{222 u0 $package/.ui.activity.GuardianApprovalActivity t3567}`nstate=RESUMED" $package $name) | Should BeNullOrEmpty
        }
    }
    AfterEach {
        if ($global:DeviceTestUnexpectedAdbCalls -gt 0) {
            throw "A helper attempted adb during the offline Pester suite."
        }
    }

    Context "Get-TestGrantInputState" {
        It "accepts empty fields and Android hint labels" {
            $ui = '<hierarchy><node resource-id="neth.iecal.curbox.debug:id/additional_minutes_input" text="Additional minutes"/><node resource-id="neth.iecal.curbox.debug:id/total_minutes_input" text=""/></hierarchy>'
            (Get-TestGrantInputState -Xml $ui).Reset | Should Be $true
        }
        It "rejects stale numeric values in either field" {
            foreach ($name in @('additional_minutes_input', 'total_minutes_input')) {
                $other = if ($name -eq 'additional_minutes_input') { 'total_minutes_input' } else { 'additional_minutes_input' }
                $ui = "<hierarchy><node resource-id='neth.iecal.curbox.debug:id/$name' text='15'/><node resource-id='neth.iecal.curbox.debug:id/$other' text=''/></hierarchy>"
                (Get-TestGrantInputState -Xml $ui).Reset | Should Be $false
            }
        }
        It "rejects missing fields and malformed XML" {
            (Get-TestGrantInputState -Xml '<hierarchy/>').Reset | Should Be $false
            (Get-TestGrantInputState -Xml '<hierarchy>').Reset | Should Be $false
        }
    }

    Context "New-GuardianPinAuthConfig" {
        It "generates valid salt, verifier, iterations, and algorithm" {
            $auth = New-GuardianPinAuthConfig -Pin "1234" -Iterations 120000
            $auth.kdfAlgorithm | Should Be "PBKDF2WithHmacSHA256"
            $auth.kdfIterations | Should Be 120000
            $auth.passwordSalt | Should Not BeNullOrEmpty
            $auth.passwordVerifier | Should Not BeNullOrEmpty

            $saltBytes = [Convert]::FromBase64String($auth.passwordSalt)
            $saltBytes.Length | Should Be 16

            $verifierBytes = [Convert]::FromBase64String($auth.passwordVerifier)
            $verifierBytes.Length | Should Be 32
        }

        It "derives expected verifier for known test vector" {
            # Test vector with fixed salt
            $knownSaltBase64 = "AAAAAAAAAAAAAAAAAAAAAA=="
            $saltBytes = [Convert]::FromBase64String($knownSaltBase64)
            $auth = New-GuardianPinAuthConfig -Pin "testPassword" -SaltBytes $saltBytes -Iterations 120000
            $auth.passwordSalt | Should Be $knownSaltBase64
            $auth.passwordVerifier | Should Be "Vd4Oa0aOG4PYq/SdAgBMY1k3uUUooXgp1hRcz81uijs="
        }
    }

    Context "Offline adb guard" {
        It "blocks any unexpected device command in the Pester process" {
            $adbFunction = Get-Command adb -CommandType Function -ErrorAction SilentlyContinue
            $adbFunction | Should Not BeNullOrEmpty
            $adbFunction.ScriptBlock.ToString() | Should Match "Unexpected adb invocation in offline Pester tests"
            (Get-Command adb.exe -ErrorAction SilentlyContinue) | Should Be $null
        }
    }

    Context "Test-GuardianAuthConfig" {
        It "returns true for configured auth config" {
            $auth = New-GuardianPinAuthConfig -Pin "1234"
            (Test-GuardianAuthConfig -SettingsOrAuth $auth) | Should Be $true
        }

        It "returns true for settings object containing configured guardianAuthConfig" {
            $auth = New-GuardianPinAuthConfig -Pin "1234"
            $settings = [PSCustomObject]@{
                guardianAuthConfig = $auth
            }
            (Test-GuardianAuthConfig -SettingsOrAuth $settings) | Should Be $true
        }

        It "returns false for empty or unconfigured auth config" {
            $emptyAuth = New-GuardianPinAuthConfig -Pin ""
            (Test-GuardianAuthConfig -SettingsOrAuth $emptyAuth) | Should Be $false
        }

        It "returns false for null" {
            (Test-GuardianAuthConfig -SettingsOrAuth $null) | Should Be $false
        }
    }

    Context "Test-GuardianAuthConfig on stored settings JSON" {
        It "detects a stored password although the JSON has no isConfigured field" {
            $stored = '{"guardianAuthConfig":{"passwordSalt":"c2FsdA==","passwordVerifier":"dmVyaWZpZXI=","kdfAlgorithm":"PBKDF2WithHmacSHA256","kdfIterations":120000}}' | ConvertFrom-Json
            (Test-GuardianAuthConfig -SettingsOrAuth $stored) | Should Be $true
        }

        It "treats the default stored config as not configured" {
            $stored = '{"guardianAuthConfig":{"passwordSalt":"","passwordVerifier":"","kdfAlgorithm":"PBKDF2WithHmacSHA256","kdfIterations":120000}}' | ConvertFrom-Json
            (Test-GuardianAuthConfig -SettingsOrAuth $stored) | Should Be $false
        }
    }

    Context "Device test baseline" {
        $dirty = @'
{
  "useDayResetHour": 4,
  "guardianAuthConfig": {"passwordSalt":"c2FsdA==","passwordVerifier":"dmVyaWZpZXI=","kdfAlgorithm":"PBKDF2WithHmacSHA256","kdfIterations":120000},
  "appRuleSnapshot": {"appGroups":[{"id":"g1"}],"appRules":[{"id":"r1"}]},
  "appRuleOverrideState": {"useDayId":"2026-12-09","useDayGenerationStartedAtMs":5,"grants":[{"ruleId":"r1"}],"skips":[{"ruleId":"r1"}]},
  "appRuleRolloverState": {"pools":{"r1":{"ruleId":"r1","accumulatedMinutes":0}}},
  "manualFocusGroups": [{"groupId":"f1"}],
  "activeManualFocusGroupId": {"first":"f1","second":9999999999999},
  "settingsChangeDelayConfig2": {"isEnabled":true,"delayMinutes":5,"requireTamperProtectionOff":false,
    "pendingChanges":[{"field":"APP_RULES","newValueJson":"{}"},{"field":"BLOCKED_KEYWORDS","newValueJson":"[]"}]}
}
'@

        It "reports every kind of leftover in a polluted settings object" {
            $text = (Get-DeviceTestBaselineViolations ($dirty | ConvertFrom-Json)) -join "|"
            ($text -match "guardian password") | Should Be $true
            ($text -match "1 rule") | Should Be $true
            ($text -match "1 group") | Should Be $true
            ($text -match "1 grant") | Should Be $true
            ($text -match "1 skip") | Should Be $true
            ($text -match "1 pool") | Should Be $true
            ($text -match "APP_RULES") | Should Be $true
            ($text -match "manualFocusGroups has 1") | Should Be $true
            ($text -match "focus mode is on") | Should Be $true
        }

        It "reports each pollution on its own" {
            $auth = '{"guardianAuthConfig":{"passwordSalt":"","passwordVerifier":"x"}}' | ConvertFrom-Json
            @(Get-DeviceTestBaselineViolations $auth).Count | Should Be 1
            $rule = '{"appRuleSnapshot":{"appGroups":[],"appRules":[{"id":"r"}]}}' | ConvertFrom-Json
            @(Get-DeviceTestBaselineViolations $rule).Count | Should Be 1
            $focusGroup = '{"manualFocusGroups":[{"groupId":"f"}],"activeManualFocusGroupId":{"second":0}}' | ConvertFrom-Json
            @(Get-DeviceTestBaselineViolations $focusGroup).Count | Should Be 1
            $focusOn = '{"manualFocusGroups":[],"activeManualFocusGroupId":{"first":"f","second":1}}' | ConvertFrom-Json
            @(Get-DeviceTestBaselineViolations $focusOn).Count | Should Be 1
        }

        It "accepts the default settings and ignores unrelated pending changes" {
            $clean = @'
{"guardianAuthConfig":{"passwordSalt":"","passwordVerifier":""},"appRuleSnapshot":{"appGroups":[],"appRules":[]},
 "appRuleOverrideState":{"grants":[],"skips":[]},"appRuleRolloverState":{"pools":{}},
 "manualFocusGroups":[],"activeManualFocusGroupId":{"second":0},
 "settingsChangeDelayConfig2":{"pendingChanges":[{"field":"BLOCKED_KEYWORDS"}]}}
'@
            @(Get-DeviceTestBaselineViolations ($clean | ConvertFrom-Json)).Count | Should Be 0
        }

        It "fails on missing settings instead of passing as clean" {
            @(Get-DeviceTestBaselineViolations $null).Count | Should Be 1
        }

        It "produces fields that leave no violations once applied" {
            $settings = $dirty | ConvertFrom-Json
            $fields = Get-DeviceTestBaselineFields $settings
            $applied = $dirty | ConvertFrom-Json
            foreach ($name in $fields.Keys) { $applied.$name = ($fields[$name] | ConvertTo-Json -Depth 25 | ConvertFrom-Json) }
            @(Get-DeviceTestBaselineViolations $applied).Count | Should Be 0
        }

        It "keeps unrelated fields and non-rule pending changes untouched" {
            $fields = Get-DeviceTestBaselineFields ($dirty | ConvertFrom-Json)
            ($fields.Keys -contains "useDayResetHour") | Should Be $false
            $pending = @($fields['settingsChangeDelayConfig2'].pendingChanges)
            $pending.Count | Should Be 1
            $pending[0].field | Should Be "BLOCKED_KEYWORDS"
            $fields['settingsChangeDelayConfig2'].delayMinutes | Should Be 5
        }

        It "does not touch the delay config when no rule change is pending" {
            $fields = Get-DeviceTestBaselineFields ('{"settingsChangeDelayConfig2":{"pendingChanges":[]}}' | ConvertFrom-Json)
            ($fields.Keys -contains "settingsChangeDelayConfig2") | Should Be $false
        }

        It "serializes empty collections as JSON arrays and objects" {
            $json = ConvertTo-Json -InputObject (Get-DeviceTestBaselineFields $null) -Depth 25 -Compress
            ($json -match '"appRules":\[\]') | Should Be $true
            ($json -match '"grants":\[\]') | Should Be $true
            ($json -match '"pools":\{\}') | Should Be $true
        }
    }

    Context "Get-NodeBounds" {
        It "parses node bounds correctly from xml" {
            $xml = '<node text="Confirm" bounds="[100,200][300,400]"/>'
            $bounds = Get-NodeBounds -Xml $xml -Pattern 'text="Confirm"'
            $bounds.Found | Should Be $true
            $bounds.X | Should Be 200
            $bounds.Y | Should Be 300
            $bounds.X1 | Should Be 100
            $bounds.Y1 | Should Be 200
            $bounds.X2 | Should Be 300
            $bounds.Y2 | Should Be 400
        }

        It "returns Found = false when pattern does not match" {
            $xml = '<node text="Cancel" bounds="[100,200][300,400]"/>'
            $bounds = Get-NodeBounds -Xml $xml -Pattern 'text="NonExistent"'
            $bounds.Found | Should Be $false
        }
    }

    Context "Get-ContributorAppIcons" {
        $area = 'resource-id="neth.iecal.curbox.debug:id/approval_contributor_app_groups"'
        $icon = '<node class="android.widget.ImageView" content-desc="{0}" bounds="[{1},200][{2},300]" />'

        It "finds the icon of a single group by its place, not by its name" {
            $xml = "<hierarchy><node class=`"android.widget.ImageView`" bounds=`"[0,0][10,10]`" /><node $area><node class=`"android.view.ViewGroup`">$($icon -f 'Reader', 100, 200)</node></node></hierarchy>"
            $icons = @(Get-ContributorAppIcons -Xml $xml)
            $icons.Count | Should Be 1
            $icons[0].Label | Should Be 'Reader'
            $icons[0].X | Should Be 150
            $icons[0].Y | Should Be 250
        }

        It "finds the icons of every group box" {
            $boxes = ($icon -f 'Reader', 100, 200), ($icon -f 'Math', 300, 400) | ForEach-Object { "<node class=`"android.view.ViewGroup`">$_</node>" }
            $icons = @(Get-ContributorAppIcons -Xml "<hierarchy><node $area>$($boxes -join '')</node></hierarchy>")
            ($icons.Label -join ',') | Should Be 'Reader,Math'
        }

        It "finds nothing without the icon area or without a readable dump" {
            @(Get-ContributorAppIcons -Xml "<hierarchy>$($icon -f 'Reader', 100, 200)</hierarchy>").Count | Should Be 0
            @(Get-ContributorAppIcons -Xml '').Count | Should Be 0
        }
    }

    Context "Tap-TestRulePicker" {
        It "taps the exposed dropdown end icon instead of the field center" {
            $script:tapCommands = @()
            $script:DeviceTestShellHandler = { param($command) $script:tapCommands += $command }
            $xml = '<hierarchy><node resource-id="neth.iecal.curbox.debug:id/rule_picker" bounds="[100,200][900,280]" /></hierarchy>'

            (Tap-TestRulePicker -Xml $xml) | Should Be $true
            $script:tapCommands.Count | Should Be 1
            $script:tapCommands[0] | Should Be "input tap 852 240"
        }

        It "returns false when the picker is not present" {
            $script:DeviceTestShellHandler = { param($command) throw "Unexpected shell command: $command" }
            (Tap-TestRulePicker -Xml '<hierarchy />') | Should Be $false
        }
    }

    Context "Rule picker popup automation" {
        BeforeEach {
            $script:pickerWindowDump = @'
Window #8 Window{a8b1ec1 u0 PopupWindow:9e367db}:
  mParentWindow=Window{af23a46 u0 neth.iecal.curbox.debug/neth.iecal.curbox.ui.activity.FragmentActivity}
  mHasSurface=true isReadyForDisplay()=true mWindowRemovalAllowed=false
  Frames: parent=[120,318][1079,1548] display=[-100000,-100000][100000,100000] frame=[228,844][971,1204] last=[228,844][971,1204] insetsChanged=false
  isVisible=true
Window #9 Window{af23a46 u0 neth.iecal.curbox.debug/neth.iecal.curbox.ui.activity.FragmentActivity}:
mCurrentFocus=Window{af23a46 u0 neth.iecal.curbox.debug/neth.iecal.curbox.ui.activity.FragmentActivity}
'@
        }

        It "reads the selected label from the picker field" {
            $xml = '<hierarchy><node resource-id="neth.iecal.curbox.debug:id/rule_picker" text="UsageRule" /></hierarchy>'
            (Get-TestRulePickerLabel -Xml $xml) | Should Be "UsageRule"
        }

        It "uses a visible Curbox popup window frame rather than guessed screen coordinates" {
            $bounds = Get-TestRulePickerPopupBounds -WindowDump $script:pickerWindowDump
            $bounds.Found | Should Be $true
            $bounds.X1 | Should Be 228
            $bounds.Y1 | Should Be 844
            $bounds.X2 | Should Be 971
            $bounds.Y2 | Should Be 1204

            $point = Get-TestRulePickerRowTapPoint -PopupBounds $bounds -CandidateIndex 1 -CandidateCount 3
            $point.Found | Should Be $true
            $point.X | Should Be 599
            $point.Y | Should Be 1024
        }

        It "requires a visible Curbox popup while accepting the windows-only dump without focus metadata" {
            $hiddenDump = $script:pickerWindowDump -replace 'isVisible=true', 'isVisible=false'
            (Get-TestRulePickerPopupBounds -WindowDump $hiddenDump).Found | Should Be $false
            $unrelatedDump = $script:pickerWindowDump -replace 'mParentWindow=.*neth.iecal.curbox.debug/', 'mParentWindow=Window{af23a46 u0 com.example.other/SomeActivity}'
            (Get-TestRulePickerPopupBounds -WindowDump $unrelatedDump).Found | Should Be $false
            $windowsOnlyDump = $script:pickerWindowDump -replace '(?m)^mCurrentFocus=.*$', ''
            (Get-TestRulePickerPopupBounds -WindowDump $windowsOnlyDump).Found | Should Be $true
            (Get-TestRulePickerPopupBounds -WindowDump 'Window #1 Window{PopupWindow:test}').Found | Should Be $false
        }

        It "taps a row from the current popup geometry and row count" {
            $script:DeviceTestShellOutputHandler = { param($command) $script:pickerWindowDump }
            $script:pickerTapCommands = @()
            $script:DeviceTestShellHandler = { param($command) $script:pickerTapCommands += $command }

            (Tap-TestRulePickerRow -CandidateIndex 1 -CandidateCount 3) | Should Be $true
            $script:pickerTapCommands.Count | Should Be 1
            $script:pickerTapCommands[0] | Should Be "input tap 599 1024"
        }

        It "discovers picker candidates by selecting each popup row" {
            $script:DeviceTestShellOutputHandler = { param($command) $script:pickerWindowDump }
            $script:pickerTapCommands = @()
            $script:DeviceTestShellHandler = { param($command) $script:pickerTapCommands += $command }
            $script:pickerUiResults = @(
                '<hierarchy><node resource-id="neth.iecal.curbox.debug:id/rule_picker" text="BlockingRule" bounds="[228,713][971,842]" /></hierarchy>',
                '<hierarchy><node resource-id="neth.iecal.curbox.debug:id/rule_picker" text="UsageRule" bounds="[228,713][971,842]" /></hierarchy>',
                '<hierarchy><node resource-id="neth.iecal.curbox.debug:id/rule_picker" text="FutureRule" bounds="[228,713][971,842]" /></hierarchy>'
            )
            $script:pickerUiIndex = 0
            $script:DeviceTestUiWaitHandler = {
                param($pattern, $timeout)
                $result = $script:pickerUiResults[$script:pickerUiIndex]
                $script:pickerUiIndex++
                return $result
            }
            $initialUi = '<hierarchy><node resource-id="neth.iecal.curbox.debug:id/rule_picker" text="BlockingRule" bounds="[228,713][971,842]" /></hierarchy>'

            $result = Get-TestRulePickerOptions -CurrentUi $initialUi -CandidateCount 3

            $result.Success | Should Be $true
            $result.Options.Count | Should Be 3
            (@($result.Options | ForEach-Object { $_.Label }) -join ',') | Should Be "BlockingRule,UsageRule,FutureRule"
            $script:pickerUiIndex | Should Be 3
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }

        It "selects the requested mapped row only when the field confirms the selection" {
            $script:DeviceTestShellOutputHandler = { param($command) $script:pickerWindowDump }
            $script:pickerTapCommands = @()
            $script:DeviceTestShellHandler = { param($command) $script:pickerTapCommands += $command }
            $script:DeviceTestUiWaitHandler = { param($pattern, $timeout) '<hierarchy><node resource-id="neth.iecal.curbox.debug:id/rule_picker" text="UsageRule" bounds="[228,713][971,842]" /></hierarchy>' }
            $options = @(
                [PSCustomObject]@{ Index = 0; Label = "BlockingRule" },
                [PSCustomObject]@{ Index = 1; Label = "UsageRule" },
                [PSCustomObject]@{ Index = 2; Label = "FutureRule" }
            )
            $initialUi = '<hierarchy><node resource-id="neth.iecal.curbox.debug:id/rule_picker" text="BlockingRule" bounds="[228,713][971,842]" /></hierarchy>'

            $result = Select-TestRulePickerOption -CurrentUi $initialUi -CandidateOptions $options -RuleName "UsageRule"

            $result.Success | Should Be $true
            $result.Label | Should Be "UsageRule"
            ($script:pickerTapCommands -contains "input tap 599 1024") | Should Be $true
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }

        It "fails closed if the field does not confirm the requested rule" {
            $script:DeviceTestShellOutputHandler = { param($command) $script:pickerWindowDump }
            $script:DeviceTestShellHandler = { param($command) }
            $script:DeviceTestUiWaitHandler = { param($pattern, $timeout) '<hierarchy><node resource-id="neth.iecal.curbox.debug:id/rule_picker" text="BlockingRule" bounds="[228,713][971,842]" /></hierarchy>' }
            $options = @([PSCustomObject]@{ Index = 1; Label = "UsageRule" })
            $initialUi = '<hierarchy><node resource-id="neth.iecal.curbox.debug:id/rule_picker" text="BlockingRule" bounds="[228,713][971,842]" /></hierarchy>'

            $result = Select-TestRulePickerOption -CurrentUi $initialUi -CandidateOptions $options -RuleName "UsageRule"

            $result.Success | Should Be $false
            $result.Label | Should Be "BlockingRule"
        }
    }

    Context "New-ContributorAppRuleConfig" {
        It "builds a valid AppRuleSnapshot structure with target and contributor groups" {
            $snapshot = New-ContributorAppRuleConfig -TargetPackage "com.test.target" -ContributorPackage "com.test.contrib" -RequiredMinutes 1
            $snapshot | Should Not BeNullOrEmpty
            $snapshot.appGroups.Count | Should Be 2
            $snapshot.appRules.Count | Should Be 1

            $targetGroup = $snapshot.appGroups | Where-Object { $_.selectedPackages -contains "com.test.target" }
            $contribGroup = $snapshot.appGroups | Where-Object { $_.selectedPackages -contains "com.test.contrib" }
            $targetGroup | Should Not BeNullOrEmpty
            $contribGroup | Should Not BeNullOrEmpty

            $rule = $snapshot.appRules[0]
            $rule.isActive | Should Be $true
            $rule.usageConditionEnabled | Should Be $true
            ($rule.contributorGroupIds -contains $contribGroup.id) | Should Be $true
            $rule.contributorGroupConditionMinutes.($contribGroup.id) | Should Be 1
            $rule.allowedMinutes | Should Be 1440
            $rule.guardianExtraTimeAllowed | Should Be $true
        }
    }

    Context "New-GuardianExtraTimePickerAppRuleConfig" {
        It "keeps the disallowed blocker out and includes an unrelated rule before its time range starts" {
            $futureWindowStartMinute = 720
            $snapshot = New-GuardianExtraTimePickerAppRuleConfig `
                -TargetPackage "com.test.target" `
                -OtherPackage "com.test.other" `
                -FutureWindowStartMinute $futureWindowStartMinute
            $snapshot.appRules.Count | Should Be 4

            $nightRule = $snapshot.appRules | Where-Object { $_.id -eq "night-rule" }
            $blockingRule = $snapshot.appRules | Where-Object { $_.id -eq "blocking-rule" }
            $usageRule = $snapshot.appRules | Where-Object { $_.id -eq "usage-rule" }
            $futureRule = $snapshot.appRules | Where-Object { $_.id -eq "future-rule" }

            $nightRule.guardianExtraTimeAllowed | Should Be $false
            $blockingRule.guardianExtraTimeAllowed | Should Be $true
            $blockingRule.allowedMinutes | Should Be 0
            $usageRule.guardianExtraTimeAllowed | Should Be $true
            $futureRule.guardianExtraTimeAllowed | Should Be $true
            $futureRule.isActive | Should Be $true
            $futureRule.timeRanges[0].startMinute | Should Be $futureWindowStartMinute
            $futureRule.timeRanges[0].endMinute | Should Be 750
            ($snapshot.appGroups[0].selectedPackages -contains "com.test.target") | Should Be $true
            ($snapshot.appGroups[1].selectedPackages -contains "com.test.other") | Should Be $true
            $usageRule.allowedMinutes | Should Be 1440
            $futureRule.allowedMinutes | Should Be 1440
        }
    }

    Context "Get-TestAppLaunchCommand" {
        It "uses the package launcher when no activity is supplied" {
            (Get-TestAppLaunchCommand -PackageName "com.android.chrome") | Should Be "monkey -p com.android.chrome 1"
        }

        It "expands a relative activity name against the package" {
            (Get-TestAppLaunchCommand -PackageName "com.test.app" -ActivityName ".MainActivity") | Should Be "am start -n com.test.app/com.test.app.MainActivity"
        }

        It "passes explicit extras when launching a routed activity" {
            (Get-TestAppLaunchCommand -PackageName "neth.iecal.curbox.debug" -ActivityName "neth.iecal.curbox.ui.activity.FragmentActivity" -IntentArguments "--es fragment app_rule_groups") | Should Be "am start -n neth.iecal.curbox.debug/neth.iecal.curbox.ui.activity.FragmentActivity --es fragment app_rule_groups"
        }
    }

    Context "Start-TestApp" {
        It "uses the shared shell helper to launch the requested package" {
            $script:lastShellCommand = ""
            $script:DeviceTestShellHandler = { param($Command) $script:lastShellCommand = $Command }

            Start-TestApp -PackageName "com.android.chrome"

            $script:lastShellCommand | Should Be "monkey -p com.android.chrome 1"
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }

        It "passes extras to an explicit activity through the shared shell helper" {
            $script:lastShellCommand = ""
            $script:DeviceTestShellHandler = { param($Command) $script:lastShellCommand = $Command }

            Start-TestApp -PackageName "neth.iecal.curbox.debug" -ActivityName "neth.iecal.curbox.ui.activity.FragmentActivity" -IntentArguments "--es fragment app_rule_groups"

            $script:lastShellCommand | Should Be "am start -n neth.iecal.curbox.debug/neth.iecal.curbox.ui.activity.FragmentActivity --es fragment app_rule_groups"
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }
    }

    Context "Get-TestDeviceEpochTimeMs" {
        It "reads millisecond precision from the device clock" {
            $script:receivedShellCommand = $null
            $script:DeviceTestShellOutputHandler = {
                param($Command)
                $script:receivedShellCommand = $Command
                return "1791473390142"
            }

            (Get-TestDeviceEpochTimeMs) | Should Be ([long]1791473390142)
            $script:receivedShellCommand | Should Be "date +%s%3N"
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }

        It "returns null when the device does not return millisecond epoch time" {
            $script:DeviceTestShellOutputHandler = { param($Command) return "1791473390" }

            (Get-TestDeviceEpochTimeMs) | Should Be $null
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }
    }

    Context "Wait-ForWindowFocus" {
        It "polls until the requested activity has focus" {
            $script:focusResponses = @(
                "mCurrentFocus=Window{1 u0 neth.iecal.curbox.debug/neth.iecal.curbox.ui.activity.GuardianApprovalActivity}",
                "mCurrentFocus=Window{2 u0 neth.iecal.curbox.debug/neth.iecal.curbox.api.ApiPermissionActivity}"
            )
            $script:focusResponseIndex = 0
            $script:DeviceTestShellOutputHandler = {
                param($Command)
                $response = $script:focusResponses[$script:focusResponseIndex]
                $script:focusResponseIndex++
                return $response
            }

            $focus = Wait-ForWindowFocus `
                -ExpectedActivity "ApiPermissionActivity" `
                -TimeoutSeconds 1 `
                -PollIntervalMilliseconds 1

            $focus.Success | Should Be $true
            $script:focusResponseIndex | Should Be 2
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }
    }

    Context "Global settings preservation" {
        It "reads and restores numeric and absent values with readback" {
            $script:globalValue = '0'; $script:globalCommands = @()
            $script:DeviceTestShellOutputHandler = { param($command) $script:globalValue }
            $script:DeviceTestShellHandler = { param($command) $script:globalCommands += $command; if ($command -match 'delete') { $script:globalValue = 'null' } else { $script:globalValue = '1' } }
            Get-DeviceGlobalSetting 'stay_on_while_plugged_in' | Should Be '0'
            Set-DeviceGlobalSetting 'stay_on_while_plugged_in' '1'
            Set-DeviceGlobalSetting 'stay_on_while_plugged_in' 'null'
            $script:globalCommands[0] | Should Be 'settings put global stay_on_while_plugged_in 1'
            $script:globalCommands[1] | Should Be 'settings delete global stay_on_while_plugged_in'
        }
        It "rejects unsupported names and failed readback" {
            $script:DeviceTestShellOutputHandler = { param($command) '0' }
            $script:DeviceTestShellHandler = { param($command) }
            $failed = $false; try { Set-DeviceGlobalSetting 'other' '1' } catch { $failed = $true }; $failed | Should Be $true
            $failed = $false; try { Set-DeviceGlobalSetting 'stay_on_while_plugged_in' '1' } catch { $failed = $true }; $failed | Should Be $true
        }
    }

    Context "Device shell command quoting" {
        # git prints each argument a native program really received, in single quotes.
        $nativeEcho = { git rev-parse --sq-quote @args }
        BeforeEach {
            $script:DeviceTestShellOutputHandler = $null
            Set-Item -Path Function:\adb -Value $nativeEcho -Force
        }
        AfterEach { Set-Item -Path Function:\adb -Value $offlineAdbStub -Force }
        It "hands JSON to adb with its double quotes" {
            Get-TestDeviceShellOutput -Command 'call --arg {"name": ["Child 1"]}' |
                Should Be ' ''shell'' ''call --arg {"name": ["Child 1"]}'''
        }
        It "keeps a backslash in front of a double quote" {
            Get-TestDeviceShellOutput -Command 'echo {"text": "a \"b\" c\d"}' |
                Should Be ' ''shell'' ''echo {"text": "a \"b\" c\d"}'''
        }
    }

    Context "Get-DeviceAccessibilityRestoreCommands" {
        It "restores the captured secure settings exactly" {
            $state = [PSCustomObject]@{
                EnabledServices = "com.test/.Service:neth.iecal.curbox.debug/.services.AppBlockerService"
                AccessibilityEnabled = "1"
            }
            $commands = Get-DeviceAccessibilityRestoreCommands -AccessibilitySettings $state
            ($commands -contains "settings put secure enabled_accessibility_services com.test/.Service:neth.iecal.curbox.debug/.services.AppBlockerService") | Should Be $true
            ($commands -contains "settings put secure accessibility_enabled 1") | Should Be $true
        }

        It "deletes secure keys that were unset before the test" {
            $state = [PSCustomObject]@{
                EnabledServices = "null"
                AccessibilityEnabled = ""
            }
            $commands = Get-DeviceAccessibilityRestoreCommands -AccessibilitySettings $state
            ($commands -contains "settings delete secure enabled_accessibility_services") | Should Be $true
            ($commands -contains "settings delete secure accessibility_enabled") | Should Be $true
        }
    }

    Context "Backup-DeviceAccessibilitySettings" {
        It "captures both secure accessibility settings" {
            $script:DeviceTestSecureSettingReader = {
                param($Name)
                if ($Name -eq "enabled_accessibility_services") { return "com.test/.Service" }
                if ($Name -eq "accessibility_enabled") { return "1" }
            }

            $state = Backup-DeviceAccessibilitySettings

            $state.EnabledServices | Should Be "com.test/.Service"
            $state.AccessibilityEnabled | Should Be "1"
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }
    }

    Context "Restore-DeviceAccessibilitySettings" {
        It "applies the exact commands produced from the saved accessibility state" {
            $state = [PSCustomObject]@{
                EnabledServices = "com.test/.Service"
                AccessibilityEnabled = "1"
            }
            $script:accessibilityCommands = @()
            $script:DeviceTestShellHandler = { param($Command) $script:accessibilityCommands += $Command }

            Restore-DeviceAccessibilitySettings -AccessibilitySettings $state

            ($script:accessibilityCommands -contains "settings put secure enabled_accessibility_services com.test/.Service") | Should Be $true
            ($script:accessibilityCommands -contains "settings put secure accessibility_enabled 1") | Should Be $true
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }
    }

    Context "Complete-DeviceTest" {
        It "does not clear grants or skips when no current-run settings backup exists" {
            $script:cleanupCommands = @()
            $script:DeviceTestShellHandler = { param($Command) $script:cleanupCommands += $Command }

            Complete-DeviceTest -TargetPackages @("com.android.chrome")

            ($script:cleanupCommands -contains "am broadcast -a neth.iecal.curbox.action.CLEAR_TEST_APP_RULE_OVERRIDES -p neth.iecal.curbox.debug") | Should Be $false
            ($script:cleanupCommands -contains "am force-stop com.android.chrome") | Should Be $true
            ($script:cleanupCommands -contains "input keyevent 3") | Should Be $true
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }
    }

    Context "Complete-DeviceTest backup identity" {
        It "does not restore or clear using a leftover backup file from another run" {
            $backupPath = Join-Path $TestDrive "settings_backup_leftover.json"
            [System.IO.File]::WriteAllText($backupPath, '{"old":"baseline"}')
            $script:DeviceTestSettingsBackupPath = $null
            $script:cleanupCommands = @()
            $script:DeviceTestShellHandler = { param($Command) $script:cleanupCommands += $Command }

            Complete-DeviceTest -BackupPath $backupPath

            ($script:cleanupCommands -match "CLEAR_TEST_APP_RULE_OVERRIDES").Count | Should Be 0
            ($script:cleanupCommands -match "refresh.app_rules").Count | Should Be 0
            ($script:cleanupCommands -contains "input keyevent 3") | Should Be $true
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }
    }

    Context "Backup-DeviceSettings" {
        It "marks the current-run baseline only after settings have been saved" {
            $backupPath = Join-Path $TestDrive "settings_backup_current.json"
            $script:DeviceTestSettingsReader = { param($PackageName, $AsObject) return '{"baseline":true}' }

            $result = Backup-DeviceSettings -DestinationPath $backupPath

            $result | Should Be '{"baseline":true}'
            $script:DeviceTestSettingsBackupPath | Should Be ([System.IO.Path]::GetFullPath($backupPath))
            (Get-Content -LiteralPath $backupPath -Raw) | Should Be '{"baseline":true}'
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }

        It "does not leave an older backup in place when the current settings cannot be read" {
            $backupPath = Join-Path $TestDrive "settings_backup_stale.json"
            [System.IO.File]::WriteAllText($backupPath, '{"old":"baseline"}')
            $script:DeviceTestSettingsReader = { param($PackageName, $AsObject) return $null }

            $result = Backup-DeviceSettings -DestinationPath $backupPath

            $result | Should Be $null
            (Test-Path -LiteralPath $backupPath) | Should Be $false
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }
    }

    Context "Set-DeviceSettingsFields" {
        BeforeEach {
            $script:patchPushed = @()
            $script:patchCommands = @()
            $script:DeviceTestTempStringPushHandler = { param($Content, $RemotePath) $script:patchPushed += "$RemotePath=>$Content" }
            $script:DeviceTestShellHandler = { param($Command) $script:patchCommands += $Command }
        }

        It "pushes only the given top-level fields and accepts result=-1" {
            $script:DeviceTestShellOutputHandler = { param($Command) "Broadcasting: Intent { act=x }`nBroadcast completed: result=-1" }

            Set-DeviceSettingsFields -Fields @{ useDayGenerationStartedAtMs = 42 }

            $script:patchPushed.Count | Should Be 1
            $script:patchPushed[0] | Should Be '/data/local/tmp/test_settings_patch.json=>{"useDayGenerationStartedAtMs":42}'
            ($script:patchCommands -contains "run-as neth.iecal.curbox.debug cp /data/local/tmp/test_settings_patch.json files/test_settings_patch.json") | Should Be $true
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }

        It "serializes nested values deeply" {
            $script:DeviceTestShellOutputHandler = { param($Command) "Broadcast completed: result=-1" }
            $snapshot = [PSCustomObject]@{ appGroups = @(); appRules = @([PSCustomObject]@{ id = "r1"; weekdays = @(1) }) }

            Set-DeviceSettingsFields -Fields @{ appRuleSnapshot = $snapshot }

            $written = ($script:patchPushed[0] -replace '^[^>]*=>', '') | ConvertFrom-Json
            $written.appRuleSnapshot.appRules[0].id | Should Be "r1"
            $written.appRuleSnapshot.appRules[0].weekdays[0] | Should Be 1
        }

        It "targets the broadcast at the package" {
            $script:broadcasts = @()
            $script:DeviceTestShellOutputHandler = { param($Command) $script:broadcasts += $Command; "Broadcast completed: result=-1" }

            Set-DeviceSettingsFields -Fields @{ a = 1 } -PackageName "other.pkg"

            $script:broadcasts[0] | Should Be "am broadcast -a neth.iecal.curbox.debug.action.APPLY_TEST_SETTINGS_PATCH -p other.pkg"
        }

        It "sends no refresh broadcast so the settings collector is the only way the service can see the change" {
            $script:broadcastCommands = @()
            $script:DeviceTestShellOutputHandler = { param($Command) $script:broadcastCommands += $Command; "Broadcast completed: result=-1" }

            Set-DeviceSettingsFields -Fields @{ appRuleSnapshot = [PSCustomObject]@{ appGroups = @(); appRules = @() } }

            $all = @($script:patchCommands) + @($script:broadcastCommands)
            @($all | Where-Object { $_ -match 'neth\.iecal\.curbox\.refresh\.' }).Count | Should Be 0
            @($script:broadcastCommands).Count | Should Be 1
        }

        It "throws on result=0 which is what a stopped package reports" {
            $script:DeviceTestShellOutputHandler = { param($Command) "Broadcast completed: result=0" }
            { Set-DeviceSettingsFields -Fields @{ a = 1 } } | Should Throw "result=0"
        }

        It "throws on result=1 which is the receiver rejection code" {
            $script:DeviceTestShellOutputHandler = { param($Command) "Broadcast completed: result=1, data=`"unknown settings fields: [a]`"" }
            { Set-DeviceSettingsFields -Fields @{ a = 1 } } | Should Throw "result=1"
        }

        It "throws when the broadcast prints no result" {
            $script:DeviceTestShellOutputHandler = { param($Command) "Error: Activity manager not running" }
            { Set-DeviceSettingsFields -Fields @{ a = 1 } } | Should Throw
        }
    }

    Context "Restore-DeviceSettings" {
        BeforeEach {
            $script:pushedFiles = @()
            $script:restoredCommands = @()
            $script:patchedJson = @()
            $script:DeviceTestFilePushHandler = { param($LocalPath, $RemotePath) $script:pushedFiles += "$LocalPath=>$RemotePath" }
            $script:DeviceTestTempStringPushHandler = { param($Content, $RemotePath) $script:patchedJson += $Content }
            $script:DeviceTestShellHandler = { param($Command) $script:restoredCommands += $Command }
        }

        It "patches the live settings, restores the backup bytes and refreshes rules without clearing grants or skips" {
            $backupPath = Join-Path $TestDrive "settings_backup.json"
            [System.IO.File]::WriteAllText($backupPath, '{"useDayResetHour":4}')
            $script:DeviceTestShellOutputHandler = { param($Command) "Broadcast completed: result=-1" }

            $result = Restore-DeviceSettings -BackupPath $backupPath

            $result | Should Be $true
            $script:patchedJson[0] | Should Be '{"useDayResetHour":4}'
            ($script:pushedFiles -contains "$backupPath=>/data/local/tmp/settings_backup.json") | Should Be $true
            ($script:restoredCommands -contains "run-as neth.iecal.curbox.debug cp /data/local/tmp/settings_backup.json files/datastore/settings.json") | Should Be $true
            ($script:restoredCommands -contains "run-as neth.iecal.curbox.debug chmod 660 files/datastore/settings.json") | Should Be $true
            ($script:restoredCommands -contains "am broadcast -a neth.iecal.curbox.refresh.app_rules -p neth.iecal.curbox.debug") | Should Be $true
            ($script:restoredCommands -match "CLEAR_TEST_APP_RULE_OVERRIDES").Count | Should Be 0
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }

        It "throws after still copying the backup file when the patch seam fails" {
            $backupPath = Join-Path $TestDrive "settings_backup_seam_fail.json"
            [System.IO.File]::WriteAllText($backupPath, '{"useDayResetHour":4}')
            $script:DeviceTestShellOutputHandler = { param($Command) "Broadcast completed: result=0" }

            { Restore-DeviceSettings -BackupPath $backupPath } | Should Throw "Settings patch was not applied (result=0)"

            ($script:restoredCommands -contains "run-as neth.iecal.curbox.debug cp /data/local/tmp/settings_backup.json files/datastore/settings.json") | Should Be $true
            ($script:restoredCommands -contains "run-as neth.iecal.curbox.debug chmod 660 files/datastore/settings.json") | Should Be $true
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }

        It "starts the app and presses Home before the patch broadcast when the package is stopped" {
            $backupPath = Join-Path $TestDrive "settings_backup_stopped.json"
            [System.IO.File]::WriteAllText($backupPath, '{"useDayResetHour":4}')
            $script:events = @()
            $script:DeviceTestShellHandler = { param($Command) $script:events += "shell:$Command" }
            $script:DeviceTestShellOutputHandler = {
                param($Command)
                $script:events += "output:$Command"
                if ($Command -like "dumpsys package*") { return "  User 0: ceDataInode=1 installed=true hidden=false suspended=false stopped=true notLaunched=false" }
                return "Broadcast completed: result=-1"
            }

            $result = Restore-DeviceSettings -BackupPath $backupPath

            $result | Should Be $true
            $start = [array]::IndexOf($script:events, "shell:am start -n neth.iecal.curbox.debug/neth.iecal.curbox.ui.activity.FragmentActivity")
            $homeKey = [array]::IndexOf($script:events, "shell:input keyevent 3")
            $patch = [array]::IndexOf($script:events, "output:am broadcast -a neth.iecal.curbox.debug.action.APPLY_TEST_SETTINGS_PATCH -p neth.iecal.curbox.debug")
            ($start -ge 0) | Should Be $true
            ($homeKey -gt $start) | Should Be $true
            ($patch -gt $homeKey) | Should Be $true
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }

        It "does not start the app when the package is running" {
            $backupPath = Join-Path $TestDrive "settings_backup_running.json"
            [System.IO.File]::WriteAllText($backupPath, '{}')
            $script:DeviceTestShellOutputHandler = {
                param($Command)
                if ($Command -like "dumpsys package*") { return "  User 0: installed=true stopped=false notLaunched=false" }
                return "Broadcast completed: result=-1"
            }

            Restore-DeviceSettings -BackupPath $backupPath | Out-Null

            ($script:restoredCommands -match "^am start ").Count | Should Be 0
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }
    }

    Context "Complete-DeviceTest backup ordering" {
        It "clears the temporary override before restoring the saved baseline" {
            $backupPath = Join-Path $TestDrive "settings_backup_order.json"
            [System.IO.File]::WriteAllText($backupPath, "{}")
            $script:DeviceTestSettingsBackupPath = [System.IO.Path]::GetFullPath($backupPath)
            $script:cleanupOrder = @()
            $script:DeviceTestShellHandler = {
                param($Command)
                if ($Command -match "CLEAR_TEST_APP_RULE_OVERRIDES") { $script:cleanupOrder += "clear" }
            }
            $script:DeviceTestFilePushHandler = { param($LocalPath, $RemotePath) $script:cleanupOrder += "restore" }
            $script:DeviceTestTempStringPushHandler = { param($Content, $RemotePath) }
            $script:DeviceTestShellOutputHandler = { param($Command) "Broadcast completed: result=-1" }

            Complete-DeviceTest -BackupPath $backupPath

            $clearIndex = [array]::IndexOf($script:cleanupOrder, "clear")
            $restoreIndex = [array]::IndexOf($script:cleanupOrder, "restore")
            ($clearIndex -ge 0 -and $restoreIndex -gt $clearIndex) | Should Be $true
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }

        It "throws the settings restore failure only after the remaining cleanup steps ran" {
            $backupPath = Join-Path $TestDrive "settings_backup_cleanup_fail.json"
            [System.IO.File]::WriteAllText($backupPath, "{}")
            $script:DeviceTestSettingsBackupPath = [System.IO.Path]::GetFullPath($backupPath)
            $script:cleanupCommands = @()
            $script:DeviceTestShellHandler = { param($Command) $script:cleanupCommands += $Command }
            $script:DeviceTestFilePushHandler = { param($LocalPath, $RemotePath) }
            $script:DeviceTestTempStringPushHandler = { param($Content, $RemotePath) }
            $script:DeviceTestShellOutputHandler = { param($Command) "Broadcast completed: result=0" }

            { Complete-DeviceTest -BackupPath $backupPath -TargetPackages @("com.example.target") } | Should Throw "Settings restore failed"

            ($script:cleanupCommands -contains "am force-stop com.example.target") | Should Be $true
            $script:cleanupCommands[-1] | Should Be "input keyevent 3"
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }
    }

    Context "New-TestAppGroup" {
        It "builds a valid AppRuleAppGroup object with default membership history" {
            $group = New-TestAppGroup -GroupId "test-group" -GroupName "테스트 그룹" -Packages @("com.test.app")
            $group.id | Should Be "test-group"
            $group.name | Should Be "테스트 그룹"
            ($group.selectedPackages -contains "com.test.app") | Should Be $true
            $group.membershipHistory.Count | Should Be 1
            $group.membershipHistory[0].effectiveFromMs | Should Be ([long]::MinValue)
            ($group.membershipHistory[0].selectedPackages -contains "com.test.app") | Should Be $true
        }
    }

    Context "Inject-TestAppRules" {
        It "preserves existing guardian overrides when applying a changed snapshot" {
            $script:injectedRuleCommands = @()
            $script:DeviceTestShellHandler = {
                param($Command)
                $script:injectedRuleCommands += $Command
            }
            $script:DeviceTestTempStringPushHandler = {
                param($Content, $RemotePath)
                $script:injectedRuleCommands += "push:$RemotePath"
                $script:injectedRuleCommands += $Content
            }
            $snapshot = [PSCustomObject]@{ appGroups = @(); appRules = @() }
            $script:DeviceTestSettingsReader = { '{"appRuleSnapshot":{"appGroups":[],"appRules":[]}}' | ConvertFrom-Json }

            Inject-TestAppRules -AppRuleSnapshot $snapshot -PreserveOverrides

            ($script:injectedRuleCommands -join "`n") | Should Not Match "CLEAR_TEST_APP_RULE_OVERRIDES"
            ($script:injectedRuleCommands -join "`n") | Should Match "APPLY_TEST_APP_RULES"
            ($script:injectedRuleCommands -join "`n") | Should Match "refresh.app_rules"
        }
    }

    Context "Inject-TestAppRules generation and rollover" {
        It "sends generation and rollover in one patch before the snapshot is applied" {
            $script:events = @()
            $script:DeviceTestTempStringPushHandler = {
                param($Content, $RemotePath)
                if ($RemotePath -match "test_settings_patch") { $script:events += "patch:$Content" }
            }
            $script:DeviceTestShellHandler = {
                param($Command)
                if ($Command -match "inject.sh") { $script:events += "snapshot" }
            }
            $script:DeviceTestShellOutputHandler = { param($Command) "Broadcast completed: result=-1" }
            $rollover = [PSCustomObject]@{ pools = [PSCustomObject]@{} }

            $script:DeviceTestSettingsReader = { '{"appRuleSnapshot":{"appGroups":[],"appRules":[]}}' | ConvertFrom-Json }
            Inject-TestAppRules -AppRuleSnapshot ([PSCustomObject]@{ appGroups = @(); appRules = @() }) `
                -UsageGenerationStartedAtMs 1234567890123 -AppRuleRolloverState $rollover -PreserveOverrides

            @($script:events | Where-Object { $_ -like "patch:*" }).Count | Should Be 1
            $script:events[0] | Should BeLike "patch:*"
            $patch = ($script:events[0] -replace '^patch:', '') | ConvertFrom-Json
            (@($patch.PSObject.Properties.Name) | Sort-Object) -join "," | Should Be "appRuleRolloverState,useDayGenerationStartedAtMs"
            $patch.useDayGenerationStartedAtMs | Should Be 1234567890123
            $script:events[-1] | Should Be "snapshot"
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }
    }

    Context "Get-DeviceTimeInfo" {
        It "parses date string correctly and calculates minutes and remaining seconds" {
            $info = Get-DeviceTimeInfo -DateString "14 30 15"
            $info.Hour | Should Be 14
            $info.Minute | Should Be 30
            $info.Second | Should Be 15
            $info.CurrentMinute | Should Be (14 * 60 + 30) # 870
            $info.NextMinute | Should Be 871
            $info.SecondsUntilNextMinute | Should Be 45
            $info.TimeString | Should Be "14:30:15"
        }

        It "handles midnight rollover edge case (23:59:40 -> next minute is 0)" {
            $info = Get-DeviceTimeInfo -DateString "23 59 40"
            $info.Hour | Should Be 23
            $info.Minute | Should Be 59
            $info.Second | Should Be 40
            $info.CurrentMinute | Should Be 1439
            $info.NextMinute | Should Be 0
            $info.SecondsUntilNextMinute | Should Be 20
            $info.TimeString | Should Be "23:59:40"
        }
    }

    Context "Get-ShiftedClockAnchor" {
        It "moves only the base, past the 32 bit range" {
            Get-ShiftedClockAnchor -Anchor "60 1798088097654 294783178 Asia/Seoul" -ShiftMs -10800000 | Should Be "60 1798077297654 294783178 Asia/Seoul"
        }

        It "rejects a missing or damaged base" {
            { Get-ShiftedClockAnchor -Anchor "" -ShiftMs 1 } | Should Throw
            { Get-ShiftedClockAnchor -Anchor "60 1798088097654 294783178" -ShiftMs 1 } | Should Throw
        }
    }

    Context "New-TimeRangeAppRuleConfig" {
        It "builds a valid AppRuleSnapshot structure with timeRanges" {
            $snapshot = New-TimeRangeAppRuleConfig -TargetPackage "com.test.target" -StartMinute 600 -EndMinute 660
            $snapshot | Should Not BeNullOrEmpty
            $snapshot.appGroups.Count | Should Be 1
            $snapshot.appRules.Count | Should Be 1

            $targetGroup = $snapshot.appGroups[0]
            ($targetGroup.selectedPackages -contains "com.test.target") | Should Be $true

            $rule = $snapshot.appRules[0]
            $rule.isActive | Should Be $true
            $rule.allowedMinutes | Should Be 0
            $rule.guardianExtraTimeAllowed | Should Be $true
            $rule.timeRanges.Count | Should Be 1
            $rule.timeRanges[0].startMinute | Should Be 600
            $rule.timeRanges[0].endMinute | Should Be 660
            ($rule.scope.includedGroupIds -contains $targetGroup.id) | Should Be $true
        }
    }

    Context "New-DailyLimitAppRuleConfig" {
        It "builds a valid AppRuleSnapshot structure with daily limit allowance" {
            $snapshot = New-DailyLimitAppRuleConfig -TargetPackage "com.test.target" -AllowedMinutes 1 -RuleName "일일 허용량 제한"
            $snapshot | Should Not BeNullOrEmpty
            $snapshot.appGroups.Count | Should Be 1
            $snapshot.appRules.Count | Should Be 1

            $targetGroup = $snapshot.appGroups[0]
            ($targetGroup.selectedPackages -contains "com.test.target") | Should Be $true

            $rule = $snapshot.appRules[0]
            $rule.isActive | Should Be $true
            $rule.allowedMinutes | Should Be 1
            $rule.name | Should Be "일일 허용량 제한"
            $rule.usageConditionEnabled | Should Be $false
            $rule.guardianExtraTimeAllowed | Should Be $true
            ($rule.scope.includedGroupIds -contains $targetGroup.id) | Should Be $true
        }
    }

    Context "Screen off time and the daily limit" {
        # 1 minute allowance. Launch at 1000s, screen off from 1021s to 1066s (45s).
        $launch = 1796000000000

        It "passes a block that waited for the screen off time" {
            $check = Get-LimitBlockTimeCheck -LaunchMs $launch -ScreenOffMs ($launch + 21000) -ScreenOnMs ($launch + 66000) -BlockedMs ($launch + 108000) -AllowedMinutes 1 -RequiredOffSeconds 45
            $check.Success | Should Be $true
        }

        It "fails a block right after wake, as when screen off time is counted" {
            $check = Get-LimitBlockTimeCheck -LaunchMs $launch -ScreenOffMs ($launch + 21000) -ScreenOnMs ($launch + 66000) -BlockedMs ($launch + 67500) -AllowedMinutes 1 -RequiredOffSeconds 45
            $check.Success | Should Be $false
            $check.Reason | Should Match 'lower bound'
        }

        It "fails a block that leaves out only part of the screen off time" {
            $check = Get-LimitBlockTimeCheck -LaunchMs $launch -ScreenOffMs ($launch + 21000) -ScreenOnMs ($launch + 66000) -BlockedMs ($launch + 88000) -AllowedMinutes 1 -RequiredOffSeconds 45
            $check.Success | Should Be $false
        }

        It "fails when the screen off start was not read" {
            $check = Get-LimitBlockTimeCheck -LaunchMs $launch -ScreenOffMs $null -ScreenOnMs ($launch + 66000) -BlockedMs ($launch + 108000) -AllowedMinutes 1 -RequiredOffSeconds 45
            $check.Success | Should Be $false
        }

        It "fails when the screen was off for much less than asked" {
            $check = Get-LimitBlockTimeCheck -LaunchMs $launch -ScreenOffMs ($launch + 21000) -ScreenOnMs ($launch + 24000) -BlockedMs ($launch + 67000) -AllowedMinutes 1 -RequiredOffSeconds 45
            $check.Success | Should Be $false
            $check.Reason | Should Match 'off for 3s'
        }

        It "reads the wakefulness line and not its neighbors" {
            $script:DeviceTestShellOutputHandler = { param($Command) "  mWakefulnessChanging=false`n  mWakefulness=Dozing" }
            (Get-DeviceWakefulness) | Should Be "Dozing"
        }

        It "treats only a known state other than Awake as screen off" {
            (Test-DeviceScreenOff "Dozing") | Should Be $true
            (Test-DeviceScreenOff "Asleep") | Should Be $true
            (Test-DeviceScreenOff "Awake") | Should Be $false
            $script:DeviceTestShellOutputHandler = { param($Command) "" }
            (Test-DeviceScreenOff (Get-DeviceWakefulness)) | Should Be $false
        }
    }

    Context "Test-AppRuleSkip" {
        It "returns true when skips contains matching ruleId and valid skipUntilMs" {
            $overrideState = [PSCustomObject]@{
                skips = @(
                    [PSCustomObject]@{
                        ruleId = "test-rule-01"
                        useDayId = "2026-09-19"
                        skipUntilMs = [long]1770000000000
                        skipFromMs = [long]1760000000000
                    }
                )
            }
            (Test-AppRuleSkip -OverrideState $overrideState -RuleId "test-rule-01" -MinSkipUntilMs 1765000000000) | Should Be $true
        }

        It "returns false when skips is empty or does not contain ruleId" {
            $overrideState = [PSCustomObject]@{
                skips = @()
            }
            (Test-AppRuleSkip -OverrideState $overrideState -RuleId "test-rule-01") | Should Be $false

            $overrideState2 = [PSCustomObject]@{
                skips = @(
                    [PSCustomObject]@{
                        ruleId = "other-rule"
                        skipUntilMs = [long]1770000000000
                    }
                )
            }
            (Test-AppRuleSkip -OverrideState $overrideState2 -RuleId "test-rule-01") | Should Be $false
        }

        It "returns false when skipUntilMs is less than or equal to MinSkipUntilMs" {
            $overrideState = [PSCustomObject]@{
                skips = @(
                    [PSCustomObject]@{
                        ruleId = "test-rule-01"
                        skipUntilMs = [long]1760000000000
                    }
                )
            }
            (Test-AppRuleSkip -OverrideState $overrideState -RuleId "test-rule-01" -MinSkipUntilMs 1765000000000) | Should Be $false
        }
    }

    Context "Get-DeviceProcessPid" {
        It "extracts PID from ps -ef format output" {
            $psEf = @"
UID            PID  PPID C STIME TTY          TIME CMD
root             1     0 0 10:00 ?        00:00:02 init
u0_a1351      6271   964 0 11:03 ?        00:00:54 neth.iecal.curbox.debug
u0_a1351     13837   964 0 20:00 ?        00:03:11 neth.iecal.curbox.debug:app_blocker_service
shell        10788 10785 1 10:28 ?        00:00:00 ps -ef
"@
            $pidFound = Get-DeviceProcessPid -ProcessOutput $psEf -ProcessName "neth.iecal.curbox.debug:app_blocker_service"
            $pidFound | Should Be 13837
        }

        It "extracts PID from standard ps format output" {
            $psStd = @"
USER           PID   PPID     VSZ    RSS WCHAN            ADDR S NAME
root             1      0   24480   3120 0                   0 S init
u0_a1351      6271    964 17063660 220392 do_epoll_wait      0 S neth.iecal.curbox.debug
u0_a1351     13837    964 16799000 116600 do_epoll_wait      0 S neth.iecal.curbox.debug:app_blocker_service
"@
            $pidFound = Get-DeviceProcessPid -ProcessOutput $psStd -ProcessName "neth.iecal.curbox.debug:app_blocker_service"
            $pidFound | Should Be 13837
        }

        It "matches exact full package:process name" {
            $psEf = @"
UID            PID  PPID C STIME TTY          TIME CMD
u0_a1351     25432   964 0 20:00 ?        00:03:11 neth.iecal.curbox.debug:app_blocker_service
"@
            $pidFound = Get-DeviceProcessPid -ProcessOutput $psEf -ProcessName "neth.iecal.curbox.debug:app_blocker_service"
            $pidFound | Should Be 25432
        }

        It "defaults to the exact Debug process when Release appears first" {
            $processes = @"
UID PID PPID CMD
u0_a100 100 1 neth.iecal.curbox:app_blocker_service
u0_a101 101 1 neth.iecal.curbox.debug:app_blocker_service
"@
            (Get-DeviceProcessPid -ProcessOutput $processes) | Should Be 101
        }

        It "does not match another package by suffix" {
            $processes = "u0_a100 100 1 other.neth.iecal.curbox.debug:app_blocker_service"
            (Get-DeviceProcessPid -ProcessOutput $processes -ProcessName "neth.iecal.curbox.debug:app_blocker_service") | Should Be $null
        }

        It "returns null when process name is not found" {
            $psEf = @"
UID            PID  PPID C STIME TTY          TIME CMD
u0_a1351      6271   964 0 11:03 ?        00:00:54 neth.iecal.curbox.debug
"@
            $pidFound = Get-DeviceProcessPid -ProcessOutput $psEf -ProcessName "neth.iecal.curbox.debug:app_blocker_service"
            $pidFound | Should Be $null
        }

        It "returns null for empty or whitespace output" {
            $pidFound = Get-DeviceProcessPid -ProcessOutput "" -ProcessName "neth.iecal.curbox.debug:app_blocker_service"
            $pidFound | Should Be $null
        }
    }

    Context "Test-AccessibilityServiceBound" {
        It "recognizes the exact Debug service bound to the system" {
            $dump = @"
* ServiceRecord{abc u0 neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService}
  app=ProcessRecord{def 6141:neth.iecal.curbox.debug:app_blocker_service/u0a221}
  requested=true received=true hasBound=true doRebind=false
  * Client AppBindRecord{xyz ProcessRecord{abc 1676:system/1000}}
  ConnectionRecord{xyz u0 CR neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService:@abc}
"@
            (Test-AccessibilityServiceBound -ActivityServicesOutput $dump) | Should Be $true
            (Test-AccessibilityServiceBound -ActivityServicesOutput $dump -PackageName "neth.iecal.curbox") | Should Be $false
            (Test-AccessibilityServiceBound -ActivityServicesOutput ($dump -replace 'neth\.iecal\.curbox\.debug', 'neth.iecal.curbox') -PackageName "neth.iecal.curbox") | Should Be $true
            (Test-AccessibilityServiceBound -ActivityServicesOutput ($dump -replace 'hasBound=true', 'hasBound=false')) | Should Be $false
            (Test-AccessibilityServiceBound -ActivityServicesOutput ($dump -replace '1676:system/1000', '2222:other/1000')) | Should Be $false
        }

        It "recognizes the Android 16 service record with an extra field" {
            $dump = @"
  * ServiceRecord{875d498 u0 neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService c:android}
    app=ProcessRecord{22706b3 13762:neth.iecal.curbox.debug:app_blocker_service/u0a252}
    requested=true received=true hasBound=true doRebind=false
    * Client AppBindRecord{fd284f9 ProcessRecord{8bada83 1130:system/1000}}
      ConnectionRecord{ef40e7b u0 CR FGSA CAPS neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService:@cef460a flags=0x2101001}
"@
            (Test-AccessibilityServiceBound -ActivityServicesOutput $dump) | Should Be $true
        }
        It "rejects binding evidence from a different service record" {
            $dump = @"
  * ServiceRecord{debug u0 neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService c:android}
    app=ProcessRecord{abc 123:neth.iecal.curbox.debug:app_blocker_service/u0a252}
    requested=true received=true hasBound=false doRebind=false
    * Client AppBindRecord{abc ProcessRecord{def 1130:system/1000}}
      ConnectionRecord{abc u0 CR neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService:@abc}
  * ServiceRecord{release u0 neth.iecal.curbox/neth.iecal.curbox.services.AppBlockerService c:android}
    app=ProcessRecord{abc 124:neth.iecal.curbox:app_blocker_service/u0a253}
    requested=true received=true hasBound=true doRebind=false
    * Client AppBindRecord{abc ProcessRecord{def 1130:system/1000}}
      ConnectionRecord{abc u0 CR neth.iecal.curbox/neth.iecal.curbox.services.AppBlockerService:@abc}
"@
            (Test-AccessibilityServiceBound -ActivityServicesOutput $dump) | Should Be $false
        }
        It "rejects a bound service that Android marks as crashed" {
            $dump = @"
* ServiceRecord{abc u0 neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService}
  app=ProcessRecord{def 6141:neth.iecal.curbox.debug:app_blocker_service/u0a221}
  requested=true received=true hasBound=true doRebind=false
  * Client AppBindRecord{xyz ProcessRecord{abc 1676:system/1000}}
  ConnectionRecord{xyz u0 CR neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService:@abc}
"@
            $crashed = "     Enabled services:{{neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService}}`r`n     Crashed services:{{neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService}}`r`n"
            (Test-AccessibilityServiceBound -ActivityServicesOutput $dump -DumpsysOutput $crashed) | Should Be $false
            (Test-AccessibilityServiceBound -ActivityServicesOutput $dump -DumpsysOutput ($crashed -replace 'Crashed services:.*', 'Crashed services:{}')) | Should Be $true
            (Test-AccessibilityServiceBound -ActivityServicesOutput $dump -DumpsysOutput ($crashed -replace 'Crashed services:.*', 'Crashed services:{{neth.iecal.curbox/neth.iecal.curbox.services.AppBlockerService}}')) | Should Be $true
        }
        It "rejects a label alone and an empty service dump" {
            (Test-AccessibilityServiceBound -ActivityServicesOutput 'Bound services:{Service[label=Curbox App Blocker]}') | Should Be $false
            (Test-AccessibilityServiceBound -ActivityServicesOutput '') | Should Be $false
        }
    }

    Context "Wait-AccessibilityServiceBound" {
        It "saves the state of a connection that never came, even when one read fails" {
            $tempNames = @('TMP', 'TEMP'); $savedTemp = @{}
            foreach ($name in $tempNames) { $savedTemp[$name] = [Environment]::GetEnvironmentVariable($name); [Environment]::SetEnvironmentVariable($name, "$TestDrive") }
            $originalBound = (Get-Item Function:\Test-AccessibilityServiceBound).ScriptBlock
            $script:DeviceTestShellOutputHandler = {
                param($Command)
                if ($Command -eq 'dumpsys accessibility') { return 'Binding services:{stuck}' }
                if ($Command -like 'dumpsys activity services*') { throw 'device is busy' }
                if ($Command -like 'logcat*') { return 'last log line' }
            }
            try {
                Set-Item Function:\Test-AccessibilityServiceBound { param($PackageName) return $false }
                (Wait-AccessibilityServiceBound -TimeoutSeconds 0) | Should Be $false
                $files = @(Get-ChildItem "$TestDrive" -Filter 'curbox-accessibility-*.txt')
                $files.Count | Should Be 1
                $saved = Get-Content -LiteralPath $files[0].FullName -Raw
                $saved | Should Match 'Binding services:\{stuck\}'
                $saved | Should Match 'device is busy'
                $saved | Should Match 'last log line'
            } finally {
                Set-Item Function:\Test-AccessibilityServiceBound $originalBound
                $script:DeviceTestShellOutputHandler = $null
                foreach ($name in $tempNames) { [Environment]::SetEnvironmentVariable($name, $savedTemp[$name]) }
            }
        }
    }

    Context "Ensure-AccessibilityServiceBound" {
        It "does not toggle an already bound service" {
            Mock Enable-AccessibilityService { return $true }
            Mock Disable-AccessibilityService { throw "Healthy service must not be toggled." }
            Mock Wait-AccessibilityServiceBound { return $true }
            (Ensure-AccessibilityServiceBound) | Should Be $true
            Assert-MockCalled Disable-AccessibilityService -Times 0 -Exactly
        }

        It "toggles once and waits longer when initial binding is delayed" {
            $originalWait = (Get-Item Function:\Wait-AccessibilityServiceBound).ScriptBlock
            $originalEnable = (Get-Item Function:\Enable-AccessibilityService).ScriptBlock
            $originalDisable = (Get-Item Function:\Disable-AccessibilityService).ScriptBlock
            $script:bindWaits = @(); $script:enableCount = 0; $script:disableCount = 0
            try {
                Set-Item Function:\Wait-AccessibilityServiceBound { param($PackageName, $TimeoutSeconds) $script:bindWaits += $TimeoutSeconds; return ($TimeoutSeconds -eq 45) }
                Set-Item Function:\Enable-AccessibilityService { param($PackageName) $script:enableCount++; return $true }
                Set-Item Function:\Disable-AccessibilityService { param($PackageName) $script:disableCount++; return $true }
                (Ensure-AccessibilityServiceBound) | Should Be $true
                ($script:bindWaits -join ',') | Should Be '15,45'
                $script:disableCount | Should Be 1
                $script:enableCount | Should Be 2
            } finally {
                Set-Item Function:\Wait-AccessibilityServiceBound $originalWait
                Set-Item Function:\Enable-AccessibilityService $originalEnable
                Set-Item Function:\Disable-AccessibilityService $originalDisable
            }
        }
    }

    Context "Enable-AccessibilityService" {
        It "adds Curbox without replacing other enabled services and enables accessibility" {
            $script:secureValues = @{
                enabled_accessibility_services = "com.example/.Reader:com.example/.Magnifier"
                accessibility_enabled = "0"
            }
            $script:accessibilityCommands = @()
            $script:DeviceTestSecureSettingReader = { param($Name) return $script:secureValues[$Name] }
            $script:DeviceTestShellHandler = { param($Command) $script:accessibilityCommands += $Command }

            (Enable-AccessibilityService) | Should Be $true

            ($script:accessibilityCommands -contains "settings put secure enabled_accessibility_services com.example/.Reader:com.example/.Magnifier:neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService") | Should Be $true
            ($script:accessibilityCommands -contains "settings put secure accessibility_enabled 1") | Should Be $true
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }

        It "does not rewrite accessibility settings when Curbox is already enabled" {
            $serviceName = "neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService"
            $script:secureValues = @{
                enabled_accessibility_services = "com.example/.Reader:$serviceName"
                accessibility_enabled = "1"
            }
            $script:accessibilityCommands = @()
            $script:DeviceTestSecureSettingReader = { param($Name) return $script:secureValues[$Name] }
            $script:DeviceTestShellHandler = { param($Command) $script:accessibilityCommands += $Command }

            (Enable-AccessibilityService) | Should Be $true

            $script:accessibilityCommands.Count | Should Be 0
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }

        It "treats an unset enabled-services value as empty" {
            $script:secureValues = @{
                enabled_accessibility_services = "null"
                accessibility_enabled = "0"
            }
            $script:accessibilityCommands = @()
            $script:DeviceTestSecureSettingReader = { param($Name) return $script:secureValues[$Name] }
            $script:DeviceTestShellHandler = { param($Command) $script:accessibilityCommands += $Command }

            (Enable-AccessibilityService) | Should Be $true

            ($script:accessibilityCommands -contains "settings put secure enabled_accessibility_services neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService") | Should Be $true
            ($script:accessibilityCommands -contains "settings put secure accessibility_enabled 1") | Should Be $true
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }
    }

    Context "Device shell failures" {
        It "propagates a nonzero adb exit" {
            $original = (Get-Item Function:\adb).ScriptBlock
            try {
                Set-Item Function:\adb { $global:LASTEXITCODE = 42 } -Force
                $script:DeviceTestShellHandler = $null
                $failed = $false
                try { Invoke-TestDeviceShell -Command "settings delete secure example" } catch { $failed = $true }
                $failed | Should Be $true
            } finally {
                Set-Item Function:\adb $original -Force
                $global:LASTEXITCODE = 0
            }
        }
    }

    Context "Disable-AccessibilityService" {
        It "removes only Curbox and preserves other enabled services" {
            $serviceName = "neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService"
            $script:secureValues = @{
                enabled_accessibility_services = "com.example/.Reader:${serviceName}:com.example/.Magnifier"
                accessibility_enabled = "1"
            }
            $script:accessibilityCommands = @()
            $script:DeviceTestSecureSettingReader = { param($Name) return $script:secureValues[$Name] }
            $script:DeviceTestShellHandler = { param($Command) $script:accessibilityCommands += $Command; $script:secureValues.enabled_accessibility_services = "com.example/.Reader:com.example/.Magnifier" }

            (Disable-AccessibilityService) | Should Be $true

            ($script:accessibilityCommands -contains "settings put secure enabled_accessibility_services com.example/.Reader:com.example/.Magnifier") | Should Be $true
            @($script:accessibilityCommands | Where-Object { $_ -match "accessibility_enabled" }).Count | Should Be 0
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }

        It "deletes an empty services value when Curbox is the only enabled service" {
            $script:secureValues = @{
                enabled_accessibility_services = "neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService"
                accessibility_enabled = "1"
            }
            $script:accessibilityCommands = @()
            $script:DeviceTestSecureSettingReader = { param($Name) return $script:secureValues[$Name] }
            $script:DeviceTestShellHandler = { param($Command) $script:accessibilityCommands += $Command; $script:secureValues.enabled_accessibility_services = "null" }

            (Disable-AccessibilityService) | Should Be $true

            ($script:accessibilityCommands -contains "settings delete secure enabled_accessibility_services") | Should Be $true
            @($script:accessibilityCommands | Where-Object { $_ -match "accessibility_enabled" }).Count | Should Be 0
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }

        It "does not rewrite accessibility settings when Curbox is already disabled" {
            $script:secureValues = @{
                enabled_accessibility_services = "com.example/.Reader"
                accessibility_enabled = "1"
            }
            $script:accessibilityCommands = @()
            $script:DeviceTestSecureSettingReader = { param($Name) return $script:secureValues[$Name] }
            $script:DeviceTestShellHandler = { param($Command) $script:accessibilityCommands += $Command }

            (Disable-AccessibilityService) | Should Be $false

            $script:accessibilityCommands.Count | Should Be 0
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }
        It "rejects a failed setting write or mismatched readback" {
            $script:secureValues = @{ enabled_accessibility_services = "neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService" }
            $script:DeviceTestSecureSettingReader = { param($Name) return $script:secureValues[$Name] }
            $script:DeviceTestShellHandler = { param($Command) throw "write failed" }
            $failed = $false
            try { Disable-AccessibilityService } catch { $failed = $true }
            $failed | Should Be $true
            $script:DeviceTestShellHandler = { param($Command) }
            $failed = $false
            try { Disable-AccessibilityService } catch { $failed = $true }
            $failed | Should Be $true
        }

    }

    Context "Stop-ServiceProcess" {
        It "returns false when target PID is 0 or negative" {
            (Stop-ServiceProcess -TargetPid 0) | Should Be $false
            (Stop-ServiceProcess -TargetPid -1) | Should Be $false
        }

        It "refuses to kill a stale PID or a process belonging to another package" {
            $original = (Get-Item Function:\Get-DeviceProcessPid).ScriptBlock
            try {
                Set-Item Function:\Get-DeviceProcessPid { return 456 }
                (Stop-ServiceProcess -TargetPid 123) | Should Be $false
                $global:DeviceTestUnexpectedAdbCalls | Should Be 0
            } finally {
                Set-Item Function:\Get-DeviceProcessPid $original
            }
        }
    }

    Context "Restart-TestCurboxCold" {
        It "stops both processes, restores accessibility and launches the requested route" {
            $names = @('Get-DeviceProcessPid', 'Disable-AccessibilityService', 'Invoke-TestDeviceShell', 'Start-TestApp', 'Restore-DeviceAccessibilitySettings', 'Test-AccessibilityServiceBound')
            $originals = @{}; foreach ($name in $names) { $originals[$name] = (Get-Item "Function:\$name").ScriptBlock }
            $script:events = @(); $script:pidRead = 0
            try {
                Set-Item Function:\Get-DeviceProcessPid { param($ProcessName) $script:pidRead++; if ($script:pidRead -eq 1) { return 123 }; if ($script:pidRead -eq 4) { return 456 }; return $null }
                Set-Item Function:\Disable-AccessibilityService { param($PackageName) $script:events += 'disable'; return $true }
                Set-Item Function:\Invoke-TestDeviceShell { param($Command) $script:events += $Command }
                Set-Item Function:\Start-TestApp { param($PackageName, $ActivityName, $IntentArguments) $script:events += $IntentArguments }
                Set-Item Function:\Restore-DeviceAccessibilitySettings { param($AccessibilitySettings) $script:events += 'restore' }
                Set-Item Function:\Test-AccessibilityServiceBound { param($PackageName) return $true }
                $baseline = [pscustomobject]@{ EnabledServices = 'other/.Reader:neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService'; AccessibilityEnabled = '1' }
                $result = Restart-TestCurboxCold -AccessibilitySettings $baseline -IntentArguments '--es fragment app_rule_groups' -TimeoutSeconds 2
                $result.ProcessId | Should Be 456
                ($script:events -join ',') | Should Be 'disable,am force-stop neth.iecal.curbox.debug,--es fragment app_rule_groups,restore'
                $global:DeviceTestUnexpectedAdbCalls | Should Be 0
            } finally { foreach ($name in $names) { Set-Item "Function:\$name" $originals[$name] } }
        }
        It "restores accessibility when force stop fails" {
            $names = @('Get-DeviceProcessPid', 'Disable-AccessibilityService', 'Invoke-TestDeviceShell', 'Restore-DeviceAccessibilitySettings')
            $originals = @{}; foreach ($name in $names) { $originals[$name] = (Get-Item "Function:\$name").ScriptBlock }
            $script:restored = $false
            try {
                Set-Item Function:\Get-DeviceProcessPid { param($ProcessName) return $null }
                Set-Item Function:\Disable-AccessibilityService { param($PackageName) return $true }
                Set-Item Function:\Invoke-TestDeviceShell { param($Command) throw 'stop failed' }
                Set-Item Function:\Restore-DeviceAccessibilitySettings { param($AccessibilitySettings) $script:restored = $true }
                try { Restart-TestCurboxCold -AccessibilitySettings ([pscustomobject]@{ EnabledServices = 'other/.Reader'; AccessibilityEnabled = '1' }) } catch { }
                $script:restored | Should Be $true
            } finally { foreach ($name in $names) { Set-Item "Function:\$name" $originals[$name] } }
        }
    }
    Context "Restart-DeviceAccessibilityServiceIfEnabled" {
        It "skips when the saved baseline disabled accessibility" {
            $baseline = [pscustomobject]@{ EnabledServices = 'neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService'; AccessibilityEnabled = '0' }
            $result = Restart-DeviceAccessibilityServiceIfEnabled -AccessibilitySettings $baseline
            $result.Skipped | Should Be $true
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }
    }

    Context "New-RolloverAppRuleConfig" {
        It "builds a valid AppRuleSnapshot structure with rolloverEnabled and unlockDays" {
            $snapshot = New-RolloverAppRuleConfig -TargetPackage "com.test.target" -UnlockDays @(0, 6) -AllowedMinutes 0
            $snapshot | Should Not BeNullOrEmpty
            $snapshot.appGroups.Count | Should Be 1
            $snapshot.appRules.Count | Should Be 1

            $rule = $snapshot.appRules[0]
            $rule.isActive | Should Be $true
            $rule.rolloverEnabled | Should Be $true
            $rule.guardianExtraTimeAllowed | Should Be $true
            ($rule.unlockDays -contains 0) | Should Be $true
            ($rule.unlockDays -contains 6) | Should Be $true
            $rule.allowedMinutes | Should Be 0
            ($rule.scope.includedGroupIds -contains $snapshot.appGroups[0].id) | Should Be $true
        }
    }

    Context "New-RuleRolloverPool" {
        It "creates a PSCustomObject with ruleId, accumulatedMinutes, and lastSettledUseDayId" {
            $pool = New-RuleRolloverPool -RuleId "test-rule-01" -AccumulatedMinutes 30 -LastSettledUseDayId "2026-09-19"
            $pool | Should Not BeNullOrEmpty
            $pool.ruleId | Should Be "test-rule-01"
            $pool.accumulatedMinutes | Should Be 30
            $pool.lastSettledUseDayId | Should Be "2026-09-19"
        }
    }

    Context "Test-AppRuleGuardianGrant" {
        It "returns true when matching grant is found in overrideState" {
            $overrideState = [PSCustomObject]@{
                grants = @(
                    [PSCustomObject]@{
                        ruleId = "test-rule-01"
                        useDayId = "2026-09-19"
                        grantedMillis = [long]1800000
                        grantedAtMs = [long]1760000000000
                        isFromAccumulatedPool = $true
                    }
                )
            }
            (Test-AppRuleGuardianGrant -OverrideState $overrideState -RuleId "test-rule-01" -ExpectedGrantedMillis 1800000 -IsFromAccumulatedPool $true -ExpectedUseDayId "2026-09-19") | Should Be $true
        }

        It "returns false when expected useDayId does not match" {
            $overrideState = [PSCustomObject]@{
                grants = @(
                    [PSCustomObject]@{
                        ruleId = "test-rule-01"
                        useDayId = "2026-09-18"
                        grantedMillis = [long]1800000
                        grantedAtMs = [long]1760000000000
                        isFromAccumulatedPool = $true
                    }
                )
            }
            (Test-AppRuleGuardianGrant -OverrideState $overrideState -RuleId "test-rule-01" -ExpectedGrantedMillis 1800000 -IsFromAccumulatedPool $true -ExpectedUseDayId "2026-09-19") | Should Be $false
        }

        It "returns false when isFromAccumulatedPool does not match" {
            $overrideState = [PSCustomObject]@{
                grants = @(
                    [PSCustomObject]@{
                        ruleId = "test-rule-01"
                        useDayId = "2026-09-19"
                        grantedMillis = [long]1800000
                        grantedAtMs = [long]1760000000000
                        isFromAccumulatedPool = $false
                    }
                )
            }
            (Test-AppRuleGuardianGrant -OverrideState $overrideState -RuleId "test-rule-01" -ExpectedGrantedMillis 1800000 -IsFromAccumulatedPool $true) | Should Be $false
        }

        It "returns false when ruleId does not match or grants is empty" {
            $overrideState = [PSCustomObject]@{ grants = @() }
            (Test-AppRuleGuardianGrant -OverrideState $overrideState -RuleId "test-rule-01") | Should Be $false
        }
    }

    Context "Get-RuleRolloverPool" {
        It "extracts pool by ruleId from settings object" {
            $poolObj = [PSCustomObject]@{
                ruleId = "test-rule-01"
                accumulatedMinutes = [long]25
                lastSettledUseDayId = "2026-09-19"
            }
            $settings = [PSCustomObject]@{
                appRuleRolloverState = [PSCustomObject]@{
                    pools = [PSCustomObject]@{
                        "test-rule-01" = $poolObj
                    }
                }
            }
            $result = Get-RuleRolloverPool -SettingsOrRolloverState $settings -RuleId "test-rule-01"
            $result | Should Not BeNullOrEmpty
            $result.accumulatedMinutes | Should Be 25
        }

        It "returns null when pool does not exist" {
            $settings = [PSCustomObject]@{
                appRuleRolloverState = [PSCustomObject]@{
                    pools = [PSCustomObject]@{}
                }
            }
            $result = Get-RuleRolloverPool -SettingsOrRolloverState $settings -RuleId "non-existent"
            $result | Should Be $null
        }
    }

    Context "Submit-GuardianPin" {
        AfterEach {
            $script:DeviceTestPinUiDumpHandler = $null
            $script:DeviceTestUiWaitHandler = $null
            $script:DeviceTestShellHandler = $null
            $script:DeviceTestShellOutputHandler = $null
        }
        It "uses the reflowed field, clears it and submits only after the entry appears" {
            $initial = '<hierarchy><node text="Guardian authentication"/><node password="true" text="Password" bounds="[0,0][40,40]"/></hierarchy>'
            $script:pinText = 'Password'
            $script:pinCommands = @()
            $script:DeviceTestUiWaitHandler = { param($Pattern, $TimeoutSeconds) $initial }
            $script:DeviceTestPinUiDumpHandler = {
                '<hierarchy><node text="Guardian authentication"/><node password="true" text="' + $script:pinText + '" bounds="[100,100][140,140]"/><node resource-id="android:id/button1" enabled="true" bounds="[200,200][240,240]"/></hierarchy>'
            }
            $script:DeviceTestShellHandler = {
                param($command)
                $script:pinCommands += $command
                if ($command -match '^input keyevent 123 ') { $script:pinText = '' }
                if ($command -match '^input text ') { $script:pinText = '••••' }
            }
            $script:DeviceTestShellOutputHandler = { param($command) 'mInputShown=false' }
            (Submit-GuardianPin -PinValue '9999') | Should Be $true
            ($script:pinCommands -contains 'input tap 120 120') | Should Be $true
            ($script:pinCommands -contains 'input tap 220 220') | Should Be $true
            (@($script:pinCommands | Where-Object { $_ -match '^input keyevent 123 ' }).Count) | Should Be 1
        }
        It "waits for a localized enabled button after the keyboard closes" {
            $initial = '<hierarchy><node text="Guardian authentication"/><node password="true" text="Password" bounds="[0,0][40,40]"/></hierarchy>'
            $script:pinText = 'Password'
            $script:pinCommands = @()
            $script:afterHideDumps = 0
            $script:keyboardHidden = $false
            $script:DeviceTestUiWaitHandler = { param($Pattern, $TimeoutSeconds) $initial }
            $script:DeviceTestPinUiDumpHandler = {
                $button = ''
                if ($script:keyboardHidden) {
                    $script:afterHideDumps++
                    if ($script:afterHideDumps -ge 2) { $button = '<node class="android.widget.Button" text="Continue" enabled="true" bounds="[200,200][240,240]"/>' }
                }
                '<hierarchy><node text="Guardian authentication"/><node password="true" text="' + $script:pinText + '" bounds="[100,100][140,140]"/>' + $button + '</hierarchy>'
            }
            $script:DeviceTestShellHandler = {
                param($command)
                $script:pinCommands += $command
                if ($command -match '^input keyevent 123 ') { $script:pinText = '' }
                if ($command -match '^input text ') { $script:pinText = '••••' }
                if ($command -eq 'input keyevent 4') { $script:keyboardHidden = $true }
            }
            $script:DeviceTestShellOutputHandler = { param($command) 'mInputShown=true' }
            (Submit-GuardianPin -PinValue '9999') | Should Be $true
            ($script:afterHideDumps -ge 2) | Should Be $true
            ($script:pinCommands -contains 'input tap 220 220') | Should Be $true
        }
        It "rejects disabled and invisible submit buttons" {
            $xml = '<hierarchy><node resource-id="android:id/button1" enabled="false" bounds="[0,0][40,40]"/><node class="android.widget.Button" text="계속" enabled="true" visible-to-user="false" bounds="[0,0][40,40]"/></hierarchy>'
            (Get-GuardianPinSubmitButton -Xml $xml).Found | Should Be $false
        }
        It "rejects malformed PINs before any device operation" {
            (Submit-GuardianPin -PinValue '12;34') | Should Be $false
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }
        It "requires the expected number of characters in the password field" {
            (Test-GuardianPinEntry -Xml '<hierarchy><node password="true" text="••••" /></hierarchy>' -ExpectedLength 4) | Should Be $true
            (Test-GuardianPinEntry -Xml '<hierarchy><node password="true" text="••" /></hierarchy>' -ExpectedLength 4) | Should Be $false
            (Test-GuardianPinEntry -Xml '<hierarchy><node text="••••" /></hierarchy>' -ExpectedLength 4) | Should Be $false
        }
        It "returns false when PIN dialog is not found in UI" {
            $script:DeviceTestUiWaitHandler = { param($Pattern, $TimeoutSeconds) return "<empty/>" }
            $res = Submit-GuardianPin -PinValue "1234"
            $res | Should Be $false
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }
    }

    Context "Set-DeviceRolloverState" {
        It "patches only appRuleRolloverState and refreshes both rule consumers" {
            $script:patchJson = ""
            $script:patchCommands = @()
            $script:DeviceTestTempStringPushHandler = { param($Content, $RemotePath) $script:patchJson = $Content }
            $script:DeviceTestShellHandler = { param($Command) $script:patchCommands += $Command }
            $script:DeviceTestShellOutputHandler = { param($Command) "Broadcast completed: result=-1" }

            $res = Set-DeviceRolloverState -RolloverState ([PSCustomObject]@{ pools = [PSCustomObject]@{} })

            $res | Should Be $true
            $written = $script:patchJson | ConvertFrom-Json
            @($written.PSObject.Properties.Name) -join "," | Should Be "appRuleRolloverState"
            ($script:patchCommands -contains "am broadcast -a neth.iecal.curbox.refresh.app_rules -p neth.iecal.curbox.debug") | Should Be $true
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }

        It "throws instead of reporting success when the seam rejects the patch" {
            $script:DeviceTestTempStringPushHandler = { param($Content, $RemotePath) }
            $script:DeviceTestShellHandler = { param($Command) }
            $script:DeviceTestShellOutputHandler = { param($Command) "Broadcast completed: result=0" }
            { Set-DeviceRolloverState -RolloverState ([PSCustomObject]@{}) } | Should Throw
        }
    }

    Context "Set-DeviceGuardianAuthConfig" {
        It "patches only guardianAuthConfig" {
            $script:patchJson = ""
            $script:DeviceTestTempStringPushHandler = { param($Content, $RemotePath) $script:patchJson = $Content }
            $script:DeviceTestShellHandler = { param($Command) }
            $script:DeviceTestShellOutputHandler = { param($Command) "Broadcast completed: result=-1" }

            $res = Set-DeviceGuardianAuthConfig -GuardianAuthConfig ([PSCustomObject]@{ passwordVerifier = "v" })

            $res | Should Be $true
            $written = $script:patchJson | ConvertFrom-Json
            @($written.PSObject.Properties.Name) -join "," | Should Be "guardianAuthConfig"
            $written.guardianAuthConfig.passwordVerifier | Should Be "v"
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }
    }

    Context "Set-DeviceUsageGeneration" {
        It "patches only useDayGenerationStartedAtMs and returns it" {
            $script:patchJson = ""
            $script:DeviceTestTempStringPushHandler = { param($Content, $RemotePath) $script:patchJson = $Content }
            $script:DeviceTestShellHandler = { param($Command) }
            $script:DeviceTestShellOutputHandler = { param($Command) "Broadcast completed: result=-1" }

            $res = Set-DeviceUsageGeneration -GenerationStartedAtMs 1234567890123

            $res | Should Be 1234567890123
            $script:patchJson | Should Be '{"useDayGenerationStartedAtMs":1234567890123}'
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }
    }

    Context "Set-DeviceUseDayResetTime" {
        It "rejects an invalid clock time before reading settings or writing to the device" {
            $script:settingsReadCount = 0
            $script:DeviceTestSettingsReader = { param($PackageName, $AsObject) $script:settingsReadCount++; return [PSCustomObject]@{} }

            $result = Set-DeviceUseDayResetTime -Hour 24 -Minute 0

            $result | Should Be $false
            $script:settingsReadCount | Should Be 0
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }

        It "patches only the reset fields and refreshes both rule consumers" {
            $script:patchJson = ""
            $script:settingsCommands = @()
            $script:DeviceTestTempStringPushHandler = { param($Content, $RemotePath) $script:patchJson = $Content }
            $script:DeviceTestShellHandler = { param($Command) $script:settingsCommands += $Command }
            $script:DeviceTestShellOutputHandler = { param($Command) "Broadcast completed: result=-1" }

            $result = Set-DeviceUseDayResetTime -Hour 1 -Minute 15

            $result | Should Be $true
            $written = $script:patchJson | ConvertFrom-Json
            $written.useDayResetHour | Should Be 1
            $written.useDayResetMinute | Should Be 15
            (@($written.PSObject.Properties.Name) | Sort-Object) -join "," | Should Be "useDayResetHour,useDayResetMinute"
            ($script:settingsCommands -contains "am broadcast -a neth.iecal.curbox.refresh.app_rules -p neth.iecal.curbox.debug") | Should Be $true
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }
    }

    Context "Set-DeviceAppRuleSnapshot" {
        It "replaces only appRuleSnapshot through the seam and refreshes the app rules" {
            $newSnapshot = [PSCustomObject]@{
                appGroups = @()
                appRules = @([PSCustomObject]@{ id = "new-rule"; guardianExtraTimeAllowed = $true })
            }
            $script:settingsJson = ""
            $script:settingsCommands = @()
            $script:DeviceTestTempStringPushHandler = { param($Content, $RemotePath) $script:settingsJson = $Content }
            $script:DeviceTestShellHandler = { param($Command) $script:settingsCommands += $Command }
            $script:DeviceTestShellOutputHandler = { param($Command) "Broadcast completed: result=-1" }

            $result = Set-DeviceAppRuleSnapshot -AppRuleSnapshot $newSnapshot

            $result | Should Be $true
            $written = $script:settingsJson | ConvertFrom-Json
            @($written.PSObject.Properties.Name) -join "," | Should Be "appRuleSnapshot"
            $written.appRuleSnapshot.appRules[0].id | Should Be "new-rule"
            ($script:settingsCommands -contains "am broadcast -a neth.iecal.curbox.refresh.app_rules -p neth.iecal.curbox.debug") | Should Be $true
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }

        It "throws when the seam rejects the snapshot" {
            $script:DeviceTestTempStringPushHandler = { param($Content, $RemotePath) }
            $script:DeviceTestShellHandler = { param($Command) }
            $script:DeviceTestShellOutputHandler = { param($Command) "Broadcast completed: result=1" }
            { Set-DeviceAppRuleSnapshot -AppRuleSnapshot ([PSCustomObject]@{ appGroups = @(); appRules = @() }) } | Should Throw
        }
    }

    Context "Inject-TestAppRules read back" {
        BeforeEach {
            $script:DeviceTestShellHandler = { param($Command) }
            $script:DeviceTestTempStringPushHandler = { param($Content, $RemotePath) }
            $script:wanted = New-DailyLimitAppRuleConfig -TargetPackage "com.test.app" -AllowedMinutes 0 -RuleId "r1"
            # What the app stores: the same values, with sets serialized in any order.
            $script:stored = ($script:wanted | ConvertTo-Json -Depth 20 -Compress) | ConvertFrom-Json
            $script:stored.appRules[0].weekdays = @(6, 5, 4, 3, 2, 1, 0)
            $script:DeviceTestSettingsReader = { [PSCustomObject]@{ appRuleSnapshot = $script:stored } }
        }

        It "accepts the stored form of the injected rules" {
            { Inject-TestAppRules -AppRuleSnapshot $script:wanted -PreserveOverrides -ApplyTimeoutSeconds 0 } | Should Not Throw
        }

        It "throws when the rules were not stored" {
            $script:stored = '{"appGroups":[],"appRules":[]}' | ConvertFrom-Json
            { Inject-TestAppRules -AppRuleSnapshot $script:wanted -PreserveOverrides -ApplyTimeoutSeconds 0 } | Should Throw "were not applied"
        }

        It "throws when an older rule with the same id is still stored" {
            $script:stored.appRules[0].allowedMinutes = 30
            { Inject-TestAppRules -AppRuleSnapshot $script:wanted -PreserveOverrides -ApplyTimeoutSeconds 0 } | Should Throw "allowedMinutes"
        }

        It "throws when the stored group still holds another app" {
            $script:stored.appGroups[0].selectedPackages = @("com.other.app")
            { Inject-TestAppRules -AppRuleSnapshot $script:wanted -PreserveOverrides -ApplyTimeoutSeconds 0 } | Should Throw "selectedPackages"
        }

        It "ignores an injected property that the app model does not have" {
            $script:wanted.appRules[0] | Add-Member -NotePropertyName "autoAppRuleSchedule" -NotePropertyValue $false
            { Inject-TestAppRules -AppRuleSnapshot $script:wanted -PreserveOverrides -ApplyTimeoutSeconds 0 } | Should Not Throw
        }

        It "ignores membership history that the app rewrites on a group edit" {
            $script:stored.appGroups[0].membershipHistory = @()
            { Inject-TestAppRules -AppRuleSnapshot $script:wanted -PreserveOverrides -ApplyTimeoutSeconds 0 } | Should Not Throw
        }
    }

    Context "Block overlay window query" {
        It "keeps the grep alternation inside single quotes" {
            # PowerShell 5.1 drops embedded double quotes, and the device shell then reads | as a pipe.
            $script:command = ""
            $script:DeviceTestShellOutputHandler = { param($Command) $script:command = $Command }

            Get-TestDeviceBlockOverlayCount | Out-Null

            $script:command | Should Not Match '"'
            $script:command | Should Match "'ty=ACCESSIBILITY_OVERLAY\|ty=2032'"
        }

        It "counts the overlay that the launch sample returned and keeps the command quote free" {
            $script:command = ""
            $script:DeviceTestShellOutputHandler = {
                param($Command)
                $script:command = $Command
                "  mAttrs={(0,0)(fillxfill) ty=ACCESSIBILITY_OVERLAY fmt=TRANSLUCENT}"
            }

            (Start-TestAppSamplingBlockOverlay -PackageName "com.test.app" -ActivityName ".Main") | Should Be 1

            $script:command | Should Match '^am start -n com\.test\.app/com\.test\.app\.Main'
            $script:command | Should Not Match '"'
        }

        It "returns zero when no sample saw the overlay" {
            $script:DeviceTestShellOutputHandler = { param($Command) "" }
            (Start-TestAppSamplingBlockOverlay -PackageName "com.test.app") | Should Be 0
        }
    }

    Context "Judgements that device scripts make on device text" {
        It "requires the target app itself in the focused window" {
            $target = "mCurrentFocus=Window{1 u0 com.test.app/com.test.app.Main}`n mFocusedApp=ActivityRecord{2 u0 com.test.app/.Main t1}"
            $launcher = "mCurrentFocus=Window{3 u0 com.zui.launcher/.Launcher}`n mFocusedApp=ActivityRecord{2 u0 com.test.app/.Main t1}"
            $other = "mCurrentFocus=Window{4 u0 com.test.app.other/.Main}"
            (Test-TargetAppFocused -RawFocus $target -PackageName "com.test.app") | Should Be $true
            (Test-TargetAppFocused -RawFocus $launcher -PackageName "com.test.app") | Should Be $false
            (Test-TargetAppFocused -RawFocus $other -PackageName "com.test.app") | Should Be $false
        }

        It "counts guardian screens that started before the planned minute" {
            $early = '         1796131139.900  1130  1157 I ActivityTaskManager: START u0 {cmp=neth.iecal.curbox.debug/neth.iecal.curbox.ui.activity.GuardianApprovalActivity}'
            $onTime = '         1796131140.200  1130  1157 I ActivityTaskManager: START u0 {cmp=neth.iecal.curbox.debug/neth.iecal.curbox.ui.activity.GuardianApprovalActivity}'
            (Get-EarlyGuardianStartCount -LogcatText "$early`n$onTime" -SinceMs 1796131100000 -BoundaryMs 1796131140000) | Should Be 1
            (Get-EarlyGuardianStartCount -LogcatText $onTime -SinceMs 1796131100000 -BoundaryMs 1796131140000) | Should Be 0
        }

        It "reads the current total only from its own field" {
            $zero = '<hierarchy><node resource-id="neth.iecal.curbox.debug:id/current_total" text="Current total extra time: 0 minutes"/></hierarchy>'
            $korean = '<hierarchy><node resource-id="neth.iecal.curbox.debug:id/current_total" text="현재 총 추가 시간 30분"/></hierarchy>'
            $zeroElsewhere = '<hierarchy><node text="0"/><node resource-id="neth.iecal.curbox.debug:id/current_total" text="Current total extra time: 15 minutes"/></hierarchy>'
            (Get-GuardianCurrentTotalMinutes -Xml $zero) | Should Be 0
            (Get-GuardianCurrentTotalMinutes -Xml $korean) | Should Be 30
            (Get-GuardianCurrentTotalMinutes -Xml $zeroElsewhere) | Should Be 15
            (Get-GuardianCurrentTotalMinutes -Xml '<hierarchy><node text="0"/></hierarchy>') | Should BeNullOrEmpty
        }

        It "needs one toast record that holds both the package and the message" {
            $ours = '    TextToastRecord{1a2b 4321:neth.iecal.curbox.debug/u0a266 isSystemToast=false token=android.os.BinderProxy@1 text=That password is wrong. duration=1}'
            $separate = "    TextToastRecord{1a2b 99:com.other.app/u0a1 isSystemToast=false token=x text=That password is wrong. duration=1}`n  NotificationRecord(pkg=neth.iecal.curbox.debug)"
            $otherMessage = '    TextToastRecord{1a2b 4321:neth.iecal.curbox.debug/u0a266 isSystemToast=false token=x text=Saved. duration=0}'
            (Test-ToastFromPackage -Text $ours -PackageName "neth.iecal.curbox.debug" -Message "That password is wrong.") | Should Be $true
            (Test-ToastFromPackage -Text $separate -PackageName "neth.iecal.curbox.debug" -Message "That password is wrong.") | Should Be $false
            (Test-ToastFromPackage -Text $otherMessage -PackageName "neth.iecal.curbox.debug" -Message "That password is wrong.") | Should Be $false
        }

        It "lists the rules that the newest guardian screen line named" {
            $old = '         1796131100.000  1  1 I GuardianApprovalE2E: activity_created instance=1 screen=a restored_state=false package=p denials=NightRule denial_ids=n selected_rule=n'
            $created = '         1796131200.000  1  1 I GuardianApprovalE2E: activity_created instance=2 screen=b restored_state=false package=p denials=E2E direct grant|NightRule denial_ids=d|n selected_rule=d'
            $reused = '         1796131201.000  1  1 I GuardianApprovalE2E: screen_reused previous=b current=c package=p denials=NightRule'
            (@(Get-GuardianDenialRuleNames -LogText "$old`n$created" -SinceMs 1796131150000) -join ',') | Should Be 'E2E direct grant,NightRule'
            (@(Get-GuardianDenialRuleNames -LogText "$created`n$reused" -SinceMs 1796131150000) -join ',') | Should Be 'NightRule'
            @(Get-GuardianDenialRuleNames -LogText $old -SinceMs 1796131150000).Count | Should Be 0
        }
    }

    Context "Denial flow after an app rule denial (overlay ticket 13)" {
        # Real ActivityTaskManager lines from a debug device run (logcat -v epoch).
        # A denied app start is followed by the service's Home, then the guardian screen.
        BeforeEach {
            $script:coco = 'com.kigle.cocobi.playone'
            $script:launchLine = '         1796131104.871  1130  1921 I ActivityTaskManager: START u0 {act=android.intent.action.MAIN cat=[android.intent.category.LAUNCHER] flg=0x10200000 cmp=com.kigle.cocobi.playone/com.unity3d.player.UnityPlayerActivity} with LAUNCH_SINGLE_TASK from uid 2000 (startActivityAsUser) (BAL_ALLOW_PERMISSION) result code=0'
            $script:serviceHomeLine = '         1796131105.449  1130  1157 I ActivityTaskManager: START u0 {act=android.intent.action.MAIN cat=[android.intent.category.HOME] flg=0x10000100 cmp=com.zui.launcher/.drawer.DrawerLauncher (has extras)} with LAUNCH_SINGLE_TASK from uid 0 (startHomeActivity: startDockOrHome:0:0:0) (BAL_ALLOW_ALLOWLISTED_UID) result code=2'
            $script:guardianLine = '         1796131105.697  1130  4297 I ActivityTaskManager: START u0 {flg=0x30000000 xflg=0x4 cmp=neth.iecal.curbox.debug/neth.iecal.curbox.ui.activity.GuardianApprovalActivity (has extras)} with LAUNCH_SINGLE_TOP from uid 10266 (startActivityAsUser) (BAL_ALLOW_NON_APP_VISIBLE_WINDOW) result code=0'
            $script:backHomeLine = '         1796131117.020  1130  3537 I ActivityTaskManager: START u0 {act=android.intent.action.MAIN cat=[android.intent.category.HOME] flg=0x10000000 xflg=0x4 cmp=com.zui.launcher/.drawer.DrawerLauncher} with LAUNCH_SINGLE_TASK from uid 10266 (startActivityAsUser) (sr=107423371) (BAL_ALLOW_VISIBLE_WINDOW) result code=2'
            $script:relaunchLine = '         1796131123.308  1130 12972 I ActivityTaskManager: START u0 {act=android.intent.action.MAIN cat=[android.intent.category.LAUNCHER] flg=0x10200000 cmp=com.kigle.cocobi.playone/com.unity3d.player.UnityPlayerActivity} with LAUNCH_SINGLE_TASK from uid 2000 (startActivityAsUser) (BAL_ALLOW_PERMISSION) result code=2'
            $script:serviceHome2Line = '         1796131123.571  1130  1157 I ActivityTaskManager: START u0 {act=android.intent.action.MAIN cat=[android.intent.category.HOME] flg=0x10000100 cmp=com.zui.launcher/.drawer.DrawerLauncher (has extras)} with LAUNCH_SINGLE_TASK from uid 0 (startHomeActivity: startDockOrHome:0:0:0) (BAL_ALLOW_ALLOWLISTED_UID) result code=2'
            $script:guardian2Line = '         1796131123.887  1130  4297 I ActivityTaskManager: START u0 {flg=0x30000000 xflg=0x4 cmp=neth.iecal.curbox.debug/neth.iecal.curbox.ui.activity.GuardianApprovalActivity (has extras)} with LAUNCH_SINGLE_TOP from uid 10266 (startActivityAsUser) (BAL_ALLOW_NON_APP_VISIBLE_WINDOW) result code=0'
            $script:noiseLine = '         1796131105.100  1130  1157 I ActivityTaskManager: START u0 {act=android.intent.action.MAIN cat=[android.intent.category.LAUNCHER] cmp=neth.iecal.curbox.debug/neth.iecal.curbox.ui.activity.FragmentActivity} with LAUNCH_SINGLE_TOP from uid 2000 result code=0'
            $script:guardianFocus = 'mCurrentFocus=Window{23cfc8a u0 neth.iecal.curbox.debug/neth.iecal.curbox.ui.activity.GuardianApprovalActivity}'
            $script:targetFocus = 'mCurrentFocus=Window{594a1a4 u0 com.kigle.cocobi.playone/com.unity3d.player.UnityPlayerActivity}'
        }

        It "counts one flow when Home precedes the guardian screen" {
            $log = @($script:launchLine, $script:noiseLine, $script:serviceHomeLine, $script:guardianLine) -join "`n"

            $summary = Get-DenialFlowSummary -LogcatText $log -TargetPackage $script:coco

            $summary.Flows | Should Be 1
            $summary.TargetStartCount | Should Be 1
            $summary.GuardianStartCount | Should Be 1
            $summary.Violations | Should Be 0
            ($summary.HomeToGuardianGapsMs -join ',') | Should Be '248'
        }

        It "counts a second flow after BACK and a relaunch, ignoring the Home that BACK sends" {
            $log = @(
                $script:launchLine, $script:serviceHomeLine, $script:guardianLine,
                $script:backHomeLine, $script:relaunchLine, $script:serviceHome2Line, $script:guardian2Line
            ) -join "`n"

            $summary = Get-DenialFlowSummary -LogcatText $log -TargetPackage $script:coco

            $summary.Flows | Should Be 2
            $summary.TargetStartCount | Should Be 2
            $summary.GuardianStartCount | Should Be 2
            $summary.Violations | Should Be 0
            ($summary.HomeToGuardianGapsMs -join ',') | Should Be '248,316'
        }

        It "flags a second guardian screen start inside one flow" {
            $log = @($script:launchLine, $script:serviceHomeLine, $script:guardianLine, $script:guardian2Line) -join "`n"

            $summary = Get-DenialFlowSummary -LogcatText $log -TargetPackage $script:coco

            $summary.Flows | Should Be 1
            $summary.GuardianStartCount | Should Be 2
            $summary.Violations | Should Be 1
        }

        It "flags a guardian screen that opens without Home after the app start" {
            # A Home sent before the app start (for example by the harness) must not count.
            $log = @($script:serviceHomeLine, $script:launchLine, $script:guardianLine) -join "`n"

            $summary = Get-DenialFlowSummary -LogcatText $log -TargetPackage $script:coco

            $summary.Flows | Should Be 0
            $summary.Violations | Should Be 1
        }

        It "accepts a denial of an app that was already in front (no app start line)" {
            $log = @($script:serviceHomeLine, $script:guardianLine) -join "`n"

            $summary = Get-DenialFlowSummary -LogcatText $log -TargetPackage $script:coco

            $summary.Flows | Should Be 1
            $summary.TargetStartCount | Should Be 0
            $summary.Violations | Should Be 0
        }

        It "ignores lines at or before the since time" {
            $log = @($script:launchLine, $script:serviceHomeLine, $script:guardianLine) -join "`n"

            $summary = Get-DenialFlowSummary -LogcatText $log -TargetPackage $script:coco -SinceMs 1796131105449

            $summary.HomeStartCount | Should Be 0
            $summary.Flows | Should Be 0
            $summary.GuardianStartCount | Should Be 1
            $summary.Violations | Should Be 1
        }

        It "returns an empty summary for empty logcat text" {
            $summary = Get-DenialFlowSummary -LogcatText "" -TargetPackage $script:coco

            $summary.Flows | Should Be 0
            $summary.GuardianStartCount | Should Be 0
            $summary.Violations | Should Be 0
        }

        It "counts only the block overlay window type from a window dump" {
            # Debug device dumps print the type name, the test device prints the number.
            $named = "    mAttrs={(0,0)(fillxfill) gr=TOP START CENTER sim={adjust=pan} ty=ACCESSIBILITY_OVERLAY`n  mCurrentFocus=Window{850fd59 u0 neth.iecal.curbox.debug}"
            $numeric = "    mAttrs={(0,0)(fillxfill) gr=TOP START CENTER sim={adjust=pan} ty=2032`n    mAttrs={(0,0)(fillxfill) gr=TOP START CENTER ty=2032"
            $otherTypes = "    mAttrs={(0,0)(1200x80) ty=APPLICATION_OVERLAY`n    mAttrs={(0,0)(fillxfill) ty=20320"

            (Get-BlockOverlayWindowCount -WindowDump $named) | Should Be 1
            (Get-BlockOverlayWindowCount -WindowDump $numeric) | Should Be 2
            (Get-BlockOverlayWindowCount -WindowDump $otherTypes) | Should Be 0
            (Get-BlockOverlayWindowCount -WindowDump "") | Should Be 0
        }

        It "waits for a complete flow and guardian focus" {
            $script:waitLog = @($script:launchLine, $script:serviceHomeLine, $script:guardianLine) -join "`n"
            $script:DeviceTestShellOutputHandler = {
                param($Command)
                if ($Command -match 'logcat') { return $script:waitLog }
                return $script:guardianFocus
            }

            $result = Wait-ForDenialFlow -TargetPackage $script:coco -SinceMs 1796131104000 -TimeoutSeconds 1 -PollIntervalMilliseconds 1

            $result.Success | Should Be $true
            $result.Summary.Flows | Should Be 1
            $global:DeviceTestUnexpectedAdbCalls | Should Be 0
        }

        It "does not pass when a guardian screen opened without Home" {
            # The second guardian START has no Home of its own.
            $script:waitLog = @($script:launchLine, $script:serviceHomeLine, $script:guardianLine, $script:guardian2Line) -join "`n"
            $script:DeviceTestShellOutputHandler = {
                param($Command)
                if ($Command -match 'logcat') { return $script:waitLog }
                return $script:guardianFocus
            }

            $result = Wait-ForDenialFlow -TargetPackage $script:coco -SinceMs 1796131104000 -TimeoutSeconds 1 -PollIntervalMilliseconds 1

            $result.Summary.Violations | Should Be 1
            $result.Success | Should Be $false
        }

        It "does not pass on a guardian screen left over from before the launch" {
            $script:waitLog = @($script:launchLine, $script:serviceHomeLine, $script:guardianLine) -join "`n"
            $script:DeviceTestShellOutputHandler = {
                param($Command)
                if ($Command -match 'logcat') { return $script:waitLog }
                return $script:guardianFocus
            }

            $result = Wait-ForDenialFlow -TargetPackage $script:coco -SinceMs 1796131200000 -TimeoutSeconds 1 -PollIntervalMilliseconds 1

            $result.Success | Should Be $false
        }

        It "does not pass while the denied app is still in front" {
            $script:waitLog = @($script:launchLine, $script:serviceHomeLine, $script:guardianLine) -join "`n"
            $script:DeviceTestShellOutputHandler = {
                param($Command)
                if ($Command -match 'logcat') { return $script:waitLog }
                return $script:targetFocus
            }

            $result = Wait-ForDenialFlow -TargetPackage $script:coco -SinceMs 1796131104000 -TimeoutSeconds 1 -PollIntervalMilliseconds 1

            $result.Success | Should Be $false
            $result.Focus.RawFocus | Should Match 'cocobi'
        }
    }
}

Describe "All apps rule spares Home and Curbox" {
    BeforeEach {
        . "$PSScriptRoot/../lib/device-test-common.ps1"

        $script:surfaceOverlay = ""
        $script:surfaceLogcat = ""
        $script:surfaceFocus = "  mCurrentFocus=Window{1a u0 com.example.launcher/com.example.launcher.Home}"
        $script:DeviceTestShellOutputHandler = {
            param($Command)
            if ($Command -like 'date *') { return '1796131104000' }
            if ($Command -like 'logcat *') { return $script:surfaceLogcat }
            if ($Command -like '*ty=ACCESSIBILITY_OVERLAY*') { return $script:surfaceOverlay }
            if ($Command -like '*mCurrentFocus*') { return $script:surfaceFocus }
            throw "Unexpected device command: $Command"
        }
        function Measure-FixtureHome {
            Measure-TestSurfaceBlocking -PackageName 'com.example.launcher' -ActivityName '.Home' `
                -FocusPattern 'mCurrentFocus=Window\{[^}]* com\.example\.launcher/' -ObserveSeconds 0 -SettleMilliseconds 0
        }
        $script:guardianStart = '  1796131105.000  1000  1100 I ActivityTaskManager: START u0 {cmp=neth.iecal.curbox.debug/neth.iecal.curbox.ui.activity.GuardianApprovalActivity} from uid 10001'
        $script:overlayLine = '    mAttrs={(0,0)(fillxfill) ty=2032 fmt=TRANSLUCENT}'
    }
    AfterEach { $script:DeviceTestShellOutputHandler = $null }

    It "reports nothing when the screen is left alone" {
        @(Get-SurfaceBlockingViolations (Measure-FixtureHome)).Count | Should Be 0
    }
    It "reports the guardian screen, the overlay and the lost focus of a blocked screen" {
        $script:surfaceOverlay = $script:overlayLine
        $script:surfaceLogcat = $script:guardianStart
        $script:surfaceFocus = "  mCurrentFocus=Window{2b u0 neth.iecal.curbox.debug/neth.iecal.curbox.ui.activity.GuardianApprovalActivity}"
        $text = @(Get-SurfaceBlockingViolations (Measure-FixtureHome)) -join '; '
        $text | Should Match 'guardian screen started 1 time'
        $text | Should Match '1 block overlay window'
        $text | Should Match 'did not have focus in 1 of 1'
    }
    It "does not count a guardian screen that started before the measurement" {
        $script:surfaceLogcat = $script:guardianStart -replace '1796131105', '1796131100'
        @(Get-SurfaceBlockingViolations (Measure-FixtureHome)).Count | Should Be 0
    }
    It "fails on an overlay alone" {
        $script:surfaceOverlay = $script:overlayLine
        @(Get-SurfaceBlockingViolations (Measure-FixtureHome)) -join '; ' | Should Be '1 block overlay window(s) were drawn'
    }
    It "fails when another screen is in front without any block sign" {
        $script:surfaceFocus = "  mCurrentFocus=Window{3c u0 com.example.other/com.example.other.Main}"
        @(Get-SurfaceBlockingViolations (Measure-FixtureHome)) -join '; ' | Should Match '^the screen did not have focus'
    }

    It "limits the all apps rule to today and ends it after the duration" {
        $rule = (New-AllAppsAppRuleConfig -DeviceClock '14 05 59 3' -DurationMinutes 10).appRules[0]
        $rule.scope.includeAllApps | Should Be $true
        $rule.allowedMinutes | Should Be 0
        @($rule.weekdays) -join ',' | Should Be '3'
        $rule.timeRanges[0].startMinute | Should Be 845
        $rule.timeRanges[0].endMinute | Should Be 855
    }
    It "wraps the end of the rule past midnight" {
        $rule = (New-AllAppsAppRuleConfig -DeviceClock '23 55 00 6' -DurationMinutes 10).appRules[0]
        $rule.timeRanges[0].startMinute | Should Be 1435
        $rule.timeRanges[0].endMinute | Should Be 5
    }
    It "refuses a duration the app would read as a whole day" {
        { New-AllAppsAppRuleConfig -DeviceClock '10 00 00 1' -DurationMinutes 1440 } | Should Throw
        { New-AllAppsAppRuleConfig -DeviceClock '10 00 00 1' -DurationMinutes 0 } | Should Throw
    }
    It "refuses a clock it cannot read instead of using midnight" {
        { New-AllAppsAppRuleConfig -DeviceClock '' } | Should Throw
    }

    It "reads the default Home activity" {
        $homeApp = Get-HomeActivityFromResolveOutput "priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true`ncom.example.launcher/.Home"
        $homeApp.PackageName | Should Be 'com.example.launcher'
        $homeApp.ActivityName | Should Be '.Home'
    }
    It "refuses the chooser and an empty answer" {
        { Get-HomeActivityFromResolveOutput "android/com.android.internal.app.ResolverActivity" } | Should Throw
        { Get-HomeActivityFromResolveOutput "No activity found" } | Should Throw
    }
}

} finally {
    $env:PATH = $script:OfflineAdbOriginalPath
    if ($script:OfflineAdbHadScriptFunction) {
        Set-Item -Path Function:\adb -Value $script:OfflineAdbScriptFunction -Force
    } else {
        Remove-Item -Path Function:\adb -ErrorAction SilentlyContinue
    }
    if ($script:OfflineAdbHadGlobalFunction) {
        Set-Item -Path Function:\global:adb -Value $script:OfflineAdbGlobalFunction -Force
    } else {
        Remove-Item -Path Function:\global:adb -ErrorAction SilentlyContinue
    }
    if ($script:OfflineAdbHadGlobalCounter) {
        $global:DeviceTestUnexpectedAdbCalls = $script:OfflineAdbGlobalCounter
    } else {
        Remove-Variable -Name DeviceTestUnexpectedAdbCalls -Scope Global -ErrorAction SilentlyContinue
    }
}




Describe "Focus mode helpers" {
    BeforeEach {
        . "$PSScriptRoot/../lib/device-test-common.ps1"
    }

    $blocked = "com.android.calculator2"
    $allowed = "com.google.android.deskclock"
    $launcherFocus = "mCurrentFocus=Window{1 u0 com.android.launcher3/com.android.launcher3.Launcher}"
    $blockedFocus = "mCurrentFocus=Window{2 u0 $blocked/$blocked.Calculator}"
    $allowedFocus = "mCurrentFocus=Window{3 u0 $allowed/com.android.deskclock.DeskClock}"

    function New-Start([long]$Ms, [string]$What) {
        $intent = if ($What -eq "HOME") { "act=android.intent.action.MAIN cat=[android.intent.category.HOME] cmp=com.android.launcher3/.Launcher" } else { "cmp=$What/.Main" }
        "{0}.{1:000}  100  200 I ActivityTaskManager: START u0 {{{2}}} from uid 2000" -f [math]::Floor($Ms / 1000), ($Ms % 1000), $intent
    }
    function New-Log { ($args | ForEach-Object { New-Start $_[0] $_[1] }) -join "`n" }

    function Get-Reopen([string]$Log, [string]$Focus) {
        Get-FocusModeStepVerdict -LogcatText $Log -RawFocus $Focus -SinceMs 1000 `
            -LaunchPackages @($blocked, $blocked) -ExpectedHomeStarts 2 -FrontPackage $blocked -ExpectedInFront $false
    }

    It "passes a quick reopen that was sent Home again" {
        $log = New-Log @(2000, $blocked) @(2300, "HOME") @(2400, $blocked) @(3400, "HOME")
        $verdict = Get-Reopen $log $launcherFocus
        $verdict.Status | Should Be "PASS"
        $verdict.ReopenGapMs | Should Be 100
    }

    It "fails a quick reopen that got no second Home and stayed in front" {
        $log = New-Log @(2000, $blocked) @(2300, "HOME") @(2400, $blocked)
        (Get-Reopen $log $blockedFocus).Status | Should Be "FAIL"
    }

    It "fails a quick reopen that stayed in front although Home was counted twice" {
        $log = New-Log @(2000, $blocked) @(2300, "HOME") @(2400, $blocked) @(3400, "HOME")
        (Get-Reopen $log $blockedFocus).Status | Should Be "FAIL"
    }

    It "fails when Home keeps being pressed" {
        $log = New-Log @(2000, $blocked) @(2300, "HOME") @(2400, $blocked) @(3400, "HOME") @(4500, "HOME")
        (Get-Reopen $log $launcherFocus).Status | Should Be "FAIL"
    }

    It "fails, not invalidates, when focus mode never pressed Home" {
        $log = New-Log @(2000, $blocked) @(5000, $blocked)
        (Get-Reopen $log $blockedFocus).Status | Should Be "FAIL"
    }

    It "invalidates a second launch that came too long after Home" {
        $log = New-Log @(2000, $blocked) @(2300, "HOME") @(3250, $blocked) @(4400, "HOME")
        (Get-Reopen $log $launcherFocus).Status | Should Be "INVALID"
    }

    It "invalidates a second launch that came before Home" {
        $log = New-Log @(2000, $blocked) @(2100, $blocked) @(2300, "HOME") @(3400, "HOME")
        (Get-Reopen $log $launcherFocus).Status | Should Be "INVALID"
    }

    It "invalidates a step whose app never started" {
        $log = New-Log @(2000, $blocked) @(2300, "HOME") @(3400, "HOME")
        (Get-Reopen $log $launcherFocus).Status | Should Be "INVALID"
        (Get-Reopen "" $launcherFocus).Status | Should Be "INVALID"
    }

    It "ignores lines from before the step" {
        $log = New-Log @(500, $blocked) @(600, "HOME") @(2000, $blocked) @(2400, $blocked)
        (Get-Reopen $log $blockedFocus).HomeStarts | Should Be 0
    }

    It "needs the allowed app in front with exactly one Home after it replaced the blocked app" {
        $check = {
            param($Log, $Focus)
            (Get-FocusModeStepVerdict -LogcatText $Log -RawFocus $Focus -SinceMs 1000 `
                -LaunchPackages @($blocked, $allowed) -ExpectedHomeStarts 1 -FrontPackage $allowed -ExpectedInFront $true).Status
        }
        $once = New-Log @(2000, $blocked) @(2300, "HOME") @(2400, $allowed)
        $twice = New-Log @(2000, $blocked) @(2300, "HOME") @(2400, $allowed) @(3400, "HOME")
        & $check $once $allowedFocus | Should Be "PASS"
        & $check $once $launcherFocus | Should Be "FAIL"
        & $check $twice $allowedFocus | Should Be "FAIL"
    }

    It "does not pass when no focused window can be read" {
        $log = New-Log @(2000, $blocked) @(2300, "HOME") @(2400, $blocked) @(3400, "HOME")
        (Get-Reopen $log "mCurrentFocus=null").Status | Should Be "FAIL"
    }

    It "keeps one group and one package as JSON arrays" {
        $fields = New-FocusModeSettingsFields -SelectedPackage $blocked -BlockMode BLOCK_SELECTED -EndTimeMs 5000 -GroupId "g"
        $json = ConvertTo-Json -InputObject $fields -Depth 25 -Compress
        ($json -match '"manualFocusGroups":\[\{') | Should Be $true
        ($json -match '"packages":\["com\.android\.calculator2"\]') | Should Be $true
        ($json -match '"keywords":\[\]') | Should Be $true
        $fields.activeManualFocusGroupId.first | Should Be "g"
        $fields.activeManualFocusGroupId.second | Should Be 5000
    }
}
