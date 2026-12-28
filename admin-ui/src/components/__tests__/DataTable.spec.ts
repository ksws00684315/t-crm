import { readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { flushPromises, mount } from "@vue/test-utils";
import ElementPlus from "element-plus";
import { h, nextTick } from "vue";
import { describe, expect, it, vi } from "vitest";
import { i18n } from "@/locales";
import DataTable from "../DataTable.vue";

const columns = [
  { key: "code", label: "编号", prop: "code" },
  { key: "name", label: "名称" },
  { key: "actions", label: "操作" }
];

describe("DataTable", () => {
  it("lets a ranking grow with the page and marks its active sort column", async () => {
    const wrapper = mount(DataTable, {
      props: {
        tableId: "dashboard-ranking",
        rows: [{ id: "1", amount: "100.00", units: 2 }],
        columns: [
          { key: "amount", label: "金额", amount: true, highlighted: true },
          { key: "units", label: "件数" }
        ],
        total: 1,
        scrollWithPage: true
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    await nextTick();
    expect(wrapper.classes()).toContain("is-page-scroll");
    expect(wrapper.findComponent({ name: "ElTable" }).props("maxHeight")).toBeUndefined();
    const rendered = () =>
      wrapper.findAllComponents({ name: "ElTableColumn" }).map(column => column.props("className"));
    expect(rendered()).toEqual(["tcrm-amount data-table__highlighted", ""]);
    await wrapper.setProps({
      columns: [
        { key: "amount", label: "金额", amount: true },
        { key: "units", label: "件数", highlighted: true }
      ]
    });
    expect(rendered()).toEqual(["tcrm-amount", "data-table__highlighted"]);
    wrapper.unmount();
  });

  it("aligns long columns left and amounts, short values and actions in the center", async () => {
    const wrapper = mount(DataTable, {
      props: {
        tableId: "manman-alignment",
        rows: [{ id: "1", orderNo: "ORDER-123", amount: "100.00", status: "paid" }],
        columns: [
          { key: "orderNo", label: "订单号", align: "left" },
          { key: "amount", label: "金额", amount: true },
          { key: "status", label: "状态" },
          { key: "actions", label: "操作" }
        ],
        total: 1
      },
      slots: { actions: '<button data-test="action">查看</button>' },
      global: { plugins: [ElementPlus, i18n] }
    });
    await nextTick();
    const rendered = wrapper.findAllComponents({ name: "ElTableColumn" });
    expect(rendered.map(column => column.props("align"))).toEqual([
      "left",
      "center",
      "center",
      "center"
    ]);
    expect(rendered.map(column => column.props("headerAlign"))).toEqual([
      "left",
      "center",
      "center",
      "center"
    ]);
    expect(wrapper.findComponent({ name: "ElTable" }).props("stripe")).toBe(false);
    wrapper.unmount();
  });

  it("preserves the separately approved order-list alignment and stripe behavior", () => {
    const wrapper = mount(DataTable, {
      props: {
        tableId: "order-legacy-style",
        legacyOrderStyle: true,
        rows: [],
        columns: [{ key: "amount", label: "金额", amount: true }],
        total: 0
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    expect(wrapper.findComponent({ name: "ElTableColumn" }).props("align")).toBe("right");
    expect(wrapper.findComponent({ name: "ElTable" }).props("stripe")).toBe(true);
    wrapper.unmount();
  });

  it("places custom tabs in the toolbar while keeping refresh and pagination", async () => {
    const wrapper = mount(DataTable, {
      props: { tableId: "toolbar-tabs", rows: [], columns, total: 0 },
      slots: { toolbar: '<nav data-test="list-tabs">t47_tabs</nav>' },
      global: { plugins: [ElementPlus, i18n] }
    });
    expect(wrapper.get(".data-table__toolbar [data-test=list-tabs]").text()).toBe("t47_tabs");
    await wrapper
      .get('button[aria-label="' + i18n.global.t("table.refresh") + '"]')
      .trigger("click");
    expect(wrapper.emitted("refresh")).toHaveLength(1);
    expect(wrapper.findComponent({ name: "ElPagination" }).exists()).toBe(true);
    wrapper.unmount();
  });

  it("keeps the action column fixed while data columns can fill a wide card", async () => {
    const wrapper = mount(DataTable, {
      props: {
        tableId: "flex-columns",
        rows: [{ id: "1", code: "KOL0001", name: "Ada" }],
        columns: [
          { key: "code", label: "编号", width: 120 },
          { key: "name", label: "名称", minWidth: 100 },
          { key: "actions", label: "操作", width: 80 }
        ],
        total: 1
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    await nextTick();
    const rendered = wrapper.findAllComponents({ name: "ElTableColumn" });
    expect(rendered.map(column => [column.props("width"), column.props("minWidth")])).toEqual([
      ["", 120],
      ["", 100],
      [80, ""]
    ]);
    wrapper.unmount();
  });

  it("leaves room for amounts when the panel is narrower than the desktop", async () => {
    const width = vi.spyOn(HTMLElement.prototype, "clientWidth", "get").mockReturnValue(400);
    const wrapper = mount(DataTable, {
      props: {
        tableId: "small-drawer",
        rows: [{ id: "1", code: "KOL0001", amount: "10.00" }],
        columns: [
          { key: "code", label: "编号", width: 160 },
          { key: "amount", label: "金额", width: 180 },
          { key: "actions", label: "操作", width: 140 }
        ],
        total: 1
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    try {
      await flushPromises();
      const rendered = wrapper.findAllComponents({ name: "ElTableColumn" });
      expect(rendered[0].props("fixed")).toBe("left");
      expect(rendered[2].props("fixed")).toBeUndefined();
    } finally {
      wrapper.unmount();
      width.mockRestore();
    }
  });

  it("drops the right fixed action column below 768px (L-100)", async () => {
    const listeners: Array<(ev: MediaQueryListEvent) => void> = [];
    const media = {
      matches: true,
      media: "(max-width: 767px)",
      addEventListener: (_: string, cb: (ev: MediaQueryListEvent) => void) => {
        listeners.push(cb);
      },
      removeEventListener: () => undefined
    } as unknown as MediaQueryList;
    const original = window.matchMedia;
    window.matchMedia = () => media;
    const wrapper = mount(DataTable, {
      props: {
        tableId: "narrow-fixed",
        rows: [{ id: "1", code: "KOL0001", name: "Ada" }],
        columns: [
          { key: "code", label: "编号", width: 120 },
          { key: "name", label: "名称", minWidth: 100 },
          { key: "actions", label: "操作", width: 80 }
        ],
        total: 1
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    await nextTick();
    const actions = wrapper
      .findAllComponents({ name: "ElTableColumn" })
      .find(column => column.props("label") === "操作");
    expect(actions?.props("fixed")).toBeUndefined();
    wrapper.unmount();
    window.matchMedia = original;
  });

  it("pins first columns without reserving a phantom 168px actions budget when actions are absent", async () => {
    const width = vi.spyOn(HTMLElement.prototype, "clientWidth", "get").mockReturnValue(280);
    const wrapper = mount(DataTable, {
      props: {
        tableId: "no-actions-budget",
        rows: [],
        columns: [
          { key: "code", label: "编号", width: 120 },
          { key: "name", label: "名称", width: 120, fixed: "left" as const }
        ],
        total: 0
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    try {
      await flushPromises();
      // 280 - 24 buffer leaves 256px: both 120px columns fit. A 168px action deduction would
      // leave only 112px and drop the first column.
      const rendered = wrapper.findAllComponents({ name: "ElTableColumn" });
      expect(rendered.map(column => column.props("fixed"))).toEqual(["left", "left"]);
    } finally {
      wrapper.unmount();
      width.mockRestore();
    }
  });

  it("budgets the actual right-fixed action width rather than a fixed 168px", async () => {
    const width = vi.spyOn(HTMLElement.prototype, "clientWidth", "get").mockReturnValue(360);
    const wrapper = mount(DataTable, {
      props: {
        tableId: "actual-actions-budget",
        rows: [],
        columns: [
          { key: "code", label: "编号", width: 190 },
          { key: "actions", label: "操作", width: 200 }
        ],
        total: 0
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    try {
      await flushPromises();
      // 360 - 200 actual actions width leaves 160px, below the first column's 190px floor.
      // A hard-coded 168px reserve would have left 192px and pinned it.
      const rendered = wrapper.findAllComponents({ name: "ElTableColumn" });
      expect(rendered[0].props("fixed")).toBeUndefined();
    } finally {
      wrapper.unmount();
      width.mockRestore();
    }
  });

  it("does not reserve right action space on narrow screens where actions are not pinned", async () => {
    const original = window.matchMedia;
    window.matchMedia = (() => ({
      matches: true,
      media: "(max-width: 767px)",
      addEventListener: () => undefined,
      removeEventListener: () => undefined
    })) as unknown as typeof window.matchMedia;
    const width = vi.spyOn(HTMLElement.prototype, "clientWidth", "get").mockReturnValue(260);
    const wrapper = mount(DataTable, {
      props: {
        tableId: "narrow-no-actions-budget",
        rows: [],
        columns: [
          { key: "code", label: "编号", width: 130 },
          { key: "actions", label: "操作", width: 140 }
        ],
        total: 0
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    try {
      await flushPromises();
      // Narrow screens do not pin actions, so only the 24px buffer is deducted (260 - 24 = 236px,
      // which fits the 130px first column). Deducting the 140px actions width would leave 120px.
      expect(wrapper.findAllComponents({ name: "ElTableColumn" })[0].props("fixed")).toBe("left");
    } finally {
      wrapper.unmount();
      width.mockRestore();
      window.matchMedia = original;
    }
  });

  it("caps a mixed-height list at the last complete row", async () => {
    const host = document.createElement("div");
    document.body.append(host);
    const wrapper = mount(DataTable, {
      attachTo: host,
      props: {
        tableId: "mixed-rows",
        rows: Array.from({ length: 6 }, (_, index) => ({ id: String(index), code: String(index) })),
        columns,
        total: 6
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    try {
      const parent = wrapper.element.parentElement as HTMLElement;
      Object.defineProperty(parent, "clientHeight", { value: 360, configurable: true });
      const toolbar = wrapper.get(".data-table__toolbar").element;
      const pager = wrapper.get(".data-table__pager").element;
      Object.defineProperty(toolbar, "offsetHeight", { value: 40, configurable: true });
      Object.defineProperty(pager, "offsetHeight", { value: 40, configurable: true });
      const header = wrapper.get(".el-table__header-wrapper").element;
      Object.defineProperty(header, "offsetHeight", { value: 40, configurable: true });
      const rows = wrapper.findAll(".el-table__body tbody tr");
      expect(rows).toHaveLength(6);
      [50, 80, 50, 80, 50, 80].forEach((height, index) =>
        Object.defineProperty(rows[index].element, "offsetHeight", {
          value: height,
          configurable: true
        })
      );
      window.dispatchEvent(new Event("resize"));
      await new Promise(resolve => requestAnimationFrame(resolve));
      await nextTick();
      expect(wrapper.findComponent({ name: "ElTable" }).props("maxHeight")).toBe(220);
    } finally {
      wrapper.unmount();
      host.remove();
    }
  });

  it("fills the remaining height with an internally scrolling table when explicitly enabled", async () => {
    const wrapper = mount(DataTable, {
      props: { tableId: "fill-space", rows: [], columns, total: 0, fillAvailableHeight: true },
      global: { plugins: [ElementPlus, i18n] }
    });
    await flushPromises();
    expect(wrapper.classes()).toContain("is-fill");
    expect(wrapper.findComponent({ name: "ElTable" }).props("height")).toBe("100%");
    expect(wrapper.findComponent({ name: "ElTable" }).props("maxHeight")).toBeUndefined();
    expect(wrapper.find(".data-table__pager").exists()).toBe(true);
    await wrapper.setProps({ fillAvailableHeight: false });
    expect(wrapper.classes()).not.toContain("is-fill");
    expect(wrapper.findComponent({ name: "ElTable" }).props("height")).toBeUndefined();
    wrapper.unmount();
  });

  it("keeps the first grouped item or one ordinary row readable on short screens", async () => {
    const host = document.createElement("div");
    document.body.append(host);
    const wrapper = mount(DataTable, {
      attachTo: host,
      props: {
        tableId: "fill-minimum",
        rows: [{ id: "1" }, { id: "2" }],
        columns,
        total: 2,
        fillAvailableHeight: true,
        spanMethod: () => ({ rowspan: 1, colspan: 1 })
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    try {
      await flushPromises();
      Object.defineProperty(wrapper.element.parentElement, "clientHeight", {
        value: 200,
        configurable: true
      });
      Object.defineProperty(wrapper.get(".data-table__toolbar").element, "offsetHeight", {
        value: 40,
        configurable: true
      });
      Object.defineProperty(wrapper.get(".data-table__pager").element, "offsetHeight", {
        value: 40,
        configurable: true
      });
      Object.defineProperty(wrapper.get(".el-table__header-wrapper").element, "offsetHeight", {
        value: 48,
        configurable: true
      });
      wrapper.findAll(".el-table__body tbody tr").forEach((row, index) =>
        Object.defineProperty(row.element, "offsetHeight", {
          value: index === 0 ? 56 : 113,
          configurable: true
        })
      );
      window.dispatchEvent(new Event("resize"));
      await new Promise(resolve => requestAnimationFrame(resolve));
      await nextTick();
      expect((wrapper.element as HTMLElement).style.minHeight).toBe("297px");
      expect(wrapper.findComponent({ name: "ElTable" }).props("height")).toBe("100%");
      await wrapper.setProps({ spanMethod: undefined });
      wrapper
        .findAll(".el-table__body tbody tr")
        .forEach(row =>
          Object.defineProperty(row.element, "offsetHeight", { value: 113, configurable: true })
        );
      window.dispatchEvent(new Event("resize"));
      await new Promise(resolve => requestAnimationFrame(resolve));
      await nextTick();
      expect((wrapper.element as HTMLElement).style.minHeight).toBe("288px");
    } finally {
      wrapper.unmount();
      host.remove();
    }
  });

  it("does not force plain detail tables to fill their container", async () => {
    const wrapper = mount(DataTable, {
      props: {
        tableId: "plain-fill-ignored",
        rows: [],
        columns,
        total: 0,
        plain: true,
        fillAvailableHeight: true
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    await flushPromises();
    expect(wrapper.classes()).not.toContain("is-fill");
    expect(wrapper.findComponent({ name: "ElTable" }).props("height")).toBeUndefined();
    wrapper.unmount();
  });

  it("scrolls rows within a bounded plain drawer when explicitly requested", async () => {
    const wrapper = mount(DataTable, {
      props: {
        tableId: "plain-scroll-rows",
        rows: [],
        columns,
        total: 0,
        plain: true,
        scrollRows: true
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    await flushPromises();
    expect(wrapper.classes()).toContain("is-fill");
    const table = wrapper.findComponent({ name: "ElTable" });
    expect(table.props("height")).toBe("100%");
    expect(wrapper.find(".data-table__toolbar").exists()).toBe(false);
    wrapper.unmount();
  });

  it("restores space when a sibling filter collapses without resizing the page or table", async () => {
    const observers: {
      callback: ResizeObserverCallback;
      elements: Set<Element>;
      disconnected: boolean;
    }[] = [];
    vi.stubGlobal(
      "ResizeObserver",
      class {
        state: (typeof observers)[number];
        constructor(callback: ResizeObserverCallback) {
          this.state = { callback, elements: new Set(), disconnected: false };
          observers.push(this.state);
        }
        observe(element: Element) {
          this.state.elements.add(element);
        }
        unobserve(element: Element) {
          this.state.elements.delete(element);
        }
        disconnect() {
          this.state.disconnected = true;
        }
      }
    );
    const host = document.createElement("div");
    const search = document.createElement("div");
    document.body.append(host);
    let filterHeight = 240;
    Object.defineProperty(host, "clientHeight", { value: 600, configurable: true });
    Object.defineProperty(search, "offsetHeight", { get: () => filterHeight, configurable: true });
    const wrapper = mount(DataTable, {
      attachTo: host,
      props: { tableId: "filter-collapse", rows: [], columns, total: 0 },
      global: { plugins: [ElementPlus, i18n] }
    });
    try {
      const parent = wrapper.element.parentElement as HTMLElement;
      parent.prepend(search);
      Object.defineProperty(parent, "clientHeight", { value: 600, configurable: true });
      await flushPromises();
      Object.defineProperty(wrapper.get(".data-table__toolbar").element, "offsetHeight", {
        value: 40,
        configurable: true
      });
      Object.defineProperty(wrapper.get(".data-table__pager").element, "offsetHeight", {
        value: 40,
        configurable: true
      });
      const observer = observers.find(item => item.elements.has(search));
      expect(observer).toBeDefined();
      observer!.callback([], {} as ResizeObserver);
      await new Promise(resolve => requestAnimationFrame(resolve));
      await nextTick();
      expect(wrapper.findComponent({ name: "ElTable" }).props("maxHeight")).toBe(280);
      filterHeight = 100;
      observer!.callback([], {} as ResizeObserver);
      await new Promise(resolve => requestAnimationFrame(resolve));
      await nextTick();
      expect(wrapper.findComponent({ name: "ElTable" }).props("maxHeight")).toBe(420);
      wrapper.unmount();
      expect(observer!.disconnected).toBe(true);
    } finally {
      if (wrapper.exists()) wrapper.unmount();
      host.remove();
      vi.unstubAllGlobals();
    }
  });

  it("reserves space for filters when capping a long list", async () => {
    const host = document.createElement("div");
    const search = document.createElement("div");
    document.body.append(host);
    Object.defineProperty(search, "offsetHeight", { value: 100, configurable: true });

    const wrapper = mount(DataTable, {
      attachTo: host,
      props: { tableId: "measured", rows: [], columns, total: 0 },
      global: { plugins: [ElementPlus, i18n] }
    });
    try {
      const parent = wrapper.element.parentElement as HTMLElement;
      parent.prepend(search);
      Object.defineProperty(parent, "clientHeight", { value: 600, configurable: true });
      const toolbar = wrapper.get(".data-table__toolbar").element;
      const pager = wrapper.get(".data-table__pager").element;
      Object.defineProperty(toolbar, "offsetHeight", { value: 40, configurable: true });
      Object.defineProperty(pager, "offsetHeight", { value: 40, configurable: true });
      window.dispatchEvent(new Event("resize"));
      await new Promise(resolve => requestAnimationFrame(resolve));
      await nextTick();
      expect(wrapper.findComponent({ name: "ElTable" }).props("maxHeight")).toBe(420);
    } finally {
      wrapper.unmount();
      host.remove();
    }
  });

  it("shows the page range and an Element Plus pagination", async () => {
    const wrapper = mount(DataTable, {
      props: {
        tableId: "demo",
        rows: [{ id: "1", code: "KOL0001", name: "Ada" }],
        columns,
        total: 20,
        page: 1,
        size: 10
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    await nextTick();
    await nextTick();
    expect(wrapper.text()).toContain("编号");
    expect(wrapper.text()).toContain("KOL0001");
    const pagination = wrapper.findComponent({ name: "ElPagination" });
    expect(pagination.props("total")).toBe(20);
  });

  it("shows the filtered empty state and a clear action", async () => {
    const wrapper = mount(DataTable, {
      props: {
        tableId: "empty",
        rows: [],
        columns,
        total: 0,
        filterCount: 2
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    expect(wrapper.text()).toContain("没有符合条件的数据 · 已应用 2 个筛选条件");
    await wrapper.get("button").trigger("click");
    const clear = wrapper.findAll("button").find(button => button.text().includes("清除筛选"));
    expect(clear).toBeTruthy();
    await clear!.trigger("click");
    expect(wrapper.emitted("clearFilters")).toBeTruthy();
  });

  it("omits the pager when the list is not paged", () => {
    const wrapper = mount(DataTable, {
      props: {
        tableId: "shops",
        rows: [],
        columns,
        total: 3,
        paged: false
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    expect(wrapper.findComponent({ name: "ElPagination" }).exists()).toBe(false);
    expect(wrapper.text()).toContain("共 3 条");
  });
});

describe("DataTable export and selection", () => {
  const rows = [
    { id: "1", code: "KOL0001", name: "Ada" },
    { id: "2", code: "KOL0002", name: "Bob" }
  ];

  it("emits export from the toolbar button and hides it unless exportable", async () => {
    const wrapper = mount(DataTable, {
      props: { tableId: "exp", rows, columns, total: 2, exportable: true },
      global: { plugins: [ElementPlus, i18n] }
    });
    await wrapper.get("[data-test=export]").trigger("click");
    expect(wrapper.emitted("export")).toHaveLength(1);
    await wrapper.setProps({ exportable: false });
    expect(wrapper.find("[data-test=export]").exists()).toBe(false);
  });

  it("shows the batch bar for a current-page selection and clears it on new rows", async () => {
    const wrapper = mount(DataTable, {
      props: { tableId: "sel", rows, columns, total: 2, selectable: true },
      slots: { batch: '<button data-test="batch-action">go</button>' },
      global: { plugins: [ElementPlus, i18n] }
    });
    await nextTick();
    expect(wrapper.find("[data-test=batch-bar]").exists()).toBe(false);
    const table = wrapper.findComponent({ name: "ElTable" });
    (
      table.vm as unknown as { toggleRowSelection: (row: object, on: boolean) => void }
    ).toggleRowSelection(rows[0], true);
    await nextTick();
    expect(wrapper.get("[data-test=batch-bar]").text()).toContain("已选 1 项");
    expect(wrapper.text()).toContain("仅限当前页");
    expect(wrapper.find("[data-test=batch-action]").exists()).toBe(true);
    const emitted = wrapper.emitted("selectionChange")!;
    expect(emitted[emitted.length - 1][0]).toHaveLength(1);

    await wrapper.setProps({ rows: [{ id: "3", code: "KOL0003", name: "Cy" }] });
    await nextTick();
    expect(wrapper.find("[data-test=batch-bar]").exists()).toBe(false);
    const last = wrapper.emitted("selectionChange")!;
    expect(last[last.length - 1][0]).toEqual([]);
  });

  it("has no selection column unless selectable", () => {
    const wrapper = mount(DataTable, {
      props: { tableId: "nosel", rows, columns, total: 2 },
      global: { plugins: [ElementPlus, i18n] }
    });
    expect(wrapper.find(".el-table-column--selection").exists()).toBe(false);
  });
});

describe("DataTable expand rows", () => {
  const rows = [
    { id: "1", code: "KOL0001", name: "Ada" },
    { id: "2", code: "KOL0002", name: "Bob" }
  ];

  it("renders the expand slot of a row after opening it", async () => {
    const wrapper = mount(DataTable, {
      props: { tableId: "exp", rows, columns, total: 2, expandable: true },
      slots: { expand: '<p data-test="detail">lines</p>' },
      global: { plugins: [ElementPlus, i18n] }
    });
    await nextTick();
    await nextTick();
    expect(wrapper.find(".el-table__expand-column").exists()).toBe(true);
    expect(wrapper.find("[data-test=detail]").exists()).toBe(false);
    await wrapper.find(".el-table__expand-icon").trigger("click");
    await nextTick();
    await nextTick();
    expect(wrapper.find("[data-test=detail]").exists()).toBe(true);
    expect(wrapper.text()).toContain("lines");
  });

  it("opens every row without clicking when defaultExpandAll is set", async () => {
    const wrapper = mount(DataTable, {
      props: {
        tableId: "exp-all",
        rows,
        columns,
        total: 2,
        expandable: true,
        defaultExpandAll: true
      },
      slots: { expand: '<p data-test="detail">lines</p>' },
      global: { plugins: [ElementPlus, i18n] }
    });
    await nextTick();
    await nextTick();
    expect(wrapper.findAll("[data-test=detail]")).toHaveLength(2);
  });

  it("has no expand column unless expandable", () => {
    const wrapper = mount(DataTable, {
      props: { tableId: "noexp", rows, columns, total: 2 },
      global: { plugins: [ElementPlus, i18n] }
    });
    expect(wrapper.find(".el-table__expand-column").exists()).toBe(false);
  });

  it("applies rowClassName to body rows so a navigation can mark its record (task 59 R-02)", async () => {
    const wrapper = mount(DataTable, {
      props: {
        tableId: "row-class",
        rows,
        columns,
        total: 2,
        rowClassName: ({ row }: { row: object; rowIndex: number }) =>
          (row as { id: string }).id === "1" ? "row--located" : ""
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    await nextTick();
    await nextTick();
    const located = wrapper.findAll("tr.row--located");
    expect(located).toHaveLength(1);
    expect(located[0].text()).toContain("KOL0001");
    wrapper.unmount();
  });
});

describe("DataTable failure state", () => {
  it("shows the failure copy and a retry entry instead of an empty result", async () => {
    const wrapper = mount(DataTable, {
      props: {
        tableId: "failure",
        rows: [],
        columns,
        total: 0,
        failed: true,
        filterCount: 2
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    await nextTick();
    expect(wrapper.text()).toContain(i18n.global.t("table.loadFailed"));
    expect(wrapper.text()).not.toContain(i18n.global.t("table.emptyFiltered"));
    const retry = wrapper
      .findAll("button")
      .find(button => button.text() === i18n.global.t("table.retry"));
    expect(retry).toBeTruthy();
    await retry!.trigger("click");
    expect(wrapper.emitted("retry")).toHaveLength(1);
    wrapper.unmount();
  });
});

describe("DataTable column floors", () => {
  it("resolves a locale-specific minimum width from the active language", async () => {
    const previous = i18n.global.locale.value;
    const wrapper = mount(DataTable, {
      props: {
        tableId: "locale-width",
        rows: [],
        columns: [
          { key: "code", label: "编号", minWidth: { "zh-CN": 120, "en-US": 160 } },
          { key: "actions", label: "操作" }
        ],
        total: 0
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    await nextTick();
    expect(wrapper.findComponent({ name: "ElTableColumn" }).props("minWidth")).toBe(120);
    i18n.global.locale.value = "en-US";
    await nextTick();
    expect(wrapper.findComponent({ name: "ElTableColumn" }).props("minWidth")).toBe(160);
    i18n.global.locale.value = previous;
    wrapper.unmount();
  });

  it("enables overflow tooltips for non-interactive data columns only", () => {
    const wrapper = mount(DataTable, {
      props: {
        tableId: "tooltip-default",
        rows: [],
        columns: [
          { key: "code", label: "编号" },
          { key: "name", label: "名称", align: "left" },
          { key: "raw", label: "原始", interactive: true },
          { key: "actions", label: "操作" }
        ],
        total: 0
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    expect(
      wrapper
        .findAllComponents({ name: "ElTableColumn" })
        .map(column => column.props("showOverflowTooltip"))
    ).toEqual([true, true, false, false]);
    wrapper.unmount();
  });
});

describe("DataTable full screen", () => {
  it("caps a full-screen table by the card height instead of the page behind it", async () => {
    const host = document.createElement("div");
    document.body.append(host);
    const wrapper = mount(DataTable, {
      attachTo: host,
      props: {
        tableId: "admin-fullscreen-rows",
        rows: Array.from({ length: 6 }, (_, index) => ({ id: String(index), code: String(index) })),
        columns,
        total: 6
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    try {
      const parent = wrapper.element.parentElement as HTMLElement;
      Object.defineProperty(parent, "clientHeight", { value: 360, configurable: true });
      Object.defineProperty(wrapper.element, "clientHeight", { value: 800, configurable: true });
      const toolbar = wrapper.get(".data-table__toolbar").element;
      const pager = wrapper.get(".data-table__pager").element;
      Object.defineProperty(toolbar, "offsetHeight", { value: 40, configurable: true });
      Object.defineProperty(pager, "offsetHeight", { value: 40, configurable: true });
      const header = wrapper.get(".el-table__header-wrapper").element;
      Object.defineProperty(header, "offsetHeight", { value: 40, configurable: true });
      await wrapper.get(`[aria-label="${i18n.global.t("table.fullscreen")}"]`).trigger("click");
      await new Promise(resolve => requestAnimationFrame(resolve));
      await nextTick();
      expect(wrapper.classes()).toContain("is-fullscreen");
      expect(wrapper.findComponent({ name: "ElTable" }).props("maxHeight")).toBe(720);
    } finally {
      wrapper.unmount();
      host.remove();
    }
  });
});

describe("DataTable interactive cells", () => {
  it("leaves custom form focus handling to the slot while retaining left alignment", async () => {
    const wrapper = mount(DataTable, {
      props: {
        tableId: "interactive-form",
        rows: [{ id: "1", name: "Creator" }],
        total: 1,
        plain: true,
        paged: false,
        columns: [
          { key: "name", label: "Permissions", align: "left", interactive: true, tooltip: false }
        ]
      },
      slots: { "cell-name": '<label><input type="checkbox" /> View creator</label>' },
      global: { plugins: [ElementPlus, i18n] }
    });
    await nextTick();
    await flushPromises();
    expect(wrapper.find(".accessible-cell").exists()).toBe(false);
    expect(wrapper.find("input[type=checkbox]").exists()).toBe(true);
    expect(wrapper.get("th").classes()).toContain("is-left");
    expect(wrapper.get("td").classes()).toContain("is-left");
    wrapper.unmount();
  });
});

describe("DataTable centered slot roots", () => {
  it("shrinks a single flex root in a centered cell and leaves inline siblings and left cells alone", async () => {
    // Read the rule's selector from the component so a broken selector fails this test.
    const source = readFileSync(
      resolve(dirname(fileURLToPath(import.meta.url)), "../DataTable.vue"),
      "utf8"
    );
    const rule = /:deep\(\s*(td\.el-table__cell\.is-center[^)]*\)[^{]*?)\s*\)\s*\{([^}]*)\}/.exec(
      source
    );
    expect(rule).not.toBeNull();
    const selector = rule![1].replace(/\s+/g, " ");
    expect(rule![2]).toContain("width: fit-content;");

    const wrapper = mount(DataTable, {
      props: {
        tableId: "center-slot-root",
        rows: [{ id: "1", status: "paid", tags: "a", name: "Creator" }],
        total: 1,
        plain: true,
        paged: false,
        columns: [
          { key: "status", label: "状态", tooltip: false },
          { key: "tags", label: "标签", tooltip: false },
          { key: "name", label: "名称", align: "left", tooltip: false },
          { key: "actions", label: "操作" }
        ]
      },
      slots: {
        "cell-status": () => h("div", { class: "status-root", style: "display:flex" }, "Paid"),
        "cell-tags": () => [
          h("span", { "data-test": "tag-a" }, "A"),
          " ",
          h("span", { "data-test": "tag-b" }, "B")
        ],
        "cell-name": () => h("div", { class: "left-root", style: "display:flex" }, "Creator"),
        actions: () => h("div", { class: "actions-cell" }, "View")
      },
      global: { plugins: [ElementPlus, i18n] }
    });
    await nextTick();
    await flushPromises();

    expect(wrapper.get(".status-root").element.matches(selector)).toBe(true);
    expect(wrapper.get('[data-test="tag-a"]').element.matches(selector)).toBe(false);
    expect(wrapper.get('[data-test="tag-b"]').element.matches(selector)).toBe(false);
    expect(wrapper.get(".left-root").element.matches(selector)).toBe(false);
    const actions = wrapper.get(".actions-cell").element;
    expect(actions.closest("td")?.classList.contains("is-center")).toBe(true);
    expect(actions.matches(selector)).toBe(false);
    wrapper.unmount();
  });
});
