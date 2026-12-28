<script setup lang="ts">
import { computed, reactive, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { ElMessage, ElMessageBox, type FormInstance, type FormRules } from "element-plus";
import { copyText } from "@/utils/copy";
import { Upload } from "@element-plus/icons-vue";
import { downloadPayoutQr } from "@/api/commission/payout-account";
import {
  getWithdrawalRecipient,
  reviewWithdrawal,
  payWithdrawal,
  uploadWithdrawalVoucher
} from "@/api/commission/finance";
import type {
  AccountSnapshot,
  PaymentRegistration,
  Withdrawal
} from "@/api/commission/finance-types";
import { cents, validMoney } from "@/utils/finance";
import { formatAmountWithCurrency } from "@/utils/format";
import { notifyError } from "@/utils/notify";
import { serverFieldErrors } from "@/utils/validation";
import { randomUuid } from "@/utils/uuid";
const props = defineProps<{ modelValue: boolean; withdrawal: Withdrawal | null }>();
const emit = defineEmits<{ "update:modelValue": [value: boolean]; saved: [] }>();
const { t } = useI18n();
const formRef = ref<FormInstance>();
const busy = ref(false);
const file = ref<File>();
const errors = ref<Record<string, string>>({});
let key = "";
const form = reactive<PaymentRegistration>({
  actualAmount: "",
  actualCurrency: "USD",
  amountCny: "",
  paidAt: "",
  method: "PAYPAL",
  financeNote: "",
  conversionNote: "",
  voucher: ""
});
const recipient = ref<AccountSnapshot>();
const failed = ref(false);
const qrUrl = ref("");
watch(
  [() => props.modelValue, () => props.withdrawal?.id],
  async ([open, id], _, onCleanup) => {
    recipient.value = undefined;
    failed.value = false;
    if (open && id && props.withdrawal) {
      let active = true;
      onCleanup(() => {
        active = false;
        if (qrUrl.value) URL.revokeObjectURL(qrUrl.value);
        qrUrl.value = "";
        recipient.value = undefined;
      });
      Object.assign(form, {
        actualAmount: "",
        actualCurrency: props.withdrawal.account.currency,
        amountCny: props.withdrawal.amount,
        paidAt: new Date().toISOString(),
        method: props.withdrawal.account.type,
        financeNote: "",
        conversionNote: "",
        voucher: ""
      });
      file.value = undefined;
      errors.value = {};
      key = randomUuid();
      formRef.value?.clearValidate();
      try {
        const snapshot = await getWithdrawalRecipient(id);
        if (!active) return;
        recipient.value = snapshot;
        if (snapshot.qrFileId) {
          const blob = await downloadPayoutQr(snapshot.qrFileId);
          if (active) qrUrl.value = URL.createObjectURL(blob);
        }
      } catch (error) {
        if (active) {
          failed.value = !recipient.value;
          notifyError(error);
        }
      }
    }
  },
  { immediate: true }
);
const currencies = computed(() => [
  ...new Set([props.withdrawal?.account.currency ?? "USD", "CNY", "USD", "EUR", "GBP", "USDT"])
]);
async function copyAccount() {
  const value = recipient.value?.account;
  if (!value) return;
  if (await copyText(value)) ElMessage.success(t("finance.accountCopied"));
  else ElMessage.error(t("copy.failed"));
}
async function reject() {
  const row = props.withdrawal;
  if (!row || busy.value || row.status !== "PENDING_PAYMENT") return;
  busy.value = true;
  try {
    const { value } = await ElMessageBox.prompt(
      t("finance.rejectConfirm"),
      t("finance.rejectApplication"),
      {
        inputType: "textarea",
        inputPlaceholder: t("finance.rejectReason"),
        inputValidator: (reason: string) => !!reason?.trim() && reason.trim().length <= 1000,
        inputErrorMessage: t("finance.rejectReason"),
        confirmButtonText: t("finance.reject"),
        cancelButtonText: t("finance.cancel"),
        type: "warning"
      }
    );
    if (!value?.trim() || !props.modelValue || props.withdrawal?.id !== row.id) return;
    await reviewWithdrawal(row.id, "REJECT", value.trim());
    ElMessage.success(t("finance.saved"));
    emit("saved");
    emit("update:modelValue", false);
  } catch (error) {
    if (error !== "cancel" && error !== "close") notifyError(error);
  } finally {
    busy.value = false;
  }
}
const rules = computed<FormRules>(() => ({
  actualCurrency: [{ required: true, message: t("finance.required"), trigger: "change" }],
  actualAmount: [
    {
      validator: (_rule, value, done) =>
        done(validMoney(value) ? undefined : new Error(t("finance.validAmount"))),
      trigger: "blur"
    }
  ],
  amountCny: [
    {
      validator: (_rule, value, done) =>
        done(
          validMoney(value) && props.withdrawal && cents(value) === cents(props.withdrawal.amount)
            ? undefined
            : new Error(t("finance.writeOffMismatch"))
        ),
      trigger: "blur"
    }
  ],
  paidAt: [{ required: true, message: t("finance.required"), trigger: "change" }],
  method: [{ required: true, message: t("finance.required"), trigger: "blur" }],
  conversionNote: [
    {
      required: form.actualCurrency !== "CNY",
      whitespace: true,
      message: t("finance.required"),
      trigger: "blur"
    }
  ],
  voucher: [{ required: true, message: t("finance.invalidVoucher"), trigger: "change" }]
}));
function select(event: Event) {
  const input = event.target as HTMLInputElement;
  choose(input.files?.[0]);
  input.value = "";
}
function choose(selected?: File) {
  if (!selected || busy.value) return;
  file.value = undefined;
  form.voucher = "";
  if (
    selected.size === 0 ||
    selected.size > 10 * 1024 * 1024 ||
    !["image/png", "image/jpeg", "image/webp", "application/pdf"].includes(selected.type)
  ) {
    errors.value.voucher = t("finance.invalidVoucher");
    return;
  }
  errors.value.voucher = "";
  file.value = selected;
  form.voucher = selected.name;
  void formRef.value?.validateField("voucher");
}
async function submit() {
  if (
    !recipient.value?.account ||
    busy.value ||
    !props.withdrawal ||
    props.withdrawal.paused ||
    !(await formRef.value?.validate().catch(() => false))
  )
    return;
  busy.value = true;
  try {
    if (!file.value) return;
    const uploaded = await uploadWithdrawalVoucher(file.value);
    await payWithdrawal(props.withdrawal.id, { ...form, voucher: uploaded.fileId }, key);
    ElMessage.success(t("finance.saved"));
    emit("saved");
    emit("update:modelValue", false);
  } catch (error) {
    errors.value = serverFieldErrors(error, Object.keys(form));
    notifyError(error);
  } finally {
    busy.value = false;
  }
}
</script>
<template>
  <el-dialog
    :model-value="modelValue"
    class="withdrawal-pay-dialog"
    align-center
    width="min(720px, 94vw)"
    append-to-body
    :close-on-click-modal="false"
    :close-on-press-escape="!busy"
    :show-close="!busy"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <template #header
      ><div class="pay-title">
        <strong>{{ t("finance.externalPayment") }}</strong><code>{{
          withdrawal?.applicationNo
        }}</code>
      </div></template
    >
    <div v-if="withdrawal" data-test="payment-dialog">
      <el-alert
        v-if="withdrawal.paused"
        :title="t('finance.refundPause')"
        type="warning"
        :closable="false"
        data-test="payment-paused"
      />
      <section class="pay-card">
        <strong>{{ withdrawal.kolName }} · {{ withdrawal.kolCode }}</strong>
        <span class="summary-label">{{ t("finance.approvedCny") }}</span>
        <strong class="pay-amount">{{
          formatAmountWithCurrency(withdrawal.amount, withdrawal.currency)
        }}</strong>
        <div class="pay-recipient">
          <span v-if="failed">{{ t("finance.recipientError") }}</span>
          <template v-else-if="recipient">
            <div class="recipient-body">
              <span class="method-tag">{{
                [
                  ...new Set(
                    [recipient.type, recipient.network, recipient.currency].filter(Boolean)
                  )
                ].join(" · ")
              }}</span>
              <code>{{ recipient.account }}</code>
              <span v-if="recipient.holder">{{ t("payout.holder") }} · {{ recipient.holder }}</span>
              <div v-if="recipient.qrFileId">
                <img v-if="qrUrl" :src="qrUrl" width="128" :alt="t('payout.qr')" /><span v-else>{{
                  t("payout.qrUnavailable")
                }}</span>
              </div>
            </div>
            <el-button data-test="copy-account" @click="copyAccount">{{
              t("finance.copyAccount")
            }}</el-button>
          </template>
          <el-skeleton v-else :rows="1" animated />
        </div>
      </section>
      <el-form
        scroll-to-error
        :scroll-into-view-options="{ block: 'center', inline: 'nearest' }"
        ref="formRef"
        :model="form"
        :rules="rules"
        label-position="top"
        class="payment-form"
        @submit.prevent="submit"
      >
        <el-form-item
          :label="t('finance.paidAmountLabel')"
          prop="actualAmount"
          required
          :error="errors.actualAmount"
        >
          <el-input
            v-model="form.actualAmount"
            inputmode="decimal"
            :placeholder="t('finance.paidAmountHint')"
            data-test="pay-actual-amount"
          >
            <template #suffix>{{ form.actualCurrency }}</template>
          </el-input>
        </el-form-item>
        <el-form-item
          :label="t('finance.actualCurrency')"
          prop="actualCurrency"
          :error="errors.actualCurrency"
        >
          <select
            class="payment-select"
            v-model="form.actualCurrency"
            :aria-label="t('finance.actualCurrency')"
          >
            <option v-for="code in currencies" :key="code" :value="code">{{ code }}</option>
          </select>
        </el-form-item>
        <el-form-item
          :label="t('finance.writeOff') + ' (¥)'"
          prop="amountCny"
          required
          :error="errors.amountCny"
        >
          <el-input v-model="form.amountCny" inputmode="decimal" data-test="pay-writeoff" />
        </el-form-item>
        <el-form-item :label="t('finance.method')" prop="method" :error="errors.method">
          <el-input
            v-model="form.method"
            list="pay-methods"
            maxlength="80"
            data-test="pay-method"
          />
          <datalist id="pay-methods">
            <option value="PAYPAL" />
            <option value="USDT" />
          </datalist>
        </el-form-item>
        <el-form-item
          class="pay-wide"
          :label="t('finance.paidAt')"
          prop="paidAt"
          :error="errors.paidAt"
        >
          <el-date-picker
            v-model="form.paidAt"
            type="datetime"
            format="YYYY/MM/DD HH:mm"
            value-format="YYYY-MM-DDTHH:mm:ssZ"
            data-test="pay-time"
          />
        </el-form-item>
        <el-form-item
          :label="t('finance.conversionNote')"
          prop="conversionNote"
          :error="errors.conversionNote"
        >
          <el-input
            v-model="form.conversionNote"
            :placeholder="t('finance.conversionHint')"
            maxlength="500"
            data-test="pay-conversion"
          />
        </el-form-item>
        <el-form-item
          :label="t('finance.financeNote')"
          prop="financeNote"
          :error="errors.financeNote"
        >
          <el-input
            v-model="form.financeNote"
            maxlength="500"
            :placeholder="t('finance.paymentNoteHint')"
          />
        </el-form-item>
        <el-form-item class="pay-wide" prop="voucher" :error="errors.voucher">
          <template #label
            >{{ t("finance.voucher") }}
            <span class="limit">{{ t("finance.receiptLimit") }}</span></template
          >
          <label
            class="receipt"
            @dragover.prevent
            @drop.prevent="choose($event.dataTransfer?.files[0])"
          >
            <el-icon><Upload /></el-icon>
            <span>{{ file?.name || t("finance.dropReceipt") }}</span><b>{{
              t("finance.chooseReceipt")
            }}</b>
            <input
              type="file"
              accept="image/png,image/jpeg,image/webp,application/pdf"
              data-test="pay-voucher"
              @change="select"
            />
          </label>
        </el-form-item>
      </el-form>
    </div>
    <template #footer>
      <div class="pay-footer">
        <el-button
          type="danger"
          link
          data-test="pay-reject"
          :disabled="busy || withdrawal?.status !== 'PENDING_PAYMENT'"
          @click="reject"
          >{{ t("finance.rejectApplication") }}</el-button
        >
        <el-button :disabled="busy" @click="emit('update:modelValue', false)">{{
          t("finance.cancel")
        }}</el-button><el-button
          type="primary"
          :loading="busy"
          :disabled="!recipient?.account || withdrawal?.paused === true"
          data-test="pay-submit"
          @click="submit"
          >{{ t("finance.confirm") }}</el-button
        >
      </div></template
    >
  </el-dialog>
</template>
<style scoped>
.payment-select {
  width: 100%;
  height: var(--el-component-size, 32px);
  border: 1px solid var(--el-border-color);
  border-radius: var(--el-border-radius-base);
  background: var(--el-fill-color-blank);
  color: var(--el-text-color-regular);
  padding: 0 10px;
  font: inherit;
}
.payment-select:focus-visible {
  outline: 1px solid var(--el-color-primary);
}

.pay-title,
.pay-recipient,
.pay-footer,
.receipt {
  display: flex;
  align-items: center;
  gap: var(--tcrm-space-3);
}
.pay-title {
  flex-wrap: wrap;
  padding-right: 24px;
}
.pay-title strong {
  font-size: var(--tcrm-font-size-section);
}
.pay-title code,
.method-tag {
  padding: 3px 8px;
  border-radius: 5px;
  background: var(--el-fill-color-light);
  color: var(--el-text-color-regular);
  overflow-wrap: anywhere;
}
.pay-card {
  background: var(--el-fill-color-lighter);
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 12px;
  padding: var(--tcrm-space-4);
  overflow-wrap: anywhere;
}
.summary-label,
.pay-amount,
.recipient-body code {
  display: block;
  margin-top: var(--tcrm-space-2);
}
.summary-label,
.limit,
.recipient-body {
  color: var(--el-text-color-secondary);
  font-size: var(--tcrm-font-size-help);
}
.pay-amount {
  font-size: var(--tcrm-font-size-amount-detail);
  line-height: 1.15;
  font-variant-numeric: tabular-nums;
}
.pay-recipient {
  justify-content: space-between;
  border-top: 1px solid var(--el-border-color-lighter);
  margin-top: var(--tcrm-space-4);
  padding-top: var(--tcrm-space-3);
}
.recipient-body {
  min-width: 0;
}
.recipient-body code {
  color: var(--el-text-color-primary);
  font-size: var(--tcrm-font-size-body);
  margin-bottom: 4px;
  white-space: normal;
}
.method-tag {
  display: inline-block;
  color: var(--el-color-primary);
  background: var(--el-color-primary-light-9);
  font-weight: 600;
}
.payment-form {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  column-gap: var(--tcrm-space-5);
  margin-top: var(--tcrm-space-5);
}
.payment-form :deep(.el-form-item) {
  min-width: 0;
  margin-bottom: 20px;
}
.payment-form :deep(.el-date-editor) {
  width: 100%;
}
.payment-form :deep(.el-form-item:last-child) {
  margin-bottom: 14px;
}
.pay-wide {
  grid-column: 1/-1;
}
.limit {
  margin-left: 8px;
}
.receipt {
  position: relative;
  width: 100%;
  padding: 8px 12px;
  border: 1px dashed var(--el-color-primary-light-5);
  border-radius: 8px;
  cursor: pointer;
  line-height: 22px;
}
.receipt input {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  opacity: 0;
  cursor: pointer;
}
.receipt:focus-within,
.receipt:hover {
  border-color: var(--el-color-primary);
}
.receipt span {
  overflow-wrap: anywhere;
}
.receipt b,
.receipt .el-icon {
  color: var(--el-color-primary);
  white-space: nowrap;
}
.receipt b {
  margin-left: auto;
  font-weight: 500;
}
.pay-footer > .el-button:first-child {
  margin-right: auto;
}
.pay-footer .el-button + .el-button {
  margin-left: 0;
}
@media (max-width: 600px) {
  .payment-form {
    grid-template-columns: minmax(0, 1fr);
  }
  .pay-footer,
  .pay-recipient {
    flex-wrap: wrap;
    gap: 8px;
  }
}
</style>
<style>
.withdrawal-pay-dialog.el-dialog {
  display: flex;
  flex-direction: column;
  max-height: 94dvh;
  padding: 0;
  border-radius: 16px;
  overflow: hidden;
}
.withdrawal-pay-dialog .el-dialog__header {
  padding: 18px 24px;
  border-bottom: 1px solid var(--el-border-color-lighter);
}
.withdrawal-pay-dialog .el-dialog__body {
  min-height: 0;
  overflow-y: auto;
  padding: 20px 24px 8px;
  overscroll-behavior: contain;
}
.withdrawal-pay-dialog .el-dialog__footer {
  padding: 14px 24px;
  background: var(--el-fill-color-lighter);
  border-top: 1px solid var(--el-border-color-lighter);
}
@media (max-width: 600px) {
  .withdrawal-pay-dialog .el-dialog__body,
  .withdrawal-pay-dialog .el-dialog__header,
  .withdrawal-pay-dialog .el-dialog__footer {
    padding-inline: 14px;
  }
}
</style>
