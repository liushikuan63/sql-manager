#requires -Version 5.1
<#
.SYNOPSIS
Monitor one migration project. Set DF_MIGRATION_TOKEN in the process environment.
.DESCRIPTION
Use an ADMIN/DBA with project write access and a new local JSONL report path.
Only dependencyBlocked proves this attempt never ran. Other failures need review.
The API has no conditional retry by generation. Run one operator per project.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateRange(1, 9223372036854775807)][long]$ProjectId,
    [Parameter(Mandatory)][string]$ReportPath,
    [uri]$ApiBase = 'http://127.0.0.1:9080/sql-manager/api',
    [ValidateRange(0, 3)][int]$MaxRounds = 3,
    [ValidateRange(1, 100)][int]$PageSize = 50,
    [ValidateRange(1, 600)][int]$PollSeconds = 5,
    [ValidateRange(1, 86400)][int]$TimeoutSeconds = 1800
)
$ErrorActionPreference = 'Stop'
$token = $env:DF_MIGRATION_TOKEN
if ([string]::IsNullOrWhiteSpace($token) -or $token -match '\s') { throw 'Set DF_MIGRATION_TOKEN.' }
if (!$ApiBase.IsAbsoluteUri -or $ApiBase.UserInfo -or $ApiBase.Query -or $ApiBase.Fragment -or
    ($ApiBase.Scheme -ne 'https' -and !($ApiBase.Scheme -eq 'http' -and $ApiBase.IsLoopback))) {
    throw 'Use an HTTPS or loopback HTTP API base without embedded credentials, query or fragment.'
}
$base = $ApiBase.AbsoluteUri.TrimEnd('/')
$timer = [Diagnostics.Stopwatch]::StartNew()
$round = 0

function Write-Audit([string]$event, [hashtable]$detail) {
    $detail.event = $event
    $detail.projectId = $ProjectId
    $detail.round = $round
    $detail.time = [DateTime]::UtcNow.ToString('o')
    $writer.WriteLine(($detail | ConvertTo-Json -Compress -Depth 4))
    $writer.Flush()
}

function Test-Count($value) {
    return (($value -is [int] -or $value -is [long]) -and $value -ge 0)
}

function Invoke-Api([string]$method, [string]$path) {
    $remaining = $TimeoutSeconds - $timer.Elapsed.TotalSeconds
    if ($remaining -le 0) { throw 'Monitor timed out.' }
    $request = @{
        Uri = "$base$path"
        Method = $method
        Headers = @{ Authorization = "Bearer $token" }
        TimeoutSec = [int][Math]::Ceiling([Math]::Min(20.0, $remaining))
        MaximumRedirection = 0
        ErrorAction = 'Stop'
    }
    try { $response = Invoke-RestMethod @request }
    catch { throw 'Migration API request failed. Read back task state before resuming.' }
    if (!(Test-Count $response.code) -or $response.code -ne 0 -or $null -eq $response.data) {
        throw 'Migration API refused the operation or returned incomplete data.'
    }
    return $response.data
}

function Get-Tasks {
    $tasks = @{}
    $page = 1
    do {
        $data = Invoke-Api GET "/projects/$ProjectId/tasks?page=$page&size=$PageSize&statusGroup=all"
        if ($page -eq 1) { $total = $data.total }
        if (!(Test-Count $data.current) -or $data.current -ne $page -or
            !(Test-Count $data.size) -or $data.size -ne $PageSize -or
            !(Test-Count $data.total) -or $data.total -ne $total -or $total -eq 0 -or
            $data.records -isnot [array] -or $data.records.Count -ne [Math]::Min([long]$PageSize, [long]($total - $tasks.Count))) {
            throw 'Empty, incomplete or changing task pages.'
        }
        foreach ($row in $data.records) {
            $key = [string]$row.id
            if (!(Test-Count $row.id) -or $row.id -eq 0 -or $tasks.ContainsKey($key) -or
                !(Test-Count $row.projectId) -or $row.projectId -ne $ProjectId -or
                !(Test-Count $row.status) -or $row.status -notin (1..8) -or
                !(Test-Count $row.executionGeneration) -or !(Test-Count $row.migratedRows) -or
                ($null -ne $row.totalRows -and !(Test-Count $row.totalRows)) -or
                $row.srcTable -isnot [string] -or [string]::IsNullOrWhiteSpace($row.srcTable)) {
                throw 'Duplicate, foreign or incomplete task. Verify project permissions and task state.'
            }
            $tasks[$key] = $row
        }
        $page++
    } while ($tasks.Count -lt $total)
    return $tasks
}

function Test-Complete($row) {
    return ($row.status -eq 3 -and $null -ne $row.totalRows -and $row.migratedRows -ge $row.totalRows)
}

