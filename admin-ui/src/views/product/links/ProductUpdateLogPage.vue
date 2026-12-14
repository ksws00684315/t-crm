<script setup lang="ts">
import { ElMessage } from "element-plus";
import { computed, onMounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import {
  listProductUpdates,
  listProductSyncTasks,
  manuallySyncProduct,
  type ProductUpdateEntry,
  type ProductSyncTask
} from "@/api/product/product-update-log";
import { getSourceProduct, refreshSourceProduct } from "@/api/product/source-product";
import type { PageResult } from "@/api/types";

import ProductSyncTargets from "./ProductSyncTargets.vue";
import { useUserStore } from "@/stores/user";
import { formatInstant } from "@/utils/format";
import { notifyError } from "@/utils/notify";
import { productAbilities } from "@/utils/permission";

defineOptions({ name: "ProductUpdateLogPage" });

const props = defineProps<{ productId: string }>();
const { t } = useI18n();
const user = useUserStore();
const canEdit = computed(() => productAbilities(user.user).canEditProduct);
const product = ref<Awaited<ReturnType<typeof getSourceProduct>>>();
const action = ref<"pull" | "sync" | null>(null);
const detailTaskId = ref<string>();
const showDetails = ref(false);
const resultVersion = ref(0);
const size = 10;

interface HistoryEntry {
  revision: string;
  update?: ProductUpdateEntry;
  tasks: ProductSyncTask[];
}

const history = ref<HistoryEntry[]>([]);
const page = ref(1);
const loading = ref(false);
const failed = ref(false);
const visible = computed(() => history.value.slice((page.value - 1) * size, page.value * size));
let sequence = 0;

// Tasks and updates paginate independently. Multiple manual syncs may share a revision.
async function readPages<T>(
  request: (id: string, page: number, size: number) => Promise<PageResult<T>>,
  token: number
) {
  const items: T[] = [];
  for (let current = 1; token === sequence; current++) {
    const result = await request(props.productId, current, 100);
    items.push(...result.items);
    if (!result.items.length || items.length >= Number(result.total)) break;
  }
  return items;
}

async function reload(reset = false) {
  const token = ++sequence;
  loading.value = true;
  failed.value = false;
  try {
    const [updates, tasks] = await Promise.all([
      readPages(listProductUpdates, token),
      readPages(listProductSyncTasks, token)
    ]);
    if (token !== sequence) return;
    const groups = new Map<string, HistoryEntry>();
    for (const update of updates) {
      const revision = String(update.revision);
      groups.set(revision, { revision, update, tasks: [] });
    }
    const seen = new Set<string>();
    for (const task of tasks) {
      if (seen.has(task.id)) continue;
      seen.add(task.id);
      const revision = String(task.basedOnRevision);
      const entry: HistoryEntry = groups.get(revision) ?? { revision, tasks: [] };
      entry.tasks.push(task);
      groups.set(revision, entry);
    }
    history.value = [...groups.values()].sort((a, b) =>
      b.revision.localeCompare(a.revision, "en", { numeric: true })
    );
    page.value = reset ? 1 : Math.min(page.value, Math.ceil(history.value.length / size) || 1);
    resultVersion.value++;
  } catch (error) {
    if (token !== sequence) return;
    failed.value = true;
    notifyError(error);
  } finally {
    if (token === sequence) loading.value = false;
  }
}

async function run(kind: "pull" | "sync") {
  if (!canEdit.value || action.value) return;
  action.value = kind;
  try {
    if (kind === "pull") product.value = await refreshSourceProduct(props.productId);
    else await manuallySyncProduct(props.productId);
    ElMessage.success(
      t(kind === "pull" ? "productLinks.pullCompleted" : "productLinks.syncQueued")
    );
    await reload(true);
  } catch (error) {
    notifyError(error);
  } finally {
    action.value = null;
  }
}

onMounted(() => {
  void getSourceProduct(props.productId)
    .then(value => {
      product.value = value;
    })
    .catch(notifyError);
  void reload();
});

function translate(map: string, value: string) {
  if (!value) return "—";
  const key = `productLinks.${map}.${value}`;
  const label = t(key);
  return label === key ? value : label;
}

function taskStatusType(status: string) {
  switch (status) {
    case "completed":
      return "success";
    case "partial_failed":
    case "conflict":
      return "warning";
    case "failed":
      return "danger";
    default:
      return "info";
  }
}

function openDetails(task: ProductSyncTask) {
  detailTaskId.value = task.id;
  showDetails.value = true;
}
</script>

<template>
  <div class="product-update-log">
    <header>
      <div>
        <h1>{{ t("productLinks.updateLog") }}</h1>
        <span v-if="product">{{ product.name }} · {{ product.weidianItemId }}</span>
      </div>
      <el-space wrap>
        <el-button @click="reload()">{{ t("productLinks.refreshLog") }}</el-button>
        <template v-if="canEdit">
          <el-button :loading="action === 'pull'" :disabled="action != null" @click="run('pull')">
            {{ t("productLinks.manualPull") }}
          </el-button>
          <el-button
            type="primary"
            :loading="action === 'sync'"
            :disabled="action != null"
            @click="run('sync')"
          >
            {{ t("productLinks.manualSync") }}
          </el-button>
        </template>
      </el-space>
    </header>

    <el-card shadow="never" v-loading="loading">
      <div class="head pair">
        <h2>{{ t("productLinks.motherUpdates") }}</h2>
        <h2>{{ t("productLinks.syncHistory") }}</h2>
      </div>
      <el-result v-if="failed" icon="error" :title="t('productLinks.historyFailed')">
        <template #extra
          ><el-button @click="reload()">{{ t("productLinks.refreshLog") }}</el-button></template
        >
      </el-result>
      <el-empty v-else-if="!loading && !history.length" />
      <template v-else>
        <article v-for="entry in visible" :key="entry.revision" class="pair">
          <section>
            <template v-if="entry.update">
              <div class="meta">
                <strong>{{ formatInstant(entry.update.updateTime) }}</strong>
                <span>{{ translate("syncOrigins", entry.update.origin) }}</span>
              </div>
              <div class="tags">
                <el-tag v-for="field in entry.update.changedFields" :key="field" effect="plain">{{
                  translate("updateFields", field)
                }}</el-tag>
              </div>
            </template>
            <span v-else>{{ t("productLinks.missingUpdate", { revision: entry.revision }) }}</span>
          </section>
          <section>
            <span v-if="!entry.tasks.length">{{ t("productLinks.noTask") }}</span>
            <div v-for="task in entry.tasks" :key="task.id" class="task">
              <div class="meta">
                <el-tag :type="taskStatusType(task.status)">{{
                  translate("syncStates", task.status)
                }}</el-tag>
                <span
                  >{{ translate("syncOrigins", task.triggerType) }} ·
                  {{ formatInstant(task.createTime) }}</span
                >
                <el-button link type="primary" @click="openDetails(task)">{{
                  t("productLinks.viewSyncTargets")
                }}</el-button>
              </div>
              <div class="tags">
                <el-tag>{{ t("copyJob.total", { n: task.totalCount }) }}</el-tag>
                <el-tag type="success">{{ t("copyJob.success", { n: task.successCount }) }}</el-tag>
                <el-tag :type="task.failCount ? 'danger' : 'info'">{{
                  t("copyJob.fail", { n: task.failCount })
                }}</el-tag>
                <el-tag type="info">{{
                  t("productLinks.syncSkippedCount", { n: task.skipCount })
                }}</el-tag>
              </div>
              <p v-if="task.errorMessage" class="error">{{ task.errorMessage }}</p>
              <el-button v-else-if="task.failCount" link type="danger" @click="openDetails(task)">{{
                t("productLinks.failureDetails")
              }}</el-button>
            </div>
          </section>
        </article>
        <el-pagination
          v-if="history.length > size"
          v-model:current-page="page"
          :page-size="size"
          :total="history.length"
          layout="prev, pager, next"
        />
      </template>
    </el-card>
    <el-dialog
      v-model="showDetails"
      :title="t('productLinks.syncTargetResults')"
      width="min(720px, 94vw)"
      destroy-on-close
    >
      <ProductSyncTargets
        v-if="detailTaskId"
        :key="`${detailTaskId}-${resultVersion}`"
        :task-id="detailTaskId"
      />
    </el-dialog>
  </div>
</template>

<style scoped>
.product-update-log {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  container-type: inline-size;
  gap: 16px;
  min-width: 0;
}
header {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
}
h1,
h2 {
  margin: 0;
}
.pair {
  display: grid;
  grid-template-columns: minmax(240px, 2fr) minmax(0, 3fr);
  gap: 24px;
  padding: 20px 12px;
  border-bottom: 1px solid var(--el-border-color-lighter);
}
.head {
  background: var(--el-fill-color-light);
  padding-block: 12px;
}
h2 {
  font-size: 14px;
}
.meta,
.tags {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 12px;
}
.meta span,
header span,
section > span {
  color: var(--tcrm-color-text-secondary);
}
.meta .el-button {
  margin-left: auto;
}
.tags {
  margin-top: 10px;
  gap: 6px;
}
.task + .task {
  margin-top: 14px;
  padding-top: 14px;
  border-top: 1px dashed var(--el-border-color);
}
.error,
.task > .el-button {
  margin: 8px 0 0;
  color: var(--el-color-danger);
  overflow-wrap: anywhere;
}
.el-pagination {
  justify-content: flex-end;
  margin-top: 16px;
}
@container (max-width: 740px) {
  .pair {
    grid-template-columns: 1fr;
    gap: 14px;
    padding-inline: 0;
  }
  .head {
    display: none;
  }
  article section:last-child {
    padding: 12px;
    background: var(--el-fill-color-light);
    border-radius: 8px;
  }
}
</style>
