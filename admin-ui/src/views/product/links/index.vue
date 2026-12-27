<script setup lang="ts">
import { Picture } from "@element-plus/icons-vue";
import { ElMessage, ElMessageBox } from "element-plus";
import {
  computed,
  onActivated,
  onDeactivated,
  onMounted,
  onBeforeUnmount,
  reactive,
  ref
} from "vue";
import { useI18n } from "vue-i18n";
import { useRouter } from "vue-router";
import {
  listProductChildren,
  type ProductChild,
  listRefreshTargets,
  refreshSourceProduct,
  listSourceProducts,
  addSourceProduct,
  listPendingMothers,
  parseSourceIds,
  setSourceProductStatus,
  type SourceProduct,
  type SourceProductQuery
} from "@/api/product/source-product";
import { listShops } from "@/api/product/shop";
import type { ShopOptionVO } from "@/api/types";
import { ApiError } from "@/utils/http/error";
import { confirmPull } from "./confirmPull";
import { refreshFailure } from "./syncFailure";
import CopyText from "@/components/CopyText.vue";
import DataTable, { type DataColumn } from "@/components/DataTable.vue";
import ListSearch from "@/components/ListSearch.vue";
import RowActions, { type RowAction } from "@/components/RowActions.vue";
import { useUserStore } from "@/stores/user";
import {
  formatAmountRangeWithCurrency,
  formatAmountWithCurrency,
  formatInstant
} from "@/utils/format";
import { notifyError } from "@/utils/notify";
import { productAbilities } from "@/utils/permission";
import { readPageSize } from "@/utils/table-prefs";

defineOptions({ name: "ProductLinksPage" });

const { t } = useI18n();
const router = useRouter();
const user = useUserStore();
const abilities = computed(() => productAbilities(user.user));
const blankFilters = () => ({
  name: "",
  itemId: "",
  status: undefined as 0 | 1 | undefined,
  createdFrom: "",
  createdTo: "",
  minPrice: undefined as number | undefined,
  maxPrice: undefined as number | undefined,
  minSales: undefined as number | undefined,
  maxSales: undefined as number | undefined
});
const form = reactive(blankFilters());
const filters = ref(blankFilters());
const rows = ref<SourceProduct[]>([]);
const page = ref(1);
const adjustedOrder = ref<"asc" | "desc">();
function sortAdjusted({ order }: { order: "ascending" | "descending" | null }): void {
  adjustedOrder.value = order === "ascending" ? "asc" : order === "descending" ? "desc" : undefined;
  page.value = 1;
  void load();
}
const size = ref(readPageSize("source-product-catalogue", 20));
const total = ref(0);
const loading = ref(false);
const failed = ref(false);
const pending = ref<string | null>(null);
const addVisible = ref(false);
const adding = ref(false);
const loadingShops = ref(false);
const shops = ref<ShopOptionVO[]>([]);
const shopId = ref("");
const itemId = ref("");
const pendingMothers = ref<Array<{ shopId: string; itemId: string }>>([]);
const pendingOptions = computed(() =>
  pendingMothers.value
    .filter(row => row.shopId === shopId.value)
    .map(row => ({ value: row.itemId, label: row.itemId }))
);
const validItemId = computed(() => /^[0-9]{1,32}$/.test(itemId.value));

const batch = ref(false);
const ids = ref<string[]>([]);
const duplicates = ref(0);
const failures = ref<string[]>([]);
const done = ref(0);
const importing = ref(false);
const cancelBatch = ref(false);
const fileName = ref("");
let batchTenant: string | null | undefined;

function resetBatch() {
  ids.value = [];
  duplicates.value = 0;
  done.value = 0;
  failures.value = [];
  fileName.value = "";
}

async function parseFile(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = "";
  if (!file || adding.value) return;
  resetBatch();
  adding.value = true;
  try {
    const rows = (await parseSourceIds(file)).map(id => id.trim());
    const bad = rows.findIndex(id => !/^[1-9][0-9]{0,31}$/.test(id));
    if (bad >= 0) {
      ElMessage.error(t("productLinks.invalidRow", { row: bad + 1 }));
      return;
    }
    ids.value = [...new Set(rows)];
    duplicates.value = rows.length - ids.value.length;
    fileName.value = file.name;
  } catch (error) {
    notifyError(error);
  } finally {
    adding.value = false;
  }
}

