<script setup lang="ts">
import { computed, onMounted, reactive, ref } from "vue";
import { useI18n } from "vue-i18n";
import { useRouter } from "vue-router";
import {
  getLibraryKol,
  listLibraryKols,
  type LibraryCategory,
  type LibraryCountry,
  type LibraryKolDetailVO,
  type LibraryKolQuery,
  type LibraryKolVO,
  type LibraryOutreachStatus,
  type LibraryPlatform
} from "@/api/kol-library/kol";
import CopyText from "@/components/CopyText.vue";
import DataTable, { type DataColumn } from "@/components/DataTable.vue";
import ListSearch, { type SearchChip } from "@/components/ListSearch.vue";
import RowActions, { type RowAction } from "@/components/RowActions.vue";
import { useTabsStore } from "@/stores/tabs";
import { useUserStore } from "@/stores/user";
import {
  LIBRARY_CATEGORIES,
  LIBRARY_COUNTRIES,
  LIBRARY_OUTREACH_STATUSES,
  LIBRARY_PLATFORMS,
  libraryOptionLabel,
  outreachTagType
} from "@/utils/kol-library";
import { notifyError } from "@/utils/notify";
import { libraryAbilities } from "@/utils/permission";
import { readPageSize } from "@/utils/table-prefs";
import LibraryGradeTag from "../LibraryGradeTag.vue";
import LibraryFollowUpDialog from "../kol-detail/LibraryFollowUpDialog.vue";

defineOptions({ name: "LibraryKolListPage" });

const tableId = "library-kols-overview";

const { t } = useI18n();
const router = useRouter();
const me = useUserStore();
const tabs = useTabsStore();
const abilities = computed(() => libraryAbilities(me.user));

const loading = ref(false);
const followUpPending = ref(false);
const followUpVisible = ref(false);
const followUpDetail = ref<LibraryKolDetailVO | null>(null);
const loadFailed = ref(false);
const rows = ref<LibraryKolVO[]>([]);
const total = ref(0);
const sort = ref<Pick<LibraryKolQuery, "sortBy" | "sortOrder">>({});
let loadSequence = 0;
const query = reactive<{
  page: number;
  size: number;
  keyword: string;
  platform?: LibraryPlatform;
  countryCode?: LibraryCountry;
  category?: LibraryCategory;
  outreachStatus?: LibraryOutreachStatus;
  followUpOwner: string;
}>({
  page: 1,
  size: readPageSize(tableId, 20),
  keyword: "",
  followUpOwner: ""
});

function asKol(row: object): LibraryKolVO {
  return row as LibraryKolVO;
}

/** Followers with thousands separators; the same grouping in both languages. */
const followersFormat = new Intl.NumberFormat("en-US");
function followers(value: number | string | null | undefined): string {
  return value == null || value === "" ? "—" : followersFormat.format(Number(value));
}

function percentage(value: string | null | undefined): string {
  return value == null || value === "" ? "—" : `${value}%`;
}

function creatorInitials(row: LibraryKolVO): string {
  const words = (row.displayName || row.kolUsername).trim().split(/\s+/);
  const letters =
    words.length > 1
      ? words.slice(0, 2).map(word => Array.from(word)[0])
      : Array.from(words[0]).slice(0, 2);
  return letters.join("").toUpperCase();
}

function avatarTone(username: string): number {
  const sum = Array.from(username).reduce((value, char) => value + (char.codePointAt(0) ?? 0), 0);
  return sum % 4;
}

const columns = computed<DataColumn[]>(() => [
  {
    key: "creator",
    label: t("library.overviewColumns.creator"),
    align: "left",
    minWidth: 220,
    interactive: true
  },
  {
    key: "platformSite",
    label: t("library.overviewColumns.platformSite"),
    align: "left",
    minWidth: 132
  },
  { key: "followers", label: t("library.overviewColumns.followers"), amount: true, sortable: true },
  { key: "engagementRate", label: t("library.overviewColumns.engagementRate"), amount: true },
  {
    key: "categories",
    label: t("library.overviewColumns.categories"),
    align: "left",
    minWidth: 140
  },
  { key: "status", label: t("library.overviewColumns.status"), align: "left", minWidth: 210 },
  { key: "grade", label: t("library.overviewColumns.grade"), sortable: true },
  { key: "followUpOwner", label: t("library.column.followUpOwner"), align: "left" },
  { key: "actions", label: t("common.actions"), minWidth: 160 }
]);

