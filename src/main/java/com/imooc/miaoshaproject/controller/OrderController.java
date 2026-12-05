package com.imooc.miaoshaproject.controller;

import com.google.common.util.concurrent.RateLimiter;
import com.imooc.miaoshaproject.dataobject.StockLogDO;
import com.imooc.miaoshaproject.error.BusinessException;
import com.imooc.miaoshaproject.error.EmBusinessError;
import com.imooc.miaoshaproject.mq.MqProducer;
import com.imooc.miaoshaproject.response.CommonReturnType;
import com.imooc.miaoshaproject.service.PromoService;
import com.imooc.miaoshaproject.service.impl.StockLogService;
import com.imooc.miaoshaproject.service.model.UserModel;
import com.imooc.miaoshaproject.util.CodeUtil;
import org.apache.commons.lang3.StringUtils;
import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import javax.annotation.PostConstruct;
import javax.imageio.ImageIO;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.awt.image.RenderedImage;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.*;

/** Accepts authenticated order attempts and maps local transaction outcomes to HTTP responses. */
@Controller("order")
@RequestMapping("/order")
@CrossOrigin(origins = {"*"},allowCredentials = "true")
public class OrderController extends BaseController {
    private static final Logger LOGGER = LoggerFactory.getLogger(OrderController.class);

    @Autowired
    private HttpServletRequest httpServletRequest;

    @Autowired
    private RedisTemplate redisTemplate;

    @Autowired
    private MqProducer mqProducer;

    @Autowired
    private StockLogService stockLogs;

    @Autowired
    private PromoService promoService;

    private ExecutorService executorService;

    private RateLimiter orderCreateRateLimiter;

    @Value("${miaosha.sold-out-flag:true}")
    private boolean soldOutFlag;

    @Value("${miaosha.second-kill-gate:true}")
    private boolean secondKillGate;

    @Value("${miaosha.queue-discharge:true}")
    private boolean queueDischarge;

    @Value("${miaosha.verify-code:true}")
    private boolean verifyCodeEnabled;

    @PostConstruct
    public void init(){
        // 有界队列改造，newFixedThreadPool是无界队列
        executorService = new ThreadPoolExecutor(
                20, 20,                             // 核心线程 = 最大线程 = 20
                0L, TimeUnit.MILLISECONDS,           // 空闲线程存活时间（不适用，因为 core=max）
                new LinkedBlockingQueue<>(100),      // 有界队列，容量 100
                new ThreadPoolExecutor.AbortPolicy() // 队列满时抛异常，不静默丢弃
        );

        orderCreateRateLimiter = RateLimiter.create(5);
    }

    @RequestMapping(value = "/generateverifycode", method = {RequestMethod.GET, RequestMethod.POST})
    @ResponseBody
    public void generateverifycode(HttpServletResponse response) throws BusinessException, IOException {
        // 校验用户登录状态
        String token = httpServletRequest.getParameterMap().get("token")[0];
        if (StringUtils.isEmpty(token)) {
            throw new BusinessException(EmBusinessError.USER_NOT_LOGIN, "用户还未登陆，不能生成验证码");
        }
        UserModel userModel = (UserModel) redisTemplate.opsForValue().get(token);
        if (userModel == null) {
            throw new BusinessException(EmBusinessError.USER_NOT_LOGIN, "用户还未登陆，不能生成验证码");
        }

        // 调用工具类生成验证码
        Map<String, Object> map = CodeUtil.generateCodeAndPic();

        // 将验证码存入 Redis，key = verify_code_{userId}，10 分钟有效期
        redisTemplate.opsForValue().set("verify_code_" + userModel.getId(), map.get("code"));
        redisTemplate.expire("verify_code_" + userModel.getId(), 30, TimeUnit.MINUTES);

        // 将验证码图片输出到 response
        ImageIO.write((RenderedImage) map.get("codePic"), "jpeg", response.getOutputStream());
    }