async function importBatch() {
  if (!shopId.value || !ids.value.length || adding.value || done.value) return;
  const shop = shopId.value;
  adding.value = importing.value = true;
  cancelBatch.value = false;
  try {
    for (const id of ids.value) {
      if (
        disposed ||
        cancelBatch.value ||
        batchTenant !== user.user?.tenantId ||
        !abilities.value.canEditProduct
      )
        break;
      try {
        await addSourceProduct(shop, id);
      } catch (error) {
        failures.value.push(
          id + " · " + (error instanceof Error ? error.message : t("productLinks.importError"))
        );
        if (error instanceof ApiError && [0, 401, 403, 429].includes(error.status))
          cancelBatch.value = true;
      }
      done.value++;
    }
    if (!disposed && batchTenant === user.user?.tenantId) await load();
  } finally {
    adding.value = importing.value = false;
  }
}

async function openAdd(): Promise<void> {
  if (loadingShops.value || adding.value) return;
  loadingShops.value = true;
  try {
    shops.value = (await listShops()).filter(
      shop => shop.status === 1 && shop.channel === "WEIDIAN"
    );
    if (!shops.value.length) {
      ElMessage.warning(t("productLinks.noShops"));
      return;
    }
    pendingMothers.value = await listPendingMothers();
    shopId.value = shops.value.length === 1 ? shops.value[0].id : "";
    itemId.value = "";
    batchTenant = user.user?.tenantId;
    batch.value = false;
    resetBatch();
    addVisible.value = true;
  } catch (error) {
    notifyError(error);
  } finally {
    loadingShops.value = false;
  }
}

async function addProduct(): Promise<void> {
  if (batch.value) return importBatch();
  if (adding.value || !shopId.value || !validItemId.value) return;
  adding.value = true;
  try {
    await addSourceProduct(shopId.value, itemId.value);
    addVisible.value = false;
    ElMessage.success(t("productLinks.added"));
    Object.assign(form, blankFilters(), { itemId: itemId.value });
    search();
  } catch (error) {
    notifyError(error);
  } finally {
    adding.value = false;
  }
}

let refreshOnReturn = false;
let request = 0;

const columns = computed<DataColumn[]>(() => [
  {
    key: "description",
    label: t("productLinks.description"),
    minWidth: 225,
    align: "left",
    interactive: true,
    tooltip: false
  },
  { key: "price", label: t("productLinks.price"), minWidth: 124, amount: true, align: "right" },
  { key: "sales", label: t("productLinks.sales"), minWidth: 65 },
  { key: "stock", label: t("productLinks.stock"), minWidth: 72 },
  { key: "createTime", label: t("productLinks.createdAt"), minWidth: 155 },
  { key: "status", label: t("common.status"), minWidth: 72 },
  { key: "syncStatus", label: t("productLinks.syncStatus"), minWidth: 112 },
  { key: "weidianItemId", label: t("productLinks.catalogueItemId"), minWidth: 138 },
  {
    key: "childCount",
    label: t("productLinks.childCount"),
    minWidth: 100,
    interactive: true,
    tooltip: false
  },
  { key: "adjustedAt", label: t("productLinks.updatedAt"), minWidth: 180, sortable: true },
  { key: "actions", label: t("common.actions"), minWidth: 175 }
]);

const SOURCE_SYNC_STATE_KEYS: Record<string, string> = {
  NOT_TRACKED: "productLinks.sourceSyncStates.untracked",
  SYNCED: "productLinks.sourceSyncStates.synced",
  PENDING: "productLinks.sourceSyncStates.pending",
  SYNCING: "productLinks.sourceSyncStates.syncing",
  PARTIAL_FAILED: "productLinks.sourceSyncStates.partialFailed",
  FAILED: "productLinks.sourceSyncStates.failed",
  CONFLICT: "productLinks.sourceSyncStates.conflict"
};

