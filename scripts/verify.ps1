param([string]$BaseUrl = '', [switch]$Restart)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$repo = Split-Path $PSScriptRoot -Parent
$localRoot = Join-Path $repo '.local-repro'
$stateFile = Join-Path $localRoot 'server.json'
if (!$BaseUrl) {
    if (!(Test-Path $stateFile)) { throw '请先用 reproduce.ps1 启动服务。' }
    $BaseUrl = (Get-Content -Raw -Encoding utf8 $stateFile | ConvertFrom-Json).baseUrl
}
$BaseUrl = $BaseUrl.TrimEnd('/')
$uri = [uri]$BaseUrl
if ($uri.Host -notin @('127.0.0.1', 'localhost', '[::1]') -or $uri.Scheme -ne 'http') {
    throw '验收脚本仅用于本地 HTTP 演示服务。'
}
$results = [System.Collections.Generic.List[object]]::new()
$sessionId = 'repro-' + [guid]::NewGuid().ToString('N')
$utf8 = [System.Text.UTF8Encoding]::new($false)

function Assert($Condition, [string]$Message) {
    if (!$Condition) { throw $Message }
}

function Run-Chat([string]$Name, [string]$Query, [string]$Lane, [string[]]$Cards) {
    $url = $BaseUrl + '/api/chat/stream?tenantId=tenant-alibaba&userId=repro-user&sessionId=' + $sessionId + '&query=' + [uri]::EscapeDataString($Query)
    $response = Invoke-WebRequest -Uri $url -TimeoutSec 60
    $events = @([regex]::Matches($response.Content, '(?m)^event:([^\r\n]+)\r?\ndata:([^\r\n]+)') | ForEach-Object {
        [pscustomobject]@{ type = $_.Groups[1].Value.Trim(); data = ($_.Groups[2].Value | ConvertFrom-Json) }
    })
    Assert ($events.Count -gt 0) ($Name + '：没有 SSE 事件。')
    $errors = @($events | Where-Object { $_.type -in @('error', 'warn') })
    Assert ($errors.Count -eq 0) ($Name + '：出现 error/warn：' + ($errors | ConvertTo-Json -Depth 6 -Compress))
    $done = @($events | Where-Object type -eq 'done')
    Assert ($done.Count -eq 1) ($Name + '：没有唯一 done 事件。')
    Assert ($done[0].data.lane -eq $Lane) ($Name + '：车道不符。')
    $actualCards = @($events | Where-Object type -eq 'card' | ForEach-Object { $_.data.data._card })
    foreach ($card in $Cards) { Assert ($card -in $actualCards) ($Name + '：缺少卡片 ' + $card) }
    $traceId = $done[0].data.traceId
    $trace = Invoke-RestMethod ($BaseUrl + '/api/debug/trace/' + $traceId) -TimeoutSec 10
    Assert (@($trace.spans).Count -gt 0) ($Name + '：Trace 没有 span。')
    $prompts = @(Invoke-RestMethod ($BaseUrl + '/api/debug/prompts/' + $traceId) -TimeoutSec 10)
    Assert ($prompts.Count -gt 0) ($Name + '：没有 Prompt 快照。')
    $flow = Invoke-RestMethod ($BaseUrl + '/api/debug/trace/' + $traceId + '/flow') -TimeoutSec 10
    Assert ($flow.mermaid -match 'graph TD') ($Name + '：流程图数据缺失。')
    $entry = [pscustomobject]@{ name = $Name; lane = $Lane; cards = $actualCards; traceId = $traceId; spans = @($trace.spans).Count; elapsedMs = $done[0].data.elapsedMs; status = 'PASS' }
    $results.Add($entry)
    Write-Host ('PASS ' + $Name + ' | ' + $Lane + ' | cards=' + ($actualCards -join ','))
    return ,$events
}

