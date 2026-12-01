<script setup lang="ts">
import type { TableProps } from "element-plus";
import { computed, onMounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import {
  getCreatorOrders,
  type CreatorOrder,
  type CreatorOrderLine,
  type OrderCommissionStatus
} from "@/api/creator";
import type { OrderStatus } from "@/api/orders";
import AmountText from "@/components/AmountText.vue";
import CopyText from "@/components/CopyText.vue";
import DataTable, { type DataColumn } from "@/components/DataTable.vue";
import ListSearch from "@/components/ListSearch.vue";
import { sumDecimals } from "@/utils/money";
import { formatInstant } from "@/utils/format";
import { localDateRangeToUtc, recentLocalDateRange } from "@/utils/orders";

defineOptions({ name: "OrdersPage" });
const { t } = useI18n();
const periods = ["live", "week", "rolling", "day", "month", "custom", "all"] as const;
type Period = (typeof periods)[number];
const range = ref<Period>("rolling");
const day = ref("");
const month = ref("");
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
  },
  { key: "commissionStatus", label: t("orders.commissionStatus"), minWidth: 140 }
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
  if (
    column.property !== "orderStatus" &&
    column.property !== "payAmount" &&
    column.property !== "commission" &&
    column.property !== "commissionStatus"
  )
    return;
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
  const distinct = [...new Set(values)];
  return distinct.length === 1 ? distinct[0] : "—";
}

function commission(order: CreatorOrder) {
  return sumDecimals(order.items.map(item => item.commissionAmount));
}

const commissionStatusTone = {
  FROZEN: "warning",
  WITHDRAWABLE: "success",
  WITHDRAWN: "success",
  PARTIALLY_WITHDRAWN: "primary",
  REFUNDED: "info",
  UNPAID: "info"
} as const satisfies Record<OrderCommissionStatus, string>;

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
    ...(range.value === "all" ? {} : { orderFrom, orderTo }),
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