function sourceSyncText(status: string): string {
  return SOURCE_SYNC_STATE_KEYS[status] ? t(SOURCE_SYNC_STATE_KEYS[status]) : status;
}

function openUpdateLog(id: string): void {
  void router.push({ name: "ProductLinkUpdateLog", params: { id } });
}

const filterCount = computed(
  () =>
    Object.values(filters.value).filter(
      value => value !== "" && value !== undefined && value !== null
    ).length
);

function statusText(status: 0 | 1): string {
  return t(status === 1 ? "productLinks.onSale" : "productLinks.offSale");
}

function asProduct(row: object): SourceProduct {
  return row as SourceProduct;
}

function priceText(product: SourceProduct): string {
  return (
    formatAmountRangeWithCurrency(product.minPrice, product.maxPrice, product.priceCurrency) ??
    formatAmountWithCurrency(product.price, product.priceCurrency)
  );
}

function openProduct(id: string, edit = false): void {
  refreshOnReturn = true;
  void router.push({ name: edit ? "ProductLinkEdit" : "ProductLinkDetail", params: { id } });
}

const childProduct = ref<SourceProduct>();
const childRows = ref<ProductChild[]>([]);
const childVisible = ref(false);
const childLoading = ref(false);
let childRequest = 0;
async function showChildren(row: SourceProduct) {
  const seq = ++childRequest;
  childProduct.value = row;
  childVisible.value = true;
  childRows.value = [];
  childLoading.value = true;
  try {
    const rows = await listProductChildren(row.id);
    if (seq === childRequest) childRows.value = rows;
  } catch (error) {
    if (seq === childRequest && childVisible.value) {
      childVisible.value = false;
      notifyError(error);
    }
  } finally {
    if (seq === childRequest) childLoading.value = false;
  }
}

function actions(row: SourceProduct): RowAction[] {
  const publish = row.status === 0;
  const action = t(publish ? "productLinks.putOnSale" : "productLinks.takeOffSale");
  return [
    {
      key: "edit",
      label: t("productLinks.editListing"),
      testId: "source-product-edit",
      hidden: !abilities.value.canEditProduct,
      onClick: () => openProduct(row.id, true)
    },
    {
      key: publish ? "on-sale" : "off-sale",
      label: action,
      testId: publish ? "source-product-on-sale" : "source-product-off-sale",
      hidden: !abilities.value.canChangeStatus,
      disabled: pending.value !== null,
      onClick: () => void changeStatus(row, action)
    },
    {
      key: "update",
      label: t("productLinks.pullOne"),
      testId: "source-product-update",
      hidden: !abilities.value.canEditProduct,
      disabled: pending.value !== null,
      onClick: () => void pull(row)
    },
    {
      key: "update-log",
      label: t("productLinks.updateLog"),
      testId: "source-product-update-log",
      onClick: () => void router.push({ name: "ProductLinkUpdateLog", params: { id: row.id } })
    }
  ];
}

const batchResult = ref("");
function eligible(selected: object[], target: 0 | 1) {
  return selected.map(asProduct).filter(item => item.status !== target);
}
async function changeBatch(selected: object[], target: 0 | 1) {
  const items = eligible(selected, target);
  const tenant = user.user?.tenantId;
  if (!items.length || !tenant || pending.value || !abilities.value.canChangeStatus) return;
  const action = t(target ? "productLinks.putOnSale" : "productLinks.takeOffSale");
  pending.value = "status";
  stopped.value = false;
  try {
    const confirmed = await ElMessageBox.confirm(
      t("productLinks.batchConfirm", {
        action,
        count: items.length,
        skip: selected.length - items.length
      }),
      action,
      { type: "warning", confirmButtonText: action }
    ).then(
      () => true,
      () => false
    );
    if (!confirmed || stopped.value || disposed || tenant !== user.user?.tenantId) return;
    batchResult.value = "";
    progress.value = { done: 0, total: items.length };
    const failures: string[] = [];
    for (const item of items) {
      if (
        stopped.value ||
        disposed ||
        tenant !== user.user?.tenantId ||
        !abilities.value.canChangeStatus
      )
        break;
      try {
        await setSourceProductStatus(item.id, target);
      } catch (error) {
        failures.push(item.weidianItemId);
        if (failures.length === 1) notifyError(error);
        if (!(error instanceof ApiError) || [0, 401, 403, 429].includes(error.status))
          stopped.value = true;
      }
      progress.value.done++;
    }
    if (disposed || tenant !== user.user?.tenantId) return;
    const { done, total } = progress.value;
    batchResult.value =
      t("productLinks.batchResult", {
        action,
        ok: done - failures.length,
        failed: failures.length,
        left: total - done
      }) + (failures.length ? t("productLinks.failedIds", { ids: failures.join(", ") }) : "");
    await load();
  } finally {
    pending.value = null;
    progress.value = null;
  }
}

