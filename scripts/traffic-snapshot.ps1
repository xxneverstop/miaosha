#requires -Version 5.1
<##
.SYNOPSIS
读取一次秒杀压测前后快照，保存 MySQL、Redis 和消费凭证状态。

.DESCRIPTION
脚本只读测试库和 Redis，不执行重置、删除或库存修改。
默认连接本机 Docker Desktop 的 miaosha-mysql 和 miaosha-redis。
#>
[CmdletBinding()]
param(
    [ValidateRange(1, 2147483647)]
    [int]$ItemId = 6,
    [ValidateRange(1, 2147483647)]
    [int]$PromoId = 1,
    [ValidatePattern('^[A-Za-z0-9_]+$')]
    [string]$Database = 'miaosha',
    [string]$MysqlContainer = 'miaosha-mysql',
    [string]$RedisContainer = 'miaosha-redis',
    [ValidateRange(0, 15)]
    [int]$RedisDb = 10,
    [string]$DockerContext = 'desktop-linux',
    [string]$OutputPath = (Join-Path (Split-Path -Parent $PSScriptRoot) ("logs/traffic-snapshot-{0}.json" -f (Get-Date -Format 'yyyyMMdd-HHmmss')))
)

$ErrorActionPreference = 'Stop'

function Get-DockerPrefix {
    <# 返回 Docker 命令的上下文参数。 #>
    if ([string]::IsNullOrWhiteSpace($DockerContext)) {
        return @()
    }
    return @('--context', $DockerContext)
}

function Get-SecretValue([string]$Name, [string]$Prompt) {
    <# 优先读取环境变量，缺少时再安全地向当前用户询问。 #>
    $value = [Environment]::GetEnvironmentVariable($Name)
    if (-not [string]::IsNullOrWhiteSpace($value)) {
        return $value
    }
    $secure = Read-Host $Prompt -AsSecureString
    return [System.Net.NetworkCredential]::new('', $secure).Password
}

$mysqlPassword = Get-SecretValue 'MYSQL_PASSWORD' '请输入 MySQL root 密码'
$redisPassword = [Environment]::GetEnvironmentVariable('REDIS_PASSWORD')
if ([string]::IsNullOrWhiteSpace($redisPassword)) {
    $redisPassword = [Environment]::GetEnvironmentVariable('SPRING_REDIS_PASSWORD')
}
if ([string]::IsNullOrWhiteSpace($redisPassword)) {
    $redisPassword = Get-SecretValue 'REDIS_PASSWORD' '请输入 Redis 密码'
}

function Invoke-MySqlQuery([string]$Sql) {
    <# 执行只读 SQL，返回无表头、制表符分隔的文本。 #>
    $arguments = @(Get-DockerPrefix)
    $arguments += @(
        'exec', '-e', "MYSQL_PWD=$mysqlPassword", $MysqlContainer,
        'mysql', '-uroot', '-NB', '--raw', '--connect-timeout=5', '-D', $Database, '-e', $Sql
    )
    $output = & docker @arguments 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw "MySQL 查询失败：$($output -join "`n")"
    }
    return ($output -join "`n").Trim()
}

function Invoke-RedisCommand([string[]]$Command) {
    <# 执行只读 Redis 命令，返回原始文本。 #>
    $arguments = @(Get-DockerPrefix)
    $arguments += @('exec')
    if (-not [string]::IsNullOrWhiteSpace($redisPassword)) {
        $arguments += @('-e', "REDISCLI_AUTH=$redisPassword")
    }
    $arguments += @($RedisContainer, 'redis-cli', '--raw', '-n', $RedisDb)
    $arguments += $Command
    $output = & docker @arguments 2>&1
    if ($LASTEXITCODE -ne 0) {
        throw "Redis 查询失败：$($output -join "`n")"
    }
    return ($output -join "`n").Trim()
}

function Convert-NullableInt64([string]$Value) {
    <# 将 Redis 空值转换成 JSON null，数值保留为整数。 #>
    if ([string]::IsNullOrWhiteSpace($Value) -or $Value -eq '(nil)') {
        return $null
    }
    return [Int64]$Value
}

function Get-StatusCounts([string]$Rows) {
    <# 将 stock_log 的状态统计转换成 JSON 对象。 #>
    $result = [ordered]@{}
    if ([string]::IsNullOrWhiteSpace($Rows)) {
        return $result
    }
    foreach ($row in ($Rows -split "`r?`n")) {
        $parts = $row -split "`t"
        if ($parts.Count -ge 2) {
            $result["status_$($parts[0])"] = [Int64]$parts[1]
        }
    }
    return $result
}

$mysqlStock = Invoke-MySqlQuery "SELECT COALESCE(stock, -1) FROM item_stock WHERE item_id = $ItemId;"
$mysqlSales = Invoke-MySqlQuery "SELECT COALESCE(sales, -1) FROM item WHERE id = $ItemId;"
$orderState = Invoke-MySqlQuery "SELECT COUNT(*), COALESCE(SUM(amount), 0) FROM order_info WHERE item_id = $ItemId AND promo_id = $PromoId;"
$stockLogRows = Invoke-MySqlQuery "SELECT status, COUNT(*) FROM stock_log WHERE item_id = $ItemId GROUP BY status ORDER BY status;"
$hasConsumeLog = Invoke-MySqlQuery "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'stock_consume_log';"

$orderParts = $orderState -split "`t"
if ($orderParts.Count -lt 2) {
    throw "订单统计结果格式异常：$orderState"
}

$redisStock = Convert-NullableInt64 (Invoke-RedisCommand @('GET', "promo_item_stock_$ItemId"))
$redisDoor = Convert-NullableInt64 (Invoke-RedisCommand @('GET', "promo_door_count_$PromoId"))

$consumeState = $null
if ($hasConsumeLog -eq '1') {
    $consumeState = [Int64](Invoke-MySqlQuery "SELECT COUNT(*) FROM stock_consume_log WHERE item_id = $ItemId;")
}

$snapshot = [ordered]@{
    captured_at = (Get-Date).ToString('o')
    item_id = $ItemId
    promo_id = $PromoId
    mysql = [ordered]@{
        stock = if ($mysqlStock) { [Int64]$mysqlStock } else { $null }
        sales = if ($mysqlSales) { [Int64]$mysqlSales } else { $null }
        order_count = [Int64]$orderParts[0]
        ordered_amount = [Int64]$orderParts[1]
        stock_log_by_status = Get-StatusCounts $stockLogRows
        stock_consume_log_count = $consumeState
    }
    redis = [ordered]@{
        stock = $redisStock
        door_count = $redisDoor
    }
}

$resolvedOutputPath = [System.IO.Path]::GetFullPath($OutputPath)
$parent = Split-Path -Parent $resolvedOutputPath
if (-not [string]::IsNullOrWhiteSpace($parent)) {
    New-Item -ItemType Directory -Path $parent -Force | Out-Null
}
$json = $snapshot | ConvertTo-Json -Depth 8
[System.IO.File]::WriteAllText($resolvedOutputPath, $json, [System.Text.UTF8Encoding]::new($false))
Write-Host "[traffic] snapshot=$OutputPath" -ForegroundColor Green
Write-Host $json
