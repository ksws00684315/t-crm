<script setup lang="ts">
import type { TableProps } from "element-plus";
import { computed, onMounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import { getCreatorOrders, type CreatorOrder, type CreatorOrderLine } from "@/api/creator";
import type { OrderStatus } from "@/api/orders";
import AmountText from "@/components/AmountText.vue";
import CopyText from "@/components/CopyText.vue";
import DataTable, { type DataColumn } from "@/components/DataTable.vue";
import ListSearch from "@/components/ListSearch.vue";
import { formatInstant } from "@/utils/format";
import { localDateRangeToUtc, recentLocalDateRange, type OrderRangeDays } from "@/utils/orders";

defineOptions({ name: "OrdersPage" });
const { t } = useI18n();
const range = ref<OrderRangeDays | "custom">(30);
const dates = ref<[string, string]>(recentLocalDateRange(30));
const customDates = ref<[Date, Date] | null>(null);
const orderNo = ref("");
const productName = ref("");
const status = ref<OrderStatus | "">("");
const orders = ref<CreatorOrder[]>([]);
const total = ref(0);
const page = ref(1);
const size = ref(20);
const loading = ref(false);
const error = ref(false);
let request = 0;

const statusOptions: OrderStatus[] = [
  "UNPAID",
  "PAID",
  "SHIPPED",
  "RECEIVED",
  "COMPLETED",
  "CLOSED",
  "UNKNOWN"
];
const columns = computed<DataColumn[]>(() => [
  { key: "product", label: t("orders.productInfo"), align: "left", minWidth: 245, tooltip: false },
  { key: "quantity", label: t("orders.quantity"), minWidth: 80 },
  { key: "orderStatus", label: t("orders.orderStatus"), minWidth: 130 },
  { key: "payAmount", label: t("orders.orderAmount"), minWidth: 125, amount: true },
  {
    key: "commission",
    label: t("orders.commissionAmount"),
    minWidth: 180,
    amount: true,
    tooltip: false
  }
]);

interface OrderRow {
  id: string;
  kind: "header" | "item";
  order: CreatorOrder;
  item?: CreatorOrderLine;
  index: number;
}

const tableRows = computed(() =>
  orders.value.flatMap((order, index): OrderRow[] => [
    { id: `${index}-header`, kind: "header", order, index: 0 },
    ...(order.items.length ? order.items : [undefined]).map((item, itemIndex): OrderRow => ({
      id: `${index}-${itemIndex}`,
      kind: "item",
      order,
      item,
      index: itemIndex
    }))
  ])
);

function isGroupHeader(row: object) {
  return (row as OrderRow).kind === "header";
}

function rowClass({ row }: { row: object }) {
  return isGroupHeader(row) ? "order-group-header" : "order-group-item";
}

const orderSpan: TableProps<object>["spanMethod"] = ({ row, column }) => {
  if (column.property !== "orderStatus" && column.property !== "payAmount") return;
  const { order, index } = row as OrderRow;
  return index === 0 ? [Math.max(order.items.length, 1), 1] : [0, 0];
};

function rate(order: CreatorOrder) {
  const values = order.items.flatMap(item => {
    const value = item.rateSnapshot;
    if (value == null || !value.trim()) return [];
    if (value.includes("%")) return [value];
    const number = Number(value);
    return [Number.isFinite(number) ? `${(number * 100).toFixed(2)}%` : value];
  });
  return [...new Set(values)].join(" / ") || "—";
}

function statusLabel(value: string) {
  const status = statusOptions.find(option => option === value) ?? "UNKNOWN";
  return t(`orders.statuses.${status}`);
}

const statusTone = {
  UNPAID: "warning",
  PAID: "primary",
  SHIPPED: "primary",
  RECEIVED: "success",
  COMPLETED: "success",
  CLOSED: "info",
  UNKNOWN: "info"
} as const;

function statusType(value: string) {
  return statusTone[statusOptions.find(option => option === value) ?? "UNKNOWN"];
}

function currentFilter() {
  const [orderFrom, orderTo] = localDateRangeToUtc(...dates.value);
  return {
    orderFrom,
    orderTo,
    ...(orderNo.value.trim() ? { orderNo: orderNo.value.trim() } : {}),
    ...(productName.value.trim() ? { productName: productName.value.trim() } : {}),
    ...(status.value ? { orderStatus: status.value } : {})
  };
}

let appliedFilter = currentFilter();

async function load() {
  const current = ++request;
  loading.value = true;
  error.value = false;
  try {
    const result = await getCreatorOrders({ ...appliedFilter, page: page.value, size: size.value });
    if (current !== request) return;
    orders.value = result.items;
    total.value = Number(result.total);
  } catch {
    if (current === request) error.value = true;
  } finally {
    if (current === request) loading.value = false;
  }
}

function updateRange(value: OrderRangeDays | "custom") {
  range.value = value;
  if (value !== "custom") dates.value = recentLocalDateRange(value);
}
function updateCustom(value: [Date, Date] | null) {
  customDates.value = value;
  if (!value) {
    updateRange(30);
    return;
  }
  dates.value = value.map(
    date =>
      `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, "0")}-${String(date.getDate()).padStart(2, "0")}`
  ) as [string, string];
}
function search() {
  appliedFilter = currentFilter();
  page.value = 1;
  void load();
}
function reset() {
  range.value = 30;
  dates.value = recentLocalDateRange(30);
  customDates.value = null;
  orderNo.value = "";
  productName.value = "";
  status.value = "";
  search();
}
function pageChanged(value: number) {
  page.value = value;
  void load();
}
function changeSize(value: number) {
  size.value = value;
}
onMounted(load);
</script>

<template>
  <section class="orders-page">
    <ListSearch @search="search" @reset="reset">
      <template #primary>
        <el-form-item :label="t('orders.dateRange')"
          ><el-select :model-value="range" @change="updateRange"
            ><el-option :label="t('orders.last7Days')" :value="7" /><el-option
              :label="t('orders.last30Days')"
              :value="30" /><el-option :label="t('orders.last90Days')" :value="90" /><el-option
              :label="t('orders.customRange')"
              value="custom" /></el-select
        ></el-form-item>
        <el-form-item v-if="range === 'custom'" :label="t('orders.customRange')"
          ><el-date-picker
            :model-value="customDates"
            type="daterange"
            format="YYYY-MM-DD"
            @update:model-value="updateCustom"
        /></el-form-item>
        <el-form-item :label="t('orders.orderNo')"
          ><el-input
            v-model="orderNo"
            data-test="orders-order-no"
            clearable
            :placeholder="t('orders.orderNo')"
            @keyup.enter="search"
        /></el-form-item>
        <el-form-item :label="t('orders.productName')"
          ><el-input
            v-model="productName"
            data-test="orders-product-name"
            clearable
            :placeholder="t('orders.productName')"
            @keyup.enter="search"
        /></el-form-item>
        <el-form-item :label="t('orders.orderStatus')"
          ><el-select v-model="status" clearable :placeholder="t('orders.allStatuses')"
            ><el-option
              v-for="value in statusOptions"
              :key="value"
              :label="t(`orders.statuses.${value}`)"
              :value="value" /></el-select
        ></el-form-item>
      </template>
    </ListSearch>
    <el-alert
      v-if="error"
      type="error"
      :closable="false"
      show-icon
      :title="t('orders.loadFailed')"
    />
    <DataTable
      table-id="kol-order-details"
      class="orders-table"
      :rows="error ? [] : tableRows"
      :columns="columns"
      :loading="loading"
      :total="total"
      :paged="total > 0 && !error"
      :page="page"
      :size="size"
      :group-header="isGroupHeader"
      :row-class-name="rowClass"
      :span-method="orderSpan"
      @update:page="pageChanged"
      @update:size="changeSize"
      @refresh="load"
    >
      <template #toolbar>
        <span v-if="!error" class="orders-total">{{ t("table.total", { total }) }}</span>
        <span v-else />
      </template>
      <template #group-header="{ row }">
        <div class="order-band" data-test="order-band">
          <span class="order-band__field">
            {{ t("orders.orderNo") }} <CopyText :value="row.order.orderNo" />
          </span>
          <span class="order-band__field">
            {{ t("orders.orderTime") }} {{ formatInstant(row.order.orderTime) }}
          </span>
          <span class="order-band__field" data-test="order-rates">
            {{ t("orders.commissionRate") }} {{ rate(row.order) }}
          </span>
        </div>
      </template>
      <template #cell-product="{ row }">
        <div class="order-product">
          <span>{{ row.item?.itemName || "—" }}</span>
          <span v-if="row.item?.skuName" class="order-product__sku">{{ row.item.skuName }}</span>
        </div>
      </template>
      <template #cell-quantity="{ row }">{{ row.item?.quantity ?? "—" }}</template>
      <template #cell-orderStatus="{ row }">
        <el-tag :type="statusType(row.order.orderStatus)">{{
          statusLabel(row.order.orderStatus)
        }}</el-tag>
      </template>
      <template #cell-payAmount="{ row }"><AmountText :value="row.order.payAmount" /></template>
      <template #cell-commission="{ row }">
        <AmountText v-if="row.item?.commissionAmount != null" :value="row.item.commissionAmount" />
        <span v-else>—</span>
        <el-tooltip
          v-if="row.order.afterSales && row.index === 0"
          :content="t('orders.afterSalesHint')"
        >
          <el-tag type="warning" class="after-sales-tag" data-test="order-after-sales">
            {{ t("orders.afterSales") }}
          </el-tag>
        </el-tooltip>
      </template>
      <template #empty>
        <div v-if="!error" class="empty-state">{{ t("orders.empty") }}</div>
        <span v-else />
      </template>
    </DataTable>
    <div v-if="!error" class="order-cards" v-loading="loading">
      <article v-for="(order, index) in orders" :key="index" class="order-card">
        <div class="order-band order-band--card">
          <span class="order-band__field"
            >{{ t("orders.orderNo") }} <CopyText :value="order.orderNo"
          /></span>
          <span class="order-band__field"
            >{{ t("orders.orderTime") }} {{ formatInstant(order.orderTime) }}</span
          >
          <span class="order-band__field">{{ t("orders.commissionRate") }} {{ rate(order) }}</span>
        </div>
        <div class="order-card__details">
          <div class="order-card__item">
            <span
              >{{ t("orders.orderStatus") }}
              <el-tag :type="statusType(order.orderStatus)">{{
                statusLabel(order.orderStatus)
              }}</el-tag></span
            >
            <span>{{ t("orders.orderAmount") }} <AmountText :value="order.payAmount" /></span>
          </div>
          <div v-for="(item, itemIndex) in order.items" :key="itemIndex" class="order-card__item">
            <div class="order-product">
              <span>{{ item.itemName }}</span>
              <span v-if="item.skuName" class="order-product__sku">{{ item.skuName }}</span>
            </div>
            <span>{{ t("orders.quantity") }} {{ item.quantity }}</span>
            <span>
              {{ t("orders.commissionAmount") }}
              <AmountText v-if="item.commissionAmount != null" :value="item.commissionAmount" />
              <template v-else>—</template>
            </span>
          </div>
          <span v-if="order.afterSales" class="after-sales-note">{{
            t("orders.afterSalesHint")
          }}</span>
        </div>
      </article>
      <div v-if="!loading && total === 0" class="empty-state">{{ t("orders.empty") }}</div>
    </div>
    <el-pagination
      v-if="total > 0 && !error"
      class="orders-pager"
      :current-page="page"
      :page-size="size"
      :total="total"
      layout="prev, pager, next"
      @current-change="pageChanged"
    />
  </section>
</template>

<style scoped>
.orders-page {
  display: flex;
  flex-direction: column;
  gap: var(--tcrm-space-4);
  height: 100%;
  min-height: 420px;
  min-width: 0;
}
:deep(.el-table .order-group-header > td.el-table__cell) {
  padding-block: 0;
  border-top: var(--tcrm-space-4) solid var(--tcrm-color-card);
  border-bottom: none;
  background: var(--tcrm-color-order-band) !important;
  background-clip: padding-box !important;
}
:deep(.el-table .order-group-header .cell) {
  padding-block: var(--tcrm-space-2);
}
:deep(.el-table .order-group-item > td.el-table__cell) {
  background: var(--tcrm-color-card);
}
.order-band,
.order-band__field {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
}
.order-band {
  gap: var(--tcrm-space-2) var(--tcrm-space-5);
  text-align: left;
}
.order-band__field {
  gap: var(--tcrm-space-1);
  min-width: 0;
  overflow-wrap: anywhere;
}
.order-product {
  display: grid;
  overflow-wrap: anywhere;
}
.order-product__sku,
.orders-total,
.empty-state {
  color: var(--tcrm-color-text-secondary);
}
.after-sales-tag {
  margin-inline-start: var(--tcrm-space-1);
}
.after-sales-note {
  color: var(--tcrm-color-warning);
}
.empty-state {
  padding: var(--tcrm-space-6);
  text-align: center;
}
.order-cards,
.orders-pager {
  display: none;
}
.order-card {
  border: 1px solid var(--tcrm-color-border);
  border-radius: var(--tcrm-radius-card);
  overflow: hidden;
  background: var(--tcrm-color-card);
}
.order-band--card,
.order-card__details {
  padding: var(--tcrm-space-3) var(--tcrm-space-4);
}
.order-band--card {
  background: var(--tcrm-color-order-band);
}
.order-card__details,
.order-card__item {
  display: grid;
  gap: var(--tcrm-space-2);
}
.order-card__item + .order-card__item {
  padding-top: var(--tcrm-space-2);
  border-top: 1px solid var(--tcrm-color-border);
}
@media (max-width: 767px) {
  .orders-page {
    height: auto;
    min-height: 0;
  }
  .orders-table {
    display: none;
  }
  .order-cards {
    display: grid;
    gap: var(--tcrm-space-3);
  }
  .orders-pager {
    display: flex;
    justify-content: center;
  }
}
</style>
