<script setup lang="ts">
import { ElMessage } from "element-plus";
import type { FormInstance, FormRules } from "element-plus";
import { computed, reactive, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import {
  createTenantAdmin,
  listTenantAdmins,
  resetTenantAdminPassword,
  type TenantAdminVO,
  type TenantVO
} from "@/api/platform/tenant";
import CopyText from "@/components/CopyText.vue";
import DataTable, { type DataColumn } from "@/components/DataTable.vue";
import RowActions, { type RowAction } from "@/components/RowActions.vue";
import { useLocaleStore } from "@/stores/locale";
import { formatInstant } from "@/utils/format";
import { notifyError } from "@/utils/notify";
import JoinMemberDialog from "./JoinMemberDialog.vue";
import {
  rule,
  serverFieldErrors,
  validateEmail,
  validateNewPassword,
  validateNickname,
  validateUsername
} from "@/utils/validation";

defineOptions({ name: "TenantAdminsDialog" });

const { t } = useI18n();

const props = defineProps<{ modelValue: boolean; tenant: TenantVO | null }>();
const emit = defineEmits<{ (event: "update:modelValue", value: boolean): void }>();

const title = computed(() => t("tenantAdmin.title", { name: props.tenant?.name ?? "" }));
const loading = ref(false);
const loadFailed = ref(false);
const rows = ref<TenantAdminVO[]>([]);

function asAdmin(row: object): TenantAdminVO {
  return row as TenantAdminVO;
}

const zhWidth = computed(() => useLocaleStore().locale === "zh-CN");
/** One width per language: the action labels differ in length (norm 10 §3). */
const px = (zh: number, en: number): number => (zhWidth.value ? zh : en);

const columns = computed<DataColumn[]>(() => [
  {
    key: "username",
    align: "left" as const,
    label: t("common.username"),
    prop: "username",
    minWidth: 130
  },
  {
    key: "nickname",
    align: "left" as const,
    label: t("common.nickname"),
    prop: "nickname",
    minWidth: 120
  },
  { key: "email", align: "left" as const, label: t("common.email"), minWidth: 180 },
  { key: "status", label: t("common.status"), width: 90 },
  { key: "lastLogin", label: t("tenantAdmin.lastLogin"), width: 180 },
  // Reset password via RowActions (R-10): en 107 + 24px (task 59); zh raised to 96 after task 111 overflow audit.
  { key: "actions", label: t("common.actions"), width: px(96, 136) }
]);
const createVisible = ref(false);
const joinVisible = ref(false);
const resetVisible = ref(false);
const resettingAdmin = ref<TenantAdminVO | null>(null);
const resetTitle = computed(() =>
  t("tenantAdmin.resetTitle", { username: resettingAdmin.value?.username ?? "" })
);
const createFormRef = ref<FormInstance>();
const resetFormRef = ref<FormInstance>();
const creating = ref(false);
const resetting = ref(false);
const createErrors = ref<Record<string, string>>({});
const resetErrors = ref<Record<string, string>>({});
const createForm = reactive({ username: "", nickname: "", email: "", password: "" });
const resetForm = reactive({ password: "" });
const createRules: FormRules = {
  username: [rule(validateUsername)],
  nickname: [rule(validateNickname)],
  email: [rule(validateEmail)],
  password: [rule(validateNewPassword)]
};
const resetRules: FormRules = { password: [rule(validateNewPassword)] };

async function load() {
  if (!props.tenant) return;
  loading.value = true;
  loadFailed.value = false;
  try {
    rows.value = await listTenantAdmins(props.tenant.id);
  } catch (error) {
    loadFailed.value = true;
    notifyError(error);
  } finally {
    loading.value = false;
  }
}

watch(
  () => [props.modelValue, props.tenant?.id] as const,
  ([open]) => {
    if (open) void load();
  },
  { immediate: true }
);

function close() {
  emit("update:modelValue", false);
}

function openCreate() {
  createErrors.value = {};
  createForm.username = "";
  createForm.nickname = "";
  createForm.email = "";
  createForm.password = "";
  createVisible.value = true;
}

async function submitCreate() {
  createErrors.value = {};
  if (
    !props.tenant ||
    !createFormRef.value ||
    !(await createFormRef.value.validate().catch(() => false))
  ) {
    return;
  }
  creating.value = true;
  try {
    await createTenantAdmin(props.tenant.id, {
      username: createForm.username,
      nickname: createForm.nickname.trim(),
      email: createForm.email.trim() || null,
      password: createForm.password
    });
    ElMessage.success(t("tenantAdmin.created"));
    createVisible.value = false;
    await load();
  } catch (error) {
    createErrors.value = serverFieldErrors(error, ["username", "nickname", "email", "password"]);
    notifyError(error);
  } finally {
    creating.value = false;
  }
}

/** Row actions via RowActions (norm 11 §2, R-10); the reset button only exists on saved admins. */
function adminRowActions(row: TenantAdminVO): RowAction[] {
  if (!row.id) return [];
  return [
    {
      key: "reset",
      label: t("tenantAdmin.resetPassword"),
      testId: "admin-reset",
      type: "warning",
      onClick: () => openReset(row)
    }
  ];
}

function openReset(row: TenantAdminVO) {
  resettingAdmin.value = row;
  resetForm.password = "";
  resetErrors.value = {};
  resetVisible.value = true;
}

async function submitReset() {
  if (
    !props.tenant ||
    !resettingAdmin.value ||
    !resetFormRef.value ||
    !(await resetFormRef.value.validate().catch(() => false))
  ) {
    return;
  }
  resetting.value = true;
  resetErrors.value = {};
  try {
    await resetTenantAdminPassword(props.tenant.id, resettingAdmin.value.id, resetForm.password);
    ElMessage.success(t("tenantAdmin.signedOut"));
    resetVisible.value = false;
  } catch (error) {
    resetErrors.value = serverFieldErrors(error, ["password"]);
    notifyError(error);
  } finally {
    resetting.value = false;
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="title"
    width="900px"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <div class="actions">
      <el-button type="primary" @click="openCreate">{{ t("tenantAdmin.create") }}</el-button>
      <el-button data-test="join-member" @click="joinVisible = true">{{
        t("tenantAdmin.join")
      }}</el-button>
    </div>
    <DataTable
      plain
      table-id="tenant-admins"
      :rows="rows"
      :columns="columns"
      :loading="loading"
      :failed="loadFailed"
      :total="rows.length"
      :paged="false"
      @retry="load"
    >
      <template #cell-email="{ row }"><CopyText :value="asAdmin(row).email" /></template>
      <template #cell-status="{ row }">
        <el-tag :type="asAdmin(row).status === 1 ? 'success' : 'info'">
          {{ asAdmin(row).status === 1 ? t("common.enabled") : t("common.disabled") }}
        </el-tag>
      </template>
      <template #cell-lastLogin="{ row }">{{ formatInstant(asAdmin(row).lastLoginTime) }}</template>
      <template #actions="{ row }">
        <RowActions :actions="adminRowActions(asAdmin(row))" />
      </template>
    </DataTable>
    <template #footer>
      <el-button @click="close">{{ t("common.close") }}</el-button>
    </template>
  </el-dialog>

  <JoinMemberDialog v-model="joinVisible" :tenant="tenant" @joined="load" />

  <el-dialog v-model="createVisible" :title="t('tenantAdmin.createTitle')" width="500px">
    <el-form
      scroll-to-error
      :scroll-into-view-options="{ block: 'center', inline: 'nearest' }"
      ref="createFormRef"
      :model="createForm"
      :rules="createRules"
      label-width="100px"
      @submit.prevent
    >
      <el-form-item :label="t('common.username')" prop="username" :error="createErrors.username">
        <el-input v-model="createForm.username" maxlength="64" />
      </el-form-item>
      <el-form-item :label="t('common.nickname')" prop="nickname" :error="createErrors.nickname">
        <el-input v-model="createForm.nickname" maxlength="64" />
      </el-form-item>
      <el-form-item :label="t('common.email')" prop="email" :error="createErrors.email">
        <el-input v-model="createForm.email" maxlength="254" />
      </el-form-item>
      <el-form-item
        :label="t('tenantAdmin.initialPassword')"
        prop="password"
        :error="createErrors.password"
      >
        <el-input
          v-model="createForm.password"
          type="password"
          show-password
          autocomplete="new-password"
          maxlength="72"
        />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="createVisible = false">{{ t("common.cancel") }}</el-button>
      <el-button type="primary" :loading="creating" @click="submitCreate">{{
        t("common.create")
      }}</el-button>
    </template>
  </el-dialog>

  <el-dialog v-model="resetVisible" :title="resetTitle" width="460px">
    <el-form
      scroll-to-error
      :scroll-into-view-options="{ block: 'center', inline: 'nearest' }"
      ref="resetFormRef"
      :model="resetForm"
      :rules="resetRules"
      label-width="90px"
      @submit.prevent
    >
      <el-form-item
        :label="t('tenantAdmin.newPassword')"
        prop="password"
        :error="resetErrors.password"
      >
        <el-input
          v-model="resetForm.password"
          type="password"
          show-password
          autocomplete="new-password"
          maxlength="72"
        />
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="resetVisible = false">{{ t("common.cancel") }}</el-button>
      <el-button type="primary" :loading="resetting" @click="submitReset">{{
        t("common.confirm")
      }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.actions {
  margin-bottom: 12px;
}
</style>
