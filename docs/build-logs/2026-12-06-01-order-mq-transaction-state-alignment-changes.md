# 对齐下单事务回滚与 RocketMQ 本地事务状态 — 完整改动

> 比较基线为 `master` 分支的 `614f1c1b84d3338fc59995e71c4f2d8a02c0ad66`。
> 执行开始前已存在的 `AGENTS.md`、`CLAUDE.md`、`docs/README.md`、历史 Build Log、`docs/narrative/` 和 `docs/reference/` 已排除。
> 本文只列出本次 Plan 执行产生的生产代码、测试代码、Mapper XML 和 Plan 状态变更。

### `src/main/java/com/imooc/miaoshaproject/controller/OrderController.java`（修改）

- **实际改动：** 把线程池泄洪和同步直调都改为接收 OrderTransactionResult，并把 PENDING 转成带 stockLogId 的 pending 响应。
- **验证情况：** 已纳入 JDK 8 编译流程。

```diff
diff --git a/src/main/java/com/imooc/miaoshaproject/controller/OrderController.java b/src/main/java/com/imooc/miaoshaproject/controller/OrderController.java
index 5aa7dc3..00ebbf1 100644
--- a/src/main/java/com/imooc/miaoshaproject/controller/OrderController.java
+++ b/src/main/java/com/imooc/miaoshaproject/controller/OrderController.java
@@ -9,6 +9,7 @@ import com.imooc.miaoshaproject.service.ItemService;
 import com.imooc.miaoshaproject.service.OrderService;
 import com.imooc.miaoshaproject.service.PromoService;
 import com.imooc.miaoshaproject.service.model.OrderModel;
+import com.imooc.miaoshaproject.service.model.OrderTransactionResult;
 import com.imooc.miaoshaproject.service.model.UserModel;
 import com.imooc.miaoshaproject.util.CodeUtil;
 import org.apache.commons.lang3.StringUtils;
@@ -28,7 +29,9 @@ import java.util.Map;
 import java.util.concurrent.*;
 
 /**
- * Created by hzllb on 2018/11/18.
+ * 提供秒杀令牌和下单入口。
+ *
+ * 下单入口负责限流、校验和线程池泄洪，事务型 MQ 的结果由本类转换成成功、明确失败或待确认响应。
  */
 @Controller("order")
 @RequestMapping("/order")
@@ -145,7 +148,16 @@ public class OrderController extends BaseController {
     }
 
 
-    //封装下单请求
+    /**
+     * 接收下单请求并返回事务型 MQ 的最终可确认结果。
+     *
+     * @param itemId 商品编号
+     * @param amount 购买数量
+     * @param promoId 活动编号，可为空
+     * @param promoToken 秒杀令牌，可为空
+     * @return success、fail 或 pending 响应
+     * @throws BusinessException 参数校验、限流或明确失败异常
+     */
     @RequestMapping(value = "/createorder",method = {RequestMethod.POST},consumes={CONTENT_TYPE_FORMED})
     @ResponseBody
     public CommonReturnType createOrder(@RequestParam(name="itemId")Integer itemId,
@@ -195,49 +207,75 @@ public class OrderController extends BaseController {
             throw new BusinessException(EmBusinessError.STOCK_NOT_ENOUGH);
         }
 
-        //// 加入库存流水 init 状态
+        //// 直接调用示例。事务型 MQ 返回 OrderTransactionResult，不能再压缩成 boolean。
         //String stockLogId = itemService.initStockLog(itemId, amount);
-        //
-        //// 再去完成对应的下单事务型消息机制
-        //if (!mqProducer.transactionAsyncReduceStock(userModel.getId(), itemId, promoId, amount, stockLogId)) {
-        //    throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "下单失败");
-        //}
+        //OrderTransactionResult transactionResult = mqProducer.transactionAsyncReduceStock(
+        //        userModel.getId(), itemId, promoId, amount, stockLogId);
+        //return buildOrderResponse(transactionResult);
 
 
+        OrderTransactionResult transactionResult;
         // 队列泄洪（可通过 miaosha.queue-discharge=false 关闭，变为同步直调，方便压测对比）
         if (queueDischarge) {
-            // 同步调用线程池的 submit 方法
-            // 拥塞窗口为 20 的等待队列，用来队列化泄洪
+            // 同步等待线程池结果，保证 HTTP 请求仍能拿到事务型 MQ 的三态结果。
             try {
-                Future<Object> future = executorService.submit(new Callable<Object>() {
+                Future<OrderTransactionResult> future = executorService.submit(new Callable<OrderTransactionResult>() {
                     @Override
-                    public Object call() throws Exception {
-                        // 加入库存流水 init 状态
+                    public OrderTransactionResult call() {
+                        // 先创建 status=1 的库存流水，再执行订单本地事务。
                         String stockLogId = itemService.initStockLog(itemId, amount);
-                        // 再去完成对应的下单事务型消息机制
-                        if (!mqProducer.transactionAsyncReduceStock(userModel.getId(), itemId, promoId, amount, stockLogId)) {
-                            throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "下单失败");
-                        }
-                        return null;
+                        return mqProducer.transactionAsyncReduceStock(
+                                userModel.getId(), itemId, promoId, amount, stockLogId);
                     }
                 });
-                future.get();     // 同步阻塞等待结果
+                transactionResult = future.get();
             } catch (RejectedExecutionException e) {
-                // 线程池队列满了，拒绝新任务
+                // 线程池队列满了，当前请求没有进入下单事务，返回限流错误。
                 throw new BusinessException(EmBusinessError.RATELIMIT);
             } catch (InterruptedException e) {
-                throw new BusinessException(EmBusinessError.UNKNOWN_ERROR);
+                // 恢复中断标记，避免调用方丢失线程的中断信号。
+                Thread.currentThread().interrupt();
+                throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "下单任务被中断");
             } catch (ExecutionException e) {
-                throw new BusinessException(EmBusinessError.UNKNOWN_ERROR);
+                // Future 内部异常无法映射成已确认的回滚时，按未知错误处理。
+                if (e.getCause() instanceof BusinessException) {
+                    throw (BusinessException) e.getCause();
+                }
+                throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "下单任务执行失败");
             }
         } else {
-            // 同步直调模式（不经过线程池），方便压测对比延迟和吞吐
+            // 同步直调模式（不经过线程池），方便压测对比延迟和吞吐。
             String stockLogId = itemService.initStockLog(itemId, amount);
-            if (!mqProducer.transactionAsyncReduceStock(userModel.getId(), itemId, promoId, amount, stockLogId)) {
-                throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "下单失败");
-            }
+            transactionResult = mqProducer.transactionAsyncReduceStock(
+                    userModel.getId(), itemId, promoId, amount, stockLogId);
         }
 
-        return CommonReturnType.create(null);
+        return buildOrderResponse(transactionResult);
+    }
+
+    /**
+     * 将 Producer 的三态结果转换成 HTTP 响应。
+     *
+     * PENDING 只能说明当前结果尚未确认，因此保留 stockLogId 给调用方做关联；
+     * FAILED 才转换为现有的明确下单失败异常。
+     *
+     * @param result 事务型下单结果
+     * @return 下单接口响应
+     * @throws BusinessException 明确失败或结果对象无效
+     */
+    private CommonReturnType buildOrderResponse(OrderTransactionResult result) throws BusinessException {
+        if (result == null || result.getState() == null) {
+            throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "下单结果为空");
+        }
+        switch (result.getState()) {
+            case SUCCESS:
+                return CommonReturnType.create(null);
+            case FAILED:
+                throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "下单失败");
+            case PENDING:
+                return CommonReturnType.create(result, "pending");
+            default:
+                throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "下单结果未知");
+        }
     }
 }
```

### `src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java`（修改）

- **实际改动：** 移除匿名本地事务监听器和按 BusinessException 写 status=3 的逻辑，注册 LocalTransactionListener，并将事务发送结果改为三态。
- **验证情况：** 已纳入 JDK 8 编译流程。

