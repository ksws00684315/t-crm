<script setup lang="ts">
import { ArrowLeft, Close, Picture, Plus } from "@element-plus/icons-vue";
import { ElMessage, type FormInstance, type FormRules } from "element-plus";
import { computed, onMounted, reactive, ref } from "vue";
import { useI18n } from "vue-i18n";
import { useRoute, useRouter } from "vue-router";
import { listKolItems } from "@/api/product/kol-item";
import {
  editSourceProduct,
  getSourceDetailBlocks,
  getSourceInventory,
  getSourceProduct,
  refreshSourceProduct,
  uploadSourceProductImage,
  type SourceProductDetail
} from "@/api/product/source-product";
import type { KolItemVO } from "@/api/types";
import CopyText from "@/components/CopyText.vue";
import DataTable, { type DataColumn } from "@/components/DataTable.vue";
import { useUserStore } from "@/stores/user";
import { useTabsStore } from "@/stores/tabs";
import { formatAmountWithCurrency, formatInstant, formatNameWithCode } from "@/utils/format";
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
const ready = computed(() => detail.value?.remoteLoaded === true && detail.value.revision != null);
const imageInput = ref<HTMLInputElement>();
const uploadingImages = ref(false);
const editable = computed(
  () => ready.value && canEdit.value && !saving.value && !uploadingImages.value
);
const refreshing = ref(false);
const bulkPrice = ref("");
const bulkStock = ref<number | null>(null);
type EditableSku = NonNullable<SourceProductDetail["skus"]>[number];
const categoryOrder = ["颜色", "尺码", "款式", "型号"];
const variantCategories = computed(() => {
  const populated = new Set(
    form.skus.flatMap(sku =>
      sku.attrValues.filter(attr => attr.attrValue.trim()).map(attr => attr.attrTitle)
    )
  );
  return [...new Set([...categoryOrder, ...populated])].filter(category => populated.has(category));
});
const skuCollator = new Intl.Collator(undefined, { numeric: true, sensitivity: "base" });
const displayedSkus = computed(() => {
  if (!form.skus.length) return [form];
  const colors = new Map<string, EditableSku[]>();
  for (const sku of form.skus) {
    const color = specValue(sku, "颜色");
    if (!colors.has(color)) colors.set(color, []);
    colors.get(color)?.push(sku);
  }
  return [...colors.values()].flatMap(group =>
    group.sort((first, second) => compareSizes(specValue(first, "尺码"), specValue(second, "尺码")))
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

const blocks = ref<Awaited<ReturnType<typeof getSourceDetailBlocks>>>(null);
const remoteLoading = ref(false);
const productName = computed(() => detail.value?.name ?? "");
const loading = ref(false);
const detailFailed = ref(false);
const editing = ref(false);
const saving = ref(false);
const formRef = ref<FormInstance>();
const form = reactive({
  id: "single",
  name: "",
  images: [] as string[],
  price: "",
  stock: null as number | null,
  skus: [] as NonNullable<SourceProductDetail["skus"]>
});
const fieldErrors = ref<Record<string, string>>({});
const children = ref<KolItemVO[]>([]);
const childPage = ref(1);
const childSize = ref(10);
const childTotal = ref(0);
const childrenLoading = ref(false);
const childrenFailed = ref(false);
let childRequest = 0;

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
  form.skus = (detail.value.skus ?? []).map(sku => ({ ...sku }));
  fieldErrors.value = {};
  editing.value = true;
}

async function loadDetail(): Promise<void> {
  loading.value = true;
  detailFailed.value = false;
  try {
    detail.value = await getSourceProduct(props.productId);
    if (props.startInEdit) beginEdit();
    if (props.startInEdit) void loadRemote();
    void loadChildren();
  } catch (error) {
    detailFailed.value = true;
    notifyError(error);
  } finally {
    loading.value = false;
  }
}

async function loadRemote(): Promise<void> {
  remoteLoading.value = true;
  try {
    [inventory.value, blocks.value] = await Promise.all([
      getSourceInventory(props.productId).catch(() => null),
      getSourceDetailBlocks(props.productId).catch(() => null)
    ]);
  } finally {
    remoteLoading.value = false;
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
  displayedSkus.value.forEach(sku => {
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
  displayedSkus.value.forEach(sku => {
    sku.stock = value;
  });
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
    const entries = form.skus.length ? form.skus : [form];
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
    await editSourceProduct(props.productId, {
      name: form.name,
      category: product.category,
      rate: product.rate ?? null,
      images: form.images,
      price: (form.skus[0]?.price ?? form.price).trim(),
      stock: form.skus.length ? null : form.stock,
      skus: form.skus.length
        ? form.skus.map(({ id, price, stock }) => ({ id, price: price.trim(), stock }))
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
      <div v-if="detail" class="link-header__actions">
        <template v-if="editing">
          <el-button :disabled="saving || uploadingImages" @click="cancel">{{
            t("common.cancel")
          }}</el-button>
          <el-button type="primary" :loading="saving" :disabled="!editable" @click="save">
            {{ t("common.save") }}
          </el-button>
        </template>
        <el-button v-else-if="canEdit" type="primary" @click="openEdit">{{
          t("common.edit")
        }}</el-button>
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
            label-width="112px"
            label-position="left"
            :disabled="saving"
            @submit.prevent="save"
          >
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
                :model-value="ready ? (form.skus.length ? 'multiple' : 'single') : modelType"
                disabled
              >
                <el-radio value="single">{{ t("productLinks.singleModel") }}</el-radio>
                <el-radio value="multiple">{{ t("productLinks.multilevel") }}</el-radio>
              </el-radio-group>
            </el-form-item>
          </el-form>
          <h3>{{ t("productLinks.priceAndStock") }}</h3>
          <el-table v-if="ready" :data="displayedSkus" row-key="id" stripe class="sku-table">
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
            <el-table-column :label="t('productLinks.price')" min-width="194">
              <template #header>
                <div class="sku-bulk-field">
                  <span>{{ t("productLinks.price") }}</span>
                  <div class="sku-value-field" v-if="form.skus.length">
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
                  <div class="sku-value-field" v-if="form.skus.length">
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
          </el-table>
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
            <el-descriptions-item :label="t('productLinks.itemId')"
              ><CopyText :value="detail?.weidianItemId"
            /></el-descriptions-item>
            <el-descriptions-item :label="t('productLinks.productCode')"
              ><CopyText :value="detail?.productCode"
            /></el-descriptions-item>
            <el-descriptions-item :label="t('productLinks.category')">{{
              detail?.category || "—"
            }}</el-descriptions-item>
            <el-descriptions-item :label="t('productLinks.displayPrice')">{{
              formatAmountWithCurrency(detail?.price, detail?.priceCurrency)
            }}</el-descriptions-item>
            <el-descriptions-item :label="t('common.status')">{{
              t(detail?.status === 1 ? "productLinks.onSale" : "productLinks.offSale")
            }}</el-descriptions-item>
            <el-descriptions-item :label="t('productLinks.updatedAt')">{{
              formatInstant(detail?.updateTime)
            }}</el-descriptions-item>
            <el-descriptions-item :label="t('productLinks.originalUrl')">
              <div v-if="sourceUrl" class="source-link">
                <el-link
                  type="primary"
                  :href="sourceUrl"
                  target="_blank"
                  rel="noopener noreferrer"
                  >{{ t("mapping.open") }}</el-link
                >
                <CopyText :value="sourceUrl" />
              </div>
              <span v-else>—</span>
            </el-descriptions-item>
          </el-descriptions>
          <h3>{{ t("productLinks.childLinks") }}</h3>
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
        </el-card>
      </div>
    </template>
  </div>
</template>

<style scoped>
.link-page {
  display: flex;
  flex-direction: column;
  gap: var(--tcrm-space-4);
  min-width: 0;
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
  font-size: 16px;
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
.source-link {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--tcrm-space-2);
}
.main-image {
  width: 128px;
  height: 128px;
  border-radius: var(--tcrm-radius-tag);
  background: var(--tcrm-color-muted);
}
.main-image--empty {
  color: var(--tcrm-color-text-secondary);
  font-size: 24px;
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
  font-size: 24px;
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