async function changeStatus(row: SourceProduct, action: string): Promise<void> {
  const publish = row.status === 0;
  if (pending.value) return;
  pending.value = row.id;
  try {
    const accepted = await ElMessageBox.confirm(
      t(publish ? "productLinks.onSaleConfirm" : "productLinks.offSaleConfirm", {
        name: row.name
      }),
      action,
      {
        type: "warning",
        confirmButtonText: action
      }
    ).then(
      () => true,
      () => false
    );
    if (!accepted) return;
    await setSourceProductStatus(row.id, publish ? 1 : 0);
    ElMessage.success(t(publish ? "productLinks.onSaleSaved" : "productLinks.offSaleSaved"));
    await load();
  } catch (error) {
    notifyError(error);
  } finally {
    pending.value = null;
  }
}

const progress = ref<{ done: number; total: number } | null>(null);
const stopped = ref(false);
let disposed = false;
onBeforeUnmount(() => {
  disposed = true;
  stopped.value = true;
});

async function pull(row?: SourceProduct): Promise<void> {
  if (pending.value || !abilities.value.canEditProduct) return;
  pending.value = row?.id ?? "all";
  stopped.value = false;
  try {
    if (!(await confirmPull(t, !row)) || disposed) return;
    if (row) {
      const updated = await refreshSourceProduct(row.id);
      const failure = refreshFailure(updated);
      if (failure.failed) ElMessage.error(failure.reason || t("productLinks.incomplete"));
      else ElMessage.success(t("productLinks.pullCompleted"));
    } else {
      const ids = [...new Set(await listRefreshTargets())];
      if (!ids.length) {
        ElMessage.info(t("productLinks.nothingToPull"));
        return;
      }
      progress.value = { done: 0, total: ids.length };
      let failed = 0;
      const tenant = user.user?.tenantId;
      // Do not queue thousands of requests or retry a potentially billable read.
      for (const id of ids) {
        if (stopped.value || tenant !== user.user?.tenantId || !abilities.value.canEditProduct)
          break;
        try {
          const updated = await refreshSourceProduct(id);
          if (refreshFailure(updated).failed) failed++;
        } catch (error) {
          failed++;
          const halt = error instanceof ApiError && [0, 401, 403, 429].includes(error.status);
          if (failed === 1 || halt) notifyError(error);
          if (halt) stopped.value = true;
        }
        progress.value.done++;
      }
      if (disposed) return;
      const { done, total } = progress.value;
      ElMessage({
        type: failed || stopped.value ? "warning" : "success",
        message: t("productLinks.pullSummary", {
          total,
          ok: done - failed,
          failed,
          left: total - done
        })
      });
    }
    if (!disposed) await load();
  } catch (error) {
    notifyError(error);
  } finally {
    progress.value = null;
    pending.value = null;
  }
}

