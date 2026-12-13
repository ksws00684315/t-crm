<script setup lang="ts">
import { ElMessage } from "element-plus";
import { computed, onMounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import {
  listProductUpdates,
  listProductSyncTasks,
  listProductSyncTargets,
  manuallySyncProduct,
  type ProductUpdateEntry,
  type ProductSyncTask,
  type ProductSyncTarget
} from "@/api/product/product-update-log";
import { getSourceProduct, refreshSourceProduct } from "@/api/product/source-product";
import type { PageResult } from "@/api/types";
import DataTable, { type DataColumn } from "@/components/DataTable.vue";
import CopyText from "@/components/CopyText.vue";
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
const selectedTask = ref<ProductSyncTask>();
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
const targets = useHistory<ProductSyncTarget>(page =>
  listProductSyncTargets(selectedTask.value!.id, page, size)
);

function openTask(task: ProductSyncTask) {
  selectedTask.value = task;
  void targets.load(1);
}

async function reload(reset = false) {
  const id = selectedTask.value?.id;
  await Promise.all([updates.load(reset ? 1 : undefined), jobs.load(reset ? 1 : undefined)]);
  const current = jobs.rows.value.find(task => task.id === id) ?? jobs.rows.value[0];
  if (current) openTask(current);
  else selectedTask.value = undefined;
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
    selectedTask.value = undefined;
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
  const key = `productLinks.${map}.${value}`;
  const label = t(key);
  return label === key ? value : label;
}

const updateColumns = computed<DataColumn[]>(() => [
  { key: "updateTime", label: t("productLinks.motherUpdated"), minWidth: 175, align: "left" },
  { key: "origin", label: t("productLinks.updateOrigin"), minWidth: 135 },
  { key: "changedFields", label: t("productLinks.updateContent"), minWidth: 250, align: "left" }
]);
const taskColumns = computed<DataColumn[]>(() => [
  { key: "createTime", label: t("productLinks.createdAt"), minWidth: 170 },
  { key: "triggerType", label: t("productLinks.updateOrigin"), minWidth: 130 },
  { key: "status", label: t("common.status"), minWidth: 108 },
  { key: "outcome", label: t("productLinks.syncOutcome"), minWidth: 220 },
  { key: "actions", label: t("common.actions"), width: 100 }
]);
const targetColumns = computed<DataColumn[]>(() => [
  { key: "targetType", label: t("productLinks.syncTarget"), minWidth: 105 },
  { key: "shopName", label: t("productLinks.syncShop"), minWidth: 140 },
  { key: "weidianItemId", label: t("productLinks.catalogueItemId"), minWidth: 125 },
  { key: "status", label: t("common.status"), minWidth: 100 },
  { key: "finishedAt", label: t("productLinks.syncFinishedAt"), minWidth: 155 },
  { key: "result", label: t("productLinks.syncOutcome"), minWidth: 200, align: "left" }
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
        <template #cell-status="{ row }">{{
          translate("syncStates", (row as ProductSyncTask).status)
        }}</template>
        <template #cell-outcome="{ row }">
          {{
            (row as ProductSyncTask).errorMessage ||
            t("productLinks.syncCounts", {
              success: (row as ProductSyncTask).successCount,
              failed: (row as ProductSyncTask).failCount,
              skipped: (row as ProductSyncTask).skipCount,
              total: (row as ProductSyncTask).totalCount
            })
          }}
        </template>
        <template #cell-actions="{ row }">
          <el-button link type="primary" @click="openTask(row as ProductSyncTask)">{{
            t("productLinks.viewSyncTargets")
          }}</el-button>
        </template>
      </DataTable>
    </el-card>

    <el-card v-if="selectedTask" shadow="never">
      <template #header>
        <h2>{{ t("productLinks.syncTargetResults") }}</h2>
        <span
          >{{ formatInstant(selectedTask.createTime) }} ·
          {{ translate("syncStates", selectedTask.status) }}</span
        >
      </template>
      <DataTable
        plain
        table-id="product-sync-targets"
        :columns="targetColumns"
        :rows="targets.rows.value"
        :page="targets.page.value"
        :size="size"
        :page-sizes="[size]"
        :total="targets.total.value"
        :loading="targets.loading.value"
        :failed="targets.failed.value"
        @update:page="targets.load"
        @retry="targets.load()"
      >
        <template #cell-targetType="{ row }">{{
          translate("syncTargets", (row as ProductSyncTarget).targetType)
        }}</template>
        <template #cell-weidianItemId="{ row }"
          ><CopyText :value="(row as ProductSyncTarget).weidianItemId"
        /></template>
        <template #cell-status="{ row }">{{
          translate("syncStates", (row as ProductSyncTarget).status)
        }}</template>
        <template #cell-finishedAt="{ row }">{{
          formatInstant((row as ProductSyncTarget).finishedAt)
        }}</template>
        <template #cell-result="{ row }">
          {{
            (row as ProductSyncTarget).errorMessage ||
            (row as ProductSyncTarget).remark ||
            translate("syncStates", (row as ProductSyncTarget).status)
          }}
        </template>
      </DataTable>
    </el-card>
  </div>
</template>

<style scoped>
.product-update-log {
  display: grid;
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
header span,
:deep(.el-card__header span) {
  color: var(--tcrm-color-text-secondary);
}
</style>
