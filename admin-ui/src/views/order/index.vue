<script setup lang="ts">
import { ElMessage } from "element-plus";
import { ArrowDown, ArrowUp, Picture } from "@element-plus/icons-vue";
import { computed, onMounted, reactive, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useRouter } from "vue-router";
import { listOrders, listSyncStates, type OrderQuery } from "@/api/order/order";
import type { OrderItemVO, OrderStatus, OrderSyncStateVO, OrderVO, PageResult } from "@/api/types";
import CopyText from "@/components/CopyText.vue";
import DataTable, { type DataColumn } from "@/components/DataTable.vue";
import ImportDialog from "@/components/ImportDialog.vue";
import ListSearch, { type SearchChip } from "@/components/ListSearch.vue";
import NameCode from "@/components/NameCode.vue";
import RowActions, { type RowAction } from "@/components/RowActions.vue";
import { useLocaleStore } from "@/stores/locale";
import { useUserStore } from "@/stores/user";
import { formatInstant, formatNameWithCode, formatAmountWithCurrency } from "@/utils/format";
import { notifyError } from "@/utils/notify";
import { importTemplateFileName, ORDER_IMPORT } from "@/utils/import-types";
import { orderAbilities } from "@/utils/permission";
import {
  MAX_ORDER_DATE_DAYS,
  orderDateRangeDays,
  orderDateRangeToQuery,
  orderRefundStatusText,
  orderSplitEntry
} from "@/utils/order";
import { readPageSize } from "@/utils/table-prefs";
import OrderDetailDrawer from "./OrderDetailDrawer.vue";
import OrderSplitDialog from "./OrderSplitDialog.vue";
import SyncStatesDialog from "./SyncStatesDialog.vue";

defineOptions({ name: "OrderQueryPage" });

const { t } = useI18n();
const router = useRouter();
const me = useUserStore();
const abilities = computed(() => orderAbilities(me.user));

type OrderFilterStatus = OrderStatus | "REFUNDING" | "REFUND_SUCCESS" | "ABNORMAL";

interface GroupedOrderRow {
  id: string;
  kind: "header" | "item" | "footer";
  totalQuantity?: number;
  order: OrderVO;
  item: OrderItemVO | null;
  itemIndex: number;
  itemCount: number;
}

const loading = ref(false);
const loadFailed = ref(false);
const rows = ref<OrderVO[]>([]);
const visibleItemLimit = 3;
const expandedOrders = ref(new Set<string>());
const total = ref(0);
const shops = ref<OrderSyncStateVO[]>([]);
const query = reactive<{
  page: number;
  size: number;
  orderNo: string;
  shopId?: string;
  kolKeyword: string;
  status?: OrderFilterStatus;
  orderTimeRange: [string, string] | null;
}>({
  page: 1,
  size: readPageSize("orders", 20),
  orderNo: "",
  kolKeyword: "",
  orderTimeRange: null
});

const calendarStart = ref<Date>();
function onCalendarChange([start, end]: [Date | null, Date | null]) {
  calendarStart.value = start && !end ? start : undefined;
}
function disableOrderDate(date: Date) {
  const start = calendarStart.value;
  if (!start) return false;
  const day = (value: Date) => Date.UTC(value.getFullYear(), value.getMonth(), value.getDate());
  return Math.abs(day(start) - day(date)) >= MAX_ORDER_DATE_DAYS * 86_400_000;
}

/** Shop cell per 09.04: "name (code)"; the code comes with task 37's backend and may be null. */
function shopText(order: OrderVO): string {
  if (!order.shopName && !order.shopCode) return "-";
  return order.shopCode
    ? formatNameWithCode(order.shopName ?? "-", order.shopCode)
    : (order.shopName ?? "-");
}

const zhWidth = computed(() => useLocaleStore().locale === "zh-CN");
const px = (zh: number, en: number): number => (zhWidth.value ? zh : en);

