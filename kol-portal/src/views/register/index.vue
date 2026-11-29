<script setup lang="ts">
import { ArrowRight, Key, Lock, Message, User } from "@element-plus/icons-vue";
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useRoute, useRouter } from "vue-router";
import { previewRegister, registerKol } from "@/api/register";
import registerIllustration from "@/assets/register-illustration.png";
import LocaleSwitch from "@/components/LocaleSwitch.vue";
import PhoneNumberInput from "@/components/PhoneNumberInput.vue";
import { useSessionStore } from "@/stores/session";
import { siteName } from "@/stores/site-config";
import { validEmail, validPassword } from "@/utils/auth";
import { ApiError } from "@/utils/http/error";
import { useSubmission } from "@/utils/useSubmission";

defineOptions({ name: "RegisterPage" });

const logoUrl = `${import.meta.env.BASE_URL}logo.svg`;

/**
 * Registration form after 02.01 (task 32 §2.5): invitation code on top, then the required
 * account name / email / password / confirm password, then the optional phone, WhatsApp, main
 * platform and social account. No e-mail verification step and no country field. Through a
 * link the code is pre-filled and read-only; from the login page it is empty and required.
 */
const platforms = ["TikTok", "Instagram", "YouTube", "X", "Facebook", "Other"] as const;
const { t } = useI18n();
const route = useRoute();
const router = useRouter();
const session = useSessionStore();
const linkedCode = computed(() => (typeof route.query.code === "string" ? route.query.code : ""));
const code = ref(linkedCode.value.toUpperCase());
const bdUserName = ref("");
const linkState = ref<"checking" | "ready" | "invalid" | "empty">(
  linkedCode.value ? "checking" : "empty"
);
const previewError = ref("");
const name = ref("");
const email = ref("");
const password = ref("");
const confirm = ref("");
const whatsapp = ref("");
const phone = ref("");
const platform = ref("");
const handle = ref("");
const emailExists = ref(false);
const { busy, validation, errorText, submit } = useSubmission();
const rateLimitError = ref("");

function blank(value: string): string | null {
  const trimmed = value.trim();
  return trimmed ? trimmed : null;
}

async function loadPreview() {
  emailExists.value = false;
  previewError.value = "";
  code.value = code.value.toUpperCase();
  if (!code.value) {
    linkState.value = "empty";
    bdUserName.value = "";
    return;
  }
  if (!/^[A-HJ-KM-NP-Z2-9]{8}$/.test(code.value)) {
    linkState.value = "invalid";
    return;
  }
  linkState.value = "checking";
  try {
    const preview = await previewRegister(code.value);
    bdUserName.value = preview.bdUserName ?? "";
    linkState.value = "ready";
  } catch (error) {
    linkState.value = "invalid";
    if (error instanceof ApiError && error.status === 429)
      previewError.value = t("register.tryLater");
  }
}

/** 02.01: only a BD invitation shows "Invited by"; a super-administrator code shows nothing. */
const invitedByText = computed(() =>
  bdUserName.value ? t("register.invitedBy", { name: bdUserName.value }) : ""
);

function register() {
  return submit(async () => {
    emailExists.value = false;
    const address = email.value.trim();
    if (!/^[A-HJ-KM-NP-Z2-9]{8}$/.test(code.value)) {
      validation.value = "register.codeInvalid";
      return;
    }
    if (linkState.value !== "ready") {
      validation.value = "register.codeInvalid";
      return;
    }
    if (!name.value.trim() || name.value.trim().length > 64) {
      validation.value = "register.nameRequired";
      return;
    }
    if (!validEmail(address)) {
      validation.value = "auth.emailInvalid";
      return;
    }
    if (!validPassword(password.value)) {
      validation.value = "auth.passwordRule";
      return;
    }
    if (password.value !== confirm.value) {
      validation.value = "auth.passwordMismatch";
      return;
    }
    if (whatsapp.value.trim() && !/^\+[0-9]{8,15}$/.test(whatsapp.value.trim())) {
      validation.value = "register.whatsappInvalid";
      return;
    }
    if (phone.value.trim() && !/^\+[0-9]{8,15}$/.test(phone.value.trim())) {
      validation.value = "register.phoneInvalid";
      return;
    }
    if (!!platform.value !== !!handle.value.trim()) {
      validation.value = "register.socialPairRequired";
      return;
    }
    try {
      const result = await registerKol({
        code: code.value,
        email: address,
        password: password.value,
        name: name.value.trim(),
        phone: blank(phone.value),
        whatsapp: blank(whatsapp.value),
        primaryPlatform: blank(platform.value),
        primaryHandle: blank(handle.value)
      });
      session.acceptSession(result);
      await router.replace("/");
    } catch (error) {
      if (error instanceof ApiError && error.errorCode === "KOL_EMAIL_EXISTS") {
        emailExists.value = true;
        return;
      }
      if (error instanceof ApiError && error.status === 429) {
        rateLimitError.value = t("register.tryLater");
        return;
      }
      throw error;
    }
  });
}

