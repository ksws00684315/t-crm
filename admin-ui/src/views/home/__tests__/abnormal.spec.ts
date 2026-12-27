import { flushPromises, mount } from "@vue/test-utils";
import ElementPlus from "element-plus";
import { createRouter, createMemoryHistory } from "vue-router";
import { expect, it, vi } from "vitest";
import { i18n } from "@/locales";
import { listOrders } from "@/api/order/order";
import Home from "../index.vue";
const can = vi.hoisted(() => vi.fn());
vi.mock("@/stores/user", () => ({ useUserStore: () => ({ user: { tenantId: "1" }, can }) }));
vi.mock("@/api/order/order", () => ({ listOrders: vi.fn() }));
vi.mock("@/api/workbench", () => ({ getWorkbench: async () => undefined }));
it.each([
  [true, 3],
  [true, 0],
  [false, 3]
] as const)("respects permission %s and count %s", async (allowed, total) => {
  vi.clearAllMocks();
  can.mockReturnValue(allowed);
  vi.mocked(listOrders).mockResolvedValue({ items: [], total: String(total), page: 1, size: 1 });
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: "/order/orders", name: "OrderQuery", component: {} }]
  });
  const page = mount(Home, { global: { plugins: [i18n, ElementPlus, router] } });
  await flushPromises();
  expect(listOrders).toHaveBeenCalledTimes(allowed ? 1 : 0);
  if (allowed) expect(listOrders).toHaveBeenCalledWith({ page: 1, size: 1, abnormal: true });
  const alert = page.find('[data-test="abnormal-alert"]');
  expect(alert.exists()).toBe(allowed && total > 0);
  if (alert.exists()) expect(alert.get("a").attributes("href")).toBe("/order/orders?abnormal=true");
  page.unmount();
});

it("distinguishes an unavailable count from zero, retries and dates the previous count", async () => {
  can.mockReturnValue(true);
  vi.mocked(listOrders)
    .mockRejectedValueOnce(new Error("offline"))
    .mockResolvedValueOnce({ items: [], total: "2", page: 1, size: 1 })
    .mockRejectedValueOnce(new Error("offline"));
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: "/order/orders", name: "OrderQuery", component: {} }]
  });
  const page = mount(Home, { global: { plugins: [i18n, ElementPlus, router] } });
  await flushPromises();
  const warning = '[data-test="abnormal-failed"]';
  expect(page.find(warning).exists()).toBe(true);
  expect(page.find(warning + " time").exists()).toBe(false);
  await page.get(warning + " button").trigger("click");
  await flushPromises();
  expect(page.find(warning).exists()).toBe(false);
  expect(page.get('[data-test="abnormal-alert"]').text()).toContain("2");
  await page.get(".workbench__refresh button").trigger("click");
  await flushPromises();
  expect(page.get(warning + " time").text()).toMatch(/\d\d:\d\d/);
  expect(page.get('[data-test="abnormal-alert"]').text()).toContain("2");
  page.unmount();
});
