param(
    [ValidateSet('Start', 'Build', 'Status', 'Stop')]
    [string]$Action = 'Start',
    [ValidateRange(1024, 65535)][int]$Port = 8080,
    [string]$JavaHome = '',
    [switch]$UseExistingJar,
    [switch]$Offline
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$repo = Split-Path $PSScriptRoot -Parent
$localRoot = Join-Path $repo '.local-repro'
$runtime = Join-Path $localRoot 'runtime'
$stateFile = Join-Path $localRoot 'server.json'
$buildFile = Join-Path $localRoot 'build.json'
$utf8 = [System.Text.UTF8Encoding]::new($false)
New-Item -ItemType Directory -Path $runtime -Force | Out-Null

function Save-Json($Path, $Value) {
    [System.IO.File]::WriteAllText($Path, ($Value | ConvertTo-Json -Depth 8), $utf8)
}

function Find-Java {
    $candidates = @(
        $JavaHome, $env:JAVA_HOME,
        'E:\developer-tools\HBuilderX\plugins\amazon-corretto',
        'C:\Program Files\JetBrains\PyCharm 2025.2.0.1\jbr',
        'E:\developer-tools\temurin-jre17\jdk-17.0.20.1+1-jre'
    )
    $command = Get-Command java -ErrorAction SilentlyContinue
    if ($command) { $candidates += Split-Path (Split-Path $command.Source -Parent) -Parent }
    foreach ($candidate in $candidates | Where-Object { $_ } | Select-Object -Unique) {
        $exe = Join-Path $candidate 'bin\java.exe'
        if (!(Test-Path -LiteralPath $exe)) { continue }
        $version = (& $exe -version 2>&1 | Out-String)
        if ($LASTEXITCODE -ne 0 -or $version -notmatch 'version "(\d+)') { continue }
        if ([int]$Matches[1] -lt 17) { continue }
        if ($Action -eq 'Build' -and !(Test-Path (Join-Path $candidate 'bin\javac.exe'))) { continue }
        Write-Host ('Java: ' + $exe)
        return [System.IO.Path]::GetFullPath($candidate)
    }
    throw '未找到 Java 17+。构建需要完整 JDK；可用 -JavaHome 指定目录。'
}

function Get-ManagedProcess {
    if (!(Test-Path -LiteralPath $stateFile)) { return $null }
    $state = Get-Content -Raw -Encoding utf8 $stateFile | ConvertFrom-Json
    $proc = Get-Process -Id $state.pid -ErrorAction SilentlyContinue
    if (!$proc) { return $null }
    if ($proc.StartTime.ToUniversalTime() -ne ([datetime]$state.startedUtc).ToUniversalTime()) {
        throw '记录中的 PID 已被其他进程复用，拒绝操作。'
    }
    if ($proc.Path -ne $state.java) { throw 'Java 路径与启动记录不符，拒绝操作。' }
    return $proc
}

if ($Action -eq 'Stop') {
    $proc = Get-ManagedProcess
    if ($proc) {
        Stop-Process -Id $proc.Id
        $proc.WaitForExit(10000) | Out-Null
        if (!$proc.HasExited) { throw '服务未能停止。' }
        Write-Host ('已停止本脚本启动的服务，PID=' + $proc.Id)
    } else { Write-Host '本脚本启动的服务未在运行。' }
    exit 0
}

if ($Action -eq 'Status') {
    $proc = Get-ManagedProcess
    if (!$proc) { Write-Host '服务未在运行。'; exit 1 }
    $state = Get-Content -Raw -Encoding utf8 $stateFile | ConvertFrom-Json
    $provider = Invoke-RestMethod ($state.baseUrl + '/api/debug/provider') -TimeoutSec 5
    if ($provider.provider -ne 'mock') { throw '服务不是预期的 mock 模式。' }
    Write-Host ('运行中，PID=' + $proc.Id + '，地址=' + $state.baseUrl + '，provider=mock')
    exit 0
}

if ($Action -eq 'Build') {
    $javaDir = Find-Java
    $tools = Join-Path $localRoot 'tools'
    New-Item -ItemType Directory -Path $tools -Force | Out-Null
    $mavenVersion = '3.9.16'
    $mavenName = 'apache-maven-' + $mavenVersion
    $maven = Join-Path $tools ($mavenName + '\bin\mvn.cmd')
    if (!(Test-Path -LiteralPath $maven)) {
        if ($Offline) { throw '离线构建需要已缓存的 Maven，请先执行一次联网 Build。' }
        $archive = Join-Path $tools ($mavenName + '-bin.zip')
        $checksum = $archive + '.sha512'
        $downloadRoot = 'https://downloads.apache.org/maven/maven-3/' + $mavenVersion + '/binaries/'
        $curl = (Get-Command curl.exe -ErrorAction Stop).Source
        Write-Host '下载项目内便携 Maven（不修改系统 PATH）。'
        & $curl --fail --location --retry 2 --connect-timeout 20 --max-time 180 ($downloadRoot + $mavenName + '-bin.zip') --output $archive
        if ($LASTEXITCODE -ne 0) { throw 'Maven 下载失败。' }
        & $curl --fail --location --retry 2 --connect-timeout 20 --max-time 60 ($downloadRoot + $mavenName + '-bin.zip.sha512') --output $checksum
        if ($LASTEXITCODE -ne 0) { throw 'Maven 校验文件下载失败。' }
        $expected = [regex]::Match((Get-Content -Raw $checksum), '[A-Fa-f0-9]{128}').Value
        $actual = (Get-FileHash -LiteralPath $archive -Algorithm SHA512).Hash
        if (!$expected -or $expected -ne $actual) { throw 'Maven SHA512 校验失败。' }
        Expand-Archive -LiteralPath $archive -DestinationPath $tools
    }
    $source = Join-Path $localRoot ('builds\' + [guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Path $source -Force | Out-Null
    Copy-Item -LiteralPath (Join-Path $repo 'pom.xml') -Destination $source
    Copy-Item -LiteralPath (Join-Path $repo 'src') -Destination $source -Recurse
    $settings = Join-Path $PSScriptRoot 'maven-settings.xml'
    $oldJava = $env:JAVA_HOME
    $oldPath = $env:PATH
    $oldMavenOpts = $env:MAVEN_OPTS
    try {
        $env:JAVA_HOME = $javaDir
        $env:PATH = (Join-Path $javaDir 'bin') + ';' + $oldPath
        $env:MAVEN_OPTS = ($oldMavenOpts + ' -Dfile.encoding=UTF-8').Trim()
        & $maven --version
        $mavenArgs = @('-B', '-ntp', '-s', $settings, '-gs', $settings, ('-Dmaven.repo.local=' + (Join-Path $localRoot 'm2')), '-f', (Join-Path $source 'pom.xml'), 'package')
        if ($Offline) { $mavenArgs += '-o' }
        & $maven @mavenArgs
        if ($LASTEXITCODE -ne 0) { throw ('源码构建失败，检查构建目录：' + $source) }
    } finally {
        $env:JAVA_HOME = $oldJava
        $env:PATH = $oldPath
        $env:MAVEN_OPTS = $oldMavenOpts
    }
    $jar = Join-Path $source 'target\aligo-travel-agent-1.0.0.jar'
    if (!(Test-Path -LiteralPath $jar)) { throw 'Maven 未生成预期 JAR。' }
    Save-Json $buildFile @{ jar = $jar; sha256 = (Get-FileHash $jar).Hash; java = $javaDir; maven = $mavenVersion; builtUtc = [DateTime]::UtcNow.ToString('o') }
    Write-Host ('源码构建成功：' + $jar)
    Write-Host '项目没有自动化单元测试；请继续运行 verify.ps1 验收真实接口流程。'
    exit 0
}

$proc = Get-ManagedProcess
if ($proc) {
    $state = Get-Content -Raw -Encoding utf8 $stateFile | ConvertFrom-Json
    $provider = Invoke-RestMethod ($state.baseUrl + '/api/debug/provider') -TimeoutSec 5
    if ($provider.provider -ne 'mock') { throw '已记录服务不是预期的 mock 模式。' }
    Write-Host ('服务已在运行：' + $state.baseUrl + '，PID=' + $proc.Id)
    exit 0
}
$listeners = @(Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue)
if ($listeners.Count -gt 0) { throw ('端口 ' + $Port + ' 已被占用。用 -Port 指定其他端口，不自动终止现有进程。') }
$javaDir = Find-Java
$java = Join-Path $javaDir 'bin\java.exe'
$jar = Join-Path $repo 'target\aligo-travel-agent-1.0.0.jar'
if (!$UseExistingJar -and (Test-Path $buildFile)) {
    $build = Get-Content -Raw -Encoding utf8 $buildFile | ConvertFrom-Json
    $jar = $build.jar
    if ((Get-FileHash -LiteralPath $jar).Hash -ne $build.sha256) { throw '构建 JAR 与记录哈希不符。' }
}
if (!(Test-Path -LiteralPath $jar)) { throw '没有可运行 JAR，请先执行 -Action Build。' }
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss-fff'
$stdout = Join-Path $localRoot ('server-' + $stamp + '.out.log')
$stderr = Join-Path $localRoot ('server-' + $stamp + '.err.log')
$argsText = '-Dfile.encoding=UTF-8 -Djava.net.preferIPv4Stack=true -jar "' + $jar + '" --server.address=127.0.0.1 --server.port=' + $Port + ' --travel.llm.provider=mock'
$proc = Start-Process -FilePath $java -ArgumentList $argsText -WorkingDirectory $runtime -WindowStyle Hidden -RedirectStandardOutput $stdout -RedirectStandardError $stderr -PassThru
$proc.Refresh()
$baseUrl = 'http://127.0.0.1:' + $Port
Save-Json $stateFile @{ pid = $proc.Id; startedUtc = $proc.StartTime.ToUniversalTime().ToString('o'); java = $java; jar = $jar; baseUrl = $baseUrl; runtime = $runtime; stdout = $stdout; stderr = $stderr }
for ($attempt = 0; $attempt -lt 45; $attempt++) {
    $proc.Refresh()
    if ($proc.HasExited) { throw ('Java 启动失败，日志：' + $stderr + ' / ' + $stdout) }
    try {
        $provider = Invoke-RestMethod ($baseUrl + '/api/debug/provider') -TimeoutSec 2
        if ($provider.provider -eq 'mock') {
            Write-Host ('启动成功：' + $baseUrl + '/chat.html，PID=' + $proc.Id)
            Write-Host ('审批演示数据：' + (Join-Path $runtime 'data\approvals.json'))
            exit 0
        }
    } catch { }
    Start-Sleep -Seconds 1
}
throw ('服务未在等待期限内就绪，查看日志：' + $stdout + ' / ' + $stderr)
