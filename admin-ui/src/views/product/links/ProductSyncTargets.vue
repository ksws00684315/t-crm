<script setup lang="ts">
import { computed, ref, onMounted, onUnmounted, watch } from "vue";
import { useI18n } from "vue-i18n";
import {
  getChangeValues,
  listProductSyncTargets,
  type ProductSyncTarget,
  type SyncHistoryRow,
  type RevisionValues
} from "@/api/product/product-update-log";
import CopyText from "@/components/CopyText.vue";
import { formatInstant } from "@/utils/format";
import { notifyError } from "@/utils/notify";

const props = defineProps<{ entry: SyncHistoryRow }>();
const { t } = useI18n();
const changes = ref<Awaited<ReturnType<typeof getChangeValues>>>();
const changeFailed = ref(false);
const rows = ref<ProductSyncTarget[]>([]);
const status = ref("");
const search = ref("");
const scroller = ref<HTMLElement>();
const loading = ref(false);
const failed = ref(false);
const hasMore = ref(false);
let page = 0;
let sequence = 0;
let timer: ReturnType<typeof setTimeout> | undefined;

async function loadChanges() {
  changeFailed.value = false;
  try {
    changes.value = await getChangeValues(props.entry.productId, props.entry.revision);
  } catch (error) {
    changeFailed.value = true;
    notifyError(error);
  }
}

async function load() {
  const taskId = props.entry.taskId;
  if (!taskId || loading.value) return;
  const current = sequence;
  loading.value = true;
  failed.value = false;
  try {
    const result = await listProductSyncTargets(taskId, page + 1, 50, status.value, search.value);
    if (current !== sequence) return;
    rows.value.push(...result.items);
    page++;
    hasMore.value = result.items.length > 0 && rows.value.length < Number(result.total);
  } catch (error) {
    if (current === sequence) {
      failed.value = true;
      notifyError(error);
    }
  } finally {
    if (current === sequence) loading.value = false;
  }
}

function reset(delay: number) {
  clearTimeout(timer);
  sequence++;
  page = 0;
  rows.value = [];
  hasMore.value = false;
  loading.value = false;
  failed.value = false;
  scroller.value?.scrollTo(0, 0);
  if (delay) timer = setTimeout(load, delay);
  else void load();
}
watch(status, () => reset(0));
watch(search, () => reset(250));
onMounted(() => {
  void loadChanges();
  void load();
});
onUnmounted(() => {
  clearTimeout(timer);
  sequence++;
});
function scroll() {
  const el = scroller.value;
  if (
    el &&
    hasMore.value &&
    !failed.value &&
    el.scrollHeight - el.scrollTop - el.clientHeight < 100
  )
    void load();
}

type Cell = { text?: string; images?: string[] };
type Change = { label: string; before: Cell; after: Cell };
// Full keys keep every label statically checkable by key-refs.spec.ts; a field or status the
// backend adds later shows its raw value instead of a dangling locale key.
const SHORT_FIELD_KEYS: Record<string, string> = {
  name: "productLinks.shortFields.name",
  price: "productLinks.shortFields.price",
  images: "productLinks.shortFields.images",
  stock: "productLinks.shortFields.stock",
  skus: "productLinks.shortFields.skus",
  offSale: "productLinks.shortFields.offSale",
  onSale: "productLinks.shortFields.onSale",
  detail: "productLinks.shortFields.detail",
  status: "productLinks.shortFields.status",
  product: "productLinks.shortFields.product"
};
const SYNC_STATE_KEYS: Record<string, string> = {
  pending: "productLinks.syncStates.pending",
  processing: "productLinks.syncStates.processing",
  completed: "productLinks.syncStates.completed",
  partial_failed: "productLinks.syncStates.partial_failed",
  failed: "productLinks.syncStates.failed",
  conflict: "productLinks.syncStates.conflict",
  success: "productLinks.syncStates.success",
  skipped: "productLinks.syncStates.skipped"
};
const label = (key: string) => (SHORT_FIELD_KEYS[key] ? t(SHORT_FIELD_KEYS[key]) : key);
const syncState = (status: string) =>
  SYNC_STATE_KEYS[status] ? t(SYNC_STATE_KEYS[status]) : status;
