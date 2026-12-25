-- Only changes eligibility for subsequent tasks. No backfill or task creation.
CREATE OR REPLACE VIEW crm_verified_target AS
SELECT p.tenant_id, p.id AS product_id, k.id AS link_id
FROM crm_mother_item m
JOIN crm_product p ON p.tenant_id=m.tenant_id AND p.shop_id=m.shop_id
 AND p.weidian_item_id=m.item_id AND NOT p.is_deleted
JOIN crm_mother_target t ON t.tenant_id=m.tenant_id AND t.item_id=m.item_id
JOIN crm_kol_item k ON k.tenant_id=t.tenant_id AND k.id=t.link_id
 AND k.valid_to IS NULL AND k.valid_from<=CURRENT_TIMESTAMP
JOIN crm_kol a ON a.tenant_id=k.tenant_id AND a.id=k.kol_id AND NOT a.is_deleted
JOIN crm_shop s ON s.tenant_id=k.tenant_id AND s.id=k.shop_id AND NOT s.is_deleted AND s.status=1
WHERE (t.verified OR t.origin IN ('直接复制','旧母直接复制','同源追溯','旧链接为来源')
       OR (k.source='COPY' AND k.product_id=p.id))
 AND NOT EXISTS (SELECT FROM crm_mother_item x WHERE x.tenant_id=k.tenant_id AND x.item_id=k.weidian_item_id)
 AND NOT EXISTS (
   SELECT FROM crm_mother_target other
   JOIN crm_kol_item b ON b.tenant_id=other.tenant_id AND b.id=other.link_id
   WHERE other.tenant_id=t.tenant_id AND other.item_id=t.item_id AND other.link_id<>t.link_id
     AND b.kol_id=k.kol_id AND b.valid_to IS NULL
 );
COMMENT ON VIEW crm_verified_target IS '当前可同步的已确认映射和母商品直接复制链接，不依赖额外人工确认';
COMMENT ON COLUMN crm_mother_target.verified IS '历史核验标记。同步范围以 crm_verified_target 为准';
