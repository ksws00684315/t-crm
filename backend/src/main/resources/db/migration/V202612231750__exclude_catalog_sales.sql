-- XD-General only supplies catalog items. Keep raw rows and the sales of every other shop.
-- The existing logical visibility flag is shared by list, export, analytics and settlement queries.
CREATE TEMP TABLE catalog_orders ON COMMIT DROP AS
SELECT o.tenant_id, o.id
FROM crm_order o
JOIN crm_shop s ON s.tenant_id = o.tenant_id AND s.id = o.shop_id
WHERE s.channel = 'WEIDIAN' AND s.weidian_shop_id = '1633428415';

DO $$
BEGIN
  IF EXISTS (
    SELECT 1 FROM crm_commission_item_state c
    JOIN catalog_orders o ON (o.tenant_id, o.id) = (c.tenant_id, c.order_id)
    WHERE c.accrued_commission_cny <> 0 OR c.released_commission_cny <> 0
       OR EXISTS (SELECT 1 FROM crm_commission_withdrawal_allocation a
                  WHERE a.tenant_id = c.tenant_id AND a.item_state_id = c.id)
  ) OR EXISTS (
    SELECT 1 FROM crm_commission_withdrawal_order w
    JOIN catalog_orders o ON (o.tenant_id, o.id) = (w.tenant_id, w.order_id)
  ) THEN
    RAISE EXCEPTION 'Catalog shop has commission or withdrawal activity requiring reconciliation';
  END IF;
END $$;

UPDATE crm_commission_item_state c SET is_deleted = TRUE, update_time = now()
FROM catalog_orders o WHERE (c.tenant_id, c.order_id) = (o.tenant_id, o.id) AND NOT c.is_deleted;

UPDATE crm_refund r SET is_deleted = TRUE, update_time = now()
FROM catalog_orders o WHERE (r.tenant_id, r.order_id) = (o.tenant_id, o.id) AND NOT r.is_deleted;

UPDATE crm_order_item i SET is_deleted = TRUE, update_time = now()
FROM catalog_orders o WHERE (i.tenant_id, i.order_id) = (o.tenant_id, o.id) AND NOT i.is_deleted;

UPDATE crm_order_settlement_flow f SET is_deleted = TRUE, update_time = now()
FROM crm_shop s WHERE s.tenant_id = f.tenant_id AND s.id = f.shop_id
  AND s.channel = 'WEIDIAN' AND s.weidian_shop_id = '1633428415' AND NOT f.is_deleted;

-- The daily rollup scanner picks up changed payment and refund dates via update_time.
UPDATE crm_order p SET is_deleted = TRUE, update_time = now()
FROM catalog_orders o WHERE (p.tenant_id, p.id) = (o.tenant_id, o.id) AND NOT p.is_deleted;
