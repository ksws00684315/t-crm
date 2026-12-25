-- Run with psql -X from the reviewed export directory. Default: full rollback.
-- Stop writers before applying. Never modify ownership or approve sync here.
\set ON_ERROR_STOP on
\if :{?apply_registry}
\else
\set apply_registry 0
\endif
BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL client_encoding = 'UTF8';

CREATE TEMP TABLE mothers(
 item text PRIMARY KEY CHECK (item ~ '^[0-9]{1,32}$'),
 old_item text UNIQUE NOT NULL CHECK (old_item ~ '^[0-9]{1,32}$'),
 title text, sale_status text, low text, high text, stock text, sku_count text,
 sku_images text, images text, n int NOT NULL CHECK (n >= 0),
 url text NOT NULL CHECK (url = 'https://weidian.com/item.html?itemID=' || item)
) ON COMMIT DROP;
CREATE TEMP TABLE children(
 item text NOT NULL REFERENCES mothers(item),
 child text PRIMARY KEY CHECK (child ~ '^[0-9]{1,32}$'),
 code text NOT NULL CHECK (btrim(code) <> ''),
 origin text NOT NULL CHECK (origin IN ('直接复制','旧母直接复制','同源追溯','旧链接为来源')),
 root text NOT NULL CHECK (root ~ '^[0-9]{1,32}$'),
 UNIQUE(item,code)
) ON COMMIT DROP;
\copy mothers FROM '05-母商品核验.csv' CSV HEADER
\copy children FROM '01-唯一映射.csv' CSV HEADER

CREATE TEMP TABLE history (
 child text PRIMARY KEY CHECK (child ~ '^[0-9]{1,32}$'),
 item text NOT NULL REFERENCES mothers(item)
) ON COMMIT DROP;
\if :{?expected_origins}
\copy history FROM '06-历史销售归集.csv' CSV HEADER
CREATE TEMP TABLE history_check (ok boolean NOT NULL CHECK (ok)) ON COMMIT DROP;
INSERT INTO history_check SELECT
 (SELECT count(*) FROM history)=:'expected_origins'::int
 AND NOT EXISTS (SELECT FROM history JOIN mothers ON history.child=mothers.item)
 AND NOT EXISTS (SELECT child,item FROM children EXCEPT SELECT child,item FROM history)
 AND NOT EXISTS (SELECT old_item,item FROM mothers EXCEPT SELECT child,item FROM history);
\endif

LOCK TABLE crm_shop,crm_kol,crm_product,crm_kol_item,crm_kol_cleanup_item,
 crm_mother_item,crm_mother_target,crm_sales_origin IN SHARE ROW EXCLUSIVE MODE;
CREATE TEMP TABLE scope ON COMMIT DROP AS
 SELECT s.tenant_id,s.id AS parent_shop,d.id AS child_shop,:'owner'::text AS owner,
        :'expected_mothers'::int AS expected_mothers,:'expected_children'::int AS expected_children
 FROM crm_shop s JOIN crm_shop d ON d.tenant_id=s.tenant_id AND d.id<>s.id
 WHERE s.tenant_id=:'company'::bigint AND s.weidian_shop_id=:'shop'
   AND d.weidian_shop_id=:'child_shop' AND s.channel='WEIDIAN' AND d.channel='WEIDIAN'
   AND NOT s.is_deleted AND NOT d.is_deleted
   AND (NOT :'apply_registry'::boolean OR (s.status=1 AND d.status=1));

ANALYZE scope;
ANALYZE mothers;
ANALYZE children;
ANALYZE history;
DO $$
BEGIN
 IF (SELECT count(*) FROM scope)<>1 OR NOT EXISTS(SELECT FROM mothers)
    OR EXISTS(SELECT FROM scope WHERE expected_mothers<>(SELECT count(*) FROM mothers)
       OR expected_children<>(SELECT count(*) FROM children) OR btrim(owner)='')
    OR EXISTS(SELECT FROM mothers m LEFT JOIN
         (SELECT item,count(*) AS actual FROM children GROUP BY item) c USING(item)
         WHERE m.n<>coalesce(c.actual,0))
 THEN RAISE EXCEPTION 'Invalid shop scope or incomplete reviewed files'; END IF;

 IF EXISTS(SELECT FROM mothers m JOIN mothers x ON m.old_item=x.item)
    OR EXISTS(SELECT FROM children WHERE child IN (SELECT item FROM mothers)
       OR child IN (SELECT old_item FROM mothers) OR code=(SELECT owner FROM scope))
    OR EXISTS(SELECT FROM crm_kol_item k JOIN scope s USING(tenant_id)
       JOIN mothers m ON m.item=k.weidian_item_id WHERE k.valid_to IS NULL)
 THEN RAISE EXCEPTION 'Mother is bound, a source is reused as a child, or copy account included'; END IF;

 IF EXISTS(SELECT FROM crm_mother_item r JOIN scope s USING(tenant_id)
       LEFT JOIN mothers m ON m.item=r.item_id WHERE m.item IS NULL OR r.shop_id<>s.parent_shop)
    OR EXISTS(SELECT FROM crm_product p JOIN scope s USING(tenant_id)
       JOIN mothers m ON m.item=p.weidian_item_id WHERE p.shop_id<>s.parent_shop OR p.is_deleted)
 THEN RAISE EXCEPTION 'Existing registry or product conflicts with reviewed scope'; END IF;

 IF EXISTS(SELECT FROM crm_kol_cleanup_item k JOIN scope s USING(tenant_id)
    WHERE k.status NOT IN ('FAILED','SUCCESS') AND
      ((k.shop_id=s.parent_shop AND k.weidian_item_id IN (SELECT item FROM mothers))
       OR (k.shop_id=s.child_shop AND k.weidian_item_id IN (SELECT child FROM children))))
 THEN RAISE EXCEPTION 'Cleanup still pending'; END IF;
