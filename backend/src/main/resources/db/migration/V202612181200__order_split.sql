-- Task 186: split multi-creator Weidian orders into single-creator child orders.
-- Parent order keeps the real Weidian order number and attribution_status = SPLIT; children carry
-- synthetic order numbers and point back to the parent through parent_order_id.

ALTER TABLE crm_order ALTER COLUMN weidian_order_id TYPE VARCHAR(64);

ALTER TABLE crm_order
  ADD COLUMN parent_order_id BIGINT,
  ADD COLUMN source_weidian_order_id VARCHAR(32),
  ADD COLUMN split_seq INTEGER;

ALTER TABLE crm_order DROP CONSTRAINT ck_crm_order_attribution;
ALTER TABLE crm_order
  ADD CONSTRAINT ck_crm_order_attribution CHECK (
    attribution_status IN ('PENDING', 'ATTRIBUTED', 'NON_KOL', 'CONFLICT', 'UNMATCHED', 'SPLIT')
  );

ALTER TABLE crm_order
  ADD CONSTRAINT ck_crm_order_split CHECK (
    (parent_order_id IS NULL AND source_weidian_order_id IS NULL AND split_seq IS NULL)
    OR (parent_order_id IS NOT NULL AND source_weidian_order_id IS NOT NULL AND split_seq > 0)
  );

COMMENT ON COLUMN crm_order.parent_order_id IS '拆分父订单 crm_order.id；子订单填写，父订单与未拆分订单为空';
COMMENT ON COLUMN crm_order.source_weidian_order_id IS '子订单对应的微店真实订单号；父订单与未拆分订单为空';
COMMENT ON COLUMN crm_order.split_seq IS '子订单在父订单中的序号（从 1 开始）；父订单与未拆分订单为空';
COMMENT ON COLUMN crm_order.attribution_status IS '归因状态：PENDING、ATTRIBUTED、NON_KOL、CONFLICT、UNMATCHED、SPLIT（已拆分为子订单的父订单）';

CREATE INDEX idx_crm_order_parent
    ON crm_order (tenant_id, parent_order_id) WHERE parent_order_id IS NOT NULL;
CREATE INDEX idx_crm_order_source_no
    ON crm_order (tenant_id, shop_id, source_weidian_order_id)
    WHERE source_weidian_order_id IS NOT NULL;