const applied = ref({
  keyword: "",
  platform: undefined as LibraryPlatform | undefined,
  countryCode: undefined as LibraryCountry | undefined,
  category: undefined as LibraryCategory | undefined,
  outreachStatus: undefined as LibraryOutreachStatus | undefined,
  followUpOwner: ""
});

const chips = computed<SearchChip[]>(() => {
  const list: SearchChip[] = [];
  const value = applied.value;
  if (value.keyword) {
    list.push({ key: "keyword", label: t("library.filter.keyword"), text: value.keyword });
  }
  if (value.platform) {
    list.push({
      key: "platform",
      label: t("library.field.platform"),
      text: libraryOptionLabel("platform", value.platform)
    });
  }
  if (value.countryCode) {
    list.push({
      key: "countryCode",
      label: t("library.field.country"),
      text: libraryOptionLabel("country", value.countryCode)
    });
  }
  if (value.category) {
    list.push({
      key: "category",
      label: t("library.field.categories"),
      text: libraryOptionLabel("category", value.category)
    });
  }
  if (value.outreachStatus) {
    list.push({
      key: "outreachStatus",
      label: t("library.field.outreachStatus"),
      text: libraryOptionLabel("outreachStatus", value.outreachStatus)
    });
  }
  if (value.followUpOwner) {
    list.push({
      key: "followUpOwner",
      label: t("library.field.followUpOwner"),
      text: value.followUpOwner
    });
  }
  return list;
});

function appliedQuery(): LibraryKolQuery {
  const value = applied.value;
  return {
    keyword: value.keyword || undefined,
    platform: value.platform,
    countryCode: value.countryCode,
    category: value.category,
    outreachStatus: value.outreachStatus,
    followUpOwner: value.followUpOwner || undefined
  };
}

async function load(): Promise<void> {
  const request = ++loadSequence;
  loading.value = true;
  loadFailed.value = false;
  try {
    const page = await listLibraryKols({
      page: query.page,
      size: query.size,
      ...appliedQuery(),
      ...sort.value
    });
    if (request !== loadSequence) return;
    rows.value = page.items;
    total.value = Number(page.total);
  } catch (error) {
    if (request !== loadSequence) return;
    loadFailed.value = true;
    notifyError(error);
  } finally {
    if (request === loadSequence) loading.value = false;
  }
}

function snapshotFilters(): void {
  applied.value = {
    keyword: query.keyword.trim(),
    platform: query.platform,
    countryCode: query.countryCode,
    category: query.category,
    outreachStatus: query.outreachStatus,
    followUpOwner: query.followUpOwner.trim()
  };
}

function search(): void {
  query.page = 1;
  snapshotFilters();
  void load();
}

function reset(): void {
  query.keyword = "";
  query.platform = undefined;
  query.countryCode = undefined;
  query.category = undefined;
  query.outreachStatus = undefined;
  query.followUpOwner = "";
  search();
}

function removeChip(key: string): void {
  if (key === "keyword") query.keyword = "";
  if (key === "platform") query.platform = undefined;
  if (key === "countryCode") query.countryCode = undefined;
  if (key === "category") query.category = undefined;
  if (key === "outreachStatus") query.outreachStatus = undefined;
  if (key === "followUpOwner") query.followUpOwner = "";
  search();
}

function onPage(page: number): void {
  query.page = page;
  void load();
}

function onSort({ prop, order }: { prop: string; order: "ascending" | "descending" | null }): void {
  if (prop !== "followers" && prop !== "grade") return;
  sort.value = order
    ? {
        sortBy: prop === "followers" ? "FOLLOWERS" : "GRADE",
        sortOrder: order === "ascending" ? "ASC" : "DESC"
      }
    : {};
  onPage(1);
}

function onSize(size: number): void {
  query.size = size;
}

