import { DOMWrapper, flushPromises, mount } from "@vue/test-utils";
import ElementPlus, { ElMessage, ElMessageBox, ElSelect } from "element-plus";
import { createPinia, setActivePinia } from "pinia";
import QRCode from "qrcode";
import { beforeEach, describe, expect, it, vi } from "vitest";
import * as bdApi from "@/api/system/bd-user";
import * as bdTransferApi from "@/api/kol/bd-transfer";
import * as kolApi from "@/api/kol/kol";
import * as promotionApi from "@/api/kol/promotion";
import type { KolVO, Role } from "@/api/types";
import RowActions, { type RowAction } from "@/components/RowActions.vue";
import { i18n } from "@/locales";
import { useUserStore } from "@/stores/user";
import KolPage from "../index.vue";

vi.mock("@/api/kol/kol");
vi.mock("@/api/kol/promotion");
vi.mock("@/api/kol/bd-transfer");
vi.mock("@/api/link/link");
vi.mock("@/api/link/template");
vi.mock("@/api/system/bd-user");
vi.mock("@/api/commission/prepay");
// jsdom has no canvas; the dialog only needs the data URL the library returns.
vi.mock("qrcode", () => ({
  default: { toDataURL: vi.fn().mockResolvedValue("data:image/png;base64,UVI=") }
}));

/**
 * The creator list after task 32 §2.2: combined query conditions, the 04.01 columns in order,
 * the row actions with their enable rules, and the super-administrator transfer tab.
 */
const row: KolVO = {
  id: "9007199254740993",
  kolCode: "KOL-ASD001",
  name: "Alice",
  email: "alice@example.com",
  country: "US",
  socialAccounts: [
    { platform: "TikTok", handle: "@alice", url: null, followers: null, primary: true }
  ],
  bdUserId: null,
  bdUserName: null,
  bdDiscord: null,
  bdWhatsapp: null,
  defaultRate: "0.1550",
  status: 1,
  remark: null,
  whatsapp: "+8613800000000",
  phone: null,
  linkTemplateId: "7",
  linkTemplateName: "AgentOne",
  inviteCode: "ABC123",
  sheetUrl: "https://docs.google.com/spreadsheets/d/abc",
  registerSource: 1,
  accountStatus: 0,
  reviewStatus: "APPROVED",
  relationStatus: "PENDING_PROMOTION",
  displayRelationStatus: "PENDING_PROMOTION",
  loginStatus: "NORMAL",
  platforms: [],
  jumpTemplateId: null,
  configVersion: 1,
  inviteTime: "2026-10-05T01:02:03Z",
  createTime: "2026-10-05T01:02:03Z",
  updateTime: "2026-10-05T01:02:03Z",
  autoCleanupDays: 14
};

function signIn(role: Role, dataScope: "ALL" | "OWN", permissions: string[] = []) {
  useUserStore().user = {
    id: "1",
    username: "me",
    nickname: "Me",
    email: null,
    role,
    postTemplate: role === "STAFF" ? "BD" : null,
    permissions,
    dataScope,
    tenantId: "1",
    tenantName: "默认公司",
    status: 1,
    lastLoginTime: null,
    createTime: "2026-10-01T00:00:00Z"
  };
}

async function mountPage(total = "1", items: KolVO[] = [row]) {
  vi.mocked(kolApi.listKols).mockResolvedValue({ items, total, page: 1, size: 20 });
  vi.mocked(kolApi.getCleanupRemaining).mockResolvedValue({ [row.id]: 7 });
  vi.mocked(bdApi.listBdUsers).mockResolvedValue([
    { id: "5", username: "bd5", nickname: "BD Five" }
  ]);
  const wrapper = mount(KolPage, {
    global: { plugins: [ElementPlus, i18n] },
    attachTo: document.body
  });
  await flushPromises();
  return wrapper;
}

function element(testId: string): DOMWrapper<Element> {
  const matches = [...document.body.querySelectorAll(`[data-test="${testId}"]`)];
  // Prefer the real table row over Element Plus's hidden column-measuring copy.
  const el = matches.find(item => item.closest("tr") !== null) ?? matches[0];
  if (!el) throw new Error(`missing ${testId}`);
  return new DOMWrapper(el);
}

