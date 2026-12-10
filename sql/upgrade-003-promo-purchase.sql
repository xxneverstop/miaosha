-- ============================================
-- 迁移：秒杀活动一人一单
-- 日期：2026-12-09
-- 执行前：暂停新单并等待在途订单收敛，先核查真实历史重复订单。
-- 只读核查示例：按活动和用户统计重复记录；非演示重复订单须先确定处置口径。
-- SELECT `promo_id`, `user_id`, COUNT(*) AS `order_count`
-- FROM `order_info` WHERE `promo_id` > 0
-- GROUP BY `promo_id`, `user_id` HAVING COUNT(*) > 1;
-- 描述：记录活动购买资格，并保存明确回滚时的业务失败码。
-- ============================================

CREATE TABLE `promo_purchase` (
    `promo_id` INT NOT NULL COMMENT '秒杀活动编号',
    `user_id` INT NOT NULL COMMENT '购买用户编号',
    PRIMARY KEY (`promo_id`, `user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8 COMMENT='活动购买资格，与订单同事务提交';

ALTER TABLE `stock_log`
    ADD COLUMN `fail_code` INT NULL DEFAULT NULL COMMENT '明确回滚时的业务失败码' AFTER `order_id`;

-- 已提交的历史活动订单占用资格；DISTINCT 保留历史重复订单但只回填一条资格。
INSERT INTO `promo_purchase` (`promo_id`, `user_id`)
SELECT DISTINCT `promo_id`, `user_id`
FROM `order_info`
WHERE `promo_id` > 0;

-- 回滚前须停新单并核对迁移后创建的订单，不能直接删除已有购买资格。
-- ALTER TABLE `stock_log` DROP COLUMN `fail_code`;
-- DROP TABLE `promo_purchase`;
