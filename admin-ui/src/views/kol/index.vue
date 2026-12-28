<script setup lang="ts">
import NameCode from "@/components/NameCode.vue";
import { deleteCreator } from "@/api/kol/promotion";
import { ElMessage, ElMessageBox } from "element-plus";
import { computed, nextTick, onMounted, reactive, ref, watch } from "vue";
import { useRoute } from "vue-router";
import { useI18n } from "vue-i18n";
import {
  getCleanupRemaining,
  listKolInviters,
  listKols,
  updateKolStatus,
  type KolInviter
} from "@/api/kol/kol";
import type { DisplayRelationStatus, KolVO, ReviewStatus } from "@/api/types";
import ListSearch, { type SearchChip } from "@/components/ListSearch.vue";
import DataTable, { type DataColumn } from "@/components/DataTable.vue";
import CopyText from "@/components/CopyText.vue";
import RowActions, { type RowAction } from "@/components/RowActions.vue";
import { useLocaleStore } from "@/stores/locale";
import { useUserStore } from "@/stores/user";
import { formatInstantToMinute, formatNameWithCode } from "@/utils/format";
import { notifyError } from "@/utils/notify";
import { accessOf, kolAbilities } from "@/utils/permission";
import { prepayAbilities } from "@/utils/prepay";
import { relationStatusLabelKey, relationTagType } from "@/utils/promotion";
import { formatRate } from "@/utils/rate";
import { readPageSize } from "@/utils/table-prefs";
import ApplyDialog from "@/views/fund/prepay/ApplyDialog.vue";
import CleanupConfigDialog from "./CleanupConfigDialog.vue";
import CommissionDialog from "./CommissionDialog.vue";
import InviteKolDialog from "./InviteKolDialog.vue";
import KolManageTab from "./KolManageTab.vue";
import KolProfileDialog from "./KolProfileDialog.vue";
import KolFundDialog from "./KolFundDialog.vue";

defineOptions({ name: "KolListPage" });

/**
 * The creator list after the owner's 2026-10-20 review (task 32 §2.2): the layout follows the original
 * system, the columns and row actions follow the latest customer supplement. The super
 * administrator also gets the creator-management tab that transfers creators between BDs; the
 * transfer history itself lives in the audit log.
 */
const { t } = useI18n();
const route = useRoute();
const promotingOnly = ref(route?.query.relationStatus === "PROMOTING");
const pendingOnly = ref(route?.query.reviewStatus === "PENDING");
const me = useUserStore();
const abilities = computed(() => kolAbilities(me.user));
const isSuperAdmin = computed(() => accessOf(me.user).isSuperAdmin);
/** Prepay request entry below the invite button (smoke item 17); same permission as the prepay page. */
const canApplyPrepay = computed(() => prepayAbilities(me.user).apply);
/** An own-scoped BD: the list only shows their creators plus exact-search finds. */
const isBd = computed(() => accessOf(me.user).isOwnScope);

const loading = ref(false);
const loadFailed = ref(false);
const rows = ref<KolVO[]>([]);
const total = ref(0);
const cleanupRemaining = ref<Record<string, number>>({});
const activeTab = ref("list");

const inviters = ref<KolInviter[]>([]);
const loadingInviters = ref(false);

function inviterLabel(inviter: KolInviter) {
  const name = inviter.nickname?.trim();
  return name && name !== inviter.username
    ? formatNameWithCode(name, inviter.username)
    : inviter.username;
}

async function loadInviters(open: boolean) {
  if (!open || loadingInviters.value || !abilities.value.canFilterBd) return;
  loadingInviters.value = true;
  try {
    inviters.value = await listKolInviters();
  } catch (error) {
    notifyError(error);
  } finally {
    loadingInviters.value = false;
  }
}

function emptyFilters() {
  return { kolId: "", name: "", email: "", inviter: undefined as KolInviter | undefined };
}

const query = reactive({ page: 1, size: readPageSize("kol", 20), ...emptyFilters() });
const applied = ref(emptyFilters());
const tableRef = ref<InstanceType<typeof DataTable>>();

