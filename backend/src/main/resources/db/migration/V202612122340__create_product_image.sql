CREATE TABLE crm_product_image (
  id UUID PRIMARY KEY,
  tenant_id BIGINT NOT NULL,
  content_type VARCHAR(32) NOT NULL CHECK (content_type IN ('image/png', 'image/jpeg')),
  content BYTEA NOT NULL CHECK (octet_length(content) BETWEEN 4 AND 2097152),
  create_time TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

COMMENT ON TABLE crm_product_image IS 'Uploaded product images addressable by immutable public URL';
COMMENT ON COLUMN crm_product_image.id IS 'Random public image identifier';
COMMENT ON COLUMN crm_product_image.tenant_id IS 'Owning company';
COMMENT ON COLUMN crm_product_image.content_type IS 'Verified image media type';
COMMENT ON COLUMN crm_product_image.content IS 'Original image bytes';
COMMENT ON COLUMN crm_product_image.create_time IS 'Upload time in UTC';
