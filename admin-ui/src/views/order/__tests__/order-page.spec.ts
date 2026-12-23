import { DOMWrapper, flushPromises, mount } from "@vue/test-utils";
import ElementPlus, { ElDatePicker, ElSelect } from "element-plus";
import { createPinia, setActivePinia } from "pinia";
import { createMemoryHistory, createRouter, type Router } from "vue-router";
import { beforeEach, describe, expect, it, vi } from "vitest";
import * as orderApi from "@/api/order/order";
import type { OrderDetailVO, OrderVO, Role } from "@/api/types";
import { i18n } from "@/locales";
import { routes } from "@/router/routes";
import { useUserStore } from "@/stores/user";
import { notifyError } from "@/utils/notify";
import OrderListPage from "../index.vue";

vi.mock("@/api/order/order");
vi.mock("@/utils/notify", () => ({ notifyError: vi.fn() }));

/**
 * The order list uses order-level pagination with a shared order band and one line per product.
 */
const attributed: OrderVO = {
  id: "101",
  shopId: "1",
  shopName: "t40 Shop",
  shopCode: "S001",
  weidianOrderId: "2026102100001",
  kolId: "201",
  kolCode: "KOL-ZS01",
  kolName: "Zoe",
  bdUserId: null,
  bdUserName: null,
  orderStatus: "PAID",
  attributionStatus: "ATTRIBUTED",
  orderTime: "2026-10-20T10:00:00Z",
  payTime: "2026-10-20T10:01:00Z",
  totalAmount: "125.00",
  payAmount: "120.00",
  refundAmount: "20.00",
  items: [],
  channel: "WEIDIAN",
  refundStatus: "PARTIAL_SUCCESS",
  freight: "5.00",
  createTime: "2026-10-20T10:00:05Z"
};

const unattributed: OrderVO = {
  ...attributed,
  id: "102",
  weidianOrderId: "2026102100002",
  kolId: null,
  kolCode: null,
  kolName: null,
  attributionStatus: "UNMATCHED",
  refundStatus: "NONE",
  refundAmount: "0.00"
};

/** A child order created by task 186's split: carries the family columns. */
const splitChild: OrderVO = {
  ...attributed,
  id: "104",
  weidianOrderId: "2026102100001-2",
  attributionStatus: "ATTRIBUTED",
  refundStatus: "NONE",
  refundAmount: "0.00",
  parentOrderId: "101",
  splitSeq: 2
};

const detail: OrderDetailVO = {
  id: "101",
  orderNo: "2026102100001",
  channel: "WEIDIAN",
  shopId: "1",
  shopName: "t40 Shop",
  shopCode: "S001",
  merchantNo: "wd-merchant-1",
  kolId: "201",
  kolName: "Zoe",
  kolCode: "KOL-ZS01",
  orderStatus: "PAID",
  refundStatus: "PARTIAL_SUCCESS",
  attributionStatus: "ATTRIBUTED",
  source: "API",
  orderTime: "2026-10-20T10:00:00Z",
  payTime: "2026-10-20T10:01:00Z",
  lastSyncTime: "2026-10-20T11:00:00Z",
  createTime: "2026-10-20T10:00:05Z",
  itemAmount: "115.00",
  payAmount: "120.00",
  freight: "5.00",
  orderAmount: "120.00",
  discount: "0.00",
  refundAmount: "20.00",
  netReceived: "100.00",
  commission: null,
  items: [
    {
      id: "301",
      imageUrl: null,
      itemName: "t40 Item",
      weidianItemId: "9001",
      skuName: "Blue / L",
      kolId: "201",
      kolName: "Zoe",
      kolCode: "KOL-ZS01",
      quantity: 2,
      unitPrice: "60.00",
      totalAmount: "120.00",
      payAmount: "120.00",
      refundAmount: "20.00",
      status: "REFUNDED"
    }
  ]
};

function signIn(role: Role, permissions: string[]) {
  useUserStore().user = {
    id: "1",
    username: "me",
    nickname: "Me",
    email: null,
    role,
    postTemplate: null,
    permissions,
    dataScope: "ALL",
    tenantId: "1",
    tenantName: "默认公司",
    status: 1,
    lastLoginTime: null,
    createTime: "2026-10-01T00:00:00Z"
  };
}

