<script setup lang="ts">
import { ElMessage } from "element-plus";
import { computed, onMounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import {
  listProductUpdates,
  listProductSyncTasks,
  manuallySyncProduct,
  type ProductUpdateEntry,
  type ProductSyncTask
} from "@/api/product/product-update-log";
import { getSourceProduct, refreshSourceProduct } from "@/api/product/source-product";
import type { PageResult } from "@/api/types";
import DataTable, { type DataColumn } from "@/components/DataTable.vue";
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
const action = ref<"pull" | "sync" | null>(null);
const detailTaskId = ref<string>();
const showDetails = ref(false);
const resultVersion = ref(0);
const size = 10;

function useHistory<T>(request: (page: number) => Promise<PageResult<T>>) {
  const page = ref(1);
  const rows = ref<T[]>([]);
  const total = ref(0);
  const loading = ref(false);
  const failed = ref(false);
  let sequence = 0;

  async function load(next = page.value) {
    const requestId = ++sequence;
    page.value = next;
    loading.value = true;
    failed.value = false;
    try {
      const result = await request(next);
      if (requestId !== sequence) return;
      rows.value = result.items;
      total.value = Number(result.total);
    } catch (error) {
      if (requestId !== sequence) return;
      rows.value = [];
      total.value = 0;
      failed.value = true;
      notifyError(error);
    } finally {
      if (requestId === sequence) loading.value = false;
    }
  }

  return { page, rows, total, loading, failed, load };
}

const updates = useHistory<ProductUpdateEntry>(page =>
  listProductUpdates(props.productId, page, size)
);
const jobs = useHistory<ProductSyncTask>(page => listProductSyncTasks(props.productId, page, size));
async function reload(reset = false) {
  await Promise.all([updates.load(reset ? 1 : undefined), jobs.load(reset ? 1 : undefined)]);
  resultVersion.value++;
}

async function run(kind: "pull" | "sync") {
  if (!canEdit.value || action.value) return;
  action.value = kind;
  try {
    if (kind === "pull") product.value = await refreshSourceProduct(props.productId);
    else await manuallySyncProduct(props.productId);
    ElMessage.success(
      t(kind === "pull" ? "productLinks.pullCompleted" : "productLinks.syncQueued")
    );
    await reload(true);
  } catch (error) {
    notifyError(error);
  } finally {
    action.value = null;
  }
}

onMounted(() => {
  void getSourceProduct(props.productId)
    .then(value => {
      product.value = value;
    })
    .catch(notifyError);
  void reload();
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

function openDetails(task: ProductSyncTask) {
  detailTaskId.value = task.id;
  showDetails.value = true;
}

const updateColumns = computed<DataColumn[]>(() => [
  { key: "updateTime", label: t("productLinks.motherUpdated"), minWidth: 175, align: "left" },
  { key: "origin", label: t("productLinks.updateOrigin"), minWidth: 135 },
  { key: "changedFields", label: t("productLinks.updateContent"), minWidth: 250, align: "left" }
]);
const taskColumns = computed<DataColumn[]>(() => [
  { key: "createTime", label: t("productLinks.createdAt"), minWidth: 175, align: "left" },
  { key: "triggerType", label: t("productLinks.updateOrigin"), minWidth: 130 },
  { key: "status", label: t("common.status"), minWidth: 108 },
  { key: "outcome", label: t("productLinks.syncOutcome"), minWidth: 250 },
  { key: "actions", label: t("common.actions"), width: 110 }
]);
</script>

<template>
  <div class="product-update-log">
    <header>
      <div>
        <h1>{{ t("productLinks.updateLog") }}</h1>
        <span v-if="product">{{ product.name }} · {{ product.weidianItemId }}</span>
      </div>
      <el-space wrap>
        <el-button @click="reload()">{{ t("productLinks.refreshLog") }}</el-button>
        <template v-if="canEdit">
          <el-button :loading="action === 'pull'" :disabled="action != null" @click="run('pull')">
            {{ t("productLinks.manualPull") }}
          </el-button>
          <el-button
            type="primary"
            :loading="action === 'sync'"
            :disabled="action != null"
            @click="run('sync')"
          >
            {{ t("productLinks.manualSync") }}
          </el-button>
        </template>
      </el-space>
    </header>

    <el-card shadow="never">
      <template #header
        ><h2>{{ t("productLinks.motherUpdates") }}</h2></template
      >
      <DataTable
        plain
        table-id="product-update-history"
        row-key="revision"
        :columns="updateColumns"
        :rows="updates.rows.value"
        :page="updates.page.value"
        :size="size"
        :page-sizes="[size]"
        :total="updates.total.value"
        :loading="updates.loading.value"
        :failed="updates.failed.value"
        @update:page="updates.load"
        @retry="updates.load()"
      >
        <template #cell-updateTime="{ row }">{{
          formatInstant((row as ProductUpdateEntry).updateTime)
        }}</template>
        <template #cell-origin="{ row }">{{
          translate("syncOrigins", (row as ProductUpdateEntry).origin)
        }}</template>
        <template #cell-changedFields="{ row }">
          <el-space wrap
            ><el-tag
              v-for="field in (row as ProductUpdateEntry).changedFields"
              :key="field"
              effect="plain"
              >{{ translate("updateFields", field) }}</el-tag
            ></el-space
          >
        </template>
      </DataTable>
    </el-card>

    <el-card shadow="never">
      <template #header
        ><h2>{{ t("productLinks.syncHistory") }}</h2></template
      >
      <DataTable
        plain
        table-id="product-sync-history"
        :fixed-columns="false"
        :columns="taskColumns"
        :rows="jobs.rows.value"
        :page="jobs.page.value"
        :size="size"
        :page-sizes="[size]"
        :total="jobs.total.value"
        :loading="jobs.loading.value"
        :failed="jobs.failed.value"
        @update:page="jobs.load"
        @retry="jobs.load()"
      >
        <template #cell-createTime="{ row }">{{
          formatInstant((row as ProductSyncTask).createTime)
        }}</template>
        <template #cell-triggerType="{ row }">{{
          translate("syncOrigins", (row as ProductSyncTask).triggerType)
        }}</template>
        <template #cell-status="{ row }">
          <el-tag :type="taskStatusType((row as ProductSyncTask).status)">
            {{ translate("syncStates", (row as ProductSyncTask).status) }}
          </el-tag>
        </template>
        <template #cell-outcome="{ row }">
          <span class="task-result">
            <el-tag>{{ t("copyJob.total", { n: (row as ProductSyncTask).totalCount }) }}</el-tag>
            <el-tag type="success">{{
              t("copyJob.success", { n: (row as ProductSyncTask).successCount })
            }}</el-tag>
            <el-tag :type="(row as ProductSyncTask).failCount ? 'danger' : 'info'">{{
              t("copyJob.fail", { n: (row as ProductSyncTask).failCount })
            }}</el-tag>
            <el-tag type="info">{{
              t("productLinks.syncSkippedCount", { n: (row as ProductSyncTask).skipCount })
            }}</el-tag>
          </span>
        </template>
        <template #actions="{ row }">
          <el-button
            v-if="row.id"
            link
            type="primary"
            @click="openDetails(row as ProductSyncTask)"
            >{{ t("productLinks.viewSyncTargets") }}</el-button
          >
        </template>
      </DataTable>
    </el-card>
    <el-dialog
      v-model="showDetails"
      :title="t('productLinks.syncTargetResults')"
      width="min(720px, 94vw)"
      destroy-on-close
    >
      <ProductSyncTargets
        v-if="detailTaskId"
        :key="`${detailTaskId}-${resultVersion}`"
        :task-id="detailTaskId"
      />
    </el-dialog>
  </div>
</template>

<style scoped>
.product-update-log {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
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
h1,
h2 {
  margin: 0;
}
/* Plain tables grow with their page of results. Retain their horizontal table scrollbar. */
.product-update-log :deep(.data-table.is-plain) {
  min-width: 0;
  max-height: none;
}
.product-update-log :deep(.data-table.is-plain > .data-table__body) {
  flex: 0 0 auto;
}
.product-update-log :deep(.data-table__pager) {
  flex-wrap: wrap;
}
.task-result {
  display: inline-flex;
  flex-wrap: wrap;
  gap: 6px;
}
.task-result :deep(.el-tag) {
  flex: none;
}
header span {
  color: var(--tcrm-color-text-secondary);
}
</style>
