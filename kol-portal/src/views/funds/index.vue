<script setup lang="ts">
import { ArrowRight, Plus } from "@element-plus/icons-vue";
import { computed, onMounted, reactive, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useRoute, useRouter } from "vue-router";
import { ElMessage, ElMessageBox, type UploadFile } from "element-plus";
import {
  getFundRecords,
  getFundSummary,
  getWithdrawalAccounts,
  getWithdrawalConditions,
  submitWithdrawal,
  withdrawWithdrawal,
  type FundRecord,
  type FundSummary,
  type WithdrawalAccountOption,
  type WithdrawalConditions
} from "@/api/creator";
import PayoutAccountsPage from "@/views/payout-accounts/index.vue";
import DataTable, { type DataColumn } from "@/components/DataTable.vue";
import AmountText from "@/components/AmountText.vue";
import CopyText from "@/components/CopyText.vue";
import RowActions, { type RowAction } from "@/components/RowActions.vue";
import { uploadQrFile } from "@/api/payout-account";
import { formatInstant } from "@/utils/format";
import { ApiError } from "@/utils/http/error";
import { centsMoney, formatMoney, moneyCents } from "@/utils/money";
import { checkQrFile } from "@/utils/payout-account";
import { randomUuid } from "@/utils/uuid";
import { isNegativeAmount, workspaceFigures } from "@/utils/workspace";

defineOptions({ name: "FundsPage" });
const { t, locale } = useI18n();
const route = useRoute();
const router = useRouter();
const summary = ref<FundSummary | null>(null);
const records = ref<(FundRecord & { rowKey: string })[]>([]);
const accounts = ref<WithdrawalAccountOption[]>([]);
const conditions = ref<WithdrawalConditions | null>(null);
const withdrawalMinimum = ref<string | null>(null);
let pendingConditions: Promise<WithdrawalConditions> | undefined;
const loading = ref(false);
const failure = ref(false);
const page = ref(1);
const size = ref(20);
const total = ref(0);
const applyVisible = ref(false);
const accountsVisible = ref(false);
const accountChoicesVisible = ref(false);
const submitting = ref(false);
const limitsLoading = ref(false);
const qrUploading = ref(false);
const applyError = ref("");
const applyFieldErrors = reactive({ amount: "", qr: "" });
let submittedPayload = "";
let idempotencyKey = "";
const form = reactive({
  amount: "",
  previousId: "",
  payoutAccountId: "",
  note: "",
  type: "PAYPAL" as "PAYPAL" | "USDT",
  account: "",
  holder: "",
  currency: "USD",
  network: "TRC20",
  qrFileId: ""
});
const manualAccount = computed(() => form.payoutAccountId === "manual");
const money = (value: string, currency = "CNY") => formatMoney(value, currency);
const selectedAccount = computed(() =>
  accounts.value.find(account => account.id === form.payoutAccountId)
);
const validManualAccount = computed(() =>
  form.type === "PAYPAL"
    ? /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(form.account.trim()) &&
      Boolean(form.currency && form.holder.trim())
    : /^[A-Za-z0-9]{3,128}$/.test(form.account.trim()) && Boolean(form.network && form.qrFileId)
);
const recipientReady = computed(() =>
  manualAccount.value ? validManualAccount.value : Boolean(selectedAccount.value)
);
const amountCents = computed(() =>
  /^\d+(\.\d{1,2})?$/.test(form.amount.trim()) ? moneyCents(form.amount.trim()) : null
);
const confirmationAmount = computed(() =>
  amountCents.value !== null && amountCents.value > 0n ? money(centsMoney(amountCents.value)) : ""
);
function accountName(account: WithdrawalAccountOption) {
  const method = account.accountType === "PAYPAL" ? "PayPal" : "USDT";
  const recipient = account.maskedAccount || "••••";
  return `${method} · ${recipient}${account.holderName ? ` (${account.holderName})` : ""}`;
}

function selectRecipient(id: string) {
  form.payoutAccountId = id;
  accountChoicesVisible.value = false;
}

watch(
  () => form.type,
  () => {
    form.account = "";
    form.qrFileId = "";
    applyFieldErrors.qr = "";
  }
);

