import { flushPromises, mount } from "@vue/test-utils";
import ElementPlus, { ElMessageBox } from "element-plus";
import { createPinia, setActivePinia } from "pinia";
import { createMemoryHistory, createRouter } from "vue-router";
import { beforeEach, describe, expect, it, vi } from "vitest";
import * as libraryApi from "@/api/kol-library/kol";
import type { LibraryContentVO, LibraryKolDetailVO } from "@/api/kol-library/kol";
import { i18n } from "@/locales";
import { routes } from "@/router/routes";
import { useTabsStore } from "@/stores/tabs";
import { saveSession } from "@/utils/session";
import LibraryKolDetailPage from "../kol-detail/index.vue";
import LibraryWeeklyDrawer from "../kol-detail/LibraryWeeklyDrawer.vue";
import CopyText from "@/components/CopyText.vue";

vi.mock("@/api/kol-library/kol");

/**
 * Creator detail page loading (requirement 1.2.5 ③): the contents need the profile, so they are
 * requested after it. Started side by side on a fresh page the contents were skipped (the profile
 * was still missing) and the table stayed empty until the tab was mounted again.
 */

const profile: LibraryKolDetailVO = {
  id: "11",
  platform: "TIKTOK",
  kolUsername: "beautybyamy",
  displayName: "Beauty by Amy",
  followers: "128000",
  countryCode: "US",
  categories: ["BEAUTY_PERSONAL_CARE"],
  grade: "A",
  outreachStatus: "EMAIL_SENT",
  followUpOwner: "Amy BD",
  avgViews: "30000",
  engagementRate: "4.20",
  profileUrl: "https://www.tiktok.com/@beautybyamy",
  audienceCountry: "United States",
  audienceAgeRange: "AGE_25_34",
  audienceGender: "MOSTLY_FEMALE",
  contact: null,
  contentQuality: "HIGH",
  salesPotential: "MEDIUM",
  cooperationAttitude: "HIGH",
  tags: [],
  remark: null,
  lastContactDate: null,
  sampleStatus: "SHIPPED",
  trackingNo: "SF123",
  sampleDate: null,
  followUpRemark: "call on friday",
  updateTime: "2026-11-01T00:00:00Z",
  createTime: "2026-10-01T00:00:00Z",
  totals: {
    contentCount: 1,
    clicks: 1200,
    orders: 30,
    gmv: "1000.00",
    totalCost: "205.00",
    roi: "4.88"
  }
};

const content: LibraryContentVO = {
  id: "31",
  publishUrl: "https://www.tiktok.com/@beautybyamy/video/1",
  publishDate: "2026-10-01",
  contentForm: "SHORT_VIDEO",
  clicks: "1200",
  orders: "30",
  gmv: "1000.00",
  sampleType: "GIFT",
  sampleCost: "30.00",
  slotFee: "50.00",
  commissionRate: "12.50",
  estimatedCommission: "125.00",
  totalCost: "205.00",
  actualRoi: "4.88",
  nextAction: "follow up",
  updateTime: "2026-10-02T00:00:00Z"
};

async function mountDetail(role: "SUPER_ADMIN" | "STAFF" = "SUPER_ADMIN") {
  saveSession({
    token: "tok",
    expiresAt: Date.now() + 60_000,
    user: {
      id: "1",
      username: "owner",
      nickname: "Owner",
      email: null,
      role,
      postTemplate: null,
      permissions: role === "STAFF" ? ["kol-library:view", "kol-library:edit"] : [],
      dataScope: "ALL",
      tenantId: "9",
      tenantName: "B 公司",
      edition: "KOL_LIBRARY",
      status: 1,
      lastLoginTime: null,
      createTime: "2026-10-01T00:00:00Z",
      companies: [{ tenantId: "9", tenantName: "B 公司", role, edition: "KOL_LIBRARY" }]
    }
  });
  setActivePinia(createPinia());
  void useTabsStore();
  const router = createRouter({ history: createMemoryHistory(), routes });
  await router.push("/kol-library/kols/11");
  const wrapper = mount(LibraryKolDetailPage, {
    global: { plugins: [ElementPlus, i18n, router] }
  });
  await flushPromises();
  return { wrapper, router };
}