/** The creator detail opens as an in-app tab; opening the same creator again switches to it. */
async function openDetail(row: LibraryKolVO): Promise<void> {
  const path = `/kol-library/kols/${row.id}`;
  // The tab title carries the nickname; the page resolves it again on its own load.
  if (!tabs.tabs.some(tab => tab.path === path)) {
    tabs.open({
      path,
      titleKey: t("library.detailTabTitle", { name: row.displayName }),
      literalTitle: true,
      affix: false,
      componentName: "LibraryKolDetailPage"
    });
  }
  await router.push(path);
}

function openCreate(): void {
  void router.push("/kol-library/kols/new");
}

async function openFollowUp(row: LibraryKolVO): Promise<void> {
  if (followUpPending.value || followUpVisible.value) return;
  followUpPending.value = true;
  try {
    followUpDetail.value = await getLibraryKol(row.id);
    followUpVisible.value = true;
  } catch (error) {
    notifyError(error);
  } finally {
    followUpPending.value = false;
  }
}

function onFollowUpSaved(): void {
  if (followUpDetail.value) {
    tabs.refresh(`/kol-library/kols/${followUpDetail.value.id}`);
  }
  void load();
}

function rowActions(row: LibraryKolVO): RowAction[] {
  return [
    {
      key: "follow-up",
      label: t("library.followUpAction"),
      testId: `library-follow-up-${row.id}`,
      hidden: !abilities.value.canEdit,
      disabled: followUpPending.value,
      onClick: () => void openFollowUp(row)
    },
    {
      key: "view",
      label: t("library.viewDetails"),
      testId: `library-view-${row.id}`,
      onClick: () => void openDetail(row)
    }
  ];
}

onMounted(load);
</script>

