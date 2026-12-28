import { flushPromises, mount } from "@vue/test-utils";
import ElementPlus from "element-plus";
import { createPinia, setActivePinia } from "pinia";
import { createMemoryHistory, createRouter } from "vue-router";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { analyticsOptions, queryAnalytics, type AnalyticsResult } from "@/api/analytics";
import { i18n } from "@/locales";
import { useUserStore } from "@/stores/user";
import { formatInstant } from "@/utils/format";
import AnalyticsPage from "./AnalyticsPage.vue";
import DashboardFilter from "./DashboardFilter.vue";

vi.mock("@/api/analytics", () => ({
  analyticsOptions: vi.fn(),
  queryAnalytics: vi.fn(),
  exportAnalytics: vi.fn()
}));

const metrics = {
  paidOrderCount: 1,
  units: 2,
  salesAmount: "120.00",
  cohortRefundAmount: "20.00",
  completedRefundAmount: "20.00",
  netSalesAmount: "100.00",
  refundedOrderCount: 1,
  averageOrderAmount: "120.00",
  amountRefundRate: "0.1667",
  periodRefundedOrderRate: "1"
};
const period = { startDate: "2026-11-12", endDate: "2026-11-18" };
const result: AnalyticsResult = {
  meta: {
    period,
    previousPeriod: period,
    filters: {},
    dataScope: "ALL",
    timezone: "Asia/Shanghai",
    updatedAt: null
  },
  summary: { metrics, sellingCount: 1 },
  change: metrics,
  previous: metrics,
  ranking: { items: [], total: 0, page: 1, size: 20 },
  unavailable: [],
  sortBy: "netSalesAmount",
  sortDirection: "desc"
};

describe("AnalyticsPage last refreshed timestamp", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    localStorage.clear();
    setActivePinia(createPinia());
    useUserStore().user = {
      id: "1",
      username: "operator",
      nickname: "Operator",
      email: null,
      role: "SUPER_ADMIN",
      postTemplate: null,
      permissions: [],
      dataScope: "ALL",
      tenantId: "1",
      tenantName: "Default",
      status: 1,
      lastLoginTime: null,
      createTime: "2026-12-01T00:00:00Z"
    };
    i18n.global.locale.value = "zh-CN";
    vi.useFakeTimers({ toFake: ["Date"], now: new Date("2026-12-28T01:00:00Z") });
    vi.mocked(analyticsOptions).mockResolvedValue({ shops: [], creators: [], inviters: [] });
    vi.mocked(queryAnalytics).mockResolvedValue(result);
  });

  afterEach(() => {
    vi.useRealTimers();
  });

  it("records refreshedAt on success, labels Beijing time, keeps it on failure and advances on next success", async () => {
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [{ path: "/income", component: AnalyticsPage }]
    });
    await router.push("/income");
    const wrapper = mount(AnalyticsPage, {
      props: { income: true },
      attachTo: document.body,
      global: { plugins: [ElementPlus, i18n, router] }
    });
    await flushPromises();

    const time = () => wrapper.get('[data-test="analytics-refresh"] time');
    expect(time().attributes("datetime")).toBe("2026-12-28T01:00:00.000Z");
    const labelAt = (iso: string) =>
      i18n.global.t("analytics.lastRefresh", { time: formatInstant(iso, "Asia/Shanghai") });
    expect(time().text()).toContain(labelAt("2026-12-28T01:00:00.000Z"));
    // The left-hand interval label keeps its own Beijing-time scope wording.
    expect(wrapper.get('[data-test="analytics-refresh"] span').text()).toContain(
      i18n.global.t("analytics.beijing")
    );

    vi.setSystemTime("2026-12-28T01:05:00Z");
    vi.mocked(queryAnalytics).mockRejectedValueOnce(new Error("network"));
    wrapper.getComponent(DashboardFilter).vm.$emit("refresh");
    await flushPromises();
    expect(time().attributes("datetime")).toBe("2026-12-28T01:00:00.000Z");
    expect(time().text()).toContain("09:00:00");
    expect(wrapper.find(".el-alert--warning").exists()).toBe(true);

    vi.setSystemTime("2026-12-28T01:10:00Z");
    wrapper.getComponent(DashboardFilter).vm.$emit("refresh");
    await flushPromises();
    expect(time().attributes("datetime")).toBe("2026-12-28T01:10:00.000Z");
    expect(time().text()).toContain("09:10:00");
    expect(wrapper.find(".el-alert--warning").exists()).toBe(false);

    i18n.global.locale.value = "en-US";
    await flushPromises();
    expect(time().text()).toContain(labelAt("2026-12-28T01:10:00.000Z"));
    wrapper.unmount();
  });
});
