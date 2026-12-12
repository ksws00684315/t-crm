-- Task 175 (ADR-041 §2): SKUs of a source product (crm_product).

CREATE TABLE crm_product_sku (
  id BIGINT NOT NULL,
  tenant_id BIGINT NOT NULL,
  product_id BIGINT NOT NULL,
  attr_key VARCHAR(200) NOT NULL,
  attr_values JSONB NOT NULL,
  price NUMERIC(14,2) NOT NULL,
  stock INT NOT NULL,
  image_url VARCHAR(512),
  merchant_code VARCHAR(64),
  sort INT NOT NULL DEFAULT 0,
  create_by BIGINT,
  create_time TIMESTAMPTZ(3) NOT NULL,
  update_by BIGINT,
  update_time TIMESTAMPTZ(3) NOT NULL,
  is_deleted BOOLEAN NOT NULL DEFAULT FALSE,
  CONSTRAINT pk_crm_product_sku PRIMARY KEY (id),
  CONSTRAINT ck_crm_product_sku_id CHECK (id > 0),
  CONSTRAINT ck_crm_product_sku_tenant CHECK (tenant_id > 0),
  CONSTRAINT ck_crm_product_sku_product CHECK (product_id > 0),
  CONSTRAINT ck_crm_product_sku_attr_key CHECK (char_length(attr_key) > 0),
  CONSTRAINT ck_crm_product_sku_attr_values CHECK (jsonb_typeof(attr_values) = 'array'),
  CONSTRAINT ck_crm_product_sku_price CHECK (price >= 0),
  CONSTRAINT ck_crm_product_sku_stock CHECK (stock >= 0),
  CONSTRAINT ck_crm_product_sku_sort CHECK (sort >= 0)
);

CREATE UNIQUE INDEX uk_crm_product_sku_product_key
  ON crm_product_sku (product_id, attr_key)
  WHERE is_deleted = FALSE;

COMMENT ON TABLE crm_product_sku IS '源商品型号（ADR-041）：无型号的商品没有行；行由「从微店刷新」和商品变更推送生成，不做存量回填；逻辑删除';
COMMENT ON COLUMN crm_product_sku.id IS '正数雪花主键';
COMMENT ON COLUMN crm_product_sku.tenant_id IS '所属公司 sys_tenant.id';
COMMENT ON COLUMN crm_product_sku.product_id IS '源商品 crm_product.id';
COMMENT ON COLUMN crm_product_sku.attr_key IS '型号键：每个属性的「属性名:属性值」按属性名排序后用 ; 连接；同一源商品内唯一，也用于源商品与副本的型号对应';
COMMENT ON COLUMN crm_product_sku.attr_values IS '属性组合（JSONB 数组），如 [{"attrTitle":"颜色","attrValue":"黑色"}]';
COMMENT ON COLUMN crm_product_sku.price IS '型号价格，≥ 0，两位小数';
COMMENT ON COLUMN crm_product_sku.stock IS '型号库存，≥ 0';
COMMENT ON COLUMN crm_product_sku.image_url IS '型号图片 HTTPS 地址；空表示未设置';
COMMENT ON COLUMN crm_product_sku.merchant_code IS '型号编码；空表示未设置';
COMMENT ON COLUMN crm_product_sku.sort IS '展示顺序，越小越靠前';
COMMENT ON COLUMN crm_product_sku.create_by IS '创建人 ID；系统操作为空';
COMMENT ON COLUMN crm_product_sku.create_time IS '创建时间（UTC）';
COMMENT ON COLUMN crm_product_sku.update_by IS '修改人 ID；系统操作为空';
COMMENT ON COLUMN crm_product_sku.update_time IS '修改时间（UTC）';
COMMENT ON COLUMN crm_product_sku.is_deleted IS '逻辑删除：false 有效、true 已删除；唯一索引只约束有效行';