async function load(): Promise<void> {
  const id = ++request;
  loading.value = true;
  failed.value = false;
  const edit = filters.value;
  const query: SourceProductQuery = {
    name: edit.name || undefined,
    itemId: edit.itemId || undefined,
    status: edit.status,
    createdFrom: edit.createdFrom || undefined,
    createdTo: edit.createdTo || undefined,
    minPrice: edit.minPrice ?? undefined,
    maxPrice: edit.maxPrice ?? undefined,
    minSales: edit.minSales ?? undefined,
    maxSales: edit.maxSales ?? undefined,
    adjustedOrder: adjustedOrder.value,
    page: page.value,
    size: size.value
  };
  try {
    const result = await listSourceProducts(query);
    if (id !== request) return;
    if (result.items.length === 0 && page.value > 1) {
      page.value = Math.max(1, Math.ceil(Number(result.total) / size.value));
      if (page.value !== query.page) {
        await load();
        return;
      }
    }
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

function inverted<T extends string | number>(from: T | undefined, to: T | undefined): boolean {
  return from != null && to != null && from !== "" && to !== "" && from > to;
}

function search(): void {
  if (
    inverted(form.createdFrom, form.createdTo) ||
    inverted(form.minPrice, form.maxPrice) ||
    inverted(form.minSales, form.maxSales)
  ) {
    ElMessage.warning(t("productLinks.rangeInvalid"));
    return;
  }
  filters.value = {
    ...form,
    name: form.name.trim(),
    itemId: form.itemId.trim(),
    status: form.status === 0 || form.status === 1 ? form.status : undefined
  };
  onPage(1);
}

function reset(): void {
  Object.assign(form, blankFilters());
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

onMounted(load);
onDeactivated(() => {
  if (pending.value === "status") stopped.value = true;
  cancelBatch.value = true;
  request++;
  refreshOnReturn = true;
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
      :search-label="t('productLinks.filter')"
      stack-actions
      @search="search"
      @reset="reset"
    >
      <template #actions>
        <el-button
          v-if="abilities.canEditProduct"
          :disabled="pending !== null"
          :loading="pending === 'all'"
          data-test="source-pull-all"
          @click="pull()"
          >{{ t("productLinks.pullAll") }}</el-button
        >
        <el-button
          v-if="abilities.canEditProduct"
          type="primary"
          :loading="loadingShops"
          data-test="source-add"
          :disabled="pending !== null"
          @click="openAdd"
          >{{ t("productLinks.add") }}</el-button
        >
      </template>
      <template #primary>
        <div class="link-filters">
          <el-form-item :label="t('productLinks.productName')">
            <el-input v-model="form.name" clearable maxlength="200" />
          </el-form-item>
          <el-form-item :label="t('productLinks.catalogueItemId')">
            <el-input v-model="form.itemId" clearable maxlength="32" />
          </el-form-item>
          <el-form-item :label="t('productLinks.productStatus')">
            <el-select v-model="form.status" clearable :placeholder="t('productLinks.allStatuses')">
              <el-option :value="1" :label="statusText(1)" />
              <el-option :value="0" :label="statusText(0)" />
            </el-select>
          </el-form-item>
          <el-form-item :label="t('productLinks.createdAt')">
            <div class="filter-range">
              <el-date-picker
                v-model="form.createdFrom"
                type="date"
                value-format="YYYY-MM-DD"
                :placeholder="t('productLinks.fromDate')"
                :aria-label="t('productLinks.fromDate')"
              />
              <span aria-hidden="true">–</span>
              <el-date-picker
                v-model="form.createdTo"
                type="date"
                value-format="YYYY-MM-DD"
                :placeholder="t('productLinks.toDate')"
                :aria-label="t('productLinks.toDate')"
              />
            </div>
          </el-form-item>
          <el-form-item :label="t('productLinks.priceRange')">
            <div class="filter-range">
              <el-input-number
                v-model="form.minPrice"
                :min="0"
                :max="999999999999.99"
                :precision="2"
                :controls="false"
                :placeholder="t('productLinks.minPrice')"
                :aria-label="t('productLinks.minPrice')"
              />
              <span aria-hidden="true">–</span>
              <el-input-number
                v-model="form.maxPrice"
                :min="0"
                :max="999999999999.99"
                :precision="2"
                :controls="false"
                :placeholder="t('productLinks.maxPrice')"
                :aria-label="t('productLinks.maxPrice')"
              />
            </div>
          </el-form-item>
          <el-form-item :label="t('productLinks.salesRange')">
            <div class="filter-range">
              <el-input-number
                v-model="form.minSales"
                :min="0"
                :max="Number.MAX_SAFE_INTEGER"
                :precision="0"
                :controls="false"
                :placeholder="t('productLinks.minSales')"
                :aria-label="t('productLinks.minSales')"
              />
              <span aria-hidden="true">–</span>
              <el-input-number
                v-model="form.maxSales"
                :min="0"
                :max="Number.MAX_SAFE_INTEGER"
                :precision="0"
                :controls="false"
                :placeholder="t('productLinks.maxSales')"
                :aria-label="t('productLinks.maxSales')"
              />
            </div>
          </el-form-item>
        </div>
      </template>
    </ListSearch>
    <el-alert v-if="batchResult" :title="batchResult" type="info" @close="batchResult = ''" />
    <div v-if="progress" class="pull-progress">
      <span>{{ t("productLinks.pullProgress", progress) }}</span>
      <el-button link type="primary" :disabled="stopped" @click="stopped = true">{{
        t(pending === "status" ? "productLinks.stopBatch" : "productLinks.stopPull")
      }}</el-button>
    </div>
    <el-dialog
      v-model="addVisible"
      :title="t('productLinks.add')"
      width="min(460px, 94vw)"
      :close-on-click-modal="false"
      :close-on-press-escape="!adding"
      :show-close="!adding"
      append-to-body
      destroy-on-close
    >
      <el-form label-position="top" :disabled="adding" @submit.prevent="addProduct">
        <el-radio-group v-model="batch" class="import-mode">
          <el-radio-button :value="false">{{ t("productLinks.singleImport") }}</el-radio-button>
          <el-radio-button :value="true" data-test="batch-mode">{{
            t("productLinks.batchImport")
          }}</el-radio-button>
        </el-radio-group>
        <el-form-item :label="t('productLinks.addShop')" required>
          <el-select
            v-model="shopId"
            filterable
            @change="
              itemId = '';
              resetBatch();
            "
          >
            <el-option
              v-for="shop in shops"
              :key="shop.id"
              :value="shop.id"
              :label="shop.shopName + ' · ' + shop.shopCode"
            />
          </el-select>
        </el-form-item>
        <el-form-item v-if="!batch" :label="t('productLinks.addItemId')" required>
          <el-select-v2
            v-if="pendingOptions.length"
            data-test="pending-mothers"
            v-model="itemId"
            filterable
            :options="pendingOptions"
            :placeholder="t('productLinks.pendingMothers', { count: pendingOptions.length })"
          />
          <el-input
            v-else
            v-model.trim="itemId"
            data-test="source-add-id"
            inputmode="numeric"
            :placeholder="t('productLinks.addIdHint')"
          />
        </el-form-item>
        <template v-if="batch">
          <p>{{ t("productLinks.sheetHint") }}</p>
          <a href="/product-ids.xlsx" download="product-ids.xlsx" data-test="download-ids">{{
            t("productLinks.templateDownload")
          }}</a>
          <input
            type="file"
            data-test="batch-file"
            accept=".xlsx,.csv"
            :disabled="adding"
            :aria-label="t('productLinks.batchImport')"
            @change="parseFile"
          />
          <p v-if="fileName" class="import-summary">
            {{ fileName }} · {{ t("productLinks.sheetCount", { count: ids.length, duplicates }) }}
          </p>
          <el-alert :title="t('productLinks.sheetQuota')" type="warning" :closable="false" />
          <p v-if="done || importing" aria-live="polite">
            {{
              t("productLinks.pullSummary", {
                total: ids.length,
                ok: done - failures.length,
                failed: failures.length,
                left: ids.length - done
              })
            }}
          </p>
          <div v-if="failures.length" class="import-errors">
            <p v-for="failure in failures" :key="failure">{{ failure }}</p>
          </div>
        </template>
        <el-alert v-else :title="t('productLinks.addHint')" type="info" :closable="false" />
      </el-form>
      <template #footer>
        <el-button v-if="importing" :disabled="cancelBatch" @click="cancelBatch = true">{{
          t("productLinks.stopBatch")
        }}</el-button>
        <el-button v-else :disabled="adding" @click="addVisible = false">{{
          t(batch && done ? "productLinks.closeBatch" : "common.cancel")
        }}</el-button>
        <el-button
          v-if="!batch || !done || importing"
          type="primary"
          :loading="adding"
          :disabled="!shopId || (batch ? !ids.length : !validItemId)"
          data-test="source-add-submit"
          @click="addProduct"
          >{{ t(batch ? "productLinks.confirmBatch" : "productLinks.addSubmit") }}</el-button
        >
      </template>
    </el-dialog>

    <DataTable
      table-id="source-product-catalogue"
      :selectable="abilities.canChangeStatus"
      fill-available-height
      :rows="rows"
      :columns="columns"
      :loading="loading"
      :failed="failed"
      :page="page"
      :size="size"
      :total="total"
      :filter-count="filterCount"
      @sort-change="sortAdjusted"
      @update:page="onPage"
      @update:size="onSize"
      @refresh="load"
      @retry="load"
      @clear-filters="reset"
    >
      <template #batch="{ rows: selected }">
        <el-button
          v-for="target in [1, 0] as const"
          :key="target"
          :data-test="'batch-status-' + target"
          :disabled="!!pending || loading || !eligible(selected, target).length"
          @click="changeBatch(selected, target)"
          >{{ t(target ? "productLinks.batchOn" : "productLinks.batchOff") }}</el-button
        >
      </template>
      <template #header-sales>
        <el-tooltip :content="t('productLinks.salesScope')"
          ><span>{{ t("productLinks.sales") }}</span></el-tooltip
        >
      </template>
      <template #header-stock>
        <el-tooltip :content="t('productLinks.savedStockScope')"
          ><span>{{ t("productLinks.stock") }}</span></el-tooltip
        >
      </template>
      <template #cell-description="{ row }">
        <div v-if="asProduct(row).id" class="product-cell">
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
            <button
              class="product-name"
              type="button"
              data-test="source-product-detail"
              @click="openProduct(asProduct(row).id)"
            >
              {{ asProduct(row).name }}
            </button>
            <span
              v-if="asProduct(row).modelCount"
              class="variant-count"
              data-test="source-product-variants"
            >
              {{ t("productLinks.variantCount", { count: asProduct(row).modelCount }) }}
            </span>
          </div>
        </div>
      </template>
      <template #cell-price="{ row }">
        {{ priceText(asProduct(row)) }}
      </template>
      <template #cell-sales="{ row }">{{ asProduct(row).salesQuantity ?? "—" }}</template>
      <template #cell-stock="{ row }">{{ asProduct(row).stock ?? "—" }}</template>
      <template #cell-adjustedAt="{ row }">{{
        asProduct(row).adjustedAt ? formatInstant(asProduct(row).adjustedAt, "Asia/Shanghai") : "—"
      }}</template>
      <template #cell-createTime="{ row }">{{ formatInstant(asProduct(row).createTime) }}</template>
      <template #cell-status="{ row }">
        <el-tag :type="asProduct(row).status === 1 ? 'success' : 'info'" effect="light">
          {{ statusText(asProduct(row).status) }}
        </el-tag>
      </template>
      <template #cell-syncStatus="{ row }">
        <template v-if="asProduct(row).syncStatus">
          <el-tooltip
            v-if="asProduct(row).syncStatus === 'FAILED'"
            :content="asProduct(row).lastError || t('productLinks.syncFailedNoReason')"
            placement="top"
          >
            <el-button
              link
              type="danger"
              data-test="source-product-sync-failed"
              :aria-label="asProduct(row).lastError || t('productLinks.syncFailed')"
              @click="openUpdateLog(asProduct(row).id)"
              >{{ t("productLinks.sourceSyncStates.failed") }}</el-button
            >
          </el-tooltip>
          <el-tag v-else type="info" effect="light">{{
            sourceSyncText(asProduct(row).syncStatus!)
          }}</el-tag>
        </template>
        <span v-else>—</span>
      </template>
      <template #cell-weidianItemId="{ row }"
        ><CopyText :value="asProduct(row).weidianItemId"
      /></template>
      <template #cell-childCount="{ row }">
        <el-button
          v-if="asProduct(row).id"
          link
          type="primary"
          data-test="child-count"
          @click.stop="showChildren(asProduct(row))"
          >{{ asProduct(row).childCount ?? 0 }}</el-button
        >
      </template>
      <template #actions="{ row }"
        ><RowActions
          v-if="asProduct(row).id"
          class="listing-actions"
          :actions="actions(asProduct(row))"
      /></template>
    </DataTable>
    <el-drawer
      v-model="childVisible"
      direction="rtl"
      size="min(780px, 100vw)"
      destroy-on-close
      :title="t('productLinks.childList')"
    >
      <template #header="{ titleId, titleClass }">
        <h2 :id="titleId" class="detail-heading" :class="titleClass">
          {{ t("productLinks.childList")
          }}<CopyText v-if="childProduct?.weidianItemId" :value="childProduct?.weidianItemId" /></h2
      ></template>
      <p class="child-parent">{{ childProduct?.name }} · {{ childProduct?.weidianItemId }}</p>
      <el-table v-loading="childLoading" :data="childRows" stripe max-height="calc(100dvh - 185px)">
        <el-table-column
          type="index"
          :label="t('productLinks.childIndex')"
          width="72"
          align="center"
        />
        <el-table-column :label="t('productLinks.childProductId')" min-width="155">
          <template #default="{ row }"><CopyText :value="row.itemId" /></template>
        </el-table-column>
        <el-table-column :label="t('productLinks.childCreator')" min-width="195">
          <template #default="{ row }">{{
            t("common.nameWithCode", { name: row.creatorName, code: row.creatorCode })
          }}</template>
        </el-table-column>
        <el-table-column :label="t('productLinks.childShop')" min-width="190">
          <template #default="{ row }">{{
            t("common.nameWithCode", { name: row.shopName, code: row.shopCode })
          }}</template>
        </el-table-column>
      </el-table>
    </el-drawer>
  </div>