const chips = computed<SearchChip[]>(() => {
  const list: SearchChip[] = [];
  const current = applied.value;
  if (pendingOnly.value)
    list.push({ key: "reviewStatus", label: t("workbench.pending"), text: t("workbench.pending") });
  if (promotingOnly.value)
    list.push({
      key: "relationStatus",
      label: t("workbench.promotingCreators"),
      text: t("workbench.promotingCreators")
    });
  if (current.kolId) list.push({ key: "kolId", label: t("kol.kolId"), text: current.kolId });
  if (current.name) list.push({ key: "name", label: t("kol.kolName"), text: current.name });
  if (current.email) list.push({ key: "email", label: t("kol.email"), text: current.email });
  if (current.inviter && abilities.value.canFilterBd)
    list.push({ key: "inviter", label: t("kol.inviter"), text: inviterLabel(current.inviter) });
  return list;
});

let listRequest = 0;
async function load() {
  const request = ++listRequest;
  loading.value = true;
  loadFailed.value = false;
  try {
    const page = await listKols({
      page: query.page,
      size: query.size,
      kolCode: applied.value.kolId || undefined,
      name: applied.value.name || undefined,
      email: applied.value.email || undefined,
      ...(abilities.value.canFilterBd && applied.value.inviter
        ? { bdUserId: applied.value.inviter.id }
        : {}),
      ...(promotingOnly.value ? { relationStatus: "PROMOTING" as const } : {}),
      ...(pendingOnly.value ? { reviewStatus: "PENDING" as const } : {})
    });
    if (request !== listRequest) return;
    rows.value = page.items;
    total.value = Number(page.total);
    const configured = page.items.filter(row => row.autoCleanupDays != null).map(row => row.id);
    const remaining = configured.length
      ? await getCleanupRemaining(configured).catch(() => ({}))
      : {};
    if (request === listRequest) cleanupRemaining.value = remaining;
  } catch (error) {
    if (request !== listRequest) return;
    loadFailed.value = true;
    notifyError(error);
  } finally {
    if (request === listRequest) loading.value = false;
  }
}

function search() {
  applied.value = {
    kolId: query.kolId.trim(),
    name: query.name.trim(),
    email: query.email.trim(),
    inviter: abilities.value.canFilterBd ? query.inviter : undefined
  };
  query.page = 1;
  void load();
}

function reset() {
  pendingOnly.value = false;
  promotingOnly.value = false;
  Object.assign(query, emptyFilters());
  search();
}

function removeChip(key: string): void {
  if (key === "reviewStatus") pendingOnly.value = false;
  if (key === "relationStatus") promotingOnly.value = false;
  if (key === "kolId") query.kolId = "";
  if (key === "name") query.name = "";
  if (key === "email") query.email = "";
  if (key === "inviter") query.inviter = undefined;
  search();
}

function onPage(page: number): void {
  query.page = page;
  void load();
}

function onSize(size: number): void {
  query.size = size;
}

/** A creator on this BD's own list (03.02): everything except edit and review needs this. */
function rowOwned(row: KolVO): boolean {
  if (!isBd.value) return true;
  return row.bdUserId === me.user?.id;
}

/**
 * Widths are measured against the rendered 14px text; emails, phone numbers and social handles
 * ellipsize with a tooltip either way (the visual guide allows that as long as the tooltip shows
 * the rest). Every 04.01 column shows by default (owner decision 2026-10-24, task 59 review); at
 * 1440 the roster overflows the card (zh 1558px, en 1492px measured against ~1158px) and scrolls
 * horizontally inside it — pinned first and action columns cast the DataTable fixed-column shadow.
 * The ADR-029 non-super action column width (344/476) is unchanged. Super admins see one extra
 * delete-creator action inline (6th button): about 56px text + 8px gap in zh and ~100px in en,
 * so this allowance keeps it out of a More menu per ADR-029.
 */
const zhWidth = computed(() => useLocaleStore().locale === "zh-CN");
const px = (zh: number, en: number): number => (zhWidth.value ? zh : en);