function Get-Reason($row) {
    # Persist only known categories and codes. Raw driver messages can contain SQL or credentials.
    if ($row.failureCode -match '^(task\.)?(commitPending|commitOutcomeUnknown|targetRowMismatch|checkpointReconciliationRequired)$') {
        return 'reconcile-target-and-checkpoint'
    }
    switch -Regex ([string]$row.lastError) {
        '4000[67]|checkpoint|断点' { return 'verify-checkpoint-and-target' }
        'connect|timeout|timed out|连接|超时' { return 'check-connection-and-timeout' }
        'convert|conversion|cast|overflow|类型|转换|溢出' { return 'review-data-and-type-mapping' }
        'ddl|schema|column|table|表结构|建表|字段' { return 'review-schema-and-ddl' }
        default { return 'inspect-task-diagnostics' }
    }
}

function Test-Parents($row, $tasks) {
    if ($row.failureCode -cne 'dependencyBlocked' -or $row.failureArgs -isnot [string] -or
        $row.failureArgs -cnotmatch '^[1-9][0-9]*(,[1-9][0-9]*)*\z') { return $false }
    foreach ($parent in $row.failureArgs.Split(',')) {
        if (!(Test-Complete $tasks[$parent])) { return $false }
    }
    return $true
}

function Test-Diagnostics($row, [int]$status) {
    $info = Invoke-Api GET "/tasks/$($row.id)/diagnostics"
    if (!(Test-Count $info.taskId) -or $info.taskId -ne $row.id -or
        !(Test-Count $info.projectId) -or $info.projectId -ne $ProjectId -or
        !(Test-Count $info.executionGeneration) -or $info.executionGeneration -ne $row.executionGeneration -or
        !(Test-Count $info.status) -or $info.status -ne $status) { throw 'Task identity, generation or status changed.' }
    return ($info.requiresManualReconciliation -is [bool] -and !$info.requiresManualReconciliation -and
            $info.protectionReasons -is [array] -and $info.protectionReasons.Count -eq 0)
}

function Restart-FailedTask($row) {
    $id = $row.id
    $action = 'retry'
    try {
        Write-Audit 'retry' @{id=$id; generation=$row.executionGeneration}
        $null = Invoke-Api POST "/tasks/$id/retry"
        if (!(Test-Diagnostics $row 1)) { throw 'Pending task requires reconciliation.' }
        $action = 'start'
        Write-Audit 'start' @{id=$id; generation=$row.executionGeneration}
        $null = Invoke-Api POST "/tasks/$id/start"
    } catch {
        $status = 'unverified'
        try {
            $check = Invoke-Api GET "/tasks/$id/diagnostics"
            if ($check.taskId -eq $id -and $check.projectId -eq $ProjectId -and (Test-Count $check.status)) {
                $status = $check.status
            }
        } catch { $status = 'unverified' }
        Write-Audit 'manual' @{id=$id; action=$action; status=$status}
        throw 'Action unconfirmed. Reconcile task before resuming.'
    }
}

$stream = [IO.File]::Open($ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($ReportPath),
    [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::Read)
$writer = [IO.StreamWriter]::new($stream, [Text.UTF8Encoding]::new($false))
try {
    while ($true) {
        $tasks = Get-Tasks
        if ($tasks.Values.status | Where-Object { $_ -in 1,2,7,8 }) {
            Start-Sleep -Seconds ([Math]::Min([double]$PollSeconds, [Math]::Max(0.0, $TimeoutSeconds - $timer.Elapsed.TotalSeconds)))
            continue
        }
        $ready = @()
        $complete = 0
        foreach ($row in $tasks.Values) {
            if (Test-Complete $row) { $complete++; continue }
            if ($row.status -eq 3) {
                Write-Audit 'suspect' @{id=$row.id; migratedRows=$row.migratedRows; totalRows=$row.totalRows}
                continue
            }
            $code = [string]$row.failureCode
            if ($code -notmatch '^(task\.)?(dependencyBlocked|executionFailed|dataIncomplete|typeMappingFailed|deferredConstraintFailed|commitPending|commitOutcomeUnknown|targetRowMismatch|checkpointReconciliationRequired)$') {
                $code = 'unknown'
            }
            Write-Audit 'unresolved' @{id=$row.id; srcTable=$row.srcTable; status=$row.status; failureCode=$code
                migratedRows=$row.migratedRows; lastErrorCategory=(Get-Reason $row)}
            if ($row.status -eq 4 -and $round -lt $MaxRounds -and (Test-Parents $row $tasks) -and (Test-Diagnostics $row 4)) {
                $ready += $row
            }
        }
        if ($complete -eq $tasks.Count) {
            Write-Audit 'completed' @{tasks=$complete}
            break
        }
        if (!$ready.Count) { throw 'Unresolved migration tasks. Inspect the report and reconcile manually.' }
        $round++
        foreach ($row in $ready) { Restart-FailedTask $row }
    }
} catch {
    Write-Audit 'stopped' @{}
    throw
} finally { $writer.Dispose() }
