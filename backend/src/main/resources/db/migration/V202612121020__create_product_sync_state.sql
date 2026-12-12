-- Task 175 (ADR-041 §2/§3): per-source-product sync baseline, revisions and status.

CREATE TABLE crm_product_sync_state (
  id BIGINT NOT NULL,
  tenant_id BIGINT NOT NULL,
  product_id BIGINT NOT NULL,
  revision BIGINT NOT NULL,
  source_synced_revision BIGINT NOT NULL,
  copy_synced_revision BIGINT NOT NULL,
  remote_snapshot JSONB,
  sync_status VARCHAR(16) NOT NULL,
  copy_total INT NOT NULL DEFAULT 0,
  copy_failed INT NOT NULL DEFAULT 0,
  last_task_id BIGINT,
  last_synced_at TIMESTAMPTZ(3),
  last_error VARCHAR(500),
  create_by BIGINT,
  create_time TIMESTAMPTZ(3) NOT NULL,
  update_by BIGINT,
  update_time TIMESTAMPTZ(3) NOT NULL,
  is_deleted BOOLEAN NOT NULL DEFAULT FALSE,
  CONSTRAINT pk_crm_product_sync_state PRIMARY KEY (id),
  CONSTRAINT ck_crm_product_sync_state_id CHECK (id > 0),
  CONSTRAINT ck_crm_product_sync_state_tenant CHECK (tenant_id > 0),
  CONSTRAINT ck_crm_product_sync_state_product CHECK (product_id > 0),
  CONSTRAINT ck_crm_product_sync_state_revision CHECK (revision >= 0),
  CONSTRAINT ck_crm_product_sync_state_source_synced CHECK (source_synced_revision >= 0),
  CONSTRAINT ck_crm_product_sync_state_copy_synced CHECK (copy_synced_revision >= 0),
  CONSTRAINT ck_crm_product_sync_state_snapshot
    CHECK (remote_snapshot IS NULL OR jsonb_typeof(remote_snapshot) = 'object'),
  CONSTRAINT ck_crm_product_sync_state_status CHECK (sync_status IN
    ('SYNCED', 'PENDING', 'SYNCING', 'PARTIAL_FAILED', 'FAILED', 'CONFLICT')),
  CONSTRAINT ck_crm_product_sync_state_copy_total CHECK (copy_total >= 0),
  CONSTRAINT ck_crm_product_sync_state_copy_failed CHECK (copy_failed >= 0)
);

CREATE UNIQUE INDEX uk_crm_product_sync_state_product
  ON crm_product_sync_state (product_id);
CREATE INDEX idx_crm_product_sync_state_status
  ON crm_product_sync_state (tenant_id, sync_status);

COMMENT ON TABLE crm_product_sync_state IS '源商品同步状态（ADR-041）：每个源商品最多一行，在该商品首次从微店刷新时生成；收到变更推送不会生成这一行；逻辑删除';
COMMENT ON COLUMN crm_product_sync_state.id IS '正数雪花主键';
COMMENT ON COLUMN crm_product_sync_state.tenant_id IS '所属公司 sys_tenant.id';
COMMENT ON COLUMN crm_product_sync_state.product_id IS '源商品 crm_product.id；全表唯一';
COMMENT ON COLUMN crm_product_sync_state.revision IS '同步字段的修订号：系统内每改一次、每次从微店刷新都加 1；编辑接口以它做乐观锁';
COMMENT ON COLUMN crm_product_sync_state.source_synced_revision IS '已成功推送到微店源商品的修订号';
COMMENT ON COLUMN crm_product_sync_state.copy_synced_revision IS '已成功推送到全部有效副本的修订号';
COMMENT ON COLUMN crm_product_sync_state.remote_snapshot IS '微店源商品同步字段最近一次确认的值（JSONB 对象），是冲突检测的基线；空表示尚未从微店刷新，此时不能编辑、上下架或手动同步';
COMMENT ON COLUMN crm_product_sync_state.sync_status IS '同步状态：SYNCED 已同步 / PENDING 有未推送的修改 / SYNCING 有未结束的任务 / PARTIAL_FAILED 源商品已同步但有副本失败 / FAILED 源商品没有同步成功 / CONFLICT 冲突待处理；没有本行的源商品在接口里显示 NOT_TRACKED';
COMMENT ON COLUMN crm_product_sync_state.copy_total IS '有效副本数';
COMMENT ON COLUMN crm_product_sync_state.copy_failed IS '最近一次任务失败的副本数';
COMMENT ON COLUMN crm_product_sync_state.last_task_id IS '最近一次同步任务 crm_product_sync_task.id；空表示还没有任务';
COMMENT ON COLUMN crm_product_sync_state.last_synced_at IS '最近一次全部同步成功的时间（UTC）；空表示还没有成功过';
COMMENT ON COLUMN crm_product_sync_state.last_error IS '最近一次失败的原因（中文，≤ 500，不含令牌）；空表示没有失败';
COMMENT ON COLUMN crm_product_sync_state.create_by IS '创建人 ID；系统操作为空';
COMMENT ON COLUMN crm_product_sync_state.create_time IS '创建时间（UTC）';
COMMENT ON COLUMN crm_product_sync_state.update_by IS '修改人 ID；系统操作为空';
COMMENT ON COLUMN crm_product_sync_state.update_time IS '修改时间（UTC）';
COMMENT ON COLUMN crm_product_sync_state.is_deleted IS '逻辑删除：false 有效、true 已删除';