function clearApplyErrors() {
  Object.assign(applyFieldErrors, { amount: "", qr: "" });
}
watch(
  () => form.amount,
  () => {
    applyFieldErrors.amount = "";
  },
  { flush: "sync" }
);
/** Column floors per language (规范 11 §2): long English labels get more room, nothing wraps. */
const columns = computed<DataColumn[]>(() => {
  const zh = locale.value === "zh-CN";
  return [
    { key: "appliedAt", label: t("funds.eventTime"), align: "left", minWidth: 220 },
    { key: "orderNo", label: t("orders.orderNo"), minWidth: 130 },
    {
      key: "applicationNo",
      align: "left" as const,
      label: t("funds.applicationNo"),
      minWidth: 210
    },
    { key: "amount", label: t("funds.amount"), minWidth: 130, amount: true },
    { key: "status", label: t("funds.statusLabel"), minWidth: zh ? 190 : 250 },
    { key: "actions", label: t("common.actions"), width: zh ? 110 : 150 }
  ];
});
const figures = computed(() => (summary.value ? workspaceFigures(summary.value) : null));
type StepKey = "frozen" | "withdrawable" | "withdrawn";
const steps = computed<{ key: StepKey; tone: string; amount: string }[]>(() =>
  figures.value
    ? [
        { key: "withdrawable", tone: "success", amount: figures.value.available },
        { key: "frozen", tone: "warning", amount: figures.value.frozen },
        {
          key: "withdrawn",
          tone: "neutral",
          amount: centsMoney(
            moneyCents(figures.value.commissionPaid) + moneyCents(figures.value.occupied)
          )
        }
      ]
    : []
);
const stepText = {
  frozen: ["funds.stepFrozen", "funds.stepFrozenCaption"],
  withdrawable: ["funds.stepWithdrawable", "funds.stepWithdrawableCaption"],
  withdrawn: ["funds.stepWithdrawn", "funds.stepWithdrawnCaption"]
} as const;
const prepayNote = computed(() => {
  if (!summary.value) return "";
  const deducted = moneyCents(summary.value.prepayDeductionCny);
  const pending = moneyCents(summary.value.prepayOutstandingCny);
  if (deducted === 0n && pending === 0n) return "";
  return t("funds.prepayNote", {
    deducted: money(summary.value.prepayDeductionCny),
    pending: money(summary.value.prepayOutstandingCny)
  });
});
const amountShortfall = computed(() => {
  if (withdrawalMinimum.value === null || !figures.value) return null;
  const minimum = moneyCents(withdrawalMinimum.value);
  const available = moneyCents(figures.value.available);
  if (minimum <= 0n || available >= minimum) return null;
  return {
    minimum: money(centsMoney(minimum)),
    shortfall: money(centsMoney(minimum - available)),
    percent: available <= 0n ? 0 : Number((available * 10000n) / minimum) / 100
  };
});

function loadConditions() {
  pendingConditions ??= getWithdrawalConditions()
    .then(result => {
      withdrawalMinimum.value = result.currency === "CNY" ? result.minimum : null;
      return result;
    })
    .finally(() => {
      pendingConditions = undefined;
    });
  return pendingConditions;
}

async function load() {
  loading.value = true;
  failure.value = false;
  try {
    const [summaryResult, history] = await Promise.all([
      getFundSummary(),
      getFundRecords({ page: page.value, size: size.value }),
      loadConditions().catch(() => {
        withdrawalMinimum.value = null;
      })
    ]);
    summary.value = summaryResult.fundSummary;
    records.value = history.items.map(item => ({ ...item, rowKey: `${item.type}-${item.id}` }));
    total.value = Number(history.total);
  } catch {
    failure.value = true;
  } finally {
    loading.value = false;
  }
}
async function refreshWithdrawalAccounts() {
  if (!applyVisible.value) return;
  try {
    const options = await getWithdrawalAccounts();
    if (!applyVisible.value) return;
    accounts.value = options;
    if (!manualAccount.value && !options.some(account => account.id === form.payoutAccountId)) {
      selectRecipient(options.find(account => account.defaultAccount)?.id ?? "manual");
    }
  } catch {
    // Submission still validates the current selection if the list cannot be refreshed.
  }
}