watch(
  linkedCode,
  value => {
    code.value = value.toUpperCase();
    void loadPreview();
  },
  { immediate: true }
);
watch(code, () => {
  if (!linkedCode.value) void loadPreview();
});
</script>

<template>
  <main class="register-page">
    <div class="register-page__language">
      <LocaleSwitch>
        <template #prefix><span class="register-globe" aria-hidden="true" /></template>
      </LocaleSwitch>
    </div>
    <div class="register-layout">
      <aside class="register-brand">
        <div class="register-brand__identity">
          <img :src="logoUrl" alt="" width="32" height="32" />
          <span>{{ siteName }}</span>
        </div>
        <div class="register-brand__art">
          <img :src="registerIllustration" alt="" width="1200" height="896" />
        </div>
        <p class="register-brand__slogan">{{ t("register.slogan", { siteName }) }}</p>
      </aside>
      <el-card class="register-card" shadow="never">
        <h1 class="register-title">{{ t("register.title") }}</h1>
        <p class="register-subtitle">{{ t("register.subtitle") }}</p>
        <p v-if="linkedCode && linkState === 'invalid' && !previewError" class="register-invalid">
          {{ t("register.invalidLink") }}
        </p>
        <template v-else-if="!linkedCode || linkState === 'ready' || !!previewError">
          <p v-if="linkState === 'ready' && invitedByText" class="register-join">
            {{ invitedByText }}
          </p>
          <p v-if="!linkedCode && linkState === 'invalid'" class="register-invalid">
            {{ t("register.invalidCode") }}
          </p>
          <p v-if="previewError" class="register-invalid">{{ previewError }}</p>
          <el-alert
            v-if="errorText || rateLimitError"
            role="alert"
            type="error"
            :closable="false"
            :title="rateLimitError || errorText"
          />
          <el-alert v-if="emailExists" type="warning" :closable="false">
            {{ t("register.emailExists") }}
            <RouterLink
              class="register-login"
              :to="{ path: '/login', query: { email: email.trim() } }"
            >
              {{ t("register.goToLogin") }}
            </RouterLink>
          </el-alert>
          <el-form class="register-form" label-position="top" novalidate @submit.prevent="register">
            <el-form-item :label="t('register.inviteCode')" for="register-code">
              <el-input
                id="register-code"
                v-model="code"
                maxlength="8"
                :readonly="!!linkedCode"
                :disabled="busy || !!linkedCode"
                autocomplete="off"
                :placeholder="linkedCode ? '' : t('register.inviteCodeRequired')"
              >
                <template #prefix
                  ><el-icon><Key /></el-icon
                ></template>
              </el-input>
              <div v-if="linkedCode" class="register-code-note">
                {{ t("register.inviteCodeReadonly") }}
              </div>
            </el-form-item>
            <el-form-item :label="t('register.name')" for="register-name">
              <el-input id="register-name" v-model="name" maxlength="64" :disabled="busy">
                <template #prefix
                  ><el-icon><User /></el-icon
                ></template>
              </el-input>
            </el-form-item>
            <el-form-item :label="t('auth.email')" for="register-email">
              <el-input
                id="register-email"
                v-model="email"
                type="email"
                autocomplete="email"
                :disabled="busy"
              >
                <template #prefix
                  ><el-icon><Message /></el-icon
                ></template>
              </el-input>
            </el-form-item>
            <el-form-item
              class="register-form__half"
              :label="t('auth.newPassword')"
              for="register-password"
            >
              <el-input
                id="register-password"
                v-model="password"
                type="password"
                autocomplete="new-password"
                show-password
                :disabled="busy"
              >
                <template #prefix
                  ><el-icon><Lock /></el-icon
                ></template>
              </el-input>
            </el-form-item>
            <el-form-item
              class="register-form__half"
              :label="t('auth.confirmPassword')"
              for="register-confirm"
            >
              <el-input
                id="register-confirm"
                v-model="confirm"
                type="password"
                autocomplete="new-password"
                show-password
                :disabled="busy"
              >
                <template #prefix
                  ><el-icon><Lock /></el-icon
                ></template>
              </el-input>
            </el-form-item>
            <el-form-item
              class="register-form__half"
              :label="t('register.phone')"
              for="register-phone"
            >
              <PhoneNumberInput
                v-model="phone"
                input-id="register-phone"
                :disabled="busy"
                :placeholder="t('register.phonePlaceholder')"
              />
            </el-form-item>
            <el-form-item
              class="register-form__half"
              :label="t('register.whatsapp')"
              for="register-whatsapp"
            >
              <PhoneNumberInput
                v-model="whatsapp"
                input-id="register-whatsapp"
                :disabled="busy"
                :placeholder="t('register.phonePlaceholder')"
              />
            </el-form-item>
            <el-form-item class="register-form__half" :label="t('register.platformLabel')">
              <el-select
                v-model="platform"
                class="register-platform"
                :placeholder="t('register.platformPlaceholder')"
                :disabled="busy"
              >
                <el-option
                  v-for="item in platforms"
                  :key="item"
                  :label="t(`register.platforms.${item}`)"
                  :value="item"
                />
              </el-select>
            </el-form-item>
            <el-form-item
              class="register-form__half"
              :label="t('register.handle')"
              for="register-handle"
            >
              <el-input id="register-handle" v-model="handle" maxlength="64" :disabled="busy" />
            </el-form-item>
            <el-button
              native-type="submit"
              type="primary"
              class="register-submit"
              :loading="busy"
              :disabled="busy"
            >
              {{ t("register.submit") }}
              <el-icon class="register-submit__arrow" aria-hidden="true"><ArrowRight /></el-icon>
            </el-button>
          </el-form>
        </template>
        <p class="register-links">
          {{ t("register.alreadyHaveAccount") }}
          <RouterLink to="/login">{{ t("login.submit") }}</RouterLink>
        </p>
      </el-card>
    </div>
  </main>