```diff
diff --git a/src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java b/src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java
index fc73d6d..29f8e0e 100644
--- a/src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java
+++ b/src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java
@@ -1,16 +1,14 @@
 package com.imooc.miaoshaproject.mq;
 
 import com.alibaba.fastjson.JSON;
-import com.imooc.miaoshaproject.dao.StockLogDOMapper;
-import com.imooc.miaoshaproject.dataobject.StockLogDO;
-import com.imooc.miaoshaproject.error.BusinessException;
-import com.imooc.miaoshaproject.service.OrderService;
-import com.imooc.miaoshaproject.service.model.OrderModel;
+import com.imooc.miaoshaproject.service.model.OrderTransactionResult;
 import org.apache.rocketmq.client.exception.MQBrokerException;
 import org.apache.rocketmq.client.exception.MQClientException;
-import org.apache.rocketmq.client.producer.*;
+import org.apache.rocketmq.client.producer.DefaultMQProducer;
+import org.apache.rocketmq.client.producer.LocalTransactionState;
+import org.apache.rocketmq.client.producer.TransactionMQProducer;
+import org.apache.rocketmq.client.producer.TransactionSendResult;
 import org.apache.rocketmq.common.message.Message;
-import org.apache.rocketmq.common.message.MessageExt;
 import org.apache.rocketmq.remoting.exception.RemotingException;
 import org.slf4j.Logger;
 import org.slf4j.LoggerFactory;
@@ -24,7 +22,10 @@ import java.util.HashMap;
 import java.util.Map;
 
 /**
- * Created by hzllb on 2019/2/23.
+ * 管理普通消息和事务消息 Producer。
+ *
+ * 事务消息的本地事务执行与 Broker 回查由 LocalTransactionListener 负责，
+ * 本类只负责 Producer 生命周期、消息构造和 MQ 结果到业务三态结果的转换。
  */
 @Component
 public class MqProducer {
@@ -41,129 +42,103 @@ public class MqProducer {
     @Value("${mq.topicname}")
     private String topicName;
 
-
-    @Autowired
-    private OrderService orderService;
-
     @Autowired
-    private StockLogDOMapper stockLogDOMapper;
+    private LocalTransactionListener localTransactionListener;
 
+    /**
+     * 初始化普通 Producer 和事务 Producer，并注册本地事务监听器。
+     *
+     * @throws MQClientException Producer 启动失败
+     */
     @PostConstruct
     public void init() throws MQClientException {
-        //做mq producer的初始化
         producer = new DefaultMQProducer("producer_group");
         producer.setNamesrvAddr(nameAddr);
         producer.start();
 
         transactionMQProducer = new TransactionMQProducer("transaction_producer_group");
         transactionMQProducer.setNamesrvAddr(nameAddr);
+        // 监听器在事务 Producer 启动前注册，保证半消息发送后能执行本地事务和回查。
+        transactionMQProducer.setTransactionListener(localTransactionListener);
         transactionMQProducer.start();
-
-        transactionMQProducer.setTransactionListener(new TransactionListener() {
-            @Override
-            public LocalTransactionState executeLocalTransaction(Message msg, Object arg) {
-                //真正要做的事  创建订单
-                Integer itemId = (Integer) ((Map)arg).get("itemId");
-                Integer promoId = (Integer) ((Map)arg).get("promoId");
-                Integer userId = (Integer) ((Map)arg).get("userId");
-                Integer amount = (Integer) ((Map)arg).get("amount");
-                String stockLogId = (String) ((Map)arg).get("stockLogId");
-                try {
-                    OrderModel order = orderService.createOrder(userId,itemId,promoId,amount,stockLogId);
-                    LOGGER.info("Order committed, userId={}, orderId={}, stockLogId={}",
-                            userId, order.getId(), stockLogId);
-                } catch (BusinessException e) {
-                    e.printStackTrace();
-                    //设置对应的stockLog为回滚状态
-                    // 创建订单失败 → 回滚，设置 stockLog 状态为 3
-                    StockLogDO stockLogDO = stockLogDOMapper.selectByPrimaryKey(stockLogId);
-                    stockLogDO.setStatus(3);
-                    stockLogDOMapper.updateByPrimaryKeySelective(stockLogDO);
-                    return LocalTransactionState.ROLLBACK_MESSAGE;
-                }
-                return LocalTransactionState.COMMIT_MESSAGE;
-            }
-
-            @Override
-            public LocalTransactionState checkLocalTransaction(MessageExt msg) {
-                // 根据是否扣减库存成功，来判断要返回 COMMIT、ROLLBACK 还是 UNKNOWN
-                String jsonString = new String(msg.getBody());
-                Map<String, Object> map = JSON.parseObject(jsonString, Map.class);
-                String stockLogId = (String) map.get("stockLogId");
-                StockLogDO stockLogDO = stockLogDOMapper.selectByPrimaryKey(stockLogId);
-                if (stockLogDO == null) {
-                    return LocalTransactionState.UNKNOW;
-                }
-                if (stockLogDO.getStatus().intValue() == 2) {
-                    return LocalTransactionState.COMMIT_MESSAGE;   // 成功了，投递消息
-                } else if (stockLogDO.getStatus().intValue() == 1) {
-                    return LocalTransactionState.UNKNOW;           // 还在处理中，继续回查
-                }
-                return LocalTransactionState.ROLLBACK_MESSAGE;     // 失败了，回滚
-            }
-        });
     }
 
-    //事务型同步库存扣减消息
-    //事务型消息（transactionAsyncReduceStock）：发一条半消息，
-    //然后执行本地事务（创建订单），根据结果决定 commit 还是 rollback
-    public boolean transactionAsyncReduceStock(Integer userId,Integer itemId,Integer promoId,Integer amount,String stockLogId){
-        // 消息体（发给消费者扣库存的）
-        Map<String,Object> bodyMap = new HashMap<>();
-        bodyMap.put("itemId",itemId);
-        bodyMap.put("amount",amount);
-        bodyMap.put("stockLogId",stockLogId);
-
-        // 参数（传给 executeLocalTransaction 用的）
-        Map<String,Object> argsMap = new HashMap<>();
-        argsMap.put("itemId",itemId);
-        argsMap.put("amount",amount);
-        argsMap.put("userId",userId);
-        argsMap.put("promoId",promoId);
-        argsMap.put("stockLogId",stockLogId);
-
-        Message message = new Message(topicName,"increase",
+    /**
+     * 发送库存同步事务消息，并保留成功、明确失败和待确认三种业务结果。
+     *
+     * @param userId 用户编号
+     * @param itemId 商品编号
+     * @param promoId 活动编号
+     * @param amount 购买数量
+     * @param stockLogId 库存流水编号
+     * @return 事务型下单结果
+     */
+    public OrderTransactionResult transactionAsyncReduceStock(Integer userId, Integer itemId, Integer promoId,
+                                                               Integer amount, String stockLogId) {
+        Map<String, Object> bodyMap = new HashMap<>();
+        bodyMap.put("itemId", itemId);
+        bodyMap.put("amount", amount);
+        bodyMap.put("stockLogId", stockLogId);
+
+        Map<String, Object> argsMap = new HashMap<>();
+        argsMap.put("itemId", itemId);
+        argsMap.put("amount", amount);
+        argsMap.put("userId", userId);
+        argsMap.put("promoId", promoId);
+        argsMap.put("stockLogId", stockLogId);
+
+        Message message = new Message(topicName, "increase",
                 JSON.toJSON(bodyMap).toString().getBytes(Charset.forName("UTF-8")));
-        TransactionSendResult sendResult = null;
+        TransactionSendResult sendResult;
         try {
-
-            sendResult = transactionMQProducer.sendMessageInTransaction(message,argsMap);
+            sendResult = transactionMQProducer.sendMessageInTransaction(message, argsMap);
         } catch (MQClientException e) {
-            e.printStackTrace();
-            return false;
-        }
-        if(sendResult.getLocalTransactionState() == LocalTransactionState.ROLLBACK_MESSAGE){
-            return false;
-        }else if(sendResult.getLocalTransactionState() == LocalTransactionState.COMMIT_MESSAGE){
-            return true;
-        }else{
-            return false;
+            // 发送异常无法证明订单事务已经回滚，保留待确认结果并交给后续回查或人工处理。
+            LOGGER.warn("事务消息发送结果未知，stockLogId={}", stockLogId, e);
+            return OrderTransactionResult.pending(stockLogId);
         }
 
+        if (sendResult == null || sendResult.getLocalTransactionState() == null) {
+            return OrderTransactionResult.pending(stockLogId);
+        }
+        LocalTransactionState state = sendResult.getLocalTransactionState();
+        if (state == LocalTransactionState.COMMIT_MESSAGE) {
+            return OrderTransactionResult.success(stockLogId);
+        }
+        if (state == LocalTransactionState.ROLLBACK_MESSAGE) {
+            return OrderTransactionResult.failed(stockLogId);
+        }
+        return OrderTransactionResult.pending(stockLogId);
     }
 
-    //同步库存扣减消息
-    //普通异步消息（asyncReduceStock）：发一条消息让消费者去扣数据库库存
-    public boolean asyncReduceStock(Integer itemId,Integer amount)  {
-        Map<String,Object> bodyMap = new HashMap<>();
-        bodyMap.put("itemId",itemId);
-        bodyMap.put("amount",amount);
-
-        Message message = new Message(topicName,"increase",
+    /**
+     * 发送普通异步库存扣减消息。
+     *
+     * @param itemId 商品编号
+     * @param amount 扣减数量
+     * @return 是否成功提交给 MQ 客户端
+     */
+    public boolean asyncReduceStock(Integer itemId, Integer amount) {
+        Map<String, Object> bodyMap = new HashMap<>();
+        bodyMap.put("itemId", itemId);
+        bodyMap.put("amount", amount);
+
+        Message message = new Message(topicName, "increase",
                 JSON.toJSON(bodyMap).toString().getBytes(Charset.forName("UTF-8")));
         try {
             producer.send(message);
         } catch (MQClientException e) {
-            e.printStackTrace();
+            LOGGER.warn("普通异步库存消息发送失败，itemId={}, amount={}", itemId, amount, e);
             return false;
         } catch (RemotingException e) {
-            e.printStackTrace();
+            LOGGER.warn("普通异步库存消息远程发送失败，itemId={}, amount={}", itemId, amount, e);
             return false;
         } catch (MQBrokerException e) {
-            e.printStackTrace();
+            LOGGER.warn("普通异步库存消息被 Broker 拒绝，itemId={}, amount={}", itemId, amount, e);
             return false;
         } catch (InterruptedException e) {
-            e.printStackTrace();
+            Thread.currentThread().interrupt();
+            LOGGER.warn("普通异步库存消息发送被中断，itemId={}, amount={}", itemId, amount, e);
             return false;
         }
         return true;
```

### `src/main/java/com/imooc/miaoshaproject/mq/LocalTransactionListener.java`（新增）

- **实际改动：** 统一 executeLocalTransaction 和 checkLocalTransaction 的流水状态映射，异常后只读取持久化状态。
- **验证情况：** 已纳入 JDK 8 编译流程。