async function openApply(previousId = "", previousAmount = "") {
  if (limitsLoading.value || submitting.value || qrUploading.value) return;
  applyError.value = "";
  clearApplyErrors();
  conditions.value = null;
  accounts.value = [];
  accountChoicesVisible.value = false;
  applyVisible.value = true;
  limitsLoading.value = true;
  submittedPayload = "";
  idempotencyKey = "";
  Object.assign(form, {
    amount: "",
    previousId,
    payoutAccountId: "",
    note: "",
    type: "PAYPAL",
    account: "",
    holder: "",
    currency: "USD",
    network: "TRC20",
    qrFileId: ""
  });
  try {
    const [limits, options] = await Promise.all([loadConditions(), getWithdrawalAccounts()]);
    conditions.value = limits;
    accounts.value = options;
    selectRecipient(options.find(option => option.defaultAccount)?.id ?? "manual");
    form.previousId = previousId;
    form.amount = previousAmount || limits.available;
  } catch (error) {
    applyError.value = errorMessage(error, "funds.loadFailed");
  } finally {
    limitsLoading.value = false;
  }
}
function errorMessage(error: unknown, fallback: string): string {
  return error instanceof ApiError ? (error.handled ? "" : error.displayMessage) : t(fallback);
}
async function pickQr(uploadFile: UploadFile) {
  const file = uploadFile.raw;
  if (!file) return;
  applyFieldErrors.qr = "";
  const check = checkQrFile(file);
  if (check !== "ok") {
    applyFieldErrors.qr = t(check === "type" ? "errors.FILE_INVALID" : "errors.FILE_TOO_LARGE");
    return;
  }
  form.qrFileId = "";
  qrUploading.value = true;
  try {
    form.qrFileId = (await uploadQrFile(file)).fileId;
  } catch (error) {
    applyFieldErrors.qr = errorMessage(error, "errors.generic");
  } finally {
    qrUploading.value = false;
  }
}
async function submit() {
  if (submitting.value || qrUploading.value || limitsLoading.value || !conditions.value) return;
  applyError.value = "";
  clearApplyErrors();
  const cents = amountCents.value;
  if (cents === null || cents <= 0n || cents < moneyCents(conditions.value.minimum)) {
    applyFieldErrors.amount = t("funds.amountInvalid", {
      minimum: money(conditions.value.minimum)
    });
    return;
  }
  if (cents > moneyCents(conditions.value.available)) {
    applyFieldErrors.amount = t("funds.amountAboveAvailable", {
      available: money(conditions.value.available)
    });
    return;
  }
  if (!recipientReady.value) return;
  if (conditions.value?.canApply === false) {
    applyError.value = conditionBlockMessage.value;
    return;
  }
  submitting.value = true;
  try {
    const payload = {
      amount: centsMoney(cents),
      ...(manualAccount.value
        ? {
            account: {
              type: form.type,
              account: form.account.trim(),
              ...(form.type === "PAYPAL"
                ? { currency: form.currency, holder: form.holder.trim() }
                : { network: form.network, qrFileId: form.qrFileId })
            }
          }
        : { payoutAccountId: form.payoutAccountId }),
      note: form.note,
      ...(form.previousId ? { previousId: form.previousId } : {})
    };
    const fingerprint = JSON.stringify(payload);
    if (submittedPayload !== fingerprint) {
      submittedPayload = fingerprint;
      idempotencyKey = randomUuid();
    }
    await submitWithdrawal({ ...payload, idempotencyKey });
    applyVisible.value = false;
    form.amount = "";
    form.previousId = "";
    form.note = "";
    form.account = "";
    form.holder = "";
    await load();
  } catch (error) {
    applyError.value = errorMessage(error, "funds.submitFailed");
  } finally {
    submitting.value = false;
  }
}
async function cancelWithdrawal(item: { id: string }) {
  try {
    await ElMessageBox.confirm(t("funds.withdrawConfirm"), t("funds.withdrawAction"), {
      type: "warning"
    });
    await withdrawWithdrawal(item.id);
    ElMessage.success(t("funds.withdrawSuccess"));
    await load();
  } catch (error) {
    if (error !== "cancel" && error !== "close") {
      const message = errorMessage(error, "funds.submitFailed");
      if (message) ElMessage.error(message);
    }
  }
}
function pageChanged(value: number) {
  page.value = value;
  void load();
}
function sizeChanged(value: number) {
  size.value = value;
  page.value = 1;
  // DataTable follows this event with update:page(1), which performs the single refresh.
}
function recordType(value: FundRecord["type"]) {
  return value === "SETTLEMENT" ? t("funds.settlement") : t("funds.withdrawal");
}
function recordAmount(row: FundRecord) {
  return money(row.amount, row.currency);
}
function statusLabel(value: string | null | undefined) {
  if (!value) return t("funds.statusUnknown");
  const key = `funds.status.${value}`;
  const label = t(key);
  if (label === key) {
    if (import.meta.env.DEV) console.warn(`[funds] publicStatus without locale entry: ${value}`);
    return t("funds.statusUnknown");
  }
  return label;
}
/** Waiting statuses use the warning colour, paid the success colour, rejected the danger colour. */
function statusType(value: string | null | undefined): "warning" | "success" | "danger" | "info" {
  if (value === "PENDING_REVIEW" || value === "PENDING_PAYMENT") return "warning";
  if (value === "PAID" || value === "AVAILABLE" || value === "SETTLEMENT_WITHDRAWN")
    return "success";
  if (value === "REJECTED" || value === "REFUND_CLAWBACK") return "danger";
  return "info";
}
function canCancel(row: FundRecord) {
  return row.type === "COMMISSION" && row.publicStatus === "PENDING_REVIEW";
}
function canReapply(row: FundRecord) {
  return row.type === "COMMISSION" && row.publicStatus === "REJECTED";
}
function rowActions(row: FundRecord): RowAction[] {
  return [
    {
      key: "cancel",
      label: t("funds.rowWithdraw"),
      type: "danger",
      testId: "cancel-withdrawal",
      hidden: !canCancel(row),
      onClick: () => void cancelWithdrawal(row)
    },
    {
      key: "reapply",
      label: t("funds.resubmit"),
      testId: "resubmit-withdrawal",
      hidden: !canReapply(row),
      onClick: () => void openApply(row.id, row.amount)
    }
  ];
}
function hasActions(row: FundRecord) {
  return canCancel(row) || canReapply(row);
}
const conditionBlockMessage = computed(() => {
  if (conditions.value?.withdrawalFrozen) return t("funds.withdrawalFrozen");
  if (conditions.value && conditions.value.unverifiedCount > 0)
    return t("funds.unverifiedBlocked", { count: conditions.value.unverifiedCount });
  return t("funds.cannotApply");
});
/** The workspace links here with ?apply=1: open the dialog once and drop the parameter. */
watch(
  () => route.query.apply,
  value => {
    if (value !== "1") return;
    void openApply();
    const rest = { ...route.query };
    delete rest.apply;
    void router.replace({ query: rest });
  },
  { immediate: true }
);
onMounted(load);
</script>

