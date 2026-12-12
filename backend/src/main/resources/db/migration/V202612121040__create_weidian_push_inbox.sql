-- Task 175 (ADR-041 §5): inbox for Weidian push messages (public endpoint, no company context yet).

CREATE TABLE crm_weidian_push_inbox (
  id BIGINT NOT NULL,
  tenant_id BIGINT NOT NULL,
  seq VARCHAR(64) NOT NULL,
  source VARCHAR(16) NOT NULL DEFAULT 'PUSH',
  msg_type VARCHAR(64) NOT NULL,
  weidian_shop_id VARCHAR(32) NOT NULL,
  item_id VARCHAR(32),
  change_type SMALLINT,
  payload VARCHAR(4000) NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'received',
  attempts INT NOT NULL DEFAULT 0,
  next_attempt_at TIMESTAMPTZ(3) NOT NULL,
  result_reason VARCHAR(32),
  task_id BIGINT,
  error_message VARCHAR(500),
  received_at TIMESTAMPTZ(3) NOT NULL,
  processed_at TIMESTAMPTZ(3),
  create_time TIMESTAMPTZ(3) NOT NULL,
  update_time TIMESTAMPTZ(3) NOT NULL,
  CONSTRAINT pk_crm_weidian_push_inbox PRIMARY KEY (id),
  CONSTRAINT ck_crm_weidian_push_inbox_id CHECK (id > 0),
  CONSTRAINT ck_crm_weidian_push_inbox_tenant CHECK (tenant_id > 0),
  CONSTRAINT ck_crm_weidian_push_inbox_seq CHECK (char_length(seq) > 0),
  CONSTRAINT ck_crm_weidian_push_inbox_source CHECK (source IN ('PUSH', 'POLL')),
  CONSTRAINT ck_crm_weidian_push_inbox_shop
    CHECK (weidian_shop_id ~ '^[0-9]{1,32}$'),
  CONSTRAINT ck_crm_weidian_push_inbox_item
    CHECK (item_id IS NULL OR item_id ~ '^[0-9]{1,32}$'),
  CONSTRAINT ck_crm_weidian_push_inbox_change_type
    CHECK (change_type IS NULL OR change_type IN (1, 2, 3)),
  CONSTRAINT ck_crm_weidian_push_inbox_status CHECK (status IN
    ('received', 'deferred', 'processing', 'done', 'ignored', 'failed')),
  CONSTRAINT ck_crm_weidian_push_inbox_attempts CHECK (attempts >= 0),
  CONSTRAINT ck_crm_weidian_push_inbox_result_reason CHECK (result_reason IN
    ('NO_RELEVANT_CHANGE', 'COPY_EDITED', 'UNKNOWN_ITEM', 'NOT_SUPPORTED_TYPE',
     'NOT_TRACKED', 'SUPERSEDED'))
);

-- Global uniqueness on purpose (spec 04 §3 exception): the public push endpoint has no company
-- context before the row is deduplicated by seq, so tenant_id cannot be part of this key.
CREATE UNIQUE INDEX uk_crm_weidian_push_inbox_seq
  ON crm_weidian_push_inbox (seq);
CREATE INDEX idx_crm_weidian_push_inbox_status
  ON crm_weidian_push_inbox (status, next_attempt_at, id)
  WHERE status IN ('received', 'deferred', 'processing');
CREATE INDEX idx_crm_weidian_push_inbox_item
  ON crm_weidian_push_inbox (tenant_id, weidian_shop_id, item_id, id DESC);

COMMENT ON TABLE crm_weidian_push_inbox IS '微店消息收件箱（ADR-041）：由系统写入，只带 create_time 与 update_time，不做逻辑删除；消息只当触发信号，保留 30 天后按时间清理。seq 全表唯一是规范 04 第 3 节的例外：推送端点是公开的，写入前还没有公司上下文';
COMMENT ON COLUMN crm_weidian_push_inbox.id IS '正数雪花主键';
COMMENT ON COLUMN crm_weidian_push_inbox.tenant_id IS '所属公司 sys_tenant.id，由 crm_shop.weidian_shop_id 反查；店铺不属于任何公司的消息不落库';
COMMENT ON COLUMN crm_weidian_push_inbox.seq IS '微店消息序列号，重复消息靠它去重；全表唯一（不带 tenant_id，见序列表注释的原因）。轮询兜底时由店铺、商品 ID 与更新时间拼出';
COMMENT ON COLUMN crm_weidian_push_inbox.source IS '来源：PUSH 微店推送 / POLL 轮询（本期只产生 PUSH）';
COMMENT ON COLUMN crm_weidian_push_inbox.msg_type IS '消息类型，如 weidian.item.change';
COMMENT ON COLUMN crm_weidian_push_inbox.weidian_shop_id IS '微店店铺 ID，数字字符串 1～32 位';
COMMENT ON COLUMN crm_weidian_push_inbox.item_id IS '微店商品 ID；只有商品变更消息有值';
COMMENT ON COLUMN crm_weidian_push_inbox.change_type IS '商品变更类型：1 添加 / 2 编辑 / 3 删除；只有商品变更消息有值';
COMMENT ON COLUMN crm_weidian_push_inbox.payload IS '原始消息（≤ 4000 字符），超长截断';
COMMENT ON COLUMN crm_weidian_push_inbox.status IS '处理状态：received 已接收 / deferred 推迟 / processing 处理中 / done 已处理 / ignored 不处理 / failed 处理失败';
COMMENT ON COLUMN crm_weidian_push_inbox.attempts IS '已尝试处理次数，从 0 起';
COMMENT ON COLUMN crm_weidian_push_inbox.next_attempt_at IS '下次可处理时间（UTC）；接收时设为收到时间加防抖窗口';
COMMENT ON COLUMN crm_weidian_push_inbox.result_reason IS 'done 与 ignored 的原因：NO_RELEVANT_CHANGE 同步字段没有变化 / COPY_EDITED 副本被改动 / UNKNOWN_ITEM 不是系统登记的商品 / NOT_SUPPORTED_TYPE 添加或删除 / NOT_TRACKED 源商品还没有基线 / SUPERSEDED 被同一商品更新的消息取代';
COMMENT ON COLUMN crm_weidian_push_inbox.task_id IS '触发出的同步任务 crm_product_sync_task.id；没有任务时为空';
COMMENT ON COLUMN crm_weidian_push_inbox.error_message IS '处理失败原因（中文，≤ 500，不含令牌）';
COMMENT ON COLUMN crm_weidian_push_inbox.received_at IS '收到消息的时间（UTC）';
COMMENT ON COLUMN crm_weidian_push_inbox.processed_at IS '处理完成的时间（UTC）；未处理为空';
COMMENT ON COLUMN crm_weidian_push_inbox.create_time IS '创建时间（UTC）';
COMMENT ON COLUMN crm_weidian_push_inbox.update_time IS '最近更新时间（UTC）；兼作工人的领取租约';
