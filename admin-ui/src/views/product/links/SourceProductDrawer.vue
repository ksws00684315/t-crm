<script setup lang="ts">
import { ElMessage, type FormInstance, type FormRules } from "element-plus";
import { computed, onMounted, reactive, ref } from "vue";
import { useI18n } from "vue-i18n";
import { listKolItems } from "@/api/product/kol-item";
import {
  editSourceProduct,
  getSourceProduct,
  type SourceProduct
} from "@/api/product/source-product";
import type { KolItemVO } from "@/api/types";
import CopyText from "@/components/CopyText.vue";
import DataTable, { type DataColumn } from "@/components/DataTable.vue";
import { formatInstant, formatNameWithCode } from "@/utils/format";
import { notifyError } from "@/utils/notify";
import { serverFieldErrors } from "@/utils/validation";

const props = defineProps<{ productId: string; startInEdit: boolean; canEdit: boolean }>();
const emit = defineEmits<{ close: []; saved: [] }>();
const { t } = useI18n();
const detail = ref<SourceProduct | null>(null);
const loading = ref(false);
const detailFailed = ref(false);
const editing = ref(false);
const saving = ref(false);
const formRef = ref<FormInstance>();
const form = reactive({ name: "", imageUrl: "" });
const fieldErrors = ref<Record<string, string>>({});
const children = ref<KolItemVO[]>([]);
const childPage = ref(1);
const childSize = ref(10);
const childTotal = ref(0);
const childrenLoading = ref(false);
const childrenFailed = ref(false);
let childRequest = 0;

