param([string]$BaseUrl = '', [switch]$Restart)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
[Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
$OutputEncoding = [System.Text.UTF8Encoding]::new($false)
$repo = Split-Path $PSScriptRoot -Parent
$localRoot = Join-Path $repo '.local-repro'
$stateFile = Join-Path $localRoot 'server.json'
New-Item -ItemType Directory -Path $localRoot -Force | Out-Null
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

function Invoke-LocalRequest([scriptblock]$Request) {
    for ($attempt = 1; $attempt -le 3; $attempt++) {
        try {
            return (& $Request)
        } catch {
            $socket = $_.Exception.GetBaseException()
            if ($attempt -eq 3 -or $socket -isnot [Net.Sockets.SocketException] -or
                $socket.SocketErrorCode -ne [Net.Sockets.SocketError]::AddressAlreadyInUse) { throw }
            Start-Sleep -Milliseconds (250 * $attempt)
        }
    }
}

function Connect-Demo {
    $password = $env:ALIGO_DEMO_PASSWORD
    if (!$password -and (Test-Path -LiteralPath $stateFile)) {
        $state = Get-Content -LiteralPath $stateFile -Raw -Encoding utf8 | ConvertFrom-Json
        if ($state.baseUrl -eq $BaseUrl -and (Test-Path -LiteralPath $state.stdout)) {
            $log = Get-Content -LiteralPath $state.stdout -Raw -Encoding utf8
            $password = [regex]::Match($log, '账号：demo-user，密码：([A-Za-z0-9_-]+)').Groups[1].Value
        }
    }
    Assert $password '请在当前会话设置服务启动时使用的 ALIGO_DEMO_PASSWORD。'
    $demo = [Microsoft.PowerShell.Commands.WebRequestSession]::new()
    $login = Invoke-LocalRequest { Invoke-WebRequest ($BaseUrl + '/login') -TimeoutSec 10 -WebSession $demo }
    $csrf = [regex]::Match($login.Content, 'name="_csrf"[^>]*\svalue="([^"]+)"').Groups[1].Value
    Assert $csrf '登录页缺少 CSRF 令牌。'
    $form = @{ username = 'demo-user'; password = $password; _csrf = $csrf }
    $null = Invoke-LocalRequest { Invoke-WebRequest ($BaseUrl + '/login') -Method Post -TimeoutSec 10 -WebSession $demo -Body $form }
    $provider = Invoke-LocalRequest { Invoke-RestMethod ($BaseUrl + '/api/debug/provider') -TimeoutSec 10 -WebSession $demo }
    Assert ($provider -is [System.Collections.IDictionary] -or $provider -is [pscustomobject]) '演示账号登录失败。'
    Assert ($provider.provider -eq 'mock') '当前服务不是 Mock 模型。'
    return $demo
}

function Get-Csrf {
    $page = Invoke-LocalRequest { Invoke-WebRequest ($BaseUrl + '/login') -TimeoutSec 10 -WebSession $webSession }
    $token = [regex]::Match($page.Content, 'name="_csrf"[^>]*\svalue="([^"]+)"').Groups[1].Value
    Assert $token '登录页缺少 CSRF 令牌。'
    return $token
}

function Assert-HttpStatus([int]$Expected, [scriptblock]$Request, [string]$Message) {
    try {
        & $Request | Out-Null
        $actual = 200
    } catch {
        $response = $_.Exception.Response
        if (!$response) { throw }
        $actual = [int]$response.StatusCode
    }
    Assert ($actual -eq $Expected) ($Message + '，期望 HTTP ' + $Expected + '，实际 ' + $actual + '。')
}

function Run-Chat([string]$Name, [string]$Query, [string]$Lane, [string[]]$Cards,
                  [string]$Tenant = 'tenant-alibaba', [string]$ChatSession = $sessionId,
                  [string]$RequestId = [guid]::NewGuid().ToString('N')) {
    $url = $BaseUrl + '/api/chat/stream?tenantId=' + $Tenant + '&sessionId=' + $ChatSession +
        '&requestId=' + $requestId + '&query=' + [uri]::EscapeDataString($Query)
    $response = Invoke-LocalRequest { Invoke-WebRequest -Uri $url -TimeoutSec 60 -WebSession $webSession }
    $content = $utf8.GetString($response.RawContentStream.ToArray())
    $events = @([regex]::Matches($content, '(?m)^event:([^\r\n]+)\r?\ndata:([^\r\n]+)') | ForEach-Object {
        [pscustomobject]@{ type = $_.Groups[1].Value.Trim(); data = ($_.Groups[2].Value | ConvertFrom-Json) }
    })
    Assert ($events.Count -gt 0) ($Name + '：没有 SSE 事件。')
    $errors = @($events | Where-Object { $_.type -in @('error', 'warn') })
    Assert ($errors.Count -eq 0) ($Name + '：出现 error/warn：' + ($errors | ConvertTo-Json -Depth 6 -Compress))
    $done = @($events | Where-Object type -eq 'done')
    Assert ($done.Count -eq 1) ($Name + '：没有唯一 done 事件。')
    Assert ($done[0].data.lane -eq $Lane) ($Name + '：车道不符。')
    $actualCards = @($events | Where-Object type -eq 'card' | ForEach-Object { $_.data.data._card })
    foreach ($card in $Cards) { Assert ($card -in $actualCards) ($Name + '：缺少卡片 ' + $card + '：' + ($events | ConvertTo-Json -Depth 10 -Compress)) }
    $traceId = $done[0].data.traceId
    $trace = Invoke-LocalRequest { Invoke-RestMethod ($BaseUrl + '/api/debug/trace/' + $traceId + '?tenantId=' + $Tenant) -TimeoutSec 10 -WebSession $webSession }
    Assert (@($trace.spans).Count -gt 0) ($Name + '：Trace 没有 span。')
    $prompts = @(Invoke-LocalRequest { Invoke-RestMethod ($BaseUrl + '/api/debug/prompts/' + $traceId + '?tenantId=' + $Tenant) -TimeoutSec 10 -WebSession $webSession })
    Assert ($prompts.Count -gt 0) ($Name + '：没有 Prompt 快照。')
    $flow = Invoke-LocalRequest { Invoke-RestMethod ($BaseUrl + '/api/debug/trace/' + $traceId + '/flow?tenantId=' + $Tenant) -TimeoutSec 10 -WebSession $webSession }
    Assert ($flow.mermaid -match 'graph TD') ($Name + '：流程图数据缺失。')
    $entry = [pscustomobject]@{ name = $Name; lane = $Lane; cards = $actualCards; traceId = $traceId; spans = @($trace.spans).Count; elapsedMs = $done[0].data.elapsedMs; status = 'PASS' }
    $results.Add($entry)
    Write-Host ('PASS ' + $Name + ' | ' + $Lane + ' | cards=' + ($actualCards -join ','))
    return ,$events
}

try {
    $webSession = Connect-Demo
    foreach ($path in @('/', '/chat.html', '/debug.html', '/tech.html', '/app.js', '/app.css', '/debug.js', '/mermaid.min.js')) {
        $page = Invoke-LocalRequest { Invoke-WebRequest ($BaseUrl + $path) -TimeoutSec 10 -WebSession $webSession }
        Assert ($page.StatusCode -eq 200) ('页面/资源失败：' + $path)
    }
    if ($Restart) {
        $restartSessionId = 'repro-restart-' + [guid]::NewGuid().ToString('N')
        $initialEvents = Run-Chat '快车道规划' '为我规划行程：2027/1/3杭州到上海出差，预算5000' 'fast' @('flight', 'hotel', 'weather', 'itinerary') -ChatSession $restartSessionId
        $initialItinerary = ($initialEvents | Where-Object { $_.type -eq 'card' -and $_.data.data._card -eq 'itinerary' }).data.data
        Assert ($initialItinerary.date -eq '2027-01-03') '行程卡片日期未转成 ISO 格式。'
        $otherSessionId = 'repro-other-' + [guid]::NewGuid().ToString('N')
        $null = Run-Chat '第二租户独立会话' '查一下北京明天的天气' 'slow' @('weather') -Tenant 'tenant-demo' -ChatSession $otherSessionId
    } else {
        $null = Run-Chat '快车道规划' '为我规划行程：明天杭州到上海出差，预算800' 'fast' @('flight', 'hotel', 'weather', 'itinerary')
    }
    $dateEvents = Run-Chat '斜线日期规划' '为我规划行程：2027/1/3杭州到上海出差，预算800' 'fast' @('itinerary')
    $itinerary = ($dateEvents | Where-Object { $_.type -eq 'card' -and $_.data.data._card -eq 'itinerary' }).data.data
    Assert ($itinerary.date -eq '2027-01-03') '行程卡片日期未转成 ISO 格式。'
    $null = Run-Chat '慢车道多意图' '后天去北京出差，看看机票和酒店，顺便说下住宿报销标准' 'slow' @('flight', 'hotel', 'itinerary', 'kb')
    $null = Run-Chat '天气查询' '查一下北京明天的天气' 'slow' @('weather')
    if (!$Restart) {
        $null = Run-Chat '第二租户独立会话' '查一下北京明天的天气' 'slow' @('weather') 'tenant-demo' ('repro-' + [guid]::NewGuid().ToString('N'))
    }
    $policyEvents = Run-Chat '政策问答' '差旅报销标准是什么' 'slow' @('kb')
    Assert (@($policyEvents | Where-Object { $_.type -eq 'card' -and $_.data.data._card -eq 'itinerary' }).Count -eq 0) '政策问答不应重新生成行程草稿。'
    $approvalQuery = '为我提申请：2027/1/3去武汉出差，预算800，事由为本地复现验收'
    $approvalSessionId = 'repro-approval-' + [guid]::NewGuid().ToString('N')
    $approvalRequestId = [guid]::NewGuid().ToString('N')
    $confirmRequestId = [guid]::NewGuid().ToString('N')
    $approvalEvents = Run-Chat '准备演示申请' $approvalQuery 'fast' @('approval_confirmation') -ChatSession $approvalSessionId -RequestId $approvalRequestId
    $approvalCards = @($approvalEvents | Where-Object type -eq 'card' | ForEach-Object { $_.data.data })
    Assert (@($approvalCards | Where-Object { $_.destination -eq '武汉' -and $_.date -eq '2027-01-03' -and $_.budget -eq '800' -and $_.reason }).Count -eq 1) ('待确认卡片未完整展示目的地、日期、预算和事由：' + (@($approvalCards) | ConvertTo-Json -Depth 8 -Compress))
    Assert (@($approvalCards | Where-Object { $_.status -match '尚未提交' }).Count -eq 1) ('待确认卡片状态不正确：' + (@($approvalCards) | ConvertTo-Json -Depth 8 -Compress))
    $confirmationId = $approvalCards[0].confirmationId
    $beforeConfirm = Run-Chat '确认前查询申请' '查询所有出差申请记录' 'slow' @('approval_list')
    $beforeList = @($beforeConfirm | Where-Object type -eq 'card' | Where-Object { $_.data.data._card -eq 'approval_list' })[0].data.data
    $beforeIds = @($beforeList.records | ForEach-Object { $_.applyId })
    Assert ($beforeList.count -eq @($beforeIds | Select-Object -Unique).Count) '申请记录列表包含重复编号。'
    $unconfirmedText = ($approvalEvents | Where-Object type -eq 'text' | ForEach-Object { $_.data.delta }) -join ''
    Assert ($unconfirmedText -match '尚未提交') '准备申请时缺少未提交说明。'
    $confirmEvents = Run-Chat '确认演示申请' ('确认 ' + $confirmationId) 'fast' @('approval') -ChatSession $approvalSessionId -RequestId $confirmRequestId
    $approval = @($confirmEvents | Where-Object type -eq 'card' | Where-Object { $_.data.data._card -eq 'approval' })[0].data.data
    $repeatEvents = Run-Chat '重复确认演示申请' ('确认 ' + $confirmationId) 'fast' @('approval') -ChatSession $approvalSessionId -RequestId $confirmRequestId
    $repeatApproval = @($repeatEvents | Where-Object type -eq 'card' | Where-Object { $_.data.data._card -eq 'approval' })[0].data.data
    Assert ($repeatApproval.applyId -eq $approval.applyId) '重复确认生成了不同申请单。'
    $listEvents = Run-Chat '查询申请记录' '查询所有出差申请记录' 'slow' @('approval_list')
    $list = @($listEvents | Where-Object type -eq 'card' | Where-Object { $_.data.data._card -eq 'approval_list' })[0].data.data
    Assert ($approval.applyId -in @($list.records | ForEach-Object { $_.applyId })) '提交的申请未出现在列表中。'
    $afterIds = @($list.records | ForEach-Object { $_.applyId })
    Assert ($afterIds.Count -eq @($afterIds | Select-Object -Unique).Count) '重复确认生成了多条申请记录。'
    Assert (@($afterIds | Where-Object { $_ -notin $beforeIds }).Count -eq 1) '确认流程应只新增一笔申请记录。'
    $listText = ($listEvents | Where-Object type -eq 'text' | ForEach-Object { $_.data.delta }) -join ''
    Assert ($listText -match '记录已查询' -and $listText -notmatch '审批单已提交') '查询记录时汇总误报申请已提交。'
    $memory = Invoke-LocalRequest { Invoke-RestMethod ($BaseUrl + '/api/debug/memory/' + $sessionId) -TimeoutSec 10 -WebSession $webSession }
    Assert (@($memory.turns).Count -ge 6) ('会话轮次未写回：' + ($memory | ConvertTo-Json -Depth 6 -Compress))
    $eval = Invoke-LocalRequest { Invoke-RestMethod ($BaseUrl + '/api/debug/eval/intent') -TimeoutSec 10 -WebSession $webSession }
    Assert ($eval.total -eq 10) '内置车道演示评测未返回 10 条用例。'
    if ($Restart) {
        $restartMemory = Invoke-LocalRequest { Invoke-RestMethod ($BaseUrl + '/api/debug/memory/' + $restartSessionId) -TimeoutSec 10 -WebSession $webSession }
        Assert (@($restartMemory.messages).Count -eq 2 -and @($restartMemory.turns).Count -eq 1) '重启前会话快照不完整。'
        Assert ($restartMemory.itineraryDraft) '重启前行程草稿丢失。'
        $restartDraft = $restartMemory.itineraryDraft | ConvertFrom-Json
        Assert ($restartDraft.departure -eq '杭州' -and $restartDraft.destination -eq '上海' -and $restartDraft.date -eq '2027-01-03') '重启前行程草稿槽位不正确。'
        $quotedAt = $restartDraft.flightQuote.quotedAt
        Assert $quotedAt '重启前报价时间丢失。'
        $missingId = 'missing-' + [guid]::NewGuid().ToString('N')
        Assert-HttpStatus 404 { Invoke-RestMethod ($BaseUrl + '/api/debug/memory/' + $missingId) -TimeoutSec 10 -WebSession $webSession } '未知会话历史应返回 404。'
        $newId = 'new-' + [guid]::NewGuid().ToString('N')
        $null = Run-Chat '未知会话可新建' '查一下北京明天的天气' 'slow' @('weather') -ChatSession $newId
        $deleted = Invoke-LocalRequest { Invoke-RestMethod ($BaseUrl + '/api/debug/sessions/' + $newId + '?tenantId=tenant-alibaba') -Method Delete -Headers @{ 'X-CSRF-TOKEN' = (Get-Csrf) } -TimeoutSec 10 -WebSession $webSession }
        Assert ($deleted.deleted) '新建会话清理失败。'
        Assert-HttpStatus 404 { Invoke-RestMethod ($BaseUrl + '/api/debug/memory/' + $missingId + '?tenantId=tenant-demo') -TimeoutSec 10 -WebSession $webSession } '其他租户的未知会话应返回 404。'

        $managed = Get-Content -Raw -Encoding utf8 $stateFile | ConvertFrom-Json
        Assert ($managed.baseUrl -eq $BaseUrl) '重启验收只允许操作 reproduce.ps1 管理的当前服务。'
        & (Join-Path $PSScriptRoot 'reproduce.ps1') -Action Stop
        if ($LASTEXITCODE -ne 0) { throw '无法停止当前演示服务。' }
        $startArgs = @{ Action = 'Start'; Port = $uri.Port; JavaHome = (Split-Path (Split-Path $managed.java)) }
        if ($managed.jar -eq (Join-Path $repo 'target\aligo-travel-agent-1.0.0.jar')) { $startArgs.UseExistingJar = $true }
        & (Join-Path $PSScriptRoot 'reproduce.ps1') @startArgs
        if ($LASTEXITCODE -ne 0) { throw '无法重启当前演示服务。' }
        $webSession = Connect-Demo
        $foreignPath = $restartSessionId + '?tenantId=tenant-demo'
        Assert-HttpStatus 403 { Invoke-RestMethod ($BaseUrl + '/api/debug/memory/' + $foreignPath) -TimeoutSec 10 -WebSession $webSession } '跨租户读取应被拒绝'
        Assert-HttpStatus 403 { Invoke-RestMethod ($BaseUrl + '/api/debug/sessions/' + $foreignPath) -Method Delete -Headers @{ 'X-CSRF-TOKEN' = (Get-Csrf) } -TimeoutSec 10 -WebSession $webSession } '跨租户清理应被拒绝'
        $foreignUrl = $BaseUrl + '/api/chat/stream?tenantId=tenant-demo&sessionId=' + $restartSessionId + '&query=test'
        $foreignResponse = Invoke-LocalRequest { Invoke-WebRequest $foreignUrl -TimeoutSec 10 -WebSession $webSession }
        $foreignEvents = $utf8.GetString($foreignResponse.RawContentStream.ToArray())
        Assert ($foreignEvents -match 'event:error' -and $foreignEvents -match '拒绝访问' -and $foreignEvents -notmatch 'event:done') '跨租户续聊应被拒绝'
        $foreignList = Invoke-LocalRequest { Invoke-RestMethod ($BaseUrl + '/api/debug/sessions?tenantId=tenant-demo') -TimeoutSec 10 -WebSession $webSession }
        Assert ($restartSessionId -notin @($foreignList | ForEach-Object { $_.sessionId })) '跨租户列表泄露会话'
        Write-Host 'PASS 跨租户列表隔离、拒绝读取、续聊和清理'
        $restored = Invoke-LocalRequest { Invoke-RestMethod ($BaseUrl + '/api/debug/memory/' + $restartSessionId) -TimeoutSec 10 -WebSession $webSession }
        Assert (@($restored.messages).Count -eq 2 -and @($restored.turns).Count -eq 1) '重启后会话消息或轮次丢失。'
        Assert (($restored.itineraryDraft | ConvertFrom-Json).flightQuote.quotedAt -eq $quotedAt) '重启后行程草稿或报价时间变化。'
        Assert (($restored.messages | ConvertTo-Json -Depth 8 -Compress) -eq ($restartMemory.messages | ConvertTo-Json -Depth 8 -Compress)) '重启后消息内容变化。'
        $resumedEvents = Run-Chat '重启后续聊预算1500' '帮我规划，预算改为1500元' 'fast' @('flight', 'hotel', 'itinerary') -ChatSession $restartSessionId
        $resumedFlight = @($resumedEvents | Where-Object { $_.type -eq 'card' -and $_.data.data._card -eq 'flight' })[0].data.data
        $resumedHotel = @($resumedEvents | Where-Object { $_.type -eq 'card' -and $_.data.data._card -eq 'hotel' })[0].data.data
        $resumedItinerary = @($resumedEvents | Where-Object { $_.type -eq 'card' -and $_.data.data._card -eq 'itinerary' })[0].data.data
        Assert ($resumedFlight.route -eq '杭州→上海' -and $resumedFlight.date -eq '2027-01-03') '续聊未沿用原路线和日期。'
        Assert ($resumedHotel.city -eq '上海' -and $resumedHotel.checkInDate -eq '2027-01-03') '续聊酒店槽位未沿用。'
        Assert ($resumedItinerary.budget -eq 1500 -and $resumedItinerary.ready -and $resumedItinerary.flightQuote.quotedAt -and $resumedItinerary.flightQuote.quotedAt -ne $quotedAt) '续聊未按新预算重新查询并刷新报价。'
        $persistEvents = Run-Chat '重启后查询申请' '查询所有出差申请记录' 'slow' @('approval_list')
        $persistList = @($persistEvents | Where-Object type -eq 'card' | Where-Object { $_.data.data._card -eq 'approval_list' })[0].data.data
        Assert ($approval.applyId -in @($persistList.records | ForEach-Object { $_.applyId })) '重启后申请记录丢失。'
        $retryEvents = Run-Chat '重启后重试验收' ('确认 ' + $confirmationId) 'fast' @('approval') -ChatSession $approvalSessionId -RequestId $confirmRequestId
        $retry = @($retryEvents | Where-Object { $_.type -eq 'card' -and $_.data.data._card -eq 'approval' })[0].data.data
        Assert ($retry.applyId -eq $approval.applyId) '重启后重试确认生成了新申请。'
        $otherTenantBefore = Invoke-LocalRequest { Invoke-RestMethod ($BaseUrl + '/api/debug/memory/' + $otherSessionId + '?tenantId=tenant-demo') -TimeoutSec 10 -WebSession $webSession }
        $null = Invoke-LocalRequest { Invoke-RestMethod ($BaseUrl + '/api/debug/sessions/' + $restartSessionId + '?tenantId=tenant-alibaba') -Method Delete -Headers @{ 'X-CSRF-TOKEN' = (Get-Csrf) } -TimeoutSec 10 -WebSession $webSession }
        Assert-HttpStatus 404 { Invoke-RestMethod ($BaseUrl + '/api/debug/memory/' + $restartSessionId) -TimeoutSec 10 -WebSession $webSession } '清理后当前身份仍能读取旧会话。'
        $otherTenantAfter = Invoke-LocalRequest { Invoke-RestMethod ($BaseUrl + '/api/debug/memory/' + $otherSessionId + '?tenantId=tenant-demo') -TimeoutSec 10 -WebSession $webSession }
        Assert (@($otherTenantAfter.messages).Count -eq @($otherTenantBefore.messages).Count) '清理会话误删其他租户数据。'
        & (Join-Path $PSScriptRoot 'reproduce.ps1') -Action Stop
        if ($LASTEXITCODE -ne 0) { throw '无法停止当前演示服务。' }
        & (Join-Path $PSScriptRoot 'reproduce.ps1') @startArgs
        if ($LASTEXITCODE -ne 0) { throw '无法重启当前演示服务。' }
        $webSession = Connect-Demo
        Assert-HttpStatus 404 { Invoke-RestMethod ($BaseUrl + '/api/debug/memory/' + $restartSessionId) -TimeoutSec 10 -WebSession $webSession } '清理后重启仍能读取旧会话。'
        $otherTenantFinal = Invoke-LocalRequest { Invoke-RestMethod ($BaseUrl + '/api/debug/memory/' + $otherSessionId + '?tenantId=tenant-demo') -TimeoutSec 10 -WebSession $webSession }
        Assert (@($otherTenantFinal.messages).Count -eq @($otherTenantBefore.messages).Count) '清理并重启后其他租户数据丢失。'
    }
    $report = @{ status = 'PASS'; checkedUtc = [DateTime]::UtcNow.ToString('o'); baseUrl = $BaseUrl; sessionId = $sessionId; approvalId = $approval.applyId; cases = @($results.ToArray()); note = '验证 Mock 端到端流程；内置 v1 为模拟对照，不证明真实模型准确率。' }
    $report.restartChecked = [bool]$Restart
    if ($Restart) { $report.restartSessionId = $restartSessionId; $report.resumedBudget = 1500 }
} catch {
    $report = @{ status = 'FAIL'; checkedUtc = [DateTime]::UtcNow.ToString('o'); baseUrl = $BaseUrl; sessionId = $sessionId; cases = @($results.ToArray()); error = $_.Exception.Message }
    [System.IO.File]::WriteAllText((Join-Path $localRoot 'verification.json'), ($report | ConvertTo-Json -Depth 12), $utf8)
    throw
}
[System.IO.File]::WriteAllText((Join-Path $localRoot 'verification.json'), ($report | ConvertTo-Json -Depth 12), $utf8)
Write-Host ('验收通过；报告：' + (Join-Path $localRoot 'verification.json'))
Write-Host ('本次创建的演示申请：' + $approval.applyId + '（仅本地模拟，没有调用真实 OA）')
