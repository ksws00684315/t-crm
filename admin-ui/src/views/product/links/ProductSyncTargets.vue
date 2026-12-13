<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import { listProductSyncTargets, type ProductSyncTarget } from "@/api/product/product-update-log";
import DataTable, { type DataColumn } from "@/components/DataTable.vue";
import CopyText from "@/components/CopyText.vue";
import { formatInstant } from "@/utils/format";
import { notifyError } from "@/utils/notify";

const props = defineProps<{ taskId: string }>();
const { t } = useI18n();
const page = ref(1);
const size = 10;
const rows = ref<ProductSyncTarget[]>([]);
const total = ref(0);
const loading = ref(false);
const failed = ref(false);

async function load(next = page.value) {
  if (loading.value) return;
  loading.value = true;
  failed.value = false;
  page.value = next;
  try {
    const result = await listProductSyncTargets(props.taskId, next, size);
    rows.value = result.items;
    total.value = Number(result.total);
  } catch (error) {
    failed.value = true;
    rows.value = [];
    total.value = 0;
    notifyError(error);
  } finally {
    loading.value = false;
  }
}

onMounted(() => void load());

function translate(group: string, value: string) {
  const key = `productLinks.${group}.${value}`;
  const label = t(key);
  return label === key ? value : label;
}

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
  <div class="sync-targets">
    <h3>{{ t("productLinks.syncTargetResults") }}</h3>
    <DataTable
      plain
      :fixed-columns="false"
      :table-id="`product-sync-targets-${taskId}`"
      :columns="targetColumns"
      :rows="rows"
      :page="page"
      :size="size"
      :page-sizes="[size]"
      :total="total"
      :loading="loading"
      :failed="failed"
      @update:page="load"
      @retry="load()"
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
  </div>
</template>

<style scoped>
.sync-targets {
  position: sticky;
  left: 0;
  box-sizing: border-box;
  max-inline-size: calc(100cqi - 2rem);
  padding: 12px;
}
h3 {
  margin: 0 0 8px;
  font-size: var(--tcrm-font-size-body);
}
</style>
