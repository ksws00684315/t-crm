import { flushPromises, mount } from "@vue/test-utils";
import ElementPlus, { ElSelect } from "element-plus";
import { createPinia, setActivePinia } from "pinia";
import { createMemoryHistory, createRouter } from "vue-router";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { getCreatorOrders, getCreatorOrderSummary, type CreatorOrder } from "@/api/creator";
import { enUS, i18n } from "@/locales";
import { routes } from "@/router/routes";
import { useLocaleStore } from "@/stores/locale";
import type { LocaleId } from "@/utils/locale";
import OrdersPage from "../index.vue";

vi.mock("@/api/creator", () => ({ getCreatorOrders: vi.fn(), getCreatorOrderSummary: vi.fn() }));

const order: CreatorOrder = {
  orderNo: "1234****9012",
  payTime: "2026-10-15T12:00:00Z",
  orderTime: "2026-10-15T10:00:00Z",
  orderStatus: "PAID",
  settlementStatus: "WITHDRAWABLE",
  commissionStatus: "WITHDRAWABLE",
  payAmount: "128.00",
  afterSales: false,
  refundAmount: "8.00",
  items: [
    {
      itemName: "Widget",
      skuName: "Blue / M",
      quantity: 2,
      payAmount: "128.00",
      refundAmount: "8.00",
      rateSnapshot: "0.15",
      commissionAmount: "18.00",
      settlementStatus: "WITHDRAWABLE"
    }
  ]
};

async function mountPage(locale: LocaleId = "en-US") {
  const pinia = createPinia();
  setActivePinia(pinia);
  useLocaleStore().setLocale(locale);
  const router = createRouter({ history: createMemoryHistory(), routes });
  await router.push("/orders");
  const wrapper = mount(OrdersPage, {
    attachTo: document.body,
    global: { plugins: [ElementPlus, i18n, pinia, router] }
  });
  await flushPromises();
  return wrapper;
}

beforeEach(() => {
  localStorage.clear();
  vi.resetAllMocks();
  vi.mocked(getCreatorOrders).mockResolvedValue({ items: [], total: 0, page: 1, size: 20 });
});

