-- MySQL 5.7. Apply after upgrade-001, once, before starting the request-ID version.
-- Existing historical rows keep NULL in all five columns. The application supplies IDs at claim time.
ALTER TABLE `stock_log`
  ADD COLUMN `user_id` INT NULL,
  ADD COLUMN `request_id` CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
  ADD COLUMN `promo_id` INT NULL,
  ADD COLUMN `order_id` VARCHAR(32) NULL,
  ADD COLUMN `created_at` DATETIME(3) NULL,
  ADD UNIQUE KEY `uk_stock_log_user_request` (`user_id`, `request_id`);