const rules = computed<FormRules>(() => ({
  name: [
    { required: true, whitespace: true, message: t("productLinks.titleRequired"), trigger: "blur" }
  ],
  imageUrl: [
    {
      pattern: /^https:\/\/[^\s/?#]+\S*$/,
      message: t("productLinks.imageUrlInvalid"),
      trigger: "blur"
    }
  ]
}));

const sourceUrl = computed(() => {
  const itemId = detail.value?.weidianItemId;
  return itemId ? `https://weidian.com/item.html?itemID=${encodeURIComponent(itemId)}` : "";
});

const childColumns = computed<DataColumn[]>(() => [
  {
    key: "targetShopName",
    label: t("mapping.targetShop"),
    minWidth: 120,
    align: "left",
    tooltip: true
  },
  { key: "targetItemId", label: t("mapping.targetItemId"), minWidth: 130 },
  { key: "targetItemUrl", label: t("mapping.targetItemUrl"), minWidth: 125 }
]);

function beginEdit(): void {
  if (!detail.value || !props.canEdit) return;
  form.name = detail.value.name;
  form.imageUrl = detail.value.imageUrl ?? "";
  fieldErrors.value = {};
  editing.value = true;
}

async function loadDetail(): Promise<void> {
  loading.value = true;
  detailFailed.value = false;
  try {
    detail.value = await getSourceProduct(props.productId);
    if (props.startInEdit) beginEdit();
    else void loadChildren();
  } catch (error) {
    detailFailed.value = true;
    notifyError(error);
  } finally {
    loading.value = false;
  }
}

async function loadChildren(): Promise<void> {
  const request = ++childRequest;
  childrenLoading.value = true;
  childrenFailed.value = false;
  try {
    const result = await listKolItems({
      sourceProductId: props.productId,
      status: "ENABLED",
      page: childPage.value,
      size: childSize.value
    });
    if (request !== childRequest) return;
    children.value = result.items;
    childTotal.value = Number(result.total);
  } catch (error) {
    if (request !== childRequest) return;
    childrenFailed.value = true;
    children.value = [];
    childTotal.value = 0;
    notifyError(error);
  } finally {
    if (request === childRequest) childrenLoading.value = false;
  }
}

function showDetails(): void {
  editing.value = false;
  void loadChildren();
}

function close(): void {
  if (!saving.value) emit("close");
}

function pageChildren(next: number): void {
  childPage.value = next;
  void loadChildren();
}

function resizeChildren(next: number): void {
  childSize.value = next;
  pageChildren(1);
}

function openChild(row: object): void {
  const url = (row as KolItemVO).targetItemUrl;
  if (url?.startsWith("https://")) window.open(url, "_blank", "noopener,noreferrer");
}

async function save(): Promise<void> {
  if (!props.canEdit || !formRef.value || saving.value) return;
  saving.value = true;
  fieldErrors.value = {};
  form.name = form.name.trim();
  form.imageUrl = form.imageUrl.trim();
  try {
    if (!(await formRef.value.validate().catch(() => false))) return;
    await editSourceProduct(props.productId, { name: form.name, imageUrl: form.imageUrl || null });
    ElMessage.success(t("productLinks.saved"));
    emit("saved");
    emit("close");
  } catch (error) {
    fieldErrors.value = serverFieldErrors(error, ["name", "imageUrl"]);
    notifyError(error);
  } finally {
    saving.value = false;
  }
}

onMounted(loadDetail);
</script>

<template>
  <el-drawer
    :model-value="true"
    :title="t(editing ? 'productLinks.editTitle' : 'productLinks.detailTitle')"
    size="min(720px, calc(100vw - 24px))"
    :close-on-click-modal="!saving"
    :close-on-press-escape="!saving"
    @update:model-value="close"
  >
    <div v-loading="loading" class="source-product-drawer">
      <el-result v-if="detailFailed" icon="error" :title="t('productLinks.detailFailed')">
        <template #extra
          ><el-button @click="loadDetail">{{ t("productLinks.retry") }}</el-button></template
        >
      </el-result>

      <template v-else-if="detail">
        <el-descriptions :column="1" border>
          <el-descriptions-item v-if="!editing" :label="t('productLinks.title')">{{
            detail.name
          }}</el-descriptions-item>
          <el-descriptions-item :label="t('productLinks.sourceShop')">
            {{ formatNameWithCode(detail.shopName, detail.weidianShopId) }}
          </el-descriptions-item>
          <el-descriptions-item :label="t('productLinks.itemId')"
            ><CopyText :value="detail.weidianItemId"
          /></el-descriptions-item>
          <el-descriptions-item :label="t('productLinks.originalUrl')">
            <div v-if="sourceUrl" class="source-link">
              <el-link type="primary" :href="sourceUrl" target="_blank" rel="noopener noreferrer">{{
                t("mapping.open")
              }}</el-link>
              <CopyText :value="sourceUrl" />
            </div>
            <span v-else>—</span>
          </el-descriptions-item>
          <el-descriptions-item v-if="!editing" :label="t('productLinks.mainImage')">
            <el-image
              v-if="detail.imageUrl"
              :src="detail.imageUrl"
              class="main-image"
              fit="contain"
            />
            <span v-else>—</span>
          </el-descriptions-item>
          <el-descriptions-item v-if="!editing" :label="t('common.status')">
            {{ t(detail.status === 1 ? "productLinks.onSale" : "productLinks.offSale") }}
          </el-descriptions-item>
          <el-descriptions-item v-if="!editing" :label="t('productLinks.updatedAt')">
            {{ formatInstant(detail.updateTime) }}
          </el-descriptions-item>
        </el-descriptions>

        <template v-if="editing">
          <el-alert :title="t('productLinks.localOnly')" type="info" :closable="false" show-icon />
          <el-form
            ref="formRef"
            :model="form"
            :rules="rules"
            label-position="top"
            :disabled="saving"
            @submit.prevent="save"
          >
            <el-form-item :label="t('productLinks.title')" prop="name" :error="fieldErrors.name">
              <el-input v-model="form.name" maxlength="200" />
            </el-form-item>
            <el-form-item
              :label="t('productLinks.imageUrl')"
              prop="imageUrl"
              :error="fieldErrors.imageUrl"
            >
              <el-input v-model="form.imageUrl" maxlength="512" placeholder="https://" clearable />
            </el-form-item>
          </el-form>
        </template>

        <template v-else>
          <h3 class="child-heading">{{ t("productLinks.childLinks") }}</h3>
          <DataTable
            table-id="source-product-child-links"
            plain
            :rows="children"
            :columns="childColumns"
            :loading="childrenLoading"
            :failed="childrenFailed"
            :page="childPage"
            :size="childSize"
            :total="childTotal"
            @update:page="pageChildren"
            @update:size="resizeChildren"
            @retry="loadChildren"
          >
            <template #cell-targetItemId="{ row }"
              ><CopyText :value="(row as KolItemVO).targetItemId"
            /></template>
            <template #cell-targetItemUrl="{ row }">
              <el-button
                v-if="(row as KolItemVO).targetItemUrl"
                link
                type="primary"
                @click="openChild(row)"
              >
                {{ t("mapping.open") }}
              </el-button>
              <span v-else>—</span>
            </template>
          </DataTable>
        </template>
      </template>
    </div>
    <template v-if="detail" #footer>
      <template v-if="editing">
        <el-button :disabled="saving" @click="startInEdit ? close() : showDetails()">{{
          t("common.cancel")
        }}</el-button>
        <el-button type="primary" :loading="saving" :disabled="!canEdit" @click="save">{{
          t("common.save")
        }}</el-button>
      </template>
      <el-button v-else-if="canEdit" type="primary" @click="beginEdit">{{
        t("common.edit")
      }}</el-button>
    </template>
  </el-drawer>
</template>

<style scoped>
.source-product-drawer {
  display: flex;
  flex-direction: column;
  gap: var(--tcrm-space-4);
  min-height: var(--tcrm-space-6);
}
.source-link {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--tcrm-space-2);
}
.main-image {
  width: 112px;
  height: 112px;
}
.child-heading {
  margin: 0;
}
</style>
