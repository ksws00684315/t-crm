<script setup lang="ts">
import { Delete, Link, Lock, VideoPlay } from "@element-plus/icons-vue";
import { ElMessageBox } from "element-plus";
import { computed, onMounted, reactive, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { changePassword, getMe, updateMe, updateMyContactInfo } from "@/api/auth";
import CopyText from "@/components/CopyText.vue";
import PhoneNumberInput from "@/components/PhoneNumberInput.vue";
import { useSessionStore } from "@/stores/session";
import { validPassword } from "@/utils/auth";
import { useSubmission } from "@/utils/useSubmission";
import PayoutAccountsPage from "@/views/payout-accounts/index.vue";

defineOptions({ name: "AccountPage" });
const { t, te } = useI18n();
const session = useSessionStore();
const profile = reactive({ primaryPlatform: "TikTok", primaryHandle: "", customPlatform: "" });
const editingProfile = ref(false);
const passwordOpen = ref(false);
const oldPassword = ref("");
const newPassword = ref("");
const confirm = ref("");
const editingContact = ref(false);
const contactDraft = reactive({ phone: "", whatsapp: "" });
const contactErrors = reactive({ phone: "", whatsapp: "" });
const contactRequest = useSubmission();
const contactBusy = contactRequest.busy;
const contactError = contactRequest.errorText;
const contactFields = [
  { key: "phone", label: "account.phone", invalid: "register.phoneInvalid" },
  { key: "whatsapp", label: "account.whatsapp", invalid: "register.whatsappInvalid" }
] as const;
const profileSaved = ref(false);
const passwordChanged = ref(false);
const loadRequest = useSubmission();
const profileRequest = useSubmission();
const passwordRequest = useSubmission();
const profileBusy = profileRequest.busy;
const passwordBusy = passwordRequest.busy;
const loadError = loadRequest.errorText;
const profileError = profileRequest.errorText;
const passwordError = passwordRequest.errorText;
const profileLoading = loadRequest.busy;
const profileFieldErrors = reactive({ handle: "", platform: "" });
const passwordFieldErrors = reactive({ oldPassword: "", newPassword: "", confirm: "" });
const systemId = computed(() => session.kol?.systemId || session.kol?.kolCode || "—");
const hasPromotion = computed(() =>
  Boolean(session.kol?.primaryPlatform && session.kol?.primaryHandle)
);
const platforms = ["TikTok", "Instagram", "YouTube", "X", "Facebook", "Other"];
const badge = computed(() => {
  const kol = session.kol;
  if (
    kol?.reviewStatus === "APPROVED" &&
    kol.relationStatus === "PROMOTING" &&
    kol.loginStatus !== "FROZEN" &&
    kol.loginStatus !== "ABNORMAL"
  ) {
    return { text: t("account.verifiedPromotion"), tone: "success" as const };
  }
  if (!kol?.reviewStatus) return null;
  return {
    text: t(`account.status.${kol.reviewStatus}`),
    tone: kol.reviewStatus === "APPROVED" ? ("success" as const) : ("warning" as const)
  };
});
watch(
  () => [profile.primaryPlatform, profile.primaryHandle],
  () => {
    profileFieldErrors.handle = "";
  },
  { flush: "sync" }
);
watch(
  () => [oldPassword.value, newPassword.value, confirm.value],
  () => {
    Object.assign(passwordFieldErrors, { oldPassword: "", newPassword: "", confirm: "" });
  },
  { flush: "sync" }
);

watch(
  () => [profile.primaryPlatform, profile.customPlatform],
  () => {
    profileFieldErrors.platform = "";
  },
  { flush: "sync" }
);

function setPromotionDraft(platform?: string | null, handle?: string | null) {
  const known = !platform || platforms.includes(platform);
  profile.primaryPlatform = known ? platform || "TikTok" : "Other";
  profile.customPlatform = known ? "" : (platform ?? "");
  profile.primaryHandle = handle ?? "";
}

function platformLabel(value: string) {
  const key = `register.platforms.${value}`;
  return te(key) ? t(key) : value;
}

function load() {
  return loadRequest.submit(async () => {
    const me = await getMe();
    session.updateProfile(me);
    if (!hasPromotion.value) {
      setPromotionDraft(me.primaryPlatform, me.primaryHandle);
    }
  });
}
onMounted(load);

function editProfile() {
  setPromotionDraft(session.kol?.primaryPlatform, session.kol?.primaryHandle);
  profileSaved.value = false;
  profileRequest.failure.value = null;
  editingProfile.value = true;
}

function updatePromotion(primaryPlatform: string | null, primaryHandle: string | null) {
  if (contactBusy.value) return;
  return profileRequest.submit(async () => {
    session.updateProfile(await updateMe({ primaryPlatform, primaryHandle }));
    profileSaved.value = true;
    editingProfile.value = false;
    if (!primaryHandle) {
      setPromotionDraft();
    }
  });
}

function saveProfile() {
  const isOther = profile.primaryPlatform === "Other";
  const platform = (isOther ? profile.customPlatform : profile.primaryPlatform).trim();
  if (isOther && !platform) {
    profileFieldErrors.platform = "account.platformNameRequired";
    return;
  }
  if (platform.length > 32) {
    profileFieldErrors.platform = "errors.field";
    return;
  }
  const handle = profile.primaryHandle.trim();
  if (handle.length > 128) {
    profileFieldErrors.handle = "errors.field";
    return;
  }
  if (Boolean(platform) !== Boolean(handle)) {
    profileFieldErrors.handle = "register.socialPairRequired";
    return;
  }
  return updatePromotion(platform || null, handle || null);
}

async function removePromotion() {
  try {
    await ElMessageBox.confirm(
      t("account.removePromotionConfirm"),
      t("account.promotionAccounts"),
      {
        type: "warning"
      }
    );
  } catch {
    return;
  }
  await updatePromotion(null, null);
}

function editContact() {
  for (const { key } of contactFields) {
    contactDraft[key] = session.kol?.[key] ?? "";
    contactErrors[key] = "";
  }
  contactRequest.failure.value = null;
  editingContact.value = true;
}

function saveContact() {
  if (profileBusy.value) return;
  const phone = contactDraft.phone.trim();
  const whatsapp = contactDraft.whatsapp.trim();
  for (const { key, invalid } of contactFields) {
    const value = contactDraft[key].trim();
    contactErrors[key] = value && !/^\+[0-9]{8,15}$/.test(value) ? invalid : "";
  }
  if (contactErrors.phone || contactErrors.whatsapp) return;
  return contactRequest.submit(async () => {
    session.updateProfile(
      await updateMyContactInfo({ phone: phone || null, whatsapp: whatsapp || null })
    );
    editingContact.value = false;
  });
}

function openPassword() {
  passwordChanged.value = false;
  passwordRequest.failure.value = null;
  oldPassword.value = "";
  newPassword.value = "";
  confirm.value = "";
  passwordOpen.value = true;
}
function savePassword() {
  passwordChanged.value = false;
  passwordRequest.failure.value = null;
  passwordFieldErrors.oldPassword = "";
  passwordFieldErrors.newPassword = "";
  passwordFieldErrors.confirm = "";
  if (!validPassword(oldPassword.value)) {
    passwordFieldErrors.oldPassword = "auth.passwordRule";
    return;
  }
  if (!validPassword(newPassword.value)) {
    passwordFieldErrors.newPassword = "auth.passwordRule";
    return;
  }
  if (newPassword.value !== confirm.value) {
    passwordFieldErrors.confirm = "auth.passwordMismatch";
    return;
  }
  return passwordRequest.submit(async () => {
    session.acceptSession(
      await changePassword({ oldPassword: oldPassword.value, newPassword: newPassword.value })
    );
    oldPassword.value = "";
    newPassword.value = "";
    confirm.value = "";
    passwordChanged.value = true;
  });
}
</script>

<template>
  <section class="account-page" data-test="account-page">
    <h1 class="account-page__title">{{ t("account.title") }}</h1>
    <el-alert v-if="loadError" type="error" :closable="false" :title="loadError" />
    <el-button v-if="loadError" :loading="profileLoading" data-test="load-retry" @click="load">{{
      t("account.retry")
    }}</el-button>
    <el-skeleton v-if="profileLoading" :rows="4" animated />
    <template v-else-if="session.kol">
      <section class="section-card" data-test="identity-card">
        <header class="identity-heading">
          <span class="identity-avatar" aria-hidden="true">{{
            session.kol.name.trim().slice(0, 1).toUpperCase()
          }}</span>
          <div class="identity-name">
            <strong class="identity-name__value tcrm-role-section" data-test="profile-name">{{
              session.kol.name
            }}</strong>
            <small class="identity-lock"
              ><el-icon><Lock /></el-icon>{{ t("account.nicknameHint") }}</small
            >
          </div>
          <el-tag v-if="badge" :type="badge.tone" round>{{ badge.text }}</el-tag>
        </header>
        <el-form class="identity-contact-form" @submit.prevent="saveContact">
          <dl class="identity-values">
            <div class="identity-chip">
              <dt>{{ t("account.creatorId") }}</dt>
              <dd><CopyText :value="systemId" data-test="profile-system-id" /></dd>
            </div>
            <div class="identity-chip">
              <dt>{{ t("account.email") }}</dt>
              <dd><CopyText :value="session.kol.email" data-test="profile-email" /></dd>
            </div>
            <div class="identity-chip identity-chip--rate" data-test="commission-rate">
              <dt>{{ t("account.commissionRate") }}</dt>
              <dd>
                {{
                  session.kol.commissionRate == null
                    ? t("account.ratePending")
                    : `${session.kol.commissionRate}%`
                }}
              </dd>
            </div>
            <div
              v-for="field in contactFields"
              :key="field.key"
              class="identity-chip"
              :class="{ 'identity-chip--editing': editingContact }"
            >
              <dt>{{ t(field.label) }}</dt>
              <dd>
                <el-form-item
                  v-if="editingContact"
                  :error="contactErrors[field.key] ? t(contactErrors[field.key]) : undefined"
                >
                  <PhoneNumberInput
                    v-model="contactDraft[field.key]"
                    :input-id="`contact-input-${field.key}`"
                    :aria-label="t(field.label)"
                    :placeholder="t('account.optionalNumberPlaceholder')"
                    :data-test="`contact-input-${field.key}`"
                    :disabled="contactBusy"
                    @update:model-value="contactErrors[field.key] = ''"
                  />
                </el-form-item>
                <CopyText
                  v-else-if="session.kol[field.key]"
                  :value="session.kol[field.key]"
                  :data-test="`contact-value-${field.key}`"
                />
                <span v-else :data-test="`contact-value-${field.key}`">{{
                  t("account.contactEmpty")
                }}</span>
              </dd>
            </div>
          </dl>
          <el-alert
            v-if="editingContact && contactError"
            class="contact-error"
            type="error"
            :closable="false"
            :title="contactError"
          />
          <div class="contact-actions">
            <template v-if="editingContact">
              <el-button size="small" :disabled="contactBusy" @click="editingContact = false">{{
                t("common.cancel")
              }}</el-button>
              <el-button
                type="primary"
                native-type="submit"
                size="small"
                :loading="contactBusy"
                :disabled="profileBusy"
                data-test="save-contact-info"
                >{{ t("common.save") }}</el-button
              >
            </template>
            <el-button
              v-else
              link
              type="primary"
              data-test="edit-contact-info"
              @click="editContact"
            >
              {{ t("account.editContactInfo") }}
            </el-button>
          </div>
        </el-form>
      </section>

      <section class="section-card" data-test="promotion-card">
        <h2 class="tcrm-role-section">{{ t("account.promotionAccounts") }}</h2>
        <el-alert
          v-if="profileSaved"
          type="success"
          :closable="false"
          :title="t('account.profileSaved')"
        />
        <el-alert
          v-if="profileError"
          type="error"
          :closable="false"
          :title="profileError"
          show-icon
        />
        <el-form
          v-if="!hasPromotion || editingProfile"
          class="promotion-form"
          label-position="top"
          @submit.prevent="saveProfile"
        >
          <el-form-item :label="t('account.primaryPlatform')">
            <el-radio-group
              v-model="profile.primaryPlatform"
              class="platforms"
              data-test="profile-platform"
            >
              <el-radio-button v-for="platform in platforms" :key="platform" :value="platform">
                {{ platformLabel(platform) }}
              </el-radio-button>
            </el-radio-group>
          </el-form-item>
          <el-form-item
            v-if="profile.primaryPlatform === 'Other'"
            :label="t('account.platformName')"
            :error="profileFieldErrors.platform ? t(profileFieldErrors.platform) : undefined"
          >
            <el-input
              v-model="profile.customPlatform"
              maxlength="32"
              data-test="profile-custom-platform"
            />
          </el-form-item>
          <el-form-item
            :label="t('account.primaryHandle')"
            :error="profileFieldErrors.handle ? t(profileFieldErrors.handle) : undefined"
          >
            <el-input
              v-model="profile.primaryHandle"
              :placeholder="t('account.promotionPlaceholder')"
              maxlength="128"
              data-test="profile-handle"
            />
          </el-form-item>
          <div class="promotion-actions">
            <el-button v-if="hasPromotion" @click="editingProfile = false">{{
              t("common.cancel")
            }}</el-button>
            <el-button
              type="primary"
              :loading="profileBusy"
              :disabled="contactBusy"
              data-test="profile-save"
              @click="saveProfile"
              >{{ t("common.save") }}</el-button
            >
          </div>
        </el-form>
        <div v-else class="promotion-entry" data-test="promotion-entry">
          <span class="promotion-icon" aria-hidden="true">
            <el-icon
              ><VideoPlay v-if="session.kol.primaryPlatform === 'YouTube'" /><Link v-else
            /></el-icon>
          </span>
          <div class="promotion-entry__identity">
            <el-tag type="info" size="small">{{
              platformLabel(session.kol.primaryPlatform ?? "")
            }}</el-tag>
            <CopyText :value="session.kol.primaryHandle ?? ''" />
          </div>
          <div class="promotion-actions">
            <el-button
              size="small"
              data-test="promotion-edit"
              :disabled="profileBusy"
              @click="editProfile"
              >{{ t("common.edit") }}</el-button
            >
            <el-button
              link
              type="danger"
              :aria-label="t('payoutAccounts.deleteAccount')"
              :disabled="profileBusy"
              @click="removePromotion"
              ><el-icon><Delete /></el-icon
            ></el-button>
          </div>
        </div>
      </section>

      <section class="section-card" data-test="payout-card">
        <PayoutAccountsPage embedded profile-card />
      </section>
      <footer class="password-link">
        <el-button link data-test="open-password" @click="openPassword"
          ><el-icon><Lock /></el-icon>{{ t("account.changePassword") }}</el-button
        >
      </footer>
      <el-dialog
        v-model="passwordOpen"
        :title="t('account.changePassword')"
        width="min(420px, calc(100vw - 24px))"
        :close-on-click-modal="false"
      >
        <el-alert
          v-if="passwordChanged"
          type="success"
          :closable="false"
          :title="t('account.passwordChanged')"
        />
        <el-alert
          v-if="passwordError"
          type="error"
          :closable="false"
          :title="passwordError"
          show-icon
        />
        <p>{{ t("auth.passwordRule") }}</p>
        <el-form data-test="password-form" label-position="top" @submit.prevent="savePassword">
          <div class="form-grid">
            <el-form-item
              :label="t('account.oldPassword')"
              :error="
                passwordFieldErrors.oldPassword ? t(passwordFieldErrors.oldPassword) : undefined
              "
              ><el-input
                v-model="oldPassword"
                id="old-password"
                type="password"
                autocomplete="current-password"
                show-password
            /></el-form-item>
            <el-form-item
              :label="t('auth.newPassword')"
              :error="
                passwordFieldErrors.newPassword ? t(passwordFieldErrors.newPassword) : undefined
              "
              ><el-input
                v-model="newPassword"
                id="new-password"
                type="password"
                autocomplete="new-password"
                show-password
            /></el-form-item>
            <el-form-item
              :label="t('auth.confirmPassword')"
              :error="passwordFieldErrors.confirm ? t(passwordFieldErrors.confirm) : undefined"
              ><el-input
                v-model="confirm"
                id="confirm-password"
                type="password"
                autocomplete="new-password"
                show-password
            /></el-form-item>
          </div>
          <el-button type="primary" :loading="passwordBusy" @click="savePassword">{{
            t("account.changePassword")
          }}</el-button>
        </el-form>
      </el-dialog>
    </template>
  </section>
</template>

<style scoped>
.account-page {
  display: grid;
  gap: var(--tcrm-space-4);
  width: min(100%, 640px);
  min-width: 0;
  margin-inline: auto;
}
.account-page__title,
.section-card h2 {
  margin: 0;
}
.section-card {
  display: grid;
  min-width: 0;
  gap: var(--tcrm-space-3);
  padding: var(--tcrm-space-4);
  border: 1px solid var(--tcrm-color-border);
  border-radius: var(--tcrm-radius-card);
  background: var(--tcrm-color-card);
}
.identity-heading,
.identity-name,
.identity-chip,
.promotion-entry,
.promotion-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--tcrm-space-2);
}
.identity-heading {
  gap: var(--tcrm-space-3);
}
.identity-name {
  flex: 1 1 135px;
  min-width: 0;
}
.identity-name__value {
  overflow-wrap: anywhere;
}
.identity-avatar,
.promotion-icon {
  display: grid;
  flex: none;
  width: 42px;
  height: 42px;
  place-items: center;
  border-radius: 50%;
  color: var(--tcrm-color-primary-text);
  background: var(--tcrm-color-order-band);
  font-weight: 600;
}
.identity-lock,
.identity-chip {
  padding: var(--tcrm-space-1) var(--tcrm-space-2);
  border-radius: var(--tcrm-radius-control);
  color: var(--tcrm-color-text-secondary);
  background: var(--tcrm-color-page);
}
.identity-lock .el-icon {
  margin-inline-end: var(--tcrm-space-1);
}
.identity-values {
  display: grid;
  margin: 0;
  justify-items: start;
  gap: var(--tcrm-space-2);
  padding-top: var(--tcrm-space-3);
  border-top: 1px solid var(--tcrm-color-border);
}
.identity-chip {
  flex-wrap: nowrap;
  min-width: 0;
  max-width: 100%;
}
.identity-chip dt {
  flex: none;
  font-weight: 600;
}
.identity-chip dd {
  min-width: 0;
  margin: 0;
}
.identity-chip--editing {
  width: min(100%, 420px);
  align-items: flex-start;
}
.identity-chip--editing dt {
  padding-top: var(--tcrm-space-1);
}
.identity-chip--editing dd {
  flex: 1;
}
.identity-chip--editing :deep(.el-form-item) {
  margin-bottom: 0;
}
.identity-chip--editing :deep(.el-form-item__error) {
  position: static;
}
.contact-actions {
  display: flex;
  justify-content: flex-end;
  margin-top: var(--tcrm-space-2);
}
.contact-error {
  margin-top: var(--tcrm-space-2);
}
.identity-chip--rate {
  border-radius: 999px;
  background: var(--tcrm-color-order-band);
  color: var(--tcrm-color-primary-text);
}
.promotion-form,
.promotion-entry {
  min-width: 0;
  padding: var(--tcrm-space-3);
  border: 1px solid var(--tcrm-color-border);
  border-radius: var(--tcrm-radius-control);
}
.promotion-form {
  background: var(--tcrm-color-page);
}
.platforms {
  gap: var(--tcrm-space-2);
}
.platforms :deep(.el-radio-button__inner) {
  border: 1px solid var(--tcrm-color-border);
  border-radius: var(--tcrm-radius-control);
  box-shadow: none;
}
.platforms :deep(.is-active .el-radio-button__inner) {
  border-color: var(--tcrm-color-primary);
  background: var(--tcrm-color-order-band);
  color: var(--tcrm-color-primary-text);
}
.promotion-entry__identity {
  display: grid;
  justify-items: start;
  flex: 1 1 130px;
  gap: var(--tcrm-space-1);
  min-width: 0;
}
.promotion-icon {
  width: 36px;
  height: 36px;
  border-radius: var(--tcrm-radius-control);
}
.promotion-actions {
  justify-content: flex-end;
}
.promotion-actions .el-button {
  margin: 0;
}
.password-link {
  text-align: center;
}
.password-link .el-icon {
  margin-inline-end: var(--tcrm-space-1);
}
</style>