function dateValue(date: Date) {
  return recentLocalDateRange(7, date)[1];
}
function setDay(value: string) {
  if (value) dates.value = [value, value];
}
function setMonth(value: string) {
  if (!value) return;
  const [year, monthNumber] = value.split("-").map(Number);
  dates.value = [value + "-01", dateValue(new Date(year, monthNumber, 0))];
}
function updateRange(value: Period) {
  range.value = value;
  day.value = dateValue(new Date());
  month.value = day.value.slice(0, 7);
  if (value === "month") setMonth(month.value);
  else if (value === "day" || value === "live") setDay(day.value);
  else if (value === "week" || value === "rolling")
    dates.value = recentLocalDateRange(value === "week" ? 7 : 30);
  if (value === "custom") customDates.value = null;
}
function updateCustom(value: [Date, Date] | null) {
  customDates.value = value;
  if (value) dates.value = [dateValue(value[0]), dateValue(value[1])];
}
const canShift = computed(() => ["week", "rolling", "day", "month"].includes(range.value));
const canAdvance = computed(() => dates.value[1] < dateValue(new Date()));
function shiftPeriod(direction: number) {
  const [year, m, start] = dates.value[0].split("-").map(Number);
  if (range.value === "month") {
    month.value = dateValue(new Date(year, m - 1 + direction, 1)).slice(0, 7);
    setMonth(month.value);
  } else {
    const days = range.value === "week" ? 7 : range.value === "rolling" ? 30 : 1;
    const first = start + direction * days;
    dates.value = [
      dateValue(new Date(year, m - 1, first)),
      dateValue(new Date(year, m - 1, first + days - 1))
    ];
    day.value = dates.value[1];
  }
  search();
}
function search() {
  if (range.value === "custom" && !customDates.value) return;
  appliedFilter = currentFilter();
  page.value = 1;
  void load();
}
function reset() {
  range.value = "rolling";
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
        <div class="order-period">
          <span class="order-filter-label">{{ t("orders.dateRange") }}</span>
          <el-button-group>
            <el-button
              v-for="period in periods"
              :key="period"
              :type="range === period ? 'primary' : undefined"
              :plain="range === period"
              @click="updateRange(period)"
              >{{ t(`orders.periods.${period}`) }}</el-button
            >
            <el-button
              :disabled="!canShift"
              :aria-label="t('orders.periods.previous')"
              @click="shiftPeriod(-1)"
              >‹</el-button
            >
            <el-button
              :disabled="!canShift || !canAdvance"
              :aria-label="t('orders.periods.next')"
              @click="shiftPeriod(1)"
              >›</el-button
            >
          </el-button-group>
          <el-date-picker
            v-if="range === 'day'"
            v-model="day"
            value-format="YYYY-MM-DD"
            :clearable="false"
            @change="setDay"
          />
          <el-date-picker
            v-else-if="range === 'month'"
            v-model="month"
            type="month"
            value-format="YYYY-MM"
            :clearable="false"
            @change="setMonth"
          />
          <el-date-picker
            v-else-if="range === 'custom'"
            :model-value="customDates"
            type="daterange"
            :start-placeholder="t('orders.fromDate')"
            :end-placeholder="t('orders.toDate')"
            @update:model-value="updateCustom"
          />
          <span v-else-if="range !== 'all'" class="orders-total">{{ dates.join(" – ") }}</span>
          <el-button class="order-refresh" @click="search">{{
            t("orders.periods.refresh")
          }}</el-button>
        </div>
        <span class="order-filter-label">{{ t("orders.periods.conditions") }}</span>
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
          <el-image
            v-if="row.item?.imageUrl"
            :src="row.item.imageUrl"
            fit="cover"
            class="order-image"
            :preview-src-list="[row.item.imageUrl]"
            preview-teleported
            alt=""
          />
          <div class="order-product__text">
            <span>{{ row.item?.itemName || "—" }}</span>
            <span v-if="row.item?.skuName" class="order-product__sku">{{ row.item.skuName }}</span>
          </div>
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
        <AmountText v-if="commission(row.order) != null" :value="commission(row.order)!" />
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
      <template #cell-commissionStatus="{ row }">
        <el-tag
          v-if="row.order.commissionStatus"
          :type="commissionStatusTone[row.order.commissionStatus as OrderCommissionStatus]"
          data-test="order-commission-status"
        >
          {{ t(`orders.commissionStatuses.${row.order.commissionStatus}`) }}
        </el-tag>
        <span v-else>—</span>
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
            <span>
              {{ t("orders.commissionAmount") }}
              <AmountText v-if="commission(order) != null" :value="commission(order)!" />
              <template v-else>—</template>
            </span>
            <span>
              {{ t("orders.commissionStatus") }}
              <el-tag
                v-if="order.commissionStatus"
                :type="commissionStatusTone[order.commissionStatus]"
              >
                {{ t(`orders.commissionStatuses.${order.commissionStatus}`) }}
              </el-tag>
              <template v-else>—</template>
            </span>
          </div>
          <div v-for="(item, itemIndex) in order.items" :key="itemIndex" class="order-card__item">
            <div class="order-product">
              <el-image
                v-if="item?.imageUrl"
                :src="item.imageUrl"
                fit="cover"
                class="order-image"
                :preview-src-list="[item.imageUrl]"
                preview-teleported
                alt=""
              />
              <div class="order-product__text">
                <span>{{ item.itemName }}</span>
                <span v-if="item.skuName" class="order-product__sku">{{ item.skuName }}</span>
              </div>
            </div>
            <span>{{ t("orders.quantity") }} {{ item.quantity }}</span>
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
.order-period {
  display: flex;
  flex-basis: 100%;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--tcrm-space-2);
}
.order-period :deep(.el-button-group) {
  display: flex;
  flex-wrap: wrap;
}
.order-filter-label {
  min-width: 64px;
  align-self: center;
}
.order-refresh {
  margin-inline-start: auto;
}
.orders-page :deep(.list-search__form .el-form-item) {
  flex: 1 1 155px;
  flex-direction: row;
  align-items: center;
  min-width: 0;
  max-width: 285px;
}
.orders-page :deep(.list-search__form .el-form-item__label) {
  margin-bottom: 0;
  padding-inline-end: var(--tcrm-space-2);
  white-space: nowrap;
}
.orders-page :deep(.list-search__form .el-form-item__content) {
  flex: 1;
  width: auto;
}
@media (max-width: 767px) {
  .orders-page :deep(.list-search__form .el-form-item) {
    min-width: min(100%, 220px);
  }
}
.order-product {
  display: flex;
  align-items: center;
  gap: var(--tcrm-space-2);
}
.order-image {
  width: 48px;
  height: 48px;
  flex: none;
  border-radius: var(--tcrm-radius-control);
}
.order-product__text {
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
