<script setup lang="ts">
import { CopyDocument, Hide, View } from "@element-plus/icons-vue";
import { computed, onUnmounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import { ElMessage, ElMessageBox } from "element-plus";
import {
  disablePayoutAccount,
  downloadQrFile,
  listPayoutAccounts,
  setDefaultPayoutAccount,
  type PayoutAccountVO
} from "@/api/payout-account";
import { translate } from "@/locales";
import { copyText } from "@/utils/copy";
import { formatInstant } from "@/utils/format";
import { useSubmission } from "@/utils/useSubmission";
import PayoutAccountDialog from "./PayoutAccountDialog.vue";

defineOptions({ name: "PayoutAccountsPage" });

const props = defineProps<{ embedded?: boolean; profileCard?: boolean }>();

const { t } = useI18n();

const accounts = ref<PayoutAccountVO[]>([]);
const displayAccounts = computed(() =>
  props.embedded
    ? [...accounts.value].sort(
        (left, right) => Number(right.defaultAccount) - Number(left.defaultAccount)
      )
    : accounts.value
);
const loadRequest = useSubmission();
const listError = computed(() => (accounts.value.length === 0 ? loadRequest.errorText.value : ""));
const loading = computed(() => loadRequest.busy.value);

const dialogVisible = ref(false);
const adding = ref(false);
const visibleAccounts = ref(new Set<string>());
const editing = ref<PayoutAccountVO | null>(null);
const actingId = ref<string | null>(null);
const qrViewUrl = ref<string | null>(null);
const qrViewLoading = ref(false);

function load() {
  return loadRequest.submit(async () => {
    accounts.value = await listPayoutAccounts();
  });
}

function openCreate() {
  editing.value = null;
  dialogVisible.value = true;
}

function openEdit(account: PayoutAccountVO) {
  editing.value = account;
  dialogVisible.value = true;
}

/** Only an APPROVED account that is not already the default can become the default. */
function canSetDefault(account: PayoutAccountVO): boolean {
  return account.status === "APPROVED" && !account.defaultAccount;
}

async function setDefault(account: PayoutAccountVO) {
  actingId.value = account.id;
  try {
    await setDefaultPayoutAccount(account.id);
    ElMessage.success(t("payoutAccounts.defaultSet"));
    await load();
  } catch (error) {
    announce(error);
  } finally {
    actingId.value = null;
  }
}

async function disable(account: PayoutAccountVO) {
  const action = t(props.embedded ? "payoutAccounts.deleteAccount" : "payoutAccounts.disable");
  try {
    await ElMessageBox.confirm(t("payoutAccounts.disableConfirm"), action, {
      type: "warning",
      confirmButtonText: action,
      cancelButtonText: t("common.cancel")
    });
  } catch {
    return; // cancelled
  }
  actingId.value = account.id;
  try {
    await disablePayoutAccount(account.id);
    ElMessage.success(t("payoutAccounts.disabled"));
    await load();
  } catch (error) {
    announce(error);
  } finally {
    actingId.value = null;
  }
}

/** Shows an API failure in the current language; nothing extra for the ones already displayed. */
function announce(error: unknown): void {
  if (error instanceof Error && "displayMessage" in error) {
    const apiError = error as { displayMessage: string };
    ElMessage.error(apiError.displayMessage);
  } else {
    ElMessage.error(translate("errors.generic"));
  }
}

/** Loads the QR image as a blob (token stays in the header) and shows it full size. */
async function viewQr(account: PayoutAccountVO) {
  if (!account.qrFileId) return;
  actingId.value = account.id;
  qrViewLoading.value = true;
  try {
    const blob = await downloadQrFile(account.qrFileId);
    if (qrViewUrl.value) URL.revokeObjectURL(qrViewUrl.value);
    qrViewUrl.value = URL.createObjectURL(blob);
  } catch (error) {
    announce(error);
  } finally {
    qrViewLoading.value = false;
    actingId.value = null;
  }
}

function closeQrView(): void {
  if (qrViewUrl.value) URL.revokeObjectURL(qrViewUrl.value);
  qrViewUrl.value = null;
}

function typeText(account: PayoutAccountVO): string {
  if (account.accountType === "USDT")
    return t("payoutAccounts.type.USDT") + " · " + account.network;
  return t("payoutAccounts.type.PAYPAL") + (account.currency ? " · " + account.currency : "");
}

/** Copy button for the full account; only its owner ever sees this page. */
async function copyAccount(account: PayoutAccountVO) {
  const copied = await copyText(account.account);
  if (copied) ElMessage.success(t("payoutAccounts.copied"));
}

function toggleAccountNumber(id: string) {
  if (visibleAccounts.value.has(id)) visibleAccounts.value.delete(id);
  else visibleAccounts.value.add(id);
}

function onSaved() {
  adding.value = false;
  ElMessage.success(t("payoutAccounts.submitted"));
  void load();
}

/** The account was disabled by someone else while being edited (404): close, explain, refresh. */
function onConflict() {
  dialogVisible.value = false;
  ElMessage.warning(t("payoutAccounts.disabled"));
  void load();
}

onUnmounted(closeQrView);
load();
</script>

<template>
  <section class="payout" :class="{ 'payout--embedded': embedded, 'payout--profile': profileCard }">
    <header v-if="profileCard" class="payout__profile-heading">
      <h2 class="tcrm-role-section">{{ t("account.payoutInfo") }}</h2>
      <el-button
        v-if="accounts.length && !adding"
        type="primary"
        plain
        size="small"
        data-test="profile-add-payout"
        @click="adding = true"
      >
        + {{ t("payoutAccounts.create") }}
      </el-button>
    </header>
    <div v-if="!embedded" class="payout__head">
      <h1>{{ t("payoutAccounts.title") }}</h1>
      <el-button type="primary" data-test="create" @click="openCreate">
        {{ t("payoutAccounts.create") }}
      </el-button>
    </div>
    <el-alert
      v-if="listError"
      role="alert"
      type="error"
      :closable="false"
      :title="listError"
      data-test="list-error"
    />
    <el-button v-if="listError" :loading="loading" @click="load">{{
      t("account.retry")
    }}</el-button>

    <div v-if="!profileCard || accounts.length || loading" v-loading="loading" class="payout__list">
      <p
        v-if="embedded && !profileCard && !loading && !listError && !accounts.length"
        class="payout__empty"
      >
        {{ t("payoutAccounts.empty") }}
      </p>
      <el-empty
        v-if="!embedded && !loading && !accounts.length"
        :description="t('payoutAccounts.empty')"
      >
        <el-button type="primary" data-test="empty-create" @click="openCreate">{{
          t("payoutAccounts.create")
        }}</el-button>
      </el-empty>

      <el-card
        v-for="account in displayAccounts"
        :key="account.id"
        class="payout__card"
        shadow="never"
        :data-test="`account-${account.id}`"
      >
        <div v-if="embedded" class="payout__summary">
          <div class="payout__summary-heading">
            <strong data-test="type">{{
              profileCard && account.accountType === "USDT"
                ? typeText(account)
                : t(`payoutAccounts.type.${account.accountType}`)
            }}</strong>
            <el-tag
              v-if="account.defaultAccount"
              size="small"
              type="success"
              data-test="default-tag"
            >
              {{ t("payoutAccounts.defaultAccountLabel") }}
            </el-tag>
          </div>
          <div v-if="profileCard" class="payout__profile-account">
            <span class="payout__summary-account" data-test="account">
              {{
                visibleAccounts.has(account.id) ? account.account : account.maskedAccount || "••••"
              }}
            </span>
            <el-button
              link
              :aria-label="
                t(
                  visibleAccounts.has(account.id)
                    ? 'account.hidePayoutAccount'
                    : 'account.showPayoutAccount'
                )
              "
              @click="toggleAccountNumber(account.id)"
            >
              <el-icon><Hide v-if="visibleAccounts.has(account.id)" /><View v-else /></el-icon>
            </el-button>
            <el-button link :aria-label="t('common.copy')" @click="copyAccount(account)">
              <el-icon><CopyDocument /></el-icon>
            </el-button>
            <small v-if="account.holderName"
              >{{ t("payoutAccounts.holder") }} · {{ account.holderName }}</small
            >
          </div>
          <span v-else class="payout__summary-account" data-test="account">
            {{ account.maskedAccount || "••••"
            }}{{ account.holderName ? ` (${account.holderName})` : "" }}
          </span>
        </div>
        <template v-else>
          <div class="payout__card-head">
            <span class="payout__type" data-test="type">{{ typeText(account) }}</span>
            <span class="payout__tags">
              <el-tag v-if="account.defaultAccount" size="small" data-test="default-tag">
                {{ t("payoutAccounts.defaultTag") }}
              </el-tag>
            </span>
          </div>

          <dl class="payout__fields">
            <dt>{{ t("payoutAccounts.account") }}</dt>
            <dd class="payout__account">
              <span class="payout__account-value" data-test="account">{{ account.account }}</span>
              <el-button
                link
                type="primary"
                :aria-label="t('common.copy')"
                data-test="copy-account"
                @click="copyAccount(account)"
              >
                <el-icon><CopyDocument /></el-icon>
              </el-button>
            </dd>
            <template v-if="account.accountType === 'PAYPAL'">
              <dt>{{ t("payoutAccounts.holder") }}</dt>
              <dd>{{ account.holderName }}</dd>
            </template>
            <dt>{{ t("payoutAccounts.submittedAt") }}</dt>
            <dd data-test="submitted-at">{{ formatInstant(account.lastSubmittedAt) }}</dd>
          </dl>
        </template>

        <div class="payout__actions">
          <el-button
            v-if="account.qrFileId"
            link
            type="primary"
            data-test="view-qr"
            :loading="qrViewLoading && actingId === account.id"
            @click="viewQr(account)"
          >
            {{ t("payoutAccounts.viewQr") }}
          </el-button>
          <el-button link type="primary" data-test="edit" @click="openEdit(account)">
            {{ t("common.edit") }}
          </el-button>
          <el-button
            v-if="canSetDefault(account)"
            link
            type="primary"
            data-test="set-default"
            :loading="actingId === account.id"
            @click="setDefault(account)"
          >
            {{ t("payoutAccounts.setDefault") }}
          </el-button>
          <el-button
            link
            type="danger"
            data-test="disable"
            :loading="actingId === account.id"
            @click="disable(account)"
          >
            {{ t(embedded ? "payoutAccounts.deleteAccount" : "payoutAccounts.disable") }}
          </el-button>
        </div>
      </el-card>
    </div>

    <PayoutAccountDialog
      v-if="profileCard && !loading && !listError && (!accounts.length || adding)"
      :model-value="true"
      :account="null"
      inline
      profile-create
      :default-on-create="!accounts.length"
      @saved="onSaved"
      @update:model-value="adding = false"
    />
    <section v-if="embedded && !profileCard" class="payout__add">
      <h3>{{ t("payoutAccounts.createTitle") }}</h3>
      <PayoutAccountDialog :model-value="true" :account="null" inline @saved="onSaved" />
    </section>
    <PayoutAccountDialog
      v-model="dialogVisible"
      :account="editing"
      :append-to-body="embedded"
      @saved="onSaved"
      @conflict="onConflict"
    />

    <el-dialog
      :model-value="qrViewUrl !== null"
      :append-to-body="embedded"
      :title="t('payoutAccounts.qrTitle')"
      width="min(420px, calc(100vw - 24px))"
      @update:model-value="closeQrView"
      @closed="closeQrView"
    >
      <el-image
        v-if="qrViewUrl"
        class="payout__qr-view"
        :src="qrViewUrl"
        :preview-src-list="[qrViewUrl]"
        fit="contain"
        alt=""
      />
    </el-dialog>
  </section>
</template>

<style scoped>
.payout {
  display: flex;
  flex-direction: column;
  gap: var(--tcrm-space-4);
}
.payout__profile-heading,
.payout__profile-account {
  display: flex;
  flex-wrap: wrap;
  gap: var(--tcrm-space-2);
  align-items: center;
}
.payout__profile-heading {
  justify-content: space-between;
}
.payout__profile-heading h2 {
  margin: 0;
}
.payout--profile .payout__list {
  max-height: none;
}
.payout--profile .payout__card {
  background: var(--tcrm-color-card);
}
.payout--profile .payout__summary {
  flex-basis: 200px;
}
.payout__profile-account .el-button {
  margin: 0;
}
.payout__add {
  padding-top: var(--tcrm-space-3);
  border-top: 1px solid var(--tcrm-color-border);
}
.payout__add h3 {
  margin: 0 0 var(--tcrm-space-3);
}
.payout--embedded .payout__list {
  min-height: 0;
  max-height: 240px;
  overflow: auto;
}
.payout--embedded .payout__card {
  background: var(--tcrm-color-page);
}
.payout--embedded .payout__card:has([data-test="default-tag"]) {
  background: var(--tcrm-color-order-band);
}
.payout__empty {
  margin: 0;
  padding: var(--tcrm-space-3);
  color: var(--tcrm-color-text-secondary);
  text-align: center;
}
.payout--embedded :deep(.el-card__body) {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  justify-content: space-between;
  gap: var(--tcrm-space-2);
  padding: var(--tcrm-space-3);
}
.payout--embedded .payout__actions {
  margin: 0;
}
.payout__summary {
  min-width: 0;
  flex: 1 1 150px;
}
.payout__summary-heading {
  display: flex;
  align-items: center;
  gap: var(--tcrm-space-2);
  margin-bottom: var(--tcrm-space-1);
}
.payout__summary-account {
  overflow-wrap: anywhere;
  color: var(--tcrm-color-text-secondary);
}
.payout--embedded .payout__card:has([data-test="default-tag"]) {
  border-color: color-mix(in srgb, var(--tcrm-color-primary) 26%, var(--tcrm-color-card));
}
.payout__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--tcrm-space-3);
  flex-wrap: wrap;
}
.payout__head h1 {
  margin: 0;
  font-size: var(--tcrm-font-size-title);
  line-height: var(--tcrm-line-height-title);
}
.payout__limit {
  margin: calc(var(--tcrm-space-2) * -1) 0 0;
  color: var(--el-text-color-secondary);
}
.payout__list {
  display: flex;
  flex-direction: column;
  gap: var(--tcrm-space-3);
  min-height: 120px;
}
.payout__card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--tcrm-space-2);
  flex-wrap: wrap;
  margin-bottom: var(--tcrm-space-2);
}
.payout__type {
  font-weight: 600;
}
.payout__tags {
  display: inline-flex;
  gap: var(--tcrm-space-2);
}
.payout__fields {
  display: grid;
  grid-template-columns: minmax(110px, auto) minmax(0, 1fr);
  gap: var(--tcrm-space-2) var(--tcrm-space-4);
  margin: 0;
}
.payout__fields dt {
  color: var(--el-text-color-secondary);
}
.payout__fields dd {
  margin: 0;
  min-width: 0;
}
.payout__account {
  display: flex;
  align-items: flex-start;
  gap: var(--tcrm-space-1);
}
.payout__account-value {
  overflow-wrap: anywhere;
  font-family: var(--tcrm-font-sans);
}
.payout__actions {
  display: flex;
  flex-wrap: wrap;
  gap: var(--tcrm-space-1);
  margin-top: var(--tcrm-space-3);
}
.payout__qr-view {
  width: 100%;
  max-height: 70vh;
}
@media (max-width: 480px) {
  .payout__head .el-button {
    width: 100%;
  }
}
</style>
