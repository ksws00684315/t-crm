<script setup lang="ts">
import { Picture } from "@element-plus/icons-vue";
import { computed, onActivated, onMounted, reactive, ref } from "vue";
import { useI18n } from "vue-i18n";
import { useRouter } from "vue-router";
import { listShops } from "@/api/product/shop";
import { listSourceProducts, type SourceProduct } from "@/api/product/source-product";
import type { ShopOptionVO } from "@/api/types";
import CopyText from "@/components/CopyText.vue";
import DataTable, { type DataColumn } from "@/components/DataTable.vue";
import ListSearch, { type SearchChip } from "@/components/ListSearch.vue";
import RowActions, { type RowAction } from "@/components/RowActions.vue";
import { useUserStore } from "@/stores/user";
import { formatAmountWithCurrency, formatInstant, formatNameWithCode } from "@/utils/format";
import { notifyError } from "@/utils/notify";
import { productAbilities } from "@/utils/permission";
import { readPageSize } from "@/utils/table-prefs";

defineOptions({ name: "ProductLinksPage" });

const { t } = useI18n();
const router = useRouter();
const user = useUserStore();
const canEdit = computed(() => productAbilities(user.user).canEditProduct);
const form = reactive({ keyword: "", shopId: "" });
const filters = ref({ ...form });
const activeStatus = ref<"all" | "on" | "off">("all");
const shops = ref<ShopOptionVO[]>([]);
const rows = ref<SourceProduct[]>([]);
const page = ref(1);
const size = ref(readPageSize("source-product-links", 20));
const total = ref(0);
const loading = ref(false);
const failed = ref(false);
let refreshOnReturn = false;
let request = 0;

const columns = computed<DataColumn[]>(() => [
  { key: "name", label: t("productLinks.product"), minWidth: 245, align: "left", tooltip: true },
  { key: "price", label: t("productLinks.displayPrice"), width: 110, amount: true, align: "right" },
  { key: "category", label: t("productLinks.category"), minWidth: 95, tooltip: true },
  { key: "weidianItemId", label: t("productLinks.itemId"), minWidth: 140 },
  {
    key: "shopName",
    label: t("productLinks.sourceShop"),
    minWidth: 175,
    align: "left",
    tooltip: true
  },
  { key: "status", label: t("common.status"), minWidth: 95 },
  { key: "updateTime", label: t("productLinks.updatedAt"), minWidth: 155, defaultHidden: true },
  { key: "actions", label: t("common.actions"), minWidth: 115 }
]);

const chips = computed<SearchChip[]>(() => {
  const { keyword, shopId } = filters.value;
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
      onClick: () => openProduct(row.id)
    },
    {
      key: "edit",
      label: t("common.edit"),
      testId: "source-product-edit",
      hidden: !canEdit.value,
      onClick: () => openProduct(row.id, true)
    }
  ];
}

function openProduct(id: string, edit = false): void {
  refreshOnReturn = true;
  void router.push({ name: "ProductLinkDetail", params: { id }, query: edit ? { edit: "1" } : {} });
}

async function load(): Promise<void> {
  const id = ++request;
  loading.value = true;
  failed.value = false;
  const { keyword, shopId } = filters.value;
  const status = activeStatus.value === "all" ? undefined : activeStatus.value === "on" ? 1 : 0;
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
  filters.value = { ...form, keyword: form.keyword.trim() };
  page.value = 1;
  void load();
}

function reset(): void {
  Object.assign(form, { keyword: "", shopId: "" });
  activeStatus.value = "all";
  search();
}

function remove(key: string): void {
  Object.assign(form, filters.value);
  if (key === "keyword") form.keyword = "";
  if (key === "shopId") form.shopId = "";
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

onActivated(() => {
  if (refreshOnReturn) {
    refreshOnReturn = false;
    void load();
  }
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
      :filter-count="chips.length + (activeStatus === 'all' ? 0 : 1)"
      @update:page="onPage"
      @update:size="onSize"
      @refresh="load"
      @retry="load"
      @clear-filters="reset"
    >
      <template #toolbar>
        <el-radio-group v-model="activeStatus" :aria-label="t('common.status')" @change="onPage(1)">
          <el-radio-button value="all" :label="t('productLinks.allStatuses')" />
          <el-radio-button value="on" :label="statusText(1)" />
          <el-radio-button value="off" :label="statusText(0)" />
        </el-radio-group>
      </template>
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
          <div class="product-identity">
            <div class="product-name">{{ asProduct(row).name }}</div>
            <span class="product-code">{{ asProduct(row).productCode }}</span>
          </div>
        </div>
      </template>
      <template #cell-price="{ row }">
        {{ formatAmountWithCurrency(asProduct(row).price, asProduct(row).priceCurrency) }}
      </template>
      <template #cell-weidianItemId="{ row }"
        ><CopyText :value="asProduct(row).weidianItemId"
      /></template>
      <template #cell-shopName="{ row }">
        {{ formatNameWithCode(asProduct(row).shopName, asProduct(row).weidianShopId) }}
      </template>
      <template #cell-status="{ row }">
        <el-tag :type="asProduct(row).status === 1 ? 'success' : 'info'" effect="light">
          {{ statusText(asProduct(row).status) }}
        </el-tag>
      </template>
      <template #cell-updateTime="{ row }">{{ formatInstant(asProduct(row).updateTime) }}</template>
      <template #actions="{ row }">
        <RowActions v-if="asProduct(row).id" :actions="actions(asProduct(row))" />
      </template>
    </DataTable>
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
  width: 44px;
  height: 44px;
  flex: none;
  border-radius: var(--tcrm-radius-tag);
}
.product-identity {
  min-width: 0;
}
.product-code {
  color: var(--tcrm-color-text-secondary);
  font-size: 12px;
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