<template>
  <section class="funds-page">
    <section class="progress-card" data-test="progress-card">
      <header class="funds-heading">
        <h1>{{ t("funds.title") }}</h1>
        <div class="action-card" data-test="action-card">
          <el-button
            v-if="failure && !summary"
            type="primary"
            data-test="apply-withdrawal"
            @click="openApply()"
            >{{ t("funds.apply") }}</el-button
          >
          <el-button data-test="manage-accounts" @click="accountsVisible = true">{{
            t("funds.manageAccounts")
          }}</el-button>
        </div>
      </header>
      <el-skeleton v-if="loading && !summary" :rows="4" animated />
      <template v-if="summary">
        <ol class="progress-steps" :aria-label="t('funds.progressTitle')">
          <template v-for="step in steps" :key="step.key">
            <li
              class="progress-step"
              :class="[
                `progress-step--${step.tone}`,
                { 'progress-step--below-minimum': step.key === 'withdrawable' && amountShortfall }
              ]"
              :data-test="`step-${step.key}`"
            >
              <span class="progress-step__label">
                {{ t(stepText[step.key][0]) }}
                <span
                  v-if="step.key !== 'withdrawable'"
                  class="progress-step__dot"
                  aria-hidden="true"
                />
                <span v-else-if="amountShortfall" class="progress-step__badge">
                  {{ t("funds.belowMinimum") }}
                </span>
              </span>
              <strong
                class="progress-step__amount"
                :class="[
                  step.key === 'withdrawable' ? 'tcrm-amount-primary' : 'tcrm-amount-detail',
                  { negative: isNegativeAmount(step.amount) }
                ]"
                :data-test="`step-${step.key}-amount`"
                ><AmountText :value="step.amount"
              /></strong>
              <div v-if="step.key === 'withdrawable' && amountShortfall" class="shortfall">
                <div class="shortfall__caption">
                  <i18n-t keypath="funds.shortfall" tag="span" scope="global">
                    <template #minimum>{{ amountShortfall.minimum }}</template>
                    <template #difference
                      ><strong>{{ amountShortfall.shortfall }}</strong></template
                    >
                  </i18n-t>
                  <span aria-hidden="true">{{ Math.floor(amountShortfall.percent) }}%</span>
                </div>
                <progress
                  :aria-label="t('funds.minimumProgress')"
                  :value="amountShortfall.percent"
                  max="100"
                />
              </div>
              <span v-else class="progress-step__caption">{{
                step.key === "withdrawn" && figures
                  ? t("funds.stepWithdrawnCaption", {
                      paid: money(figures.commissionPaid),
                      occupied: money(figures.occupied)
                    })
                  : t(stepText[step.key][1])
              }}</span>
              <el-button
                v-if="step.key === 'withdrawable'"
                class="progress-step__apply"
                data-test="apply-withdrawal"
                :type="amountShortfall ? 'default' : 'primary'"
                :disabled="Boolean(amountShortfall)"
                @click="openApply()"
              >
                {{
                  amountShortfall
                    ? t("funds.belowMinimumApply", { amount: amountShortfall.minimum })
                    : t("funds.apply")
                }}
                <el-icon v-if="!amountShortfall" class="el-icon--right"><ArrowRight /></el-icon>
              </el-button>
            </li>
          </template>
        </ol>
        <p v-if="prepayNote" class="progress-note" data-test="prepay-note">{{ prepayNote }}</p>
      </template>
    </section>
    <el-alert
      v-if="failure"
      type="error"
      :closable="false"
      :title="t('funds.loadFailed')"
      show-icon
    />
    <DataTable
      table-id="fund-records"
      class="records-table"
      row-key="rowKey"
      :rows="records"
      :columns="columns"
      :loading="loading"
      :total="total"
      :paged="total > 0 && !failure"
      :page="page"
      :size="size"
      @update:page="pageChanged"
      @update:size="sizeChanged"
      @refresh="load"
    >
      <template #title
        ><h2 class="fund-records-title">{{ t("funds.recordsTitle") }}</h2></template
      >
      <!-- A comment-only slot falls back to DataTable's "0 in total". Keep a real element. -->
      <template #toolbar>
        <span v-if="!failure" class="records-total">{{ t("table.total", { total }) }}</span>
        <span v-else />
      </template>
      <template #cell-orderNo="{ row }"
        ><CopyText v-if="row.orderNo" :value="row.orderNo" /><span v-else>—</span></template
      >
      <template #cell-applicationNo="{ row }"
        ><CopyText v-if="row.applicationNo" :value="row.applicationNo" /><span v-else
          >—</span
        ></template
      >
      <template #cell-amount="{ row }"
        ><span data-test="fund-record-amount">{{ recordAmount(row) }}</span></template
      >
      <template #cell-status="{ row }"
        ><el-tag :type="statusType(row.publicStatus)" data-test="fund-record-status">{{
          statusLabel(row.publicStatus)
        }}</el-tag></template
      >
      <template #cell-appliedAt="{ row }">
        <div class="record-event">
          <strong>{{ recordType(row.type) }}</strong>
          <small>{{ formatInstant(row.appliedAt) }}</small>
        </div>
      </template>
      <template #actions="{ row }">
        <RowActions v-if="hasActions(row)" :actions="rowActions(row)" />
        <span v-else>-</span>
      </template>
      <!-- On failure a real element replaces the copy: a comment-only slot would fall back to DataTable's generic empty text. -->
      <template #empty
        ><div v-if="!failure" class="empty-state">{{ t("funds.empty") }}</div>
        <span v-else
      /></template>
    </DataTable>
    <div class="fund-record-cards" :aria-busy="loading">
      <h2 class="fund-record-cards__title">{{ t("funds.recordsTitle") }}</h2>
      <article
        v-for="record in records"
        :key="record.rowKey"
        class="fund-record-card"
        data-test="fund-record-card"
      >
        <dl>
          <dt>{{ t("funds.eventTime") }}</dt>
          <dd class="record-event">
            <strong>{{ recordType(record.type) }}</strong>
            <small>{{ formatInstant(record.appliedAt) }}</small>
          </dd>
          <dt>{{ t("orders.orderNo") }}</dt>
          <dd><CopyText v-if="record.orderNo" :value="record.orderNo" /><span v-else>—</span></dd>
          <dt>{{ t("funds.applicationNo") }}</dt>
          <dd>
            <CopyText v-if="record.applicationNo" :value="record.applicationNo" /><span v-else
              >—</span
            >
          </dd>
          <dt>{{ t("funds.amount") }}</dt>
          <dd class="fund-record-amount">{{ recordAmount(record) }}</dd>
          <dt>{{ t("funds.statusLabel") }}</dt>
          <dd>
            <el-tag :type="statusType(record.publicStatus)">{{
              statusLabel(record.publicStatus)
            }}</el-tag>
          </dd>
        </dl>
        <RowActions
          v-if="hasActions(record)"
          class="fund-record-card__actions"
          :actions="rowActions(record)"
        />
        <span v-else class="fund-record-card__actions" data-test="fund-card-action-placeholder"
          >-</span
        >
      </article>
      <el-empty v-if="!records.length && !loading && !failure" :description="t('funds.empty')" />
      <el-pagination
        v-if="total > 0 && !failure"
        class="fund-records-pager"
        :current-page="page"
        :page-size="size"
        :total="total"
        layout="prev, pager, next"
        @current-change="pageChanged"
      />
    </div>
    <el-dialog
      v-model="applyVisible"
      class="withdrawal-dialog"
      :title="t('funds.applyTitle')"
      width="min(552px, calc(100vw - 24px))"
      destroy-on-close
      :close-on-click-modal="false"
      :close-on-press-escape="!submitting && !qrUploading"
      :show-close="!submitting && !qrUploading"
    >
      <el-alert v-if="applyError" type="error" :closable="false" :title="applyError" />
      <el-form
        class="apply-form"
        v-loading="limitsLoading"
        :disabled="limitsLoading || submitting"
        label-position="top"
        @submit.prevent="submit"
      >
        <div v-if="conditions" class="conditions-summary" data-test="withdrawal-conditions">
          <el-alert
            v-if="conditions.withdrawalFrozen"
            type="warning"
            :closable="false"
            :title="t('funds.withdrawalFrozen')"
          />
          <el-alert
            v-else-if="conditions.unverifiedCount > 0"
            type="warning"
            :closable="false"
            :title="t('funds.unverifiedBlocked', { count: conditions.unverifiedCount })"
          />
          <el-alert
            v-else-if="!conditions.canApply"
            type="warning"
            :closable="false"
            :title="t('funds.cannotApply')"
          />
        </div>
        <el-form-item
          class="amount-card"
          for="withdrawal-amount"
          :error="applyFieldErrors.amount || undefined"
          data-test="withdrawal-amount-field"
        >
          <template #label>
            <span class="amount-label">
              {{ t("funds.withdrawalAmount") }}
              <small v-if="conditions">
                {{ t("funds.currentlyWithdrawable") }}
                <strong
                  ><AmountText :value="conditions.available" :currency="conditions.currency"
                /></strong>
              </small>
            </span>
          </template>
          <el-input
            id="withdrawal-amount"
            v-model="form.amount"
            inputmode="decimal"
            class="withdrawal-amount"
            data-test="withdrawal-amount"
          >
            <template #prefix>¥</template>
            <template #suffix>
              <el-button
                v-if="conditions"
                link
                type="primary"
                class="withdrawal-fill-amount"
                data-test="withdrawal-fill-amount"
                :disabled="!conditions.canApply"
                @click="form.amount = conditions.available"
              >
                {{ t("funds.fullAmount") }}
              </el-button>
            </template>
          </el-input>
          <small v-if="conditions">{{
            t("funds.minimum", { amount: money(conditions.minimum, conditions.currency) })
          }}</small>
        </el-form-item>
        <section class="receipt-section" aria-labelledby="receipt-title">
          <h3 id="receipt-title">{{ t("funds.receiptInformation") }}</h3>
          <div v-if="accounts.length" class="recipient-summary" data-test="withdrawal-recipient">
            <span class="recipient-icon" aria-hidden="true">
              {{ selectedAccount ? (selectedAccount.accountType === "PAYPAL" ? "PP" : "₮") : "+" }}
            </span>
            <div class="recipient-summary__name">
              <strong>{{
                selectedAccount ? accountName(selectedAccount) : t("funds.newAccountHeading")
              }}</strong>
              <el-tag v-if="selectedAccount?.defaultAccount" size="small" type="success">
                {{ t("payoutAccounts.defaultTag") }}
              </el-tag>
            </div>
            <el-button
              link
              type="primary"
              data-test="withdrawal-switch-account"
              :disabled="qrUploading"
              :aria-expanded="accountChoicesVisible"
              aria-controls="withdrawal-account-choices"
              @click="accountChoicesVisible = !accountChoicesVisible"
            >
              {{ t(accountChoicesVisible ? "funds.collapseAccounts" : "funds.switchOrAddAccount") }}
            </el-button>
          </div>
          <el-radio-group
            v-if="accountChoicesVisible && accounts.length"
            id="withdrawal-account-choices"
            class="account-choices"
            :model-value="form.payoutAccountId"
            :aria-label="t('funds.receiptInformation')"
            @update:model-value="selectRecipient(String($event))"
          >
            <el-radio v-for="account in accounts" :key="account.id" :value="account.id">
              {{ accountName(account) }}
            </el-radio>
            <el-radio value="manual">{{ t("funds.useNewAccount") }}</el-radio>
          </el-radio-group>
          <div v-if="manualAccount" class="manual-account">
            <el-form-item :label="t('funds.accountType')">
              <el-radio-group
                v-model="form.type"
                class="method-picker"
                :disabled="qrUploading"
                data-test="withdrawal-account-type"
              >
                <el-radio-button value="PAYPAL">PayPal</el-radio-button>
                <el-radio-button value="USDT">USDT</el-radio-button>
              </el-radio-group>
            </el-form-item>
            <el-form-item
              :label="form.type === 'PAYPAL' ? t('funds.paypalEmail') : t('funds.usdtAddress')"
            >
              <el-input
                v-model="form.account"
                autocomplete="off"
                maxlength="128"
                :placeholder="
                  t(
                    form.type === 'PAYPAL'
                      ? 'funds.paypalEmailPlaceholder'
                      : 'funds.usdtAddressPlaceholder'
                  )
                "
                data-test="withdrawal-account"
              />
            </el-form-item>
            <el-form-item v-if="form.type === 'PAYPAL'" :label="t('funds.holder')"
              ><el-input v-model="form.holder" maxlength="64" data-test="withdrawal-holder"
            /></el-form-item>
            <el-form-item v-if="form.type === 'PAYPAL'" :label="t('funds.payoutCurrency')">
              <el-select v-model="form.currency">
                <el-option
                  v-for="currency in ['USD', 'EUR', 'GBP', 'CNY']"
                  :key="currency"
                  :value="currency"
                  :label="currency"
                />
              </el-select>
            </el-form-item>
            <el-form-item v-else :label="t('funds.network')">
              <el-select v-model="form.network">
                <el-option
                  v-for="network in ['TRC20', 'ERC20', 'BEP20', 'SOL', 'TON']"
                  :key="network"
                  :value="network"
                  :label="network"
                />
              </el-select>
            </el-form-item>
            <el-form-item
              v-if="form.type === 'USDT'"
              :label="t('payoutAccounts.form.qr')"
              :error="applyFieldErrors.qr || undefined"
            >
              <el-upload
                :auto-upload="false"
                :show-file-list="false"
                accept="image/png,image/jpeg"
                :disabled="qrUploading || submitting"
                data-test="withdrawal-qr"
                @change="pickQr"
              >
                <el-button
                  :loading="qrUploading"
                  :disabled="submitting"
                  data-test="withdrawal-qr-pick"
                >
                  <el-icon v-if="!qrUploading"><Plus /></el-icon>
                  {{ t("payoutAccounts.form.qrAdd") }}
                </el-button>
              </el-upload>
              <small>{{ t("payoutAccounts.form.qrHint") }}</small>
              <el-tag v-if="form.qrFileId" type="success">{{ t("account.qrUploaded") }}</el-tag>
            </el-form-item>
          </div>
        </section>
        <details class="withdrawal-note">
          <summary>{{ t("funds.addNote") }}</summary>
          <el-input
            v-model="form.note"
            :aria-label="t('funds.note')"
            type="textarea"
            maxlength="500"
            show-word-limit
          />
        </details>
      </el-form>
      <template #footer
        ><el-button :disabled="submitting || qrUploading" @click="applyVisible = false">{{
          t("common.cancel")
        }}</el-button
        ><el-button
          type="primary"
          :loading="submitting"
          :disabled="
            !conditions?.canApply || !recipientReady || limitsLoading || qrUploading || submitting
          "
          data-test="submit-withdrawal"
          @click="submit"
          >{{
            confirmationAmount
              ? t("funds.confirmAmount", { amount: confirmationAmount })
              : t("funds.submit")
          }}</el-button
        ></template
      >
    </el-dialog>
    <el-dialog
      v-model="accountsVisible"
      class="withdrawal-dialog"
      data-test="payout-manager"
      :title="t('payoutAccounts.title')"
      width="min(460px, calc(100vw - 24px))"
      append-to-body
      destroy-on-close
      @closed="refreshWithdrawalAccounts"
    >
      <PayoutAccountsPage v-if="accountsVisible" embedded />
    </el-dialog>
  </section>
