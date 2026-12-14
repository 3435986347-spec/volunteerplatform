-- 存量只能取现存商品记录（包含逻辑删除的商品）。
UPDATE mall_order o JOIN mall_goods g ON g.id = o.goods_id
SET o.virtual_goods = g.virtual_goods, o.redeem_qr_url = g.redeem_qr_url,
    o.sponsor_enterprise_id = g.sponsor_enterprise_id
WHERE o.virtual_goods IS NULL;