</template>

<style scoped>
.listing-actions.actions-cell {
  display: inline-grid;
  grid-template-columns: repeat(2, max-content);
  gap: var(--tcrm-space-2) var(--tcrm-space-3);
  justify-items: center;
}
.child-parent {
  color: var(--el-text-color-secondary);
  margin: 0 0 var(--tcrm-space-4);
  overflow-wrap: anywhere;
}

.link-filters {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: var(--tcrm-space-3) var(--tcrm-space-4);
  width: 100%;
}
.link-filters :deep(.el-form-item) {
  width: 100%;
}
.filter-range {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto minmax(0, 1fr);
  gap: var(--tcrm-space-1);
  align-items: center;
  width: 100%;
}
.filter-range :deep(.el-input-number),
.filter-range :deep(.el-date-editor) {
  width: 100%;
}
.product-cell {
  display: flex;
  align-items: flex-start;
  gap: var(--tcrm-space-2);
}
.product-thumb {
  width: 48px;
  height: 48px;
  flex: none;
  border-radius: var(--tcrm-radius-tag);
}
.product-thumb--empty {
  background: var(--tcrm-color-muted);
  color: var(--tcrm-color-text-secondary);
}
.product-identity {
  display: grid;
  justify-items: start;
  gap: var(--tcrm-space-1);
  min-width: 0;
}
.product-name {
  border: 0;
  padding: 0;
  background: none;
  color: inherit;
  font: inherit;
  cursor: pointer;
  text-align: left;
  overflow-wrap: anywhere;
}
.product-name:hover {
  color: var(--el-color-primary);
}
.variant-count {
  font-weight: 400;
  color: var(--el-text-color-secondary);
}
.pull-progress {
  display: flex;
  gap: 12px;
  align-items: center;
  padding: 10px 16px;
  background: var(--el-color-primary-light-9);
}
@media (max-width: 950px) {
  .link-filters {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
@media (max-width: 620px) {
  .link-filters {
    grid-template-columns: minmax(0, 1fr);
  }
}
.import-mode {
  margin-bottom: 16px;
}
.import-summary,
.import-errors {
  overflow-wrap: anywhere;
}
.import-errors {
  max-height: 180px;
  overflow: auto;
  color: var(--el-color-danger);
}
</style>
