-- Sales origin survives a link's retirement. It never authorizes synchronization.
CREATE TABLE crm_sales_origin (
 tenant_id bigint NOT NULL,
 shop_id bigint NOT NULL,
 weidian_item_id varchar(32) NOT NULL CHECK (weidian_item_id ~ '^[0-9]+$'),
 mother_item_id varchar(32) NOT NULL,
 PRIMARY KEY (tenant_id,shop_id,weidian_item_id),
 FOREIGN KEY (tenant_id,mother_item_id) REFERENCES crm_mother_item(tenant_id,item_id),
 CHECK (weidian_item_id <> mother_item_id)
);
COMMENT ON TABLE crm_sales_origin IS '分店成交链接的已核实来源，独立于当前达人绑定和商品同步授权';
COMMENT ON COLUMN crm_sales_origin.tenant_id IS '公司';
COMMENT ON COLUMN crm_sales_origin.shop_id IS '实际成交店铺';
COMMENT ON COLUMN crm_sales_origin.weidian_item_id IS '分店成交商品ID';
COMMENT ON COLUMN crm_sales_origin.mother_item_id IS '确认的总店母商品ID';

INSERT INTO crm_sales_origin
 SELECT DISTINCT t.tenant_id,k.shop_id,k.weidian_item_id,t.item_id
 FROM crm_mother_target t JOIN crm_kol_item k ON k.tenant_id=t.tenant_id AND k.id=t.link_id;

CREATE FUNCTION crm_save_sales_origin() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 INSERT INTO crm_sales_origin AS old_origin
 SELECT k.tenant_id,k.shop_id,k.weidian_item_id,NEW.item_id FROM crm_kol_item k
 WHERE k.tenant_id=NEW.tenant_id AND k.id=NEW.link_id AND k.valid_to IS NULL
 AND NOT EXISTS (SELECT FROM crm_mother_item m
                 WHERE m.tenant_id=k.tenant_id AND m.item_id=k.weidian_item_id)
 ON CONFLICT (tenant_id,shop_id,weidian_item_id) DO UPDATE
 SET mother_item_id=EXCLUDED.mother_item_id
 WHERE old_origin.mother_item_id=EXCLUDED.mother_item_id;
 IF NOT FOUND THEN RAISE EXCEPTION 'Missing active binding or conflicting historical origin'; END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER save_sales_origin AFTER INSERT OR UPDATE OF item_id,link_id ON crm_mother_target
 FOR EACH ROW EXECUTE FUNCTION crm_save_sales_origin();

CREATE VIEW crm_sales_product AS
 SELECT a.tenant_id,a.shop_id,a.weidian_item_id,p.id AS product_id
 FROM crm_sales_origin a JOIN crm_mother_item m
   ON m.tenant_id=a.tenant_id AND m.item_id=a.mother_item_id
 JOIN crm_product p ON p.tenant_id=m.tenant_id AND p.shop_id=m.shop_id
   AND p.weidian_item_id=m.item_id AND NOT p.is_deleted;