<template>
  <div class="list-page">
    <ListSearch
      :chips="chips"
      has-more
      inline-actions
      @search="search"
      @reset="reset"
      @remove="removeChip"
    >
      <template #primary>
        <el-form-item :label="t('library.filter.keyword')">
          <el-input
            v-model="query.keyword"
            clearable
            maxlength="128"
            data-test="library-keyword"
            :placeholder="t('library.filter.keywordPlaceholder')"
          />
        </el-form-item>
        <el-form-item :label="t('library.field.country')">
          <el-select
            v-model="query.countryCode"
            clearable
            :placeholder="t('common.all')"
            data-test="library-country"
            class="filter-w-sm"
          >
            <el-option
              v-for="option in LIBRARY_COUNTRIES"
              :key="option.value"
              :label="libraryOptionLabel('country', option.value)"
              :value="option.value"
            />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('library.field.outreachStatus')">
          <el-select
            v-model="query.outreachStatus"
            clearable
            :placeholder="t('common.all')"
            data-test="library-outreach-status"
            class="filter-w-sm"
          >
            <el-option
              v-for="option in LIBRARY_OUTREACH_STATUSES"
              :key="option.value"
              :label="libraryOptionLabel('outreachStatus', option.value)"
              :value="option.value"
            />
          </el-select>
        </el-form-item>
      </template>
      <template #more>
        <el-form-item :label="t('library.field.platform')">
          <el-select
            v-model="query.platform"
            clearable
            :placeholder="t('common.all')"
            data-test="library-platform"
            class="filter-w-sm"
          >
            <el-option
              v-for="option in LIBRARY_PLATFORMS"
              :key="option.value"
              :label="libraryOptionLabel('platform', option.value)"
              :value="option.value"
            />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('library.field.categories')">
          <el-select
            v-model="query.category"
            clearable
            :placeholder="t('common.all')"
            data-test="library-category"
            class="filter-w-sm"
          >
            <el-option
              v-for="option in LIBRARY_CATEGORIES"
              :key="option.value"
              :label="libraryOptionLabel('category', option.value)"
              :value="option.value"
            />
          </el-select>
        </el-form-item>
        <el-form-item :label="t('library.field.followUpOwner')">
          <el-input
            v-model="query.followUpOwner"
            clearable
            maxlength="64"
            data-test="library-follow-up-owner"
            class="filter-w-sm"
          />
        </el-form-item>
      </template>
      <template v-if="abilities.canEdit" #actions>
        <el-button type="primary" data-test="library-create" @click="openCreate">
          {{ t("library.create") }}
        </el-button>
      </template>
    </ListSearch>

    <DataTable
      :table-id="tableId"
      class="library-kol-table"
      border
      fill-available-height
      :rows="rows"
      :columns="columns"
      :loading="loading"
      :failed="loadFailed"
      :total="total"
      :page="query.page"
      :size="query.size"
      :filter-count="chips.length"
      @update:page="onPage"
      @update:size="onSize"
      @sort-change="onSort"
      @refresh="load"
      @retry="load"
      @clear-filters="reset"
    >
      <template #cell-creator="{ row }">
        <div class="creator-cell">
          <el-avatar
            :size="36"
            :class="`creator-avatar--${avatarTone(asKol(row).kolUsername)}`"
            class="creator-avatar"
            aria-hidden="true"
          >
            {{ creatorInitials(asKol(row)) }}
          </el-avatar>
          <div class="creator-cell__identity">
            <span class="kol-name" :title="asKol(row).displayName" data-test="kol-name">
              {{ asKol(row).displayName }}
            </span>
            <CopyText class="creator-cell__handle" :value="`@${asKol(row).kolUsername}`" />
          </div>
        </div>
      </template>
      <template #cell-platformSite="{ row }">
        <div class="platform-cell">
          <span class="platform-cell__name">
            <span
              class="platform-dot"
              :class="`platform-dot--${asKol(row).platform.toLowerCase()}`"
              aria-hidden="true"
            />
            {{ libraryOptionLabel("platform", asKol(row).platform) }}
          </span>
          <span class="platform-cell__site">{{
            libraryOptionLabel("country", asKol(row).countryCode)
          }}</span>
        </div>
      </template>
      <template #cell-followers="{ row }">
        <span class="followers-value">{{ followers(asKol(row).followers) }}</span>
      </template>
      <template #cell-engagementRate="{ row }">
        <span :class="{ 'engagement-value': asKol(row).engagementRate != null }">
          {{ percentage(asKol(row).engagementRate) }}
        </span>
      </template>
      <template #cell-categories="{ row }">
        <el-tag
          v-if="asKol(row).workbookCategories"
          class="category-tag"
          size="small"
          type="info"
          :title="asKol(row).workbookCategories ?? undefined"
        >
          {{ asKol(row).workbookCategories }}
        </el-tag>
        <div v-else-if="asKol(row).categories.length" class="category-cell">
          <el-tag
            v-for="category in asKol(row).categories"
            :key="category"
            size="small"
            type="info"
            class="category-tag"
            data-test="kol-category"
          >
            {{ libraryOptionLabel("category", category) }}
          </el-tag>
        </div>
        <span v-else>—</span>
      </template>
      <template #cell-status="{ row }">
        <div class="status-cell">
          <el-tag
            round
            size="small"
            class="outreach-tag"
            :class="{
              'tag-purple':
                !asKol(row).workbookOutreach && asKol(row).outreachStatus === 'COOPERATING'
            }"
            :type="
              asKol(row).workbookOutreach ? 'info' : outreachTagType(asKol(row).outreachStatus)
            "
          >
            {{
              asKol(row).workbookOutreach ||
              libraryOptionLabel("outreachStatus", asKol(row).outreachStatus)
            }}
          </el-tag>
          <el-tag
            v-if="asKol(row).sampleStatus"
            round
            size="small"
            :type="
              asKol(row).sampleStatus === 'RECEIVED'
                ? 'success'
                : asKol(row).sampleStatus === 'SHIPPED'
                  ? 'warning'
                  : 'info'
            "
          >
            {{ libraryOptionLabel("sampleStatus", asKol(row).sampleStatus ?? null) }}
          </el-tag>
        </div>
      </template>
      <template #cell-grade="{ row }">
        <LibraryGradeTag v-if="asKol(row).grade" :grade="asKol(row).grade!" class="kol-grade" />
        <span v-else>{{ asKol(row).workbookTier || "—" }}</span>
      </template>
      <template #actions="{ row }">
        <RowActions :actions="rowActions(asKol(row))" />
      </template>
    </DataTable>
    <LibraryFollowUpDialog
      v-if="followUpDetail"
      v-model="followUpVisible"
      :detail="followUpDetail"
      @saved="onFollowUpSaved"
    />
  </div>
