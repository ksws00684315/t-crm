<script setup lang="ts">
import { computed, reactive, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { ElMessage, type FormInstance, type FormRules } from "element-plus";
import CopyText from "@/components/CopyText.vue";
import { downloadPayoutQr } from "@/api/commission/payout-account";
import {
  getWithdrawalRecipient,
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
const rules = computed<FormRules>(() => ({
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
  const selected = (event.target as HTMLInputElement).files?.[0];
  file.value = undefined;
  form.voucher = "";
  if (
    !selected ||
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
    :title="t('finance.externalPayment')"
    width="min(720px, 94vw)"
    append-to-body
    :close-on-click-modal="false"
    :close-on-press-escape="!busy"
    :show-close="!busy"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <div v-if="withdrawal" data-test="payment-dialog">
      <el-alert :title="t('finance.externalNote')" type="warning" :closable="false" />
      <el-alert
        v-if="withdrawal.paused"
        :title="t('finance.refundPause')"
        type="warning"
        :closable="false"
        data-test="payment-paused"
      />
      <el-descriptions :column="1" border
        ><el-descriptions-item :label="t('finance.approvedCny')">{{
          formatAmountWithCurrency(withdrawal.amount, withdrawal.currency)
        }}</el-descriptions-item
        ><el-descriptions-item :label="t('finance.recipient')"
          ><span v-if="failed">{{ t("finance.recipientError") }}</span>
          <template v-else-if="recipient">
            {{
              [recipient.type, recipient.currency, recipient.network].filter(Boolean).join(" · ")
            }}
            <div>{{ t("payout.holder") }} · {{ recipient.holder || "—" }}</div>
            <CopyText class="recipient-account" :value="recipient.account" hide-tooltip />
            <div v-if="recipient.qrFileId">
              <img v-if="qrUrl" :src="qrUrl" width="144" :alt="t('payout.qr')" /><span v-else>{{
                t("payout.qrUnavailable")
              }}</span>
            </div> </template
          ><el-skeleton v-else :rows="1" animated /></el-descriptions-item
      ></el-descriptions>
      <el-form
        ref="formRef"
        :model="form"
        :rules="rules"
        label-position="top"
        class="payment-form"
        @submit.prevent="submit"
      >
        <el-form-item
          :label="t('finance.actualAmount')"
          prop="actualAmount"
          :error="errors.actualAmount"
          ><el-input v-model="form.actualAmount" data-test="pay-actual-amount"
        /></el-form-item>
        <el-form-item :label="t('finance.actualCurrency')" prop="actualCurrency"
          ><el-input v-model="form.actualCurrency" disabled
        /></el-form-item>
        <el-form-item :label="t('finance.writeOff')" prop="amountCny" :error="errors.amountCny"
          ><el-input v-model="form.amountCny" data-test="pay-writeoff"
        /></el-form-item>
        <el-form-item :label="t('finance.paidAt')" prop="paidAt" :error="errors.paidAt"
          ><el-date-picker
            v-model="form.paidAt"
            type="datetime"
            value-format="YYYY-MM-DDTHH:mm:ssZ"
            data-test="pay-time"
        /></el-form-item>
        <el-form-item :label="t('finance.method')" prop="method" :error="errors.method"
          ><el-input v-model="form.method" maxlength="80" data-test="pay-method"
        /></el-form-item>
        <el-form-item
          :label="t('finance.conversionNote')"
          prop="conversionNote"
          :error="errors.conversionNote"
          ><el-input
            v-model="form.conversionNote"
            type="textarea"
            maxlength="500"
            show-word-limit
            data-test="pay-conversion"
        /></el-form-item>
        <el-form-item
          :label="t('finance.financeNote')"
          prop="financeNote"
          :error="errors.financeNote"
          ><el-input v-model="form.financeNote" type="textarea" maxlength="500" show-word-limit
        /></el-form-item>
        <el-form-item :label="t('finance.voucher')" prop="voucher" :error="errors.voucher"
          ><label class="file-label"
            >{{ t("finance.uploadVoucher")
            }}<input
              type="file"
              accept="image/png,image/jpeg,image/webp,application/pdf"
              data-test="pay-voucher"
              @change="select" /></label
        ></el-form-item>
      </el-form>
    </div>
    <template #footer
      ><el-button :disabled="busy" @click="emit('update:modelValue', false)">{{
        t("finance.cancel")
      }}</el-button
      ><el-button
        type="primary"
        :loading="busy"
        :disabled="!recipient?.account || withdrawal?.paused === true"
        data-test="pay-submit"
        @click="submit"
        >{{ t("finance.confirm") }}</el-button
      ></template
    >
  </el-dialog>
</template>
<style scoped>
.recipient-account :deep(.copy-text__value) {
  white-space: normal;
  overflow-wrap: anywhere;
}
.payment-form {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 0 var(--tcrm-space-4);
  margin-top: var(--tcrm-space-4);
}
.file-label {
  display: flex;
  flex-direction: column;
  gap: var(--tcrm-space-2);
  overflow-wrap: anywhere;
}
.file-label input {
  max-width: 100%;
}
@media (max-width: 767px) {
  .payment-form {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
