-- Task 175 (ADR-041 §2): source-product images and stock used by the two-way sync.

ALTER TABLE crm_product
  ADD COLUMN images JSONB NOT NULL DEFAULT '[]'::jsonb,
  ADD COLUMN stock INT;

ALTER TABLE crm_product
  ADD CONSTRAINT ck_crm_product_images CHECK (jsonb_typeof(images) = 'array'),
  ADD CONSTRAINT ck_crm_product_stock CHECK (stock IS NULL OR stock >= 0);

COMMENT ON COLUMN crm_product.images IS '图片 HTTPS 地址数组（JSONB），按展示顺序；第一张与 image_url 一致。空数组表示尚未从微店刷新图片列表，此时以 image_url 为准';
COMMENT ON COLUMN crm_product.stock IS '无型号商品的库存，≥ 0；空表示商品有型号（库存在 crm_product_sku）或尚未刷新';
