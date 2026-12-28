<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useRoute, useRouter } from "vue-router";
import FinancePreviewNotice from "@/components/FinancePreviewNotice.vue";
import FinanceUnavailable from "@/components/FinanceUnavailable.vue";
import {
  downloadWithdrawalVoucher,
  exportWithdrawals,
  getWithdrawal,
  listFinanceTasks
} from "@/api/commission/finance";
import type { FinanceTask, Withdrawal, WithdrawalQuery } from "@/api/commission/finance-types";
import DataTable, { type DataColumn } from "@/components/DataTable.vue";
import ListSearch from "@/components/ListSearch.vue";
import RowActions from "@/components/RowActions.vue";
import CopyText from "@/components/CopyText.vue";
import { useUserStore } from "@/stores/user";
import { formatAmountWithCurrency, formatInstant } from "@/utils/format";
import { financeAbilities, financeApiReady, previewContext } from "@/utils/finance";
import { notifyError } from "@/utils/notify";
import { accessOf } from "@/utils/permission";
import { saveBlob } from "@/utils/download";
import WithdrawalDrawer from "./WithdrawalDrawer.vue";
import ReviewDialog from "./ReviewDialog.vue";
import PaymentDialog from "./PaymentDialog.vue";

/** Creator prepays are handled only on the separate prepay page (decision 2026-10-29, task 80). */
const COMMISSION_TYPE = "COMMISSION" as const;
const WITHDRAWAL_STATUSES = [
  "PENDING_REVIEW",
  "PENDING_PAYMENT",
  "PAID",
  "REJECTED",
  "WITHDRAWN"
] as const;

defineOptions({ name: "WithdrawalTasksPage" });
const { t, locale } = useI18n();
const route = useRoute();
const router = useRouter();
const user = useUserStore();
const abilities = computed(() => financeAbilities(user.user));
const filters = reactive({
  applicationNo: "",
  kolId: "",
  status: route?.query.status === "ACTION_REQUIRED" ? "ACTION_REQUIRED" : ""
});
const rows = ref<FinanceTask[]>([]);
const appliedFilters = ref<WithdrawalQuery>({ ...filters });
const total = ref(0);
const page = ref(1);
const size = ref(20);
const loading = ref(false);
const failed = ref(false);
const selected = ref<Withdrawal | null>(null);
const detailId = ref("");
const viewOpen = ref(false);
const reviewOpen = ref(false);
const paymentOpen = ref(false);
const paidDetail = ref<Withdrawal | null>(null);
const payment = computed(() => paidDetail.value?.payment);
const hasPayAccess = computed(() => accessOf(user.user).can("withdrawal:pay"));

const downloading = ref(false);
watch(hasPayAccess, allowed => {
  if (!allowed) paidDetail.value = null;
});

async function downloadVoucher() {
  const id = payment.value?.voucher;
  if (!id || !hasPayAccess.value || downloading.value) return;
  downloading.value = true;
  try {
    const file = await downloadWithdrawalVoucher(id);
    if (hasPayAccess.value && payment.value?.voucher === id) {
      saveBlob(file.blob, file.fileName || id);
    }
  } catch (error) {
    notifyError(error);
  } finally {
    downloading.value = false;
  }
}

const columns = computed<DataColumn[]>(() =>
  ["applicationNo", "kolIdentity", "requestedAmount", "status", "createdAt", "actions"].map(
    key => ({
      key,
      // `prop` reads the row field for the tooltip (row.amount); the display slot is keyed by
      // `key` so the column keeps its requested-amount wording (task 115 review).
      prop: key === "requestedAmount" ? "amount" : key,
      label: t(`finance.${key}`),
      minWidth:
        key === "actions"
          ? locale.value === "en-US"
            ? 250
            : 170
          : key === "applicationNo"
            ? 175
            : key === "kolIdentity"
              ? 175
              : key === "createdAt"
                ? { "zh-CN": 175, "en-US": 200 }
                : key === "status"
                  ? { "zh-CN": 145, "en-US": 180 }
                  : 145,
      amount: key === "requestedAmount",
      align: key === "applicationNo" || key === "kolIdentity" ? ("left" as const) : undefined
    })
  )
);
const chips = computed(() =>
  Object.entries(filters)
    .filter(([, value]) => value)
    .map(([key, value]) => ({
      key,
      label: t(`finance.${key}`),
      text: key === "status" ? statusLabel(value) : value
    }))
);