</template>

<style scoped>
.register-page {
  position: relative;
  isolation: isolate;
  display: flex;
  justify-content: center;
  align-items: center;
  min-height: 100%;
  overflow: clip;
  padding: calc(var(--tcrm-space-6) * 2) 8% var(--tcrm-space-6);
  background: var(--tcrm-registration-background);
}
.register-page::before,
.register-page::after {
  position: absolute;
  z-index: -1;
  content: "";
  pointer-events: none;
  filter: blur(80px);
}
.register-page::before {
  top: -10%;
  left: -10%;
  width: 50vw;
  height: 50vw;
  background: var(--tcrm-auth-glow-top-left);
}
.register-page::after {
  right: -10%;
  bottom: -10%;
  width: 40vw;
  height: 40vw;
  background: var(--tcrm-auth-glow-bottom-right);
}
.register-page__language {
  position: fixed;
  z-index: 2;
  top: var(--tcrm-space-4);
  right: var(--tcrm-space-4);
}
.register-page__language :deep(.locale-switch) {
  width: 136px;
}
.register-page__language :deep(.el-select__wrapper) {
  min-height: 36px;
  border-radius: 999px;
}
.register-globe {
  position: relative;
  display: block;
  width: 15px;
  height: 15px;
  border: 1px solid currentColor;
  border-radius: 50%;
}
.register-globe::before,
.register-globe::after {
  position: absolute;
  content: "";
}
.register-globe::before {
  inset: 0 3px;
  border-inline: 1px solid currentColor;
  border-radius: 50%;
}
.register-globe::after {
  inset: 6px 0 auto;
  border-top: 1px solid currentColor;
}
.register-layout {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: var(--tcrm-registration-layout-gap);
  width: 100%;
  max-width: 1108px;
}
.register-brand {
  display: flex;
  flex: 1 1 42%;
  flex-direction: column;
  align-items: flex-start;
  max-width: 480px;
  min-width: 0;
  gap: var(--tcrm-space-5);
}
.register-brand__identity {
  display: flex;
  gap: var(--tcrm-space-2);
  align-items: center;
  color: var(--tcrm-color-text);
  font-weight: 700;
}
#app .register-brand__identity span {
  font-size: var(--tcrm-font-size-brand) !important;
  line-height: var(--tcrm-line-height-brand) !important;
}
.register-brand__art {
  width: 100%;
  max-width: 420px;
  mix-blend-mode: multiply;
  filter: drop-shadow(var(--tcrm-registration-illustration-shadow));
}
.register-brand__art img {
  display: block;
  width: 100%;
  height: auto;
  mask-image: radial-gradient(ellipse at center, black 58%, transparent 74%);
  animation: register-float 6s ease-in-out infinite;
}
#app .register-brand__slogan {
  max-width: 400px;
  margin: 0;
  color: var(--tcrm-color-text);
  font-size: var(--tcrm-font-size-registration-slogan) !important;
  line-height: 1.25 !important;
  font-weight: 700;
}
@keyframes register-float {
  50% {
    transform: translateY(-8px);
  }
}
@media (prefers-reduced-motion: reduce) {
  .register-brand__art img {
    animation: none;
  }
}
.register-card {
  flex: 1 1 54%;
  width: 100%;
  max-width: 540px;
  min-width: 0;
  border: 1px solid var(--tcrm-color-border);
  border-radius: 24px;
  background: var(--tcrm-color-card);
  box-shadow: var(--tcrm-registration-card-shadow);
}
.register-card :deep(.el-card__body) {
  padding: calc(var(--tcrm-space-6) + var(--tcrm-space-2));
}
.register-title {
  margin: 0;
  text-align: center;
  font-size: var(--tcrm-font-size-title);
  line-height: var(--tcrm-line-height-title);
}
.register-subtitle {
  margin: var(--tcrm-space-2) 0 var(--tcrm-space-5);
  text-align: center;
  color: var(--el-text-color-secondary);
}
.register-join,
.register-invalid {
  margin: 0 0 var(--tcrm-space-3);
  text-align: center;
}
.register-invalid {
  color: var(--tcrm-color-danger);
}
.register-card :deep(.el-alert) {
  margin-bottom: var(--tcrm-space-3);
  overflow-wrap: anywhere;
}
.register-code-note {
  width: 100%;
  margin-top: var(--tcrm-space-1);
  font-size: var(--tcrm-font-size-help);
  color: var(--el-text-color-secondary);
}
.register-form {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--tcrm-space-3) var(--tcrm-space-4);
  align-items: start;
}
.register-form :deep(.el-form-item) {
  grid-column: 1 / -1;
  min-width: 0;
  margin-bottom: 0;
}
.register-form :deep(.el-form-item.register-form__half) {
  grid-column: auto;
}
.register-form :deep(.el-form-item__label) {
  margin-bottom: var(--tcrm-space-1);
}
.register-form :deep(.el-form-item__error) {
  overflow-wrap: anywhere;
}
.register-form :deep(.phone-input .el-select) {
  width: 72px;
}
.register-platform {
  width: 100%;
}
.register-submit {
  grid-column: 1 / -1;
  width: 100%;
  min-height: var(--tcrm-control-height-mobile);
  margin-top: var(--tcrm-space-2);
  border: 0;
  border-radius: 12px;
  background: var(--tcrm-registration-button);
  color: var(--tcrm-color-on-primary);
  font-weight: 600;
}
.register-submit:hover:not(.is-disabled) {
  background: var(--tcrm-registration-button-hover);
  color: var(--tcrm-color-on-primary);
}
.register-submit.is-disabled {
  opacity: 0.65;
}
.register-submit__arrow {
  margin-inline-start: var(--tcrm-space-2);
}
.register-links {
  margin: var(--tcrm-space-4) 0 0;
  text-align: center;
  color: var(--tcrm-color-text-secondary);
}
.register-links a,
.register-login {
  color: var(--tcrm-color-primary-text);
}
@media (max-width: 1024px) {
  .register-page {
    padding-inline: var(--tcrm-space-4);
  }
  .register-brand {
    display: none;
  }
  .register-form {
    grid-template-columns: minmax(0, 1fr);
  }
}
@media (max-width: 600px) {
  .register-card :deep(.el-card__body) {
    padding: var(--tcrm-space-5) var(--tcrm-space-4);
  }
}
</style>
