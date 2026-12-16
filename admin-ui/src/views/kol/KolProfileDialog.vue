<script setup lang="ts">
import "./creator-config-dialog.css";
import CopyText from "@/components/CopyText.vue";
import PhoneNumberInput from "@/components/PhoneNumberInput.vue";
import { ElMessage, ElMessageBox } from "element-plus";
import type { FormInstance, FormRules } from "element-plus";
import { computed, nextTick, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { editKol, resetKolPassword, reviewKol } from "@/api/kol/kol";
import type { KolVO } from "@/api/types";
import { useUserStore } from "@/stores/user";
import { ApiError } from "@/utils/http/error";
import { validateKolName, validateWhatsapp } from "@/utils/kol-validation";
import { notifyError } from "@/utils/notify";
import { accessOf } from "@/utils/permission";
import { rule } from "@/utils/validation";

defineOptions({ name: "KolProfileDialog" });

/**
 * Profile edit and review share one field set (task 32 §2.2, after 04.02): editable name,
 * WhatsApp, phone, main platform and handle; email and creator ID are read-only. Review mode
 * saves through the review endpoint, so the first save flips the status to approved.
 *
 * Task 156: the dialog opens as a read-only detail view once the profile has been filled in —
 * Edit switches the three groups to the form. The inviter comes from the current BD and stays
 * read-only. Business Discord and WhatsApp accounts are recorded per creator; review mode edits
 * them too (task 176), edit mode through the ordinary edit endpoint.
 */
const props = defineProps<{
  modelValue: boolean;
  kol: KolVO | null;
  /** Review mode: saves via `POST /review` and approves the creator. */
  review?: boolean;
}>();
const emit = defineEmits<{
  (event: "update:modelValue", value: boolean): void;
  (event: "saved"): void;
}>();

const { t } = useI18n();
const me = useUserStore();

const formRef = ref<FormInstance>();
const saving = ref(false);
/** False = read-only view; the Edit button flips it for this opening only. */
const editing = ref(false);
const form = ref({
  name: "",
  whatsapp: "",
  discord: "",
  phone: "",
  platform: "",
  handle: "",
  socialUrl: "",
  bdDiscord: "",
  referrer: "",
  referrerCommission: "",
  bdWhatsapp: ""
});

const socialHomepage = computed(() => form.value.socialUrl);
const profileEditable = computed(() => Boolean(props.review) || editing.value);
const title = computed(() =>
  props.review
    ? t("kol.reviewTitle", { code: props.kol?.kolCode ?? "" })
    : t(editing.value ? "kol.editProfileTitle" : "kol.actionEdit")
);

/** One-time plaintext of the last super-administrator reset; cleared whenever the dialog opens. */
const resetResult = ref<string | null>(null);
const resetResultRef = ref<HTMLElement>();
const resetting = ref(false);

/**
 * Super administrator only (task 147); review mode stays on its approve action, and an account
 * still waiting for its invitation has no password to reset.
 */
const canResetPassword = computed(
  () => !props.review && accessOf(me.user).isSuperAdmin && props.kol?.accountStatus === 1
);

const reviewPlatforms = ["TikTok", "Instagram", "YouTube", "X", "Facebook", "Other"];
const needsPlatform = computed(() =>
  Boolean(form.value.handle.trim() || form.value.socialUrl.trim())
);
const needsHandle = computed(() =>
  Boolean(form.value.platform.trim() || form.value.socialUrl.trim())
);
const rules = computed<FormRules>(() => ({
  name: [{ required: profileEditable.value, ...rule(validateKolName) }],
  platform: [
    {
      required: profileEditable.value && needsPlatform.value,
      ...rule(value => {
        if (!value.trim())
          return needsPlatform.value ? t("validation.socialPlatformRequired") : null;
        if (props.review && !reviewPlatforms.includes(value.trim()))
          return t("kol.reviewPlatformInvalid");
        return value.trim().length > 32 ? t("validation.socialPlatformTooLong") : null;
      })
    }
  ],
  handle: [
    {
      required: profileEditable.value && needsHandle.value,
      ...rule(value => {
        if (!value.trim()) return needsHandle.value ? t("validation.socialHandleRequired") : null;
        return [...value.trim()].length > (props.review ? 64 : 128)
          ? t("kol.profileHandleTooLong", { max: props.review ? 64 : 128 })
          : null;
      })
    }
  ],
  whatsapp: [rule(validateWhatsapp)],
  phone: [rule(validateWhatsapp)],
  socialUrl: [
    {
      type: "url",
      pattern: new RegExp("^https://\\S+$"),
      message: t("kol.socialUrlInvalid"),
      trigger: "blur"
    }
  ]
}));

function primaryAccount(kol: KolVO | null) {
  return kol?.socialAccounts.find(account => account.primary) ?? null;
}

function text(value: string): string {
  return value.trim() ? value : "—";
}

watch(
  () => props.modelValue,
  open => {
    if (!open) return;
    const kol = props.kol;
    const primary = primaryAccount(kol);
    form.value.name = kol?.name ?? "";
    form.value.whatsapp = kol?.whatsapp ?? "";
    form.value.discord = kol?.discord ?? "";
    form.value.phone = kol?.phone ?? "";
    form.value.platform = primary?.platform ?? "";
    form.value.handle = primary?.handle ?? "";
    form.value.socialUrl = primary?.url ?? "";
    form.value.bdDiscord = kol?.bdDiscord ?? "";
    form.value.referrer = kol?.referrer ?? "";
    form.value.referrerCommission = kol?.referrerCommission ?? "";
    form.value.bdWhatsapp = kol?.bdWhatsapp ?? "";
    editing.value = Boolean(props.review);
    resetResult.value = null;
    formRef.value?.clearValidate();
  }
);

function close() {
  emit("update:modelValue", false);
}

/**
 * Super-administrator password reset (task 147): a second confirmation first, then the backend
 * replaces the password with a generated one. The plaintext comes back once and is shown here
 * until the dialog closes; nothing else (no mail, no log) carries it.
 */
async function resetPassword() {
  const kol = props.kol;
  if (!kol || resetting.value) return;
  try {
    await ElMessageBox.confirm(
      t("kol.confirmResetPassword", { code: kol.kolCode, name: kol.name }),
      t("kol.resetPasswordTitle"),
      { type: "warning" }
    );
  } catch {
    return; // cancelled
  }
  resetting.value = true;
  try {
    const result = await resetKolPassword(kol.id);
    resetResult.value = result.password;
    ElMessage.success(t("kol.resetPasswordDone"));
    await nextTick();
    resetResultRef.value?.focus();
  } catch (error) {
    notifyError(error);
  } finally {
    resetting.value = false;
  }
}

/**
 * Keeps every stored social account and only rewrites the primary one, so the ordinary edit
 * endpoint (`PUT /kol/kols/{id}`) carries fields this dialog does not show unchanged.
 */
function socialAccountsForEdit() {
  const kol = props.kol;
  if (!kol) return [];
  const rest = kol.socialAccounts
    .filter(account => !account.primary)
    .map(account => ({
      platform: account.platform,
      handle: account.handle,
      url: account.url,
      followers: account.followers,
      primary: false
    }));
  if (!form.value.platform.trim() && !form.value.handle.trim() && !form.value.socialUrl.trim())
    return rest;
  return [
    {
      platform: form.value.platform.trim(),
      handle: form.value.handle.trim(),
      url: form.value.socialUrl.trim() || null,
      followers: primaryAccount(kol)?.followers ?? null,
      primary: true
    },
    ...rest
  ];
}

async function submit() {
  const kol = props.kol;
  if (!kol || saving.value) return;
  const valid = formRef.value ? await formRef.value.validate().catch(() => false) : false;
  if (!valid) return;
  saving.value = true;
  try {
    if (props.review) {
      await reviewKol(kol.id, {
        name: form.value.name.trim(),
        phone: form.value.phone.trim() || null,
        whatsapp: form.value.whatsapp.trim() || null,
        discord: form.value.discord.trim() || null,
        primaryPlatform: form.value.platform.trim() || null,
        primaryHandle: form.value.handle.trim() || null,
        primaryUrl: form.value.socialUrl.trim() || null,
        country: kol.country,
        remark: kol.remark,
        bdDiscord: form.value.bdDiscord.trim() || null,
        referrer: form.value.referrer.trim() || null,
        referrerCommission: form.value.referrerCommission.trim() || null,
        bdWhatsapp: form.value.bdWhatsapp.trim() || null
      });
      ElMessage.success(t("kol.reviewApproved"));
    } else {
      await editKol(kol.id, {
        name: form.value.name.trim(),
        country: kol.country,
        socialAccounts: socialAccountsForEdit(),
        remark: kol.remark,
        whatsapp: form.value.whatsapp.trim() || null,
        discord: form.value.discord.trim() || null,
        phone: form.value.phone.trim() || null,
        bdDiscord: form.value.bdDiscord.trim() || null,
        referrer: form.value.referrer.trim() || null,
        referrerCommission: form.value.referrerCommission.trim() || null,
        bdWhatsapp: form.value.bdWhatsapp.trim() || null
      });
      ElMessage.success(t("kol.saved"));
    }
    emit("saved");
    close();
  } catch (error) {
    if (
      props.review &&
      error instanceof ApiError &&
      error.errorCode === "KOL_REVIEW_ALREADY_DONE"
    ) {
      ElMessage.info(t("kol.reviewAlreadyDone"));
      emit("saved");
      close();
    } else {
      notifyError(error);
    }
  } finally {
    saving.value = false;
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="title"
    class="kol-profile-dialog creator-config-dialog"
    width="min(880px, calc(100vw - 32px))"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <template #header>
      <div class="creator-config-heading">
        <span class="el-dialog__title">{{ title }}</span>
        <el-tag v-if="!profileEditable" type="info" effect="light" size="small">{{
          t("kol.readOnlyPreview")
        }}</el-tag>
      </div>
    </template>
    <div
      v-if="resetResult"
      ref="resetResultRef"
      class="reset-result"
      tabindex="-1"
      data-test="reset-password-result"
    >
      <p class="reset-hint">{{ t("kol.resetPasswordResultHint") }}</p>
      <CopyText :value="resetResult" hide-tooltip />
    </div>

    <el-form
      ref="formRef"
      :model="form"
      :rules="rules"
      :data-test="profileEditable ? undefined : 'profile-view'"
      :class="{ 'profile-layout--view': !profileEditable }"
      class="profile-layout creator-config-stack"
      label-position="top"
      scroll-to-error
      @submit.prevent
    >
      <section class="creator-config-section profile-section profile-section--identity">
        <div class="profile-identity-fields">
          <el-form-item :label="t('kol.kolName')" prop="name">
            <el-input
              v-if="profileEditable"
              v-model="form.name"
              data-test="profile-name"
              maxlength="64"
            />
            <span v-else class="profile-value" data-test="profile-view-name">{{
              text(form.name)
            }}</span>
          </el-form-item>
          <el-form-item :label="t('kol.referrer')">
            <el-input
              v-if="profileEditable"
              v-model="form.referrer"
              maxlength="64"
              data-test="profile-referrer"
            />
            <span v-else class="profile-value" data-test="profile-view-referrer">{{
              text(form.referrer)
            }}</span>
          </el-form-item>
          <el-form-item :label="t('order.kolCode')">
            <div class="profile-value creator-config-code" data-test="profile-code">
              <CopyText v-if="kol?.kolCode" :value="kol.kolCode" hide-tooltip />
              <span v-else>—</span>
            </div>
          </el-form-item>
          <el-form-item :label="t('kol.referrerCommission')">
            <el-input
              v-if="profileEditable"
              v-model="form.referrerCommission"
              maxlength="64"
              data-test="profile-referrerCommission"
            />
            <span v-else class="profile-value" data-test="profile-view-referrerCommission">{{
              text(form.referrerCommission)
            }}</span>
          </el-form-item>
          <div class="profile-social-panel">
            <el-form-item :label="t('kol.platformLabel')" prop="platform">
              <el-select
                v-if="profileEditable && review"
                v-model="form.platform"
                clearable
                data-test="profile-platform"
                :placeholder="t('kol.platformPlaceholder')"
              >
                <el-option
                  v-for="platform in reviewPlatforms"
                  :key="platform"
                  :label="platform"
                  :value="platform"
                />
              </el-select>
              <el-input
                v-else-if="profileEditable"
                v-model="form.platform"
                data-test="profile-platform"
                maxlength="32"
                :placeholder="t('kol.platformPlaceholder')"
              />
              <div v-else class="profile-value">
                <span v-if="form.platform">{{ form.platform }}</span>
                <span v-else>—</span>
              </div>
            </el-form-item>
            <el-form-item :label="t('kol.handleLabel')" prop="handle">
              <el-input
                v-if="profileEditable"
                v-model="form.handle"
                data-test="profile-handle"
                :maxlength="review ? 64 : 128"
                :placeholder="t('kol.handlePlaceholder')"
              />
              <div v-else class="profile-value">
                <CopyText v-if="form.handle" :value="form.handle" hide-tooltip />
                <span v-else>—</span>
              </div>
            </el-form-item>
            <el-form-item :label="t('kol.socialHomepage')" prop="socialUrl">
              <el-input
                v-if="profileEditable"
                v-model="form.socialUrl"
                maxlength="512"
                data-test="profile-social-url"
                placeholder="https://"
              />
              <div
                v-else
                class="profile-value profile-homepage"
                data-test="profile-social-url-view"
              >
                <template v-if="socialHomepage">
                  <a :href="socialHomepage" target="_blank" rel="noopener noreferrer">{{
                    socialHomepage
                  }}</a>
                  <CopyText :value="socialHomepage" hide-tooltip class="profile-url-copy" />
                </template>
                <span v-else>—</span>
              </div>
            </el-form-item>
          </div>
        </div>
      </section>

      <section class="creator-config-section profile-section profile-section--contact">
        <h2 class="profile-section__title creator-config-section-title">
          {{ t("kol.profileContact") }}
        </h2>
        <el-form-item :label="t('common.email')">
          <div class="profile-value" data-test="profile-email">
            <CopyText v-if="kol?.email" :value="kol.email" hide-tooltip />
            <span v-else>—</span>
          </div>
        </el-form-item>
        <el-form-item :label="t('kol.creatorDiscord')" prop="discord">
          <el-input
            v-if="profileEditable"
            v-model="form.discord"
            data-test="profile-discord"
            maxlength="64"
            :placeholder="t('kol.creatorDiscordPlaceholder')"
          />
          <div v-else class="profile-value" data-test="profile-discord-view">
            <span v-if="form.discord">{{ form.discord }}</span>
            <span v-else>—</span>
          </div>
        </el-form-item>
        <el-form-item :label="t('kol.whatsapp')" prop="whatsapp">
          <PhoneNumberInput
            v-if="profileEditable"
            v-model="form.whatsapp"
            data-test="profile-whatsapp"
            :placeholder="t('kol.whatsappPlaceholder')"
            show-region
          />
          <div v-else class="profile-value">
            <span v-if="form.whatsapp">{{ form.whatsapp }}</span>
            <span v-else>—</span>
          </div>
        </el-form-item>
        <el-form-item :label="t('kol.phone')" prop="phone">
          <PhoneNumberInput
            v-if="profileEditable"
            v-model="form.phone"
            data-test="profile-phone"
            :placeholder="t('kol.phonePlaceholder')"
            show-region
          />
          <div v-else class="profile-value">
            <span v-if="form.phone">{{ form.phone }}</span>
            <span v-else>—</span>
          </div>
        </el-form-item>
      </section>

      <section
        class="creator-config-section profile-section profile-section--inviter"
        :data-test="profileEditable ? undefined : 'inviter-view'"
      >
        <h2 class="profile-section__title creator-config-section-title">
          {{ t("kol.tabInviter") }}
        </h2>
        <el-form-item :label="t('kol.inviter')">
          <div class="profile-value">
            <div data-test="profile-inviter">
              {{ kol?.bdUserName || t("kol.profileNoInviter") }}
            </div>
          </div>
        </el-form-item>
        <el-form-item :label="t('kol.profileBusinessDiscord')">
          <el-input
            v-if="profileEditable"
            v-model="form.bdDiscord"
            data-test="profile-bd-discord"
            maxlength="64"
            :placeholder="t('kol.bdDiscordPlaceholder')"
          />
          <div v-else class="profile-value" data-test="profile-bd-discord-view">
            <CopyText v-if="form.bdDiscord" :value="form.bdDiscord" hide-tooltip />
            <span v-else>—</span>
          </div>
        </el-form-item>
        <el-form-item :label="t('kol.profileBusinessWhatsapp')">
          <el-input
            v-if="profileEditable"
            v-model="form.bdWhatsapp"
            data-test="profile-bd-whatsapp"
            maxlength="64"
            :placeholder="t('kol.bdWhatsappPlaceholder')"
          />
          <div v-else class="profile-value" data-test="profile-bd-whatsapp-view">
            <CopyText v-if="form.bdWhatsapp" :value="form.bdWhatsapp" hide-tooltip />
            <span v-else>—</span>
          </div>
        </el-form-item>
      </section>
    </el-form>

    <template #footer>
      <div class="profile-actions">
        <el-button
          v-if="canResetPassword"
          type="danger"
          link
          data-test="reset-password"
          :loading="resetting"
          @click="resetPassword"
        >
          {{ t("kol.resetPassword") }}
        </el-button>
        <div class="profile-actions__main">
          <el-button @click="close">{{
            profileEditable ? t("common.cancel") : t("common.close")
          }}</el-button>
          <el-button
            v-if="!profileEditable"
            type="primary"
            data-test="profile-edit"
            @click="editing = true"
          >
            {{ t("kol.editProfile") }}
          </el-button>
          <el-button
            v-else
            type="primary"
            data-test="profile-save"
            :loading="saving"
            @click="submit"
          >
            {{ review ? t("kol.approveReview") : t("common.save") }}
          </el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.profile-layout {
  display: grid;
  grid-template-columns: minmax(0, 1.25fr) minmax(0, 1fr);
  align-items: stretch;
}
.profile-section--identity :deep(.el-form-item) {
  flex-direction: row;
  align-items: flex-start;
  gap: var(--tcrm-space-3);
}
.profile-section--identity :deep(.el-form-item__label) {
  flex: 0 0 120px;
  margin: 0;
  height: auto;
}
.profile-section--identity :deep(.el-form-item__content) {
  flex: 1;
  min-width: 0;
}
.profile-homepage {
  display: flex;
  align-items: center;
  gap: var(--tcrm-space-2);
}
.profile-homepage a {
  overflow-wrap: anywhere;
  min-width: 0;
}
.profile-url-copy :deep(.copy-text__value) {
  display: none;
}
@media (max-width: 480px) {
  .profile-section--identity :deep(.el-form-item__label) {
    flex-basis: 76px;
  }
}
.profile-section--identity {
  grid-column: 1 / -1;
}
@media (max-width: 700px) {
  .profile-layout {
    grid-template-columns: minmax(0, 1fr);
  }
}
.profile-section--identity {
  display: flex;
  gap: var(--tcrm-space-4);
}
.profile-identity-fields {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  column-gap: var(--tcrm-space-4);
  flex: 1;
  min-width: 0;
}
.profile-social-panel {
  grid-column: 1/-1;
}
.profile-identity-fields .profile-value {
  overflow-wrap: anywhere;
}
@media (max-width: 700px) {
  .profile-identity-fields {
    grid-template-columns: minmax(0, 1fr);
  }
}
.profile-section--identity .profile-identity-fields .profile-social-panel :deep(.el-form-item) {
  margin-bottom: var(--tcrm-space-2);
}
.profile-section--identity
  .profile-identity-fields
  .profile-social-panel
  :deep(.el-form-item:last-child) {
  margin-bottom: 0;
}
.profile-social-panel {
  margin-top: var(--tcrm-space-3);
  padding: var(--tcrm-space-3);
  border: 1px solid var(--tcrm-color-border);
  border-radius: var(--tcrm-radius-control);
  background: var(--tcrm-color-page);
}

.profile-section :deep(.el-form-item__label) {
  color: var(--tcrm-color-text-secondary);
}
.kol-profile-dialog .profile-section :deep(.el-form-item) {
  margin-bottom: var(--tcrm-space-3);
}
.kol-profile-dialog .profile-section :deep(.el-form-item__label) {
  margin-bottom: var(--tcrm-space-1);
}
.profile-section :deep(.el-form-item:last-child) {
  margin-bottom: 0;
}
@media (max-width: 480px) {
  .profile-section--identity {
    gap: var(--tcrm-space-2);
  }
}
.profile-section--inviter .profile-section__title::before {
  background: var(--tcrm-color-text-secondary);
}
.profile-section__title {
  margin: 0 0 var(--tcrm-space-4);
}
.profile-section--identity [data-test="profile-view-name"] {
  font-size: var(--tcrm-font-size-section);
  font-weight: 600;
}

.profile-value {
  min-width: 0;
  color: var(--tcrm-color-text);
  overflow-wrap: anywhere;
}

.profile-value :deep(.copy-text__value) {
  white-space: normal;
  overflow-wrap: anywhere;
}

.reset-hint {
  margin: var(--tcrm-space-1) 0 0;
  color: var(--tcrm-color-text-secondary);
  font-size: var(--tcrm-font-size-help);
  line-height: var(--tcrm-line-height-help);
}

.reset-result {
  margin-bottom: var(--tcrm-space-3);
  padding: var(--tcrm-space-3) var(--tcrm-space-4);
  border: 1px solid var(--el-color-warning-light-5);
  border-radius: var(--tcrm-radius-control);
  background: var(--tcrm-color-warning-bg);
}

.reset-hint {
  margin: 0 0 var(--tcrm-space-2);
}

.profile-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: var(--tcrm-space-2) var(--tcrm-space-4);
  padding-top: 0;
  border-top: 0;
}

.profile-actions__main {
  display: flex;
  flex-wrap: wrap;
  gap: var(--tcrm-space-2);
  margin-inline-start: auto;
}

.profile-actions__main :deep(.el-button + .el-button) {
  margin: 0;
}
</style>
