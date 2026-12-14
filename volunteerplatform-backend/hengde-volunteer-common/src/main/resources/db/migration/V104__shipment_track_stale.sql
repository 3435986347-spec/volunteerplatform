ALTER TABLE donate_shipment ADD COLUMN track_stale TINYINT NOT NULL DEFAULT 0 COMMENT '上次物流查询失败，当前为旧快照';
