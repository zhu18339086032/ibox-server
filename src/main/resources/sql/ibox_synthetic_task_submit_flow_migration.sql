-- 现有环境只需执行本增量脚本，不要执行带 DROP TABLE 的建表脚本。
ALTER TABLE `ibox_synthetic_task_record`
    ADD COLUMN `server_task_id` VARCHAR(128) DEFAULT NULL COMMENT 'submit返回的服务端任务ID' AFTER `synthetic_id`,
    ADD KEY `idx_synthetic_task_record_server_task_id` (`server_task_id`);
