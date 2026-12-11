#requires -Version 5.1
<#
.SYNOPSIS
在 Windows 本机的专用测试库里注册一个新用户并验证一笔真实秒杀订单。
.EXAMPLE
.\scripts\smoke-order.ps1 -TestDatabase miaosha
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidatePattern('^[A-Za-z0-9_]+$')]
    [string]$TestDatabase,
    # 仅允许本机端口，避免把注册和下单冒烟误发到远端环境。
    [ValidatePattern('^http://127\.0\.0\.1:[0-9]+$')]
    [string]$BaseUrl = 'http://127.0.0.1:18091',
    [string]$AppLogPath = (Join-Path (Split-Path -Parent $PSScriptRoot) 'logs/local-dev-app.log')
)

$ErrorActionPreference = 'Stop'
$session = New-Object Microsoft.PowerShell.Commands.WebRequestSession
$stockQuery = "SELECT CONCAT_WS('|', s.stock, i.sales) FROM item_stock s JOIN item i ON i.id = s.item_id WHERE i.id = 6;"

function Read-TestSql([string]$Sql) {
    # 用容器原有的 MySQL 密码，SQL 走标准输入。
    $rows = $Sql | docker --context desktop-linux exec -i miaosha-mysql sh -c 'MYSQL_PWD=$MYSQL_ROOT_PASSWORD exec mysql -uroot -NB --connect-timeout=5 -D $1' sh $TestDatabase
    if ($LASTEXITCODE -ne 0) {
        throw "无法查询 miaosha-mysql 中的测试库 $TestDatabase，请确认容器和测试库已就绪。"
    }
    return ($rows -join "`n").Trim()
}

function Read-TestRedis([string[]]$Command) {
    $result = docker --context desktop-linux exec --env REDISCLI_AUTH miaosha-redis redis-cli --raw -n 10 @Command
    if ($LASTEXITCODE -ne 0 -or $result -match '^(ERR|NOAUTH|WRONGPASS|AUTH failed|Could not connect)') {
        throw '无法读取 miaosha-redis 的 DB 10，请确认容器就绪及 Redis 密码正确。'
    }
    return ($result -join "`n").Trim()
}

function Invoke-TestApi([string]$Path, [hashtable]$Form, [switch]$AllowBusinessError) {
    $request = @{
        Uri = "$baseUrl$Path"
        WebSession = $session
        TimeoutSec = 10
        MaximumRedirection = 0
    }
    if ($null -ne $Form) {
        $request.Method = 'Post'
        $request.ContentType = 'application/x-www-form-urlencoded'
        $request.Body = $Form
    }

    try {
        $response = Invoke-RestMethod @request
    } catch {
        throw "请求 $Path 失败。$($_.Exception.Message)"
    }
    if ($AllowBusinessError) { return $response }
    if ($response.status -cne 'success') {
        throw "$Path 业务失败 [$($response.data.errCode)] $($response.data.errMsg)"
    }
    return $response.data
}

function Wait-AppLog([regex]$Pattern, [string]$Failure) {
    $deadline = [DateTime]::UtcNow.AddSeconds(15)
    do {
        # OTP 只写到控制台，启动脚本把控制台输出也存到本地日志。
        $match = Select-String -LiteralPath $AppLogPath -Pattern $Pattern.ToString() | Select-Object -Last 1
        if ($null -ne $match) {
            return $match.Matches[0]
        }
        Start-Sleep -Milliseconds 500
    } while ([DateTime]::UtcNow -lt $deadline)
    throw $Failure
}

