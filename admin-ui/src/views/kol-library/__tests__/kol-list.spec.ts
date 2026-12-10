import { DOMWrapper, flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import ElementPlus, { ElMessage } from "element-plus";
import { createPinia, setActivePinia } from "pinia";
import { createMemoryHistory, createRouter } from "vue-router";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import * as libraryApi from "@/api/kol-library/kol";
import type { LibraryKolVO } from "@/api/kol-library/kol";
import type { CompanyEdition, Role } from "@/api/types";
import { i18n } from "@/locales";
import { routes } from "@/router/routes";
import { useTabsStore } from "@/stores/tabs";
import { useUserStore } from "@/stores/user";
import LibraryKolListPage from "../kol-list/index.vue";

vi.mock("@/api/kol-library/kol");

const row: LibraryKolVO = {
  id: "11",
  platform: "TIKTOK",
  kolUsername: "beautybyamy",
  displayName: "Beauty by Amy",
  followers: "1234567",
  countryCode: "US",
  categories: ["BEAUTY_PERSONAL_CARE", "HOME_DAILY"],
  grade: "A",
  outreachStatus: "REPLIED",
  sampleStatus: "SHIPPED",
  engagementRate: "8.40",
  followUpOwner: "Amy BD"
};

let staffPermissions = ["kol-library:view"];

function signIn(edition: CompanyEdition, role: Role = "SUPER_ADMIN") {
  const user = {
    id: "1",
    username: "me",
    nickname: "Me",
    email: null,
    role,
    postTemplate: null,
    permissions: role === "STAFF" ? staffPermissions : [],
    dataScope: "ALL" as const,
    tenantId: "9",
    tenantName: "B 公司",
    edition,
    status: 1 as const,
    lastLoginTime: null,
    createTime: "2026-10-01T00:00:00Z"
  };
  useUserStore().user = user;
}

async function mountPage(
  edition: CompanyEdition = "KOL_LIBRARY",
  role: Role = "SUPER_ADMIN"
): Promise<{ wrapper: VueWrapper; router: ReturnType<typeof createRouter> }> {
  signIn(edition, role);
  const router = createRouter({ history: createMemoryHistory(), routes });
  await router.push("/kol-library/kols");
  const wrapper = mount(LibraryKolListPage, {
    global: { plugins: [ElementPlus, i18n, router], stubs: { DataTable: false } }
  });
  await flushPromises();
  return { wrapper, router };
}

/** Waits one macrotask: a page-initiated push settles only after the router's async queue. */
async function settle(): Promise<void> {
  await new Promise(resolve => setTimeout(resolve, 0));
  await flushPromises();
}

function headers(wrapper: VueWrapper): string[] {
  return wrapper.findAll(".el-table__header th").map(cell => cell.text());
}

describe("creator library list", () => {
  beforeEach(() => {
    document.body.innerHTML = "";
    localStorage.clear();
    sessionStorage.clear();
    setActivePinia(createPinia());
    vi.mocked(libraryApi.listLibraryKols)
      .mockReset()
      .mockResolvedValue({
        items: [row],
        total: "1",
        page: 1,
        size: 20
      });
    staffPermissions = ["kol-library:view"];
    vi.spyOn(ElMessage, "success").mockImplementation(() => ({}) as never);
    vi.spyOn(ElMessage, "warning").mockImplementation(() => ({}) as never);
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("shows the compact overview columns in order", async () => {
    const { wrapper } = await mountPage();
    expect(headers(wrapper)).toEqual([
      "达人信息",
      "平台 / 站点",
      "粉丝数",
      "互动率",
      "内容类目",
      "建联与寄样状态",
      "分级",
      "负责人",
      "操作"
    ]);
    const text = wrapper.text();
    expect(text).toContain("Beauty by Amy");
    expect(text).toContain("@beautybyamy");
    expect(text).toContain("1,234,567");
    expect(text).toContain("美妆个护");
    expect(text).toContain("已回复");
    expect(text).toContain("已寄出");
    expect(text).toContain("8.40%");
    expect(wrapper.get(".el-table").classes()).toContain("el-table--border");
    expect(wrapper.get(".creator-avatar").text()).toBe("BB");
    expect(wrapper.get(".engagement-value").text()).toBe("8.40%");
    expect(text).toContain("Amy BD");
    expect(text).not.toContain("更新时间");
    wrapper.unmount();
  });

  it("shows a dash for a creator without a tier", async () => {
    vi.mocked(libraryApi.listLibraryKols).mockResolvedValue({
      items: [{ ...row, grade: null }],
      total: "1",
      page: 1,
      size: 20
    });
    const { wrapper } = await mountPage();
    const cells = wrapper.findAll(".el-table__body tr:first-child td").map(cell => cell.text());
    expect(cells[6]).toBe("—");
    wrapper.unmount();
  });

  it("keeps the six filters with their labels", async () => {
    const { wrapper } = await mountPage();
    for (const testId of [
      "library-keyword",
      "library-platform",
      "library-country",
      "library-category",
      "library-outreach-status",
      "library-follow-up-owner"
    ]) {
      expect(wrapper.find(`[data-test="${testId}"]`).exists()).toBe(true);
    }
    const labels = wrapper.findAll(".el-form-item__label").map(label => label.text());
    expect(labels).toEqual(
      expect.arrayContaining(["所属平台", "国家站点", "内容类目", "建联状态", "跟进负责人"])
    );
    wrapper.unmount();
  });

  it("loads with the chosen filters and the chip of each one", async () => {
    const { wrapper } = await mountPage();
    await new DOMWrapper(wrapper.find('[data-test="library-keyword"]').element).setValue(
      "@beautybyamy"
    );
    await new DOMWrapper(wrapper.find('[data-test="library-follow-up-owner"]').element).setValue(
      "Amy"
    );
    const search = wrapper
      .findAllComponents({ name: "ElButton" })
      .find(item => item.attributes("data-test") === "search");
    await search!.trigger("click");
    await flushPromises();
    expect(libraryApi.listLibraryKols).toHaveBeenLastCalledWith(
      expect.objectContaining({
        page: 1,
        keyword: "@beautybyamy",
        followUpOwner: "Amy"
      })
    );
    wrapper.unmount();
  });

  it("shows the nickname as plain text that opens nothing", async () => {
    const { wrapper, router } = await mountPage();
    const name = wrapper.find('[data-test="kol-name"]');
    expect(name.element.tagName).toBe("SPAN");
    expect(name.text()).toBe("Beauty by Amy");
    await name.trigger("click");
    await settle();
    expect(router.currentRoute.value.path).toBe("/kol-library/kols");
    wrapper.unmount();
  });

  it("lists both actions and opens the detail tab once", async () => {
    const { wrapper, router } = await mountPage();
    const tabs = useTabsStore();
    const actions = wrapper
      .find(".el-table__body tr:first-child")
      .findAll('[data-test^="library-"]')
      .map(button => button.text());
    expect(actions).toEqual(["跟进", "查看明细"]);
    expect(wrapper.find('[data-test="library-delete-11"]').exists()).toBe(false);

    await wrapper.find('[data-test="library-view-11"]').trigger("click");
    await vi.waitFor(() => expect(router.currentRoute.value.path).toBe("/kol-library/kols/11"));
    const opened = tabs.tabs.find(tab => tab.path === "/kol-library/kols/11");
    // The tab carries the nickname, not a language key (requirement 1.2.5 ③).
    expect(opened?.titleKey).toBe("详细信息：Beauty by Amy");
    expect(opened?.literalTitle).toBe(true);

    await router.push("/kol-library/kols");
    await wrapper.find('[data-test="library-view-11"]').trigger("click");
    await settle();
    expect(tabs.tabs.filter(tab => tab.path === "/kol-library/kols/11")).toHaveLength(1);
    wrapper.unmount();
  });

  it("requests a new first page for each server sort and clears the sort on the third click", async () => {
    const { wrapper } = await mountPage();
    const followers = wrapper.get(".el-table__header th:nth-child(3) .caret-wrapper");
    const grade = wrapper.get(".el-table__header th:nth-child(7) .caret-wrapper");

    await followers.trigger("click");
    expect(libraryApi.listLibraryKols).toHaveBeenLastCalledWith(
      expect.objectContaining({ page: 1, sortBy: "FOLLOWERS", sortOrder: "ASC" })
    );
    await followers.trigger("click");
    expect(libraryApi.listLibraryKols).toHaveBeenLastCalledWith(
      expect.objectContaining({ page: 1, sortBy: "FOLLOWERS", sortOrder: "DESC" })
    );
    await grade.trigger("click");
    expect(libraryApi.listLibraryKols).toHaveBeenLastCalledWith(
      expect.objectContaining({ page: 1, sortBy: "GRADE", sortOrder: "ASC" })
    );
    await grade.trigger("click");
    expect(libraryApi.listLibraryKols).toHaveBeenLastCalledWith(
      expect.objectContaining({ page: 1, sortBy: "GRADE", sortOrder: "DESC" })
    );
    await grade.trigger("click");
    const request = vi.mocked(libraryApi.listLibraryKols).mock.lastCall?.[0];
    expect(request).not.toHaveProperty("sortBy");
    expect(request).not.toHaveProperty("sortOrder");
    wrapper.unmount();
  });

  it("shows the create button to a library super administrator", async () => {
    const { wrapper } = await mountPage();
    expect(wrapper.find('[data-test="library-create"]').exists()).toBe(true);
    expect(wrapper.find('[data-test="library-edit-11"]').exists()).toBe(false);
    wrapper.unmount();
  });

  it("loads the current follow-up values and reloads results after saving", async () => {
    const detail = {
      ...row,
      sampleStatus: "SHIPPED",
      trackingNo: "SHIP-123",
      followUpRemark: "沟通中"
    } as libraryApi.LibraryKolDetailVO;
    vi.mocked(libraryApi.getLibraryKol).mockResolvedValue(detail);
    vi.mocked(libraryApi.updateLibraryFollowUp).mockResolvedValue(detail);
    const { wrapper } = await mountPage();
    await wrapper.get('[data-test="library-follow-up-11"]').trigger("click");
    await vi.waitFor(() =>
      expect(wrapper.find('[data-test="follow-up-tracking-no"]').exists()).toBe(true)
    );
    expect(libraryApi.getLibraryKol).toHaveBeenCalledWith("11");
    await wrapper.get('[data-test="follow-up-save"]').trigger("click");
    await vi.waitFor(() =>
      expect(libraryApi.updateLibraryFollowUp).toHaveBeenCalledWith(
        "11",
        expect.objectContaining({
          outreachStatus: "REPLIED",
          sampleStatus: "SHIPPED",
          trackingNo: "SHIP-123"
        })
      )
    );
    await vi.waitFor(() => expect(libraryApi.listLibraryKols).toHaveBeenCalledTimes(2));
    wrapper.unmount();
  });

  it("allows follow-up for staff with edit permission", async () => {
    staffPermissions = ["kol-library:view", "kol-library:edit"];
    const { wrapper } = await mountPage("KOL_LIBRARY", "STAFF");
    expect(wrapper.find('[data-test="library-follow-up-11"]').exists()).toBe(true);
    expect(wrapper.find('[data-test="library-view-11"]').exists()).toBe(true);
    wrapper.unmount();
  });

  it("shows only View to a view-only sub-account", async () => {
    const { wrapper } = await mountPage("KOL_LIBRARY", "STAFF");
    expect(wrapper.find('[data-test="library-create"]').exists()).toBe(false);
    expect(wrapper.find('[data-test="library-follow-up-11"]').exists()).toBe(false);
    expect(wrapper.find('[data-test="library-view-11"]').exists()).toBe(true);
    wrapper.unmount();
  });
});