```diff
--- /dev/null
+++ b/src/main/java/com/imooc/miaoshaproject/mq/LocalTransactionListener.java
@@ -0,0 +1,164 @@
+package com.imooc.miaoshaproject.mq;
+
+import com.alibaba.fastjson.JSON;
+import com.imooc.miaoshaproject.dataobject.StockLogDO;
+import com.imooc.miaoshaproject.service.OrderService;
+import com.imooc.miaoshaproject.service.StockLogService;
+import com.imooc.miaoshaproject.service.model.OrderModel;
+import org.apache.rocketmq.common.message.Message;
+import org.apache.rocketmq.common.message.MessageExt;
+import org.apache.rocketmq.client.producer.LocalTransactionState;
+import org.apache.rocketmq.client.producer.TransactionListener;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.beans.factory.annotation.Autowired;
+import org.springframework.stereotype.Component;
+
+import java.nio.charset.Charset;
+import java.util.Collections;
+import java.util.Map;
+
+/**
+ * RocketMQ 事务消息的本地事务执行器和回查器。
+ *
+ * 本地事务由 OrderService 创建订单，最终 MQ 状态由 stock_log 的持久化状态决定。
+ * 这样首次执行和 Broker 后续回查都使用同一套状态映射，不再按异常类型直接改写流水。
+ */
+@Component
+public class LocalTransactionListener implements TransactionListener {
+
+    private static final Logger LOGGER = LoggerFactory.getLogger(LocalTransactionListener.class);
+
+    private static final int STATUS_PENDING = 1;
+    private static final int STATUS_COMMITTED = 2;
+    private static final int STATUS_ROLLED_BACK = 3;
+
+    private final OrderService orderService;
+    private final StockLogService stockLogService;
+
+    @Autowired
+    public LocalTransactionListener(OrderService orderService, StockLogService stockLogService) {
+        this.orderService = orderService;
+        this.stockLogService = stockLogService;
+    }
+
+    /**
+     * 半消息发送成功后执行订单本地事务，并依据落库状态返回 MQ 事务状态。
+     *
+     * 异常只说明本地调用没有正常返回，不能单独证明数据库最终状态。事务回调完成后，
+     * 通过 stock_log 读取 status=2、status=3 或待确认状态，再交给 RocketMQ 决定后续动作。
+     *
+     * @param msg 半消息
+     * @param arg 传递给订单服务的下单参数
+     * @return COMMIT、ROLLBACK 或 UNKNOWN
+     */
+    @Override
+    public LocalTransactionState executeLocalTransaction(Message msg, Object arg) {
+        String stockLogId = readStockLogId(arg);
+        OrderModel order = null;
+        try {
+            Map<?, ?> arguments = arg instanceof Map ? (Map<?, ?>) arg : Collections.emptyMap();
+            Integer itemId = toInteger(arguments.get("itemId"));
+            Integer promoId = toInteger(arguments.get("promoId"));
+            Integer userId = toInteger(arguments.get("userId"));
+            Integer amount = toInteger(arguments.get("amount"));
+            order = orderService.createOrder(userId, itemId, promoId, amount, stockLogId);
+        } catch (Exception e) {
+            LOGGER.warn("本地下单事务抛出异常，等待流水状态确认，stockLogId={}", stockLogId, e);
+        }
+
+        LocalTransactionState state = resolveLocalTransactionState(stockLogId);
+        if (state == LocalTransactionState.COMMIT_MESSAGE && order != null) {
+            // 只有持久化状态也确认提交后，才记录已提交日志，避免日志异常影响事务判断。
+            LOGGER.info("Order committed, userId={}, orderId={}, stockLogId={}",
+                    order.getUserId(), order.getId(), stockLogId);
+        }
+        return state;
+    }
+
+    /**
+     * Broker 回查本地事务时读取同一条库存流水，并复用统一状态解析逻辑。
+     *
+     * @param msg Broker 发来的回查消息
+     * @return COMMIT、ROLLBACK 或 UNKNOWN
+     */
+    @Override
+    public LocalTransactionState checkLocalTransaction(MessageExt msg) {
+        if (msg == null || msg.getBody() == null) {
+            return LocalTransactionState.UNKNOW;
+        }
+        try {
+            String jsonString = new String(msg.getBody(), Charset.forName("UTF-8"));
+            Map<String, Object> map = JSON.parseObject(jsonString, Map.class);
+            return resolveLocalTransactionState(readStockLogId(map));
+        } catch (RuntimeException e) {
+            LOGGER.warn("解析本地事务回查消息失败，继续返回 UNKNOWN", e);
+            return LocalTransactionState.UNKNOW;
+        }
+    }
+
+    /**
+     * 将持久化流水状态转换为 RocketMQ 事务状态。
+     *
+     * status=1、空记录、空状态和未定义状态都只能返回 UNKNOWN，不能把缺少证据的状态猜成回滚。
+     *
+     * @param stockLogId 库存流水编号
+     * @return 与持久化事实对应的 MQ 状态
+     */
+    LocalTransactionState resolveLocalTransactionState(String stockLogId) {
+        if (stockLogId == null || stockLogId.trim().isEmpty()) {
+            return LocalTransactionState.UNKNOW;
+        }
+        try {
+            StockLogDO stockLog = stockLogService.getById(stockLogId);
+            if (stockLog == null || stockLog.getStatus() == null) {
+                return LocalTransactionState.UNKNOW;
+            }
+            if (stockLog.getStatus() == STATUS_COMMITTED) {
+                return LocalTransactionState.COMMIT_MESSAGE;
+            }
+            if (stockLog.getStatus() == STATUS_ROLLED_BACK) {
+                return LocalTransactionState.ROLLBACK_MESSAGE;
+            }
+            if (stockLog.getStatus() == STATUS_PENDING) {
+                return LocalTransactionState.UNKNOW;
+            }
+            return LocalTransactionState.UNKNOW;
+        } catch (RuntimeException e) {
+            // 回查读取失败时保留 UNKNOWN，让 Broker 后续继续回查，而不是猜测最终结果。
+            LOGGER.warn("读取本地事务流水失败，继续返回 UNKNOWN，stockLogId={}", stockLogId, e);
+            return LocalTransactionState.UNKNOW;
+        }
+    }
+
+    /**
+     * 从本地事务参数中读取库存流水编号，参数格式不正确时返回 null。
+     */
+    private String readStockLogId(Object arguments) {
+        if (!(arguments instanceof Map)) {
+            return null;
+        }
+        return readStockLogId((Map<?, ?>) arguments);
+    }
+
+    /**
+     * 从 Map 参数读取库存流水编号。
+     */
+    private String readStockLogId(Map<?, ?> arguments) {
+        Object value = arguments.get("stockLogId");
+        return value == null ? null : String.valueOf(value);
+    }
+
+    /**
+     * 将 RocketMQ 参数中的数值转换为订单服务需要的 Integer。
+     */
+    private Integer toInteger(Object value) {
+        if (value == null) {
+            return null;
+        }
+        if (value instanceof Number) {
+            return ((Number) value).intValue();
+        }
+        return Integer.valueOf(String.valueOf(value));
+    }
+}
```

### `src/main/java/com/imooc/miaoshaproject/response/CommonReturnType.java`（修改）

- **实际改动：** 补充 success、fail、pending 的响应契约和方法说明。
- **验证情况：** 已纳入 JDK 8 编译流程。

```diff
diff --git a/src/main/java/com/imooc/miaoshaproject/response/CommonReturnType.java b/src/main/java/com/imooc/miaoshaproject/response/CommonReturnType.java
index 77ef341..62a2b9e 100644
--- a/src/main/java/com/imooc/miaoshaproject/response/CommonReturnType.java
+++ b/src/main/java/com/imooc/miaoshaproject/response/CommonReturnType.java
@@ -1,21 +1,35 @@
 package com.imooc.miaoshaproject.response;
 
 /**
- * Created by hzllb on 2018/11/13.
+ * 统一封装 HTTP 接口的处理状态和业务数据。
+ *
+ * status=success 表示成功，status=fail 表示明确失败，status=pending 表示事务结果待确认。
  */
 public class CommonReturnType {
-    //表明对应请求的返回处理结果 "success" 或 "fail"
+    // 表明请求处理结果，可取 success、fail 或 pending。pending 表示事务结果暂时待确认。
     private String status;
 
-    //若status=success,则data内返回前端需要的json数据
-    //若status=fail，则data内使用通用的错误码格式
+    // status=success 时 data 返回业务数据，status=fail 时 data 返回错误信息，
+    // status=pending 时 data 返回待确认事务的关联信息。
     private Object data;
 
-    //定义一个通用的创建方法
+    /**
+     * 创建 success 响应。
+     *
+     * @param result 成功响应数据
+     * @return success 状态响应
+     */
     public static CommonReturnType create(Object result){
         return CommonReturnType.create(result,"success");
     }
 
+    /**
+     * 创建指定状态的响应，pending 用于保留待确认事务的关联数据。
+     *
+     * @param result 响应数据
+     * @param status success、fail 或 pending
+     * @return 通用响应对象
+     */
     public static CommonReturnType create(Object result,String status){
         CommonReturnType type = new CommonReturnType();
         type.setStatus(status);
@@ -23,18 +37,30 @@ public class CommonReturnType {
         return type;
     }
 
+    /**
+     * @return 当前响应状态
+     */
     public String getStatus() {
         return status;
     }
 
+    /**
+     * @param status 响应状态
+     */
     public void setStatus(String status) {
         this.status = status;
     }
 
+    /**
+     * @return 响应业务数据或错误数据
+     */
     public Object getData() {
         return data;
     }
 
+    /**
+     * @param data 响应业务数据或错误数据
+     */
     public void setData(Object data) {
         this.data = data;
     }
```

### `src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java`（修改）

- **实际改动：** 在 createOrder 事务入口注册回滚状态回调，调用独立状态服务写 status=3，保留 Redis 回补。
- **验证情况：** 已纳入 JDK 8 编译流程。

