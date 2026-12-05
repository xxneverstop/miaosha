#requires -Version 5.1
<#
.SYNOPSIS
    测试台的本机后端启动入口，复用仓库的 Docker 依赖检查和 Maven 启动流程。
.DESCRIPTION
    在内存里修正 Windows PowerShell 5.1 的 MySQL 参数并保留失败日志。原脚本路径用于解析工作目录，测试台日志写入本目录。
#>
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$devScript = Join-Path $projectRoot 'scripts\start-dev.ps1'
$source = Get-Content -LiteralPath $devScript -Raw -Encoding UTF8

$logStatement = '$logDir = Join-Path $projectRoot ''logs'''
if (-not $source.Contains($logStatement)) {
    throw '仓库启动脚本的日志路径写法已更新，请同步检查测试台的 start-backend.ps1。'
}
$source = $source.Replace($logStatement, '$logDir = Join-Path $projectRoot ''test-viewer\logs''')

# Windows PowerShell 会把传给 Invoke-LocalDocker 的 -h127.0.0.1 拆成两个参数。
$source = $source.Replace(' -h127.0.0.1 ', " '--host=127.0.0.1' ")
# 保留原查询和重试，只取消 MySQL 的静默重定向，打印失败原因并过滤密码。
$quietMysqlProbe = '(?m)^(?<indent>[ \t]*)(?<command>Invoke-LocalDocker exec -e MYSQL_PWD [^\r\n]+?) \*> \$null(?=\r?$)'
$loggedMysqlProbe = @'
${indent}$mysqlOutput = @(${command} 2>&1)
${indent}if ($LASTEXITCODE -ne 0) {
${indent}    $mysqlError = [string]($mysqlOutput | Select-Object -First 1)
${indent}    Write-Host "  [MySQL] 探测失败（退出码 $LASTEXITCODE） $($mysqlError.Replace($env:MYSQL_PWD, '***'))"
${indent}}
'@
$source = [regex]::Replace($source, $quietMysqlProbe, $loggedMysqlProbe)

# 以原文件路径解析内存副本，使 $PSScriptRoot 和异常位置仍指向仓库脚本。
$tokens = $parseErrors = $null
$ast = [System.Management.Automation.Language.Parser]::ParseInput($source, $devScript, [ref]$tokens, [ref]$parseErrors)
if ($parseErrors.Count) { throw "无法解析开发启动脚本。$($parseErrors[0].Message)" }
& ($ast.GetScriptBlock())
