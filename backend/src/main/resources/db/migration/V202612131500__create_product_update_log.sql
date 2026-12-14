CREATE TABLE crm_product_update_log (
    tenant_id BIGINT NOT NULL,
    product_id BIGINT NOT NULL,
    revision BIGINT NOT NULL,
    origin VARCHAR(16) NOT NULL,
    changed_fields VARCHAR(128) NOT NULL,
    update_time TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, product_id, revision)
);
COMMENT ON TABLE crm_product_update_log IS 'Source product revision update history';
COMMENT ON COLUMN crm_product_update_log.tenant_id IS 'Owning company';
COMMENT ON COLUMN crm_product_update_log.product_id IS 'Source product ID';
COMMENT ON COLUMN crm_product_update_log.revision IS 'Product revision after the update';
COMMENT ON COLUMN crm_product_update_log.origin IS 'Source of the update';
COMMENT ON COLUMN crm_product_update_log.changed_fields IS 'Comma-separated changed field codes';
COMMENT ON COLUMN crm_product_update_log.update_time IS 'Time CRM recorded the update';