```diff
diff --git a/src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java b/src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java
index fedf348..f303950 100644
--- a/src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java
+++ b/src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java
@@ -12,6 +12,7 @@ import com.imooc.miaoshaproject.error.BusinessException;
 import com.imooc.miaoshaproject.error.EmBusinessError;
 import com.imooc.miaoshaproject.service.ItemService;
 import com.imooc.miaoshaproject.service.OrderService;
+import com.imooc.miaoshaproject.service.StockLogService;
 import com.imooc.miaoshaproject.service.UserService;
 import com.imooc.miaoshaproject.service.model.ItemModel;
 import com.imooc.miaoshaproject.service.model.OrderModel;
@@ -33,7 +34,10 @@ import java.time.LocalDateTime;
 import java.time.format.DateTimeFormatter;
 
 /**
- * Created by hzllb on 2018/11/18.
+ * 创建订单并协调 Redis 预扣、MySQL 本地事务和库存流水状态。
+ *
+ * 原始事务负责订单、销量和成功流水状态。事务完成回调负责在明确回滚后启动 Redis
+ * 回补，并通过独立的 StockLogService 事务提交 status=3。
  */
 @Slf4j
 @Service
@@ -57,6 +61,9 @@ public class OrderServiceImpl implements OrderService {
     @Autowired
     private StockLogDOMapper stockLogDOMapper;
 
+    @Autowired
+    private StockLogService stockLogService;
+
     @Autowired
     private ItemStockDOMapper itemStockDOMapper;
 
@@ -64,9 +71,41 @@ public class OrderServiceImpl implements OrderService {
     private boolean mqAsyncSync;
 
 
+    /**
+     * 创建订单并在原始数据库事务中写入订单、销量和 status=2。
+     *
+     * Redis 预扣成功后注册回补回调。明确回滚时，流水状态由 afterCompletion 调用独立事务服务写为 3。
+     *
+     * @param userId 用户编号
+     * @param itemId 商品编号
+     * @param promoId 活动编号，可为空
+     * @param amount 购买数量
+     * @param stockLogId 发送半消息前创建的库存流水编号
+     * @return 创建成功的订单模型
+     * @throws BusinessException 参数校验、库存不足或订单写入业务异常
+     */
     @Override
     @Transactional(rollbackFor = Exception.class)
     public OrderModel createOrder(Integer userId, Integer itemId, Integer promoId, Integer amount, String stockLogId) throws BusinessException {
+        // stock_log 在发送半消息前已经创建为 status=1。先注册状态回调，保证校验失败和运行时异常也能记录明确回滚。
+        if (stockLogId != null) {
+            TransactionSynchronizationManager.registerSynchronization(
+                    new TransactionSynchronizationAdapter() {
+                        @Override
+                        public void afterCompletion(int status) {
+                            if (status == TransactionSynchronization.STATUS_ROLLED_BACK) {
+                                try {
+                                    // 原始订单事务已经结束，status=3 必须通过独立事务提交。
+                                    stockLogService.markRollbackIfPending(stockLogId);
+                                } catch (Exception e) {
+                                    // 写入失败时保留 status=1，让 Broker 继续回查，不猜测最终结果。
+                                    log.error("库存流水回滚状态写入失败，stockLogId={}", stockLogId, e);
+                                }
+                            }
+                        }
+                    });
+        }
+
         //1.校验下单状态,下单的商品是否存在，用户是否合法，购买数量是否正确
         //    ItemModel itemModel = itemService.getItemById(itemId);
             ItemModel itemModel = itemService.getItemByIdInCache(itemId);
@@ -189,6 +228,11 @@ public class OrderServiceImpl implements OrderService {
     }
 
 
+    /**
+     * 生成订单号并更新订单序列。
+     *
+     * @return 订单号
+     */
     @Transactional(propagation = Propagation.REQUIRES_NEW)
     private String generateOrderNo(){
         //订单号有16位
@@ -217,6 +261,12 @@ public class OrderServiceImpl implements OrderService {
 
         return stringBuilder.toString();
     }
+    /**
+     * 将服务层订单模型转换为数据库订单对象。
+     *
+     * @param orderModel 服务层订单模型
+     * @return 数据库订单对象，输入为空时返回 null
+     */
     private OrderDO convertFromOrderModel(OrderModel orderModel){
         if(orderModel == null){
             return null;
```

### `src/main/java/com/imooc/miaoshaproject/service/StockLogService.java`（新增）

- **实际改动：** 定义流水读取和明确回滚标记接口。
- **验证情况：** 已纳入 JDK 8 编译流程。

```diff
--- /dev/null
+++ b/src/main/java/com/imooc/miaoshaproject/service/StockLogService.java
@@ -0,0 +1,28 @@
+package com.imooc.miaoshaproject.service;
+
+import com.imooc.miaoshaproject.dataobject.StockLogDO;
+
+/**
+ * 负责读取库存流水和记录本地事务的明确回滚状态。
+ *
+ * 该服务位于下单事务回调与 RocketMQ 本地事务回查之间，统一提供可持久化的
+ * stock_log 状态事实。状态为 3 的写入由实现类通过独立事务提交。
+ */
+public interface StockLogService {
+
+    /**
+     * 按流水编号读取当前状态，供 Producer 执行结果和 Broker 回查共同使用。
+     *
+     * @param stockLogId 库存流水编号
+     * @return 流水记录，找不到时返回 null
+     */
+    StockLogDO getById(String stockLogId);
+
+    /**
+     * 将仍在处理中的流水从 status=1 条件更新为 status=3。
+     *
+     * @param stockLogId 库存流水编号
+     * @return 是否实际完成了 1 到 3 的状态转换
+     */
+    boolean markRollbackIfPending(String stockLogId);
+}
```

### `src/main/java/com/imooc/miaoshaproject/service/impl/StockLogServiceImpl.java`（新增）

- **实际改动：** 用 REQUIRES_NEW 执行 status=1 到 status=3 的条件更新。
- **验证情况：** 已纳入 JDK 8 编译流程。

```diff
--- /dev/null
+++ b/src/main/java/com/imooc/miaoshaproject/service/impl/StockLogServiceImpl.java
@@ -0,0 +1,58 @@
+package com.imooc.miaoshaproject.service.impl;
+
+import com.imooc.miaoshaproject.dao.StockLogDOMapper;
+import com.imooc.miaoshaproject.dao.StockLogStatusMapper;
+import com.imooc.miaoshaproject.dataobject.StockLogDO;
+import com.imooc.miaoshaproject.service.StockLogService;
+import org.springframework.beans.factory.annotation.Autowired;
+import org.springframework.stereotype.Service;
+import org.springframework.transaction.annotation.Propagation;
+import org.springframework.transaction.annotation.Transactional;
+
+/**
+ * 库存流水状态服务。
+ *
+ * 查询方法为 Producer 执行和回查提供状态事实。回滚标记方法在事务完成回调中执行，
+ * 此时原始订单事务已经结束，因此必须通过 REQUIRES_NEW 开启新的数据库事务提交状态。
+ */
+@Service
+public class StockLogServiceImpl implements StockLogService {
+
+    @Autowired
+    private StockLogDOMapper stockLogDOMapper;
+
+    @Autowired
+    private StockLogStatusMapper stockLogStatusMapper;
+
+    /**
+     * 读取库存流水当前状态。
+     *
+     * @param stockLogId 库存流水编号
+     * @return 流水记录，找不到时返回 null
+     */
+    @Override
+    public StockLogDO getById(String stockLogId) {
+        if (stockLogId == null || stockLogId.trim().isEmpty()) {
+            return null;
+        }
+        return stockLogDOMapper.selectByPrimaryKey(stockLogId);
+    }
+
+    /**
+     * 在原始下单事务之外提交明确回滚状态。
+     *
+     * 条件更新只接受 status=1，保护已经提交的 status=2，也让重复失败回调保持幂等。
+     * 返回 false 只表示本次没有完成 1 到 3 的实际更新，调用方仍可通过查询判断最终状态。
+     *
+     * @param stockLogId 库存流水编号
+     * @return 是否实际更新了一行
+     */
+    @Override
+    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
+    public boolean markRollbackIfPending(String stockLogId) {
+        if (stockLogId == null || stockLogId.trim().isEmpty()) {
+            return false;
+        }
+        return stockLogStatusMapper.markRollbackIfPending(stockLogId) == 1;
+    }
+}
```

### `src/main/java/com/imooc/miaoshaproject/service/model/OrderTransactionResult.java`（新增）

- **实际改动：** 表达 SUCCESS、FAILED、PENDING 和关联 stockLogId。
- **验证情况：** 已纳入 JDK 8 编译流程。

```diff
--- /dev/null
+++ b/src/main/java/com/imooc/miaoshaproject/service/model/OrderTransactionResult.java
@@ -0,0 +1,68 @@
+package com.imooc.miaoshaproject.service.model;
+
+/**
+ * 表达事务型下单消息对调用方可确认的结果。
+ *
+ * SUCCESS 表示本地事务已确认提交，FAILED 表示已确认回滚，PENDING 表示当前无法确认最终状态。
+ * stockLogId 用于关联待确认的库存流水，帮助日志、回查和后续人工处理定位同一请求。
+ */
+public final class OrderTransactionResult {
+
+    public enum State {
+        SUCCESS,
+        FAILED,
+        PENDING
+    }
+
+    private final State state;
+    private final String stockLogId;
+
+    private OrderTransactionResult(State state, String stockLogId) {
+        this.state = state;
+        this.stockLogId = stockLogId;
+    }
+
+    /**
+     * 创建已确认成功的结果。
+     *
+     * @param stockLogId 库存流水编号
+     * @return 成功结果
+     */
+    public static OrderTransactionResult success(String stockLogId) {
+        return new OrderTransactionResult(State.SUCCESS, stockLogId);
+    }
+
+    /**
+     * 创建已确认失败的结果。
+     *
+     * @param stockLogId 库存流水编号
+     * @return 失败结果
+     */
+    public static OrderTransactionResult failed(String stockLogId) {
+        return new OrderTransactionResult(State.FAILED, stockLogId);
+    }
+
+    /**
+     * 创建待确认结果。
+     *
+     * @param stockLogId 库存流水编号
+     * @return 待确认结果
+     */
+    public static OrderTransactionResult pending(String stockLogId) {
+        return new OrderTransactionResult(State.PENDING, stockLogId);
+    }
+
+    /**
+     * @return 可确认的事务结果状态
+     */
+    public State getState() {
+        return state;
+    }
+
+    /**
+     * @return 关联的库存流水编号
+     */
+    public String getStockLogId() {
+        return stockLogId;
+    }
+}
```

### `src/main/java/com/imooc/miaoshaproject/dao/StockLogStatusMapper.java`（新增）

- **实际改动：** 声明手工维护的条件更新 Mapper，避免改动生成文件。
- **验证情况：** 已纳入 JDK 8 编译流程。

