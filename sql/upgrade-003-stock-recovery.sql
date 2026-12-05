-- MySQL 5.7. Apply after upgrade-002, once, before starting the stock recovery version.
-- Existing rows may be closed if they have a request timestamp. They are ineligible for automatic stock changes.
ALTER TABLE `stock_log`
  ADD COLUMN `recovery_eligible` TINYINT(1) NOT NULL DEFAULT 0,
  ADD COLUMN `committed_at` DATETIME(3) NULL,
  ADD COLUMN `released_at` DATETIME(3) NULL,
  ADD KEY `idx_stock_log_close` (`status`, `created_at`, `stock_log_id`),
  ADD KEY `idx_stock_log_release` (`status`, `recovery_eligible`, `released_at`, `created_at`, `stock_log_id`),
  ADD KEY `idx_stock_log_consume` (`status`, `recovery_eligible`, `committed_at`, `stock_log_id`);
