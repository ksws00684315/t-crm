<script setup lang="ts">
import { Picture } from "@element-plus/icons-vue";
import { computed, onMounted, reactive, ref } from "vue";
import { useI18n } from "vue-i18n";
import { listShops } from "@/api/product/shop";
import { listSourceProducts, type SourceProduct } from "@/api/product/source-product";
import type { ShopOptionVO } from "@/api/types";
import CopyText from "@/components/CopyText.vue";
import DataTable, { type DataColumn } from "@/components/DataTable.vue";
import ListSearch, { type SearchChip } from "@/components/ListSearch.vue";
import RowActions, { type RowAction } from "@/components/RowActions.vue";
import { useUserStore } from "@/stores/user";
import { formatInstant, formatNameWithCode } from "@/utils/format";
import { notifyError } from "@/utils/notify";
import { productAbilities } from "@/utils/permission";
import { readPageSize } from "@/utils/table-prefs";
import SourceProductDrawer from "./SourceProductDrawer.vue";

defineOptions({ name: "ProductLinksPage" });

const { t } = useI18n();
const user = useUserStore();
const canEdit = computed(() => productAbilities(user.user).canEditProduct);
const form = reactive({ keyword: "", shopId: "", status: undefined as 0 | 1 | undefined });
const filters = ref({ ...form });
const shops = ref<ShopOptionVO[]>([]);
const rows = ref<SourceProduct[]>([]);
const page = ref(1);
const size = ref(readPageSize("source-product-links", 20));
const total = ref(0);
const loading = ref(false);
const failed = ref(false);
const selected = ref<{ id: string; edit: boolean } | null>(null);
let request = 0;

const columns = computed<DataColumn[]>(() => [
  { key: "name", label: t("productLinks.product"), minWidth: 245, align: "left", tooltip: true },
  { key: "weidianItemId", label: t("productLinks.itemId"), minWidth: 140 },
  {
    key: "shopName",
    label: t("productLinks.sourceShop"),
    minWidth: 175,
    align: "left",
    tooltip: true
  },
  { key: "status", label: t("common.status"), minWidth: 95 },
  { key: "updateTime", label: t("productLinks.updatedAt"), minWidth: 155 },
  { key: "actions", label: t("common.actions"), minWidth: 115 }
]);

const chips = computed<SearchChip[]>(() => {
  const { keyword, shopId, status } = filters.value;
  const list: SearchChip[] = [];
  if (keyword) list.push({ key: "keyword", label: t("productLinks.product"), text: keyword });
  if (shopId) {
    const shop = shops.value.find(item => item.id === shopId);
    list.push({
      key: "shopId",
      label: t("productLinks.sourceShop"),
      text: shop?.shopName ?? shopId
    });
  }
  if (status !== undefined) {
    list.push({ key: "status", label: t("common.status"), text: statusText(status) });
  }
  return list;
});

function statusText(status: 0 | 1): string {
  return t(status === 1 ? "productLinks.onSale" : "productLinks.offSale");
}

function asProduct(row: object): SourceProduct {
  return row as SourceProduct;
}

function actions(row: SourceProduct): RowAction[] {
  return [
    {
      key: "detail",
      label: t("common.detail"),
      testId: "source-product-detail",
      onClick: () => (selected.value = { id: row.id, edit: false })
    },
    {
      key: "edit",
      label: t("common.edit"),
      testId: "source-product-edit",
      hidden: !canEdit.value,
      onClick: () => (selected.value = { id: row.id, edit: true })
    }
  ];
}

async function load(): Promise<void> {
  const id = ++request;
  loading.value = true;
  failed.value = false;
  const { keyword, shopId, status } = filters.value;
  try {
    const result = await listSourceProducts({
      keyword: keyword || undefined,
      shopId: shopId || undefined,
      status,
      page: page.value,
      size: size.value
    });
    if (id !== request) return;
    rows.value = result.items;
    total.value = Number(result.total);
  } catch (error) {
    if (id !== request) return;
    rows.value = [];
    total.value = 0;
    failed.value = true;
    notifyError(error);
  } finally {
    if (id === request) loading.value = false;
  }
}

