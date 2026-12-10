$ErrorActionPreference = 'Stop'
$proj = Split-Path $PSScriptRoot -Parent
$out1 = Join-Path $proj 'Agent面试资料.pdf'
$out2 = Join-Path $proj 'src/main/resources/static/Agent面试资料.pdf'
$inputHtml = [System.IO.Path]::GetTempPath() | Join-Path -ChildPath 'agent_bagu.html'
$chrome = if ($env:CHROME_PATH) { $env:CHROME_PATH } else { Join-Path $env:ProgramFiles 'Google/Chrome/Application/chrome.exe' }
if (!(Test-Path $chrome)) {
    throw '未找到 Chrome，请设置 CHROME_PATH 或安装 Chrome。'
}
if (!(Test-Path $inputHtml)) {
    throw ('未找到待转换 HTML：' + $inputHtml)
}
$profile = Join-Path ([System.IO.Path]::GetTempPath()) ('chrome_pdf_profile_' + [guid]::NewGuid().ToString('N'))
Remove-Item $out1 -ErrorAction SilentlyContinue
& $chrome --headless --disable-gpu --no-sandbox "--user-data-dir=$profile" "--print-to-pdf=$out1" --no-pdf-header-footer ([uri]$inputHtml).AbsoluteUri | Out-Null
if ($LASTEXITCODE -ne 0) {
    throw ('Chrome PDF 转换失败，退出码：' + $LASTEXITCODE)
}
Start-Sleep -Seconds 2
$len = (Get-Item $out1).Length
Copy-Item $out1 $out2 -Force
Write-Output ('pdf=' + $len)
