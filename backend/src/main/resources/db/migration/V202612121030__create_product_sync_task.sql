-- Task 175 (ADR-041 §2/§3): one sync task per round and one detail row per target item.

CREATE TABLE crm_product_sync_task (
  id BIGINT NOT NULL,
  tenant_id BIGINT NOT NULL,
  product_id BIGINT NOT NULL,
  trigger_type VARCHAR(16) NOT NULL,
  based_on_revision BIGINT NOT NULL,
  include_source BOOLEAN NOT NULL DEFAULT FALSE,
  status VARCHAR(16) NOT NULL,
  total_count INT NOT NULL,
  success_count INT NOT NULL DEFAULT 0,
  fail_count INT NOT NULL DEFAULT 0,
  skip_count INT NOT NULL DEFAULT 0,
  create_by BIGINT,
  create_time TIMESTAMPTZ(3) NOT NULL,
  update_time TIMESTAMPTZ(3) NOT NULL,
  started_at TIMESTAMPTZ(3),
  finished_at TIMESTAMPTZ(3),
  error_message VARCHAR(500),
  CONSTRAINT pk_crm_product_sync_task PRIMARY KEY (id),
  CONSTRAINT ck_crm_product_sync_task_id CHECK (id > 0),
  CONSTRAINT ck_crm_product_sync_task_tenant CHECK (tenant_id > 0),
  CONSTRAINT ck_crm_product_sync_task_product CHECK (product_id > 0),
  CONSTRAINT ck_crm_product_sync_task_revision CHECK (based_on_revision >= 0),
  CONSTRAINT ck_crm_product_sync_task_trigger CHECK (trigger_type IN
    ('SYSTEM_EDIT', 'WEIDIAN_CHANGE', 'REFRESH', 'MANUAL')),
  CONSTRAINT ck_crm_product_sync_task_status CHECK (status IN
    ('pending', 'processing', 'completed', 'partial_failed', 'failed', 'conflict')),
  CONSTRAINT ck_crm_product_sync_task_total CHECK (total_count >= 0),
  CONSTRAINT ck_crm_product_sync_task_success
    CHECK (success_count >= 0 AND success_count <= total_count),
  CONSTRAINT ck_crm_product_sync_task_fail CHECK (fail_count >= 0 AND fail_count <= total_count),
  CONSTRAINT ck_crm_product_sync_task_skip CHECK (skip_count >= 0 AND skip_count <= total_count)
);

-- At most one unfinished task per source product (ADR-041 §3); finished tasks are history.
CREATE UNIQUE INDEX uk_crm_product_sync_task_active
  ON crm_product_sync_task (tenant_id, product_id)
  WHERE status IN ('pending', 'processing');
CREATE INDEX idx_crm_product_sync_task_product
  ON crm_product_sync_task (tenant_id, product_id, id DESC);

COMMENT ON TABLE crm_product_sync_task IS '源商品同步任务（ADR-041）：由系统写入，只带 create_by（触发人，系统触发为空）与 create_time、update_time，不做逻辑删除；任务是过程记录，保留 180 天后按时间清理';
COMMENT ON COLUMN crm_product_sync_task.id IS '正数雪花主键';
COMMENT ON COLUMN crm_product_sync_task.tenant_id IS '所属公司 sys_tenant.id';
COMMENT ON COLUMN crm_product_sync_task.product_id IS '源商品 crm_product.id';
COMMENT ON COLUMN crm_product_sync_task.trigger_type IS '触发类型：SYSTEM_EDIT 系统内修改 / WEIDIAN_CHANGE 微店内修改 / REFRESH 从微店刷新 / MANUAL 手动同步或重试';
COMMENT ON COLUMN crm_product_sync_task.based_on_revision IS '建任务时源商品的修订号';
COMMENT ON COLUMN crm_product_sync_task.include_source IS '是否包含微店源商品的明细（true 含，false 只同步副本）';
COMMENT ON COLUMN crm_product_sync_task.status IS '任务状态：pending 待处理 / processing 处理中 / completed 已完成 / partial_failed 部分失败 / failed 失败 / conflict 检测到双向冲突等待运营选择';
COMMENT ON COLUMN crm_product_sync_task.total_count IS '明细条数';
COMMENT ON COLUMN crm_product_sync_task.success_count IS '成功条数';
COMMENT ON COLUMN crm_product_sync_task.fail_count IS '失败条数';
COMMENT ON COLUMN crm_product_sync_task.skip_count IS '跳过条数（源商品没有同步成功时副本明细置 skipped）';
COMMENT ON COLUMN crm_product_sync_task.create_by IS '触发人 ID；系统触发为空';
COMMENT ON COLUMN crm_product_sync_task.create_time IS '创建时间（UTC）';
COMMENT ON COLUMN crm_product_sync_task.update_time IS '最近更新时间（UTC）';
COMMENT ON COLUMN crm_product_sync_task.started_at IS '开始处理时间（UTC）；空表示尚未处理';
COMMENT ON COLUMN crm_product_sync_task.finished_at IS '进入终态的时间（UTC）；未结束为空';
COMMENT ON COLUMN crm_product_sync_task.error_message IS '任务级错误原因（中文，≤ 500，不含令牌）';