const columns = computed<DataColumn[]>(() => [
  { key: "product", align: "left", label: t("order.productInfo"), minWidth: px(360, 380) },
  { key: "kol", align: "center", label: t("order.kol"), minWidth: px(145, 160) },
  { key: "quantity", label: t("order.line.quantity"), width: px(72, 90) },
  { key: "orderStatus", label: t("order.orderStatus"), width: px(130, 180) },
  {
    key: "payAmount",
    align: "center",
    label: t("order.actualPaidAmount"),
    width: px(160, 212),
    amount: true
  },
  { key: "actions", label: t("common.actions"), width: px(176, 196) }
]);

const statusOptions = computed(() => [
  { value: "UNPAID", label: t("order.listStatus.UNPAID") },
  { value: "PAID", label: t("order.listStatus.PAID") },
  { value: "SHIPPED", label: t("order.listStatus.SHIPPED") },
  { value: "RECEIVED", label: t("order.listStatus.RECEIVED") },
  { value: "COMPLETED", label: t("order.listStatus.COMPLETED") },
  { value: "CLOSED", label: t("order.listStatus.CLOSED") },
  { value: "REFUNDING", label: t("order.listStatus.REFUNDING") },
  { value: "REFUND_SUCCESS", label: t("order.listStatus.REFUND_SUCCESS") },
  { value: "ABNORMAL", label: t("order.listStatus.ABNORMAL") }
]);

const tableRows = computed<GroupedOrderRow[]>(() =>
  rows.value.flatMap(order => {
    const items = order.items ?? [];
    const visibleItems = expandedOrders.value.has(order.id)
      ? items
      : items.slice(0, visibleItemLimit);
    const itemCount = Math.max(visibleItems.length, 1);
    return [
      {
        id: `header:${order.id}`,
        kind: "header" as const,
        order,
        item: null,
        itemIndex: -1,
        itemCount
      },
      ...(visibleItems.length
        ? visibleItems.map((item, itemIndex) => ({
            id: `item:${order.id}:${item.id}`,
            kind: "item" as const,
            order,
            item,
            itemIndex,
            itemCount
          }))
        : [
            {
              id: `item:${order.id}:empty`,
              kind: "item" as const,
              order,
              item: null,
              itemIndex: 0,
              itemCount
            }
          ]),
      ...(items.length > visibleItemLimit
        ? [
            {
              id: `footer:${order.id}`,
              kind: "footer" as const,
              order,
              item: null,
              itemIndex: -1,
              itemCount,
              totalQuantity: items.reduce((sum, item) => sum + (item.quantity ?? 0), 0)
            }
          ]
        : [])
    ];
  })
);

function toggleProducts(orderId: string) {
  if (expandedOrders.value.has(orderId)) {
    expandedOrders.value.delete(orderId);
  } else {
    expandedOrders.value.add(orderId);
  }
}

function orderSpanMethod({
  row,
  column,
  columnIndex,
  visibleColumnCount
}: {
  row: object;
  column: { columnKey?: string; property?: string };
  columnIndex: number;
  visibleColumnCount: number;
}): number[] | undefined {
  const grouped = row as GroupedOrderRow;
  if (grouped.kind !== "item") return columnIndex === 0 ? [1, visibleColumnCount] : [0, 0];
  const key = column.columnKey ?? column.property;
  if (!["orderStatus", "payAmount", "actions"].includes(key ?? "")) return undefined;
  return grouped.itemIndex === 0 ? [grouped.itemCount, 1] : [0, 0];
}

function tableRowClass({ row }: { row: object }): string {
  return `order-group-${(row as GroupedOrderRow).kind}`;
}

function orderFilterStatusText(status: OrderFilterStatus): string {
  const option = statusOptions.value.find(item => item.value === status);
  return option?.label ?? status;
}

function orderListStatus(order: OrderVO): string {
  if (
    order.orderStatus === "UNKNOWN" ||
    order.attributionStatus === "UNMATCHED" ||
    order.attributionStatus === "CONFLICT"
  ) {
    return t("order.listStatus.ABNORMAL");
  }
  return t(`order.listStatus.${order.orderStatus}`);
}