</template>

<style scoped>
/* Element Plus updates its hover-row class after a delay. Use pointer hover for the whole
   row so a stale class cannot leave a second row shaded. */
.library-kol-table :deep(.el-table) {
  --el-table-row-hover-bg-color: var(--tcrm-color-card);
}
/* Border arms the header resize gutter. Keep that gutter, and drop the body grid plus the
   outer frame so the list does not gain a second card outline. */
.library-kol-table :deep(.el-table--border::before),
.library-kol-table :deep(.el-table--border::after),
.library-kol-table :deep(.el-table--border .el-table__inner-wrapper::after),
.library-kol-table :deep(.el-table__border-left-patch) {
  display: none;
}
.library-kol-table :deep(.el-table--border td.el-table__cell) {
  border-right: none;
}
.library-kol-table :deep(.el-table--border th.el-table__cell) {
  border-right: 1px solid var(--tcrm-color-table-border);
}
.library-kol-table :deep(.el-table--border th.el-table__cell > .cell) {
  overflow: hidden;
}
.library-kol-table :deep(.el-table td.el-table__cell > .cell) {
  overflow: hidden;
}
.library-kol-table :deep(.el-table__body td.el-table__cell) {
  transition: none;
}
.library-kol-table :deep(.el-table__body tr:hover > td.el-table__cell) {
  background-color: var(--tcrm-color-muted);
}
.creator-cell,
.platform-cell__name {
  display: flex;
  align-items: center;
  min-width: 0;
  max-width: 100%;
  overflow: hidden;
  gap: var(--tcrm-space-2);
}
.creator-cell__identity,
.platform-cell {
  display: grid;
  min-width: 0;
}
.creator-avatar {
  flex: none;
  background: var(--tcrm-color-primary);
  color: var(--tcrm-color-card);
  font-weight: 600;
}
.creator-avatar--1 {
  background: var(--tcrm-color-warning);
}
.creator-avatar--2 {
  background: var(--tcrm-color-success);
}
.creator-avatar--3 {
  background: var(--tcrm-color-library-violet);
}
.kol-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 600;
}
.creator-cell__handle,
.platform-cell__site {
  color: var(--tcrm-color-text-secondary);
  font-size: var(--tcrm-font-size-help);
  line-height: var(--tcrm-line-height-help);
}
.platform-cell__site {
  margin-inline-start: calc(8px + var(--tcrm-space-2));
}
.platform-dot,
.outreach-tag :deep(.el-tag__content)::before {
  flex: none;
  display: inline-block;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: currentColor;
}
.platform-dot--instagram {
  color: var(--tcrm-color-platform-instagram);
}
.platform-dot--youtube {
  color: var(--tcrm-color-danger);
}
.followers-value,
.engagement-value {
  font-weight: 600;
}
.engagement-value {
  color: var(--tcrm-color-success);
}
.category-cell,
.status-cell {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--tcrm-space-1);
}
.category-tag {
  max-width: 100%;
}
.category-tag :deep(.el-tag__content) {
  overflow: hidden;
  text-overflow: ellipsis;
}
.outreach-tag :deep(.el-tag__content)::before {
  content: "";
  width: 6px;
  height: 6px;
  margin-inline-end: var(--tcrm-space-1);
  vertical-align: 0.1em;
}
.tag-purple {
  --el-tag-text-color: var(--tcrm-color-library-violet);
  --el-tag-bg-color: color-mix(in srgb, var(--el-tag-text-color) 8%, var(--tcrm-color-card));
  --el-tag-border-color: color-mix(in srgb, var(--el-tag-text-color) 19%, var(--tcrm-color-card));
}
.library-kol-table
  :deep(
    .actions-cell__wrap:first-child:not(:only-child)
      .el-button:not(:hover):not(:focus-visible):not(:disabled)
  ) {
  color: var(--tcrm-color-text-secondary);
}
.library-kol-table :deep(.actions-cell__wrap + .actions-cell__wrap) {
  border-inline-start: 1px solid var(--tcrm-color-border);
  padding-inline-start: var(--tcrm-space-2);
}
</style>
