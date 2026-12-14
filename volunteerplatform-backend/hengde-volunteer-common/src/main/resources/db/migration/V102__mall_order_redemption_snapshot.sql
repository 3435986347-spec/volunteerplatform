-- 兑换凭证与核销范围随订单保留，商品后续修改不追溯。
ALTER TABLE mall_order
    ADD COLUMN virtual_goods TINYINT NULL,
    ADD COLUMN redeem_qr_url VARCHAR(512) NULL,
    ADD COLUMN sponsor_enterprise_id BIGINT NULL;