function orderStatusTone(order: OrderVO): string {
  if (
    order.orderStatus === "UNKNOWN" ||
    order.attributionStatus === "UNMATCHED" ||
    order.attributionStatus === "CONFLICT"
  ) {
    return "danger";
  }
  if (["RECEIVED", "COMPLETED"].includes(order.orderStatus)) return "success";
  if (["PAID", "SHIPPED"].includes(order.orderStatus)) return "primary";
  return "muted";
}

const applied = ref(snapshot());

function snapshot() {
  return {
    orderNo: query.orderNo.trim(),
    shopId: query.shopId,
    kolKeyword: query.kolKeyword.trim(),
    status: query.status,
    orderTimeRange: query.orderTimeRange
  };
}

/**
 * Task 70 (B01-B04): the six standard statuses stay on `orderStatus`; the refunding and
 * refund-success options map onto `refundState` (REFUND_SUCCESS becomes REFUNDED and covers
 * partial and whole refunds) and the abnormal option maps onto `abnormal=true`.
 */
function appliedQuery(): OrderQuery {
  const status = applied.value.status;
  const params: OrderQuery = {
    orderNo: applied.value.orderNo || undefined,
    shopId: applied.value.shopId || undefined,
    kolKeyword: applied.value.kolKeyword || undefined,
    ...orderDateRangeToQuery(applied.value.orderTimeRange)
  };
  if (status === "REFUNDING" || status === "REFUND_SUCCESS") {
    params.refundState = status === "REFUNDING" ? "REFUNDING" : "REFUNDED";
  } else if (status === "ABNORMAL") {
    params.abnormal = true;
  } else if (status) {
    params.orderStatus = status;
  }
  return params;
}

const chips = computed<SearchChip[]>(() => {
  const list: SearchChip[] = [];
  if (applied.value.orderNo) {
    list.push({ key: "orderNo", label: t("order.orderId"), text: applied.value.orderNo });
  }
  if (applied.value.shopId) {
    const shop = shops.value.find(item => item.shopId === applied.value.shopId);
    list.push({
      key: "shop",
      label: t("order.shop"),
      text: shop?.shopName ?? "—"
    });
  }
  if (applied.value.kolKeyword) {
    list.push({
      key: "kolKeyword",
      label: t("order.kolKeyword"),
      text: applied.value.kolKeyword
    });
  }
  if (applied.value.status) {
    list.push({
      key: "status",
      label: t("order.orderStatus"),
      text: orderFilterStatusText(applied.value.status)
    });
  }
  if (applied.value.orderTimeRange) {
    const [from, to] = applied.value.orderTimeRange;
    list.push({
      key: "orderTimeRange",
      label: t("order.orderTime"),
      text: `${from} ~ ${to}`
    });
  }
  return list;
});

const syncVisible = ref(false);
const orderImportVisible = ref(false);
const detailVisible = ref(false);
const detailOrderId = ref<string | null>(null);
const splitVisible = ref(false);
const splitOrderId = ref<string | null>(null);

/** Band tag of a family member: "split" for the parent, "split child #seq" for a child; null otherwise. */
function splitTagText(order: OrderVO): string | null {
  if (order.attributionStatus === "SPLIT") return t("order.split.splitTag");
  if (order.splitSeq != null) return t("order.split.childTag", { seq: order.splitSeq });
  return null;
}

function openSplit(order: OrderVO) {
  splitOrderId.value = order.id;
  splitVisible.value = true;
}

async function load() {
  loading.value = true;
  loadFailed.value = false;
  try {
    const page: PageResult<OrderVO> = await listOrders({
      page: query.page,
      size: query.size,
      ...appliedQuery()
    });
    expandedOrders.value.clear();
    rows.value = page.items;
    total.value = Number(page.total);
  } catch (error) {
    rows.value = [];
    total.value = 0;
    loadFailed.value = true;
    notifyError(error);
  } finally {
    loading.value = false;
  }
}

async function loadShops() {
  try {
    shops.value = await listSyncStates();
  } catch (error) {
    notifyError(error);
  }
}

function search() {
  if (query.orderTimeRange) {
    const days = orderDateRangeDays(...query.orderTimeRange);
    if (!Number.isFinite(days) || days < 1 || days > MAX_ORDER_DATE_DAYS) {
      ElMessage.warning(t("order.orderDateRangeLimit", { days: MAX_ORDER_DATE_DAYS }));
      return;
    }
  }
  query.page = 1;
  applied.value = snapshot();
  void load();
}

