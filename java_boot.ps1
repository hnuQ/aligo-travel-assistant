Param()
$ErrorActionPreference = 'Stop'
$proj = Split-Path $PSScriptRoot -Parent
$jar = Join-Path $proj 'target/aligo-travel-agent-1.0.0.jar'
if (!(Test-Path $jar)) {
    throw ('未找到打包文件，请先运行 mvn package：' + $jar)
}
& java -jar $jar