function cell(key: string, value: unknown): Cell {
  if (value == null) return { text: "—" };
  if (key === "images") return { images: value as string[] };
  if (key === "image") return { images: [String(value)] };
  if (key === "detail") {
    const blocks = value as NonNullable<RevisionValues["detail"]>;
    return {
      text: blocks
        .map(b => b.text)
        .filter(Boolean)
        .join("\n"),
      images: blocks.flatMap(b => b.faceUrl || b.url || [])
    };
  }
  if (key === "price") return { text: "¥" + Number(value).toFixed(2) };
  if (key === "status") return { text: label(value === 1 ? "onSale" : "offSale") };
  return { text: String(value) };
}
const comparison = computed<Change[]>(() => {
  const fields = props.entry.changedFields?.split(",") ?? [];
  const missing = { text: t("productLinks.unrecorded") };
  const fallback = fields.map(key => ({ label: label(key), before: missing, after: missing }));
  if (!changes.value) return fallback;
  const { before, after } = changes.value;
  const result: Change[] = [];
  function add(key: string, a: unknown, b: unknown, prefix = "") {
    if (JSON.stringify(a) === JSON.stringify(b)) return;
    result.push({
      label: prefix + label(key === "image" ? "images" : key),
      before: cell(key, a),
      after: cell(key, b)
    });
  }
  for (const key of ["name", "images", "price", "stock", "status", "detail"] as const)
    add(key, before[key], after[key]);
  const oldSkus = new Map(before.skus?.map(s => [s.key, s]));
  const newSkus = new Map(after.skus?.map(s => [s.key, s]));
  for (const key of new Set([...oldSkus.keys(), ...newSkus.keys()])) {
    const a = oldSkus.get(key),
      b = newSkus.get(key);
    const name = (b ?? a)?.attributes?.map(attr => attr.attrValue).join(" / ") || key;
    for (const field of ["price", "stock", "image"] as const)
      add(field, a?.[field], b?.[field], "SKU [" + name + "] ");
  }
  return result.length ? result : fallback;
});
const filters = [
  ["", "common.all"],
  ["failed", "productLinks.onlyFailed"],
  ["success", "productLinks.onlySuccess"],
  ["skipped", "productLinks.onlySkipped"]
];
</script>
<template>
  <div class="sections">
    <section>
      <h3>
        {{ t("productLinks.changes")
        }}<small v-if="entry.updateTime"
          >{{ entry.source === "CRM" ? "CRM" : t("productLinks.weidianSource") }} ·
          {{ formatInstant(entry.updateTime) }}</small
        >
      </h3>
      <el-button v-if="changeFailed" @click="loadChanges">{{
        t("productLinks.refreshLog")
      }}</el-button>
      <div v-else v-loading="changes === undefined" class="scroll comparison">
        <table>
          <thead>
            <tr>
              <th>{{ t("productLinks.parameter") }}</th>
              <th>{{ t("productLinks.before") }}</th>
              <th>{{ t("productLinks.after") }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(change, index) in comparison" :key="index">
              <td>{{ change.label }}</td>
              <td v-for="(value, side) in [change.before, change.after]" :key="side">
                <span>{{ value.text }}</span>
                <el-image
                  v-for="(url, i) in value.images"
                  :key="i"
                  :src="url"
                  fit="contain"
                  :preview-src-list="value.images"
                  :initial-index="i"
                  preview-teleported
                  lazy
                />
                <span v-if="!value.text && !value.images?.length">—</span>
              </td>
            </tr>
            <tr v-if="!comparison.length">
              <td colspan="3">{{ t("productLinks.noChanges") }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>
    <section>
      <h3>
        {{ t("productLinks.historyResult")
        }}<small>{{ t("productLinks.linkedTotal", { n: entry.totalCount }) }}</small>
      </h3>
      <template v-if="entry.taskId">
        <div class="toolbar">
          <el-radio-group v-model="status"
            ><el-radio-button v-for="[code, key] in filters" :key="code" :value="code">{{
              t(key)
            }}</el-radio-button></el-radio-group
          >
          <el-input
            v-model="search"
            clearable
            maxlength="32"
            :placeholder="t('productLinks.childSearch')"
            :formatter="(value: string) => value.replace(/[^0-9]/g, '')"
            :parser="(value: string) => value.replace(/[^0-9]/g, '')"
          />
        </div>
        <div ref="scroller" class="scroll targets" @scroll.passive="scroll">
          <table>
            <thead>
              <tr>
                <th>{{ t("productLinks.historyChild") }}</th>
                <th>{{ t("productLinks.creatorName") }}</th>
                <th>{{ t("productLinks.syncTime") }}</th>
                <th>{{ t("productLinks.syncOutcome") }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in rows" :key="row.id">
                <td><CopyText :value="row.weidianItemId" /></td>
                <td>
                  {{ row.kolName || "—" }}
                  <div class="muted">{{ row.kolCode || row.kolId || "—" }}</div>
                </td>
                <td>{{ row.finishedAt ? formatInstant(row.finishedAt) : "—" }}</td>
                <td>
                  <el-tag
                    :type="
                      row.status === 'success'
                        ? 'success'
                        : row.status === 'failed'
                          ? 'danger'
                          : 'info'
                    "
                    >{{ syncState(row.status) }}</el-tag
                  >
                  <div
                    v-if="row.errorMessage || row.remark || row.status === 'failed'"
                    class="reason"
                  >
                    {{ row.errorMessage || row.remark || t("productLinks.noReason") }}
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
          <el-button
            v-if="failed || hasMore || loading"
            :loading="loading"
            link
            type="primary"
            @click="load"
            >{{ t(failed ? "productLinks.refreshLog" : "productLinks.moreTargets") }}</el-button
          >
          <el-empty v-else-if="!rows.length" :image-size="54" />
        </div>
      </template>
      <span v-else>{{ t("productLinks.noTask") }}</span>
    </section>
  </div>
</template>
<style scoped>
.sections {
  display: grid;
  gap: 18px;
  grid-template-columns: minmax(0, 1fr);
}
section {
  padding: 18px;
  border: 1px solid var(--el-border-color-light);
  border-radius: 12px;
}
h3,
.toolbar {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  margin: 0 0 16px;
}
h3 {
  font-size: var(--tcrm-font-size-section);
}
small,
.muted,
.reason {
  font-size: var(--tcrm-font-size-help);
  color: var(--el-text-color-secondary);
  font-weight: 400;
}
.toolbar {
  justify-content: space-between;
}
.toolbar .el-input {
  width: 210px;
}
.scroll {
  overflow: auto;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 8px;
  overscroll-behavior: contain;
}
.comparison {
  max-height: 32vh;
}
.targets {
  max-height: clamp(260px, 46vh, 620px);
}
table {
  border-collapse: separate;
  border-spacing: 0;
  width: 100%;
  table-layout: fixed;
  font-size: var(--tcrm-font-size-body);
}
.targets table {
  min-width: 655px;
}
th,
td {
  padding: 12px;
  text-align: left;
  overflow-wrap: anywhere;
  white-space: pre-line;
  line-height: 1.6;
}
th {
  position: sticky;
  top: 0;
  background: var(--el-fill-color-light);
  color: var(--el-text-color-secondary);
  z-index: 2;
}
td {
  border-top: 1px solid var(--el-border-color-lighter);
}
.comparison td:nth-child(2) {
  color: var(--el-text-color-secondary);
}
.comparison td:last-child {
  color: var(--el-color-success-dark-2);
}
.el-image {
  width: 64px;
  height: 64px;
  margin: 3px;
  vertical-align: middle;
  border-radius: 5px;
}
.scroll > .el-button {
  display: flex;
  margin: 12px auto;
}
@media (max-width: 640px) {
  section {
    padding: 10px;
  }
  .toolbar :deep(.el-radio-button__inner) {
    padding: 8px 5px;
  }
  th,
  td {
    padding: 8px;
  }
}
</style>