/** Element Plus renders a hidden column-measuring copy outside any row; keep real rows only. */
function rowButtons(id: string): HTMLButtonElement[] {
  return [...document.body.querySelectorAll<HTMLButtonElement>(`[data-test="${id}"]`)].filter(
    item => item.closest("tr") !== null
  );
}

function relationTags(): HTMLElement[] {
  return [...document.body.querySelectorAll<HTMLElement>('[data-test="relation-status"]')].filter(
    item => item.closest("tr") !== null
  );
}

const SUPER = ["kol:view", "kol:edit", "kol:register-link", "kol:copy-token"];
const BD = ["kol:view", "kol:edit", "kol:register-link"];

describe("creator list page (task 32 §2.2)", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
    document.body.innerHTML = "";
    localStorage.removeItem("tcrm.admin.table.kol");
    localStorage.removeItem("tcrm.admin.locale");
    vi.mocked(bdTransferApi.createBdTransfer).mockReset();
    vi.mocked(promotionApi.deleteCreator).mockReset();
    setActivePinia(createPinia());
  });

  it("offers the current inviter alongside the three creator fields", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    const wrapper = await mountPage();
    const labels = wrapper.findAll(".list-search .el-form-item__label").map(item => item.text());
    expect(labels).toEqual(["达人ID", "达人名称", "邮箱", "邀请人"]);
    wrapper.unmount();
  });

  it("does not offer or request inviter choices to an own-scoped BD", async () => {
    signIn("STAFF", "OWN", BD);
    vi.mocked(kolApi.listKolInviters).mockClear();
    const wrapper = await mountPage();
    expect(wrapper.find('[data-test="filter-inviter"]').exists()).toBe(false);
    expect(kolApi.listKolInviters).not.toHaveBeenCalled();
    expect(vi.mocked(kolApi.listKols).mock.lastCall?.[0]).not.toHaveProperty("bdUserId");
    wrapper.unmount();
  });

  it("uses the chosen inviter ID across pages, chip removal and reset", async () => {
    signIn("STAFF", "ALL", ["kol:view"]);
    const inviter = { id: "9007199254740995", nickname: "Alex", username: "alex2" };
    vi.mocked(kolApi.listKolInviters).mockResolvedValue([inviter]);
    const wrapper = await mountPage("42");
    const select = wrapper.getComponent(ElSelect);
    select.vm.$emit("visible-change", true);
    await flushPromises();
    expect(kolApi.listKolInviters).toHaveBeenCalled();
    select.vm.$emit("update:modelValue", inviter);
    await element("filter-name").setValue("Alice");
    const filters = wrapper.getComponent({ name: "ListSearch" });
    filters.vm.$emit("search");
    await flushPromises();
    expect(kolApi.listKols).toHaveBeenLastCalledWith(
      expect.objectContaining({ bdUserId: inviter.id, page: 1, name: "Alice" })
    );
    expect(wrapper.get(".list-search__chips").text()).toContain("Alex（alex2）");
    wrapper.getComponent({ name: "DataTable" }).vm.$emit("update:page", 2);
    await flushPromises();
    expect(kolApi.listKols).toHaveBeenLastCalledWith(
      expect.objectContaining({ bdUserId: inviter.id, page: 2 })
    );
    filters.vm.$emit("remove", "inviter");
    await flushPromises();
    expect(vi.mocked(kolApi.listKols).mock.lastCall?.[0]).not.toHaveProperty("bdUserId");
    expect(kolApi.listKols).toHaveBeenLastCalledWith(
      expect.objectContaining({ page: 1, name: "Alice" })
    );
    select.vm.$emit("update:modelValue", inviter);
    filters.vm.$emit("search");
    await flushPromises();
    filters.vm.$emit("reset");
    await flushPromises();
    expect(vi.mocked(kolApi.listKols).mock.lastCall?.[0]).not.toHaveProperty("bdUserId");
    expect(wrapper.find(".list-search__chips").exists()).toBe(false);
    wrapper.unmount();
  });

  it("sends the three 03.02 conditions together as an AND query", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    const wrapper = await mountPage();
    await element("filter-kol-id").setValue("KOL-ASD001");
    wrapper.getComponent({ name: "ListSearch" }).vm.$emit("search");
    await flushPromises();
    expect(kolApi.listKols).toHaveBeenLastCalledWith(
      expect.objectContaining({ kolCode: "KOL-ASD001" })
    );
    await element("filter-name").setValue("Alice");
    await element("filter-email").setValue("alice@example.com");
    wrapper.getComponent({ name: "ListSearch" }).vm.$emit("search");
    await flushPromises();
    // The backend combines the three parameters with AND (2026-10-20 review item 2).
    expect(kolApi.listKols).toHaveBeenLastCalledWith(
      expect.objectContaining({
        kolCode: "KOL-ASD001",
        name: "Alice",
        email: "alice@example.com"
      })
    );
    wrapper.unmount();
  });

  it("renders the creator columns in order without the prepay column", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    const wrapper = await mountPage();
    const headers = wrapper
      .findAll(".el-table__header th .cell")
      .map(item => item.text())
      .filter(Boolean);
    // Owner decision 2026-10-24 (task 59 review): every requirement column shows by default and
    // the table scrolls horizontally inside the card when it overflows. Task 82 removed the
    // prepay amount column; prepay lives in the finance pages now.
    expect(headers).toEqual([
      "达人ID/达人名",
      "Phone/WhatsApp",
      "邮箱",
      "社媒平台/ID",
      "佣金比例",
      "邀请时间",
      "邀请人",
      "审核状态",
      "登录状态",
      "关系状态",
      "操作"
    ]);
    expect(document.body.querySelector('[data-test="kol-prepay-total"]')).toBeNull();
    // The name is plain text, not a link any more.
    const name = element("kol-name");
    expect(name.find("a, button").exists()).toBe(false);
    // The grid retains widths that keep the labels readable; it scrolls inside the table.
    // Element Plus carries each configured width on the corresponding colgroup <col> element.
    const fixed = wrapper
      .findAll(".el-table__header colgroup col")
      .map(col => Number(col.element.getAttribute("width") ?? 0))
      .filter(w => w > 0);
    expect(fixed.length).toBe(11);
    expect(fixed.reduce((sum, width) => sum + width, 0)).toBeGreaterThan(1000);
    wrapper.unmount();
  });

  it("shows the phone, or WhatsApp without a phone, or the dash", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    const wrapper = await mountPage("3", [
      row,
      { ...row, id: "2", phone: null, whatsapp: "+8613900000000" },
      { ...row, id: "3", phone: null, whatsapp: null }
    ]);
    const contacts = new Set(
      [...document.body.querySelectorAll("tr td")]
        .map(td => td.textContent ?? "")
        .filter(text => ["+8613800000000", "+8613900000000", "-"].includes(text))
    );
    // Phone first, WhatsApp only without a phone, the dash when neither.
    expect(contacts.size).toBe(3);
    expect(contacts.has("+8613800000000")).toBe(true);
    expect(contacts.has("+8613900000000")).toBe(true);
    expect(contacts.has("-")).toBe(true);
    wrapper.unmount();
  });

  it("shows the email as copyable text so a long address can be copied", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    const wrapper = await mountPage();
    const emailCell = [...document.body.querySelectorAll("tr td")].find(
      td => td.querySelector('[data-test="value"]')?.textContent === "alice@example.com"
    );
    expect(emailCell).toBeDefined();
    expect(emailCell?.querySelector('[data-test="copy"]')).not.toBeNull();
    wrapper.unmount();
  });

  it("moves review into its status and keeps the commission gate per row", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    const wrapper = await mountPage("3", [
      { ...row, reviewStatus: "PENDING", id: "1" },
      { ...row, id: "2" },
      { ...row, reviewStatus: "APPROVED", id: "3", bdUserId: "1", bdUserName: "Me" }
    ]);
    expect(rowButtons("action-review")).toHaveLength(0);
    expect(document.body.querySelectorAll('[data-test="review-entry"]')).toHaveLength(1);
    // Commission only for an approved creator.
    expect(rowButtons("action-commission").map(item => item.disabled)).toEqual([
      true,
      false,
      false
    ]);
    // The prepay row action is gone (task 82).
    expect(document.body.querySelector('[data-test^="action-prepay"]')).toBeNull();
    wrapper.unmount();
  });

  it("enables the fund entry only with payout-account:review on a creator the BD owns", async () => {
    // Without payout-account:review, a BD cannot open funds on any creator.
    signIn("STAFF", "OWN", BD);
    let wrapper = await mountPage("2", [
      { ...row, id: "1", bdUserId: "1", bdUserName: "Me" },
      { ...row, id: "2", bdUserId: null, bdUserName: null }
    ]);
    expect(rowButtons("action-fund-1").map(item => item.disabled)).toEqual([true]);
    expect(rowButtons("action-fund-2").map(item => item.disabled)).toEqual([true]);
    wrapper.unmount();

    // With the permission, only creators the BD owns are enabled.
    signIn("STAFF", "OWN", [...BD, "payout-account:review"]);
    wrapper = await mountPage("2", [
      { ...row, id: "1", bdUserId: "1", bdUserName: "Me" },
      { ...row, id: "2", bdUserId: "9", bdUserName: "Other" }
    ]);
    expect(rowButtons("action-fund-1").map(item => item.disabled)).toEqual([false]);
    expect(rowButtons("action-fund-2").map(item => item.disabled)).toEqual([true]);
    wrapper.unmount();
  });

  it("keeps relation status read-only for every row", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    const wrapper = await mountPage("3", [
      { ...row, id: "1", displayRelationStatus: "PENDING_PROMOTION", reviewStatus: "APPROVED" },
      { ...row, id: "2", displayRelationStatus: "PROMOTING", relationStatus: "PROMOTING" },
      { ...row, id: "3", displayRelationStatus: "PENDING_UPDATE" }
    ]);
    expect(relationTags()).toHaveLength(3);
    expect(document.body.querySelectorAll(".relation--clickable")).toHaveLength(0);
    wrapper.unmount();
  });

  it("disables everything but profile edit and review for an unbound creator a BD found", async () => {
    signIn("STAFF", "OWN", BD);
    const wrapper = await mountPage("2", [
      { ...row, id: "1", bdUserId: "1", bdUserName: "Me" },
      { ...row, id: "2", bdUserId: null, bdUserName: null }
    ]);
    const disabled = (id: string) => rowButtons(id).map(item => item.disabled);
    const menuDisabled = (id: string, rowId: string) =>
      document.body
        .querySelector(`[data-test="${id}-${rowId}"]`)
        ?.classList.contains("is-disabled");
    expect(disabled("action-edit")).toEqual([false, false]);
    expect(disabled("action-review")).toEqual([]);
    expect(disabled("action-commission")).toEqual([false, true]);
    expect(menuDisabled("action-cleanup", "1")).toBe(false);
    expect(menuDisabled("action-cleanup", "2")).toBe(true);
    expect(rowButtons("action-delete-creator-1")).toHaveLength(0);
    expect(menuDisabled("action-freeze", "1")).toBe(false);
    expect(menuDisabled("action-freeze", "2")).toBe(true);
    wrapper.unmount();
  });

  it("shows the invite button to the super administrator and a qualifying BD only", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    const superWrapper = await mountPage();
    expect(superWrapper.find('[data-test="invite-kol"]').exists()).toBe(true);
    superWrapper.unmount();

    signIn("STAFF", "OWN", ["kol:view", "kol:edit"]);
    const bdWrapper = await mountPage();
    expect(bdWrapper.find('[data-test="invite-kol"]').exists()).toBe(false);
    bdWrapper.unmount();
  });

  it("puts the prepay entry under the invite button for a BD with prepay:apply (序号 17)", async () => {
    signIn("STAFF", "OWN", BD);
    const withoutApply = await mountPage();
    expect(withoutApply.find('[data-test="kol-prepay-apply"]').exists()).toBe(false);
    withoutApply.unmount();

    signIn("STAFF", "OWN", [...BD, "prepay:apply"]);
    const bdWrapper = await mountPage();
    const actions = bdWrapper.find(".kol-page-actions");
    const buttons = actions.findAll("button").map(item => item.text());
    expect(buttons[0]).toContain("邀请达人");
    // 入口在「邀请达人」下方（同一个纵向容器里的第二个按钮）。
    expect(buttons[1]).toContain("申请预付");
    bdWrapper.unmount();
  });

  it("opens the shared prepay dialog from the creator list", async () => {
    signIn("STAFF", "OWN", [...BD, "prepay:apply"]);
    const wrapper = await mountPage();
    await element("kol-prepay-apply").trigger("click");
    await flushPromises();
    expect(document.body.querySelector('[data-test="prepay-apply"]')).not.toBeNull();
    expect(document.body.textContent).toContain("申请预付");
    wrapper.unmount();
  });

  it("opens the invite dialog with the registration QR code and the super-administrator hint", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    vi.mocked(kolApi.getRegisterCode).mockResolvedValue({
      code: "ABCD1234",
      url: "https://kol.example/register?code=ABCD1234"
    });
    const wrapper = await mountPage();
    await element("invite-kol").trigger("click");
    await flushPromises();
    expect(document.body.textContent).toContain("商务专属邀请码");
    expect(document.body.textContent).toContain("ABCD1234");
    expect(element("register-qr-image").attributes("src")).toBe("data:image/png;base64,UVI=");
    // The regenerate action is gone (smoke item 7): the dialog only closes.
    expect(document.body.querySelector('[data-test="rotate-link"]')).toBeNull();
    expect(QRCode.toDataURL).toHaveBeenCalledWith(
      expect.stringContaining("ABCD1234"),
      expect.anything()
    );
    // Super administrator sees only the "not bound to a BD" note (review item 3)…
    expect(element("super-invite-hint").text()).toContain("不绑定商务");
    expect(document.body.textContent).not.toContain("自动归属到你名下");
    wrapper.unmount();

    // …while a qualifying BD sees the auto-assign hint.
    signIn("STAFF", "OWN", BD);
    vi.mocked(kolApi.listKols).mockResolvedValue({ items: [], total: "0", page: 1, size: 20 });
    const bdWrapper = await mountPage();
    await element("invite-kol").trigger("click");
    await flushPromises();
    expect(document.body.textContent).toContain("自动归属到你名下");
    expect(document.body.querySelector('[data-test="super-invite-hint"]')).toBeNull();
    bdWrapper.unmount();
  });

  it("keeps the manage tab for the super administrator only", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    const superWrapper = await mountPage();
    expect(superWrapper.find("#tab-manage").text()).toContain("达人分配");
    superWrapper.unmount();

    signIn("STAFF", "OWN", BD);
    const bdWrapper = await mountPage();
    expect(bdWrapper.find("#tab-manage").exists()).toBe(false);
    bdWrapper.unmount();
  });

  it("submits a transfer of chosen creators from the manage tab", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    vi.mocked(kolApi.listKols).mockResolvedValue({ items: [row], total: "1", page: 1, size: 20 });
    vi.mocked(bdTransferApi.createBdTransfer).mockResolvedValue({
      immediate: 1,
      scheduled: 0,
      skipped: 0
    });
    const success = vi.spyOn(ElMessage, "success").mockImplementation(() => ({}) as never);
    const wrapper = await mountPage();
    await wrapper.get("#tab-manage").trigger("click");
    await flushPromises();
    const manage = wrapper.getComponent({ name: "KolManageTab" });
    manage.vm.$emit("changed");
    await flushPromises();
    expect(document.body.textContent).toContain("转移记录请到 系统管理 → 操作日志 查询");
    expect(success).not.toHaveBeenCalledWith(expect.stringContaining("立即完成"));
    wrapper.unmount();
  });

  it("freezes through the account status endpoint after the confirm", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    vi.mocked(kolApi.updateKolStatus).mockResolvedValue(null);
    vi.spyOn(ElMessageBox, "confirm").mockResolvedValue({ action: "confirm" } as never);
    const success = vi.spyOn(ElMessage, "success").mockImplementation(() => ({}) as never);
    const wrapper = await mountPage();
    await element(`action-freeze-${row.id}`).trigger("click");
    await flushPromises();
    expect(kolApi.updateKolStatus).toHaveBeenCalledWith(row.id, 0);
    expect(success).toHaveBeenCalledWith("达人已冻结");
    wrapper.unmount();
  });

  it("explains disabled row actions in a tooltip", async () => {
    signIn("STAFF", "ALL", []);
    const wrapper = await mountPage();
    const actions = wrapper.findAllComponents(RowActions)[0]!.props("actions") as RowAction[];
    expect(actions.find(action => action.key === "edit")?.tooltip).toBe("无操作权限");
    expect(actions.find(action => action.key === "commission")?.tooltip).toBe("无操作权限");
    wrapper.unmount();
  });

  it("shows the review entry only while pending and opens the shared profile dialog", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    const wrapper = await mountPage("1", [{ ...row, reviewStatus: "PENDING" }]);
    await element("review-entry").trigger("click");
    await flushPromises();
    expect(document.body.textContent).toContain("审核达人 KOL-ASD001");
    // Email and creator ID are read-only text with a copy affordance, not disabled inputs.
    expect(element("profile-email").text()).toContain("alice@example.com");
    expect(document.body.textContent).toContain("KOL-ASD001");
    expect(element("profile-email").find('[data-test="copy"]').exists()).toBe(true);
    wrapper.unmount();
  });

  it("opens a pending creator's basic info in review mode, then saves once approved", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    const wrapper = await mountPage("1", [{ ...row, reviewStatus: "PENDING" }]);
    await element("action-edit").trigger("click");
    await flushPromises();
    // First opening is the approval step (smoke item 11): the title and the primary button say so.
    expect(document.body.textContent).toContain("审核达人 KOL-ASD001");
    expect(element("profile-save").text()).toBe("审核通过");

    // Once the review endpoint succeeds the list reloads with the approved creator.
    vi.mocked(kolApi.listKols).mockResolvedValue({
      items: [{ ...row, reviewStatus: "APPROVED" }],
      total: "1",
      page: 1,
      size: 20
    });
    await element("profile-save").trigger("click");
    await flushPromises();
    expect(kolApi.reviewKol).toHaveBeenCalledWith(
      row.id,
      expect.objectContaining({ name: "Alice" })
    );

    // Reopened after approval the profile is read-only until Edit is pressed (task 156).
    await element("action-edit").trigger("click");
    await flushPromises();
    expect(document.body.querySelector(".kol-profile-dialog .el-dialog__title")?.textContent).toBe(
      "基础资料"
    );
    expect(element("profile-view-name").text()).toBe("Alice");
    expect(element("profile-code").text()).toBe("KOL-ASD001");
    expect(element("profile-edit").text()).toBe("编辑");
    await element("profile-edit").trigger("click");
    await flushPromises();
    expect(element("profile-save").text()).toBe("保存");
    wrapper.unmount();
  });

  it("opens the commission dialog from the approved row", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    const wrapper = await mountPage();
    await element("action-commission").trigger("click");
    await flushPromises();
    const heading = document.body.querySelector(".commission-dialog .creator-config-heading");
    expect(heading?.querySelector(".el-dialog__title")?.textContent).toBe("推广信息");
    expect(heading?.querySelector(".el-tag")?.textContent).toBe(row.kolCode);
    expect(heading?.querySelector(".creator-config-heading-name")?.textContent).toBe(row.name);
    wrapper.unmount();
  });

  it("opens the per-creator cleanup dialog from the row", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    const wrapper = await mountPage();
    expect(element(`action-cleanup-${row.id}`).text()).toContain("剩余7天");
    await element(`action-cleanup-${row.id}`).trigger("click");
    await flushPromises();
    expect(document.body.textContent).toContain("清理配置");
    expect(document.body.textContent).toContain("立即清理");
    expect(document.body.textContent).toContain("保留达人档案、历史业绩和合作记录");
    wrapper.unmount();
  });

  it("shows the settings label when automatic cleanup is off", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    const wrapper = await mountPage("1", [{ ...row, autoCleanupDays: null }]);
    expect(element(`action-cleanup-${row.id}`).text()).toContain("清理配置");
    wrapper.unmount();
  });

  it("shows the settings label instead of a countdown when remaining days are omitted", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    const wrapper = await mountPage();
    vi.mocked(kolApi.getCleanupRemaining).mockResolvedValue({});
    wrapper.getComponent({ name: "ListSearch" }).vm.$emit("search");
    await flushPromises();
    expect(element(`action-cleanup-${row.id}`).text()).toBe("清理配置");
    wrapper.unmount();
  });
});