const columns = computed<DataColumn[]>(() => [
  { key: "kol", align: "left" as const, label: t("copyToken.kol"), minWidth: 170 },
  // 140px is what the literal column name from requirement 04.01 ("Phone/WhatsApp") needs with the
  // 10px cell padding; the header itself was ellipsized at the old 112px.
  {
    key: "contact",
    align: "left" as const,
    label: t("kol.phoneWhatsapp"),
    width: px(170, 180),
    tooltip: true
  },
  // Email is a CopyText cell (2026-11-06 smoke item 10): the copy button needs its own pixels, and
  // long addresses ellipsize with a tooltip instead of being cut off without a way to copy them.
  {
    key: "email",
    align: "left" as const,
    label: t("kol.email"),
    width: px(200, 220)
  },
  {
    key: "platform",
    align: "left" as const,
    label: t("kol.primaryPlatform"),
    width: px(160, 176),
    tooltip: true
  },
  {
    key: "rate",
    label: t("kol.defaultRate"),
    minWidth: { "zh-CN": 80, "en-US": 120 },
    amount: true
  },
  // en datetime "10/20/2026, 00:15" measured 138px of content; 136 clipped it (task 59).
  {
    key: "inviteTime",
    label: t("kol.inviteTime"),
    minWidth: { "zh-CN": 160, "en-US": 170 },
    tooltip: true
  },
  {
    key: "inviter",
    align: "left" as const,
    label: t("kol.inviter"),
    width: px(80, 104),
    tooltip: true
  },
  { key: "review", label: t("kol.reviewStatus"), width: px(80, 116) },
  { key: "login", label: t("kol.loginStatus"), width: px(80, 112) },
  // en status tag measured 164px of content; 124 clipped it (task 59 measurement).
  { key: "relation", label: t("kol.relationStatus"), width: px(80, 168) },
  {
    key: "actions",
    label: t("common.actions"),
    width: isSuperAdmin.value ? px(412, 576) : px(344, 476)
  }
]);

function asKol(row: object): KolVO {
  return row as KolVO;
}

function reviewStatusText(status?: ReviewStatus): string {
  return status ? t(`kol.reviewStatusOption.${status}`) : "-";
}

function loginStatusText(status?: KolVO["loginStatus"]): string {
  return status ? t(`kol.loginStatusOption.${status}`) : "-";
}

function relationStatusText(status?: DisplayRelationStatus): string {
  return status ? t(relationStatusLabelKey(status)) : "-";
}

/** Phone first; WhatsApp only when there is no phone; "-" when neither (04.01). */
function contactText(row: KolVO): string {
  return row.phone || row.whatsapp || "-";
}

function platformText(row: KolVO): string {
  const primary = row.socialAccounts.find(account => account.primary);
  if (!primary) return "-";
  return `${primary.platform} / ${primary.handle}`;
}

const profileVisible = ref(false);
const reviewMode = ref(false);
const profileKol = ref<KolVO | null>(null);
const commissionVisible = ref(false);
const commissionKol = ref<KolVO | null>(null);
const cleanupVisible = ref(false);
const cleanupKol = ref<KolVO | null>(null);
const inviteVisible = ref(false);
const prepayApplyVisible = ref(false);
const fundVisible = ref(false);
const fundKol = ref<KolVO | null>(null);

/** Funds read the creator's payout accounts, so they need the reviewer's full-account permission. */
function openFund(row: KolVO) {
  fundKol.value = row;
  fundVisible.value = true;
}

function openEdit(row: KolVO) {
  profileKol.value = row;
  // A pending creator opens in review mode (2026-11-06 smoke item 11): the first save approves them,
  // and the primary button shows the localized save label only once the creator is approved.
  reviewMode.value = abilities.value.canWrite && row.reviewStatus === "PENDING";
  profileVisible.value = true;
}

function openReview(row: KolVO) {
  profileKol.value = row;
  reviewMode.value = true;
  profileVisible.value = true;
}

function openCommission(row: KolVO) {
  commissionKol.value = row;
  commissionVisible.value = true;
}

function openCleanup(row: KolVO) {
  cleanupKol.value = row;
  cleanupVisible.value = true;
}

function cleanupLabel(row: KolVO): string {
  if (row.autoCleanupDays == null) return t("kol.actionCleanup");
  // Backend omits KOLs without current mappings from cleanup-remaining; show the generic
  // cleanup-config label instead of a misleading 0-days-remaining or raw autoCleanupDays.
  const remaining = cleanupRemaining.value[row.id];
  if (remaining == null) return t("kol.actionCleanup");
  return t("kol.cleanupRemaining", { days: remaining });
}

