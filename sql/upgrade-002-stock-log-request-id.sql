-- 为库存流水表补充请求幂等与订单关联字段，并建立用户维度的请求号唯一约束。
-- request_id 与 order_id 允许 NULL，以兼容存量历史流水，不阻塞已有数据库升级。
-- promo_id 默认 0 表示普通下单，与 order_info.promo_id 的语义保持一致。
ALTER TABLE stock_log
    ADD COLUMN user_id INT NOT NULL DEFAULT 0 COMMENT '下单用户编号' AFTER stock_log_id,
    ADD COLUMN request_id VARCHAR(64) NULL DEFAULT NULL COMMENT '客户端单次购买请求号' AFTER user_id,
    ADD COLUMN promo_id INT NOT NULL DEFAULT 0 COMMENT '活动编号，0 表示非秒杀普通下单' AFTER request_id,
    ADD COLUMN order_id VARCHAR(32) NULL DEFAULT NULL COMMENT '本地事务提交后关联的订单号' AFTER status,
    ADD UNIQUE INDEX uk_user_request (user_id, request_id) USING BTREE;