describe("creator archive delete action (ADR-043)", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
    document.body.innerHTML = "";
    localStorage.removeItem("tcrm.admin.table.kol");
    localStorage.removeItem("tcrm.admin.locale");
    vi.mocked(promotionApi.deleteCreator).mockReset();
    setActivePinia(createPinia());
    i18n.global.locale.value = "zh-CN";
  });

  it("renders the delete button for super admins only", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    const wrapper = await mountPage();
    expect(element(`action-delete-creator-${row.id}`).text()).toContain("删除达人");
    wrapper.unmount();

    signIn("STAFF", "OWN", BD);
    const staffWrapper = await mountPage("1", [{ ...row, bdUserId: "1" }]);
    expect(rowButtons(`action-delete-creator-${row.id}`)).toHaveLength(0);
    staffWrapper.unmount();
  });

  it("validates the exact code in a danger prompt and skips the API on cancel or mismatch", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    const prompt = vi.spyOn(ElMessageBox, "prompt").mockRejectedValue("cancel");
    const wrapper = await mountPage();

    await element(`action-delete-creator-${row.id}`).trigger("click");
    await flushPromises();

    expect(prompt).toHaveBeenCalledTimes(1);
    const options = prompt.mock.calls[0][2] as unknown as {
      inputValidator: (value: string) => boolean | string;
      confirmButtonClass?: string;
    };
    expect(options.inputValidator(row.kolCode)).toBe(true);
    expect(typeof options.inputValidator("WRONG-CODE")).toBe("string");
    expect(options.confirmButtonClass).toContain("el-button--danger");
    expect(promotionApi.deleteCreator).not.toHaveBeenCalled();
    wrapper.unmount();
  });

  it("deletes with the exact code, shows success and reloads the list", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    vi.spyOn(ElMessageBox, "prompt").mockResolvedValue({
      value: row.kolCode,
      action: "confirm"
    } as never);
    vi.mocked(promotionApi.deleteCreator).mockResolvedValue(null);
    const success = vi.spyOn(ElMessage, "success").mockImplementation(() => ({}) as never);
    const wrapper = await mountPage();
    const callsBefore = vi.mocked(kolApi.listKols).mock.calls.length;

    await element(`action-delete-creator-${row.id}`).trigger("click");
    await flushPromises();

    expect(promotionApi.deleteCreator).toHaveBeenCalledTimes(1);
    expect(promotionApi.deleteCreator).toHaveBeenCalledWith(row.id, row.kolCode);
    expect(success).toHaveBeenCalledWith("达人档案已删除");
    expect(vi.mocked(kolApi.listKols).mock.calls.length).toBeGreaterThan(callsBefore);
    wrapper.unmount();
  });

  it("shows an error and no success message when the delete API fails", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    vi.spyOn(ElMessageBox, "prompt").mockResolvedValue({
      value: row.kolCode,
      action: "confirm"
    } as never);
    vi.mocked(promotionApi.deleteCreator).mockRejectedValue(new Error("boom"));
    const success = vi.spyOn(ElMessage, "success").mockImplementation(() => ({}) as never);
    const error = vi.spyOn(ElMessage, "error").mockImplementation(() => ({}) as never);
    const wrapper = await mountPage();

    await element(`action-delete-creator-${row.id}`).trigger("click");
    await flushPromises();

    expect(promotionApi.deleteCreator).toHaveBeenCalledTimes(1);
    expect(error).toHaveBeenCalled();
    expect(success).not.toHaveBeenCalled();
    wrapper.unmount();
  });

  it("submits only once when delete is triggered repeatedly while in flight", async () => {
    signIn("SUPER_ADMIN", "ALL", SUPER);
    vi.spyOn(ElMessageBox, "prompt").mockResolvedValue({
      value: row.kolCode,
      action: "confirm"
    } as never);
    let release!: () => void;
    vi.mocked(promotionApi.deleteCreator).mockImplementation(
      () =>
        new Promise<null>(resolve => {
          release = () => resolve(null);
        })
    );
    vi.spyOn(ElMessage, "success").mockImplementation(() => ({}) as never);
    const wrapper = await mountPage();
    const button = element(`action-delete-creator-${row.id}`);

    void button.trigger("click");
    void button.trigger("click");
    await flushPromises();

    expect(promotionApi.deleteCreator).toHaveBeenCalledTimes(1);
    release();
    await flushPromises();
    expect(promotionApi.deleteCreator).toHaveBeenCalledTimes(1);
    wrapper.unmount();
  });
});
