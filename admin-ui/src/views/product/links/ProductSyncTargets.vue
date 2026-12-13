<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import { listProductSyncTargets, type ProductSyncTarget } from "@/api/product/product-update-log";
import DataTable, { type DataColumn } from "@/components/DataTable.vue";
import CopyText from "@/components/CopyText.vue";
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
  if (!value) return "—";
  const key = `productLinks.${group}.${value}`;
  const label = t(key);
  return label === key ? value : label;
}

const targetColumns = computed<DataColumn[]>(() => [
  { key: "weidianItemId", label: t("productLinks.childItemId"), minWidth: 130 },
  { key: "shopName", label: t("productLinks.childShop"), minWidth: 130 },
  { key: "result", label: t("productLinks.syncOutcome"), minWidth: 145 }
]);
</script>

<template>
  <div class="sync-targets">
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
      <template #cell-weidianItemId="{ row }">
        <CopyText :value="(row as ProductSyncTarget).weidianItemId" />
      </template>
      <template #cell-result="{ row }">
        <el-tooltip
          :disabled="!(row as ProductSyncTarget).errorMessage && !(row as ProductSyncTarget).remark"
          :content="
            (row as ProductSyncTarget).errorMessage ?? (row as ProductSyncTarget).remark ?? ''
          "
        >
          <el-tag
            :type="
              (row as ProductSyncTarget).status === 'success'
                ? 'success'
                : (row as ProductSyncTarget).status === 'failed'
                  ? 'danger'
                  : 'info'
            "
          >
            {{ translate("syncStates", (row as ProductSyncTarget).status) }}
          </el-tag>
        </el-tooltip>
      </template>
    </DataTable>
  </div>
</template>

<style scoped>
.sync-targets :deep(.data-table.is-plain) {
  max-height: none;
  min-width: 0;
}
.sync-targets :deep(.data-table__body) {
  flex: 0 0 auto;
}
.sync-targets :deep(.data-table__pager) {
  flex-wrap: wrap;
}
</style>
