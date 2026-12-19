-- An empty registry leaves that company's existing behavior unchanged.
CREATE TABLE crm_mother_item (
 tenant_id bigint NOT NULL,
 shop_id bigint NOT NULL,
 item_id varchar(32) NOT NULL CHECK (item_id ~ '^[0-9]+$'),
 PRIMARY KEY (tenant_id,item_id)
);
COMMENT ON TABLE crm_mother_item IS '公司确认的母商品白名单，店铺及商品必须同时匹配';
COMMENT ON COLUMN crm_mother_item.tenant_id IS '所属公司';
COMMENT ON COLUMN crm_mother_item.shop_id IS 'CRM店铺ID';
COMMENT ON COLUMN crm_mother_item.item_id IS '微店母商品ID';

CREATE TABLE crm_mother_target (
 tenant_id bigint NOT NULL,
 item_id varchar(32) NOT NULL,
 link_id bigint NOT NULL,
 verified boolean NOT NULL DEFAULT false,
 PRIMARY KEY (tenant_id,link_id),
 FOREIGN KEY (tenant_id,item_id) REFERENCES crm_mother_item(tenant_id,item_id)
);
CREATE INDEX idx_mother_target_source ON crm_mother_target(tenant_id,item_id);
COMMENT ON TABLE crm_mother_target IS '按达人绑定记录保存管理关系，历史成交归属不变';
COMMENT ON COLUMN crm_mother_target.tenant_id IS '所属公司';
COMMENT ON COLUMN crm_mother_target.item_id IS '微店母商品ID';
COMMENT ON COLUMN crm_mother_target.link_id IS '原达人绑定记录ID，失效后不继承';
COMMENT ON COLUMN crm_mother_target.verified IS '已核对实际规格、商品及状态并允许同步';

CREATE VIEW crm_managed_product AS
SELECT p.tenant_id,p.id FROM crm_product p
WHERE NOT p.is_deleted AND (
 NOT EXISTS (SELECT 1 FROM crm_mother_item m WHERE m.tenant_id=p.tenant_id)
 OR EXISTS (SELECT 1 FROM crm_mother_item m WHERE m.tenant_id=p.tenant_id
 AND m.shop_id=p.shop_id AND m.item_id=p.weidian_item_id));

CREATE VIEW crm_verified_target AS
SELECT p.tenant_id,p.id AS product_id,k.id AS link_id
FROM crm_mother_item m
JOIN crm_product p ON p.tenant_id=m.tenant_id AND p.shop_id=m.shop_id
 AND p.weidian_item_id=m.item_id AND NOT p.is_deleted
JOIN crm_mother_target t ON t.tenant_id=m.tenant_id AND t.item_id=m.item_id AND t.verified
JOIN crm_kol_item k ON k.tenant_id=t.tenant_id AND k.id=t.link_id AND k.valid_to IS NULL
WHERE NOT EXISTS (SELECT 1 FROM crm_mother_item x WHERE x.tenant_id=k.tenant_id AND x.item_id=k.weidian_item_id);

CREATE FUNCTION crm_guard_mother_binding() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF NEW.valid_to IS NULL AND EXISTS (SELECT 1 FROM crm_mother_item m
    WHERE m.tenant_id=NEW.tenant_id AND m.item_id=NEW.weidian_item_id) THEN
   RAISE EXCEPTION '母商品不能绑定达人';
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER guard_mother_binding BEFORE INSERT OR UPDATE ON crm_kol_item
 FOR EACH ROW EXECUTE FUNCTION crm_guard_mother_binding();

-- Newly copied links start pending. Neither a changed owner nor a recycled link
-- may inherit a previous SKU approval.
CREATE FUNCTION crm_register_mother_copy() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF NEW.valid_to IS NULL AND NEW.source='COPY' THEN
   INSERT INTO crm_mother_target(tenant_id,item_id,link_id)
   SELECT p.tenant_id,m.item_id,NEW.id FROM crm_product p
   JOIN crm_mother_item m ON m.tenant_id=p.tenant_id AND m.shop_id=p.shop_id
      AND m.item_id=p.weidian_item_id
   WHERE p.tenant_id=NEW.tenant_id AND p.id=NEW.product_id AND NOT p.is_deleted;
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER register_mother_copy AFTER INSERT ON crm_kol_item
 FOR EACH ROW EXECUTE FUNCTION crm_register_mother_copy();

CREATE FUNCTION crm_retire_mother_target() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 DELETE FROM crm_mother_target WHERE tenant_id=OLD.tenant_id AND link_id=OLD.id;
 RETURN NEW;
END $$;
CREATE TRIGGER retire_mother_target AFTER UPDATE ON crm_kol_item
 FOR EACH ROW WHEN (OLD.valid_to IS DISTINCT FROM NEW.valid_to OR
 OLD.shop_id IS DISTINCT FROM NEW.shop_id OR OLD.kol_id IS DISTINCT FROM NEW.kol_id OR
 OLD.product_id IS DISTINCT FROM NEW.product_id OR OLD.weidian_item_id IS DISTINCT FROM NEW.weidian_item_id)
 EXECUTE FUNCTION crm_retire_mother_target();

CREATE VIEW crm_sync_link AS
 SELECT k.tenant_id,k.product_id,k.id AS link_id FROM crm_kol_item k
 WHERE k.valid_to IS NULL AND NOT EXISTS (
   SELECT 1 FROM crm_mother_item m WHERE m.tenant_id=k.tenant_id)
 UNION ALL
 SELECT tenant_id,product_id,link_id FROM crm_verified_target;
