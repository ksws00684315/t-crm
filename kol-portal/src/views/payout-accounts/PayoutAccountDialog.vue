<script setup lang="ts">
import { Close, Plus } from "@element-plus/icons-vue";
import { ElDialog, ElMessage } from "element-plus";
import { nextTick, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import {
  createPayoutAccount,
  setDefaultPayoutAccount,
  downloadQrFile,
  updatePayoutAccount,
  uploadQrFile
} from "@/api/payout-account";
import type { PayoutAccountVO } from "@/api/payout-account";
import { ApiError } from "@/utils/http/error";
import { checkQrFile, PAYOUT_CURRENCY, PAYOUT_NETWORK } from "@/utils/payout-account";
import { useSubmission } from "@/utils/useSubmission";

defineOptions({ name: "PayoutAccountDialog" });

const props = defineProps<{
  modelValue: boolean;
  inline?: boolean;
  profileCreate?: boolean;
  defaultOnCreate?: boolean;
  appendToBody?: boolean;
  /** Null creates a new account; a value edits that account (any account not yet disabled). */
  account: PayoutAccountVO | null;
}>();

const emit = defineEmits<{
  (event: "update:modelValue", value: boolean): void;
  (event: "saved"): void;
  (event: "conflict"): void;
}>();

const { t } = useI18n();
const { busy, validation, failure, errorText, submit } = useSubmission();

const makeDefault = ref(false);
const accountType = ref<"" | "PAYPAL" | "USDT">("");
const accountValue = ref("");
const holderName = ref("");
const currency = ref("USD");
const network = ref("");
const qrFileId = ref<string | null>(null);
const qrPreviewUrl = ref<string | null>(null);
const qrInput = ref<HTMLInputElement | null>(null);
const uploadingQr = ref(false);

watch(
  () => props.modelValue,
  open => {
    if (open) resetForm();
  },
  { immediate: true }
);

function resetForm() {
  clearQr();
  validation.value = "";
  failure.value = null;
  makeDefault.value = Boolean(props.defaultOnCreate);
  accountType.value = props.account?.accountType ?? (props.inline ? "PAYPAL" : "");
  accountValue.value = props.account?.account ?? "";
  holderName.value = props.account?.holderName ?? "";
  currency.value = props.account?.currency || "USD";
  network.value = props.account?.network ?? "";
  qrFileId.value = props.account?.qrFileId ?? null;
  if (props.account?.qrFileId) void loadExistingQr(props.account.qrFileId);
}

/** The QR already attached to an edited account is shown again from the file endpoint. */
async function loadExistingQr(fileId: string) {
  try {
    const blob = await downloadQrFile(fileId);
    if (qrFileId.value === fileId) qrPreviewUrl.value = URL.createObjectURL(blob);
  } catch {
    // The thumbnail is nice to have; saving keeps the file reference either way.
  }
}

function clearQr() {
  if (qrPreviewUrl.value) URL.revokeObjectURL(qrPreviewUrl.value);
  qrPreviewUrl.value = null;
  qrFileId.value = null;
  if (qrInput.value) qrInput.value.value = "";
}

async function pickQr(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  if (!file) return;
  const check = checkQrFile(file);
  if (check !== "ok") {
    validation.value = check === "type" ? "errors.FILE_INVALID" : "errors.FILE_TOO_LARGE";
    input.value = "";
    return;
  }
  uploadingQr.value = true;
  validation.value = "";
  try {
    const result = await uploadQrFile(file);
    clearQr();
    qrFileId.value = result.fileId;
    qrPreviewUrl.value = URL.createObjectURL(file);
  } catch (error) {
    // The upload is not part of the form submit, so its failure is shown like a submit failure.
    if (error instanceof ApiError) {
      failure.value = error;
    } else {
      validation.value = "errors.generic";
    }
  } finally {
    uploadingQr.value = false;
    input.value = "";
  }
}

function validate(): boolean {
  if (accountType.value === "") {
    validation.value = "payoutAccounts.form.typeRequired";
    return false;
  }
  const value = accountValue.value.trim();
  if (value.length < 3 || value.length > 128) {
    validation.value = "payoutAccounts.form.accountRange";
    return false;
  }
  if (accountType.value === "PAYPAL") {
    const holder = holderName.value.trim();
    if (holder.length < 1 || holder.length > 64) {
      validation.value = "payoutAccounts.form.holderRange";
      return false;
    }
    if (!PAYOUT_CURRENCY.test(currency.value.trim())) {
      validation.value = "payoutAccounts.form.currencyRequired";
      return false;
    }
  } else {
    if (!/^[0-9A-Za-z]{3,128}$/.test(value)) {
      validation.value = "payoutAccounts.form.accountPattern";
      return false;
    }
    if (!PAYOUT_NETWORK.test(network.value.trim())) {
      validation.value = "payoutAccounts.form.networkRequired";
      return false;
    }
  }
  return true;
}

function save() {
  return submit(async () => {
    if (!validate()) return;
    const trimmed = accountValue.value.trim();
    const payload =
      accountType.value === "PAYPAL"
        ? {
            accountType: "PAYPAL" as const,
            account: trimmed,
            holderName: holderName.value.trim(),
            currency: currency.value.trim().toUpperCase()
          }
        : {
            accountType: "USDT" as const,
            account: trimmed,
            network: network.value.trim(),
            ...(qrFileId.value ? { qrFileId: qrFileId.value } : {})
          };
    try {
      if (props.account) await updatePayoutAccount(props.account.id, payload);
      else {
        const created = await createPayoutAccount(payload);
        if (props.profileCreate && makeDefault.value && !created.defaultAccount) {
          try {
            await setDefaultPayoutAccount(created.id);
          } catch (error) {
            ElMessage.warning(
              error instanceof ApiError ? error.displayMessage : t("account.payoutDefaultFailed")
            );
          }
        }
      }
    } catch (error) {
      // 404 on edit means the account was disabled (or is not ours) meanwhile; the page explains it.
      if (props.account && error instanceof ApiError && error.status === 404) {
        error.handled = true;
        emit("conflict");
        return;
      }
      throw error;
    }
    emit("saved");
    if (props.inline) {
      resetForm();
      return;
    }
    emit("update:modelValue", false);
    await nextTick();
    if (qrPreviewUrl.value) clearQr();
  });
}

function close() {
  emit("update:modelValue", false);
}
</script>

<template>
  <component
    :is="inline ? 'div' : ElDialog"
    v-bind="
      inline
        ? {}
        : {
            modelValue,
            title: account ? t('payoutAccounts.editTitle') : t('payoutAccounts.createTitle'),
            width: 'min(520px, calc(100vw - 24px))',
            closeOnClickModal: false,
            appendToBody
          }
    "
    @update:model-value="close"
    @closed="clearQr"
  >
    <el-alert v-if="errorText" role="alert" type="error" :closable="false" :title="errorText" />
    <el-form
      :class="{ 'inline-form': inline }"
      label-position="top"
      novalidate
      @submit.prevent="save"
    >
      <el-form-item :label="t('payoutAccounts.form.type')">
        <el-radio-group
          v-model="accountType"
          class="payout-methods"
          data-test="type-input"
          :disabled="busy"
        >
          <el-radio-button value="PAYPAL">{{ t("payoutAccounts.type.PAYPAL") }}</el-radio-button>
          <el-radio-button value="USDT">{{ t("payoutAccounts.type.USDT") }}</el-radio-button>
        </el-radio-group>
      </el-form-item>

      <el-form-item
        :label="
          t(
            accountType === 'PAYPAL'
              ? 'funds.paypalEmail'
              : accountType === 'USDT'
                ? 'funds.usdtAddress'
                : 'payoutAccounts.form.account'
          )
        "
        for="payout-account"
      >
        <el-input
          id="payout-account"
          v-model="accountValue"
          maxlength="128"
          :placeholder="
            accountType === 'PAYPAL'
              ? t('payoutAccounts.form.accountPaypalHint')
              : accountType === 'USDT'
                ? t('payoutAccounts.form.accountUsdtHint')
                : t('payoutAccounts.form.accountPlaceholder')
          "
          :disabled="busy"
        />
      </el-form-item>

      <el-form-item
        v-if="accountType === 'PAYPAL'"
        :label="t('payoutAccounts.holder')"
        for="payout-holder"
      >
        <el-input id="payout-holder" v-model="holderName" maxlength="64" :disabled="busy" />
      </el-form-item>
      <el-form-item
        v-if="accountType === 'PAYPAL'"
        :label="t('payoutAccounts.form.currency')"
        for="payout-currency"
      >
        <el-input
          id="payout-currency"
          v-model="currency"
          maxlength="3"
          data-test="currency-input"
          :placeholder="t('payoutAccounts.form.currencyExample')"
          :disabled="busy"
        />
      </el-form-item>

      <template v-if="accountType === 'USDT'">
        <el-form-item :label="t('payoutAccounts.form.network')">
          <el-input
            v-model="network"
            maxlength="16"
            data-test="network-input"
            :placeholder="t('payoutAccounts.form.networkExample')"
            :disabled="busy"
          />
        </el-form-item>

        <el-form-item :label="t('payoutAccounts.form.qr')">
          <div v-if="qrPreviewUrl" class="qr-current" data-test="qr-preview">
            <el-image
              :src="qrPreviewUrl"
              :preview-src-list="[qrPreviewUrl]"
              fit="contain"
              class="qr-current__image"
              alt=""
            />
            <el-button link type="danger" data-test="qr-remove" @click="clearQr">
              <el-icon><Close /></el-icon>
              {{ t("payoutAccounts.form.qrRemove") }}
            </el-button>
          </div>
          <div v-else>
            <el-button
              data-test="qr-pick"
              :loading="uploadingQr"
              :disabled="busy"
              @click="qrInput?.click()"
            >
              <el-icon v-if="!uploadingQr"><Plus /></el-icon>
              {{ t("payoutAccounts.form.qrAdd") }}
            </el-button>
            <p class="qr-hint">{{ t("payoutAccounts.form.qrHint") }}</p>
          </div>
          <input
            ref="qrInput"
            type="file"
            accept="image/png,image/jpeg"
            class="qr-input"
            data-test="qr-input"
            @change="pickQr"
          />
        </el-form-item>
      </template>

      <el-checkbox v-if="profileCreate" v-model="makeDefault" :disabled="busy">
        {{ t("account.saveAsDefaultPayout") }}
      </el-checkbox>
      <div class="dialog-actions">
        <el-button
          v-if="!inline || (profileCreate && !defaultOnCreate)"
          native-type="button"
          :disabled="busy"
          @click="close"
        >
          {{ t("common.cancel") }}
        </el-button>
        <el-button native-type="submit" type="primary" :loading="busy" :disabled="busy">
          {{ t(profileCreate ? "common.save" : "payoutAccounts.form.submit") }}
        </el-button>
      </div>
    </el-form>
  </component>
</template>

<style scoped>
.el-alert {
  margin-bottom: var(--tcrm-space-4);
}
.inline-form {
  padding: var(--tcrm-space-3);
  border: 1px solid var(--tcrm-color-border);
  border-radius: var(--tcrm-radius-card);
  background: var(--tcrm-color-page);
}
.inline-form :deep(.el-form-item) {
  margin-bottom: var(--tcrm-space-3);
}
.inline-form .payout-methods {
  display: grid;
  width: 100%;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--tcrm-space-2);
}
.inline-form .payout-methods :deep(.el-radio-button__inner) {
  width: 100%;
  border: 1px solid var(--tcrm-color-border);
  border-radius: var(--tcrm-radius-control);
  box-shadow: none;
}
.dialog-actions {
  display: flex;
  justify-content: flex-end;
  gap: var(--tcrm-space-2);
}
.qr-current {
  display: flex;
  align-items: flex-start;
  gap: var(--tcrm-space-3);
}
.qr-current__image {
  width: 96px;
  height: 96px;
  border: 1px solid var(--el-border-color-light);
  border-radius: 8px;
}
.qr-hint {
  margin: var(--tcrm-space-2) 0 0;
  color: var(--el-text-color-secondary);
  font-size: var(--tcrm-font-size-help);
  line-height: 20px;
}
.qr-input {
  display: none;
}
</style>
