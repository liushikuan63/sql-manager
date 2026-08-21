# ============================================================
# 迁移任务自动监控脚本
# 职责：保持唤醒 -> 轮询任务状态 -> 等待全部完成 -> 失败任务重试(最多3轮)
#       -> 仍失败则导出错误明细 -> 最终关机
# 状态字典：1=待执行 2=运行中 3=已完成 4=失败 5=已暂停 6=已取消 7=排队中
# ============================================================
$ErrorActionPreference = 'Continue'
$ProgressPreference = 'SilentlyContinue'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$base    = 'http://localhost:9080/api'
$logFile = 'd:\project\super-sql-untils\monitor.log'
$projectId = 1
$pollSec   = 45        # 轮询间隔
$maxRound  = 3         # 失败任务最大重试轮数
$script:token = $null

function Log($m) {
    $line = "[{0}] {1}" -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $m
    Add-Content -Path $logFile -Value $line -Encoding UTF8
    Write-Host $line
}

# ---------- 防睡眠：直接改电源方案，监控结束后不恢复（随后将关机） ----------
powercfg /change standby-timeout-ac 0 | Out-Null
powercfg /change standby-timeout-dc 0 | Out-Null
powercfg /change monitor-timeout-ac 0 | Out-Null
powercfg /change monitor-timeout-dc 0 | Out-Null
powercfg /change hibernate-timeout-ac 0 | Out-Null
Log "已禁用系统休眠/睡眠/关屏（AC+DC）"

# 兜底保活：SetThreadExecutionState 阻止系统进入睡眠（无需管理员权限）
Add-Type -Namespace Sys -Name Power -MemberDefinition @'
[System.Runtime.InteropServices.DllImport("kernel32.dll")]
public static extern uint SetThreadExecutionState(uint esFlags);
'@
function Keep-Awake {
    # ES_SYSTEM_REQUIRED | ES_CONTINUOUS = 0x80000001
    [Sys.Power]::SetThreadExecutionState(0x80000001) | Out-Null
}
Keep-Awake

function Get-Token {
    $body = @{ username = 'admin'; password = 'CHANGE_ME_ADMIN_PASSWORD' } | ConvertTo-Json
    $r = Invoke-RestMethod -Uri "$base/auth/login" -Method Post -Body $body -ContentType 'application/json'
    return $r.data.token
}
$script:token = Get-Token
Log "登录成功，token 已获取"

function Api($method, $path, $bodyObj) {
    $headers = @{ Authorization = "Bearer $($script:token)" }
    $params = @{ Uri = "$base$path"; Method = $method; Headers = $headers; ContentType = 'application/json' }
    if ($bodyObj) { $params.Body = ($bodyObj | ConvertTo-Json -Depth 6) }
    try {
        return Invoke-RestMethod @params
    } catch {
        $resp = $_.Exception.Response
        if ($resp -and $resp.StatusCode -eq 401) {
            $script:token = Get-Token
            $headers.Authorization = "Bearer $($script:token)"
            $params.Headers = $headers
            return Invoke-RestMethod @params
        }
        throw
    }
}

function Get-Stats {
    $r = Api 'GET' "/projects"
    $p = $r.data.records | Where-Object { $_.id -eq $projectId }
    return $p
}

# ---------- 收集失败任务明细（分页） ----------
function Get-FailedTasks {
    $all = @()
    $page = 1
    while ($true) {
        $r = Api 'GET' "/projects/$projectId/tasks?page=$page&size=500&statusGroup=4"
        $recs = $r.data.records
        if (-not $recs -or $recs.Count -eq 0) { break }
        $all += $recs
        if ($all.Count -ge $r.data.total) { break }
        $page++
    }
    return $all
}

# ---------- 分析错误并输出诊断 ----------
function Dump-Errors($tasks, $round) {
    $groups = $tasks | Group-Object { if ($_.lastError) { $_.lastError.Substring(0, [Math]::Min(80, $_.lastError.Length)) } else { '(无错误信息)' } } | Sort-Object Count -Descending
    Log "---- 第 $round 轮后仍有 $($tasks.Count) 个失败任务，错误分布 ----"
    foreach ($g in $groups) {
        Log ("  [{0} 个] {1}" -f $g.Count, $g.Name)
        $sample = $g.Group | Select-Object -First 3
        foreach ($t in $sample) {
            Log ("      示例 taskId={0} {1}.{2} -> {3}" -f $t.id, $t.srcSchema, $t.srcTable, $t.lastError)
        }
    }
}