```diff
--- /dev/null
+++ b/src/main/java/com/imooc/miaoshaproject/dao/StockLogStatusMapper.java
@@ -0,0 +1,20 @@
+package com.imooc.miaoshaproject.dao;
+
+import org.apache.ibatis.annotations.Param;
+
+/**
+ * 负责库存流水状态的条件更新。
+ *
+ * 该接口只承载手工维护的状态流转 SQL，避免修改 MyBatis Generator 生成的
+ * StockLogDOMapper，防止后续重新生成代码时覆盖状态保护逻辑。
+ */
+public interface StockLogStatusMapper {
+
+    /**
+     * 仅把仍处于处理中状态的流水标记为明确回滚。
+     *
+     * @param stockLogId 库存流水编号
+     * @return 实际从 status=1 更新为 status=3 的行数
+     */
+    int markRollbackIfPending(@Param("stockLogId") String stockLogId);
+}
```

### `src/main/resources/mapping/StockLogStatusMapper.xml`（新增）

- **实际改动：** 实现 status=1 才能更新为 status=3 的 SQL。
- **验证情况：** 已纳入 JDK 8 编译流程。

```diff
--- /dev/null
+++ b/src/main/resources/mapping/StockLogStatusMapper.xml
@@ -0,0 +1,17 @@
+<?xml version="1.0" encoding="UTF-8" ?>
+<!DOCTYPE mapper
+        PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
+        "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
+<mapper namespace="com.imooc.miaoshaproject.dao.StockLogStatusMapper">
+
+    <!--
+        只允许 status=1 进入 status=3。
+        已提交的 status=2 不能被事务回滚回调覆盖，重复回调也不会重复改写已处理状态。
+    -->
+    <update id="markRollbackIfPending">
+        UPDATE stock_log
+        SET status = 3
+        WHERE stock_log_id = #{stockLogId,jdbcType=VARCHAR}
+          AND status = 1
+    </update>
+</mapper>
```

### `src/test/java/com/imooc/miaoshaproject/mq/LocalTransactionListenerTest.java`（新增）

- **实际改动：** 验证状态映射、checked exception、runtime exception 和 Broker 回查路径。
- **验证情况：** 已纳入 JDK 8 编译流程。

```diff
--- /dev/null
+++ b/src/test/java/com/imooc/miaoshaproject/mq/LocalTransactionListenerTest.java
@@ -0,0 +1,183 @@
+package com.imooc.miaoshaproject.mq;
+
+import com.imooc.miaoshaproject.dataobject.StockLogDO;
+import com.imooc.miaoshaproject.error.BusinessException;
+import com.imooc.miaoshaproject.error.EmBusinessError;
+import com.imooc.miaoshaproject.service.OrderService;
+import com.imooc.miaoshaproject.service.StockLogService;
+import com.imooc.miaoshaproject.service.model.OrderModel;
+import org.apache.rocketmq.client.producer.LocalTransactionState;
+import org.apache.rocketmq.common.message.MessageExt;
+import org.junit.Test;
+
+import java.lang.reflect.InvocationHandler;
+import java.lang.reflect.Proxy;
+import java.nio.charset.Charset;
+import java.util.HashMap;
+import java.util.Map;
+
+import static org.junit.Assert.assertEquals;
+
+/**
+ * 验证 RocketMQ 本地事务执行和 Broker 回查使用同一套库存流水状态映射。
+ *
+ * 测试通过动态代理替换订单服务和流水服务，分别构造 checked exception、runtime exception、
+ * status=1、status=2、status=3 及未知状态，证明异常类型不会直接决定 MQ 事务结果。
+ */
+public class LocalTransactionListenerTest {
+
+    /**
+     * status=1、status=2、status=3 和未知状态分别映射到 UNKNOWN、COMMIT、ROLLBACK 和 UNKNOWN。
+     */
+    @Test
+    public void resolveMapsPersistedStates() {
+        final StockLogDO stockLog = new StockLogDO();
+        StockLogService stockLogService = stockLogServiceReturning(stockLog);
+        LocalTransactionListener listener = new LocalTransactionListener(orderServiceReturningSuccess(), stockLogService);
+
+        stockLog.setStatus(1);
+        assertEquals(LocalTransactionState.UNKNOW, listener.resolveLocalTransactionState("log-1"));
+        stockLog.setStatus(2);
+        assertEquals(LocalTransactionState.COMMIT_MESSAGE, listener.resolveLocalTransactionState("log-1"));
+        stockLog.setStatus(3);
+        assertEquals(LocalTransactionState.ROLLBACK_MESSAGE, listener.resolveLocalTransactionState("log-1"));
+        stockLog.setStatus(99);
+        assertEquals(LocalTransactionState.UNKNOW, listener.resolveLocalTransactionState("log-1"));
+        stockLog.setStatus(null);
+        assertEquals(LocalTransactionState.UNKNOW, listener.resolveLocalTransactionState("log-1"));
+    }
+
+    /**
+     * checked exception 在事务回调完成后对应 status=3 时，Producer 返回明确回滚。
+     */
+    @Test
+    public void executeUsesRollbackStateAfterCheckedException() {
+        final StockLogDO stockLog = stockLog(3);
+        LocalTransactionListener listener = new LocalTransactionListener(
+                orderServiceThrowing(new BusinessException(EmBusinessError.UNKNOWN_ERROR)),
+                stockLogServiceReturning(stockLog));
+
+        assertEquals(LocalTransactionState.ROLLBACK_MESSAGE,
+                listener.executeLocalTransaction(null, transactionArguments("log-checked")));
+    }
+
+    /**
+     * runtime exception 对应 status=1 时，Producer 保留 UNKNOWN，等待 Broker 继续回查。
+     */
+    @Test
+    public void executeKeepsUnknownWhenRuntimeExceptionLeavesPendingState() {
+        LocalTransactionListener listener = new LocalTransactionListener(
+                orderServiceThrowing(new IllegalStateException("injected failure")),
+                stockLogServiceReturning(stockLog(1)));
+
+        assertEquals(LocalTransactionState.UNKNOW,
+                listener.executeLocalTransaction(null, transactionArguments("log-runtime")));
+    }
+
+    /**
+     * Broker 回查读取的 status=2 和 status=3 与首次执行使用相同映射。
+     */
+    @Test
+    public void checkUsesSameMappingAsExecute() {
+        final StockLogDO stockLog = stockLog(2);
+        LocalTransactionListener listener = new LocalTransactionListener(
+                orderServiceReturningSuccess(), stockLogServiceReturning(stockLog));
+
+        assertEquals(LocalTransactionState.COMMIT_MESSAGE, listener.checkLocalTransaction(message("log-check")));
+        stockLog.setStatus(3);
+        assertEquals(LocalTransactionState.ROLLBACK_MESSAGE, listener.checkLocalTransaction(message("log-check")));
+        stockLog.setStatus(1);
+        assertEquals(LocalTransactionState.UNKNOW, listener.checkLocalTransaction(message("log-check")));
+    }
+
+    /**
+     * 空消息、空流水和不存在的流水不能被推断为回滚。
+     */
+    @Test
+    public void missingStateRemainsUnknown() {
+        LocalTransactionListener listener = new LocalTransactionListener(
+                orderServiceReturningSuccess(), stockLogServiceReturning(null));
+
+        assertEquals(LocalTransactionState.UNKNOW, listener.resolveLocalTransactionState(null));
+        assertEquals(LocalTransactionState.UNKNOW, listener.resolveLocalTransactionState("missing"));
+        assertEquals(LocalTransactionState.UNKNOW, listener.checkLocalTransaction(null));
+    }
+
+    /**
+     * 构造指定持久化状态的库存流水替身。
+     */
+    private static StockLogDO stockLog(int status) {
+        StockLogDO stockLog = new StockLogDO();
+        stockLog.setStatus(status);
+        return stockLog;
+    }
+
+    /**
+     * 构造 executeLocalTransaction 所需的下单参数。
+     */
+    private static Map<String, Object> transactionArguments(String stockLogId) {
+        Map<String, Object> arguments = new HashMap<>();
+        arguments.put("userId", 23);
+        arguments.put("itemId", 7);
+        arguments.put("promoId", null);
+        arguments.put("amount", 1);
+        arguments.put("stockLogId", stockLogId);
+        return arguments;
+    }
+
+    /**
+     * 构造包含库存流水编号的 Broker 回查消息。
+     */
+    private static MessageExt message(String stockLogId) {
+        MessageExt message = new MessageExt();
+        message.setBody(("{\"stockLogId\":\"" + stockLogId + "\"}")
+                .getBytes(Charset.forName("UTF-8")));
+        return message;
+    }
+
+    /**
+     * 构造固定返回指定流水记录的状态服务替身。
+     */
+    private static StockLogService stockLogServiceReturning(final StockLogDO stockLog) {
+        return stub(StockLogService.class, (proxy, method, args) -> {
+            if (method.getName().equals("getById")) {
+                return stockLog;
+            }
+            if (method.getName().equals("markRollbackIfPending")) {
+                return true;
+            }
+            throw new AssertionError("Unexpected stock log call: " + method.getName());
+        });
+    }
+
+    /**
+     * 构造成功返回订单模型的订单服务替身。
+     */
+    private static OrderService orderServiceReturningSuccess() {
+        return stub(OrderService.class, (proxy, method, args) -> {
+            if (method.getName().equals("createOrder")) {
+                return new OrderModel();
+            }
+            throw new AssertionError("Unexpected order call: " + method.getName());
+        });
+    }
+
+    /**
+     * 构造抛出指定异常的订单服务替身。
+     */
+    private static OrderService orderServiceThrowing(final Exception failure) {
+        return stub(OrderService.class, (proxy, method, args) -> {
+            if (method.getName().equals("createOrder")) {
+                throw failure;
+            }
+            throw new AssertionError("Unexpected order call: " + method.getName());
+        });
+    }
+
+    /**
+     * 用 JDK 动态代理构造最小依赖替身，避免引入额外测试框架。
+     */
+    private static <T> T stub(Class<T> type, InvocationHandler handler) {
+        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
+    }
+}
```