CREATE TABLE crm_product_sync_task_item (
  id BIGINT NOT NULL,
  tenant_id BIGINT NOT NULL,
  task_id BIGINT NOT NULL,
  product_id BIGINT NOT NULL,
  target_type VARCHAR(16) NOT NULL,
  kol_item_id BIGINT,
  kol_id BIGINT,
  shop_id BIGINT NOT NULL,
  weidian_item_id VARCHAR(32) NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'pending',
  attempts INT NOT NULL DEFAULT 0,
  next_attempt_at TIMESTAMPTZ(3) NOT NULL,
  pushed_revision BIGINT,
  remote_snapshot JSONB,
  error_message VARCHAR(500),
  remark VARCHAR(500),
  started_at TIMESTAMPTZ(3),
  finished_at TIMESTAMPTZ(3),
  create_time TIMESTAMPTZ(3) NOT NULL,
  update_time TIMESTAMPTZ(3) NOT NULL,
  CONSTRAINT pk_crm_product_sync_task_item PRIMARY KEY (id),
  CONSTRAINT ck_crm_product_sync_task_item_id CHECK (id > 0),
  CONSTRAINT ck_crm_product_sync_task_item_tenant CHECK (tenant_id > 0),
  CONSTRAINT ck_crm_product_sync_task_item_task CHECK (task_id > 0),
  CONSTRAINT ck_crm_product_sync_task_item_product CHECK (product_id > 0),
  CONSTRAINT ck_crm_product_sync_task_item_shop CHECK (shop_id > 0),
  CONSTRAINT ck_crm_product_sync_task_item_weidian_id
    CHECK (weidian_item_id ~ '^[0-9]{1,32}$'),
  CONSTRAINT ck_crm_product_sync_task_item_target_type CHECK (target_type IN ('SOURCE', 'COPY')),
  CONSTRAINT ck_crm_product_sync_task_item_target CHECK (
    (target_type = 'SOURCE' AND kol_item_id IS NULL AND kol_id IS NULL)
    OR (target_type = 'COPY' AND kol_item_id IS NOT NULL AND kol_id IS NOT NULL)),
  CONSTRAINT ck_crm_product_sync_task_item_status CHECK (status IN
    ('pending', 'processing', 'success', 'failed', 'skipped')),
  CONSTRAINT ck_crm_product_sync_task_item_attempts CHECK (attempts >= 0),
  CONSTRAINT ck_crm_product_sync_task_item_pushed_revision
    CHECK (pushed_revision IS NULL OR pushed_revision >= 0),
  CONSTRAINT ck_crm_product_sync_task_item_snapshot
    CHECK (remote_snapshot IS NULL OR jsonb_typeof(remote_snapshot) = 'object')
);

CREATE UNIQUE INDEX uk_crm_product_sync_task_item_target
  ON crm_product_sync_task_item (task_id, target_type, weidian_item_id);
CREATE INDEX idx_crm_product_sync_task_item_status
  ON crm_product_sync_task_item (status, next_attempt_at, id)
  WHERE status IN ('pending', 'processing');
CREATE INDEX idx_crm_product_sync_task_item_kol_item
  ON crm_product_sync_task_item (tenant_id, kol_item_id, id DESC)
  WHERE kol_item_id IS NOT NULL;

COMMENT ON TABLE crm_product_sync_task_item IS '源商品同步明细（ADR-041）：由系统写入，只带 create_time 与 update_time，不做逻辑删除；update_time 兼作工人的领取租约（做法同 crm_kol_cleanup_item），保留 180 天后清理';
COMMENT ON COLUMN crm_product_sync_task_item.id IS '正数雪花主键';
COMMENT ON COLUMN crm_product_sync_task_item.tenant_id IS '所属公司 sys_tenant.id';
COMMENT ON COLUMN crm_product_sync_task_item.task_id IS '所属任务 crm_product_sync_task.id';
COMMENT ON COLUMN crm_product_sync_task_item.product_id IS '源商品 crm_product.id';
COMMENT ON COLUMN crm_product_sync_task_item.target_type IS '目标类型：SOURCE 微店源商品 / COPY 副本';
COMMENT ON COLUMN crm_product_sync_task_item.kol_item_id IS '副本的对应关系 crm_kol_item.id；源商品为空';
COMMENT ON COLUMN crm_product_sync_task_item.kol_id IS '副本的达人 crm_kol.id；源商品为空';
COMMENT ON COLUMN crm_product_sync_task_item.shop_id IS '目标商品所在店铺 crm_shop.id';
COMMENT ON COLUMN crm_product_sync_task_item.weidian_item_id IS '目标商品的微店商品 ID，数字字符串 1～32 位';
COMMENT ON COLUMN crm_product_sync_task_item.status IS '明细状态：pending 待处理 / processing 处理中 / success 成功 / failed 失败 / skipped 源商品没有成功、这条没有处理';
COMMENT ON COLUMN crm_product_sync_task_item.attempts IS '已尝试次数，从 0 起';
COMMENT ON COLUMN crm_product_sync_task_item.next_attempt_at IS '下次可处理时间（UTC）';
COMMENT ON COLUMN crm_product_sync_task_item.pushed_revision IS '成功时推送的修订号';
COMMENT ON COLUMN crm_product_sync_task_item.remote_snapshot IS '冲突时微店源商品的当前值（JSONB 对象），只有源商品明细使用';
COMMENT ON COLUMN crm_product_sync_task_item.error_message IS '失败原因（中文，≤ 500，不含令牌）';
COMMENT ON COLUMN crm_product_sync_task_item.remark IS '备注（≤ 500，可空）：成功但有需要排查的情况时写说明，例如副本上无法对应的型号';
COMMENT ON COLUMN crm_product_sync_task_item.started_at IS '开始处理时间（UTC）；空表示尚未处理';
COMMENT ON COLUMN crm_product_sync_task_item.finished_at IS '进入终态的时间（UTC）；未结束为空';
COMMENT ON COLUMN crm_product_sync_task_item.create_time IS '创建时间（UTC）';
COMMENT ON COLUMN crm_product_sync_task_item.update_time IS '最近更新时间（UTC）；兼作工人的领取租约';
