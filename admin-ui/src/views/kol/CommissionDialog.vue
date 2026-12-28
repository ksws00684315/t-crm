<script setup lang="ts">
import "./creator-config-dialog.css";
import { ElMessage } from "element-plus";
import type { FormInstance, FormRules } from "element-plus";
import { computed, reactive, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { listLinkTemplates } from "@/api/link/template";
import {
  getPromotionConfig,
  listPromotionRecords,
  savePromotionConfig,
  type PromotionRecordVO
} from "@/api/kol/promotion";
import type { KolVO, LinkTemplateVO } from "@/api/types";
import DataTable, { type DataColumn } from "@/components/DataTable.vue";
import CopyText from "@/components/CopyText.vue";
import { formatInstant } from "@/utils/format";
import { ApiError } from "@/utils/http/error";
import { validateSheetUrl } from "@/utils/kol-validation";
import { notifyError } from "@/utils/notify";
import { incompletePromotionFields, promotionFieldDiffs } from "@/utils/promotion";
import { percentToRate, rateToPercent, validatePercent } from "@/utils/rate";
import { rule } from "@/utils/validation";

defineOptions({ name: "CommissionDialog" });

const RECORD_FIELD_KEYS = [
  "defaultRate",
  "platforms",
  "sheetUrl",
  "jumpTemplateId",
  "configVersion",
  "relationStatus",
  "reviewStatus",
  "name",
  "phone",
  "whatsapp",
  "primaryPlatform",
  "primaryHandle",
  "country",
  "remark"
];

/**
 * Commission (04.03, task 32 §2.2): one dialog, two tabs — the configuration and its change
 * history. Required fields follow the customer supplement; there is no jump-platform picker (the backend takes the
 * first platform) and the only button is Save: a complete save flips the relation status to
 * "promoting" on the backend (task 33 §3.9).
 */
const props = defineProps<{
  modelValue: boolean;
  kol: KolVO | null;
}>();
const emit = defineEmits<{
  (event: "update:modelValue", value: boolean): void;
  (event: "saved"): void;
}>();

const { t, te } = useI18n();

const loading = ref(false);
const saving = ref(false);
const recordsFailed = ref(false);
const templates = ref<LinkTemplateVO[]>([]);
const records = ref<PromotionRecordVO[]>([]);
const recordsTotal = ref(0);
const recordsPage = ref(1);
const recordsSize = ref(10);
const formRef = ref<FormInstance>();
const activeTab = ref("config");
/**
 * Task 156: once a promotion config has been saved (the creator has a config version), the dialog
 * reopens read-only and the Edit button switches back to the editable form.
 */
const editing = ref(false);
const incompleteAlert = ref("");
const incompleteKeys = ref<string[]>([]);

const form = reactive({
  percent: "",
  /** Selected platform ids; persisted addresses stay hidden and are reused on save. */
  platformIds: [] as string[],
  platforms: [] as Array<{ templateId: string; address: string }>,
  inviteCode: "",
  note: "",
  sheetUrl: ""
});

const rules: FormRules = {
  percent: [{ required: true, ...rule(validatePercent) }],
  // Promo sheet URL is optional (issue #256): creators are reviewed first, the sheet comes later.
  sheetUrl: [{ ...rule(validateSheetUrl) }]
};

const title = computed(() =>
  props.kol
    ? t("promotion.configTitleWithName", { code: props.kol.kolCode, name: props.kol.name })
    : t("promotion.configTitle")
);

/** All enabled templates; the picker is searchable so 100+ platforms stay usable. */
const templateOptions = computed(() =>
  templates.value
    .filter(item => item.status === 1)
    .map(item => ({ id: item.id, label: item.templateCode }))
);

function templateName(id: string): string {
  const known = templates.value.find(item => item.id === id);
  if (known) return known.templateCode;
  return props.kol?.platforms.find(item => item.templateId === id)?.templateName ?? id;
}

function fieldLabel(key: string): string {
  return RECORD_FIELD_KEYS.includes(key) ? t(`promotion.field.${key}`) : key;
}

const recordColumns = computed<DataColumn[]>(() => [
  { key: "version", label: t("promotion.version"), width: 85 },
  { key: "effective", label: t("promotion.effectiveTime"), width: 170 },
  { key: "operator", align: "left" as const, label: t("promotion.recordOperator"), width: 120 },
  { key: "changes", align: "left" as const, label: t("promotion.recordChanges"), minWidth: 280 }
]);

function asRecord(row: object): PromotionRecordVO {
  return row as PromotionRecordVO;
}

function changeLine(diff: { key: string; from: string; to: string }): string {
  const show = (key: string, value: string) => {
    const messageKey =
      key === "relationStatus"
        ? `kol.relationStatusOption.${value}`
        : key === "reviewStatus"
          ? `kol.reviewStatusOption.${value}`
          : "";
    if (messageKey && te(messageKey)) return t(messageKey);
    // Old records may carry the jump-platform id; show the template name, not the raw id.
    if (key === "jumpTemplateId") {
      const id = String(value);
      return id === "-" ? value : templateName(id);
    }
    return value;
  };
  return t("promotion.changeLine", {
    label: fieldLabel(diff.key),
    from: show(diff.key, diff.from),
    to: show(diff.key, diff.to)
  });
}

/** The server keeps only rate-change records (1105 sheet B5); show just the rate line of each. */
function visibleChanges(record: PromotionRecordVO) {
  return promotionFieldDiffs(record.before, record.after).filter(
    diff => diff.key === "defaultRate"
  );
}

watch(
  () => props.modelValue,
  open => {
    if (!open || !props.kol) return;
    incompleteAlert.value = "";
    incompleteKeys.value = [];
    activeTab.value = "config";
    editing.value = props.kol.configVersion == null;
    formRef.value?.clearValidate();
    void loadAll();
  }
);

/** Selecting a platform adds its address row; deselecting removes it (04.03). */
function syncPlatforms(ids: string[]): void {
  form.platformIds = ids;
  form.platforms = ids.map(id => ({
    templateId: id,
    address:
      form.platforms.find(row => row.templateId === id)?.address ??
      templates.value.find(item => item.id === id)?.templateUrl ??
      ""
  }));
}

async function loadAll() {
  const id = props.kol?.id;
  if (!id) return;
  loading.value = true;
  recordsFailed.value = false;
  try {
    const [config, templateList, recordPage] = await Promise.all([
      getPromotionConfig(id),
      listLinkTemplates().catch(() => [] as LinkTemplateVO[]),
      listPromotionRecords(id, { page: 1, size: recordsSize.value, rateOnly: true })
    ]);
    templates.value = templateList;
    form.percent = rateToPercent(config.defaultRate);
    form.platforms = (config.platforms ?? []).map(item => ({
      templateId: item.templateId,
      address: item.address ?? ""
    }));
    form.platformIds = form.platforms.map(item => item.templateId);
    form.inviteCode = config.inviteCode ?? "";
    form.note = config.remark ?? "";
    form.sheetUrl = config.sheetUrl ?? "";
    records.value = recordPage.items;
    recordsTotal.value = Number(recordPage.total);
    recordsPage.value = 1;
  } catch (error) {
    recordsFailed.value = true;
    notifyError(error);
  } finally {
    loading.value = false;
  }
}

async function loadRecords(page: number) {
  const id = props.kol?.id;
  if (!id) return;
  try {
    const result = await listPromotionRecords(id, {
      page,
      size: recordsSize.value,
      rateOnly: true
    });
    records.value = result.items;
    recordsTotal.value = Number(result.total);
    recordsPage.value = page;
    recordsFailed.value = false;
  } catch (error) {
    recordsFailed.value = true;
    notifyError(error);
  }
}

function missingText(keys: string[]): string {
  return keys.map(fieldLabel).join("、");
}

function showIncomplete(keys: string[]): void {
  incompleteKeys.value = keys;
  incompleteAlert.value = keys.length
    ? t("promotion.configIncomplete", { fields: missingText(keys) })
    : "";
}

async function save() {
  const id = props.kol?.id;
  if (!id || saving.value) return;
  incompleteAlert.value = "";
  const formValid = formRef.value ? await formRef.value.validate().catch(() => false) : false;
  if (!formValid) {
    // The config form owns the rules; saving from the records tab must not hide its errors.
    activeTab.value = "config";
    return;
  }
  const missing = incompletePromotionFields({
    defaultRate: percentToRate(form.percent),
    platforms: form.platforms,
    sheetUrl: form.sheetUrl.trim() || null,
    review: props.kol?.reviewStatus === "APPROVED"
  });
  if (missing.length) {
    showIncomplete(missing);
    return;
  }
  saving.value = true;
  try {
    await savePromotionConfig(id, {
      defaultRate: percentToRate(form.percent),
      platforms: form.platforms.map(platform => ({
        templateId: platform.templateId,
        address: platform.address.trim() || null
      })),
      inviteCode: form.inviteCode.trim() || null,
      // No jump platform any more: the backend defaults to the first selected platform (33 §3.10).
      jumpTemplateId: null,
      sheetUrl: form.sheetUrl.trim(),
      remark: form.note.trim()
    });
    ElMessage.success(t("promotion.saved"));
    emit("saved");
    await loadAll();
  } catch (error) {
    if (error instanceof ApiError && error.errorCode === "KOL_REVIEW_REQUIRED") {
      showIncomplete(["review"]);
    } else if (error instanceof ApiError && error.errorCode === "KOL_PROMOTION_CONFIG_INCOMPLETE") {
      const fields = Array.isArray(error.payload)
        ? error.payload.filter((item): item is string => typeof item === "string")
        : [];
      showIncomplete(fields);
    } else {
      notifyError(error);
    }
  } finally {
    saving.value = false;
  }
}

function onRecordsPage(page: number): void {
  void loadRecords(page);
}

function onRecordsSize(size: number): void {
  recordsSize.value = size;
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="title"
    class="creator-config-dialog commission-dialog"
    width="min(760px, calc(100vw - 32px))"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <template #header>
      <div class="creator-config-heading">
        <span class="el-dialog__title">{{ t("promotion.configTitle") }}</span>
        <el-tag v-if="kol?.kolCode" effect="plain" size="small">{{ kol.kolCode }}</el-tag>
        <span class="creator-config-heading-name">{{ kol?.name }}</span>
      </div>
    </template>
    <div v-loading="loading">
      <el-tabs v-model="activeTab">
        <el-tab-pane :label="t('promotion.configTab')" name="config">
          <el-alert
            v-if="incompleteAlert"
            class="incomplete"
            :type="incompleteKeys.includes('review') ? 'warning' : 'error'"
            :closable="false"
            :title="incompleteAlert"
            data-test="incomplete-alert"
          />
          <el-form
            scroll-to-error
            :scroll-into-view-options="{ block: 'center', inline: 'nearest' }"
            :data-test="editing ? undefined : 'commission-view'"
            class="creator-config-stack"
            :class="{ 'commission-form--view': !editing }"
            ref="formRef"
            :model="form"
            :rules="rules"
            label-position="top"
            @submit.prevent
          >
            <section class="creator-config-section commission-rate-section">
              <el-form-item :label="t('promotion.field.defaultRate')" prop="percent">
                <el-input
                  v-if="editing"
                  v-model="form.percent"
                  data-test="rate-input"
                  :placeholder="t('kol.ratePlaceholder')"
                  style="width: 200px"
                >
                  <template #append>%</template>
                </el-input>
                <span v-else class="commission-rate-value" data-test="rate-view">{{
                  form.percent ? `${form.percent}%` : "-"
                }}</span>
              </el-form-item>
            </section>
            <section class="creator-config-section">
              <el-form-item :label="t('promotion.platforms')" data-test="platform-select">
                <el-select
                  v-if="editing"
                  :model-value="form.platformIds"
                  multiple
                  filterable
                  :placeholder="t('promotion.platformPlaceholder')"
                  style="width: 100%"
                  @update:model-value="syncPlatforms($event as string[])"
                >
                  <el-option
                    v-for="item in templateOptions"
                    :key="item.id"
                    :label="item.label"
                    :value="item.id"
                  />
                </el-select>
                <div v-else data-test="platforms-view">
                  <template v-if="form.platforms.length">
                    <el-tag
                      v-for="platform in form.platforms"
                      :key="platform.templateId"
                      effect="plain"
                      class="commission-platform-tag"
                    >
                      {{ templateName(platform.templateId) }}
                    </el-tag>
                  </template>
                  <span v-else>-</span>
                </div>
              </el-form-item>
              <el-form-item :label="t('promotion.field.sheetUrl')" prop="sheetUrl">
                <el-input
                  v-if="editing"
                  v-model="form.sheetUrl"
                  data-test="sheet-url"
                  maxlength="512"
                  :placeholder="t('kol.sheetUrlPlaceholder')"
                />
                <span v-else class="commission-value" data-test="sheet-url-view">
                  <template v-if="form.sheetUrl">
                    <a :href="form.sheetUrl" target="_blank" rel="noopener noreferrer">{{
                      form.sheetUrl
                    }}</a>
                    <CopyText class="link-copy" :value="form.sheetUrl" />
                  </template>
                  <template v-else>-</template>
                </span>
              </el-form-item>
            </section>
            <section class="creator-config-section">
              <el-form-item :label="t('promotion.noteLabel')" prop="note">
                <el-input
                  v-if="editing"
                  v-model="form.note"
                  type="textarea"
                  :rows="2"
                  maxlength="255"
                  :placeholder="t('promotion.notePlaceholder')"
                  data-test="commission-note"
                />
                <span
                  v-else
                  class="commission-value commission-note"
                  data-test="commission-note-view"
                  >{{ form.note || "-" }}</span
                >
              </el-form-item>
            </section>
          </el-form>
        </el-tab-pane>
        <el-tab-pane :label="t('promotion.recordsTab')" name="records" lazy>
          <DataTable
            plain
            table-id="kol-commission-records"
            :rows="records"
            :columns="recordColumns"
            :failed="recordsFailed"
            :total="recordsTotal"
            :page="recordsPage"
            :size="recordsSize"
            @update:page="onRecordsPage"
            @update:size="onRecordsSize"
            @retry="loadRecords(recordsPage)"
          >
            <template #cell-version="{ row }">{{ asRecord(row).versionNo ?? "-" }}</template>
            <template #cell-effective="{ row }">{{
              asRecord(row).effectiveTime ? formatInstant(asRecord(row).effectiveTime!) : "-"
            }}</template>
            <template #cell-operator="{ row }">{{ asRecord(row).operatorName ?? "-" }}</template>
            <template #cell-changes="{ row }">
              <div class="changes">
                <div v-for="line in visibleChanges(asRecord(row)).map(changeLine)" :key="line">
                  {{ line }}
                </div>
              </div>
            </template>
          </DataTable>
        </el-tab-pane>
      </el-tabs>
    </div>
    <template #footer>
      <el-button @click="emit('update:modelValue', false)">{{ t("common.close") }}</el-button>
      <el-button
        v-if="!editing"
        type="primary"
        data-test="commission-edit"
        @click="editing = true"
        >{{ t("kol.editProfile") }}</el-button
      >
      <el-button v-else type="primary" data-test="commission-save" :loading="saving" @click="save">
        {{ t("common.save") }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.commission-rate-value {
  color: var(--tcrm-color-primary-text);
  font-size: var(--tcrm-font-size-amount-detail);
  line-height: var(--tcrm-line-height-amount-detail);
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}
.commission-platform-tag {
  margin-inline-end: var(--tcrm-space-2);
}
.commission-form--view .commission-value {
  display: block;
  width: 100%;
  padding: var(--tcrm-space-3);
  border: 1px solid var(--tcrm-color-border);
  border-radius: var(--tcrm-radius-control);
  background: var(--tcrm-color-page);
}
.commission-value {
  min-width: 0;
  overflow-wrap: anywhere;
}
.commission-note {
  white-space: pre-wrap;
}
.commission-form--view :deep(.el-form-item.is-required > .el-form-item__label::before) {
  display: none;
}
.incomplete {
  margin-bottom: 12px;
}
.changes {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
/* The link already shows the URL; keep only the copy affordance next to it. */
.link-copy :deep(.copy-text__value) {
  position: absolute;
  width: 1px;
  height: 1px;
  overflow: hidden;
  clip-path: inset(50%);
}
</style>