function reset() {
  query.orderNo = "";
  query.shopId = undefined;
  query.kolKeyword = "";
  query.status = undefined;
  query.orderTimeRange = null;
  search();
}

function removeChip(key: string): void {
  if (key === "orderNo") query.orderNo = "";
  if (key === "shop") query.shopId = undefined;
  if (key === "kolKeyword") query.kolKeyword = "";
  if (key === "status") query.status = undefined;
  if (key === "orderTimeRange") query.orderTimeRange = null;
  search();
}

function onPage(page: number): void {
  query.page = page;
  void load();
}

function onSize(size: number): void {
  query.size = size;
}

function openDetail(order: OrderVO) {
  detailOrderId.value = order.id;
  detailVisible.value = true;
}

/** Unattributed orders have no chain: the whole path starts at the creator's item (09.04). */
function chainClickable(order: OrderVO): boolean {
  return order.kolId != null;
}

function openChain(order: OrderVO) {
  if (!chainClickable(order)) return;
  // R-17: open inside the tab system like every other cross-page jump — window.open left the
  // chain page outside the tabs, so the user could not tab back to the order list.
  void router.push({ path: `/order/orders/${order.id}/chain` });
}

function rowActions(order: OrderVO): RowAction[] {
  const actions: RowAction[] = [
    {
      key: "view",
      label: t("order.actionView"),
      testId: "action-view",
      onClick: () => openDetail(order)
    },
    {
      key: "chain",
      label: t("order.actionChain"),
      testId: "action-chain",
      disabled: !chainClickable(order),
      tooltip: chainClickable(order) ? undefined : t("order.chainNoKol"),
      onClick: () => openChain(order)
    }
  ];
  // Task 186: paid abnormal orders split for the first time, split families re-assign.
  const splitMode = orderSplitEntry(order);
  if (abilities.value.canManage && splitMode) {
    actions.push({
      key: "split",
      label: splitMode === "split" ? t("order.split.action") : t("order.split.adjustAction"),
      testId: "action-split",
      onClick: () => openSplit(order)
    });
  }
  return actions;
}

const fromAlert = computed(
  () =>
    router.currentRoute?.value?.name === "OrderQuery" &&
    router.currentRoute.value.query.abnormal === "true"
);
watch(
  fromAlert,
  active => {
    if (active) {
      query.orderNo = "";
      query.shopId = undefined;
      query.kolKeyword = "";
      query.orderTimeRange = null;
      query.status = "ABNORMAL";
      search();
    }
  },
  { immediate: true }
);
onMounted(() => {
  if (!fromAlert.value) void load();
  void loadShops();
});
</script>

