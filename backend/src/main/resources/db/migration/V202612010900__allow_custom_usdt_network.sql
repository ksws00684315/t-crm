ALTER TABLE crm_payout_account
  DROP CONSTRAINT ck_crm_payout_account_network,
  ALTER COLUMN usdt_network TYPE VARCHAR(16),
  ADD CONSTRAINT ck_crm_payout_account_network
    CHECK (usdt_network ~ '^[A-Za-z0-9][A-Za-z0-9 ._-]{0,15}$');

ALTER TABLE crm_prepay ALTER COLUMN payout_network TYPE VARCHAR(16);

COMMENT ON COLUMN crm_payout_account.usdt_network IS '达人填写的 USDT 收款网络，仅 USDT 有值，最多 16 字符';
COMMENT ON COLUMN crm_commission_withdrawal.account_network IS '提现时的 USDT 收款网络快照，PayPal 为空';