$previousRedisAuth = $env:REDISCLI_AUTH
try {
    Write-Host "[1/7] 检查本机后端日志和专用测试库 $TestDatabase" -ForegroundColor Cyan
    if (-not (Test-Path -LiteralPath $AppLogPath -PathType Leaf)) {
        throw "找不到 $AppLogPath，请先用 start-dev.ps1 启动后端。"
    }

    # 固定使用指南里的本机后端和容器，避免把订单发到远端 Docker 环境。
    $dockerEndpoint = docker --context desktop-linux context inspect desktop-linux --format '{{.Endpoints.docker.Host}}'
    if ($LASTEXITCODE -ne 0 -or $dockerEndpoint -ne 'npipe:////./pipe/dockerDesktopLinuxEngine') {
        throw '找不到 Docker Desktop 的本机 Linux Engine 上下文。请打开 Docker Desktop 并切到 Linux 容器。'
    }

    $promo = Read-TestSql "SELECT CONCAT_WS('|', item_id, IF(NOW() >= start_date AND NOW() < end_date, 1, 0)) FROM promo WHERE id = 1;"
    if ($promo -ne '6|1') {
        throw '测试活动 1 未关联商品 6 或当前不在活动期，请按开发指南第 7.2 节准备活动。'
    }
    $before = Read-TestSql $stockQuery
    if ($before -notmatch '^([1-9][0-9]*)\|([0-9]+)$') {
        throw '商品 6 缺少可用库存或销量数据，请核对测试库的种子数据。'
    }
    $initialStock = [long]$Matches[1]
    # 第二次换号请求必须仍有库存，才会进入资格唯一键裁决。
    if ($initialStock -lt 2) { throw '测试活动至少需要 2 件库存，才能验证换号购买被资格约束拒绝。' }
    $initialSales = [long]$Matches[2]

    $env:REDISCLI_AUTH = $env:REDIS_PASSWORD
    if (-not $env:REDISCLI_AUTH) {
        $env:REDISCLI_AUTH = $env:SPRING_REDIS_PASSWORD
    }
    if (-not $env:REDISCLI_AUTH) {
        $secret = Read-Host '请输入本机 Redis 的现用密码' -AsSecureString
        $env:REDISCLI_AUTH = [System.Net.NetworkCredential]::new('', $secret).Password
    }
    if (-not $env:REDISCLI_AUTH) { throw 'Redis 密码不能为空。' }

    $cachedStock = Read-TestRedis @('GET', 'promo_item_stock_6')
    # 正在进行的活动必须已发布；冒烟脚本绝不重新写库存。
    if ($cachedStock -eq '' -or (Read-TestRedis @('EXISTS', 'promo_published_1')) -ne '1' -or
            (Read-TestRedis @('EXISTS', 'promo_door_count_1')) -ne '1') {
        throw '活动库存或发布标记缺失，请先核对测试环境；冒烟脚本不会重置库存。'
    }
    if ($cachedStock -ne [string]$initialStock) {
        throw "库存尚未对齐（Redis $cachedStock，MySQL $initialStock），请先等待此前订单同步并核对库存。"
    }

    Write-Host '[2/7] 申请 OTP，注册并登录测试账号' -ForegroundColor Cyan
    $phone = "199$(Get-Random -Minimum 10000000 -Maximum 100000000)"
    $password = [guid]::NewGuid().ToString('N')
    $userQuery = "SELECT id FROM user_info WHERE telphone = '$phone';"
    if (Read-TestSql $userQuery) { throw '生成的测试手机号已存在，请再运行一次。' }

    $null = Invoke-TestApi '/user/getotp' @{ telphone = $phone }
    $otp = Wait-AppLog "telphone = $phone & otpCode = ([0-9]+)" '未在后端日志里找到本次注册 OTP。'
    # OTP 和注册共用一个 HTTP 会话，登录凭证只放在后续请求的表单里。
    $null = Invoke-TestApi '/user/register' @{
        telphone = $phone; otpCode = $otp.Groups[1].Value; name = 'S0 Smoke'; gender = 1; age = 20; password = $password
    }
    $loginToken = [string](Invoke-TestApi '/user/login' @{ telphone = $phone; password = $password })
    if ($loginToken -cnotmatch '^[a-f0-9]{32}$') { throw '登录响应缺少有效的登录凭证。' }
    $userId = Read-TestSql $userQuery
    # 确认后端确实使用所选 MySQL 和 Redis，再继续下单。
    if ($userId -notmatch '^[1-9][0-9]*$' -or (Read-TestRedis @('EXISTS', $loginToken)) -ne '1') {
        throw '未在目标测试库和 Redis 中找到本轮注册、登录记录，已停止下单。'
    }

    Write-Host "[3/7] 核对活动 1 已发布（商品 6，库存 $initialStock）" -ForegroundColor Cyan
    if ((Read-TestRedis @('GET', 'promo_item_stock_6')) -ne [string]$initialStock) {
        throw 'Redis 库存与 MySQL 基线不一致。'
    }

    Write-Host '[4/7] 获取秒杀令牌，提交一笔购买 1 件的订单' -ForegroundColor Cyan
    $promoToken = [string](Invoke-TestApi '/order/generatetoken' @{
        token = $loginToken; itemId = 6; promoId = 1; verifyCode = ''
    })
    if (-not $promoToken) { throw '接口返回成功，但未发放秒杀令牌。' }
    $requestId = [guid]::NewGuid().ToString('N')
    $orderResponse = Invoke-TestApi '/order/createorder' @{
        token = $loginToken; itemId = 6; promoId = 1; promoToken = $promoToken; amount = 1; requestId = $requestId
    } -AllowBusinessError
    if ($orderResponse.status -eq 'pending') {
        # HTTP 超时只代表仍在后台处理；用原 requestId 等待订单事务的最终结果。
        $deadline = [DateTime]::UtcNow.AddSeconds(20)
        do {
            Start-Sleep -Milliseconds 300
            $orderResponse = Invoke-TestApi "/order/result?token=$loginToken&requestId=$requestId" $null -AllowBusinessError
        } while ($orderResponse.status -eq 'pending' -and [DateTime]::UtcNow -lt $deadline)
    }
    if ($orderResponse.status -ne 'success') {
        throw "首单未确认成功，状态=$($orderResponse.status)，错误码=$($orderResponse.data.errCode)。"
    }
    $orderResult = $orderResponse.data

    Write-Host '[5/7] 核对订单事务和库存流水，等待 RocketMQ 同步' -ForegroundColor Cyan
    $orderLog = Wait-AppLog "Order committed, userId=$userId, orderId=([0-9]+), stockLogId=([a-f0-9]{32})" '下单接口返回成功，但未找到本轮订单和库存流水的关联日志。'
    $orderId = $orderLog.Groups[1].Value
    $stockLogId = $orderLog.Groups[2].Value
    if ($orderResult -and $orderResult.orderId -and $orderResult.orderId -ne $orderId) {
        throw "下单响应返回的 orderId ($($orderResult.orderId)) 与后端提交日志 ($orderId) 不一致。"
    }
    Write-Host "      requestId=$requestId  orderId=$orderId  stockLogId=$stockLogId"

    $order = Read-TestSql "SELECT CONCAT_WS('|', id, item_id, promo_id, amount) FROM order_info WHERE user_id = $userId;"
    $stockLog = Read-TestSql "SELECT CONCAT_WS('|', item_id, amount, status) FROM stock_log WHERE stock_log_id = '$stockLogId';"
    if ($order -ne "$orderId|6|1|1" -or $stockLog -ne '6|1|2') {
        throw '订单数量、商品、活动或库存流水状态与本轮请求不符。'
    }
    if ((Read-TestSql "SELECT COUNT(*) FROM promo_purchase WHERE promo_id = 1 AND user_id = $userId;") -ne '1') {
        throw '首单已提交，但活动购买资格未随订单落库。'
    }

    $expectedStock = $initialStock - 1
    $expectedSales = $initialSales + 1
    $deadline = [DateTime]::UtcNow.AddSeconds(30)
    do {
        $dbState = Read-TestSql $stockQuery
        $redisStock = Read-TestRedis @('GET', 'promo_item_stock_6')
        if ($dbState -eq "$expectedStock|$expectedSales" -and $redisStock -eq [string]$expectedStock) {
            break
        }
        Start-Sleep -Seconds 1
    } while ([DateTime]::UtcNow -lt $deadline)
    if ($dbState -ne "$expectedStock|$expectedSales" -or $redisStock -ne [string]$expectedStock) {
        throw "30 秒内库存在预期值上未收敛。Redis 库存=$redisStock，MySQL 库存|销量=$dbState，预期=$expectedStock|$expectedSales。订单已提交，请先排查 MQ 再重跑。"
    }

    Write-Host '[6/7] 换 requestId 再次下单并查询失败原因' -ForegroundColor Cyan
    # 避开单实例 5 QPS 的正常限流，确保第二次请求进入资格裁决。
    Start-Sleep -Milliseconds 250
    $secondRequestId = [guid]::NewGuid().ToString('N')
    $secondResponse = Invoke-TestApi '/order/createorder' @{
        token = $loginToken; itemId = 6; promoId = 1; promoToken = $promoToken; amount = 1; requestId = $secondRequestId
    } -AllowBusinessError
    if ($secondResponse.status -eq 'pending') {
        $deadline = [DateTime]::UtcNow.AddSeconds(15)
        do {
            Start-Sleep -Milliseconds 500
            $secondResponse = Invoke-TestApi "/order/result?token=$loginToken&requestId=$secondRequestId" $null -AllowBusinessError
        } while ($secondResponse.status -eq 'pending' -and [DateTime]::UtcNow -lt $deadline)
    }
    if ($secondResponse.status -ne 'fail' -or $secondResponse.data.errCode -ne 30005) {
        throw "换号请求应返回已购买 30005，实际状态=$($secondResponse.status)，错误码=$($secondResponse.data.errCode)。"
    }
    $retryResult = Invoke-TestApi "/order/result?token=$loginToken&requestId=$secondRequestId" $null -AllowBusinessError
    if ($retryResult.status -ne 'fail' -or $retryResult.data.errCode -ne 30005) {
        throw '换号失败后，原 requestId 查单未稳定返回已购买 30005。'
    }

    Write-Host '[7/7] 确认换号失败没有新增订单或扣减库存' -ForegroundColor Cyan
    $orderCount = Read-TestSql "SELECT COUNT(*) FROM order_info WHERE user_id = $userId AND promo_id = 1;"
    $purchaseCount = Read-TestSql "SELECT COUNT(*) FROM promo_purchase WHERE user_id = $userId AND promo_id = 1;"
    $failedLog = Read-TestSql "SELECT CONCAT_WS('|', status, fail_code) FROM stock_log WHERE user_id = $userId AND request_id = '$secondRequestId';"
    $afterDbState = Read-TestSql $stockQuery
    $afterRedisStock = Read-TestRedis @('GET', 'promo_item_stock_6')
    if ($orderCount -ne '1' -or $purchaseCount -ne '1' -or $failedLog -ne '3|30005' -or
        $afterDbState -ne "$expectedStock|$expectedSales" -or $afterRedisStock -ne [string]$expectedStock) {
        throw '换号失败后，订单、资格、失败流水、Redis 库存或 MySQL 库存/销量与预期不符。'
    }
    Write-Host "冒烟通过。仅一笔订单；换号返回 30005；Redis/MySQL 库存 $initialStock -> $expectedStock，销量 $initialSales -> $expectedSales。" -ForegroundColor Green
} finally {
    $env:REDISCLI_AUTH = $previousRedisAuth
}
