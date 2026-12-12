CREATE INDEX CONCURRENTLY idx_crm_order_item_source_product
    ON crm_order_item (tenant_id, product_id, order_id) INCLUDE (quantity)
    WHERE product_id IS NOT NULL;

COMMENT ON INDEX idx_crm_order_item_source_product IS '按公司与原商品聚合商品销量并核对历史订单引用';