<template>
  <div class="list-page order-list-page">
    <ListSearch :chips="chips" @search="search" @reset="reset" @remove="removeChip">
      <template #primary>
        <el-form-item :label="t('order.orderId')">
          <el-input
            v-model="query.orderNo"
            clearable
            maxlength="32"
            :placeholder="t('order.orderId')"
            data-test="filter-order-no"
          />
        </el-form-item>
        <el-form-item :label="t('order.shop')">
          <el-select
            v-model="query.shopId"
            clearable
            :placeholder="t('common.all')"
            class="filter-w-md"
            data-test="filter-shop"
          >
            <el-option v-for="s in shops" :key="s.shopId" :label="s.shopName" :value="s.shopId" />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('order.kolKeyword')">
          <el-input
            v-model="query.kolKeyword"
            clearable
            maxlength="128"
            :placeholder="t('order.kolKeyword')"
            data-test="filter-kol-keyword"
          />
        </el-form-item>
        <el-form-item :label="t('order.orderStatus')">
          <el-select
            v-model="query.status"
            clearable
            :placeholder="t('common.all')"
            class="filter-w-sm"
            data-test="filter-order-status"
          >
            <el-option
              v-for="status in statusOptions"
              :key="status.value"
              :label="status.label"
              :value="status.value"
            />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('order.orderTime')">
          <el-date-picker
            v-model="query.orderTimeRange"
            type="daterange"
            single-panel
            format="YYYY-MM-DD"
            value-format="YYYY-MM-DD"
            placement="bottom-start"
            :start-placeholder="t('order.orderDateStart')"
            :end-placeholder="t('order.orderDateEnd')"
            :disabled-date="disableOrderDate"
            @calendar-change="onCalendarChange"
            @visible-change="calendarStart = undefined"
            class="filter-w-lg"
            data-test="filter-order-time"
          />
        </el-form-item>
      </template>
      <template v-if="abilities.canManage" #actions>
        <el-button data-test="sync-states" @click="syncVisible = true">
          {{ t("order.syncStatus") }}
        </el-button>
        <el-button data-test="import-orders" @click="orderImportVisible = true">
          {{ t("order.importOrders") }}
        </el-button>
      </template>
    </ListSearch>

    <DataTable
      class="order-list-table"
      table-id="orders"
      fill-available-height
      :rows="tableRows"
      :columns="columns"
      :loading="loading"
      :failed="loadFailed"
      :total="total"
      :page="query.page"
      :size="query.size"
      :filter-count="chips.length"
      row-key="id"
      :fixed-columns="false"
      :span-method="orderSpanMethod"
      :row-class-name="tableRowClass"
      @update:page="onPage"
      @update:size="onSize"
      @refresh="load"
      @retry="load"
      @clear-filters="reset"
    >
      <template #cell-product="{ row }">
        <div v-if="(row as GroupedOrderRow).kind === 'header'" class="order-group-band">
          <span class="order-group-band__field">
            <span>{{ t("order.orderId") }}</span>
            <CopyText :value="(row as GroupedOrderRow).order.weidianOrderId" />
            <el-tag
              v-if="splitTagText((row as GroupedOrderRow).order)"
              class="order-split-tag"
              size="small"
              type="warning"
              effect="light"
              data-test="order-split-tag"
            >
              {{ splitTagText((row as GroupedOrderRow).order) }}
            </el-tag>
          </span>
          <span class="order-group-band__field">
            <span>{{ t("order.detail.orderTime") }}</span>
            {{ formatInstant((row as GroupedOrderRow).order.orderTime) }}
          </span>
          <span class="order-group-band__field">
            <span>{{ t("order.shop") }}</span>
            {{ shopText((row as GroupedOrderRow).order) }}
          </span>
        </div>
        <!-- The button describes itself. Keep the table's focus tooltip off the product rows. -->
        <div
          v-else-if="(row as GroupedOrderRow).kind === 'footer'"
          class="order-products-footer"
          @focusin.stop
        >
          <el-button
            text
            type="primary"
            :aria-expanded="expandedOrders.has((row as GroupedOrderRow).order.id)"
            :aria-label="
              t(
                expandedOrders.has((row as GroupedOrderRow).order.id)
                  ? 'order.collapseProducts'
                  : 'order.expandProducts',
                { count: (row as GroupedOrderRow).totalQuantity }
              )
            "
            data-test="order-products-toggle"
            @click="toggleProducts((row as GroupedOrderRow).order.id)"
          >
            {{ t("order.totalProducts", { count: (row as GroupedOrderRow).totalQuantity }) }}
            <el-icon class="el-icon--right" aria-hidden="true">
              <ArrowUp v-if="expandedOrders.has((row as GroupedOrderRow).order.id)" />
              <ArrowDown v-else />
            </el-icon>
          </el-button>
        </div>
        <div v-else class="order-product-row">
          <el-image
            v-if="(row as GroupedOrderRow).item?.imageUrl"
            class="order-item-image"
            :src="(row as GroupedOrderRow).item?.imageUrl ?? ''"
            :preview-src-list="[(row as GroupedOrderRow).item?.imageUrl ?? '']"
            fit="cover"
            preview-teleported
            alt=""
            data-test="order-item-image"
          />
          <div
            v-else
            class="order-image-placeholder"
            :aria-label="t('order.itemImageMissing')"
            data-test="order-item-image-missing"
          >
            <el-icon class="order-image-placeholder__icon" aria-hidden="true"><Picture /></el-icon>
            <span>{{ t("order.itemImageMissing") }}</span>
          </div>
          <div class="order-product-row__text">
            <span class="order-product-row__name">{{
              (row as GroupedOrderRow).item?.itemName ?? "-"
            }}</span>
            <div class="order-product-row__meta">
              <span
                >{{ t("order.line.itemId") }}:
                {{ (row as GroupedOrderRow).item?.weidianItemId ?? "-" }}</span
              >
              <span v-if="(row as GroupedOrderRow).item?.skuName"
                >{{ t("order.line.sku") }}: {{ (row as GroupedOrderRow).item?.skuName }}</span
              >
            </div>
          </div>
        </div>
      </template>
      <template #cell-kol="{ row }">
        <template v-if="(row as GroupedOrderRow).kind === 'item'">
          <NameCode
            v-if="(row as GroupedOrderRow).item?.kolCode"
            :name="(row as GroupedOrderRow).item?.kolName"
            :code="(row as GroupedOrderRow).item?.kolCode"
          />
          <span v-else data-test="order-item-kol-empty">-</span>
        </template>
      </template>
      <template #cell-quantity="{ row }">
        {{
          (row as GroupedOrderRow).kind === "header"
            ? ""
            : ((row as GroupedOrderRow).item?.quantity ?? "-")
        }}
      </template>
      <template #cell-orderStatus="{ row }">
        <div v-if="(row as GroupedOrderRow).kind === 'item'" class="order-statuses">
          <span
            class="order-status"
            :class="`order-status--${orderStatusTone((row as GroupedOrderRow).order)}`"
          >
            {{ orderListStatus((row as GroupedOrderRow).order) }}
          </span>
          <span
            v-if="
              (row as GroupedOrderRow).order.refundStatus &&
              (row as GroupedOrderRow).order.refundStatus !== 'NONE'
            "
            class="order-refund-status"
            data-test="refund-status"
          >
            {{ orderRefundStatusText((row as GroupedOrderRow).order.refundStatus) }}
          </span>
        </div>
      </template>
      <template #cell-payAmount="{ row }">
        <div v-if="(row as GroupedOrderRow).kind === 'item'" class="order-money">
          <span>{{ formatAmountWithCurrency((row as GroupedOrderRow).order.payAmount) }}</span>
          <span class="order-money__freight" data-test="order-freight">{{
            t("order.includedFreight", {
              amount: formatAmountWithCurrency((row as GroupedOrderRow).order.freight)
            })
          }}</span>
        </div>
      </template>
      <template #actions="{ row }">
        <RowActions
          v-if="(row as GroupedOrderRow).kind === 'item'"
          :actions="rowActions((row as GroupedOrderRow).order)"
        />
      </template>
    </DataTable>

    <SyncStatesDialog v-model="syncVisible" @synced="load" />

    <ImportDialog
      v-model="orderImportVisible"
      :title="t(ORDER_IMPORT.titleKey)"
      :limit-hint="t(ORDER_IMPORT.limitHintKey)"
      :template-file-name="importTemplateFileName(ORDER_IMPORT, key => t(key))"
      :task-type="ORDER_IMPORT.taskType"
      :accept-csv="ORDER_IMPORT.acceptCsv"
      :require-data-cutoff="ORDER_IMPORT.requireDataCutoff"
      :download-template="ORDER_IMPORT.downloadTemplate"
      :upload="ORDER_IMPORT.upload"
      @finished="search"
    />

    <OrderDetailDrawer v-model="detailVisible" :order-id="detailOrderId" />

    <OrderSplitDialog v-model="splitVisible" :order-id="splitOrderId" @saved="load" />
  </div>
