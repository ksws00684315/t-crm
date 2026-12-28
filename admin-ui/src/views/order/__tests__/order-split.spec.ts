import { flushPromises, mount, DOMWrapper } from "@vue/test-utils";
import ElementPlus, { ElMessageBox, ElOption, ElSelect } from "element-plus";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import * as orderApi from "@/api/order/order";
import * as kolApi from "@/api/kol/kol";
import type { OrderSplitVO } from "@/api/types";
import { i18n } from "@/locales";
import { notifyError } from "@/utils/notify";
import OrderSplitDialog from "../OrderSplitDialog.vue";

vi.mock("@/api/order/order");
vi.mock("@/api/kol/kol");
vi.mock("@/utils/notify", () => ({ notifyError: vi.fn() }));

const NON_KOL = "__NON_KOL__";

const preview: OrderSplitVO = {
  parentOrderId: "501",
  orderNo: "t190-wd-1",
  shopId: "1",
  attributionStatus: "CONFLICT",
  payTime: "2026-12-18T10:00:00Z",
  payAmount: "100.00",
  lines: [
    {
      id: "601",
      itemName: "t190 Alpha",
      skuName: "Red",
      weidianItemId: "9001",
      quantity: 1,
      payAmount: "40.00",
      refundAmount: "0.00",
      currentOrderId: "501",
      splitSeq: null,
      kolId: "201",
      kolCode: "KOL-K1",
      kolName: "Zoe",
      attributionType: 4,
      manualReason: null
    },
    {
      id: "602",
      itemName: "t190 Beta",
      skuName: null,
      weidianItemId: "9002",
      quantity: 2,
      payAmount: "60.00",
      refundAmount: null,
      currentOrderId: "501",
      splitSeq: null,
      kolId: null,
      kolCode: null,
      kolName: null,
      attributionType: 0,
      manualReason: null
    }
  ],
  children: []
};

const splitFamily: OrderSplitVO = {
  ...preview,
  attributionStatus: "SPLIT",
  children: [
    {
      id: "701",
      orderNo: "t190-wd-1-1",
      splitSeq: 1,
      attributionStatus: "ATTRIBUTED",
      kolId: "201",
      kolCode: "KOL-K1",
      kolName: "Zoe",
      payAmount: "40.00",
      freight: "5.00",
      totalAmount: "45.00",
      discount: "0.00"
    },
    {
      id: "702",
      orderNo: "t190-wd-1-2",
      splitSeq: 2,
      attributionStatus: "NON_KOL",
      kolId: null,
      kolCode: null,
      kolName: null,
      payAmount: "60.00",
      freight: "0.00",
      totalAmount: "60.00",
      discount: "0.00"
    }
  ]
};

function field(id: string): DOMWrapper<Element> {
  const el = document.body.querySelector(`[data-test="${id}"]`);
  if (!el) throw new Error(`missing ${id}`);
  return new DOMWrapper(el);
}

function targetSelect(id: string) {
  return wrapper
    .findAllComponents(ElSelect)
    .find(select => select.attributes("data-test") === `split-target-${id}`);
}

async function open(data: OrderSplitVO = preview) {
  vi.mocked(orderApi.getOrderSplit).mockResolvedValue(data);
  const wrapper = mount(OrderSplitDialog, {
    props: { modelValue: true, orderId: "501" },
    global: { plugins: [ElementPlus, i18n] },
    attachTo: document.body
  });
  await flushPromises();
  return wrapper;
}

let wrapper: Awaited<ReturnType<typeof open>>;