const deletingCreator = ref(false);

async function confirmDeleteCreator(row: KolVO) {
  if (deletingCreator.value) return;
  deletingCreator.value = true;
  try {
    try {
      await ElMessageBox.prompt(
        t("cleanup.deleteHint", { name: row.name, code: row.kolCode }),
        t("cleanup.deleteCreator"),
        {
          type: "warning",
          inputValidator: value => value === row.kolCode || t("cleanup.codeMismatch"),
          confirmButtonText: t("cleanup.deleteCreator"),
          confirmButtonClass: "el-button--danger"
        }
      );
    } catch {
      return;
    }
    try {
      await deleteCreator(row.id, row.kolCode);
      ElMessage.success(t("cleanup.deleted"));
      await load();
    } catch (error) {
      notifyError(error);
    }
  } finally {
    deletingCreator.value = false;
  }
}

function rowActions(row: KolVO): RowAction[] {
  return [
    {
      key: "edit",
      label: t("kol.actionEdit"),
      testId: "action-edit",
      disabled: !abilities.value.canWrite,
      tooltip: abilities.value.canWrite ? undefined : t("kol.disabledNoPermission"),
      onClick: () => openEdit(row)
    },
    {
      key: "commission",
      label: t("kol.actionCommission"),
      testId: "action-commission",
      disabled: !(abilities.value.canWrite && row.reviewStatus === "APPROVED" && rowOwned(row)),
      tooltip: !abilities.value.canWrite
        ? t("kol.disabledNoPermission")
        : row.reviewStatus !== "APPROVED"
          ? t("kol.disabledCommissionApproved")
          : !rowOwned(row)
            ? t("kol.disabledNotOwned")
            : undefined,
      onClick: () => openCommission(row)
    },
    {
      key: "fund",
      label: t("kol.actionFund"),
      testId: `action-fund-${row.id}`,
      disabled: !(accessOf(me.user).can("payout-account:review") && rowOwned(row)),
      tooltip: !accessOf(me.user).can("payout-account:review")
        ? t("kol.disabledNoPermission")
        : !rowOwned(row)
          ? t("kol.disabledNotOwned")
          : undefined,
      onClick: () => openFund(row)
    },
    {
      key: "cleanup",
      label: cleanupLabel(row),
      testId: `action-cleanup-${row.id}`,
      danger: row.autoCleanupDays != null,
      disabled: !(abilities.value.canWrite && rowOwned(row)),
      tooltip: !abilities.value.canWrite
        ? t("kol.disabledNoPermission")
        : !rowOwned(row)
          ? t("kol.disabledNotOwned")
          : undefined,
      onClick: () => openCleanup(row)
    },
    {
      key: "freeze",
      label: row.status === 1 ? t("kol.freeze") : t("kol.unfreeze"),
      testId: `action-freeze-${row.id}`,
      type: row.status === 1 ? "danger" : "success",
      disabled: !(abilities.value.canWrite && rowOwned(row)),
      tooltip: !abilities.value.canWrite
        ? t("kol.disabledNoPermission")
        : !rowOwned(row)
          ? t("kol.disabledNotOwned")
          : undefined,
      onClick: () => toggleStatus(row)
    },
    {
      key: "deleteCreator",
      label: t("cleanup.deleteCreator"),
      testId: `action-delete-creator-${row.id}`,
      danger: true,
      hidden: !isSuperAdmin.value,
      onClick: () => confirmDeleteCreator(row)
    }
  ];
}

function reviewClickable(row: KolVO): boolean {
  return abilities.value.canWrite && row.reviewStatus === "PENDING";
}

async function toggleStatus(row: KolVO) {
  const target = row.status === 1 ? 0 : 1;
  const disabling = target === 0;
  try {
    await ElMessageBox.confirm(
      disabling
        ? t("kol.confirmFreeze", { code: row.kolCode, name: row.name })
        : t("kol.confirmUnfreeze", { code: row.kolCode, name: row.name }),
      disabling ? t("kol.freezeTitle") : t("kol.unfreezeTitle"),
      { type: "warning" }
    );
  } catch {
    return; // cancelled
  }
  try {
    await updateKolStatus(row.id, target);
    ElMessage.success(disabling ? t("kol.frozen") : t("kol.unfrozen"));
    await load();
  } catch (error) {
    notifyError(error);
  }
}

