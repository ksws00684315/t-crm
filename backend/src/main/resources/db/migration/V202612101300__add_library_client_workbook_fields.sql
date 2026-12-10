ALTER TABLE crm_library_kol
    ADD COLUMN whatsapp varchar(128),
    ADD COLUMN gmail varchar(256),
    ADD COLUMN video_count bigint,
    ADD COLUMN outreach_whatsapp varchar(128),
    ADD COLUMN cooperation_terms varchar(1000),
    ADD COLUMN content_code varchar(1000),
    ADD COLUMN workbook_tier varchar(64),
    ADD COLUMN workbook_age varchar(64),
    ADD COLUMN workbook_categories varchar(1000),
    ADD COLUMN workbook_outreach varchar(64);

COMMENT ON COLUMN crm_library_kol.whatsapp IS '达人 WhatsApp';
COMMENT ON COLUMN crm_library_kol.gmail IS '达人 Gmail';
COMMENT ON COLUMN crm_library_kol.video_count IS '达人主页视频数量';
COMMENT ON COLUMN crm_library_kol.outreach_whatsapp IS '建联使用的 WhatsApp 或账号';
COMMENT ON COLUMN crm_library_kol.cooperation_terms IS '合作条件备注';
COMMENT ON COLUMN crm_library_kol.content_code IS '视频内容 CODE 码';
COMMENT ON COLUMN crm_library_kol.workbook_tier IS '客户达人层级原值（超出现有分级时）';
COMMENT ON COLUMN crm_library_kol.workbook_age IS '客户年龄段原值（超出现有年龄段时）';
COMMENT ON COLUMN crm_library_kol.workbook_categories IS '客户内容垂类原值（包含未配置的类别时）';
COMMENT ON COLUMN crm_library_kol.workbook_outreach IS '客户建联状态原值（超出现有状态时）';
