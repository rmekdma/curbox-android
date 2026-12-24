# Reads `am instrument -r` output. The `OK (n tests)` line counts skipped tests as run, so callers
# judge each test by its status code.

# One object per finished test, with Name "class#method" and the final Code:
# 0 passed, -1 error, -2 failure, -3 ignored, -4 assumption not met.
function Get-InstrumentationResults([string]$Output) {
    $class = ''
    $test = ''
    foreach ($line in ($Output -split '\r?\n')) {
        if ($line -match '^INSTRUMENTATION_STATUS: class=(.+)$') { $class = $Matches[1] }
        elseif ($line -match '^INSTRUMENTATION_STATUS: test=(.+)$') { $test = $Matches[1] }
        elseif ($line -match '^INSTRUMENTATION_STATUS_CODE: (-?\d+)$' -and [int]$Matches[1] -ne 1) {
            [pscustomobject]@{ Name = "$class#$test"; Code = [int]$Matches[1] }
        }
    }
}

function Get-InstrumentationSkippedTests([string]$Output) {
    Get-InstrumentationResults $Output | Where-Object { $_.Code -eq -3 -or $_.Code -eq -4 } | ForEach-Object { $_.Name }
}