function search(): void {
  filters.value = {
    ...form,
    keyword: form.keyword.trim(),
    status: form.status === 0 || form.status === 1 ? form.status : undefined
  };
  page.value = 1;
  void load();
}

function reset(): void {
  Object.assign(form, { keyword: "", shopId: "", status: undefined });
  search();
}

function remove(key: string): void {
  Object.assign(form, filters.value);
  if (key === "keyword") form.keyword = "";
  if (key === "shopId") form.shopId = "";
  if (key === "status") form.status = undefined;
  search();
}

function onPage(next: number): void {
  page.value = next;
  void load();
}

function onSize(next: number): void {
  size.value = next;
  onPage(1);
}

onMounted(() => {
  void load();
  void listShops()
    .then(options => (shops.value = options))
    .catch(notifyError);
});
</script>

<template>
  <div class="list-page">
    <ListSearch
      :title="t('route.productLinks')"
      :chips="chips"
      @search="search"
      @reset="reset"
      @remove="remove"
    >
      <template #primary>
        <el-form-item :label="t('productLinks.product')">
          <el-input
            v-model="form.keyword"
            clearable
            maxlength="64"
            :placeholder="t('productLinks.searchHint')"
          />
        </el-form-item>
        <el-form-item :label="t('productLinks.sourceShop')">
          <el-select
            v-model="form.shopId"
            clearable
            filterable
            :placeholder="t('productLinks.allShops')"
          >
            <el-option
              v-for="shop in shops"
              :key="shop.id"
              :label="formatNameWithCode(shop.shopName, shop.shopCode)"
              :value="shop.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('common.status')">
          <el-select v-model="form.status" clearable :placeholder="t('productLinks.allStatuses')">
            <el-option :value="1" :label="statusText(1)" />
            <el-option :value="0" :label="statusText(0)" />
          </el-select>
        </el-form-item>
      </template>
    </ListSearch>

    <DataTable
      table-id="source-product-links"
      fill-available-height
      :rows="rows"
      :columns="columns"
      :loading="loading"
      :failed="failed"
      :page="page"
      :size="size"
      :total="total"
      :filter-count="chips.length"
      @update:page="onPage"
      @update:size="onSize"
      @refresh="load"
      @retry="load"
      @clear-filters="reset"
    >
      <template #cell-name="{ row }">
        <div class="product-cell">
          <el-image
            v-if="asProduct(row).imageUrl"
            :src="asProduct(row).imageUrl!"
            fit="cover"
            class="product-thumb"
          >
            <template #error
              ><el-icon class="product-thumb product-thumb--empty"><Picture /></el-icon
            ></template>
          </el-image>
          <el-icon v-else class="product-thumb product-thumb--empty"><Picture /></el-icon>
          <span class="product-name">{{ asProduct(row).name }}</span>
        </div>
      </template>
      <template #cell-weidianItemId="{ row }"
        ><CopyText :value="asProduct(row).weidianItemId"
      /></template>
      <template #cell-shopName="{ row }">
        {{ formatNameWithCode(asProduct(row).shopName, asProduct(row).weidianShopId) }}
      </template>
      <template #cell-status="{ row }">
        {{ statusText(asProduct(row).status) }}
      </template>
      <template #cell-updateTime="{ row }">{{ formatInstant(asProduct(row).updateTime) }}</template>
      <template #actions="{ row }">
        <RowActions v-if="asProduct(row).id" :actions="actions(asProduct(row))" />
      </template>
    </DataTable>

    <SourceProductDrawer
      v-if="selected"
      :key="selected.id"
      :product-id="selected.id"
      :start-in-edit="selected.edit"
      :can-edit="canEdit"
      @close="selected = null"
      @saved="load"
    />
  </div>
</template>

<style scoped>
.product-cell {
  display: flex;
  align-items: center;
  gap: var(--tcrm-space-2);
  min-width: 0;
}
.product-thumb {
  width: var(--tcrm-space-6);
  height: var(--tcrm-space-6);
  flex: none;
  border-radius: var(--tcrm-radius-tag);
}
.product-thumb--empty {
  background: var(--tcrm-color-muted);
  color: var(--tcrm-color-text-secondary);
}
.product-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
</style>
