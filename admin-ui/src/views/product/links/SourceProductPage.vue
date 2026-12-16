<script setup lang="ts">
import { ArrowLeft, Close, Picture, Plus } from "@element-plus/icons-vue";
import { ElMessage, ElMessageBox, type FormInstance, type FormRules } from "element-plus";
import { computed, onMounted, reactive, ref } from "vue";
import { useI18n } from "vue-i18n";
import { useRoute, useRouter } from "vue-router";
import {
  editSourceProduct,
  getSourceDetailBlocks,
  getSourceInventory,
  getSourceProduct,
  refreshSourceProduct,
  uploadSourceProductImage,
  type SourceProductDetail,
  type SourceProductSkuEdit
} from "@/api/product/source-product";
import CopyText from "@/components/CopyText.vue";
import { useUserStore } from "@/stores/user";
import { useTabsStore } from "@/stores/tabs";
import { formatAmountWithCurrency, formatNameWithCode } from "@/utils/format";
import { notifyError } from "@/utils/notify";
import { productAbilities } from "@/utils/permission";
import { serverFieldErrors } from "@/utils/validation";

defineOptions({ name: "SourceProductPage" });
const props = defineProps<{ productId: string; startInEdit: boolean }>();
const { t } = useI18n();
const router = useRouter();
const route = useRoute();
const tabs = useTabsStore();
const user = useUserStore();
const canEdit = computed(() => productAbilities(user.user).canEditProduct);
const detail = ref<SourceProductDetail | null>(null);
const inventory = ref<Awaited<ReturnType<typeof getSourceInventory>>>(null);
const modelType = computed(() => {
  if (!inventory.value) return undefined;
  return inventory.value.variants.length || inventory.value.categories?.length
    ? "multiple"
    : "single";
});
const hasVariantOptions = computed(() => {
  const variants = inventory.value?.variants;
  const categories = inventory.value?.categories;
  return Boolean(
    categories?.length &&
    variants?.length &&
    variants.every(row => row.options?.length === categories.length && row.options.every(Boolean))
  );
});
const gallery = computed(() => (ready.value ? form.images : (inventory.value?.images ?? [])));
const incomplete = computed(() => {
  const item = detail.value;
  if (!item?.revision) return false;
  if (!item.remoteLoaded) return true;
  const count = item.skus?.length ?? 0;
  const live = inventory.value?.variants;
  return (!count && item.stock == null) || (!!live?.length && live.length > count);
});
const ready = computed(
  () => detail.value?.remoteLoaded === true && detail.value.revision != null && !incomplete.value
);
const imageInput = ref<HTMLInputElement>();
const uploadingImages = ref(false);
const editable = computed(
  () => ready.value && canEdit.value && !saving.value && !uploadingImages.value
);
const refreshing = ref(false);
const bulkPrice = ref("");
const bulkStock = ref<number | null>(null);
const modelMode = ref<"single" | "multiple">("single");
const skuDialog = ref(false);
const skuValues = ref<string[]>([]);
type EditableSku = Omit<NonNullable<SourceProductDetail["skus"]>[number], "stock"> & {
  stock: number | null;
};
const singleSku = ref<EditableSku>();
const skuImagePicker = ref<HTMLInputElement>();
const skuImageTarget = ref<EditableSku>();
const activeSkus = computed(() =>
  modelMode.value === "single" ? (singleSku.value ? [singleSku.value] : []) : form.skus
);
const skuSpecLabels = computed(() => [
  t("productLinks.skuColor"),
  t("productLinks.skuSize"),
  t("productLinks.skuStyle"),
  t("productLinks.skuModel")
]);
const skuValueOptions = computed(() => {
  const options = new Map<string, string[]>();
  for (const sku of detail.value?.skus ?? []) {
    for (const attr of sku.attrValues) {
      const title = attr.attrTitle?.trim();
      const value = attr.attrValue?.trim();
      if (!title || !value) continue;
      if (!options.has(title)) options.set(title, []);
      const values = options.get(title)!;
      if (!values.includes(value)) values.push(value);
    }
  }
  return options;
});
const skuDialogCategories = computed(() => [...skuValueOptions.value.keys()]);
const skuNoAvailableCombination = computed(() => {
  if (modelMode.value !== "multiple" || !skuDialogCategories.value.length) return false;
  const categories = skuDialogCategories.value;
  const choices = categories.map(category => skuValueOptions.value.get(category) ?? []);
  if (choices.some(values => !values.length)) return true;
  const used = new Set(form.skus.map(sku => skuCombinationKey(sku.attrValues)));
  const combinations: string[][] = [[]];
  for (const values of choices) {
    const next: string[][] = [];
    for (const prefix of combinations) {
      for (const value of values) next.push([...prefix, value]);
    }
    combinations.splice(0, combinations.length, ...next);
  }
  return (
    combinations.length > 0 &&
    combinations.every(values =>
      used.has(
        skuCombinationKey(
          values.map((value, index) => ({ attrTitle: categories[index], attrValue: value }))
        )
      )
    )
  );
});
function skuCombinationKey(attrValues: Array<{ attrTitle: string; attrValue: string }>): string {
  return [...attrValues]
    .sort((first, second) => first.attrTitle.localeCompare(second.attrTitle))
    .map(attr => `${attr.attrTitle}:${attr.attrValue}`)
    .join(";");
}
const variantCategories = computed(() => {
  const populated = new Set(
    activeSkus.value.flatMap(sku =>
      sku.attrValues.filter(attr => attr.attrValue.trim()).map(attr => attr.attrTitle)
    )
  );
  return [...new Set([...skuSpecLabels.value, ...populated])].filter(category =>
    populated.has(category)
  );
});
const skuCollator = new Intl.Collator(undefined, { numeric: true, sensitivity: "base" });
const displayedSkus = computed(() => {
  const [colorTitle, sizeTitle] = skuSpecLabels.value;
  const colors = new Map<string, EditableSku[]>();
  for (const sku of activeSkus.value) {
    const color = specValue(sku, colorTitle);
    if (!colors.has(color)) colors.set(color, []);
    colors.get(color)?.push(sku);
  }
  return [...colors.values()].flatMap(group =>
    group.sort((first, second) =>
      compareSizes(specValue(first, sizeTitle), specValue(second, sizeTitle))
    )
  );
});