async function mountPage() {
  const router = createRouter({ history: createMemoryHistory(), routes });
  await router.push("/order/orders");
  const wrapper = mount(OrderListPage, {
    global: { plugins: [ElementPlus, i18n, router] },
    attachTo: document.body
  });
  await flushPromises();
  mountedRouter = router;
  return wrapper;
}

/** The router of the most recent mount, for tests that follow a navigation (R-17). */
let mountedRouter: Router | undefined;

function element(testId: string): DOMWrapper<Element> {
  const matches = [...document.body.querySelectorAll(`[data-test="${testId}"]`)];
  const el = matches.find(item => item.closest("tr") !== null) ?? matches[0];
  if (!el) throw new Error(`missing ${testId}`);
  return new DOMWrapper(el);
}

function rowButtons(id: string): HTMLButtonElement[] {
  return [...document.body.querySelectorAll<HTMLButtonElement>(`[data-test="${id}"]`)].filter(
    item => item.closest("tr") !== null
  );
}

function refundTags(): HTMLElement[] {
  return [...document.body.querySelectorAll<HTMLElement>('[data-test="refund-status"]')].filter(
    item => item.closest("tr") !== null
  );
}

const MANAGER = ["order:view", "order:manage", "kol:view"];

describe("order list page (task 40)", () => {
  beforeEach(() => {
    document.body.innerHTML = "";
    localStorage.clear();
    vi.mocked(orderApi.listOrders).mockReset();
    vi.mocked(orderApi.listSyncStates).mockReset();
    vi.mocked(orderApi.getOrder).mockReset();
    vi.mocked(notifyError).mockClear();
    setActivePinia(createPinia());
    vi.mocked(orderApi.listOrders).mockResolvedValue({
      items: [attributed, unattributed],
      total: "2",
      page: 1,
      size: 20
    });
    vi.mocked(orderApi.listSyncStates).mockResolvedValue([
      { shopId: "1", shopName: "t40 Shop", enabled: true, authorized: true }
    ]);
  });

  it("applies the workbench alert on an existing order tab", async () => {
    const page = await mountPage();
    await mountedRouter!.push("/order/orders?abnormal=true");
    await flushPromises();
    expect(vi.mocked(orderApi.listOrders).mock.lastCall?.[0]).toMatchObject({
      page: 1,
      abnormal: true
    });
    page.unmount();
  });

  it("renders the five requested filters and grouped product table", async () => {
    signIn("SUPER_ADMIN", MANAGER);
    const wrapper = await mountPage();
    const labels = wrapper.findAll("th").map(item => item.text());
    for (const header of ["商品信息", "达人", "件数", "订单状态", "支付金额", "操作"]) {
      expect(labels).toContain(header);
    }
    expect(refundTags().map(tag => tag.textContent)).toEqual(["部分退款成功"]);
    expect(wrapper.find('[data-test="filter-order-no"]').exists()).toBe(true);
    expect(wrapper.find('[data-test="filter-shop"]').exists()).toBe(true);
    expect(wrapper.find('[data-test="filter-kol-keyword"]').exists()).toBe(true);
    expect(wrapper.find('[data-test="filter-order-status"]').exists()).toBe(true);
    // Task 70 B01-B04: the order-time picker and every status option are live.
    const picker = wrapper.findComponent(ElDatePicker);
    expect(picker.exists()).toBe(true);
    expect(picker.props("disabled")).toBeFalsy();
    const options = wrapper.findAllComponents({ name: "ElOption" });
    for (const status of ["REFUNDING", "REFUND_SUCCESS", "ABNORMAL"]) {
      const option = options.find(item => item.props("value") === status);
      expect(option, `option ${status} rendered`).toBeTruthy();
      expect(option?.props("disabled")).toBeFalsy();
    }
    // The order band keeps the order number, platform creation time, and shop together.
    expect(wrapper.findAll(".order-group-header")).toHaveLength(2);
    expect(wrapper.text()).toContain("t40 Shop（S001）");
    wrapper.unmount();
  });

  it("sends only supported order, shop, creator-code and status filters", async () => {
    signIn("SUPER_ADMIN", MANAGER);
    const wrapper = await mountPage();
    await element("filter-order-no").setValue("2026102100001");
    const channelSelect = wrapper
      .findAllComponents(ElSelect)
      .find(select => select.attributes("data-test") === "filter-shop");
    channelSelect?.vm.$emit("update:modelValue", "1");
    await element("filter-kol-keyword").setValue("Zoe");
    const statusSelect = wrapper
      .findAllComponents(ElSelect)
      .find(select => select.attributes("data-test") === "filter-order-status");
    statusSelect?.vm.$emit("update:modelValue", "PAID");
    await flushPromises();
    element("search").trigger("click");
    await flushPromises();
    expect(vi.mocked(orderApi.listOrders).mock.lastCall?.[0]).toMatchObject({
      orderNo: "2026102100001",
      shopId: "1",
      kolKeyword: "Zoe",
      orderStatus: "PAID"
    });
    wrapper.unmount();
  });

  it("maps refund and abnormal statuses onto their own query params (task 70)", async () => {
    signIn("SUPER_ADMIN", MANAGER);
    const wrapper = await mountPage();
    const statusSelect = wrapper
      .findAllComponents(ElSelect)
      .find(select => select.attributes("data-test") === "filter-order-status");
    const cases = [
      ["REFUNDING", "REFUNDING"],
      ["REFUND_SUCCESS", "REFUNDED"]
    ] as const;
    for (const [picked, refundState] of cases) {
      statusSelect?.vm.$emit("update:modelValue", picked);
      await flushPromises();
      element("search").trigger("click");
      await flushPromises();
      const params = vi.mocked(orderApi.listOrders).mock.lastCall?.[0];
      expect(params?.refundState).toBe(refundState);
      expect(params?.abnormal).toBeUndefined();
      expect(params?.orderStatus).toBeUndefined();
    }
    statusSelect?.vm.$emit("update:modelValue", "ABNORMAL");
    await flushPromises();
    element("search").trigger("click");
    await flushPromises();
    const abnormal = vi.mocked(orderApi.listOrders).mock.lastCall?.[0];
    expect(abnormal?.abnormal).toBe(true);
    expect(abnormal?.refundState).toBeUndefined();
    expect(abnormal?.orderStatus).toBeUndefined();
    // A standard status keeps using orderStatus.
    statusSelect?.vm.$emit("update:modelValue", "CLOSED");
    await flushPromises();
    element("search").trigger("click");
    await flushPromises();
    const standard = vi.mocked(orderApi.listOrders).mock.lastCall?.[0];
    expect(standard?.orderStatus).toBe("CLOSED");
    expect(standard?.refundState).toBeUndefined();
    expect(standard?.abnormal).toBeUndefined();
    wrapper.unmount();
  });

  it("sends the picked platform order-time window as UTC bounds (task 70 B01)", async () => {
    signIn("SUPER_ADMIN", MANAGER);
    const wrapper = await mountPage();
    const picker = wrapper.findComponent(ElDatePicker);
    picker.vm.$emit("update:modelValue", ["2026-10-16", "2026-10-16"]);
    await flushPromises();
    element("search").trigger("click");
    await flushPromises();
    expect(vi.mocked(orderApi.listOrders).mock.lastCall?.[0]).toMatchObject({
      orderTimeFrom: "2026-10-15T16:00:00.000Z",
      orderTimeTo: "2026-10-16T16:00:00.000Z"
    });
    wrapper.unmount();
  });

  it("opens a right-side order drawer with grouped products and currency codes", async () => {
    signIn("SUPER_ADMIN", MANAGER);
    vi.mocked(orderApi.getOrder).mockResolvedValue(detail);
    const wrapper = await mountPage();
    rowButtons("action-view")[0].click();
    await flushPromises();
    expect(vi.mocked(orderApi.getOrder)).toHaveBeenCalledWith("101");
    const dialog = document.body.querySelector(".order-detail-drawer");
    expect(dialog?.querySelector('[data-test="order-detail"]')).not.toBeNull();
    const dialogText = dialog?.textContent ?? "";
    for (const expected of ["wd-merchant-1", "¥115.00", "¥60.00", "Blue / L"]) {
      expect(dialogText).toContain(expected);
    }
    expect(dialog?.classList.contains("rtl")).toBe(true);
    const productHeaders = [...(dialog?.querySelectorAll("thead th") ?? [])].map(item =>
      item.textContent?.trim()
    );
    expect(productHeaders).toEqual([
      "商品名/ID",
      "SKU",
      "达人名/ID",
      "单价",
      "件数",
      "商品总价",
      "状态"
    ]);
    const basicLabels = [
      ...(dialog?.querySelectorAll('[data-test="order-detail"] .el-descriptions__label') ?? [])
    ].map(item => item.textContent?.trim());
    expect(basicLabels).toEqual([
      "订单号",
      "渠道",
      "店铺名",
      "店铺ID",
      "订单状态",
      "退款状态",
      "下单时间",
      "支付时间"
    ]);
    expect(element("filter-order-status").element.closest('[data-test="search-more"]')).toBeNull();
    expect(dialog?.querySelector(".el-dialog__body")?.getAttribute("style") ?? "").not.toContain(
      "overflow-x: scroll"
    );
    wrapper.unmount();
  });

  it("shows the order-level amounts and the commission items in the drawer (task 112)", async () => {
    signIn("SUPER_ADMIN", MANAGER);
    vi.mocked(orderApi.getOrder).mockResolvedValue({
      ...detail,
      commission: {
        commissionableAmount: null,
        settlementAmount: "92.50",
        rates: ["0.1000", "0.1500"],
        estimatedCommission: null,
        afterSales: false
      }
    });
    const wrapper = await mountPage();
    rowButtons("action-view")[0].click();
    await flushPromises();
    const block = document.body.querySelector('.order-detail-drawer [data-test="order-amounts"]');
    const labels = [...(block?.querySelectorAll(".el-descriptions__label") ?? [])].map(item =>
      item.textContent?.trim()
    );
    expect(labels).toEqual([
      "商品总价",
      "销量",
      "运费",
      "订单金额",
      "优惠",
      "支付金额",
      "退款金额",
      "订单实收",
      "计佣金额",
      "结算金额",
      "佣金比例",
      "预估佣金"
    ]);
    const text = block?.textContent ?? "";
    expect(text).toContain("¥100.00");
    expect(text).toContain("¥92.50");
    // Unverified commission reads 待核实; different line rates are all listed.
    expect(block?.querySelector('[data-test="order-amounts-commissionable"]')?.textContent).toBe(
      "待核实"
    );
    expect(block?.querySelector('[data-test="order-amounts-rate"]')?.textContent).toBe("10%、15%");
    wrapper.unmount();
  });

  it("blanks the goods-based amounts without a unit price and hides commission without permission (task 112)", async () => {
    signIn("STAFF", ["order:view"]);
    vi.mocked(orderApi.getOrder).mockResolvedValue({
      ...detail,
      itemAmount: null,
      orderAmount: null,
      discount: null,
      items: detail.items.map(item => ({ ...item, unitPrice: null, totalAmount: null }))
    });
    const wrapper = await mountPage();
    rowButtons("action-view")[0].click();
    await flushPromises();
    const dialog = document.body.querySelector(".order-detail-drawer");
    const block = dialog?.querySelector('[data-test="order-amounts"]');
    const text = block?.textContent ?? "";
    expect(text).toContain("缺失历史售价");
    expect(text).toContain("¥120.00");
    expect(block?.querySelectorAll('[data-test="order-amounts-commission-hidden"]')).toHaveLength(
      1
    );
    expect(text).toContain("无权限查看佣金");
    expect(dialog?.querySelector(".drawer-products tbody")?.textContent).toContain("缺失历史售价");
    wrapper.unmount();
  });

  it("renders per-line creator identity and images from the list response (task 71)", async () => {
    signIn("SUPER_ADMIN", MANAGER);
    const multi = {
      ...attributed,
      items: [
        {
          id: "301",
          subOrderId: null,
          weidianItemId: "9001",
          skuId: null,
          itemName: "First product",
          skuName: null,
          quantity: 1,
          payAmount: "30.00",
          refundAmount: null,
          kolId: "201",
          kolCode: "KOL-ZS01",
          kolName: "Zoe",
          productId: "401",
          kolItemId: null,
          attributionType: 1,
          manualReason: null,
          imageUrl: "https://img.example/first.png"
        },
        {
          id: "302",
          subOrderId: null,
          weidianItemId: "9002",
          skuId: null,
          itemName: "Second product",
          skuName: null,
          quantity: 2,
          payAmount: "90.00",
          refundAmount: null,
          kolId: "202",
          kolCode: "KOL-XH02",
          // A line whose creator has no stored name renders just the code, never a fake name.
          kolName: null,
          productId: "402",
          kolItemId: null,
          attributionType: 1,
          manualReason: null,
          imageUrl: null
        },
        {
          id: "303",
          subOrderId: null,
          weidianItemId: "9003",
          skuId: null,
          itemName: "Third product",
          skuName: null,
          quantity: 1,
          payAmount: "10.00",
          refundAmount: null,
          kolId: null,
          kolCode: null,
          kolName: null,
          productId: "403",
          kolItemId: null,
          attributionType: 3,
          manualReason: null,
          imageUrl: null
        }
      ]
    } satisfies OrderVO;
    vi.mocked(orderApi.listOrders).mockResolvedValue({
      items: [multi],
      total: "1",
      page: 1,
      size: 20
    });
    const wrapper = await mountPage();

    // el-table keeps one measurement copy of the cell in .hidden-columns; count only real rows.
    const inRows = (selector: string) =>
      [...document.body.querySelectorAll(selector)].filter(el => el.closest("tr") !== null);
    const images = inRows('[data-test="order-item-image"]');
    expect(images).toHaveLength(1);
    expect(images[0]?.querySelector("img")?.getAttribute("src")).toBe(
      "https://img.example/first.png"
    );
    // Lines without an image keep the shared placeholder, not a broken or fake one.
    expect(inRows('[data-test="order-item-image-missing"]')).toHaveLength(2);
    expect(wrapper.text()).toContain("暂无图片");

    const names = inRows('[data-test="identity-name"]')
      .map(el => el.textContent?.trim())
      .filter(Boolean);
    expect(names).toEqual(["Zoe", "-"]);
    const codes = inRows('[data-test="identity-code"]')
      .map(el => el.textContent?.trim())
      .filter(Boolean);
    expect(codes).toEqual(["KOL-ZS01", "KOL-XH02"]);
    // The unattributed line shows the empty marker instead of an identity block.
    expect(inRows('[data-test="order-item-kol-empty"]')).toHaveLength(1);
    wrapper.unmount();
  });

  it("uses order pagination while rendering each product as its own row", async () => {
    signIn("SUPER_ADMIN", MANAGER);
    const multi = {
      ...attributed,
      items: [
        {
          id: "301",
          subOrderId: null,
          weidianItemId: "9001",
          skuId: null,
          itemName: "First product",
          skuName: null,
          quantity: 1,
          payAmount: "30.00",
          refundAmount: null,
          kolId: "201",
          kolCode: "KOL-ZS01",
          kolName: "Zoe",
          productId: null,
          kolItemId: null,
          attributionType: 1,
          manualReason: null,
          imageUrl: null
        },
        {
          id: "302",
          subOrderId: null,
          weidianItemId: "9002",
          skuId: null,
          itemName: "Second product",
          skuName: null,
          quantity: 2,
          payAmount: "90.00",
          refundAmount: null,
          kolId: "201",
          kolCode: "KOL-ZS01",
          kolName: "Zoe",
          productId: null,
          kolItemId: null,
          attributionType: 1,
          manualReason: null,
          imageUrl: null
        }
      ]
    } satisfies OrderVO;
    vi.mocked(orderApi.listOrders).mockResolvedValue({
      items: [multi],
      total: "1",
      page: 1,
      size: 20
    });
    const wrapper = await mountPage();
    const productRows = [...document.body.querySelectorAll(".order-group-item")];
    expect(productRows).toHaveLength(2);
    expect(wrapper.text()).toContain("First product");
    expect(wrapper.text()).toContain("Second product");
    expect(wrapper.findComponent({ name: "DataTable" }).props("total")).toBe(1);
    expect(typeof wrapper.findComponent({ name: "DataTable" }).props("spanMethod")).toBe(
      "function"
    );
    wrapper.unmount();
  });

  it("shows freight once per order and expands only the selected order's extra product rows", async () => {
    signIn("SUPER_ADMIN", MANAGER);
    const items = Array.from({ length: 5 }, (_, index) => ({
      id: String(301 + index),
      subOrderId: null,
      weidianItemId: String(9001 + index),
      skuId: null,
      itemName: `Product ${index + 1}`,
      skuName: null,
      quantity: index + 1,
      payAmount: "24.00",
      refundAmount: null,
      kolId: null,
      kolCode: null,
      kolName: null,
      productId: null,
      kolItemId: null,
      attributionType: null,
      manualReason: null,
      imageUrl: null
    }));
    vi.mocked(orderApi.listOrders).mockResolvedValue({
      items: [
        { ...attributed, items },
        { ...unattributed, freight: "0.00", items: items.slice(0, 4) },
        { ...attributed, id: "103", freight: null, items: items.slice(0, 3) }
      ],
      total: "3",
      page: 1,
      size: 20
    });
    const wrapper = await mountPage();
    const productRows = () => wrapper.findAll(".order-group-item");
    const [first, second] = wrapper.findAll("tr [data-test='order-products-toggle']");
    expect(wrapper.findAll("tr [data-test='order-products-toggle']")).toHaveLength(2);
    expect(first.text()).toBe("共 15 件商品");
    expect(second.text()).toBe("共 10 件商品");
    expect(first.element.closest("tr")?.previousElementSibling).toBe(productRows()[2].element);
    expect(productRows()).toHaveLength(9);
    expect(wrapper.text()).not.toContain("Product 4");
    expect(wrapper.findAll("tr [data-test='order-freight']").map(cell => cell.text())).toEqual([
      "（含运费：¥5.00）",
      "（含运费：¥0.00）",
      "（含运费：-）"
    ]);
    expect(productRows()[0].get("td[rowspan='3'] .order-money").text()).toContain("¥120.00");
    expect(first.attributes("aria-expanded")).toBe("false");
    const focusIn = new FocusEvent("focusin", { bubbles: true });
    const cellFocus = vi.fn();
    first.element.closest("td")?.addEventListener("focusin", cellFocus);
    first.element.dispatchEvent(focusIn);
    expect(cellFocus).not.toHaveBeenCalled();

    await first.trigger("click");
    expect(first.attributes("aria-expanded")).toBe("true");
    expect(second.attributes("aria-expanded")).toBe("false");
    expect(productRows()).toHaveLength(11);
    expect(productRows()[0].find("td[rowspan='5'] .order-money").exists()).toBe(true);
    expect(productRows()[4].text()).toContain("Product 5");
    expect(first.element.closest("tr")?.previousElementSibling).toBe(productRows()[4].element);
    expect(first.text()).toBe("共 15 件商品");

    await first.trigger("click");
    expect(first.attributes("aria-expanded")).toBe("false");
    expect(productRows()).toHaveLength(9);
    expect(productRows()[0].find("td[rowspan='3'] .order-money").exists()).toBe(true);
    wrapper.unmount();
  });

  it("disables the chain action for unattributed orders and opens the chain tab otherwise (R-17)", async () => {
    signIn("SUPER_ADMIN", MANAGER);
    const open = vi.spyOn(window, "open").mockReturnValue(null);
    const wrapper = await mountPage();
    const buttons = rowButtons("action-chain");
    expect(buttons[1].disabled).toBe(true);
    expect(buttons[0].disabled).toBe(false);
    buttons[0].click();
    // R-17: the chain opens inside the tab system (router.push), never a new browser tab.
    await vi.waitFor(() =>
      expect(mountedRouter?.currentRoute.value.path).toBe("/order/orders/101/chain")
    );
    expect(open).not.toHaveBeenCalled();
    open.mockRestore();
    wrapper.unmount();
  });

  it("keeps manage entries behind order:manage", async () => {
    signIn("STAFF", ["order:view", "kol:view"]);
    const wrapper = await mountPage();
    expect(document.body.querySelector('[data-test="sync-states"]')).toBeNull();
    expect(document.body.querySelector('[data-test="import-orders"]')).toBeNull();
    wrapper.unmount();
  });

  it("offers the split entry to paid abnormal orders and split children, gated by order:manage (task 186)", async () => {
    signIn("SUPER_ADMIN", MANAGER);
    vi.mocked(orderApi.listOrders).mockResolvedValue({
      items: [attributed, unattributed, splitChild],
      total: "3",
      page: 1,
      size: 20
    });
    const wrapper = await mountPage();
    // The UNMATCHED order splits for the first time, the child re-assigns; the normal order has no entry.
    const splitButtons = rowButtons("action-split");
    expect(splitButtons).toHaveLength(2);
    expect(splitButtons.map(button => button.textContent?.trim())).toEqual(["拆分", "调整归属"]);
    // Only the split child shows the band tag.
    const tags = [...document.body.querySelectorAll('[data-test="order-split-tag"]')].filter(
      item => item.closest("tr") !== null
    );
    expect(tags.map(tag => tag.textContent?.trim())).toEqual(["拆分子单 #2"]);

    signIn("STAFF", ["order:view"]);
    const restricted = await mountPage();
    expect(rowButtons("action-split")).toHaveLength(0);
    restricted.unmount();
    wrapper.unmount();
  });

  it("opens the split dialog from a row and loads that order's family preview (task 186)", async () => {
    signIn("SUPER_ADMIN", MANAGER);
    vi.mocked(orderApi.listOrders).mockResolvedValue({
      items: [splitChild],
      total: "1",
      page: 1,
      size: 20
    });
    vi.mocked(orderApi.getOrderSplit).mockResolvedValue({
      parentOrderId: "101",
      orderNo: "2026102100001",
      shopId: "1",
      attributionStatus: "SPLIT",
      payTime: "2026-10-20T10:01:00Z",
      payAmount: "120.00",
      lines: [
        {
          id: "301",
          itemName: "t40 Item",
          skuName: "Blue / L",
          weidianItemId: "9001",
          quantity: 2,
          payAmount: "120.00",
          refundAmount: "20.00",
          currentOrderId: "104",
          splitSeq: 2,
          kolId: "201",
          kolCode: "KOL-ZS01",
          kolName: "Zoe",
          attributionType: 1,
          manualReason: null
        }
      ],
      children: [
        {
          id: "104",
          orderNo: "2026102100001-2",
          splitSeq: 2,
          attributionStatus: "ATTRIBUTED",
          kolId: "201",
          kolCode: "KOL-ZS01",
          kolName: "Zoe",
          payAmount: "120.00",
          freight: "5.00",
          totalAmount: "125.00",
          discount: "0.00"
        }
      ]
    });
    const wrapper = await mountPage();
    rowButtons("action-split")[0].click();
    await flushPromises();
    expect(vi.mocked(orderApi.getOrderSplit)).toHaveBeenCalledWith("104");
    const dialog = document.body.querySelector(".el-dialog");
    expect(dialog?.textContent ?? "").toContain("2026102100001-2");
    expect(dialog?.textContent ?? "").toContain("已拆分");
    wrapper.unmount();
  });

  it("exposes the split entry and split tag in the detail drawer (task 186)", async () => {
    signIn("SUPER_ADMIN", MANAGER);
    vi.mocked(orderApi.getOrder).mockResolvedValue({
      ...detail,
      attributionStatus: "CONFLICT"
    });
    vi.mocked(orderApi.getOrderSplit).mockResolvedValue({
      parentOrderId: "101",
      orderNo: "2026102100001",
      shopId: "1",
      attributionStatus: "CONFLICT",
      payTime: "2026-10-20T10:01:00Z",
      payAmount: "120.00",
      lines: [],
      children: []
    });
    const wrapper = await mountPage();
    rowButtons("action-view")[0].click();
    await flushPromises();
    // The abnormal paid order gets the first-split entry but no split tag.
    expect(document.body.querySelector('[data-test="order-detail-split-action"]')).not.toBeNull();
    expect(document.body.querySelector('[data-test="order-detail-split-tag"]')).toBeNull();
    document.body
      .querySelector<HTMLButtonElement>('[data-test="order-detail-split-action"]')
      ?.click();
    await flushPromises();
    expect(vi.mocked(orderApi.getOrderSplit)).toHaveBeenCalledWith("101");
    wrapper.unmount();
    document.body.innerHTML = "";

    // A family member shows the child tag and the re-assign entry instead.
    vi.mocked(orderApi.getOrder).mockResolvedValue({
      ...detail,
      attributionStatus: "ATTRIBUTED",
      parentOrderId: "101",
      splitSeq: 2
    });
    const wrapper2 = await mountPage();
    rowButtons("action-view")[0].click();
    await flushPromises();
    expect(
      document.body.querySelector('[data-test="order-detail-split-tag"]')?.textContent
    ).toContain("拆分子单 #2");
    // The split-info row also names the parent order row.
    expect(
      document.body.querySelector('[data-test="order-detail-split-parent"]')?.textContent
    ).toContain("101");
    wrapper2.unmount();
  });

  it("omits the split entry from an attributed order without split fields (task 186)", async () => {
    signIn("STAFF", ["order:view"]);
    vi.mocked(orderApi.getOrder).mockResolvedValue({
      ...detail,
      attributionStatus: "CONFLICT"
    });
    const wrapper = await mountPage();
    rowButtons("action-view")[0].click();
    await flushPromises();
    // A paid abnormal order hides the entry from viewers without order:manage too.
    expect(document.body.querySelector('[data-test="order-detail-split-action"]')).toBeNull();
    expect(document.body.querySelector('[data-test="order-detail-split-tag"]')).toBeNull();
    wrapper.unmount();

    signIn("SUPER_ADMIN", MANAGER);
    vi.mocked(orderApi.getOrder).mockResolvedValue(detail);
    const wrapper2 = await mountPage();
    rowButtons("action-view")[0].click();
    await flushPromises();
    expect(document.body.querySelector('[data-test="order-detail-split-action"]')).toBeNull();
    expect(document.body.querySelector('[data-test="order-detail-split-tag"]')).toBeNull();
    wrapper2.unmount();
  });

  it("reports query failures and stops loading", async () => {
    signIn("SUPER_ADMIN", MANAGER);
    vi.mocked(orderApi.listOrders).mockRejectedValue(new Error("boom"));
    const wrapper = await mountPage();
    expect(vi.mocked(notifyError)).toHaveBeenCalledTimes(1);
    expect(wrapper.text()).not.toContain("部分退款成功");
    wrapper.unmount();
  });

  it("clears stale order rows and totals when refresh fails, then recovers on retry", async () => {
    signIn("SUPER_ADMIN", MANAGER);
    const wrapper = await mountPage();
    const table = wrapper.findComponent({ name: "DataTable" });
    expect(table.props("total")).toBe(2);
    expect(wrapper.findAll(".order-group-header")).toHaveLength(2);

    vi.mocked(orderApi.listOrders).mockRejectedValueOnce(new Error("refresh failed"));
    table.vm.$emit("refresh");
    await flushPromises();
    expect(table.props("rows")).toEqual([]);
    expect(table.props("total")).toBe(0);
    expect(table.props("loading")).toBe(false);
    expect(wrapper.findAll(".order-group-header")).toHaveLength(0);
    expect(vi.mocked(notifyError)).toHaveBeenCalledTimes(1);

    table.vm.$emit("refresh");
    await flushPromises();
    expect(table.props("total")).toBe(2);
    expect(wrapper.findAll(".order-group-header")).toHaveLength(2);
    wrapper.unmount();
  });
});