    @RequestMapping(value = "/generatetoken", method = {RequestMethod.POST}, consumes = {CONTENT_TYPE_FORMED})
    @ResponseBody
    public CommonReturnType generatetoken(@RequestParam(name = "itemId") Integer itemId,
                                          @RequestParam(name = "promoId") Integer promoId,
                                          @RequestParam(name = "verifyCode") String verifyCode) throws BusinessException {

        // 获取用户登录 token
        String token = httpServletRequest.getParameterMap().get("token")[0];
        if (StringUtils.isEmpty(token)) {
            throw new BusinessException(EmBusinessError.USER_NOT_LOGIN, "用户还未登陆，不能下单");
        }
        // 从 Redis 获取用户信息
        UserModel userModel = (UserModel) redisTemplate.opsForValue().get(token);
        if (userModel == null) {
            throw new BusinessException(EmBusinessError.USER_NOT_LOGIN, "用户还未登陆，不能下单");
        }

        // 验证码校验（可通过 miaosha.verify-code=false 关闭，方便压测）
        if (verifyCodeEnabled) {
            String redisVerifyCode = (String) redisTemplate.opsForValue().get("verify_code_" + userModel.getId());
            if (StringUtils.isEmpty(redisVerifyCode)) {
                throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "请求非法");
            }
            if (!redisVerifyCode.equalsIgnoreCase(verifyCode)) {
                throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "请求非法，验证码错误");
            }
        }

        // 调用秒杀令牌生成
        String promoToken = promoService.generateSecondKillToken(promoId, itemId, userModel.getId());
        if (promoToken == null) {
            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "生成令牌失败");
        }
        return CommonReturnType.create(promoToken);
    }


    //封装下单请求
    @RequestMapping(value = "/createorder",method = {RequestMethod.POST},consumes={CONTENT_TYPE_FORMED})
    @ResponseBody
    public CommonReturnType createOrder(@RequestParam Integer itemId, @RequestParam Integer amount,
                                        @RequestParam(required = false) Integer promoId,
                                        @RequestParam(required = false) String promoToken,
                                        @RequestParam String requestId) throws BusinessException {
        int userId = requireUser().getId();
        StockLogDO request = new StockLogDO();
        request.setUserId(userId);
        request.setRequestId(normalizeRequestId(requestId));
        request.setItemId(itemId);
        request.setAmount(amount);
        request.setPromoId(Integer.valueOf(0).equals(promoId) ? null : promoId);

        try {
            StockLogDO existing = stockLogs.find(userId, request.getRequestId());
            if (existing != null) {
                return replayResponse(request, existing);
            }
        } catch (RuntimeException e) {
            return unavailable(request, e);
        }
        if (!orderCreateRateLimiter.tryAcquire()) {
            return readResponse(request, new BusinessException(EmBusinessError.RATELIMIT));
        }

        request.setStockLogId(UUID.randomUUID().toString().replace("-", ""));
        try {
            stockLogs.claim(request);
        } catch (DuplicateKeyException e) {
            return readResponse(request, null);
        } catch (RuntimeException e) {
            // The database may have committed the claim even though the response was lost.
            return unavailable(request, e);
        }
        try {
            validateAdmission(userId, itemId, request.getPromoId(), promoToken);
        } catch (BusinessException e) {
            return rejectClaim(request, e);
        } catch (RuntimeException e) {
            return unavailable(request, e);
        }
        return runOrder(request);
    }

    @GetMapping("/result")
    @ResponseBody
    public CommonReturnType result(@RequestParam String requestId) throws BusinessException {
        StockLogDO request = new StockLogDO();
        request.setUserId(requireUser().getId());
        request.setRequestId(normalizeRequestId(requestId));
        return readResponse(request, null);
    }

    private String normalizeRequestId(String id) throws BusinessException {
        try {
            String normalized = UUID.fromString(id).toString();
            if (normalized.equalsIgnoreCase(id)) {
                return normalized;
            }
        } catch (IllegalArgumentException ignored) {
            // UUID.fromString accepts shortened groups. Only accept the full canonical shape.
        }
        throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "requestId 必须是 UUID");
    }

    private UserModel requireUser() throws BusinessException {
        String token = httpServletRequest.getParameter("token");
        UserModel user = StringUtils.isBlank(token) ? null : (UserModel) redisTemplate.opsForValue().get(token);
        if (user == null) {
            throw new BusinessException(EmBusinessError.USER_NOT_LOGIN);
        }
        return user;
    }

    private void validateAdmission(Integer userId, Integer itemId, Integer promoId, String promoToken)
            throws BusinessException {
        if (secondKillGate && promoId != null) {
            String expected = (String) redisTemplate.opsForValue().get(
                    "promo_token_" + promoId + "_userid_" + userId + "_itemid_" + itemId);
            if (expected == null || !StringUtils.equals(promoToken, expected)) {
                throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "秒杀令牌校验失败");
            }
        }
        if (soldOutFlag && redisTemplate.hasKey("promo_item_stock_invalid_" + itemId)) {
            throw new BusinessException(EmBusinessError.STOCK_NOT_ENOUGH);
        }
    }

    private CommonReturnType runOrder(StockLogDO request) throws BusinessException {
        Runnable task = () -> mqProducer.transactionAsyncReduceStock(request.getUserId(), request.getItemId(),
                request.getPromoId(), request.getAmount(), request.getStockLogId());
        try {
            if (queueDischarge) {
                executorService.submit(task).get();
            } else {
                task.run();
            }
        } catch (RejectedExecutionException e) {
            if (queueDischarge) {
                return rejectClaim(request, new BusinessException(EmBusinessError.RATELIMIT));
            }
            return readResponse(request, null);
        } catch (InterruptedException e) {
            // A submitted task can still commit. Look it up without cancelling it or dropping the interrupt.
            try {
                return readResponse(request, null);
            } finally {
                Thread.currentThread().interrupt();
            }
        } catch (ExecutionException | RuntimeException e) {
            LOGGER.warn("Order task did not return normally, stockLogId={}", request.getStockLogId(), e);
        }
        return readResponse(request, null);
    }

    private CommonReturnType rejectClaim(StockLogDO request, BusinessException reason) throws BusinessException {
        if (mqProducer.closePendingOrder(request.getStockLogId()) == LocalTransactionState.ROLLBACK_MESSAGE) {
            return failed(resultData(request, request), reason.getErrCode(), reason.getErrMsg());
        }
        return readResponse(request, null);
    }

    private CommonReturnType readResponse(StockLogDO request, BusinessException ifNotFound) throws BusinessException {
        StockLogDO existing;
        try {
            existing = stockLogs.find(request.getUserId(), request.getRequestId());
        } catch (RuntimeException e) {
            return unavailable(request, e);
        }
        if (existing == null && ifNotFound != null) {
            throw ifNotFound;
        }
        return replayResponse(request, existing);
    }

    private CommonReturnType replayResponse(StockLogDO request, StockLogDO existing) throws BusinessException {
        Map<String, Object> data = resultData(request, existing);
        if (existing == null) {
            data.put("found", false);
            return CommonReturnType.create(data, "pending");
        }
        if (request.getItemId() != null && (!Objects.equals(request.getItemId(), existing.getItemId())
                || !Objects.equals(request.getAmount(), existing.getAmount())
                || !Objects.equals(request.getPromoId(), existing.getPromoId()))) {
            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "requestId 已用于不同的购买参数");
        }
        LocalTransactionState state = MqProducer.stateOf(existing);
        if (state == LocalTransactionState.COMMIT_MESSAGE && existing.getOrderId() != null) {
            data.put("orderId", existing.getOrderId());
            return CommonReturnType.create(data);
        }
        if (state == LocalTransactionState.ROLLBACK_MESSAGE) {
            return failed(data, EmBusinessError.UNKNOWN_ERROR.getErrCode(), "下单失败");
        }
        return CommonReturnType.create(data, "pending");
    }

    private CommonReturnType unavailable(StockLogDO request, Exception e) {
        LOGGER.warn("Request result uncertain, requestId={}, candidateStockLogId={}",
                request.getRequestId(), request.getStockLogId(), e);
        return CommonReturnType.create(resultData(request, null), "pending");
    }

    private Map<String, Object> resultData(StockLogDO request, StockLogDO existing) {
        Map<String, Object> data = new HashMap<>();
        data.put("requestId", request.getRequestId());
        if (existing != null) {
            data.put("stockLogId", existing.getStockLogId());
        }
        return data;
    }

    private CommonReturnType failed(Map<String, Object> data, int code, String message) {
        data.put("errCode", code);
        data.put("errMsg", message);
        return CommonReturnType.create(data, "fail");
    }
}