function specValue(sku: EditableSku, title: string): string {
  return sku.attrValues.find(attr => attr.attrTitle === title)?.attrValue.trim() ?? "";
}

function apparelSizeRank(value: string): number | undefined {
  const size = value.toUpperCase();
  const standard: Record<string, number> = { S: 0, M: 1, L: 2 };
  if (size in standard) return standard[size];
  const group = /^(?:(\d+)X|(X+))([SL])$/.exec(size);
  if (!group) return undefined;
  const count = group[1] ? Number(group[1]) : group[2].length;
  return group[3] === "S" ? -count : 2 + count;
}

function compareSizes(first: string, second: string): number {
  if (!first || !second) return Number(!first) - Number(!second);
  const a = apparelSizeRank(first);
  const b = apparelSizeRank(second);
  if (a != null && b != null) return a - b;
  if (a != null || b != null) return a != null ? -1 : 1;
  return skuCollator.compare(first, second);
}

let draftSequence = 0;
function nextDraftId() {
  return "draft-" + ++draftSequence;
}
function emptySingleSku(): EditableSku {
  return {
    id: nextDraftId(),
    attrValues: [],
    price: form.price,
    stock: form.stock,
    imageUrl: null,
    forSale: true
  };
}

const blocks = ref<Awaited<ReturnType<typeof getSourceDetailBlocks>>>(null);
const remoteLoading = ref(false);
const productName = computed(() => detail.value?.name ?? "");
const loading = ref(false);
const detailFailed = ref(false);
const editing = ref(false);
const saving = ref(false);
const formRef = ref<FormInstance>();
const form = reactive({
  name: "",
  images: [] as string[],
  price: "",
  stock: null as number | null,
  skus: [] as EditableSku[]
});
const fieldErrors = ref<Record<string, string>>({});