async function load() {
  if (!financeApiReady) return;
  loading.value = true;
  failed.value = false;
  try {
    const result = await listFinanceTasks({
      ...filters,
      type: COMMISSION_TYPE,
      page: page.value,
      size: size.value
    });
    appliedFilters.value = { ...filters };
    rows.value = result.items;
    total.value = Number(result.total);
  } catch (error) {
    rows.value = [];
    total.value = 0;
    failed.value = true;
    notifyError(error);
  } finally {
    loading.value = false;
  }
}
function search() {
  page.value = 1;
  void load();
}
function reset() {
  Object.assign(filters, { applicationNo: "", kolId: "", status: "" });
  search();
}
function remove(key: string) {
  if (key in filters) filters[key as keyof typeof filters] = "";
  search();
}
function canReview(row: FinanceTask) {
  return abilities.value.review && row.status === "PENDING_REVIEW";
}
function canPay(row: FinanceTask) {
  return row.status === "PENDING_PAYMENT" && hasPayAccess.value;
}
function processLabel(row: FinanceTask) {
  return row.status === "PENDING_REVIEW" ? t("finance.operationsReview") : t("finance.financePay");
}
function actions(row: FinanceTask) {
  if (!row.id) return [];
  const actionLabel = processLabel(row);
  const action =
    canReview(row) || canPay(row) || (row.status === "PAID" && hasPayAccess.value)
      ? {
          key: "progress",
          testId:
            row.status === "PAID" ? "withdrawal-payment-details" : "withdrawal-progress-action",
          label: actionLabel,
          disabled: row.status === "PENDING_PAYMENT" && row.paused === true,
          tooltip:
            row.status === "PENDING_PAYMENT" && row.paused === true
              ? t("finance.refundPause")
              : undefined,
          onClick: () => void openCommissionAction(row)
        }
      : null;
  return [
    {
      key: "view",
      testId: "withdrawal-view",
      label: t("finance.viewDetails"),
      onClick: () => {
        detailId.value = row.id;
        viewOpen.value = true;
      }
    },
    ...(action ? [action] : [])
  ];
}
async function openCommissionAction(row: FinanceTask) {
  try {
    const detail = await getWithdrawal(row.id);
    if (detail.status === "PAID" && hasPayAccess.value) {
      paidDetail.value = detail;
      return;
    }
    if (detail.status !== row.status || (!canPay(row) && !canReview(row))) {
      await load();
      return;
    }
    selected.value = detail;
    if (row.status === "PENDING_PAYMENT") paymentOpen.value = true;
    else reviewOpen.value = true;
  } catch (error) {
    notifyError(error);
  }
}
async function exportRows() {
  if (!abilities.value.export || appliedFilters.value.status === "ACTION_REQUIRED") return;
  try {
    const file = await exportWithdrawals({ ...appliedFilters.value });
    saveBlob(file.blob, file.fileName ?? "t1023_withdrawals.csv");
  } catch (error) {
    notifyError(error);
  }
}
function reviewSaved() {
  reviewOpen.value = false;
  void load();
}
function statusLabel(status: string) {
  return status === "ACTION_REQUIRED" ? t("workbench.payouts") : t(`finance.${status}`);
}
/**
 * Withdrawal notifications (L-017) jump here with ?withdrawalId=…: open the task drawer. The
 * param is stripped again when the drawer closes, like the prepay page does with its id.
 */
watch(
  () => route.query.withdrawalId,
  id => {
    if (typeof id === "string" && id && abilities.value.view) {
      detailId.value = id;
      viewOpen.value = true;
    }
  },
  { immediate: true }
);
watch(viewOpen, open => {
  if (!open && route.query.withdrawalId) {
    const query = { ...route.query };
    delete query.withdrawalId;
    void router.replace({ query });
  }
});
watch([page, size], load);
watch(
  () => [previewContext.role, previewContext.scenario],
  () => search()
);
watch(
  () => route?.fullPath,
  () => {
    if (route?.name !== "FundPayouts" || route.query.status !== "ACTION_REQUIRED") return;
    Object.assign(filters, { applicationNo: "", kolId: "", status: "ACTION_REQUIRED" });
    search();
  }
);

onMounted(load);
</script>

