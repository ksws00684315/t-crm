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
