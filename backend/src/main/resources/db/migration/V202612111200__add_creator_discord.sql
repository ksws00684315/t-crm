ALTER TABLE crm_kol ADD COLUMN discord VARCHAR(64);
COMMENT ON COLUMN crm_kol.discord IS '达人 Discord 账号；空值表示未填写，与商务 Discord 账号独立';