const IMAGE_URL = /^https:\/\/[^\s/?#]+\S*$/;
const previewUrl = computed(() => {
  const url = detail.value?.imageUrl ?? "";
  return IMAGE_URL.test(url) ? url : "";
});

const rules = computed<FormRules>(() => ({
  name: [
    { required: true, whitespace: true, message: t("productLinks.titleRequired"), trigger: "blur" },
    { max: 100, message: t("productLinks.titleLimit"), trigger: "blur" }
  ]
}));

function openEdit(): void {
  void router.push({ name: "ProductLinkEdit", params: { id: props.productId } });
}

function beginEdit(): void {
  if (!detail.value || !canEdit.value) return;
  bulkPrice.value = "";
  bulkStock.value = null;
  form.name = detail.value.name;
  form.images = [...(detail.value.images ?? [])];
  form.price = detail.value.price ?? "";
  form.stock = detail.value.stock ?? null;
  resetSkuDraft();
  fieldErrors.value = {};
  editing.value = true;
}

function restoreSkuStructure() {
  const prices = new Map(form.skus.map(sku => [sku.id, { price: sku.price, stock: sku.stock }]));
  const single = singleSku.value;
  resetSkuDraft();
  for (const sku of form.skus) Object.assign(sku, prices.get(sku.id));
  if (singleSku.value && single) {
    singleSku.value.price = single.price;
    singleSku.value.stock = single.stock;
  }
}

function resetSkuDraft() {
  if (!detail.value) return;
  bulkPrice.value = "";
  bulkStock.value = null;
  const skus = (detail.value.skus ?? []).map(sku => ({ ...sku, forSale: sku.forSale ?? true }));
  modelMode.value = skus.length ? "multiple" : "single";
  singleSku.value = modelMode.value === "single" ? (skus[0] ?? emptySingleSku()) : undefined;
  form.skus = singleSku.value ? [] : skus;
}

// Model images, sale switches and the single / multiple mode switch remain preview-only.
const structureChanged = computed(() => {
  const saved = detail.value?.skus ?? [];
  if (!saved.length) {
    const row = singleSku.value;
    return (
      modelMode.value !== "single" ||
      !!row?.attrValues.length ||
      !!row?.imageUrl ||
      row?.forSale === false
    );
  }
  if (modelMode.value !== "multiple") return true;
  const savedById = new Map(saved.map(sku => [sku.id, sku]));
  return form.skus.some(sku => {
    const original = savedById.get(sku.id);
    if (original) {
      return sku.imageUrl !== original.imageUrl || sku.forSale !== (original.forSale ?? true);
    }
    return !!sku.imageUrl || sku.forSale === false;
  });
});

async function loadDetail(): Promise<void> {
  loading.value = true;
  detailFailed.value = false;
  try {
    detail.value = await getSourceProduct(props.productId);
    if (props.startInEdit) beginEdit();
    if (props.startInEdit) void loadRemote();
  } catch (error) {
    detailFailed.value = true;
    notifyError(error);
  } finally {
    loading.value = false;
  }
}

// Earlier refreshes stored prices and quantities without model images. Recover
// only exact, unambiguous matches. The inventory order can differ from the form.
function recoverModelImages() {
  const categories = inventory.value?.categories;
  if (!categories?.length || !hasVariantOptions.value) return;
  const images = new Map<string, string | null>();
  for (const variant of inventory.value?.variants ?? []) {
    const key = skuCombinationKey(
      categories.map((attrTitle, index) => ({
        attrTitle,
        attrValue: variant.options![index]
      }))
    );
    images.set(key, images.has(key) ? null : (variant.imageUrl ?? null));
  }
  const byId = new Map(form.skus.map(row => [row.id, row]));
  for (const original of detail.value?.skus ?? []) {
    const row = byId.get(original.id);
    if (!row || original.imageUrl || row.imageUrl) continue;
    const url = images.get(skuCombinationKey(original.attrValues));
    if (url && IMAGE_URL.test(url)) {
      original.imageUrl = url;
      row.imageUrl = url;
    }
  }
}

let remoteRequest = 0;
async function loadRemote(): Promise<void> {
  const request = ++remoteRequest;
  remoteLoading.value = true;
  try {
    const [currentInventory, currentBlocks] = await Promise.all([
      getSourceInventory(props.productId).catch(() => null),
      getSourceDetailBlocks(props.productId).catch(() => null)
    ]);
    if (request !== remoteRequest) return;
    inventory.value = currentInventory;
    blocks.value = currentBlocks;
    recoverModelImages();
  } finally {
    if (request === remoteRequest) remoteLoading.value = false;
  }
}

function goBack(): void {
  const path = route.path;
  void router.push({ name: "ProductLinks" }).then(failure => {
    if (!failure && props.startInEdit) tabs.close(path);
  });
}

function cancel(): void {
  if (props.startInEdit) goBack();
  else editing.value = false;
}

async function uploadImages(event: Event): Promise<void> {
  const input = event.target as HTMLInputElement;
  const files = Array.from(input.files ?? []);
  input.value = "";
  if (!editable.value || !files.length) return;
  if (files.length > 15 - form.images.length) {
    ElMessage.error(t("productLinks.invalidImageCount"));
    return;
  }
  if (files.some(file => file.size > 2 * 1024 * 1024)) {
    ElMessage.error(t("productLinks.imageTooLarge"));
    return;
  }
  uploadingImages.value = true;
  try {
    for (const file of files) {
      try {
        form.images.push(await uploadSourceProductImage(props.productId, file));
      } catch (error) {
        notifyError(error);
      }
    }
  } finally {
    uploadingImages.value = false;
  }
}

async function refreshBaseline(): Promise<void> {
  if (!canEdit.value || refreshing.value) return;
  refreshing.value = true;
  try {
    detail.value = await refreshSourceProduct(props.productId);
    beginEdit();
    void loadRemote();
  } catch (error) {
    notifyError(error);
  } finally {
    refreshing.value = false;
  }
}

function applyBulkPrice(value: string): void {
  const price = value.trim();
  if (!editable.value || !price) return;
  if (!/^\d{1,12}(?:\.\d{1,2})?$/.test(price)) {
    ElMessage.error(t("productLinks.invalidPriceStock"));
    return;
  }
  activeSkus.value.forEach(sku => {
    sku.price = price;
  });
}

function applyBulkStock(value: number | null | undefined): void {
  if (
    !editable.value ||
    value == null ||
    !Number.isInteger(value) ||
    value < 0 ||
    value > 2147483647
  )
    return;
  activeSkus.value.forEach(sku => {
    sku.stock = value;
  });
}

function changeModel(value: unknown): void {
  if (!editable.value) return;
  if (value === "single" && modelMode.value === "multiple" && form.skus.length) {
    const priced = form.skus
      .map(sku => sku.price)
      .filter(price => /^\d+(?:\.\d{1,2})?$/.test(price));
    if (priced.length)
      form.price = priced.reduce((min, price) => (Number(price) < Number(min) ? price : min));
    const total = form.skus.reduce((sum, sku) => sum + (sku.stock ?? 0), 0);
    form.stock = total <= 2147483647 ? total : null;
  }
  if (value === "single") singleSku.value ??= emptySingleSku();
  if (value === "single" || value === "multiple") modelMode.value = value;
}

function openSkuDialog(): void {
  const values = modelMode.value === "single" ? singleSku.value?.attrValues : undefined;
  skuValues.value = skuDialogCategories.value.map(
    category => values?.find(attr => attr.attrTitle === category)?.attrValue ?? ""
  );
  skuDialog.value = true;
}

function addSku(): void {
  const attrValues = skuDialogCategories.value.map((attrTitle, index) => ({
    attrTitle,
    attrValue: skuValues.value[index]?.trim() ?? ""
  }));
  if (
    !attrValues.length ||
    attrValues.some(attr => !attr.attrValue) ||
    skuNoAvailableCombination.value
  ) {
    ElMessage.error(t("productLinks.previewSkuRequired"));
    return;
  }
  const existing = modelMode.value === "single" ? singleSku.value : undefined;
  if (
    !existing &&
    modelMode.value === "multiple" &&
    form.skus.some(sku => skuCombinationKey(sku.attrValues) === skuCombinationKey(attrValues))
  ) {
    ElMessage.error(t("productLinks.previewSkuDuplicate"));
    return;
  }
  const sku = {
    id: existing?.id ?? nextDraftId(),
    attrValues,
    price: existing?.price ?? (bulkPrice.value || form.price),
    stock: existing?.stock ?? bulkStock.value ?? (modelMode.value === "single" ? form.stock : 0),
    imageUrl: existing?.imageUrl ?? null,
    forSale: existing?.forSale ?? true
  };
  if (modelMode.value === "single") singleSku.value = sku;
  else form.skus.push(sku);
  skuDialog.value = false;
}

async function removeSku(row: EditableSku): Promise<void> {
  if (!editable.value || modelMode.value !== "multiple" || form.skus.length <= 1) return;
  try {
    await ElMessageBox.confirm(t("productLinks.deleteSkuConfirm"), t("common.confirm"), {
      type: "warning"
    });
  } catch {
    return;
  }
  form.skus = form.skus.filter(sku => sku.id !== row.id);
}

function selectSkuImage(row: EditableSku): void {
  if (!editable.value) return;
  skuImageTarget.value = row;
  skuImagePicker.value?.click();
}

async function uploadSkuImage(event: Event): Promise<void> {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  const row = skuImageTarget.value;
  input.value = "";
  if (!row || !file || !editable.value) return;
  if (file.size > 2 * 1024 * 1024) {
    ElMessage.error(t("productLinks.imageTooLarge"));
    return;
  }
  uploadingImages.value = true;
  try {
    row.imageUrl = await new Promise<string>((resolve, reject) => {
      const reader = new FileReader();
      reader.onload = () => resolve(String(reader.result));
      reader.onerror = () => reject(reader.error);
      reader.readAsDataURL(file);
    });
  } catch (error) {
    notifyError(error);
  } finally {
    uploadingImages.value = false;
  }
}

async function save(): Promise<void> {
  if (!editable.value || !formRef.value || detail.value?.revision == null) return;
  const product = detail.value;
  const expectedRevision = detail.value.revision;
  saving.value = true;
  fieldErrors.value = {};
  form.name = form.name.trim();
  try {
    if (!(await formRef.value.validate().catch(() => false))) return;
    if (structureChanged.value) {
      ElMessage.warning(t("productLinks.skuDraft"));
      return;
    }
    const skus = activeSkus.value;
    if (modelMode.value === "multiple" && !skus.length) {
      ElMessage.error(t("productLinks.previewSkuRequired"));
      return;
    }
    const entries = skus.length ? skus : [form];
    if (!form.images.length || form.images.length > 15) {
      ElMessage.error(t("productLinks.invalidImageCount"));
      return;
    }
    if (
      entries.some(
        entry =>
          !/^\d{1,12}(?:\.\d{1,2})?$/.test(entry.price.trim()) ||
          entry.stock == null ||
          !Number.isInteger(entry.stock) ||
          entry.stock < 0 ||
          entry.stock > 2147483647
      )
    ) {
      ElMessage.error(t("productLinks.invalidPriceStock"));
      return;
    }
    const savedIds = new Set((detail.value?.skus ?? []).map(saved => saved.id));
    await editSourceProduct(props.productId, {
      name: form.name,
      category: product.category,
      rate: product.rate ?? null,
      images: form.images,
      price: (skus[0]?.price ?? form.price).trim(),
      stock: modelMode.value === "single" ? (skus[0]?.stock ?? form.stock) : null,
      skus:
        modelMode.value === "multiple"
          ? skus.map((sku): SourceProductSkuEdit => {
              const price = sku.price.trim();
              const stock = sku.stock!;
              return savedIds.has(sku.id)
                ? { id: sku.id, price, stock }
                : {
                    attrValues: sku.attrValues.map(attr => ({
                      attrTitle: attr.attrTitle,
                      attrValue: attr.attrValue
                    })),
                    price,
                    stock
                  };
            })
          : undefined,
      expectedRevision
    });
    ElMessage.success(t("productLinks.saved"));
    goBack();
  } catch (error) {
    fieldErrors.value = serverFieldErrors(error, ["name"]);
    notifyError(error);
  } finally {
    saving.value = false;
  }
}

onMounted(loadDetail);
</script>

<template>
  <div v-loading="loading" class="link-page">
    <header class="link-header">
      <div>
        <el-button
          link
          type="primary"
          :icon="ArrowLeft"
          :disabled="saving || uploadingImages"
          @click="goBack"
        >
          {{ t("productLinks.backToList") }}
        </el-button>
        <h1>{{ t(editing ? "productLinks.editTitle" : "productLinks.detailTitle") }}</h1>
      </div>
      <div v-if="detail && !editing && canEdit" class="link-header__actions">
        <el-button type="primary" @click="openEdit">{{ t("common.edit") }}</el-button>
      </div>
    </header>

    <el-result v-if="detailFailed" icon="error" :title="t('productLinks.detailFailed')">
      <template #extra
        ><el-button @click="loadDetail">{{ t("productLinks.retry") }}</el-button></template
      >
    </el-result>

    <template v-else-if="detail">
      <div
        class="link-page__grid"
        :class="{ 'link-page__grid--editor': route.name === 'ProductLinkEdit' }"
      >
        <el-card shadow="never">
          <template #header
            ><h2>{{ t("productLinks.basicInfo") }}</h2></template
          >
          <el-form
            v-if="editing"
            ref="formRef"
            :model="form"
            :rules="rules"
            hide-required-asterisk
            label-width="112px"
            label-position="left"
            :disabled="saving"
            @submit.prevent="save"
          >
            <el-form-item v-if="incomplete"
              ><el-alert type="warning" :closable="false" :title="t('productLinks.incomplete')"
            /></el-form-item>
            <el-form-item v-if="!ready" :label="t('productLinks.syncBaseline')">
              <el-button :loading="refreshing" :disabled="!canEdit" @click="refreshBaseline">
                {{ t("productLinks.refreshForEdit") }}
              </el-button>
            </el-form-item>
            <el-form-item :label="t('productLinks.productImages')">
              <input
                ref="imageInput"
                type="file"
                accept="image/jpeg,image/png"
                multiple
                hidden
                @change="uploadImages"
              />
              <div v-loading="remoteLoading || uploadingImages" class="source-gallery">
                <div v-for="(url, index) in gallery" :key="index" class="source-gallery__tile">
                  <el-image
                    :src="url"
                    :preview-src-list="gallery"
                    :initial-index="index"
                    preview-teleported
                    fit="cover"
                  />
                  <button
                    v-if="ready"
                    type="button"
                    class="source-gallery__remove"
                    :aria-label="t('productLinks.removeImage', { position: index + 1 })"
                    :disabled="!editable"
                    @click="form.images.splice(index, 1)"
                  >
                    <el-icon><Close /></el-icon>
                  </button>
                </div>
                <button
                  v-if="ready && form.images.length < 15"
                  type="button"
                  class="source-gallery__add"
                  :aria-label="t('productLinks.addImage')"
                  :disabled="!editable"
                  @click="imageInput?.click()"
                >
                  <el-icon><Plus /></el-icon>
                </button>
                <span v-else-if="!remoteLoading && !gallery.length">—</span>
              </div>
              <div class="gallery-hint">{{ t("productLinks.galleryHint") }}</div>
            </el-form-item>
            <el-form-item :label="t('productLinks.title')" prop="name" :error="fieldErrors.name">
              <el-input
                v-model="form.name"
                :disabled="!editable"
                class="source-title-input"
                type="textarea"
                :rows="2"
                maxlength="100"
                show-word-limit
              />
            </el-form-item>
            <el-form-item :label="t('productLinks.productCategory')">
              <span>{{ inventory?.categoryPath || "—" }}</span>
            </el-form-item>
            <el-alert
              :title="t('productLinks.localOnly')"
              type="info"
              :closable="false"
              show-icon
            />
          </el-form>
          <div v-else class="link-basic">
            <el-image v-if="previewUrl" :src="previewUrl" fit="contain" class="main-image" />
            <el-icon v-else class="main-image main-image--empty"><Picture /></el-icon>
            <div class="link-basic__name">
              <span>{{ t("productLinks.title") }}</span><strong>{{ productName }}</strong>
            </div>
          </div>
        </el-card>

        <el-card v-if="editing" v-loading="remoteLoading" shadow="never">
          <template #header
            ><h2>{{ t("productLinks.modelPricing") }}</h2></template
          >
          <el-form label-position="left" label-width="112px">
            <el-form-item :label="t('productLinks.modelType')">
              <el-radio-group
                :model-value="ready ? modelMode : modelType"
                :disabled="!editable"
                @update:model-value="changeModel"
              >
                <el-radio value="single">{{ t("productLinks.singleModel") }}</el-radio>
                <el-radio value="multiple">{{ t("productLinks.multilevel") }}</el-radio>
              </el-radio-group>
            </el-form-item>
          </el-form>
          <h3>{{ t("productLinks.priceAndStock") }}</h3>
          <el-alert
            v-if="ready && editing && structureChanged"
            :closable="false"
            type="warning"
            :title="t('productLinks.skuDraft')"
          />
          <input
            ref="skuImagePicker"
            type="file"
            accept="image/jpeg,image/png"
            hidden
            @change="uploadSkuImage"
          />
          <div v-if="ready" class="sku-actions">
            <el-button v-if="structureChanged" :disabled="!editable" @click="restoreSkuStructure">{{
              t("productLinks.resetSku")
            }}</el-button>
            <el-button :disabled="!editable" @click="openSkuDialog">{{
              t(
                modelMode === "single" && singleSku?.attrValues.length
                  ? "productLinks.editSku"
                  : "productLinks.addSku"
              )
            }}</el-button>
          </div>
          <el-table
            v-if="ready && (modelMode === 'multiple' || activeSkus.length)"
            :data="displayedSkus"
            row-key="id"
            stripe
            class="sku-table"
          >
            <el-table-column
              v-for="category in variantCategories"
              :key="category"
              :label="category"
              min-width="104"
            >
              <template #default="{ row }">{{
                row.attrValues.find((attr: { attrTitle: string }) => attr.attrTitle === category)
                  ?.attrValue ?? "—"
              }}</template>
            </el-table-column>
            <el-table-column :label="t('productLinks.variantImage')" width="100">
              <template #default="{ row }">
                <div class="source-gallery__tile sku-image-tile">
                  <el-image
                    v-if="row.imageUrl"
                    :src="row.imageUrl"
                    :preview-src-list="[row.imageUrl]"
                    preview-teleported
                    fit="cover"
                    class="variant-image"
                  />
                  <button
                    v-if="row.imageUrl"
                    type="button"
                    class="source-gallery__remove"
                    :aria-label="t('productLinks.removeSkuImage')"
                    :disabled="!editable"
                    @click="row.imageUrl = null"
                  >
                    <el-icon><Close /></el-icon>
                  </button>
                  <button
                    v-else
                    type="button"
                    class="source-gallery__add sku-image-add"
                    :aria-label="t('productLinks.uploadSkuImage')"
                    :disabled="!editable"
                    @click="selectSkuImage(row)"
                  >
                    <el-icon><Plus /></el-icon>
                  </button>
                </div>
              </template>
            </el-table-column>
            <el-table-column :label="t('productLinks.price')" min-width="194">
              <template #header>
                <div class="sku-bulk-field">
                  <span>{{ t("productLinks.price") }}</span>
                  <div class="sku-value-field" v-if="modelMode === 'multiple'">
                    <el-input
                      v-model="bulkPrice"
                      :placeholder="t('productLinks.bulkPrice')"
                      :aria-label="t('productLinks.bulkPrice')"
                      :disabled="!editable"
                      inputmode="decimal"
                      @change="applyBulkPrice"
                    /><span>{{ t("productLinks.skuYuan") }}</span>
                  </div>
                </div>
              </template>
              <template #default="{ row }"
                ><div class="sku-value-field">
                  <el-input v-model="row.price" inputmode="decimal" :disabled="!editable" /><span>{{
                    t("productLinks.skuYuan")
                  }}</span>
                </div></template
              >
            </el-table-column>
            <el-table-column :label="t('productLinks.stock')" min-width="194">
              <template #header>
                <div class="sku-bulk-field">
                  <span>{{ t("productLinks.stock") }}</span>
                  <div class="sku-value-field" v-if="modelMode === 'multiple'">
                    <el-input-number
                      v-model="bulkStock"
                      :placeholder="t('productLinks.bulkStock')"
                      :aria-label="t('productLinks.bulkStock')"
                      :controls="false"
                      :min="0"
                      :max="2147483647"
                      :precision="0"
                      :disabled="!editable"
                      @change="applyBulkStock"
                    /><span>{{ t("productLinks.skuPieces") }}</span>
                  </div>
                </div>
              </template>
              <template #default="{ row }"
                ><div class="sku-value-field">
                  <el-input-number
                    v-model="row.stock"
                    :min="0"
                    :max="2147483647"
                    :step="1"
                    :precision="0"
                    :disabled="!editable"
                  /><span>{{ t("productLinks.skuPieces") }}</span>
                </div></template
              >
            </el-table-column>
            <el-table-column :label="t('productLinks.skuForSale')" width="110">
              <template #default="{ row }">
                <el-switch
                  v-model="row.forSale"
                  :aria-label="t('productLinks.skuForSale')"
                  :disabled="!editable"
                />
              </template>
            </el-table-column>
            <el-table-column
              v-if="modelMode === 'multiple'"
              :label="t('common.actions')"
              width="96"
            >
              <template #default="{ row }">
                <el-button
                  link
                  type="danger"
                  :disabled="!editable || form.skus.length <= 1"
                  @click="removeSku(row)"
                  >{{ t("productLinks.deleteSku") }}</el-button
                >
              </template>
            </el-table-column>
          </el-table>
          <el-form v-else-if="ready" inline>
            <el-form-item :label="t('productLinks.price')"
              ><el-input v-model="form.price" inputmode="decimal" :disabled="!editable"
            /></el-form-item>
            <el-form-item :label="t('productLinks.stock')"
              ><el-input-number
                v-model="form.stock"
                :min="0"
                :max="2147483647"
                :step="1"
                :precision="0"
                :disabled="!editable"
            /></el-form-item>
          </el-form>
          <el-table v-else-if="inventory?.variants.length" :data="inventory.variants" stripe>
            <template v-if="hasVariantOptions">
              <el-table-column
                v-for="(category, index) in inventory.categories"
                :key="index"
                :label="category"
                min-width="104"
              >
                <template #default="{ row }">{{ row.options[index] }}</template>
              </el-table-column>
            </template>
            <el-table-column
              v-else
              prop="name"
              :label="t('productLinks.variantName')"
              min-width="158"
            />
            <el-table-column :label="t('productLinks.variantImage')" width="100">
              <template #default="{ row }">
                <el-image
                  v-if="row.imageUrl"
                  :src="row.imageUrl"
                  :preview-src-list="[row.imageUrl]"
                  preview-teleported
                  fit="cover"
                  class="variant-image"
                />
                <span v-else>—</span>
              </template>
            </el-table-column>
            <el-table-column :label="t('productLinks.price')" min-width="120" align="right">
              <template #default="{ row }">{{
                formatAmountWithCurrency(row.price, detail?.priceCurrency)
              }}</template>
            </el-table-column>
            <el-table-column :label="t('productLinks.stock')" min-width="92" align="right">
              <template #default="{ row }">{{ row.stock ?? "—" }}</template>
            </el-table-column>
          </el-table>
          <el-descriptions v-else :column="2">
            <el-descriptions-item :label="t('productLinks.price')">{{
              formatAmountWithCurrency(detail?.price, detail?.priceCurrency)
            }}</el-descriptions-item>
            <el-descriptions-item :label="t('productLinks.stock')">{{
              inventory?.stock ?? "—"
            }}</el-descriptions-item>
          </el-descriptions>
        </el-card>

        <el-dialog
          v-model="skuDialog"
          :title="
            t(
              modelMode === 'single' && singleSku?.attrValues.length
                ? 'productLinks.editSku'
                : 'productLinks.addSku'
            )
          "
          width="min(440px, 95vw)"
        >
          <el-alert
            v-if="skuNoAvailableCombination"
            :closable="false"
            type="info"
            :title="t('productLinks.skuNoAvailableCombination')"
            show-icon
          />
          <el-form label-position="top">
            <el-form-item
              v-for="(category, index) in skuDialogCategories"
              :key="category"
              :label="category"
            >
              <el-select
                v-model="skuValues[index]"
                :placeholder="t('productLinks.previewSkuValue')"
                :disabled="skuNoAvailableCombination"
              >
                <el-option
                  v-for="value in skuValueOptions.get(category) ?? []"
                  :key="value"
                  :label="value"
                  :value="value"
                />
              </el-select>
            </el-form-item>
          </el-form>
          <template #footer>
            <el-button @click="skuDialog = false">{{ t("common.cancel") }}</el-button>
            <el-button type="primary" :disabled="skuNoAvailableCombination" @click="addSku">{{
              t("common.confirm")
            }}</el-button>
          </template>
        </el-dialog>

        <el-card v-if="editing" v-loading="remoteLoading" shadow="never">
          <template #header
            ><h2>{{ t("productLinks.graphicDetail") }}</h2></template
          >
          <div
            v-if="blocks?.length"
            class="detail-scroll"
            role="region"
            :aria-label="t('productLinks.graphicDetail')"
            tabindex="0"
          >
            <div class="detail-preview">
              <div v-for="(block, index) in blocks" :key="index">
                <p v-if="block.text">{{ block.text }}</p>
                <el-image
                  v-if="block.imageUrl?.startsWith('https://')"
                  :src="block.imageUrl"
                  fit="contain"
                />
              </div>
            </div>
          </div>
          <el-empty
            v-else
            :description="t(blocks ? 'productLinks.noDetail' : 'productLinks.remoteUnavailable')"
            :image-size="64"
          />
        </el-card>

        <el-card shadow="never">
          <template #header
            ><h2>{{ t("productLinks.catalogue") }}</h2></template
          >
          <el-descriptions :column="1">
            <el-descriptions-item :label="t('productLinks.sourceShop')">
              {{ formatNameWithCode(detail?.shopName, detail?.weidianShopId) }}
            </el-descriptions-item>
            <el-descriptions-item :label="t('productLinks.motherItemId')"
              ><CopyText :value="detail?.weidianItemId"
            /></el-descriptions-item>
            <el-descriptions-item :label="t('common.status')">{{
              t(detail?.status === 1 ? "productLinks.onSale" : "productLinks.offSale")
            }}</el-descriptions-item>
          </el-descriptions>
        </el-card>
      </div>
    </template>
    <footer v-if="editing && detail" class="edit-actions">
      <el-button :disabled="saving || uploadingImages" @click="cancel">{{
        t("common.cancel")
      }}</el-button>
      <el-button type="primary" :loading="saving" :disabled="!editable" @click="save">
        {{ t("common.save") }}
      </el-button>
    </footer>
  </div>
