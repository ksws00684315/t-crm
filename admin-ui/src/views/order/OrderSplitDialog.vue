<script setup lang="ts">
import { ElMessage, ElMessageBox, type FormInstance } from "element-plus";
import { computed, reactive, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useKolSearch } from "@/composables/useKolSearch";
import { getOrderSplit, resplitOrder, splitOrder } from "@/api/order/order";
import type { KolVO, OrderSplitLineVO, OrderSplitVO } from "@/api/types";
import CopyText from "@/components/CopyText.vue";
import DataTable, { type DataColumn } from "@/components/DataTable.vue";
import { formatAmountWithCurrency, formatInstant, formatNameWithCode } from "@/utils/format";
import { notifyError } from "@/utils/notify";

/**
 * Split-order dialog (task 186): assigns every item line of one order family either to a creator
 * (remote search over the company's creators) or to the non-creator target. The preview decides
 * the mode: `SPLIT` families re-split (PUT) after an explicit commission-clawback warning, paid
 * abnormal orders split for the first time (POST). Submission always targets the family's parent
 * id, so the dialog works from a parent row or from any child row.
 */
defineOptions({ name: "OrderSplitDialog" });
const props = defineProps<{ modelValue: boolean; orderId: string | null }>();
const emit = defineEmits<{
  (event: "update:modelValue", value: boolean): void;
  (event: "saved"): void;
}>();
const { t } = useI18n();

/** Sentinel value of the "no creator" option in a line's assignment select. */
const NON_KOL = "__NON_KOL__";

interface KolOption {
  id: string;
  name: string | null;
  code: string | null;
}

const loading = ref(false);
const loadFailed = ref(false);
const preview = ref<OrderSplitVO | null>(null);
const assignments = reactive<Record<string, string>>({});
const reason = ref("");
const kolOptions = ref<KolOption[]>([]);
const lineKolSeeds = ref<KolOption[]>([]);
const { kolOptions: matches, kolSearching, truncated, resetKols, searchKols } = useKolSearch(100);
const saving = ref(false);
const formRef = ref<FormInstance>();

const isResplit = computed(() => preview.value?.attributionStatus === "SPLIT");
const unassignedCount = computed(
  () => (preview.value?.lines ?? []).filter(line => !assignments[line.id]).length
);
watch(
  () => props.modelValue,
  open => {
    if (open) {
      reason.value = "";
      formRef.value?.clearValidate();
      void load();
    }
  },
  { immediate: true }
);

async function load() {
  if (!props.orderId) return;
  loading.value = true;
  loadFailed.value = false;
  preview.value = null;
  for (const key of Object.keys(assignments)) delete assignments[key];
  resetKols();
  kolOptions.value = [];
  lineKolSeeds.value = [];
  try {
    const data = await getOrderSplit(props.orderId);
    preview.value = data;
    for (const line of data.lines) {
      assignments[line.id] = line.kolId ?? "";
      if (line.kolId) {
        seedKol({ id: line.kolId, name: line.kolName, code: line.kolCode });
      }
    }
  } catch (error) {
    loadFailed.value = true;
    notifyError(error);
  } finally {
    loading.value = false;
  }
}

function seedKol(option: KolOption) {
  if (lineKolSeeds.value.some(item => item.id === option.id)) return;
  lineKolSeeds.value.push(option);
  if (!kolOptions.value.some(item => item.id === option.id)) kolOptions.value.push(option);
}

watch(matches, rows => {
  // Only line seeds plus the current keyword batch stay in the dropdown; keeping old
  // search batches here inflated both the option list and the truncation hint count.
  const next = [...lineKolSeeds.value];
  for (const row of rows) {
    const option = toKolOption(row);
    if (!next.some(item => item.id === option.id)) next.push(option);
  }
  kolOptions.value = next;
});

function toKolOption(kol: KolVO): KolOption {
  return { id: kol.id, name: kol.name, code: kol.kolCode };
}

function kolLabel(option: KolOption): string {
  return option.code ? formatNameWithCode(option.name ?? "-", option.code) : (option.name ?? "-");
}

/** Tag for a line already living on a child order, a dash otherwise. */
function currentGroupText(line: OrderSplitLineVO): string {
  if (line.splitSeq != null) return t("order.split.childTag", { seq: line.splitSeq });
  if (line.attributionType === 3) return t("order.split.nonKol");
  if (line.kolName || line.kolCode) {
    return line.kolCode
      ? formatNameWithCode(line.kolName ?? "-", line.kolCode)
      : (line.kolName ?? "-");
  }
  return "-";
}

