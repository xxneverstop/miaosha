package com.imooc.miaoshaproject.controller;

import com.google.common.util.concurrent.RateLimiter;
import com.imooc.miaoshaproject.dataobject.StockLogDO;
import com.imooc.miaoshaproject.error.BusinessException;
import com.imooc.miaoshaproject.error.EmBusinessError;
import com.imooc.miaoshaproject.mq.MqProducer;
import com.imooc.miaoshaproject.response.CommonReturnType;
import com.imooc.miaoshaproject.service.ItemService;
import com.imooc.miaoshaproject.service.OrderService;
import com.imooc.miaoshaproject.service.PromoService;
import com.imooc.miaoshaproject.service.StockLogService;
import com.imooc.miaoshaproject.service.impl.OrderRateLimiter;
import com.imooc.miaoshaproject.service.model.OrderTransactionResult;
import com.imooc.miaoshaproject.service.model.UserModel;
import com.imooc.miaoshaproject.util.CodeUtil;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import javax.annotation.PostConstruct;
import javax.imageio.ImageIO;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.awt.image.RenderedImage;
import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.*;

/**
 * 提供秒杀验证码、令牌发放、幂等下单和下单结果查询入口。
 *
 * 下单入口按“本地限流 -> 登录校验 -> requestId 幂等预查 -> 令牌/售罄校验 -> 队列限时背压”执行；
 * 工作线程通过 stock_log 联合唯一索引兜底并发重试，队列超时只释放 HTTP 线程不中断后台事务。
 */
@Controller("order")
@RequestMapping("/order")
@CrossOrigin(origins = {"*"}, allowCredentials = "true")
public class OrderController extends BaseController {

    private static final int MAX_REQUEST_ID_LENGTH = 64;
    private static final int STOCK_LOG_STATUS_PENDING = 1;
    private static final int STOCK_LOG_STATUS_COMMITTED = 2;
    private static final int STOCK_LOG_STATUS_ROLLED_BACK = 3;

    @Autowired
    private OrderService orderService;

    @Autowired
    private HttpServletRequest httpServletRequest;

    @Autowired
    private RedisTemplate redisTemplate;

    @Autowired
    private MqProducer mqProducer;

    @Autowired
    private ItemService itemService;

    @Autowired
    private PromoService promoService;

    @Autowired
    private StockLogService stockLogService;

    @Autowired
    private OrderRateLimiter orderRateLimiter;

    @Value("${miaosha.global-rate-limit-enabled:false}")
    private boolean globalRateLimitEnabled;

    private ExecutorService executorService;

    private RateLimiter orderCreateRateLimiter;

    @Value("${miaosha.sold-out-flag:true}")
    private boolean soldOutFlag = true;

    @Value("${miaosha.second-kill-gate:true}")
    private boolean secondKillGate = true;

    @Value("${miaosha.queue-discharge:true}")
    private boolean queueDischarge = true;

    @Value("${miaosha.verify-code:true}")
    private boolean verifyCodeEnabled = true;

    @Value("${miaosha.rate-limit-qps:5}")
    private double rateLimitQps = 5.0;

    @Value("${miaosha.queue-wait-timeout-ms:500}")
    private long queueWaitTimeoutMs = 500L;

    /**
     * 初始化有界下单线程池和可配置的单实例令牌桶限流器。
     */
    @PostConstruct
    public void init() {
        // 有界队列容量 100，满载时立即触发 AbortPolicy，避免无界排队拖垮内存和线程。
        executorService = new ThreadPoolExecutor(
                20, 20,
                0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(100),
                new ThreadPoolExecutor.AbortPolicy()
        );

        double effectiveQps = rateLimitQps > 0 ? rateLimitQps : 5.0;
        orderCreateRateLimiter = RateLimiter.create(effectiveQps);
    }