### `src/test/java/com/imooc/miaoshaproject/service/impl/OrderTransactionTest.java`（修改）

- **实际改动：** 验证早期校验失败、checked exception 和 runtime exception 的回滚回调顺序，并确认 Redis 回补只在预扣后执行。
- **验证情况：** 已纳入 JDK 8 编译流程。

```diff
diff --git a/src/test/java/com/imooc/miaoshaproject/service/impl/OrderTransactionTest.java b/src/test/java/com/imooc/miaoshaproject/service/impl/OrderTransactionTest.java
index 8c501c1..cef90ca 100644
--- a/src/test/java/com/imooc/miaoshaproject/service/impl/OrderTransactionTest.java
+++ b/src/test/java/com/imooc/miaoshaproject/service/impl/OrderTransactionTest.java
@@ -7,6 +7,7 @@ import com.imooc.miaoshaproject.error.BusinessException;
 import com.imooc.miaoshaproject.error.EmBusinessError;
 import com.imooc.miaoshaproject.service.ItemService;
 import com.imooc.miaoshaproject.service.OrderService;
+import com.imooc.miaoshaproject.service.StockLogService;
 import com.imooc.miaoshaproject.service.UserService;
 import com.imooc.miaoshaproject.service.model.ItemModel;
 import com.imooc.miaoshaproject.service.model.UserModel;
@@ -30,18 +31,96 @@ import static org.junit.Assert.assertEquals;
 import static org.junit.Assert.assertSame;
 import static org.junit.Assert.fail;
 
+/**
+ * 使用 Spring 事务代理和动态代理替身验证订单本地事务的回滚回调。
+ *
+ * 测试不连接外部数据库或 Redis，而是记录事务开始、写订单、回滚、流水状态标记和 Redis
+ * 回补事件，证明 checked exception 与 runtime exception 经过同一条完成回调路径处理。
+ */
 public class OrderTransactionTest {
 
+    /**
+     * checked exception 发生在订单写入后时，数据库事务回滚，流水先标记失败，再执行 Redis 回补。
+     */
     @Test
     public void checkedFailureAfterOrderWriteRollsBackAndCompensates() throws Exception {
         assertFailureRollsBack(new BusinessException(EmBusinessError.UNKNOWN_ERROR));
     }
 
+    /**
+     * runtime exception 发生在订单写入后时，依然触发相同的事务完成回调。
+     */
     @Test
     public void runtimeFailureAfterOrderWriteRollsBackAndCompensates() throws Exception {
         assertFailureRollsBack(new IllegalStateException("injected sales failure"));
     }
 
+    /**
+     * 早期校验失败发生在 Redis 预扣前时，仍写入 status=3，但不会执行 Redis 回补。
+     */
+    @Test
+    public void earlyValidationFailureMarksRollbackWithoutRedisCompensation() throws Exception {
+        List<String> events = new ArrayList<>();
+        OrderServiceImpl target = new OrderServiceImpl();
+        setField(target, "itemService", stub(ItemService.class, (proxy, method, args) -> {
+            if (method.getName().equals("getItemByIdInCache")) {
+                return null;
+            }
+            if (method.getName().equals("increaseStock")) {
+                throw new AssertionError("Redis compensation must not run before pre-debit");
+            }
+            throw new AssertionError("Unexpected item call: " + method.getName());
+        }));
+        setField(target, "stockLogService", stub(StockLogService.class, (proxy, method, args) -> {
+            if (method.getName().equals("markRollbackIfPending")) {
+                events.add("markRollback");
+                return true;
+            }
+            if (method.getName().equals("getById")) {
+                return null;
+            }
+            throw new AssertionError("Unexpected stock log call: " + method.getName());
+        }));
+
+        AbstractPlatformTransactionManager manager = new AbstractPlatformTransactionManager() {
+            @Override
+            protected Object doGetTransaction() {
+                return new Object();
+            }
+
+            @Override
+            protected void doBegin(Object transaction, TransactionDefinition definition) {
+                events.add("begin");
+            }
+
+            @Override
+            protected void doCommit(DefaultTransactionStatus status) {
+                events.add("commit");
+            }
+
+            @Override
+            protected void doRollback(DefaultTransactionStatus status) {
+                events.add("rollback");
+            }
+        };
+        ProxyFactory factory = new ProxyFactory(target);
+        factory.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
+        OrderService service = (OrderService) factory.getProxy();
+
+        try {
+            service.createOrder(23, 7, null, 1, "early-stock-log");
+            fail("Expected validation failure");
+        } catch (BusinessException expected) {
+            // 校验失败仍由 rollbackFor=Exception.class 进入完成回调。
+        }
+        assertEquals(Arrays.asList("begin", "rollback", "markRollback"), events);
+    }
+
+    /**
+     * 构造订单写入后的故障，验证原始事务回滚、流水失败标记和 Redis 回补顺序。
+     *
+     * @param failure 注入的 checked exception 或 runtime exception
+     */
     private void assertFailureRollsBack(Exception failure) throws Exception {
         List<String> events = new ArrayList<>();
         ItemModel item = new ItemModel();
@@ -76,6 +155,16 @@ public class OrderTransactionTest {
             }
             throw new AssertionError("Unexpected user call: " + method.getName());
         }));
+        setField(target, "stockLogService", stub(StockLogService.class, (proxy, method, args) -> {
+            if (method.getName().equals("markRollbackIfPending")) {
+                events.add("markRollback");
+                return true;
+            }
+            if (method.getName().equals("getById")) {
+                return null;
+            }
+            throw new AssertionError("Unexpected stock log call: " + method.getName());
+        }));
         setField(target, "sequenceDOMapper", stub(SequenceDOMapper.class, (proxy, method, args) -> {
             if (method.getName().equals("getSequenceByName")) {
                 return sequence;
@@ -125,13 +214,19 @@ public class OrderTransactionTest {
         } catch (Exception actual) {
             assertSame(failure, actual);
         }
-        assertEquals(Arrays.asList("begin", "insert", "rollback", "restore"), events);
+        assertEquals(Arrays.asList("begin", "insert", "rollback", "markRollback", "restore"), events);
     }
 
+    /**
+     * 用 JDK 动态代理构造只实现测试所需方法的依赖替身。
+     */
     private static <T> T stub(Class<T> type, InvocationHandler handler) {
         return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
     }
 
+    /**
+     * 注入 OrderServiceImpl 的测试依赖，保留真实 Spring 事务拦截器。
+     */
     private static void setField(Object target, String name, Object value) throws Exception {
         Field field = OrderServiceImpl.class.getDeclaredField(name);
         field.setAccessible(true);
```

### `src/test/java/com/imooc/miaoshaproject/service/impl/StockLogStatusMySqlIT.java`（新增）

- **实际改动：** 准备真实 MySQL 事务验证 REQUIRES_NEW、条件更新和状态保护。
- **验证情况：** 已纳入 JDK 8 编译流程。