describe("library creator detail", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(libraryApi.getLibraryKol).mockResolvedValue(profile);
    vi.mocked(libraryApi.listLibraryContents).mockResolvedValue([content]);
    vi.mocked(libraryApi.listLibraryFollowUpEvents).mockResolvedValue({
      items: [
        {
          id: "1",
          recordedAt: "2026-12-10T09:00:00Z",
          contactDate: null,
          actor: "Amy",
          outreachStatus: "REPLIED",
          sampleStatus: "SHIPPED",
          remark: "已确认地址"
        }
      ],
      total: "1",
      page: 1,
      size: 20
    });
  });

  it("shows imported fields in their profile groups and uses the original audience age", async () => {
    vi.mocked(libraryApi.getLibraryKol).mockResolvedValue({
      ...profile,
      whatsapp: "+1 555 0100",
      gmail: "demo.creator@example.com",
      videoCount: "1200",
      outreachWhatsapp: "@demo.owner",
      cooperationTerms: "仅寄送试用装",
      contentCode: "DEMO-001",
      audienceAgeRange: null,
      workbookAge: "20-25",
      audienceAgeShare: "55.0000"
    });
    const { wrapper } = await mountDetail();
    for (const value of ["+1 555 0100", "demo.creator@example.com", "1,200", "DEMO-001"]) {
      expect(wrapper.get('[data-test="group-basic"]').text()).toContain(value);
    }
    expect(wrapper.get('[data-test="group-followUp"]').text()).toContain("@demo.owner");
    expect(wrapper.get('[data-test="group-followUp"]').text()).toContain("仅寄送试用装");
    expect(wrapper.get('[data-test="group-audience"]').text()).toContain("20-25（55%）");
    expect(wrapper.text().split("20-25（55%）")).toHaveLength(3);
    wrapper.unmount();
  });

  it("copies the unique kolUsername from the weekly drawer header instead of the nickname", async () => {
    vi.mocked(libraryApi.listLibraryWeeklyData).mockResolvedValue([]);
    const wrapper = mount(LibraryWeeklyDrawer, {
      props: { modelValue: true, creator: profile, content, canEdit: false },
      global: { plugins: [ElementPlus, i18n] },
      attachTo: document.body
    });
    await flushPromises();
    const heading = document.body.querySelector(".el-drawer__header .detail-heading");
    expect(heading).not.toBeNull();
    const copy = wrapper.findAllComponents(CopyText).at(0);
    expect(copy?.props("value")).toBe("beautybyamy");
    expect(heading!.textContent).toContain("beautybyamy");
    expect(heading!.textContent).not.toContain("Beauty by Amy");
    wrapper.unmount();
    document.body.replaceChildren();
  });

  it("loads the contents after the profile, so the table is filled on a fresh page", async () => {
    const { wrapper } = await mountDetail();
    expect(libraryApi.getLibraryKol).toHaveBeenCalledWith("11");
    expect(libraryApi.listLibraryFollowUpEvents).toHaveBeenCalledWith("11", 1);
    expect(wrapper.get(".follow-up-timeline").text()).toContain("已确认地址");
    expect(wrapper.get('[data-test="group-shipping"]').text()).toContain("寄样单号");
    expect(wrapper.get('[data-test="detail-quality"]').text()).toContain("内容质量");

    // Without waiting for the profile the contents were skipped and never asked for again.
    expect(libraryApi.listLibraryContents).toHaveBeenCalledWith("11");
    wrapper.unmount();
  });

  it("shows the follow-up remark and hides deletion from a staff editor", async () => {
    const { wrapper } = await mountDetail("STAFF");
    const text = wrapper.text();
    expect(text).toContain("跟进备注");
    expect(text).toContain("call on friday");
    expect(text).not.toContain("合作阶段");
    expect(wrapper.find('[data-test="detail-delete"]').exists()).toBe(false);
    wrapper.unmount();
  });

  it("deletes from the detail header, closes both creator tabs and refreshes the list", async () => {
    vi.mocked(libraryApi.deleteLibraryKol).mockResolvedValue(null);
    const confirm = vi.spyOn(ElMessageBox, "confirm").mockResolvedValue("confirm" as never);
    const { wrapper, router } = await mountDetail();
    const tabs = useTabsStore();
    for (const path of ["/kol-library/kols", "/kol-library/kols/11", "/kol-library/kols/11/edit"]) {
      tabs.open({ path, titleKey: path, literalTitle: true, affix: false, componentName: "X" });
    }
    const refresh = vi.spyOn(tabs, "refresh");
    const button = wrapper.get('[data-test="detail-delete"]');
    expect(button.text()).toBe("删除达人");
    await button.trigger("click");
    await vi.waitFor(() => expect(router.currentRoute.value.path).toBe("/kol-library/kols"));
    expect(libraryApi.deleteLibraryKol).toHaveBeenCalledWith("11");
    expect(confirm.mock.calls[0][0]).toContain("Beauty by Amy");
    expect(tabs.tabs.map(tab => tab.path)).toEqual(["/kol-library/kols"]);
    expect(refresh).toHaveBeenCalledWith("/kol-library/kols");
    confirm.mockRestore();
    wrapper.unmount();
  });

  it("edits the follow-up remark in the follow-up dialog", async () => {
    vi.mocked(libraryApi.updateLibraryFollowUp).mockResolvedValue(profile);
    const { wrapper } = await mountDetail();
    await wrapper.find('[data-test="detail-follow-up"]').trigger("click");
    await flushPromises();
    const remark = wrapper.find<HTMLTextAreaElement>('textarea[data-test="follow-up-remark"]');
    expect(remark.element.value).toBe("call on friday");
    await remark.setValue("ship next week");
    await wrapper.find('[data-test="follow-up-save"]').trigger("click");
    await vi.waitFor(() => expect(libraryApi.updateLibraryFollowUp).toHaveBeenCalled());
    expect(vi.mocked(libraryApi.updateLibraryFollowUp).mock.calls[0][1]).toEqual(
      expect.objectContaining({ followUpRemark: "ship next week" })
    );
    wrapper.unmount();
  });
});