</template>

<style scoped>
.order-money {
  display: flex;
  flex-direction: column;
  align-items: center;
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}
.order-money__freight {
  color: var(--tcrm-color-text-secondary);
  font-size: var(--tcrm-font-size-help);
  line-height: var(--tcrm-line-height-help);
}
:deep(.el-table .order-group-header > td) {
  /* The approved order groups replace shared stripe/hover fills on this page only. */
  background: var(--tcrm-color-order-band) !important;
  border-top: var(--tcrm-space-4) solid var(--tcrm-color-card);
  border-bottom: none;
  background-clip: padding-box;
}

:deep(.order-list-table .el-table .order-group-header > td.el-table__cell) {
  /* Metadata bands use inner cell spacing rather than stacking shared density padding. */
  padding-block: 0;
}

:deep(.el-table .order-group-header .cell) {
  padding-block: var(--tcrm-space-2);
}

:deep(.order-list-table .el-table th.el-table__cell) {
  font-weight: 500 !important;
  color: var(--tcrm-color-table-text);
}

:deep(.el-table .order-group-item > td.el-table__cell) {
  /* Keep merged order cells on the same white surface as every product row. */
  background: var(--tcrm-color-card) !important;
  padding-block: var(--tcrm-space-4);
}

:deep(.data-table.density-small .order-group-item > td.el-table__cell) {
  padding-block: var(--tcrm-space-2);
}