```diff
--- /dev/null
+++ b/src/test/java/com/imooc/miaoshaproject/service/impl/StockLogStatusMySqlIT.java
@@ -0,0 +1,226 @@
+package com.imooc.miaoshaproject.service.impl;
+
+import com.imooc.miaoshaproject.dao.StockLogDOMapper;
+import com.imooc.miaoshaproject.dao.StockLogStatusMapper;
+import com.imooc.miaoshaproject.dataobject.StockLogDO;
+import com.imooc.miaoshaproject.service.StockLogService;
+import org.junit.After;
+import org.junit.BeforeClass;
+import org.junit.Test;
+import org.mybatis.spring.SqlSessionFactoryBean;
+import org.mybatis.spring.SqlSessionTemplate;
+import org.springframework.aop.framework.ProxyFactory;
+import org.springframework.core.io.ClassPathResource;
+import org.springframework.core.io.Resource;
+import org.springframework.jdbc.core.JdbcTemplate;
+import org.springframework.jdbc.datasource.DataSourceTransactionManager;
+import org.springframework.jdbc.datasource.DriverManagerDataSource;
+import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
+import org.springframework.transaction.annotation.Transactional;
+import org.springframework.transaction.interceptor.TransactionInterceptor;
+
+import java.lang.reflect.Field;
+import java.net.URI;
+import java.util.ArrayList;
+import java.util.List;
+import java.util.UUID;
+
+import static org.junit.Assert.assertEquals;
+import static org.junit.Assert.fail;
+
+/**
+ * 使用专用本机 MySQL 验证库存流水状态的独立事务和条件更新。
+ *
+ * 测试通过真实 Mapper、真实数据库事务和 Spring 事务代理验证 status=1 到 status=3 的提交、
+ * status=2 的保护以及重复回调的幂等行为。测试库配置使用 MIAOSHA_STOCK_IT_* 环境变量。
+ */
+public class StockLogStatusMySqlIT {
+
+    private static JdbcTemplate jdbc;
+    private static DataSourceTransactionManager transactionManager;
+    private static StockLogDOMapper stockLogMapper;
+    private static StockLogStatusMapper stockLogStatusMapper;
+
+    private final List<String> stockLogIds = new ArrayList<>();
+
+    /**
+     * 连接专用测试库，并加载生成 Mapper 与自定义状态 Mapper。
+     */
+    @BeforeClass
+    public static void connectToTestDatabase() throws Exception {
+        String jdbcUrl = requiredEnvironmentVariable("MIAOSHA_STOCK_IT_JDBC_URL");
+        String database = requireLocalTestDatabase(jdbcUrl);
+        DriverManagerDataSource dataSource = new DriverManagerDataSource(jdbcUrl,
+                requiredEnvironmentVariable("MIAOSHA_STOCK_IT_USERNAME"),
+                requiredEnvironmentVariable("MIAOSHA_STOCK_IT_PASSWORD"));
+        jdbc = new JdbcTemplate(dataSource);
+        assertEquals("Integration test must use its dedicated database", database,
+                jdbc.queryForObject("SELECT DATABASE()", String.class));
+
+        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
+        factory.setDataSource(dataSource);
+        factory.setMapperLocations(new Resource[]{
+                new ClassPathResource("mapping/StockLogDOMapper.xml"),
+                new ClassPathResource("mapping/StockLogStatusMapper.xml")});
+        SqlSessionTemplate session = new SqlSessionTemplate(factory.getObject());
+        stockLogMapper = session.getMapper(StockLogDOMapper.class);
+        stockLogStatusMapper = session.getMapper(StockLogStatusMapper.class);
+        transactionManager = new DataSourceTransactionManager(dataSource);
+    }
+
+    /**
+     * 每个用例结束后只清理本轮创建的流水，避免影响专用测试库中的其他数据。
+     */
+    @After
+    public void deleteFixtures() {
+        for (String stockLogId : stockLogIds) {
+            jdbc.update("DELETE FROM stock_log WHERE stock_log_id = ?", stockLogId);
+        }
+    }
+
+    /**
+     * 内层 REQUIRES_NEW 在外层事务回滚后仍保留 status=3。
+     */
+    @Test
+    public void requiresNewRollbackMarkerCommitsWhenOuterTransactionRollsBack() {
+        String stockLogId = createStockLog(1);
+        StockLogService service = transactionalService();
+        RollbackCaller caller = transactionalRollbackCaller(service);
+
+        try {
+            caller.markAndRollback(stockLogId);
+            fail("Expected the outer transaction to fail");
+        } catch (IllegalStateException expected) {
+            // 外层事务故意回滚，内层独立事务应已提交流水状态。
+        }
+
+        assertEquals(Integer.valueOf(3), statusOf(stockLogId));
+    }
+
+    /**
+     * status=2 不能被失败回调覆盖，已是 status=3 的流水也不会重复改写。
+     */
+    @Test
+    public void conditionalUpdateProtectsCommittedStateAndIsIdempotent() {
+        String committedLogId = createStockLog(2);
+        String rolledBackLogId = createStockLog(3);
+        StockLogService service = transactionalService();
+
+        assertEquals(false, service.markRollbackIfPending(committedLogId));
+        assertEquals(Integer.valueOf(2), statusOf(committedLogId));
+        assertEquals(false, service.markRollbackIfPending(rolledBackLogId));
+        assertEquals(Integer.valueOf(3), statusOf(rolledBackLogId));
+
+        String pendingLogId = createStockLog(1);
+        assertEquals(true, service.markRollbackIfPending(pendingLogId));
+        assertEquals(false, service.markRollbackIfPending(pendingLogId));
+        assertEquals(Integer.valueOf(3), statusOf(pendingLogId));
+    }
+
+    /**
+     * 给库存流水服务装上真实事务拦截器，验证 REQUIRES_NEW 的运行效果。
+     */
+    private static StockLogService transactionalService() {
+        StockLogServiceImpl target = new StockLogServiceImpl();
+        setField(target, "stockLogDOMapper", stockLogMapper);
+        setField(target, "stockLogStatusMapper", stockLogStatusMapper);
+        ProxyFactory factory = new ProxyFactory(target);
+        factory.setProxyTargetClass(true);
+        factory.addAdvice(new TransactionInterceptor(transactionManager, new AnnotationTransactionAttributeSource()));
+        return (StockLogService) factory.getProxy();
+    }
+
+    /**
+     * 给外层故障调用装上 REQUIRED 事务，制造外层回滚窗口。
+     */
+    private static RollbackCaller transactionalRollbackCaller(StockLogService service) {
+        RollbackCaller target = new RollbackCaller(service);
+        ProxyFactory factory = new ProxyFactory(target);
+        factory.setProxyTargetClass(true);
+        factory.addAdvice(new TransactionInterceptor(transactionManager, new AnnotationTransactionAttributeSource()));
+        return (RollbackCaller) factory.getProxy();
+    }
+
+    /**
+     * 在专用测试库创建一条指定状态的库存流水。
+     *
+     * @param status 初始流水状态
+     * @return 新建流水编号
+     */
+    private String createStockLog(int status) {
+        String stockLogId = UUID.randomUUID().toString().replace("-", "");
+        StockLogDO stockLog = new StockLogDO();
+        stockLog.setStockLogId(stockLogId);
+        stockLog.setItemId(7);
+        stockLog.setAmount(1);
+        stockLog.setStatus(status);
+        stockLogMapper.insertSelective(stockLog);
+        stockLogIds.add(stockLogId);
+        return stockLogId;
+    }
+
+    /**
+     * 从事务外读取流水状态，确认独立事务是否已经提交。
+     */
+    private Integer statusOf(String stockLogId) {
+        return jdbc.queryForObject("SELECT status FROM stock_log WHERE stock_log_id = ?", Integer.class, stockLogId);
+    }
+
+    /**
+     * 为事务集成测试注入真实 Mapper。
+     */
+    private static void setField(Object target, String name, Object value) {
+        try {
+            Field field = StockLogServiceImpl.class.getDeclaredField(name);
+            field.setAccessible(true);
+            field.set(target, value);
+        } catch (ReflectiveOperationException e) {
+            throw new AssertionError("Failed to inject test dependency " + name, e);
+        }
+    }
+
+    /**
+     * 通过外层事务故意回滚，验证流水标记方法确实使用了独立事务。
+     */
+    private static class RollbackCaller {
+        private final StockLogService service;
+
+        private RollbackCaller(StockLogService service) {
+            this.service = service;
+        }
+
+        @Transactional(rollbackFor = Exception.class)
+        public void markAndRollback(String stockLogId) {
+            service.markRollbackIfPending(stockLogId);
+            throw new IllegalStateException("injected outer rollback");
+        }
+    }
+
+    /**
+     * 只允许连接本机、专用名称的 MySQL 测试库。
+     */
+    private static String requireLocalTestDatabase(String jdbcUrl) {
+        if (!jdbcUrl.startsWith("jdbc:mysql://")) {
+            throw new IllegalArgumentException("Expected a JDBC URL for the local stock-log test database");
+        }
+        URI uri = URI.create(jdbcUrl.substring("jdbc:".length()));
+        String host = uri.getHost();
+        String path = uri.getPath();
+        if (!("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host) || "[::1]".equals(host))
+                || uri.getUserInfo() != null || path == null || !path.matches("/miaosha_stock_consume_it(?:_[a-z0-9]+)*")) {
+            throw new IllegalArgumentException("Use a loopback MySQL host and a miaosha_stock_consume_it database");
+        }
+        return path.substring(1);
+    }
+
+    /**
+     * 缺少专用测试库配置时立即失败，避免把测试写入应用默认数据库。
+     */
+    private static String requiredEnvironmentVariable(String name) {
+        String value = System.getenv(name);
+        if (value == null || value.trim().isEmpty()) {
+            throw new IllegalStateException("Set " + name + " before running StockLogStatusMySqlIT");
+        }
+        return value;
+    }
+}
```

### `docs/plans/2026-12-06-01-order-mq-transaction-state-alignment.md`（修改）

- **实际改动：** 将 Plan 状态更新为 `partial`，并按真实执行结果勾选已完成的实施步骤。
- **比较基线：** 该 Plan 文件在执行开始前已由用户审查并存在，完整计划内容不重复列入本文。