    /**
     * 生成图形验证码并将验证码写入 Redis。
     */
    @RequestMapping(value = "/generateverifycode", method = {RequestMethod.GET, RequestMethod.POST})
    @ResponseBody
    public void generateverifycode(HttpServletResponse response) throws BusinessException, IOException {
        UserModel userModel = requireLoginUser("用户还未登陆，不能生成验证码");

        Map<String, Object> map = CodeUtil.generateCodeAndPic();
        redisTemplate.opsForValue().set("verify_code_" + userModel.getId(), map.get("code"));
        redisTemplate.expire("verify_code_" + userModel.getId(), 30, TimeUnit.MINUTES);

        ImageIO.write((RenderedImage) map.get("codePic"), "jpeg", response.getOutputStream());
    }

    /**
     * 校验登录态和可选验证码后，发放秒杀大闸令牌。
     */
    @RequestMapping(value = "/generatetoken", method = {RequestMethod.POST}, consumes = {CONTENT_TYPE_FORMED})
    @ResponseBody
    public CommonReturnType generatetoken(@RequestParam(name = "itemId") Integer itemId,
                                          @RequestParam(name = "promoId") Integer promoId,
                                          @RequestParam(name = "verifyCode") String verifyCode) throws BusinessException {
        UserModel userModel = requireLoginUser("用户还未登陆，不能下单");

        if (verifyCodeEnabled) {
            String inRedisVerifyCode = (String) redisTemplate.opsForValue().get("verify_code_" + userModel.getId());
            if (StringUtils.isEmpty(inRedisVerifyCode)) {
                throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "请求非法");
            }
            if (!inRedisVerifyCode.equalsIgnoreCase(verifyCode)) {
                throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "请求非法，验证码错误");
            }
        }

        String promoToken = promoService.generateSecondKillToken(promoId, itemId, userModel.getId());
        if (promoToken == null) {
            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "生成令牌失败");
        }
        return CommonReturnType.create(promoToken);
    }

    /**
     * 接收带请求号的下单请求，按幂等预查、队列限时背压和唯一索引兜底返回三态结果。
     *
     * @param itemId 商品编号
     * @param amount 购买数量
     * @param promoId 活动编号，可为空
     * @param promoToken 秒杀令牌，可为空
     * @param requestId 客户端单次购买生成的请求号（必填）
     * @return success（含 orderId）、fail 或 pending（含 requestId）响应
     * @throws BusinessException 参数非法、限流、队列繁忙或明确下单失败
     */
    @RequestMapping(value = "/createorder", method = {RequestMethod.POST}, consumes = {CONTENT_TYPE_FORMED})
    @ResponseBody
    public CommonReturnType createOrder(@RequestParam(name = "itemId") Integer itemId,
                                        @RequestParam(name = "amount") Integer amount,
                                        @RequestParam(name = "promoId", required = false) Integer promoId,
                                        @RequestParam(name = "promoToken", required = false) String promoToken,
                                        @RequestParam(name = "requestId") String requestId) throws BusinessException {
        String normalizedRequestId = validateRequestId(requestId);

        // 先过本机限流，防止恶意随机 requestId 打穿 MySQL 预查。
        if (!orderCreateRateLimiter.tryAcquire()) {
            throw new BusinessException(EmBusinessError.RATELIMIT);
        }

        UserModel userModel = requireLoginUser("用户还未登陆，不能下单");

        // 登录后才占用共享许可，且在幂等预查前限流，覆盖访问 MySQL 的重复提交。
        if (globalRateLimitEnabled) {
            orderRateLimiter.acquire();
        }

        // 幂等预查放在令牌和售罄检查之前：即使原单抢走最后一件触发售罄，重试仍可拿回原结果。
        StockLogDO existingLog = stockLogService.getByUserAndRequestId(userModel.getId(), normalizedRequestId);
        if (existingLog != null) {
            verifyRequestParametersMatch(existingLog, promoId, itemId, amount);
            return buildOrderResponse(toTransactionResult(existingLog, normalizedRequestId));
        }

        // 秒杀大闸：校验令牌（可通过 miaosha.second-kill-gate=false 关闭，方便压测）
        if (secondKillGate && promoId != null) {
            String inRedisPromoToken = (String) redisTemplate.opsForValue().get(
                    "promo_token_" + promoId + "_userid_" + userModel.getId() + "_itemid_" + itemId);
            if (inRedisPromoToken == null || !StringUtils.equals(promoToken, inRedisPromoToken)) {
                throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "秒杀令牌校验失败");
            }
        }

        // 售罄快速失败（可通过 miaosha.sold-out-flag=false 关闭，方便压测）
        if (soldOutFlag && redisTemplate.hasKey("promo_item_stock_invalid_" + itemId)) {
            throw new BusinessException(EmBusinessError.STOCK_NOT_ENOUGH);
        }

        OrderTransactionResult transactionResult;
        if (queueDischarge) {
            try {
                Future<OrderTransactionResult> future = executorService.submit(
                        () -> executeOrderWithIdempotency(
                                userModel.getId(), itemId, promoId, amount, normalizedRequestId));
                long timeoutMs = queueWaitTimeoutMs > 0 ? queueWaitTimeoutMs : 500L;
                transactionResult = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                // 线程池队列已满且尚未落库流水，客户端可保留原 requestId 稍后重试。
                throw new BusinessException(EmBusinessError.QUEUE_BUSY);
            } catch (TimeoutException e) {
                // 等待超时只释放 HTTP 线程，绝不调用 future.cancel(true) 中断后台事务或 MQ 投递。
                transactionResult = OrderTransactionResult.pending(normalizedRequestId, null);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "下单任务被中断");
            } catch (ExecutionException e) {
                if (e.getCause() instanceof BusinessException) {
                    throw (BusinessException) e.getCause();
                }
                throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "下单任务执行失败");
            }
        } else {
            transactionResult = executeOrderWithIdempotency(
                    userModel.getId(), itemId, promoId, amount, normalizedRequestId);
        }

        return buildOrderResponse(transactionResult);
    }

    /**
     * 按客户端请求号查询当前登录用户的下单结果，供超时或 pending 后轮询使用。
     *
     * @param requestId 客户端下单请求号
     * @return success（含 orderId）、fail 或 pending 响应
     * @throws BusinessException 未登录、参数非法或原单已确认失败
     */
    @RequestMapping(value = "/result", method = {RequestMethod.GET})
    @ResponseBody
    public CommonReturnType queryOrderResult(@RequestParam(name = "requestId") String requestId) throws BusinessException {
        String normalizedRequestId = validateRequestId(requestId);
        UserModel userModel = requireLoginUser("用户还未登陆，不能查询订单结果");

        StockLogDO stockLog = stockLogService.getByUserAndRequestId(userModel.getId(), normalizedRequestId);
        if (stockLog == null) {
            // 任务可能仍在队列中尚未开始登记流水，返回 pending 让客户端稍后再查。
            return buildOrderResponse(OrderTransactionResult.pending(normalizedRequestId, null));
        }
        return buildOrderResponse(toTransactionResult(stockLog, normalizedRequestId));
    }

    /**
     * 在工作线程（或同步直调）中登记流水并执行事务型下单；并发撞上唯一索引时直接复用原结果。
     */
    OrderTransactionResult executeOrderWithIdempotency(Integer userId, Integer itemId, Integer promoId,
                                                       Integer amount, String requestId) throws BusinessException {
        StockLogService.CreateResult createResult =
                stockLogService.createOrFind(userId, requestId, promoId, itemId, amount);
        StockLogDO stockLog = createResult.getStockLog();
        if (!createResult.isCreated()) {
            // 并发重试撞上 uk_user_request 唯一索引：校验参数后直接按原流水状态返回，不再发半消息。
            verifyRequestParametersMatch(stockLog, promoId, itemId, amount);
            return toTransactionResult(stockLog, requestId);
        }

        return mqProducer.transactionAsyncReduceStock(
                userId, itemId, promoId, amount, stockLog.getStockLogId(), requestId);
    }

    /**
     * 校验请求号非空且不超过数据库列长限制。
     */
    private String validateRequestId(String requestId) throws BusinessException {
        if (StringUtils.isBlank(requestId)) {
            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "请求号不能为空");
        }
        String trimmed = requestId.trim();
        if (trimmed.length() > MAX_REQUEST_ID_LENGTH) {
            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "请求号长度不能超过64个字符");
        }
        return trimmed;
    }

    /**
     * 从请求参数提取登录 token 并从 Redis 读取当前登录用户。
     */
    private UserModel requireLoginUser(String notLoginMessage) throws BusinessException {
        String[] tokens = httpServletRequest.getParameterMap().get("token");
        String token = (tokens != null && tokens.length > 0) ? tokens[0] : httpServletRequest.getParameter("token");
        if (StringUtils.isBlank(token)) {
            throw new BusinessException(EmBusinessError.USER_NOT_LOGIN, notLoginMessage);
        }
        UserModel userModel = (UserModel) redisTemplate.opsForValue().get(token);
        if (userModel == null) {
            throw new BusinessException(EmBusinessError.USER_NOT_LOGIN, notLoginMessage);
        }
        return userModel;
    }

    /**
     * 校验重复请求携带的商品、数量和活动编号是否与原流水一致，防止同一 requestId 被篡改复用。
     */
    private void verifyRequestParametersMatch(StockLogDO existingLog, Integer promoId,
                                              Integer itemId, Integer amount) throws BusinessException {
        int normalizedPromoId = promoId == null ? 0 : promoId;
        int storedPromoId = existingLog.getPromoId() == null ? 0 : existingLog.getPromoId();
        if (!Objects.equals(existingLog.getItemId(), itemId)
                || !Objects.equals(existingLog.getAmount(), amount)
                || storedPromoId != normalizedPromoId) {
            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR,
                    "请求号已关联其他下单参数，请刷新后重新下单");
        }
    }

    /**
     * 将持久化的 stock_log 状态转换为统一的三态结果对象。
     */
    private OrderTransactionResult toTransactionResult(StockLogDO stockLog, String requestId) {
        String effectiveRequestId = stockLog.getRequestId() != null ? stockLog.getRequestId() : requestId;
        Integer status = stockLog.getStatus();
        if (status != null && status == STOCK_LOG_STATUS_COMMITTED) {
            return OrderTransactionResult.success(effectiveRequestId, stockLog.getStockLogId(), stockLog.getOrderId());
        }
        if (status != null && status == STOCK_LOG_STATUS_ROLLED_BACK) {
            return OrderTransactionResult.failed(effectiveRequestId, stockLog.getStockLogId(), stockLog.getFailCode());
        }
        // status=1 或未定义状态一律视为待确认，不猜测已失败。
        return OrderTransactionResult.pending(effectiveRequestId, stockLog.getStockLogId());
    }

    /**
     * 将三态下单结果转换为 HTTP 响应。
     *
     * SUCCESS 携带 requestId、stockLogId 和 orderId；PENDING 携带 requestId 和可选 stockLogId；
     * FAILED 转换为明确的业务失败异常。
     *
     * @param result 事务型下单结果
     * @return 下单或查单接口响应
     * @throws BusinessException 明确失败或结果对象无效
     */
    private CommonReturnType buildOrderResponse(OrderTransactionResult result) throws BusinessException {
        if (result == null || result.getState() == null) {
            throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "下单结果为空");
        }
        switch (result.getState()) {
            case SUCCESS:
                return CommonReturnType.create(result);
            case FAILED:
                if (Objects.equals(result.getFailCode(), EmBusinessError.PROMO_ALREADY_PURCHASED.getErrCode())) {
                    throw new BusinessException(EmBusinessError.PROMO_ALREADY_PURCHASED);
                }
                throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "下单失败");
            case PENDING:
                return CommonReturnType.create(result, "pending");
            default:
                throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "下单结果未知");
        }
    }
}