const lineColumns = computed<DataColumn[]>(() => [
  { key: "product", align: "left", label: t("order.split.lineProduct"), minWidth: 200 },
  { key: "quantity", label: t("order.line.quantity"), width: 64 },
  { key: "payAmount", label: t("order.payAmount"), width: 110, amount: true },
  { key: "current", align: "left", label: t("order.split.currentGroup"), minWidth: 130 },
  { key: "target", align: "left", label: t("order.split.newTarget"), minWidth: 220 }
]);

const childColumns = computed<DataColumn[]>(() => [
  { key: "orderNo", align: "left", label: t("order.split.childOrderNo"), minWidth: 180 },
  { key: "splitSeq", label: t("order.split.splitSeq"), width: 90 },
  { key: "kol", align: "left", label: t("order.split.childCreator"), minWidth: 150 },
  { key: "payAmount", label: t("order.payAmount"), width: 110, amount: true }
]);

function childKolText(child: OrderSplitVO["children"][number]): string {
  if (child.attributionStatus === "NON_KOL" || !child.kolId) return t("order.split.nonKol");
  return child.kolCode
    ? formatNameWithCode(child.kolName ?? "-", child.kolCode)
    : (child.kolName ?? "-");
}

async function save() {
  if (saving.value || !preview.value) return;
  if (!(await formRef.value?.validate().catch(() => false))) return;
  if (unassignedCount.value > 0) {
    ElMessage.warning(t("order.split.targetRequired"));
    return;
  }
  const request = {
    reason: reason.value.trim(),
    items: preview.value.lines.map(line => {
      const picked = assignments[line.id]!;
      return picked === NON_KOL
        ? { orderItemId: line.id, nonKol: true }
        : { orderItemId: line.id, kolId: picked };
    })
  };
  if (isResplit.value) {
    try {
      await ElMessageBox.confirm(t("order.split.resplitConfirm"), t("order.split.title"), {
        type: "warning"
      });
    } catch {
      return;
    }
  }
  saving.value = true;
  try {
    const parentId = preview.value.parentOrderId;
    if (isResplit.value) {
      await resplitOrder(parentId, request);
    } else {
      await splitOrder(parentId, request);
    }
    ElMessage.success(t(isResplit.value ? "order.split.resplitSaved" : "order.split.saved"));
    emit("saved");
    emit("update:modelValue", false);
  } catch (error) {
    notifyError(error);
  } finally {
    saving.value = false;
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="t('order.split.title')"
    width="min(880px, calc(100vw - 24px))"
    :close-on-click-modal="false"
    append-to-body
    @update:model-value="emit('update:modelValue', $event)"
  >
    <div v-loading="loading" class="split-dialog">
      <el-result
        v-if="loadFailed && !preview"
        icon="error"
        :title="t('order.split.loadFailed')"
        data-test="split-load-failed"
      >
        <template #extra>
          <el-button type="primary" data-test="split-retry" @click="load">
            {{ t("table.retry") }}
          </el-button>
        </template>
      </el-result>
      <template v-else-if="preview">
        <el-descriptions :column="2" border data-test="split-preview">
          <el-descriptions-item :label="t('order.split.parentOrder')">
            <CopyText :value="preview.orderNo" />
          </el-descriptions-item>
          <el-descriptions-item :label="t('order.payTime')">{{
            formatInstant(preview.payTime)
          }}</el-descriptions-item>
          <el-descriptions-item :label="t('order.payAmount')">{{
            preview.payAmount == null ? "-" : formatAmountWithCurrency(preview.payAmount)
          }}</el-descriptions-item>
          <el-descriptions-item :label="t('order.orderStatus')">
            <el-tag v-if="isResplit" type="warning" effect="light">{{
              t("order.split.splitTag")
            }}</el-tag>
            <el-tag v-else type="danger" effect="light">{{
              t("order.listStatus.ABNORMAL")
            }}</el-tag>
          </el-descriptions-item>
        </el-descriptions>

        <el-alert
          v-if="isResplit"
          class="split-alert"
          type="warning"
          :closable="false"
          :title="t('order.split.resplitHint')"
          data-test="split-resplit-hint"
        />

        <h3 class="split-section-title">{{ t("order.split.linesTitle") }}</h3>
        <DataTable
          plain
          table-id="order-split-lines"
          data-test="split-lines"
          :rows="preview.lines"
          :columns="lineColumns"
          :total="preview.lines.length"
          :paged="false"
          :fixed-columns="false"
        >
          <template #cell-product="{ row }">
            <div class="split-line-product">
              <span>{{ (row as OrderSplitLineVO).itemName ?? "-" }}</span>
              <span class="split-line-meta">
                {{ t("order.line.itemId") }}: {{ (row as OrderSplitLineVO).weidianItemId }}
                <template v-if="(row as OrderSplitLineVO).skuName">
                  · {{ t("order.line.sku") }}: {{ (row as OrderSplitLineVO).skuName }}
                </template>
              </span>
            </div>
          </template>
          <template #cell-quantity="{ row }">{{
            (row as OrderSplitLineVO).quantity ?? "-"
          }}</template>
          <template #cell-payAmount="{ row }">{{
            (row as OrderSplitLineVO).payAmount == null
              ? "-"
              : formatAmountWithCurrency((row as OrderSplitLineVO).payAmount)
          }}</template>
          <template #cell-current="{ row }">
            <span :data-test="`split-current-${(row as OrderSplitLineVO).id}`">{{
              currentGroupText(row as OrderSplitLineVO)
            }}</span>
          </template>
          <template #cell-target="{ row }">
            <div class="split-target-cell">
              <el-select
                v-model="assignments[(row as OrderSplitLineVO).id]"
                filterable
                remote
                clearable
                :remote-method="searchKols"
                :loading="kolSearching"
                :placeholder="t('order.split.targetPlaceholder')"
                :data-test="`split-target-${(row as OrderSplitLineVO).id}`"
              >
                <el-option
                  v-for="option in kolOptions"
                  :key="option.id"
                  :label="kolLabel(option)"
                  :value="option.id"
                />
                <el-option
                  :label="t('order.split.nonKol')"
                  :value="NON_KOL"
                  data-test="split-target-non-kol"
                />
                <el-option
                  v-if="truncated"
                  :label="t('kol.searchTruncatedHint', { count: kolOptions.length })"
                  :value="''"
                  :disabled="true"
                  data-test="kol-search-truncated"
                />
              </el-select>
            </div>
          </template>
        </DataTable>

        <template v-if="preview.children.length">
          <h3 class="split-section-title">{{ t("order.split.childrenTitle") }}</h3>
          <DataTable
            plain
            table-id="order-split-children"
            data-test="split-children"
            row-key="id"
            :rows="preview.children"
            :columns="childColumns"
            :total="preview.children.length"
            :paged="false"
            :fixed-columns="false"
          >
            <template #cell-orderNo="{ row }">
              <CopyText :value="(row as OrderSplitVO['children'][number]).orderNo" />
            </template>
            <template #cell-splitSeq="{ row }">{{
              (row as OrderSplitVO["children"][number]).splitSeq ?? "-"
            }}</template>
            <template #cell-kol="{ row }">{{
              childKolText(row as OrderSplitVO["children"][number])
            }}</template>
            <template #cell-payAmount="{ row }">{{
              (row as OrderSplitVO["children"][number]).payAmount == null
                ? "-"
                : formatAmountWithCurrency((row as OrderSplitVO["children"][number]).payAmount)
            }}</template>
          </DataTable>
        </template>

        <el-form
          scroll-to-error
          :scroll-into-view-options="{ block: 'center', inline: 'nearest' }"
          ref="formRef"
          class="split-reason-form"
          :model="{ reason }"
          label-position="top"
        >
          <el-form-item :label="t('order.split.reason')" prop="reason">
            <el-input
              v-model="reason"
              type="textarea"
              maxlength="255"
              show-word-limit
              data-test="split-reason"
            />
          </el-form-item>
        </el-form>
      </template>
    </div>
    <template #footer>
      <el-button :disabled="saving" @click="emit('update:modelValue', false)">
        {{ t("common.cancel") }}
      </el-button>
      <el-button
        type="primary"
        :loading="saving"
        :disabled="loadFailed && !preview"
        data-test="split-save"
        @click="save"
      >
        {{ t("common.save") }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.split-dialog {
  min-height: 120px;
}
.split-alert {
  margin-top: var(--tcrm-space-4);
}
.split-section-title {
  margin: var(--tcrm-space-4) 0 var(--tcrm-space-2);
  font-size: var(--tcrm-font-size-body);
  font-weight: 600;
}
.split-line-product {
  display: flex;
  flex-direction: column;
  gap: var(--tcrm-space-1);
  min-width: 0;
}
.split-line-meta {
  color: var(--tcrm-color-text-secondary);
  font-size: var(--tcrm-font-size-help);
  line-height: var(--tcrm-line-height-help);
}
.split-target-cell {
  width: 100%;
}
.split-reason-form {
  margin-top: var(--tcrm-space-4);
}
</style>