/** Narrow viewports start at the first column instead of leaving the creator name out of view. */
async function resetTableScroll(): Promise<void> {
  await nextTick();
  const root = tableRef.value?.$el as HTMLElement | undefined;
  const wrap = root?.querySelector<HTMLElement>(".el-table__body-wrapper .el-scrollbar__wrap");
  if (wrap) wrap.scrollLeft = 0;
}

watch(
  () => route?.fullPath,
  () => {
    if (route?.name !== "KolList") return;
    if (
      !pendingOnly.value &&
      !promotingOnly.value &&
      route.query.reviewStatus !== "PENDING" &&
      route.query.relationStatus !== "PROMOTING"
    )
      return;
    pendingOnly.value = route.query.reviewStatus === "PENDING";
    promotingOnly.value = route.query.relationStatus === "PROMOTING";
    activeTab.value = "list";
    Object.assign(query, emptyFilters());
    search();
  }
);

onMounted(async () => {
  await load();
  await resetTableScroll();
});
</script>

<template>
  <div class="list-page">
    <el-tabs v-model="activeTab" class="kol-tabs">
      <el-tab-pane :label="t('kol.listTab')" name="list">
        <ListSearch :chips="chips" @search="search" @reset="reset" @remove="removeChip">
          <template #primary>
            <el-form-item :label="t('kol.kolId')">
              <el-input
                v-model="query.kolId"
                clearable
                maxlength="16"
                data-test="filter-kol-id"
                :placeholder="t('kol.idPlaceholder')"
              />
            </el-form-item>
            <el-form-item :label="t('kol.kolName')">
              <el-input
                v-model="query.name"
                clearable
                maxlength="64"
                data-test="filter-name"
                :placeholder="t('kol.namePlaceholder')"
              />
            </el-form-item>
            <el-form-item :label="t('kol.email')">
              <el-input
                v-model="query.email"
                clearable
                maxlength="128"
                data-test="filter-email"
                :placeholder="t('kol.emailPlaceholder')"
              />
            </el-form-item>
            <el-form-item v-if="abilities.canFilterBd" :label="t('kol.inviter')">
              <el-select
                v-model="query.inviter"
                value-key="id"
                filterable
                clearable
                data-test="filter-inviter"
                :placeholder="t('kol.inviterPlaceholder')"
                :loading="loadingInviters"
                @visible-change="loadInviters"
              >
                <el-option
                  v-for="inviter in inviters"
                  :key="inviter.id"
                  :label="inviterLabel(inviter)"
                  :value="inviter"
                />
              </el-select>
            </el-form-item>
          </template>
          <template v-if="abilities.canInviteKol || canApplyPrepay" #actions>
            <div class="kol-page-actions">
              <el-button
                v-if="abilities.canInviteKol"
                type="primary"
                data-test="invite-kol"
                @click="inviteVisible = true"
              >
                + {{ t("kol.registerLink") }}
              </el-button>
              <!-- Smoke item 17: the prepay entry sits below the invite button. -->
              <el-button
                v-if="canApplyPrepay"
                data-test="kol-prepay-apply"
                @click="prepayApplyVisible = true"
              >
                + {{ t("prepay.applyAction") }}
              </el-button>
            </div>
          </template>
        </ListSearch>

        <DataTable
          ref="tableRef"
          class="kol-fit"
          table-id="kol"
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
          @refresh="load"
          @retry="load"
          @clear-filters="reset"
        >
          <template #cell-kol="{ row }"
            ><NameCode :name="asKol(row).name" :code="asKol(row).kolCode"
              ><span data-test="kol-name">{{ asKol(row).name }}</span></NameCode
            ></template
          >
          <template #cell-contact="{ row }">{{ contactText(asKol(row)) }}</template>
          <template #cell-email="{ row }"><CopyText :value="asKol(row).email" /></template>
          <template #cell-platform="{ row }">{{ platformText(asKol(row)) }}</template>
          <template #cell-rate="{ row }">{{ formatRate(asKol(row).defaultRate) }}</template>
          <template #cell-inviteTime="{ row }">
            <span data-test="invite-time">{{ formatInstantToMinute(asKol(row).inviteTime) }}</span>
          </template>
          <template #cell-inviter="{ row }">{{ asKol(row).bdUserName ?? "-" }}</template>
          <template #cell-review="{ row }">
            <button
              v-if="reviewClickable(asKol(row))"
              type="button"
              class="review-entry"
              data-test="review-entry"
              @click="openReview(asKol(row))"
            >
              <el-tag type="warning">{{ reviewStatusText(asKol(row).reviewStatus) }}</el-tag>
            </button>
            <el-tag v-else type="success" data-test="review-status">{{
              reviewStatusText(asKol(row).reviewStatus)
            }}</el-tag>
          </template>
          <template #cell-login="{ row }">
            <el-tag
              :type="
                asKol(row).loginStatus === 'NORMAL'
                  ? 'success'
                  : asKol(row).loginStatus === 'FROZEN'
                    ? 'info'
                    : 'warning'
              "
              data-test="login-status"
              >{{ loginStatusText(asKol(row).loginStatus) }}</el-tag
            >
          </template>
          <template #cell-relation="{ row }">
            <span class="relation">
              <el-tag
                data-test="relation-status"
                :type="
                  asKol(row).displayRelationStatus
                    ? relationTagType(asKol(row).displayRelationStatus)
                    : 'info'
                "
                >{{ relationStatusText(asKol(row).displayRelationStatus) }}</el-tag
              >
            </span>
          </template>
          <template #actions="{ row }">
            <!-- The review entry is in its status column; order, permissions, and disabled
                 rules of the row actions are declared in rowActions above. -->
            <RowActions :actions="rowActions(asKol(row))" />
          </template>
        </DataTable>
      </el-tab-pane>
      <el-tab-pane
        v-if="isSuperAdmin"
        :label="t('kol.manageTab')"
        name="manage"
        lazy
        data-test="kol-manage-pane"
      >
        <KolManageTab @changed="load" />
      </el-tab-pane>
    </el-tabs>

    <KolProfileDialog
      v-model="profileVisible"
      :kol="profileKol"
      :review="reviewMode"
      @saved="load"
    />
    <CommissionDialog v-model="commissionVisible" :kol="commissionKol" @saved="load" />
    <KolFundDialog v-model="fundVisible" :kol="fundKol" />
    <CleanupConfigDialog v-model="cleanupVisible" :kol="cleanupKol" @changed="load" />
    <InviteKolDialog v-model="inviteVisible" />
    <ApplyDialog v-model="prepayApplyVisible" @saved="load" />
  </div>
