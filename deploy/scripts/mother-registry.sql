-- Run from a protected directory containing the three reviewed CSVs.
-- Default is a full rollback. Never run against a live writer.
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout='5s';
CREATE TEMP TABLE scope ON COMMIT DROP AS
 SELECT s.tenant_id,s.id AS shop_id,k.id AS kol_id FROM crm_shop s
 JOIN crm_kol k ON k.tenant_id=s.tenant_id AND NOT k.is_deleted
 WHERE s.tenant_id=:'company'::bigint AND s.weidian_shop_id=:'shop'
 AND NOT s.is_deleted AND s.status=1 AND k.kol_code=:'owner';
CREATE TEMP TABLE mothers(item text PRIMARY KEY,url text,sku int,n int,d int,h int,q int,mode text,pos text) ON COMMIT DROP;
CREATE TEMP TABLE children(item text REFERENCES mothers(item),child text PRIMARY KEY,code text,origin text,sku int,review text,mode text,UNIQUE(item,code)) ON COMMIT DROP;
CREATE TEMP TABLE inventory(item text PRIMARY KEY REFERENCES mothers(item),id bigint UNIQUE NOT NULL,title text NOT NULL CHECK(btrim(title)<>''),price numeric(14,2) NOT NULL CHECK(price>=0),stock int CHECK(stock>=0),image text,sale_status smallint NOT NULL CHECK(sale_status=1),sku_count int NOT NULL CHECK(sku_count>=0)) ON COMMIT DROP;
\copy mothers FROM '01-母商品管理.csv' CSV HEADER
\copy children FROM '02-候选映射.csv' CSV HEADER
\copy inventory FROM 'inventory.csv' CSV HEADER
LOCK TABLE crm_product,crm_kol_item,crm_mother_item,crm_mother_target IN SHARE ROW EXCLUSIVE MODE;
DO $$
DECLARE closed_count integer;
BEGIN
 IF (SELECT count(*) FROM scope)<>1 OR NOT EXISTS(SELECT FROM mothers)
 OR (SELECT count(*) FROM inventory)<>(SELECT count(*) FROM mothers)
 OR EXISTS(SELECT FROM mothers m JOIN inventory i USING(item) WHERE m.sku IS DISTINCT FROM i.sku_count)
 OR EXISTS(SELECT FROM mothers m LEFT JOIN (SELECT item,count(*) AS n FROM children GROUP BY item) c USING(item) WHERE m.n IS DISTINCT FROM coalesce(c.n,0))
 OR EXISTS(SELECT FROM children c JOIN mothers m ON c.child=m.item)
 OR EXISTS(SELECT FROM crm_mother_item JOIN scope USING(tenant_id))
 OR EXISTS(SELECT FROM crm_product p JOIN scope s USING(tenant_id,shop_id) JOIN mothers m ON p.weidian_item_id=m.item)
 THEN RAISE EXCEPTION 'Invalid scope, stale inventory or conflicting registry'; END IF;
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
 INSERT INTO crm_product(id,tenant_id,shop_id,weidian_item_id,product_code,name,price,stock,image_url,status,create_time,update_time)
 SELECT i.id,s.tenant_id,s.shop_id,i.item,'M_'||i.item,i.title,i.price,i.stock,i.image,1,now(),now()
 FROM inventory i CROSS JOIN scope s;
 INSERT INTO crm_mother_target(tenant_id,item_id,link_id)
 SELECT s.tenant_id,c.item,k.id FROM scope s JOIN crm_kol_item k USING(tenant_id,shop_id)
 JOIN children c ON c.child=k.weidian_item_id JOIN crm_kol a ON a.tenant_id=s.tenant_id AND a.id=k.kol_id
 AND a.kol_code=c.code AND NOT a.is_deleted WHERE k.valid_to IS NULL AND k.kol_id<>s.kol_id;
 IF (SELECT count(*) FROM crm_mother_target JOIN scope USING(tenant_id))<>(SELECT count(*) FROM children)
 THEN RAISE EXCEPTION 'Child ownership changed'; END IF;
END $$;
SELECT count(*) AS mothers FROM crm_managed_product JOIN scope USING(tenant_id);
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
