ALTER TABLE crm_mother_target ADD COLUMN origin varchar(16) NOT NULL DEFAULT '待确认';
COMMENT ON COLUMN crm_mother_target.origin IS '登记时的复制关系证据，历史关联需另核验来源';