END $$;

CREATE TEMP TABLE resolved ON COMMIT DROP AS
 SELECT s.tenant_id,c.item,c.child,c.origin,k.id AS link_id,k.kol_id
 FROM scope s JOIN crm_kol_item k ON k.tenant_id=s.tenant_id AND k.shop_id=s.child_shop
 JOIN children c ON c.child=k.weidian_item_id
 JOIN crm_kol a ON a.tenant_id=s.tenant_id AND a.id=k.kol_id AND a.kol_code=c.code
 WHERE k.valid_to IS NULL AND NOT a.is_deleted;

DO $$
BEGIN
 IF (SELECT count(*) FROM resolved)<>(SELECT count(*) FROM children)
    OR EXISTS(SELECT FROM resolved r JOIN crm_mother_target t USING(tenant_id,link_id)
          WHERE t.item_id<>r.item)
    OR EXISTS(SELECT FROM resolved r JOIN crm_mother_target t
          ON t.tenant_id=r.tenant_id AND t.item_id=r.item AND t.link_id<>r.link_id
          JOIN crm_kol_item k ON k.tenant_id=t.tenant_id AND k.id=t.link_id
          WHERE k.valid_to IS NULL AND k.kol_id=r.kol_id)
 THEN RAISE EXCEPTION 'Child ownership changed or existing mapping conflicts'; END IF;
END $$;

INSERT INTO crm_mother_item(tenant_id,shop_id,item_id)
 SELECT tenant_id,parent_shop,item FROM scope CROSS JOIN mothers
 ON CONFLICT (tenant_id,item_id) DO NOTHING;
INSERT INTO crm_mother_target(tenant_id,item_id,link_id,origin,verified)
 SELECT tenant_id,item,link_id,origin,false FROM resolved
 ON CONFLICT (tenant_id,link_id) DO UPDATE SET origin=EXCLUDED.origin
 WHERE crm_mother_target.item_id=EXCLUDED.item_id AND crm_mother_target.origin='待确认';

INSERT INTO crm_sales_origin(tenant_id,shop_id,weidian_item_id,mother_item_id)
 SELECT tenant_id,child_shop,child,item FROM scope CROSS JOIN history
 ON CONFLICT (tenant_id,shop_id,weidian_item_id) DO NOTHING;
DO $$
BEGIN
 IF EXISTS(SELECT tenant_id,child_shop,child,item FROM scope CROSS JOIN history
           EXCEPT SELECT a.tenant_id,a.shop_id,a.weidian_item_id,a.mother_item_id
           FROM crm_sales_origin a JOIN scope s ON a.tenant_id=s.tenant_id AND a.shop_id=s.child_shop)
 THEN RAISE EXCEPTION 'Historical sales origin conflicts with reviewed file'; END IF;
END $$;

SELECT count(*) AS mothers,count(p.id) AS archived,count(*)-count(p.id) AS pending_pull
 FROM scope s CROSS JOIN mothers m LEFT JOIN crm_product p ON p.tenant_id=s.tenant_id
 AND p.shop_id=s.parent_shop AND p.weidian_item_id=m.item AND NOT p.is_deleted;
SELECT count(*) AS reviewed_links,count(v.link_id) AS sync_eligible
 FROM resolved r JOIN crm_mother_target t USING(tenant_id,link_id)
 LEFT JOIN crm_verified_target v USING(tenant_id,link_id) WHERE t.item_id=r.item;
\if :apply_registry
COMMIT;
\else
ROLLBACK;
\endif
