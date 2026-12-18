-- Run from a protected directory containing the two reviewed CSVs.
-- Default is a full rollback. Never run against a live writer.
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout='5s';
CREATE TEMP TABLE scope ON COMMIT DROP AS
 SELECT s.tenant_id,s.id AS shop_id,k.id AS kol_id FROM crm_shop s
 JOIN crm_kol k ON k.tenant_id=s.tenant_id AND NOT k.is_deleted
 WHERE s.tenant_id=:'company'::bigint AND s.weidian_shop_id=:'shop'
 AND NOT s.is_deleted AND s.status=1 AND k.kol_code=:'owner';
CREATE TEMP TABLE mothers(item text PRIMARY KEY,n int NOT NULL CHECK(n>=0)) ON COMMIT DROP;
CREATE TEMP TABLE children(item text NOT NULL REFERENCES mothers(item),child text PRIMARY KEY,code text NOT NULL,origin text NOT NULL CHECK(origin IN ('直接复制','同源其他分支','历史上游')),UNIQUE(item,code)) ON COMMIT DROP;
\copy mothers FROM '01-母商品登记.csv' CSV HEADER
\copy children FROM '02-母子映射.csv' CSV HEADER
LOCK TABLE crm_product,crm_kol_item,crm_mother_item,crm_mother_target IN SHARE ROW EXCLUSIVE MODE;
DO $$
DECLARE closed_count integer;
BEGIN
 IF (SELECT count(*) FROM scope)<>1 OR NOT EXISTS(SELECT FROM mothers)
 OR EXISTS(SELECT FROM mothers m LEFT JOIN (SELECT item,count(*) AS n FROM children GROUP BY item) c USING(item) WHERE m.n IS DISTINCT FROM coalesce(c.n,0))
 OR EXISTS(SELECT FROM children c JOIN mothers m ON c.child=m.item)
 OR EXISTS(SELECT FROM crm_mother_item JOIN scope USING(tenant_id))
 OR EXISTS(SELECT FROM crm_product p JOIN scope s USING(tenant_id,shop_id) JOIN mothers m ON p.weidian_item_id=m.item)
 THEN RAISE EXCEPTION 'Invalid scope, inconsistent counts or conflicting registry'; END IF;
 IF EXISTS(SELECT FROM crm_kol_cleanup_item c JOIN scope s USING(tenant_id,shop_id)
 JOIN mothers m ON c.weidian_item_id=m.item WHERE c.status NOT IN ('FAILED','SUCCESS'))
 THEN RAISE EXCEPTION 'Cleanup still pending'; END IF;
 UPDATE crm_kol_item k SET valid_to=clock_timestamp(),update_time=clock_timestamp()
 FROM scope s,mothers m WHERE k.tenant_id=s.tenant_id AND k.shop_id=s.shop_id
 AND k.weidian_item_id=m.item AND k.kol_id=s.kol_id AND k.valid_to IS NULL;
 GET DIAGNOSTICS closed_count=ROW_COUNT;
 IF closed_count<>(SELECT count(*) FROM mothers)
 OR EXISTS(SELECT FROM crm_kol_item k JOIN scope s USING(tenant_id) JOIN mothers m ON k.weidian_item_id=m.item WHERE k.valid_to IS NULL)
 THEN RAISE EXCEPTION 'Mother ownership changed'; END IF;
 INSERT INTO crm_mother_item SELECT tenant_id,shop_id,item FROM scope CROSS JOIN mothers;
 INSERT INTO crm_mother_target(tenant_id,item_id,link_id,origin)
 SELECT s.tenant_id,c.item,k.id,c.origin FROM scope s JOIN crm_kol_item k USING(tenant_id,shop_id)
 JOIN children c ON c.child=k.weidian_item_id JOIN crm_kol a ON a.tenant_id=s.tenant_id AND a.id=k.kol_id
 AND a.kol_code=c.code AND NOT a.is_deleted WHERE k.valid_to IS NULL AND k.kol_id<>s.kol_id;
 IF (SELECT count(*) FROM crm_mother_target JOIN scope USING(tenant_id))<>(SELECT count(*) FROM children)
 THEN RAISE EXCEPTION 'Child ownership changed'; END IF;
END $$;
SELECT count(*) AS mothers FROM crm_mother_item JOIN scope USING(tenant_id);
SELECT count(*) AS candidates,count(*) FILTER(WHERE verified) AS approved FROM crm_mother_target JOIN scope USING(tenant_id);
\if :{?apply_registry}
\if :apply_registry
COMMIT;
\else
ROLLBACK;
\endif
\else
ROLLBACK;
\endif
