#requires -Version 5.1
# Offline contract tests. Invoke-RestMethod is shadowed for the entire test.
[CmdletBinding()]
param([Parameter(Mandatory)][string]$OutputDirectory)
$ErrorActionPreference = 'Stop'
$monitor = Join-Path $PSScriptRoot 'migration-monitor.ps1'
$previous = $env:DF_MIGRATION_TOKEN
$env:DF_MIGRATION_TOKEN = 'synthetic-opaque-value'
$passed = 0

function Assert-Case($condition, $description) {
    if (!$condition) { throw "$scenario failed at $description" }
}

function Invoke-RestMethod($Uri, $Method, $Headers, $TimeoutSec, $MaximumRedirection, $ErrorAction) {
    if ($Headers.Authorization -cne "Bearer $env:DF_MIGRATION_TOKEN" -or $MaximumRedirection -ne 0 -or $TimeoutSec -le 0) {
        throw 'Bad request'
    }
    $address = [uri]$Uri
    $path = $address.PathAndQuery
    $state.calls.Add("$Method $path")
    if ($Method -eq 'GET' -and $path -match '/projects/9/tasks\?page=([12])&size=1&statusGroup=all$') {
        $page = [int]$Matches[1]
        if ($page -eq 1) { $state.reads++ }
        $item = if ($page -eq 1) { $state.first } else { $state.second }
        if ($scenario -eq 'settle' -and $page -eq 1 -and $state.reads -eq 2) { $item.status = 4 }
        if ($scenario -eq 'duplicate' -and $page -eq 2) { $item = $state.first }
        $total = if ($scenario -eq 'empty') { 0 } elseif ($scenario -eq 'drift' -and $page -eq 2) { 3 } else { 2 }
        return @{code=0; data=@{current=$page; size=1; total=$total; records=@($item)}}
    }
    if ($Method -eq 'GET' -and $path -match '/tasks/11/diagnostics$') {
        $info = @{taskId=11; projectId=9; executionGeneration=5; status=$state.first.status
            requiresManualReconciliation=$false; protectionReasons=@()}
        switch ($scenario) {
            'protected' { $info.protectionReasons = @('shardCommitPending') }
            'missing' { $info.Remove('requiresManualReconciliation') }
            'changed' { $info.executionGeneration++ }
            'wrongState' { if ($state.posts.Count) { $info.status = 7 } }
        }
        return @{code=0; data=$info}
    }
    if ($Method -eq 'POST' -and $path -match '/tasks/11/(retry|start)$') {
        $action = $Matches[1]
        $state.posts.Add($action)
        if ($action -eq 'retry') {
            if ($scenario -eq 'denied') { return @{code=409; data='failure'} }
            if ($scenario -eq 'malformed') { return @{data='missing-code'} }
            $state.first.status = 1
        } else {
            if ($scenario -eq 'uncertain') { throw 'Private server message' }
            $state.first.status = if ($scenario -eq 'limit') { 4 } else { 3 }
        }
        return @{code=0; data='ok'}
    }
    throw 'Unexpected request'
}

function Run-Case([string]$scenario, [string]$posts = '', [bool]$success = $false, [string]$category = '') {
    $state = @{
        calls=[Collections.Generic.List[string]]::new()
        posts=[Collections.Generic.List[string]]::new()
        reads=0
        first=@{id=11; projectId=9; executionGeneration=5; srcTable='a'; status=4; migratedRows=0; totalRows=0
            failureCode='dependencyBlocked'; failureArgs='12'; lastError=$env:DF_MIGRATION_TOKEN}
        second=@{id=12; projectId=9; executionGeneration=1; srcTable='b'; status=3; migratedRows=3; totalRows=3}
    }
    $options = @{ProjectId=9; PageSize=1; TimeoutSeconds=6; PollSeconds=1
        ReportPath=(Join-Path $OutputDirectory ($scenario + '.jsonl'))}
    switch ($scenario) {
        'settle' { $state.first.status=8 }
        'limit0' { $options.MaxRounds=0 }
        'complete' { $state.first.status=3 }
        'suspect' { $state.first.status=3; $state.second.totalRows=4 }
        'parentShort' { $state.second.migratedRows=2 }
        'wrongProject' { $state.second.projectId=8 }
        'parentMissing' { $state.first.failureArgs='12,14' }
        'partial' { $state.second.Remove('migratedRows') }
        'legacy' { $state.first.Remove('failureCode') }
        'paused' { $state.first.status=5 }
        'wait' { $state.first.status=7; $options.TimeoutSeconds=1 }
        'checkpoint' { $state.first.failureCode='executionFailed'; $state.first.lastError='40007' }
        'connect' { $state.first.failureCode='executionFailed'; $state.first.lastError='connection timeout' }
        'types' { $state.first.failureCode='typeMappingFailed'; $state.first.lastError='cast failed' }
        'ddl' { $state.first.failureCode='executionFailed'; $state.first.lastError='DDL failed' }
        default { if ($scenario.StartsWith('block-')) { $state.first.failureCode=$scenario.Substring(6) } }
    }
    $failure = ''
    try { & $monitor @options } catch { $failure = $_.Exception.Message }
    Assert-Case (($failure.Length -eq 0) -eq $success) "result ($failure)"
    Assert-Case (($state.posts -join ',') -ceq $posts) 'POST sequence'
    Assert-Case ($state.calls.Count -gt 0) 'pagination'
    $report = Get-Content -Raw -LiteralPath $options.ReportPath -Encoding UTF8
    Assert-Case ($report -notmatch 'synthetic-opaque-value|Private server message') 'redaction'
    Assert-Case ($report.Contains($category)) 'classification'
    if ($success) { Assert-Case ($report.Contains('"event":"completed"')) 'final readback' }
    else { Assert-Case ($report.Contains('"event":"stopped"')) 'manual stop' }
    if ($scenario -eq 'settle') { Assert-Case ($state.reads -eq 3) 'wait for cancelling' }
    if ($scenario -eq 'uncertain') { Assert-Case ($report.Contains('"status":1')) 'readback after start failure' }
    if ($scenario -eq 'limit') { Assert-Case ($state.reads -eq 4) 'final scan after last round' }
    $script:passed++
    Write-Output "PASS $scenario"
}

try {
    Run-Case complete '' $true
    Run-Case retry 'retry,start' $true
    Run-Case settle 'retry,start' $true
    Run-Case limit 'retry,start,retry,start,retry,start'
    Run-Case uncertain 'retry,start'
    foreach ($case in 'denied','malformed','wrongState') { Run-Case $case 'retry' }
    foreach ($case in 'limit0','parentShort','parentMissing','paused','legacy','duplicate','empty','drift','wrongProject',
                      'partial','protected','missing','changed','wait') { Run-Case $case }
    foreach ($code in 'commitPending','commitOutcomeUnknown','targetRowMismatch','checkpointReconciliationRequired') {
        Run-Case "block-$code" '' $false 'reconcile-target-and-checkpoint'
        Run-Case "block-task.$code" '' $false 'reconcile-target-and-checkpoint'
    }
    Run-Case suspect '' $false 'suspect'
    Run-Case checkpoint '' $false 'verify-checkpoint-and-target'
    Run-Case connect '' $false 'check-connection-and-timeout'
    Run-Case types '' $false 'review-data-and-type-mapping'
    Run-Case ddl '' $false 'review-schema-and-ddl'
    Write-Output "PASS $passed offline cases"
} finally { $env:DF_MIGRATION_TOKEN = $previous }
