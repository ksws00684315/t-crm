-- Explicit operator-reviewed rows only. Run with psql -v company=... .
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout='5s';
CREATE TEMP TABLE approved_links(
 link_id bigint PRIMARY KEY, mother text NOT NULL, child text NOT NULL, kol_code text NOT NULL,
 child_shop bigint NOT NULL, sku_keys jsonb NOT NULL CHECK (jsonb_typeof(sku_keys)='array'),
 revision bigint NOT NULL, UNIQUE(mother,kol_code)
) ON COMMIT DROP;
\copy approved_links FROM 'approved.csv' CSV HEADER
CREATE TEMP TABLE approved_scope ON COMMIT DROP AS SELECT :'company'::bigint tenant_id;
LOCK TABLE crm_kol_item,crm_product,crm_product_sku,crm_product_sync_state,crm_mother_target
 IN SHARE ROW EXCLUSIVE MODE;
DO $$
DECLARE updated_count integer;
BEGIN
 UPDATE crm_mother_target t SET verified=true
 FROM approved_links a
 CROSS JOIN approved_scope s
 JOIN crm_mother_item m ON m.tenant_id=s.tenant_id
 JOIN crm_product p ON p.tenant_id=m.tenant_id AND p.shop_id=m.shop_id
   AND p.weidian_item_id=m.item_id AND NOT p.is_deleted
 JOIN crm_product_sync_state st ON st.product_id=p.id AND st.tenant_id=p.tenant_id
   AND NOT st.is_deleted AND st.remote_snapshot IS NOT NULL
 JOIN crm_kol_item k ON k.tenant_id=p.tenant_id AND k.valid_to IS NULL
 JOIN crm_kol b ON b.tenant_id=k.tenant_id AND b.id=k.kol_id AND NOT b.is_deleted
 WHERE t.tenant_id=s.tenant_id AND t.link_id=k.id AND t.item_id=m.item_id
   AND t.item_id=a.mother AND a.link_id=k.id AND b.kol_code=a.kol_code AND a.child=k.weidian_item_id
   AND a.child_shop=k.shop_id AND a.revision=st.revision AND NOT t.verified
   AND st.source_synced_revision=st.revision AND st.sync_status='SYNCED'
   AND st.remote_snapshot @> '{"incompleteModels":false}'::jsonb
   AND jsonb_typeof(st.remote_snapshot->'skus')='array'
   AND (SELECT jsonb_agg(sku->>'attrKey' ORDER BY (sku->>'attrKey') COLLATE "C")
        FROM jsonb_array_elements(st.remote_snapshot->'skus') sku) =
       (SELECT jsonb_agg(key ORDER BY key COLLATE "C") FROM jsonb_array_elements_text(a.sku_keys) v(key))
   AND NOT EXISTS (SELECT FROM crm_mother_target other JOIN crm_kol_item old
       ON old.id=other.link_id AND old.tenant_id=other.tenant_id
       WHERE other.tenant_id=t.tenant_id AND other.item_id=t.item_id AND other.link_id<>t.link_id
         AND old.kol_id=k.kol_id AND old.valid_to IS NULL)
   AND jsonb_array_length(a.sku_keys)>0
   AND (SELECT jsonb_agg(sku.attr_key ORDER BY sku.attr_key COLLATE "C")
          FROM crm_product_sku sku WHERE sku.tenant_id=p.tenant_id AND sku.product_id=p.id
          AND NOT sku.is_deleted) =
       (SELECT jsonb_agg(key ORDER BY key COLLATE "C") FROM jsonb_array_elements_text(a.sku_keys) v(key));
 GET DIAGNOSTICS updated_count=ROW_COUNT;
 IF updated_count=0 OR updated_count<>(SELECT count(*) FROM approved_links)
 THEN RAISE EXCEPTION 'Approval refused: check ownership, revision and exact SKU combinations'; END IF;
 RAISE NOTICE 'Verified % mappings',updated_count;
END $$;
\if :{?apply_registry}
\if :apply_registry
COMMIT;
\else
ROLLBACK;
\endif
\else
ROLLBACK;
\endif