</template>

<style scoped>
.funds-page {
  display: flex;
  flex-direction: column;
  gap: var(--tcrm-space-4);
  height: 100%;
  min-height: 720px;
  min-width: 0;
}
h1 {
  margin: 0;
  font-size: var(--tcrm-font-size-title);
  line-height: var(--tcrm-line-height-title);
  font-weight: 600;
}
.progress-card {
  display: grid;
  gap: var(--tcrm-space-3);
}
.funds-heading {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: var(--tcrm-space-3);
  margin-bottom: var(--tcrm-space-1);
}
.records-total {
  color: var(--tcrm-color-text-secondary);
}
.records-table h2 {
  margin: 0;
}
.progress-steps {
  display: grid;
  grid-template-columns: minmax(0, 1.25fr) repeat(2, minmax(0, 1fr));
  align-items: stretch;
  gap: var(--tcrm-space-3);
  margin: 0;
  padding: 0;
  list-style: none;
}
.progress-step {
  display: flex;
  flex-direction: column;
  justify-content: center;
  align-items: flex-start;
  gap: var(--tcrm-space-1);
  min-width: 0;
  min-height: 164px;
  padding: var(--tcrm-space-4) var(--tcrm-space-5);
  border: 1px solid var(--tcrm-color-border);
  border-radius: var(--tcrm-radius-card);
  background: var(--tcrm-color-card);
}
.progress-step--success {
  border-color: color-mix(in srgb, var(--tcrm-color-primary) 28%, var(--tcrm-color-card));
  background: color-mix(in srgb, var(--tcrm-color-primary) 3%, var(--tcrm-color-card));
}
.progress-step__label {
  display: flex;
  width: 100%;
  align-items: center;
  justify-content: space-between;
  gap: var(--tcrm-space-2);
  color: var(--tcrm-color-text-secondary);
  font-weight: 600;
}
.progress-step__dot {
  width: 8px;
  height: 8px;
  flex: none;
  border-radius: 50%;
  background: var(--tcrm-color-success);
}
.progress-step--warning .progress-step__dot {
  background: var(--tcrm-color-warning);
}
.progress-step__amount {
  max-width: 100%;
  overflow-wrap: anywhere;
  font-size: var(--tcrm-font-size-amount-detail);
  line-height: var(--tcrm-line-height-amount-detail);
  font-variant-numeric: tabular-nums;
}
.progress-step--success .progress-step__amount {
  font-size: var(--tcrm-font-size-amount-primary);
  line-height: var(--tcrm-line-height-amount-primary);
}
.progress-step--success .progress-step__amount:not(.negative) {
  color: var(--tcrm-color-primary-text);
}
.progress-step__caption {
  color: var(--tcrm-color-text-secondary);
}
.progress-step__apply {
  margin-top: var(--tcrm-space-3);
}
.progress-step--below-minimum {
  border-color: var(--tcrm-color-border);
  background: var(--tcrm-color-card);
}
.progress-step--below-minimum .progress-step__amount:not(.negative) {
  color: var(--tcrm-color-text);
}
.progress-step__badge {
  padding: 0 var(--tcrm-space-2);
  border-radius: 999px;
  background: var(--tcrm-color-page);
  white-space: nowrap;
}
.shortfall {
  width: 100%;
  margin-top: var(--tcrm-space-1);
}
.shortfall__caption {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--tcrm-space-2);
  margin-bottom: var(--tcrm-space-1);
  color: var(--tcrm-color-text-secondary);
}
.shortfall__caption strong {
  color: var(--tcrm-color-text);
}
.shortfall progress {
  display: block;
  appearance: none;
  width: 100%;
  height: 8px;
  overflow: hidden;
  border: 0;
  border-radius: 999px;
  color: var(--tcrm-color-primary);
  background: var(--tcrm-color-page);
}
.shortfall progress::-webkit-progress-bar {
  border-radius: inherit;
  background: var(--tcrm-color-page);
}
.shortfall progress::-webkit-progress-value {
  border-radius: inherit;
  background: var(--tcrm-color-primary);
}
.shortfall progress::-moz-progress-bar {
  border-radius: inherit;
  background: var(--tcrm-color-primary);
}
.progress-step--below-minimum .progress-step__apply {
  max-width: 100%;
  white-space: normal;
  background: var(--tcrm-color-page);
  color: var(--tcrm-color-text-secondary);
  border-color: transparent;
}
.record-event {
  display: grid;
  gap: var(--tcrm-space-1);
}
.progress-note {
  margin: 0;
  color: var(--tcrm-color-text-secondary);
}
.action-card {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: flex-start;
  gap: var(--tcrm-space-2);
}
.action-card .el-button {
  margin: 0;
}
.conditions-summary .el-alert {
  margin-bottom: var(--tcrm-space-3);
}
.amount-card {
  padding: var(--tcrm-space-3);
  border: 1px solid color-mix(in srgb, var(--tcrm-color-primary) 15%, var(--tcrm-color-border));
  border-radius: var(--tcrm-radius-card);
  background: var(--tcrm-color-order-band);
}
.amount-label {
  flex-wrap: wrap;
  font-weight: 600;
}
.amount-label strong {
  color: var(--tcrm-color-primary-text);
}
.receipt-section {
  display: grid;
  gap: var(--tcrm-space-2);
  margin-bottom: var(--tcrm-space-3);
}
.receipt-section h3 {
  margin: 0;
}
.recipient-summary,
.account-choices {
  padding: var(--tcrm-space-3);
  border: 1px solid var(--tcrm-color-border);
  border-radius: var(--tcrm-radius-control);
  background: var(--tcrm-color-page);
}
.recipient-summary {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--tcrm-space-2);
}
.recipient-icon {
  display: grid;
  place-items: center;
  flex: none;
  min-width: 32px;
  min-height: 32px;
  border-radius: var(--tcrm-radius-control);
  background: var(--tcrm-color-primary);
  color: var(--tcrm-color-on-primary);
  font-weight: 600;
}
.recipient-summary__name {
  flex: 1 1 180px;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--tcrm-space-2);
  min-width: 0;
  overflow-wrap: anywhere;
}
.account-choices {
  display: grid;
  width: 100%;
  gap: var(--tcrm-space-1);
}
.account-choices :deep(.el-radio) {
  width: 100%;
  min-width: 0;
  height: auto;
  min-height: 36px;
  margin: 0;
  padding: var(--tcrm-space-1) var(--tcrm-space-2);
  border-radius: var(--tcrm-radius-control);
}
.account-choices :deep(.el-radio.is-checked) {
  background: var(--tcrm-color-card);
}
.account-choices :deep(.el-radio__label) {
  white-space: normal;
  overflow-wrap: anywhere;
}
.withdrawal-amount :deep(.el-input__wrapper) {
  min-height: 44px;
  background: var(--tcrm-color-card);
}
:global(#app .withdrawal-amount .el-input__inner),
:global(.el-overlay .withdrawal-amount .el-input__inner) {
  font-size: var(--tcrm-font-size-amount-detail) !important;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}
.withdrawal-fill-amount {
  padding: 0 var(--tcrm-space-2);
  border-radius: var(--tcrm-radius-control);
  background: var(--tcrm-color-order-band);
}
.amount-label {
  display: flex;
  width: 100%;
  justify-content: space-between;
  gap: var(--tcrm-space-2);
}
.apply-form :deep(.el-form-item__label) {
  width: 100%;
}
.apply-form :deep(.el-form-item) {
  margin-bottom: var(--tcrm-space-3);
}
.manual-account {
  padding: var(--tcrm-space-3) var(--tcrm-space-3) 0;
  border: 1px solid var(--tcrm-color-border);
  border-radius: var(--tcrm-radius-control);
  background: var(--tcrm-color-page);
}
.method-picker {
  display: flex;
  gap: var(--tcrm-space-2);
}
.method-picker :deep(.el-radio-button__inner) {
  width: 100%;
  border: 1px solid var(--tcrm-color-border);
  border-radius: var(--tcrm-radius-control);
  box-shadow: none;
}
.method-picker :deep(.el-radio-button.is-active .el-radio-button__inner) {
  border-color: var(--tcrm-color-primary);
  background: var(--tcrm-color-card);
  color: var(--tcrm-color-primary-text);
}
.withdrawal-note summary {
  cursor: pointer;
  color: var(--tcrm-color-primary-text);
}
.withdrawal-note[open] summary {
  margin-bottom: var(--tcrm-space-2);
}
.negative {
  color: var(--tcrm-color-danger);
}
.fund-record-cards {
  display: none;
}
.fund-record-card {
  border: 1px solid var(--tcrm-color-border);
  border-radius: var(--tcrm-radius-card);
  padding: var(--tcrm-space-3);
}
.fund-record-card dl {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.3fr);
  align-items: start;
  gap: var(--tcrm-space-2);
  margin: 0;
}
.fund-record-card dt {
  color: var(--tcrm-color-text-secondary);
}
.fund-record-card dd {
  margin: 0;
  min-width: 0;
  text-align: right;
  overflow-wrap: anywhere;
}
/* A long status such as "Approved, awaiting payment" wraps inside the card instead of widening the page. */
.fund-record-card dd .el-tag {
  max-width: 100%;
  height: auto;
  padding-block: var(--tcrm-space-1);
  white-space: normal;
}
.fund-record-card dd :deep(.el-tag__content) {
  white-space: normal;
  overflow-wrap: anywhere;
}
.fund-record-card__actions {
  display: flex;
  gap: var(--tcrm-space-3);
  margin-top: var(--tcrm-space-3);
}
.fund-record-amount {
  font-variant-numeric: tabular-nums;
}
.fund-record-cards__title {
  margin: 0;
}
.empty-state {
  padding: var(--tcrm-space-6);
  text-align: center;
  color: var(--tcrm-color-text-secondary);
}
.el-alert {
  margin-bottom: var(--tcrm-space-3);
}
small {
  color: var(--tcrm-color-text-secondary);
}
.fund-records-pager {
  display: none;
}
@media (max-width: 767px) {
  .progress-steps {
    grid-template-columns: minmax(0, 1fr);
    gap: var(--tcrm-space-2);
  }
}
@media (max-width: 767px) {
  .funds-page {
    height: auto;
    min-height: 0;
  }
  .progress-card {
    padding: var(--tcrm-space-3);
  }
  .records-table {
    display: none;
  }
  .fund-record-cards {
    display: grid;
    gap: var(--tcrm-space-3);
  }
  .fund-records-pager {
    display: flex;
    justify-content: center;
    margin-top: var(--tcrm-space-3);
  }
}
.apply-form :deep(.el-form-item) {
  margin-bottom: var(--tcrm-space-4);
}
.apply-form :deep(.el-form-item__error) {
  position: static;
  padding-top: var(--tcrm-space-1);
}

:global(.el-dialog.withdrawal-dialog) {
  --el-dialog-padding-primary: 0;
  overflow: hidden;
  border: 1px solid var(--tcrm-color-border);
  border-radius: var(--tcrm-radius-card);
  box-shadow: var(--tcrm-shadow-overlay);
}
:global(.withdrawal-dialog .el-dialog__header) {
  margin: 0;
  padding: var(--tcrm-space-3) var(--tcrm-space-5);
  padding-inline-end: var(--tcrm-space-6);
  border-bottom: 1px solid var(--tcrm-color-border);
}
:global(.withdrawal-dialog .el-dialog__body) {
  padding: var(--tcrm-space-4) var(--tcrm-space-5);
  overscroll-behavior: contain;
}
:global(.withdrawal-dialog .el-dialog__footer) {
  padding: var(--tcrm-space-3) var(--tcrm-space-5);
  border-top: 1px solid var(--tcrm-color-border);
}
@media (max-width: 479px) {
  :global(.withdrawal-dialog .el-dialog__body),
  :global(.withdrawal-dialog .el-dialog__footer) {
    padding-inline: var(--tcrm-space-3);
  }
}
</style>