<template>
  <FinanceUnavailable v-if="!financeApiReady" />
  <div v-else class="tasks-page" data-test="withdrawal-page">
    <FinancePreviewNotice />
    <div class="finance-content">
      <ListSearch :chips="chips" @search="search" @reset="reset" @remove="remove">
        <template #primary>
          <el-form-item :label="t('finance.applicationNo')">
            <el-input v-model="filters.applicationNo" clearable data-test="withdrawal-number" />
          </el-form-item>
          <el-form-item :label="t('finance.kolId')">
            <el-input v-model="filters.kolId" clearable data-test="withdrawal-kol-id" />
          </el-form-item>
          <el-form-item :label="t('finance.status')">
            <el-select
              v-model="filters.status"
              clearable
              class="filter-w-md"
              data-test="withdrawal-status"
            >
              <el-option
                v-if="filters.status === 'ACTION_REQUIRED'"
                :label="t('workbench.payouts')"
                value="ACTION_REQUIRED"
              />
              <el-option
                v-for="status in WITHDRAWAL_STATUSES"
                :key="status"
                :label="statusLabel(status)"
                :value="status"
              />
            </el-select>
          </el-form-item>
        </template>
      </ListSearch>
      <el-alert v-if="failed" :title="t('finance.loadFailed')" type="error" :closable="false" />
      <DataTable
        v-model:page="page"
        v-model:size="size"
        table-id="commission-withdrawals"
        fill-available-height
        :rows="rows"
        :columns="columns"
        :total="total"
        :loading="loading"
        :filter-count="chips.length"
        :exportable="abilities.export && !failed && appliedFilters.status !== 'ACTION_REQUIRED'"
        @refresh="load"
        @clear-filters="reset"
        @export="exportRows"
      >
        <template #cell-applicationNo="{ row }"><CopyText :value="row.applicationNo" /></template>
        <template #cell-kolIdentity="{ row }">
          <div class="creator-name">{{ row.kolName }}</div>
          <small class="creator-id">{{ row.kolCode }}</small>
        </template>
        <template #cell-requestedAmount="{ row }">{{
          formatAmountWithCurrency(row.amount, row.currency)
        }}</template>
        <template #cell-status="{ row }">
          <div class="status">
            <el-tag :type="row.status === 'PAID' ? 'success' : 'info'">
              {{ statusLabel(row.status ?? "UNVERIFIED") }}
            </el-tag>
            <el-tooltip v-if="row.paused" :content="t('finance.refundPause')"
              ><el-tag type="danger">{{ t("finance.paused") }}</el-tag></el-tooltip
            >
          </div>
        </template>
        <template #cell-createdAt="{ row }">{{ formatInstant(row.createdAt) }}</template>
        <template #actions="{ row }"><RowActions :actions="actions(row)" /></template>
      </DataTable>
      <WithdrawalDrawer v-model="viewOpen" :id="detailId" />
      <ReviewDialog v-model="reviewOpen" :withdrawal="selected" @saved="reviewSaved" />
      <el-dialog
        v-if="paidDetail && hasPayAccess"
        :model-value="true"
        :title="t('finance.paymentDetails')"
        width="min(560px, 94vw)"
        @close="paidDetail = null"
      >
        <template #header="{ titleId, titleClass }">
          <h2 :id="titleId" class="detail-heading" :class="titleClass">
            {{ t("finance.paymentDetails") }}
            <CopyText :value="paidDetail.applicationNo" />
          </h2>
        </template>
        <el-descriptions
          v-if="payment"
          :column="1"
          border
          data-test="paid-details"
          class="paid-details"
        >
          <el-descriptions-item :label="t('finance.actualAmount')">{{
            formatAmountWithCurrency(payment.actualAmount, payment.actualCurrency) || "-"
          }}</el-descriptions-item><el-descriptions-item :label="t('finance.writeOff')">{{
            formatAmountWithCurrency(payment.amountCny, "CNY") || "-"
          }}</el-descriptions-item
          ><el-descriptions-item :label="t('finance.method')">{{
            payment.method || "-"
          }}</el-descriptions-item
          ><el-descriptions-item :label="t('finance.paidAt')">{{
            formatInstant(payment.paidAt) || "-"
          }}</el-descriptions-item
          ><el-descriptions-item :label="t('finance.paymentOperator')">{{
            payment.operatorName || "-"
          }}</el-descriptions-item
          ><el-descriptions-item :label="t('finance.conversionNote')">{{
            payment.conversionNote || "-"
          }}</el-descriptions-item
          ><el-descriptions-item :label="t('finance.financeNote')">{{
            payment.financeNote || "-"
          }}</el-descriptions-item>
          <el-descriptions-item :label="t('finance.voucher')">
            <el-button
              v-if="payment.voucher"
              data-test="download-voucher"
              :loading="downloading"
              link
              type="primary"
              @click="downloadVoucher"
              >{{ t("finance.downloadVoucher") }}</el-button
            >
            <span v-else>-</span>
          </el-descriptions-item>
        </el-descriptions>
        <el-empty v-else :description="t('finance.missingPayment')" />
        <template #footer
          ><el-button @click="paidDetail = null">{{ t("finance.close") }}</el-button></template
        >
      </el-dialog>
      <PaymentDialog v-model="paymentOpen" :withdrawal="selected" @saved="load" />
    </div>
  </div>
</template>

<style scoped>
.finance-content {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
  min-width: 0;
  gap: var(--tcrm-space-4);
}
.tasks-page {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  gap: var(--tcrm-space-4);
  min-width: 0;
}
.paid-details {
  overflow-wrap: anywhere;
}
.creator-name {
  color: var(--el-text-color-primary);
  line-height: 1.35;
}
.creator-id {
  color: var(--tcrm-color-text-secondary);
  font-size: var(--tcrm-font-size-help);
  line-height: 1.25;
}
.status {
  display: flex;
  flex-wrap: wrap;
  gap: var(--tcrm-space-1);
  align-items: center;
  justify-content: center;
}
@media (max-width: 767px) {
  .finance-content {
    overflow-y: auto;
  }
  .finance-content > * {
    flex-shrink: 0;
  }
  .finance-content :deep(.data-table:not(.is-fill)) {
    flex: 0 0 auto;
    max-height: none;
  }
}
</style>