describe("order split dialog (task 186)", () => {
  beforeEach(() => {
    document.body.innerHTML = "";
    vi.clearAllMocks();
    i18n.global.locale.value = "zh-CN";
    vi.mocked(orderApi.resplitOrder).mockResolvedValue(preview);
    vi.mocked(orderApi.splitOrder).mockResolvedValue(preview);
  });
  afterEach(() => {
    wrapper?.unmount();
    document.body.innerHTML = "";
  });

  it("loads the family preview and prefills each line's candidate creator", async () => {
    wrapper = await open();
    expect(orderApi.getOrderSplit).toHaveBeenCalledWith("501");
    const text = document.body.querySelector(".split-dialog")?.textContent ?? "";
    expect(text).toContain("t190-wd-1");
    expect(text).toContain("t190 Alpha");
    // The line's existing creator is the prefilled candidate; the other line starts empty.
    expect(targetSelect("601")?.props("modelValue")).toBe("201");
    expect(targetSelect("602")?.props("modelValue")).toBe("");
  });

  it("renders a disabled creator search truncation hint when matches exceed the batch", async () => {
    vi.mocked(kolApi.listKols).mockResolvedValue({
      items: [{ id: "202", kolCode: "KOL-K2", name: "Yan" } as never],
      total: "40",
      page: 1,
      size: 100
    });
    wrapper = await open();
    const select = targetSelect("602")!;
    // Open first: Element Plus runs an initial empty remote search on dropdown open.
    await select.get(".el-select__wrapper").trigger("click");
    await flushPromises();
    const remote = select.props("remoteMethod") as (keyword: string) => Promise<void>;
    await remote("yan");
    await flushPromises();

    const options = select.findAllComponents(ElOption);
    const hint = options.at(-1)!;
    expect(hint.attributes("data-test")).toBe("kol-search-truncated");
    expect(hint.props("value")).toBe("");
    expect(hint.props("disabled")).toBe(true);
    const optionCount = options.filter(option => option.props("value") !== NON_KOL).length - 1;
    expect(optionCount).toBe(2);
    expect(hint.props("label")).toBe(
      i18n.global.t("kol.searchTruncatedHint", { count: optionCount })
    );
    await hint.trigger("click");
    await flushPromises();
    expect(targetSelect("602")?.props("modelValue")).toBe("");
    expect(wrapper.emitted("saved")).toBeUndefined();
  });

  it("replaces old search batches and keeps truncation count equal to visible creators", async () => {
    vi.mocked(kolApi.listKols)
      .mockResolvedValueOnce({
        items: [{ id: "203", kolCode: "KOL-K3", name: "FirstBatch" } as never],
        total: "30",
        page: 1,
        size: 100
      })
      .mockResolvedValueOnce({
        items: [{ id: "204", kolCode: "KOL-K4", name: "SecondBatch" } as never],
        total: "5",
        page: 1,
        size: 100
      });
    wrapper = await open();
    const select = targetSelect("602")!;
    await select.get(".el-select__wrapper").trigger("click");
    await flushPromises();
    const remote = select.props("remoteMethod") as (keyword: string) => Promise<void>;
    await remote("first");
    await flushPromises();
    await remote("second");
    await flushPromises();

    const options = select
      .findAllComponents(ElOption)
      .filter(option => option.props("value") !== NON_KOL && option.props("value") !== "");
    expect(options.map(option => option.props("value"))).toEqual(["201", "204"]);
    const hint = select
      .findAllComponents(ElOption)
      .find(option => option.attributes("data-test") === "kol-search-truncated")!
      .props("label");
    expect(hint).toBe(i18n.global.t("kol.searchTruncatedHint", { count: 2 }));
  });

  it("blocks the submission until every line has a target and allows an empty reason", async () => {
    wrapper = await open();
    await field("split-save").trigger("click");
    await flushPromises();
    expect(orderApi.splitOrder).not.toHaveBeenCalled();

    await targetSelect("602")?.vm.$emit("update:modelValue", NON_KOL);
    await flushPromises();
    await field("split-save").trigger("click");
    await flushPromises();
    expect(orderApi.splitOrder).toHaveBeenCalledWith("501", {
      reason: "",
      items: [
        { orderItemId: "601", kolId: "201" },
        { orderItemId: "602", nonKol: true }
      ]
    });
  });

  it("submits exactly one target per line after confirmation (POST split)", async () => {
    const confirm = vi
      .spyOn(ElMessageBox, "confirm")
      .mockImplementation(
        () => Promise.resolve("confirm") as ReturnType<typeof ElMessageBox.confirm>
      );
    wrapper = await open();
    await field("split-reason").setValue("two creators");
    await targetSelect("602")?.vm.$emit("update:modelValue", NON_KOL);
    await flushPromises();
    await field("split-save").trigger("click");
    await flushPromises();
    // First split needs no destructive-action confirmation.
    expect(confirm).not.toHaveBeenCalled();
    expect(orderApi.splitOrder).toHaveBeenCalledWith("501", {
      reason: "two creators",
      items: [
        { orderItemId: "601", kolId: "201" },
        { orderItemId: "602", nonKol: true }
      ]
    });
    expect(orderApi.resplitOrder).not.toHaveBeenCalled();
    expect(wrapper.emitted("saved")).toHaveLength(1);
    expect(wrapper.emitted("update:modelValue")?.at(-1)).toEqual([false]);
    confirm.mockRestore();
  });

  it("re-splits an already split family via PUT after the clawback warning", async () => {
    const confirm = vi
      .spyOn(ElMessageBox, "confirm")
      .mockImplementation(
        () => Promise.resolve("confirm") as ReturnType<typeof ElMessageBox.confirm>
      );
    wrapper = await open(splitFamily);
    const text = document.body.querySelector(".split-dialog")?.textContent ?? "";
    // Family members and their real order numbers are visible for the re-split.
    expect(text).toContain("t190-wd-1-1");
    expect(text).toContain("t190-wd-1-2");
    expect(document.body.querySelector('[data-test="split-resplit-hint"]')).not.toBeNull();

    await field("split-reason").setValue("regroup");
    await targetSelect("602")?.vm.$emit("update:modelValue", "201");
    await flushPromises();
    await field("split-save").trigger("click");
    await flushPromises();
    expect(confirm).toHaveBeenCalledTimes(1);
    expect(orderApi.resplitOrder).toHaveBeenCalledWith("501", {
      reason: "regroup",
      items: [
        { orderItemId: "601", kolId: "201" },
        { orderItemId: "602", kolId: "201" }
      ]
    });
    expect(orderApi.splitOrder).not.toHaveBeenCalled();
    expect(wrapper.emitted("saved")).toHaveLength(1);
    confirm.mockRestore();
  });

  it("keeps the retry state when the preview fails, then recovers", async () => {
    vi.mocked(orderApi.getOrderSplit).mockRejectedValueOnce(new Error("boom"));
    vi.mocked(orderApi.getOrderSplit).mockResolvedValueOnce(preview);
    wrapper = mount(OrderSplitDialog, {
      props: { modelValue: true, orderId: "501" },
      global: { plugins: [ElementPlus, i18n] },
      attachTo: document.body
    });
    await flushPromises();
    expect(notifyError).toHaveBeenCalledTimes(1);
    expect(document.body.querySelector('[data-test="split-load-failed"]')).not.toBeNull();
    expect(field("split-save").element.hasAttribute("disabled")).toBe(true);

    await field("split-retry").trigger("click");
    await flushPromises();
    expect(document.body.querySelector('[data-test="split-lines"]')).not.toBeNull();
    expect(field("split-save").element.hasAttribute("disabled")).toBe(false);
  });

  it("reports a failed submission and keeps the dialog open for a retry", async () => {
    vi.mocked(orderApi.splitOrder).mockRejectedValueOnce(new Error("boom"));
    wrapper = await open();
    await field("split-reason").setValue("two creators");
    await targetSelect("602")?.vm.$emit("update:modelValue", NON_KOL);
    await flushPromises();
    await field("split-save").trigger("click");
    await flushPromises();
    expect(notifyError).toHaveBeenCalledTimes(1);
    // The dialog stays open with the assignments kept so the operator can retry.
    expect(wrapper.emitted("update:modelValue")?.at(-1)).not.toEqual([false]);
    expect(document.body.querySelector('[data-test="split-lines"]')).not.toBeNull();
  });

  it("shows the English texts when the locale switches", async () => {
    i18n.global.locale.value = "en-US";
    wrapper = await open();
    expect(document.body.querySelector(".el-dialog__title")?.textContent).toContain(
      "Split order attribution"
    );
    expect(field("split-save").element.textContent).toContain("Save");
  });
});