</template>

<style scoped>
.kol-tabs {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
}
.kol-tabs :deep(.el-tabs__content) {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
  overflow: visible;
}
.kol-page-actions {
  display: flex;
  flex-direction: column;
  align-items: stretch;
  gap: var(--tcrm-space-2);
}
/* Task 156: the invite and prepay buttons keep one width. Element Plus adds a left margin between
   sibling buttons, which offsets the second one inside this stacked column; both fill the column
   so the column's max-content width is also each button's width. */
.kol-page-actions :deep(.el-button) {
  width: 100%;
  margin-left: 0;
}
.kol-tabs :deep(.el-tab-pane) {
  display: flex;
  flex-direction: column;
  gap: var(--tcrm-space-4);
  flex: 1;
  min-height: 0;
}
.developing {
  color: var(--tcrm-color-text-secondary);
}
.review-entry {
  border: 0;
  padding: 0;
  background: transparent;
  cursor: pointer;
}
.review-entry:focus-visible {
  outline: 2px solid var(--el-color-primary);
  outline-offset: 2px;
}
/* Keep headers intact and let the table's own viewport provide horizontal scrolling. The 10px
   side padding buys four more characters per column than the 12px default without widening the
   card, which is what keeps the timestamps readable at 1844px. */
.kol-fit :deep(.el-table .cell) {
  /* Header cells keep 10px padding on each side, so a column's width floor is the measured
     header text plus 20px; below that the header itself gets ellipsized, which reads worse
     than truncating values. Narrow floors must take pixels from adjacent ellipsis columns. */
  padding-inline: 10px;
}
.kol-fit :deep(th.el-table__cell .cell) {
  white-space: nowrap;
}
.kol-fit :deep(.el-tag) {
  padding-inline: 4px;
}
</style>
