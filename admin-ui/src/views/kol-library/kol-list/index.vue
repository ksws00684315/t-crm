<script setup lang="ts">
import { computed, onMounted, reactive, ref } from "vue";
import { useI18n } from "vue-i18n";
import { useRouter } from "vue-router";
import {
  listLibraryKols,
  type LibraryCategory,
  type LibraryCountry,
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

defineOptions({ name: "LibraryKolListPage" });

const gradeTagTypes = { S: "warning", A: "primary", B: "success", C: "info" } as const;

const { t } = useI18n();
const router = useRouter();
const me = useUserStore();
const tabs = useTabsStore();
const abilities = computed(() => libraryAbilities(me.user));

const loading = ref(false);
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
  size: readPageSize("library-kols", 20),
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

function profileLink(value: string | null | undefined): string | undefined {
  return value && /^https?:\/\//i.test(value) ? value : undefined;
}

const columns = computed<DataColumn[]>(() => [
  {
    key: "kolUsername",
    prop: "kolUsername",
    label: t("library.profileColumn.kolUsername"),
    align: "left",
    minWidth: 160,
    interactive: true
  },
  {
    key: "displayName",
    prop: "displayName",
    label: t("library.profileColumn.displayName"),
    align: "left",
    minWidth: 168
  },
  { key: "platform", prop: "platform", label: t("library.profileColumn.platform") },
  {
    key: "followers",
    prop: "followers",
    label: t("library.profileColumn.followers"),
    sortable: true,
    amount: true
  },
  { key: "countryCode", prop: "countryCode", label: t("library.profileColumn.countryCode") },
  {
    key: "profileUrl",
    prop: "profileUrl",
    label: t("library.profileColumn.profileUrl"),
    align: "left",
    minWidth: 220,
    interactive: true
  },
  { key: "whatsapp", prop: "whatsapp", label: t("library.profileColumn.whatsapp"), align: "left" },
  { key: "gmail", prop: "gmail", label: t("library.profileColumn.gmail"), align: "left" },
  { key: "grade", prop: "grade", label: t("library.profileColumn.grade"), sortable: true },
  {
    key: "categories",
    prop: "categories",
    label: t("library.profileColumn.categories"),
    align: "left",
    interactive: true
  },
  { key: "avgViews", prop: "avgViews", label: t("library.profileColumn.avgViews"), amount: true },
  {
    key: "videoCount",
    prop: "videoCount",
    label: t("library.profileColumn.videoCount"),
    amount: true
  },
  {
    key: "engagementRate",
    prop: "engagementRate",
    label: t("library.profileColumn.engagementRate"),
    amount: true
  },
  {
    key: "audienceCountry",
    prop: "audienceCountry",
    label: t("library.profileColumn.audienceCountry")
  },
  {
    key: "audienceAgeRange",
    prop: "audienceAgeRange",
    label: t("library.profileColumn.audienceAgeRange")
  },
  {
    key: "audienceAgeShare",
    prop: "audienceAgeShare",
    label: t("library.profileColumn.audienceAgeShare"),
    amount: true
  },
  {
    key: "audienceGender",
    prop: "audienceGender",
    label: t("library.profileColumn.audienceGender")
  },
  {
    key: "audienceGenderShare",
    prop: "audienceGenderShare",
    label: t("library.profileColumn.audienceGenderShare"),
    amount: true
  },
  {
    key: "outreachStatus",
    prop: "outreachStatus",
    label: t("library.profileColumn.outreachStatus")
  },
  {
    key: "followUpOwner",
    prop: "followUpOwner",
    label: t("library.profileColumn.followUpOwner"),
    align: "left"
  },
  {
    key: "outreachWhatsapp",
    prop: "outreachWhatsapp",
    label: t("library.profileColumn.outreachWhatsapp"),
    align: "left"
  },
  {
    key: "cooperationTerms",
    prop: "cooperationTerms",
    label: t("library.profileColumn.cooperationTerms"),
    align: "left",
    minWidth: 180
  },
  {
    key: "remark",
    prop: "remark",
    label: t("library.profileColumn.remark"),
    align: "left",
    minWidth: 180
  },
  {
    key: "contentCode",
    prop: "contentCode",
    label: t("library.profileColumn.contentCode"),
    align: "left",
    minWidth: 180
  },
  {
    key: "followUpRemark",
    prop: "followUpRemark",
    label: t("library.profileColumn.followUpRemark"),
    align: "left",
    minWidth: 180
  },
  { key: "actions", label: t("common.actions") }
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

function rowActions(row: LibraryKolVO): RowAction[] {
  return [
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
      table-id="library-kols"
      class="library-kol-table"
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
      <template #cell-kolUsername="{ row }">
        <CopyText :value="`@${asKol(row).kolUsername}`" />
      </template>
      <template #cell-displayName="{ row }">
        <span class="kol-name" data-test="kol-name">{{ asKol(row).displayName }}</span>
      </template>
      <template #cell-profileUrl="{ row }">
        <a
          v-if="profileLink(asKol(row).profileUrl)"
          :href="profileLink(asKol(row).profileUrl)"
          class="profile-link"
          target="_blank"
          rel="noopener noreferrer"
          :title="asKol(row).profileUrl ?? undefined"
          >{{ asKol(row).profileUrl }}</a
        >
        <span v-else>{{ asKol(row).profileUrl || "—" }}</span>
      </template>
      <template #cell-avgViews="{ row }">{{ followers(asKol(row).avgViews) }}</template>
      <template #cell-videoCount="{ row }">{{ followers(asKol(row).videoCount) }}</template>
      <template #cell-engagementRate="{ row }">{{
        percentage(asKol(row).engagementRate)
      }}</template>
      <template #cell-audienceAgeRange="{ row }">
        {{
          asKol(row).workbookAge ||
          libraryOptionLabel("audienceAge", asKol(row).audienceAgeRange ?? null)
        }}
      </template>
      <template #cell-audienceAgeShare="{ row }">{{
        percentage(asKol(row).audienceAgeShare)
      }}</template>
      <template #cell-audienceGender="{ row }">
        {{ libraryOptionLabel("audienceGender", asKol(row).audienceGender ?? null) }}
      </template>
      <template #cell-audienceGenderShare="{ row }">{{
        percentage(asKol(row).audienceGenderShare)
      }}</template>
      <template #cell-platform="{ row }">
        {{ libraryOptionLabel("platform", asKol(row).platform) }}
      </template>
      <template #cell-followers="{ row }">{{ followers(asKol(row).followers) }}</template>
      <template #cell-countryCode="{ row }">
        {{ libraryOptionLabel("country", asKol(row).countryCode) }}
      </template>
      <template #cell-categories="{ row }">
        <span
          v-if="asKol(row).workbookCategories"
          :title="asKol(row).workbookCategories ?? undefined"
        >
          {{ asKol(row).workbookCategories }}
        </span>
        <div v-else-if="asKol(row).categories.length" class="category-cell">
          <el-tag
            v-for="category in asKol(row).categories"
            :key="category"
            size="small"
            type="info"
            data-test="kol-category"
          >
            {{ libraryOptionLabel("category", category) }}
          </el-tag>
        </div>
        <span v-else>—</span>
      </template>
      <template #cell-outreachStatus="{ row }">
        <el-tag size="small" :type="outreachTagType(asKol(row).outreachStatus)">
          {{
            asKol(row).workbookOutreach ||
            libraryOptionLabel("outreachStatus", asKol(row).outreachStatus)
          }}
        </el-tag>
      </template>
      <template #cell-grade="{ row }">
        <el-tag
          v-if="asKol(row).grade"
          class="kol-grade"
          size="small"
          :type="gradeTagTypes[asKol(row).grade ?? 'C']"
        >
          {{ libraryOptionLabel("grade", asKol(row).grade) }}
        </el-tag>
        <span v-else>{{ asKol(row).workbookTier || "—" }}</span>
      </template>
      <template #actions="{ row }">
        <RowActions :actions="rowActions(asKol(row))" />
      </template>
    </DataTable>
  </div>
</template>

<style scoped>
/* Element Plus updates its hover-row class after a delay. Use pointer hover for the whole
   row so a stale class cannot leave a second row shaded. */
.library-kol-table :deep(.el-table) {
  --el-table-row-hover-bg-color: var(--tcrm-color-card);
}
.library-kol-table :deep(.el-table__body td.el-table__cell) {
  transition: none;
}
.library-kol-table :deep(.el-table__body tr:hover > td.el-table__cell) {
  background-color: var(--tcrm-color-muted);
}
.kol-name {
  font-weight: 600;
}
.profile-link {
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--tcrm-color-primary);
}
.category-cell {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}
.kol-grade {
  font-weight: 600;
}
</style>