```diff
--- a/docs/plans/2026-12-06-01-order-mq-transaction-state-alignment.md
+++ b/docs/plans/2026-12-06-01-order-mq-transaction-state-alignment.md
@@ -2,5 +2,5 @@
 plan_id: "2026-12-06-01-order-mq-transaction-state-alignment"
 title: "对齐下单事务回滚与 RocketMQ 本地事务状态"
-status: draft
+status: partial
 created_at: "2026-12-06"
 updated_at: "2026-12-06"
@@ -211,68 +211,68 @@
 ### 第 1 步：建立基线并确认 Mapper 扫描
 
-- [ ] 记录当前分支、HEAD、工作区状态和已有修改，确保后续 Build Log 只记录本计划产生的变更。
-- [ ] 核对 `src/main/resources/mapping/` 的 Mapper 扫描方式，确认新增 `StockLogStatusMapper.xml` 会被 Spring Boot 2.0.5 的 MyBatis 配置加载。
-- [ ] 核对 `StockLogStatusMapper` 的包扫描范围，确认无需额外配置。
+- [x] 记录当前分支、HEAD、工作区状态和已有修改，确保后续 Build Log 只记录本计划产生的变更。
+- [x] 核对 `src/main/resources/mapping/` 的 Mapper 扫描方式，确认新增 `StockLogStatusMapper.xml` 会被 Spring Boot 2.0.5 的 MyBatis 配置加载。
+- [x] 核对 `StockLogStatusMapper` 的包扫描范围，确认无需额外配置。
 - **完成标志：** 能明确说明新增 Mapper 会被加载，且没有覆盖用户已有修改。
 
 ### 第 2 步：新增流水状态服务和条件更新
 
-- [ ] 新增 `StockLogStatusMapper.java` 和 `StockLogStatusMapper.xml`。
-- [ ] 实现 `UPDATE stock_log SET status = 3 WHERE stock_log_id = ? AND status = 1`。
-- [ ] 新增 `StockLogService` 和 `StockLogServiceImpl`。
-- [ ] 给 `markRollbackIfPending` 添加 `REQUIRES_NEW`，检查更新行数并把结果返回给调用方。
-- [ ] 给查询方法添加说明，明确 `null`、`status = 1、2、3` 和未知状态的含义。
+- [x] 新增 `StockLogStatusMapper.java` 和 `StockLogStatusMapper.xml`。
+- [x] 实现 `UPDATE stock_log SET status = 3 WHERE stock_log_id = ? AND status = 1`。
+- [x] 新增 `StockLogService` 和 `StockLogServiceImpl`。
+- [x] 给 `markRollbackIfPending` 添加 `REQUIRES_NEW`，检查更新行数并把结果返回给调用方。
+- [x] 给查询方法添加说明，明确 `null`、`status = 1、2、3` 和未知状态的含义。
 - **完成标志：** Mapper 能加载，服务能在独立事务中完成 `1 → 3`，重复调用不会修改 `2` 或重复写入 `3`。
 
 ### 第 3 步：把回滚状态写入移到事务完成回调
 
-- [ ] 在 `OrderServiceImpl.createOrder` 的事务入口注册状态回调，位置早于商品和参数校验。
-- [ ] 在 `STATUS_ROLLED_BACK` 分支调用 `StockLogService.markRollbackIfPending`。
-- [ ] 保留当前 Redis 回补回调和最多三次重试逻辑，继续记录 `itemId、amount、stockLogId`。
-- [ ] 删除 `MqProducer` 中直接设置 `stockLogDO.status = 3` 的职责。
-- [ ] 更新类级和方法级中文注释，明确原始 DB 事务、Redis 预扣和独立流水状态事务的边界。
+- [x] 在 `OrderServiceImpl.createOrder` 的事务入口注册状态回调，位置早于商品和参数校验。
+- [x] 在 `STATUS_ROLLED_BACK` 分支调用 `StockLogService.markRollbackIfPending`。
+- [x] 保留当前 Redis 回补回调和最多三次重试逻辑，继续记录 `itemId、amount、stockLogId`。
+- [x] 删除 `MqProducer` 中直接设置 `stockLogDO.status = 3` 的职责。
+- [x] 更新类级和方法级中文注释，明确原始 DB 事务、Redis 预扣和独立流水状态事务的边界。
 - **完成标志：** checked exception、runtime exception 和校验失败导致的回滚都能触发状态回调。成功路径仍只在原事务内写入 `status = 2`。
 
 ### 第 4 步：提取并重构 Producer 本地事务监听器
 
-- [ ] 新增 `LocalTransactionListener`，注入 `OrderService` 和 `StockLogService`。
-- [ ] 将当前匿名 `TransactionListener` 的参数读取、订单调用和回查逻辑迁移到新类。
-- [ ] `executeLocalTransaction` 捕获本地调用异常后调用统一状态解析，不直接写 `stock_log`。
-- [ ] 把成功日志放到本地事务调用成功之后，避免日志异常改变已提交事务的判断。
-- [ ] `checkLocalTransaction` 复用相同的状态解析方法，显式处理 `1、2、3` 和未知值。
-- [ ] 修改 `MqProducer.init` 注册新监听器，移除不再需要的 `StockLogDOMapper` 和旧异常处理 import。
+- [x] 新增 `LocalTransactionListener`，注入 `OrderService` 和 `StockLogService`。
+- [x] 将当前匿名 `TransactionListener` 的参数读取、订单调用和回查逻辑迁移到新类。
+- [x] `executeLocalTransaction` 捕获本地调用异常后调用统一状态解析，不直接写 `stock_log`。
+- [x] 把成功日志放到本地事务调用成功之后，避免日志异常改变已提交事务的判断。
+- [x] `checkLocalTransaction` 复用相同的状态解析方法，显式处理 `1、2、3` 和未知值。
+- [x] 修改 `MqProducer.init` 注册新监听器，移除不再需要的 `StockLogDOMapper` 和旧异常处理 import。
 - **完成标志：** 同一个 `stockLogId` 在执行回调和 Broker 回查中得到相同的 MQ 状态映射。
 
 ### 第 5 步：恢复三态结果并接入下单 Controller
 
-- [ ] 新增 `OrderTransactionResult`，包含 `State` 和 `stockLogId`，为简单 getter 保持必要的中文类级说明，避免重复注释生成式访问器。
-- [ ] 修改 `MqProducer.transactionAsyncReduceStock` 返回 `OrderTransactionResult`。
-- [ ] 将 `COMMIT_MESSAGE` 映射为 `SUCCESS`，`ROLLBACK_MESSAGE` 映射为 `FAILED`，`UNKNOW` 和结果无法确认的 `MQClientException` 映射为 `PENDING`。
-- [ ] 修改 `OrderController` 队列泄洪分支的 `Future<Object>` 为具体结果类型，保证 `stockLogId` 能随结果返回。
-- [ ] 修改同步直调分支使用相同的结果处理方法，避免两条入口行为分叉。
-- [ ] `FAILED` 继续抛出现有业务异常。`SUCCESS` 保持现有成功响应。`PENDING` 返回 `CommonReturnType` 的 `pending` 状态并携带 `stockLogId`。
-- [ ] `InterruptedException` 处理时恢复线程中断标志，再转换为当前业务异常。
-- [ ] 更新 `CommonReturnType` 的注释，明确三种响应状态。
+- [x] 新增 `OrderTransactionResult`，包含 `State` 和 `stockLogId`，为简单 getter 保持必要的中文类级说明，避免重复注释生成式访问器。
+- [x] 修改 `MqProducer.transactionAsyncReduceStock` 返回 `OrderTransactionResult`。
+- [x] 将 `COMMIT_MESSAGE` 映射为 `SUCCESS`，`ROLLBACK_MESSAGE` 映射为 `FAILED`，`UNKNOW` 和结果无法确认的 `MQClientException` 映射为 `PENDING`。
+- [x] 修改 `OrderController` 队列泄洪分支的 `Future<Object>` 为具体结果类型，保证 `stockLogId` 能随结果返回。
+- [x] 修改同步直调分支使用相同的结果处理方法，避免两条入口行为分叉。
+- [x] `FAILED` 继续抛出现有业务异常。`SUCCESS` 保持现有成功响应。`PENDING` 返回 `CommonReturnType` 的 `pending` 状态并携带 `stockLogId`。
+- [x] `InterruptedException` 处理时恢复线程中断标志，再转换为当前业务异常。
+- [x] 更新 `CommonReturnType` 的注释，明确三种响应状态。
 - **完成标志：** `UNKNOWN` 不再被 Controller 当作普通失败，客户端响应能区分成功、失败和待确认。
 
 ### 第 6 步：补充单元测试和 MySQL 事务测试
 
-- [ ] 更新 `OrderTransactionTest` 的测试替身，验证回滚状态写入和 Redis 回补都发生。
-- [ ] 新增早期运行时异常场景，证明回调在库存预扣前注册也能写入 `status = 3`，且不会错误回补未扣减的 Redis 库存。
-- [ ] 新增 `LocalTransactionListenerTest`，覆盖 `status = 2 → COMMIT_MESSAGE`、`status = 3 → ROLLBACK_MESSAGE`、`status = 1 → UNKNOW`。
-- [ ] 覆盖流水不存在、空状态和未知状态，断言均返回 `UNKNOW`。
-- [ ] 新增 `StockLogStatusMySqlIT`，验证独立事务写入可以在原事务回滚后提交。
+- [x] 更新 `OrderTransactionTest` 的测试替身，验证回滚状态写入和 Redis 回补都发生。
+- [x] 新增早期运行时异常场景，证明回调在库存预扣前注册也能写入 `status = 3`，且不会错误回补未扣减的 Redis 库存。
+- [x] 新增 `LocalTransactionListenerTest`，覆盖 `status = 2 → COMMIT_MESSAGE`、`status = 3 → ROLLBACK_MESSAGE`、`status = 1 → UNKNOW`。
+- [x] 覆盖流水不存在、空状态和未知状态，断言均返回 `UNKNOW`。
+- [x] 新增 `StockLogStatusMySqlIT`，验证独立事务写入可以在原事务回滚后提交。
 - [ ] 验证重复标记失败状态不会覆盖 `status = 2`，并检查更新行数为 `0` 时由回查决定最终状态。
-- [ ] 所有新增测试类和测试方法添加中文文件级、方法级说明，说明故障注入、测试数据和断言目的。
+- [x] 所有新增测试类和测试方法添加中文文件级、方法级说明，说明故障注入、测试数据和断言目的。
 - **完成标志：** 单元测试证明状态映射和回调顺序，MySQL 测试证明独立事务和条件更新行为。
 
 ### 第 7 步：构建、回归和人工回查验收
 
-- [ ] 运行聚焦单元测试。
+- [x] 运行聚焦单元测试。
 - [ ] 在具备专用 MySQL 测试库时运行 `StockLogStatusMySqlIT`，记录实际数据库连接、读写数据和清理结果。
-- [ ] 运行完整构建 `mvn clean package -DskipTests`。
+- [x] 运行完整构建 `mvn clean package -DskipTests`。
 - [ ] 在具备 NameServer、Broker、MySQL 和 Redis 的隔离环境中验证一次正常提交、一次明确回滚和一次待确认回查。
 - [ ] 核对同一 `stockLogId` 的 `stock_log.status`、订单记录、Redis 库存和 MQ 回查日志。
-- [ ] 对比最终 Git diff 和基线，只保留本计划范围内的代码、测试和文档改动。
+- [x] 对比最终 Git diff 和基线，只保留本计划范围内的代码、测试和文档改动。
 - **完成标志：** 构建通过，聚焦测试通过，真实环境可观察到 `status = 2、3、1` 分别对应提交、回滚和待确认。
 
@@ -342,4 +342,4 @@
   1. 当前 MyBatis 扫描配置是否自动加载新增 `StockLogStatusMapper.xml`。默认按现有 `StockConsumeLogMapper.xml` 的加载方式执行前核对。
   2. 当前客户端是否已能处理 `CommonReturnType.status = "pending"`。如果不能，执行前可将结果状态放在 `data` 中并保持顶层 `status = "success"`，但这会降低 HTTP 层语义清晰度，默认保留 `pending` 并在验收中确认。
-- **审查记录：** 待审查（供人工修改）。
-- **执行条件：** 用户明确调用 `$my-plan execute docs/plans/2026-12-06-01-order-mq-transaction-state-alignment.md` 或明确要求按此 Plan 实施。仅修改文档状态不等于授权执行。
+- **审查记录：** 已按本计划实施。代码、单元测试和构建结果见对应 Build Log，MySQL 集成测试与真实 Broker 回查仍待专用环境验收。
+- **执行状态：** partial。已完成本地实现和可运行的单元验证，外部数据库、Redis、RocketMQ 组合验收尚未完成。
```