# ---------- 提交失败任务重试：retry(清断点置待执行) -> start(入队) ----------
function Retry-Failed($tasks) {
    $ok = 0; $skip = 0
    foreach ($t in $tasks) {
        try {
            $r1 = Api 'POST' "/tasks/$($t.id)/retry"
            if ($r1.code -ne 200) { $skip++; continue }
            $r2 = Api 'POST' "/tasks/$($t.id)/start"
            if ($r2.code -eq 200) { $ok++ } else { $skip++ }
        } catch {
            $skip++
            Log "  重试提交异常 taskId=$($t.id): $($_.Exception.Message)"
        }
        Start-Sleep -Milliseconds 150
    }
    Log "重试提交完成：成功入队 $ok 个，跳过 $skip 个"
}

# ---------- 主等待循环 ----------
$lastSig = ''
$round = 0
$strategySet = $false
$success = $false

while ($true) {
    try {
        $p = Get-Stats
    } catch {
        Log "查询项目状态异常：$($_.Exception.Message)，60 秒后重试"
        Start-Sleep -Seconds 60
        continue
    }
    $run = [int]$p.taskRunning; $que = [int]$p.taskQueued; $pen = [int]$p.taskPending
    $fail = [int]$p.taskFailed; $done = [int]$p.taskCompleted; $total = [int]$p.taskTotal

    $sig = "R=$run Q=$que P=$pen F=$fail"
    if ($sig -ne $lastSig) {
        Log "状态快照: 运行=$run 排队=$que 待执行=$pen 失败=$fail 完成=$done / 总计=$total"
        $lastSig = $sig
    }

    # 存在运行中/排队中/待执行任务 -> 继续等待
    if (($run + $que + $pen) -gt 0) {
        Keep-Awake
        Start-Sleep -Seconds $pollSec
        continue
    }

    # 无活跃任务
    if ($fail -eq 0 -and $done -eq $total) {
        $success = $true
        Log "全部 $total 个任务已完成，数据迁移完毕！"
        break
    }

    if ($fail -eq 0) {
        # 无失败但完成数不等于总数（可能存在暂停/取消任务）
        Log "无失败任务，但完成 $done / 总计 $total。再次确认..."
        Start-Sleep -Seconds 10
        $p2 = Get-Stats
        if ([int]$p2.taskFailed -eq 0) {
            $success = ([int]$p2.taskCompleted -eq [int]$p2.taskTotal)
            Log "最终确认：完成=$($p2.taskCompleted) 失败=$($p2.taskFailed) 总计=$($p2.taskTotal) success=$success"
            break
        }
        continue
    }

    # ---------- 存在失败任务：重试流程 ----------
    $round++
    if ($round -gt $maxRound) {
        $tasks = Get-FailedTasks
        Dump-Errors $tasks ($round - 1)
        Log "已达最大重试轮数 $maxRound，仍有 $($tasks.Count) 个任务失败，导出错误明细后关机"
        $tasks | Select-Object id, srcSchema, srcTable, destTable, status, migratedRows, totalRows, lastError |
            ConvertTo-Json -Depth 4 | Set-Content 'd:\project\super-sql-untils\failed-tasks.json' -Encoding UTF8
        break
    }

    # 首轮重试前：项目建表策略改为覆盖建表(2)，确保重试时目标表 DROP 重建，
    # 避免"目标表已有部分数据导致主键冲突"或"断点与目标表不一致"问题
    if (-not $strategySet) {
        try {
            $r = Api 'PUT' "/projects/$projectId" @{ createTableStrategy = 2 }
            if ($r.code -eq 200) { $strategySet = $true; Log "项目建表策略已切换为覆盖建表(2)，重试任务将 DROP 重建目标表" }
            else { Log "切换建表策略失败: $($r.message)，继续按原策略重试" }
        } catch { Log "切换建表策略异常: $($_.Exception.Message)，继续按原策略重试" }
    }

    $tasks = Get-FailedTasks
    Log "第 $round 轮重试：发现 $($tasks.Count) 个失败任务，开始提交"
    Dump-Errors $tasks ($round - 1)
    Retry-Failed $tasks
    Keep-Awake
    Start-Sleep -Seconds $pollSec
}

# ---------- 收尾：恢复电源设置并关机 ----------
Log "监控结束 success=$success，60 秒后关闭计算机"
Start-Sleep -Seconds 60
shutdown /s /t 30 /c "SQL迁移监控脚本：任务处理结束，自动关机"
Log "已发送关机指令（30 秒后关机）"
