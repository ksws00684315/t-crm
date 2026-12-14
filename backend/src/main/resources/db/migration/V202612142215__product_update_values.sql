ALTER TABLE crm_product_update_log ADD COLUMN change_values JSONB;
COMMENT ON COLUMN crm_product_update_log.change_values IS 'Before and after values for a source product revision; null for older logs';
