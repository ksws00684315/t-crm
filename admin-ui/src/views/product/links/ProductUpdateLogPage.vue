<script setup lang="ts">
import { ElMessage, ElMessageBox } from "element-plus";
import { computed, onMounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import {
  listSyncHistory,
  manuallySyncProduct,
  retryFailedCopies,
  retrySyncTask,
  type HistoryFilters,
  type SyncHistoryRow
} from "@/api/product/product-update-log";
import { confirmPull } from "./confirmPull";
import { refreshFailure } from "./syncFailure";
import { getSourceProduct, refreshSourceProduct } from "@/api/product/source-product";
import CopyText from "@/components/CopyText.vue";

import ProductSyncTargets from "./ProductSyncTargets.vue";
import { useUserStore } from "@/stores/user";
import { formatInstant } from "@/utils/format";
import { notifyError } from "@/utils/notify";
import { productAbilities } from "@/utils/permission";

defineOptions({ name: "ProductUpdateLogPage" });

const props = defineProps<{ productId: string }>();
const { t } = useI18n();
const user = useUserStore();
const canEdit = computed(() => productAbilities(user.user).canEditProduct);
const product = ref<Awaited<ReturnType<typeof getSourceProduct>>>();
const syncFailure = computed(() => {
  const value = product.value;
  if (value?.syncStatus !== "FAILED") return "";
  return value.lastError?.trim() || t("productLinks.syncFailedNoReason");
});
const action = ref<string | null>(null);
const selected = ref<SyncHistoryRow>();
const showDetails = ref(false);
const resultVersion = ref(0);
const size = 10;

const fields = [
  "name",
  "price",
  "images",
  "stock",
  "skus",
  "offSale",
  "onSale",
  "detail",
  "status",
  "product"
];
const empty: HistoryFilters = { parent: "", child: "", source: "", field: "" };
const filters = ref({ ...empty });
let applied = { ...empty };
const rows = ref<SyncHistoryRow[]>([]);
const total = ref(0);
const page = ref(1);
const loading = ref(false);
const failed = ref(false);
let sequence = 0;

async function reload(next = page.value) {
  const token = ++sequence;
  loading.value = true;
  failed.value = false;
  try {
    const result = await listSyncHistory(applied, next, size);
    if (token !== sequence) return;
    rows.value = result.items;
    total.value = Number(result.total);
    page.value = next;
    resultVersion.value++;
  } catch (error) {
    if (token !== sequence) return;
    failed.value = true;
    notifyError(error);
  } finally {
    if (token === sequence) loading.value = false;
  }
}

function search(reset = false) {
  if (reset) filters.value = { ...empty };
  applied = { ...filters.value };
  return reload(1);
}

async function confirmRetry(taskId: string) {
  const accepted = await ElMessageBox.confirm(
    t("productLinks.retryTaskHint"),
    t("productLinks.retryTask"),
    {
      type: "warning",
      confirmButtonText: t("productLinks.confirmPull"),
      cancelButtonText: t("common.cancel")
    }
  ).then(
    () => true,
    () => false
  );
  if (accepted) await run("task", taskId);
}

async function run(kind: "pull" | "sync" | "retry" | "task", taskId?: string) {
  if (!canEdit.value || action.value || (kind === "retry" && !taskId)) return;
  action.value = taskId ?? kind;
  try {
    if (kind === "pull" && !(await confirmPull(t))) return;
    if (kind === "pull") product.value = await refreshSourceProduct(props.productId);
    else if (kind === "sync") await manuallySyncProduct(props.productId);
    else if (kind === "task" && taskId) await retrySyncTask(taskId);
    else if (taskId) await retryFailedCopies(taskId);
    const failure =
      kind === "pull" ? refreshFailure(product.value) : { failed: false, reason: null };
    if (failure.failed) {
      ElMessage.error(failure.reason || t("productLinks.incomplete"));
    } else {
      ElMessage.success(
        t(kind === "pull" ? "productLinks.pullCompleted" : "productLinks.syncQueued")
      );
    }
    await reload(1);
  } catch (error) {
    notifyError(error);
  } finally {
    action.value = null;
  }
}

onMounted(async () => {
  try {
    product.value = await getSourceProduct(props.productId);
    if (!sequence) {
      filters.value.parent = product.value.weidianItemId;
      await search();
    }
  } catch (error) {
    notifyError(error);
    if (!sequence) await reload();
  }
});

function translate(map: string, value: string) {
  if (!value) return "—";
  const key = `productLinks.${map}.${value}`;
  const label = t(key);
  return label === key ? value : label;
}

function taskStatusType(status: string) {
  switch (status) {
    case "completed":
      return "success";
    case "partial_failed":
    case "conflict":
      return "warning";
    case "failed":
      return "danger";
    default:
      return "info";
  }
}

function openDetails(row: SyncHistoryRow) {
  selected.value = row;
  showDetails.value = true;
}

function rowFailure(row: SyncHistoryRow): string {
  const own = row.failure?.trim() ?? "";
  if (!own || own === syncFailure.value) return "";
  return own;
}

async function refreshPage(): Promise<void> {
  try {
    product.value = await getSourceProduct(props.productId);
  } catch (error) {
    notifyError(error);
  }
  await reload();
}
</script>
<template>
  <div class="product-update-log">
    <el-card shadow="never">
      <header>
        <div>
          <h1>{{ t("productLinks.historyTitle") }}</h1>
          <span v-if="product">{{ product.name }} · {{ product.weidianItemId }}</span>
        </div>
        <el-space wrap>
          <el-button @click="refreshPage">{{ t("productLinks.refreshLog") }}</el-button>
          <template v-if="canEdit && product && applied.parent === product.weidianItemId">
            <el-button :loading="action === 'pull'" :disabled="!!action" @click="run('pull')">{{
              t("productLinks.manualPull")
            }}</el-button>
            <el-button
              type="primary"
              :loading="action === 'sync'"
              :disabled="!!action"
              @click="run('sync')"
              >{{ t("productLinks.manualSync") }}</el-button
            >
          </template>
        </el-space>
      </header>
      <el-form label-position="top" class="filters" @submit.prevent="search()">
        <el-form-item :label="t('productLinks.historyParent')"
          ><el-input v-model.trim="filters.parent" clearable maxlength="32"
        /></el-form-item>
        <el-form-item :label="t('productLinks.historyChild')"
          ><el-input v-model.trim="filters.child" clearable maxlength="32"
        /></el-form-item>
        <el-form-item :label="t('productLinks.historySource')"
          ><el-select v-model="filters.source" clearable :placeholder="t('common.all')">
            <el-option value="WEIDIAN" :label="t('productLinks.weidianSource')" /><el-option
              value="CRM"
              label="CRM" /></el-select
        ></el-form-item>
        <el-form-item :label="t('productLinks.historyType')"
          ><el-select v-model="filters.field" clearable :placeholder="t('common.all')">
            <el-option
              v-for="field in fields"
              :key="field"
              :value="field"
              :label="translate('shortFields', field)" /></el-select
        ></el-form-item>
        <div>
          <el-button type="primary" native-type="submit">{{
            t("common.search")
          }}</el-button><el-button @click="search(true)">{{ t("common.reset") }}</el-button>
        </div>
      </el-form>
    </el-card>
    <el-alert
      v-if="syncFailure"
      type="error"
      :closable="false"
      :title="t('productLinks.syncFailed')"
      :description="syncFailure"
      data-test="update-log-sync-failure"
    />
    <el-card shadow="never" v-loading="loading">
      <el-result v-if="failed" icon="error" :title="t('productLinks.historyFailed')"
        ><template #extra
          ><el-button @click="reload()">{{ t("productLinks.refreshLog") }}</el-button></template
        ></el-result
      >
      <template v-else>
        <el-table :data="rows" :header-cell-style="{ background: 'var(--el-fill-color-light)' }">
          <el-table-column :label="t('productLinks.timeSource')" min-width="170">
            <template #default="{ row }">
              <div>{{ row.updateTime ? formatInstant(row.updateTime) : "—" }}</div>
              <el-tag
                v-if="row.source"
                :type="row.source === 'CRM' ? 'primary' : 'warning'"
                size="small"
                >{{ row.source === "CRM" ? "CRM" : t("productLinks.weidianSource") }}</el-tag
              >
            </template></el-table-column
          >
          <el-table-column :label="t('productLinks.historyProduct')" min-width="190"
            ><template #default="{ row }"
              ><CopyText :value="row.itemId" />
              <div class="title">{{ row.title }}</div></template
            ></el-table-column
          >
          <el-table-column :label="t('productLinks.historyFields')" min-width="115"
            ><template #default="{ row }">
              <div v-if="row.changedFields" class="tags">
                <el-tag
                  v-for="key in row.changedFields.split(',')"
                  :key="key"
                  type="info"
                  size="small"
                  >{{ translate("shortFields", key) }}</el-tag
                >
              </div>
              <span v-else>—</span>
            </template></el-table-column
          >
          <el-table-column :label="t('productLinks.historyCount')" width="110" align="center"
            ><template #default="{ row }">{{
              row.taskId ? row.totalCount : "—"
            }}</template></el-table-column
          >
          <el-table-column :label="t('productLinks.historyResult')" min-width="230"
            ><template #default="{ row }">
              <template v-if="row.taskId">
                <div class="tags">
                  <el-tag :type="taskStatusType(row.status)">{{
                    translate("syncStates", row.status)
                  }}</el-tag>
                  <el-tag type="success">{{
                    t("copyJob.success", { n: row.successCount })
                  }}</el-tag>
                  <el-tag :type="row.failCount ? 'danger' : 'info'">{{
                    t("copyJob.fail", { n: row.failCount })
                  }}</el-tag>
                  <el-tag type="info">{{
                    t("productLinks.syncSkippedCount", { n: row.skipCount })
                  }}</el-tag>
                </div> </template
              ><span v-else>{{
                syncFailure ? t("productLinks.syncFailedNoTask") : t("productLinks.noTask")
              }}</span>
            </template></el-table-column
          >
          <el-table-column :label="t('productLinks.historyReason')" min-width="160"
            ><template #default="{ row }"
              ><span v-if="rowFailure(row)" class="error">{{ rowFailure(row) }}</span
              ><span
                v-else-if="!syncFailure && row.taskId && (row.failCount || row.status === 'failed')"
                class="error"
                >{{ t("productLinks.noReason") }}</span
              ><span v-else>—</span></template
            ></el-table-column
          >
          <el-table-column :label="t('common.actions')" width="174" fixed="right" align="center"
            ><template #default="{ row }">
              <el-button
                v-if="
                  canEdit &&
                  row.taskId &&
                  row.failCount > 0 &&
                  ['failed', 'partial_failed'].includes(row.status)
                "
                class="detail-link"
                link
                type="danger"
                :loading="action === row.taskId"
                :disabled="!!action"
                @click="run('retry', row.taskId)"
              >
                {{ t("productLinks.retryFailedCopies") }}
              </el-button>
              <el-button
                v-if="canEdit && row.taskId && row.status === 'failed' && !row.failCount"
                class="detail-link"
                link
                type="danger"
                :disabled="!!action"
                :loading="action === row.taskId"
                @click="confirmRetry(row.taskId)"
              >
                {{ t("productLinks.retryTask") }}
              </el-button>
              <el-button class="detail-link" link type="primary" @click="openDetails(row)">{{
                t("productLinks.viewSyncTargets")
              }}</el-button></template
            ></el-table-column
          >
        </el-table>
        <el-pagination
          v-if="total"
          :current-page="page"
          :page-size="size"
          :total="total"
          layout="total, prev, pager, next"
          @current-change="reload"
        />
      </template>
    </el-card>
    <el-drawer
      v-model="showDetails"
      direction="rtl"
      size="min(940px, 100vw)"
      destroy-on-close
      :title="t('productLinks.drawerTitle')"
    >
      <template #header
        ><div v-if="selected">
          <h2>{{ t("productLinks.drawerTitle") }}</h2>
          <span
            >{{ t("productLinks.historyParent") }} {{ selected.itemId }} ·
            {{ selected.title }}</span
          >
        </div></template
      >
      <ProductSyncTargets
        v-if="selected"
        :key="[selected.productId, selected.revision, selected.taskId, resultVersion].join('-')"
        :entry="selected"
      />
    </el-drawer>
  </div>
</template>

<style scoped>
.product-update-log {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  align-content: start;
  container-type: inline-size;
  gap: 16px;
  min-width: 0;
}
header {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
}
h1 {
  margin: 0 0 6px;
  font-size: var(--tcrm-font-size-title);
}
header span,
.title {
  color: var(--el-text-color-secondary);
}
.filters {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr)) auto;
  align-items: end;
  gap: 16px;
  border-top: 1px solid var(--el-border-color-lighter);
  padding-top: 16px;
  margin-top: 16px;
}
#app .product-update-log .detail-link {
  font-weight: 400;
}
.filters .el-form-item {
  margin: 0;
}
.tags {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}
.title,
.error {
  overflow-wrap: anywhere;
}
.error {
  color: var(--el-color-danger);
}
.el-pagination {
  justify-content: flex-end;
  margin-top: 16px;
  flex-wrap: wrap;
}
@container (max-width:900px) {
  .filters {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>