:deep(.data-table.density-large .order-group-item > td.el-table__cell) {
  padding-block: var(--tcrm-space-5);
}

.order-group-band {
  display: flex;
  flex-wrap: wrap;
  gap: var(--tcrm-space-5);
  align-items: center;
  min-width: 0;
}

.order-group-band__field {
  display: inline-flex;
  flex-wrap: wrap;
  gap: var(--tcrm-space-2);
  align-items: center;
  min-width: 0;
}

.order-group-band__field > span:first-child {
  color: var(--tcrm-color-text-secondary);
}

.order-split-tag {
  flex-shrink: 0;
}

:deep(.order-list-table .el-table .order-group-footer > td.el-table__cell) {
  background: var(--tcrm-color-card) !important;
  padding-block: var(--tcrm-space-1);
}

.order-products-footer {
  display: flex;
  align-items: center;
  gap: var(--tcrm-space-3);
}

.order-products-footer::before,
.order-products-footer::after {
  content: "";
  flex: 1;
  height: 1px;
  background: var(--tcrm-color-border);
}

.order-group-band__field,
.order-product-row__name {
  font-weight: 400;
}

.order-product-row {
  display: flex;
  gap: var(--tcrm-space-4);
  align-items: center;
  min-width: 0;
}

.order-item-image {
  flex: 0 0 80px;
  width: 80px;
  height: 64px;
  border-radius: var(--tcrm-radius-tag);
}

.order-image-placeholder {
  display: flex;
  flex: 0 0 80px;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  width: 80px;
  height: 80px;
  overflow: hidden;
  border-radius: var(--tcrm-radius-tag);
  background: var(--el-fill-color-light);
  color: var(--el-text-color-secondary);
  font-size: var(--tcrm-font-size-help);
  line-height: var(--tcrm-line-height-help);
  text-align: center;
}

.order-image-placeholder__icon {
  width: var(--tcrm-space-5);
  height: var(--tcrm-space-5);
}

.order-image-placeholder__icon svg {
  width: 100%;
  height: 100%;
}

.order-product-row__text {
  display: flex;
  flex-direction: column;
  gap: var(--tcrm-space-2);
  min-width: 0;
  overflow-wrap: anywhere;
}

.order-product-row__meta {
  display: flex;
  flex-wrap: wrap;
  gap: var(--tcrm-space-1) var(--tcrm-space-4);
  color: var(--tcrm-color-text-secondary);
}

.order-statuses {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: var(--tcrm-space-2);
  font-weight: 400;
}

.order-status--primary {
  color: var(--tcrm-color-primary-text);
}

.order-status--success {
  color: var(--tcrm-color-success);
}

.order-status--muted {
  color: var(--tcrm-color-text-secondary);
}

.order-refund-status {
  color: var(--tcrm-color-warning);
}

.order-status--danger {
  color: var(--tcrm-color-danger);
}

:deep(.order-list-table .order-group-item > td[rowspan]:not([rowspan="1"])) {
  /* The first visible product carries shared order data at every screen width. */
  vertical-align: top;
}
</style>
