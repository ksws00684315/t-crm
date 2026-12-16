ALTER TABLE crm_product_sync_state ADD COLUMN detail_snapshot JSONB;
COMMENT ON COLUMN crm_product_sync_state.detail_snapshot IS 'Last confirmed ordered Weidian product detail blocks';

ALTER TABLE crm_product_sync_task DROP CONSTRAINT ck_crm_product_sync_task_trigger;
ALTER TABLE crm_product_sync_task ADD CONSTRAINT ck_crm_product_sync_task_trigger
  CHECK (trigger_type IN ('SYSTEM_EDIT', 'WEIDIAN_CHANGE', 'REFRESH', 'MANUAL', 'DETAIL_CHANGE'));