</template>

<style scoped>
.link-page {
  display: flex;
  flex-direction: column;
  gap: var(--tcrm-space-4);
  min-width: 0;
}
.edit-actions {
  position: sticky;
  bottom: 0;
  z-index: 10;
  display: flex;
  justify-content: center;
  padding: 12px;
  background: var(--el-bg-color);
  box-shadow: 0 -3px 12px rgb(0 0 0 / 6%);
}
.edit-actions .el-button {
  min-width: 108px;
}
.link-header {
  display: flex;
  align-items: end;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: var(--tcrm-space-3);
}
.link-header h1 {
  margin: var(--tcrm-space-2) 0 0;
}
.link-page h2 {
  margin: 0;
  font-size: var(--tcrm-font-size-section);
}
.link-page__grid {
  display: grid;
  grid-template-columns: minmax(0, 1.5fr) minmax(0, 1fr);
  gap: var(--tcrm-space-4);
  align-items: start;
}
.link-page__grid--editor {
  grid-template-columns: minmax(0, 1fr);
}
.detail-scroll {
  max-height: min(60vh, 560px);
  overflow-y: auto;
  scrollbar-gutter: stable;
}
.detail-scroll:focus-visible {
  outline: 2px solid var(--el-color-primary);
  outline-offset: 2px;
}
.detail-preview {
  max-width: 440px;
  margin-inline: auto;
  overflow-wrap: anywhere;
  white-space: pre-wrap;
}
.detail-preview :deep(.el-image) {
  display: block;
  width: 100%;
}
.link-basic {
  display: grid;
  grid-template-columns: 128px minmax(0, 1fr);
  gap: var(--tcrm-space-4);
}
.link-basic__name {
  display: grid;
  gap: var(--tcrm-space-2);
  align-content: start;
  overflow-wrap: anywhere;
}
.main-image {
  width: 128px;
  height: 128px;
  border-radius: var(--tcrm-radius-tag);
  background: var(--tcrm-color-muted);
}
.main-image--empty {
  color: var(--tcrm-color-text-secondary);
  font-size: var(--tcrm-font-size-title);
}
@media (max-width: 1100px) {
  .link-page__grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
@media (max-width: 570px) {
  .link-basic {
    grid-template-columns: minmax(0, 1fr);
  }
}
.source-gallery {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  width: 100%;
}
.source-gallery__tile {
  position: relative;
  display: flex;
}
.source-gallery :deep(.el-image),
.source-gallery__add {
  width: 88px;
  height: 88px;
  border-radius: var(--tcrm-radius-tag);
}
.source-gallery__add,
.source-gallery__remove {
  display: grid;
  place-items: center;
  cursor: pointer;
}
.source-gallery__add {
  border: 1px dashed var(--el-border-color);
  background: var(--el-fill-color-blank);
  color: var(--el-text-color-secondary);
  font-size: var(--tcrm-font-size-title);
}
.source-gallery__add:hover:not(:disabled) {
  border-color: var(--el-color-primary);
  color: var(--el-color-primary);
}
.source-gallery__remove {
  position: absolute;
  top: 4px;
  right: 4px;
  width: 24px;
  height: 24px;
  padding: 0;
  border: 0;
  border-radius: 50%;
  background: rgb(0 0 0 / 70%);
  color: white;
  opacity: 0;
  pointer-events: none;
}
.source-gallery__tile:hover .source-gallery__remove,
.source-gallery__tile:focus-within .source-gallery__remove {
  opacity: 1;
  pointer-events: auto;
}
.source-gallery button:disabled {
  cursor: default;
}
@media (hover: none) {
  .source-gallery__remove {
    opacity: 1;
    pointer-events: auto;
  }
}
.sku-actions {
  margin-bottom: 12px;
}
.sku-bulk-field {
  display: grid;
  gap: 4px;
  text-align: center;
}
.sku-bulk-field :deep(.el-input__inner) {
  text-align: center;
}
.sku-table :deep(th.el-table__cell) {
  background-color: var(--el-fill-color-light);
}
.sku-value-field {
  display: flex;
  justify-content: center;
  align-items: center;
  gap: 8px;
  white-space: nowrap;
}
.sku-value-field :deep(.el-input),
.sku-value-field :deep(.el-input-number) {
  width: 144px;
  flex: none;
}
.sku-value-field :deep(.el-input-number .el-input) {
  width: 100%;
}
.sku-image-add {
  width: 48px;
  height: 48px;
  font-size: var(--tcrm-font-size-section);
}
.sku-image-tile {
  width: 48px;
}
.sku-image-tile .source-gallery__remove {
  width: 18px;
  height: 18px;
  right: 2px;
  top: 2px;
}
.variant-image {
  width: 48px;
  height: 48px;
  border-radius: 6px;
  vertical-align: middle;
}

.gallery-hint {
  color: var(--tcrm-color-text-secondary);
}
.source-title-input {
  max-width: 480px;
}
</style>
