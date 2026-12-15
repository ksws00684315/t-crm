ALTER TABLE crm_kol
  ADD COLUMN referrer VARCHAR(64),
  ADD COLUMN referrer_commission VARCHAR(64);

COMMENT ON COLUMN crm_kol.referrer IS '商务手填的推荐人，仅作记录';
COMMENT ON COLUMN crm_kol.referrer_commission IS '商务手填的推荐人佣金说明，不参与结算';