describe("creator order details", () => {
  it("shows a single rate when multiple SKUs share it", async () => {
    vi.mocked(getCreatorOrders).mockResolvedValue({
      items: [
        {
          ...order,
          items: [...order.items, { ...order.items[0], skuName: "Red", rateSnapshot: "0.15" }]
        }
      ],
      total: 1,
      page: 1,
      size: 20
    });
    const wrapper = await mountPage();
    expect(wrapper.get('[data-test="order-rates"]').text()).toContain("15.00%");
    wrapper.unmount();
  });
  it("explains a zero commission while the order is in after-sales (task 113)", async () => {
    vi.mocked(getCreatorOrders).mockResolvedValue({
      items: [
        {
          ...order,
          settlementStatus: "NO_COMMISSION",
          afterSales: true,
          items: [
            { ...order.items[0], commissionAmount: "0.00", settlementStatus: "NO_COMMISSION" }
          ]
        }
      ],
      total: 1,
      page: 1,
      size: 20
    });
    const wrapper = await mountPage();
    expect(wrapper.find(".orders-table").text()).toContain("¥0.00");
    expect(wrapper.get('[data-test="order-after-sales"]').text()).toBe("After-sales");
    wrapper.unmount();
  });
  it("shows no after-sales tag once the refund concludes", async () => {
    vi.mocked(getCreatorOrders).mockResolvedValue({
      items: [{ ...order, afterSales: false }],
      total: 1,
      page: 1,
      size: 20
    });
    const wrapper = await mountPage();
    expect(wrapper.find('[data-test="order-after-sales"]').exists()).toBe(false);
    wrapper.unmount();
  });
  it("keeps each SKU on its own row and shows the order payment once", async () => {
    vi.mocked(getCreatorOrders).mockResolvedValue({
      items: [
        {
          ...order,
          items: [
            { ...order.items[0], commissionAmount: "0.10" },
            { ...order.items[0], skuName: "Red", commissionAmount: "0.20" }
          ]
        }
      ],
      total: 1,
      page: 1,
      size: 20
    });
    const wrapper = await mountPage();
    const table = wrapper.get(".orders-table");
    const rows = table.findAll(".order-group-item");
    expect(rows).toHaveLength(2);
    expect(table.text().match(/¥0\.30/g)).toHaveLength(1);
    expect(table.text().match(/¥128\.00/g)).toHaveLength(1);
    expect(table.findAll('[data-test="order-commission-status"]').map(tag => tag.text())).toEqual([
      "Available to withdraw"
    ]);
    expect(table.get(".order-group-header td").attributes("colspan")).toBe("6");
    wrapper.unmount();
  });

  it("requests the latest 30 local dates and shows the empty state", async () => {
    const wrapper = await mountPage();
    expect(getCreatorOrders).toHaveBeenCalledWith(
      expect.objectContaining({
        page: 1,
        size: 20,
        orderFrom: expect.any(String),
        orderTo: expect.any(String)
      })
    );
    expect(wrapper.text()).toContain("No orders yet");
    wrapper.unmount();
  });

  it("shows the requested headers and displays order time in the blue band", async () => {
    vi.mocked(getCreatorOrders).mockResolvedValue({ items: [order], total: 1, page: 1, size: 20 });
    const wrapper = await mountPage("zh-CN");
    const table = wrapper.get(".orders-table");
    expect(table.findAll("th").map(th => th.text())).toEqual([
      "商品信息",
      "件数",
      "订单状态",
      "支付金额",
      "预估佣金",
      "佣金状态"
    ]);
    const band = table.get('[data-test="order-band"]');
    for (const text of ["订单号", "1234****9012", "下单时间", "佣金比例", "15.00%"]) {
      expect(band.text()).toContain(text);
    }
    expect(table.text()).toContain("已支付");
    expect(wrapper.get(".order-cards").text()).toContain("Widget");
    wrapper.unmount();
  });

  it("shows the order paid amount with no freight note (task 112)", async () => {
    vi.mocked(getCreatorOrders).mockResolvedValue({
      items: [order, order],
      total: 2,
      page: 1,
      size: 20
    });
    const wrapper = await mountPage();
    // The amount is the order paid amount, freight included, so the old note is gone.
    expect(wrapper.find('[data-test="orders-amount-note"]').exists()).toBe(false);
    expect(wrapper.find(".amount-note").exists()).toBe(false);
    expect(wrapper.find(".orders-table").text()).toContain("Paid Amount");
    expect(wrapper.find(".orders-table").text()).toContain("Estimated Commission");
    wrapper.unmount();
  });

  it("hides the empty copy and the pager when loading fails", async () => {
    vi.mocked(getCreatorOrders).mockRejectedValue(new Error("network"));
    const wrapper = await mountPage();
    expect(wrapper.text()).toContain(enUS.orders.loadFailed);
    expect(wrapper.text()).not.toContain(enUS.orders.empty);
    expect(wrapper.find(".data-table__empty").exists()).toBe(false);
    expect(wrapper.find(".data-table__pager").exists()).toBe(false);
    expect(wrapper.find(".orders-pager").exists()).toBe(false);
  });

  it("uses order status filters and sends them only after search", async () => {
    const wrapper = await mountPage();
    const statusSelect = wrapper
      .findAllComponents(ElSelect)
      .find(select => select.props("placeholder") === "All statuses");
    await statusSelect?.setValue("SHIPPED");
    await flushPromises();
    expect(getCreatorOrders).toHaveBeenCalledTimes(1);
    await wrapper.get('[data-test="search"]').trigger("click");
    await flushPromises();
    expect(getCreatorOrders).toHaveBeenLastCalledWith(
      expect.objectContaining({ orderStatus: "SHIPPED", page: 1 })
    );
    await wrapper.get('[data-test="reset"]').trigger("click");
    await flushPromises();
    expect(vi.mocked(getCreatorOrders).mock.lastCall?.[0]).not.toHaveProperty("orderStatus");
    wrapper.unmount();
  });

  it("includes order number and product name in the applied query", async () => {
    const wrapper = await mountPage();
    await wrapper.get('[data-test="orders-order-no"]').setValue("ORDER-9");
    await wrapper.get('[data-test="orders-product-name"]').setValue("Widget");
    await wrapper.get('[data-test="search"]').trigger("click");
    await flushPromises();
    expect(getCreatorOrders).toHaveBeenLastCalledWith(
      expect.objectContaining({ orderNo: "ORDER-9", productName: "Widget" })
    );
    wrapper.unmount();
  });
});

it("does not fetch or render the removed sales summary", async () => {
  const wrapper = await mountPage();
  expect(getCreatorOrderSummary).not.toHaveBeenCalled();
  expect(wrapper.find('[data-test="orders-summary"]').exists()).toBe(false);
  wrapper.unmount();
});