try {
    $provider = Invoke-RestMethod ($BaseUrl + '/api/debug/provider') -TimeoutSec 5
    Assert ($provider.provider -eq 'mock') '当前服务不是 mock 模式。'
    foreach ($path in @('/', '/chat.html', '/debug.html', '/tech.html', '/app.js', '/app.css', '/debug.js', '/mermaid.min.js')) {
        $page = Invoke-WebRequest ($BaseUrl + $path) -TimeoutSec 10
        Assert ($page.StatusCode -eq 200) ('页面/资源失败：' + $path)
    }
    $null = Run-Chat '快车道规划' '为我规划行程：明天杭州到上海出差，预算800' 'fast' @('flight', 'hotel', 'weather', 'itinerary')
    $null = Run-Chat '慢车道多意图' '后天去北京出差，看看机票和酒店，顺便说下住宿报销标准' 'slow' @('flight', 'hotel', 'itinerary', 'kb')
    $null = Run-Chat '天气查询' '查一下北京明天的天气' 'slow' @('weather')
    $null = Run-Chat '政策问答' '差旅报销标准是什么' 'slow' @('kb')
    $approvalEvents = Run-Chat '提交演示申请' '为我提申请：后天去武汉出差两天，预算800，事由为本地复现验收' 'fast' @('approval')
    $approval = @($approvalEvents | Where-Object type -eq 'card' | Where-Object { $_.data.data._card -eq 'approval' })[0].data.data
    $listEvents = Run-Chat '查询申请记录' '查询所有出差申请记录' 'slow' @('approval_list')
    $list = @($listEvents | Where-Object type -eq 'card' | Where-Object { $_.data.data._card -eq 'approval_list' })[0].data.data
    Assert ($approval.applyId -in @($list.records | ForEach-Object { $_.applyId })) '提交的申请未出现在列表中。'
    $memory = Invoke-RestMethod ($BaseUrl + '/api/debug/memory/' + $sessionId) -TimeoutSec 10
    Assert (@($memory.turns).Count -ge 6) '会话轮次未写回。'
    $eval = Invoke-RestMethod ($BaseUrl + '/api/debug/eval/intent') -TimeoutSec 10
    Assert ($eval.total -eq 10) '内置车道演示评测未返回 10 条用例。'
    if ($Restart) {
        $managed = Get-Content -Raw -Encoding utf8 $stateFile | ConvertFrom-Json
        Assert ($managed.baseUrl -eq $BaseUrl) '重启验收只允许操作 reproduce.ps1 管理的当前服务。'
        & (Join-Path $PSScriptRoot 'reproduce.ps1') -Action Stop
        & (Join-Path $PSScriptRoot 'reproduce.ps1') -Action Start -Port $uri.Port
        $persistEvents = Run-Chat '重启后查询申请' '查询所有出差申请记录' 'slow' @('approval_list')
        $persistList = @($persistEvents | Where-Object type -eq 'card' | Where-Object { $_.data.data._card -eq 'approval_list' })[0].data.data
        Assert ($approval.applyId -in @($persistList.records | ForEach-Object { $_.applyId })) '重启后申请记录丢失。'
    }
    $report = @{ status = 'PASS'; checkedUtc = [DateTime]::UtcNow.ToString('o'); baseUrl = $BaseUrl; sessionId = $sessionId; approvalId = $approval.applyId; cases = @($results.ToArray()); note = '验证 Mock 端到端流程；内置 v1 为模拟对照，不证明真实模型准确率。' }
    $report.restartChecked = [bool]$Restart
} catch {
    $report = @{ status = 'FAIL'; checkedUtc = [DateTime]::UtcNow.ToString('o'); baseUrl = $BaseUrl; sessionId = $sessionId; cases = @($results.ToArray()); error = $_.Exception.Message }
    [System.IO.File]::WriteAllText((Join-Path $localRoot 'verification.json'), ($report | ConvertTo-Json -Depth 12), $utf8)
    throw
}
[System.IO.File]::WriteAllText((Join-Path $localRoot 'verification.json'), ($report | ConvertTo-Json -Depth 12), $utf8)
Write-Host ('验收通过；报告：' + (Join-Path $localRoot 'verification.json'))
Write-Host ('本次创建的演示申请：' + $approval.applyId + '（仅本地模拟，没有调用真实 OA）')
