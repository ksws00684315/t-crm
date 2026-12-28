import { flushPromises, mount } from "@vue/test-utils";
import ElementPlus, { ElMessage, ElMessageBox } from "element-plus";
import { createPinia, setActivePinia } from "pinia";
import { KeepAlive, h, type VNode } from "vue";
import { RouterView, createMemoryHistory, createRouter } from "vue-router";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  listSyncHistory,
  listProductSyncTargets,
  getChangeValues,
  manuallySyncProduct,
  retrySyncTask
} from "@/api/product/product-update-log";
import {
  editSourceProduct,
  getSourceDetailBlocks,
  listRefreshTargets,
  getSourceProduct,
  listSourceProducts,
  listProductChildren,
  refreshSourceProduct,
  addSourceProduct,
  listPendingMothers,
  parseSourceIds,
  setSourceProductStatus,
  uploadSourceProductImage
} from "@/api/product/source-product";
import { listShops } from "@/api/product/shop";
import { i18n } from "@/locales";
import DataTable from "@/components/DataTable.vue";
import { useUserStore } from "@/stores/user";
import LinksPage from "../index.vue";
import SourceProductPage from "../SourceProductPage.vue";
import ProductUpdateLogPage from "../ProductUpdateLogPage.vue";

vi.mock("@/api/product/product-update-log");
vi.mock("@/api/product/source-product");
vi.mock("@/api/product/shop");

const product = {
  id: "31",
  productCode: "P000031",
  shopId: "3",
  shopName: "来源店",
  weidianShopId: "321",
  weidianItemId: "123456",
  name: "测试母链接",
  category: "服装鞋包 > 服装 > 男装",
  modelCount: 1,
  childCount: 1,
  imageUrl: "https://example.com/original.png",
  price: "12.00",
  priceCurrency: "CNY",
  status: 1 as const,
  createTime: "2026-12-12T00:00:00Z",
  adjustedAt: "2026-12-13T02:34:56Z",
  salesQuantity: "12",
  updateTime: null
};

async function openPage(permissions: string[]) {
  const pinia = createPinia();
  setActivePinia(pinia);
  useUserStore().user = {
    id: "1",
    username: "operator",
    nickname: "运营",
    email: null,
    role: "STAFF",
    postTemplate: "OPERATOR",
    permissions,
    dataScope: "ALL",
    tenantId: "1",
    tenantName: "默认公司",
    status: 1,
    lastLoginTime: null,
    createTime: "2026-12-12T00:00:00Z"
  };
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: "/product/links", name: "ProductLinks", component: LinksPage },
      {
        path: "/product/links/:id/update-log",
        name: "ProductLinkUpdateLog",
        component: ProductUpdateLogPage,
        props: route => ({ productId: String(route.params.id) })
      },
      {
        path: "/product/links/:id/edit",
        name: "ProductLinkEdit",
        component: SourceProductPage,
        props: route => ({ productId: String(route.params.id), startInEdit: true })
      },
      {
        path: "/product/links/:id",
        name: "ProductLinkDetail",
        component: SourceProductPage,
        props: route => ({
          productId: String(route.params.id),
          startInEdit: route.query.edit === "1"
        })
      }
    ]
  });
  await router.push("/product/links");
  const root = {
    render: () =>
      h(RouterView, null, {
        default: ({ Component }: { Component?: VNode }) => h(KeepAlive, null, () => Component)
      })
  };
  const wrapper = mount(root, {
    attachTo: document.body,
    global: { plugins: [pinia, ElementPlus, i18n, router] }
  });
  await flushPromises();
  return wrapper;
}

describe("Link management", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    i18n.global.locale.value = "zh-CN";
    vi.mocked(listPendingMothers).mockResolvedValue([]);
    vi.mocked(listSourceProducts).mockResolvedValue({
      items: [product],
      page: 1,
      size: 20,
      total: "1"
    });
    vi.mocked(getSourceDetailBlocks).mockResolvedValue([{ text: "测试详情", imageUrl: null }]);
    vi.mocked(getSourceProduct).mockResolvedValue(product);

    vi.mocked(editSourceProduct).mockResolvedValue(null);
    vi.mocked(uploadSourceProductImage).mockResolvedValue("https://example.com/new.png");
    vi.mocked(setSourceProductStatus).mockResolvedValue(null);
  });

  afterEach(() => {
    vi.restoreAllMocks();
    document.body.replaceChildren();
  });

  it("opens child bindings on demand and orders row actions", async () => {
    vi.mocked(listProductChildren).mockResolvedValue([
      {
        itemId: "998811",
        creatorName: "达人甲",
        creatorCode: "K001",
        shopName: "分店甲",
        shopCode: "S002"
      }
    ]);
    const page = await openPage(["product:view", "product:edit", "product:status"]);
    expect(page.text()).toContain("更新时间（北京）");
    expect(page.text()).toContain("10:34:56");
    expect(listProductChildren).not.toHaveBeenCalled();
    expect(page.findAll(".listing-actions button").map(b => b.text())).toEqual([
      "编辑商品",
      "下架",
      "拉取最新",
      "更新日志"
    ]);
    const count = page.get('[data-test="child-count"]');
    expect(count.text()).toBe("1");
    await count.trigger("click");
    await flushPromises();
    expect(listProductChildren).toHaveBeenCalledWith(product.id);
    expect(document.body.textContent).toContain("达人甲（K001）");
    expect(document.body.textContent).toContain("分店甲（S002）");
    expect(document.body.textContent).toContain("998811");
    page.unmount();
  });

  it("labels the adjusted-at column with Beijing timezone and sorts via adjustedOrder from page 1", async () => {
    const page = await openPage(["product:view"]);
    const table = page.getComponent(DataTable);
    const adjustedColumn = table
      .props("columns")
      .find((column: { key: string }) => column.key === "adjustedAt") as {
      label: string;
      minWidth: number;
      sortable: boolean;
    };
    expect(adjustedColumn).toMatchObject({
      label: "更新时间（北京）",
      minWidth: 180,
      sortable: true
    });

    i18n.global.locale.value = "en-US";
    await flushPromises();
    expect(
      page
        .getComponent(DataTable)
        .props("columns")
        .find((column: { key: string }) => column.key === "adjustedAt")?.label
    ).toBe("Updated (Beijing)");
    i18n.global.locale.value = "zh-CN";
    await flushPromises();

    page.getComponent(DataTable).vm.$emit("update:page", 3);
    await flushPromises();
    expect(listSourceProducts).toHaveBeenLastCalledWith(expect.objectContaining({ page: 3 }));

    page.getComponent(DataTable).vm.$emit("sortChange", {
      prop: "adjustedAt",
      order: "ascending"
    });
    await flushPromises();
    expect(listSourceProducts).toHaveBeenLastCalledWith(
      expect.objectContaining({ adjustedOrder: "asc", page: 1 })
    );

    page.getComponent(DataTable).vm.$emit("sortChange", {
      prop: "adjustedAt",
      order: "descending"
    });
    await flushPromises();
    expect(listSourceProducts).toHaveBeenLastCalledWith(
      expect.objectContaining({ adjustedOrder: "desc", page: 1 })
    );

    page.getComponent(DataTable).vm.$emit("update:page", 2);
    await flushPromises();
    page.getComponent(DataTable).vm.$emit("sortChange", {
      prop: "adjustedAt",
      order: null
    });
    await flushPromises();
    expect(listSourceProducts).toHaveBeenLastCalledWith(
      expect.objectContaining({ adjustedOrder: undefined, page: 1 })
    );
    page.unmount();
  });

  it("shows a reduced read-only product record", async () => {
    const page = await openPage(["product:view"]);
    expect(page.find('[data-test="source-product-edit"]').exists()).toBe(false);
    await page.get('[data-test="source-product-detail"]').trigger("click");
    await flushPromises();
    expect(getSourceProduct).toHaveBeenCalledWith("31");
    expect(page.text()).toContain("来源店铺");
    expect(page.text()).toContain("母商品ID");
    expect(page.text()).not.toContain("关联的有效子链接");
    page.unmount();
  });

  it("opens update history and requests a manual pull and sync", async () => {
    const pageInfo = { total: "1", page: 1, size: 10 };
    vi.spyOn(ElMessageBox, "confirm").mockResolvedValue("confirm" as never);
    vi.mocked(listSyncHistory).mockResolvedValue({
      ...pageInfo,
      items: [
        {
          productId: "31",
          itemId: "123456",
          title: "测试母链接",
          revision: "4",
          source: "WEIDIAN",
          changedFields: "detail",
          updateTime: "2026-12-13T06:30:00Z",
          taskId: "42",
          taskTime: "2026-12-13T06:30:00Z",
          triggerType: "DETAIL_CHANGE",
          status: "failed",
          failure: null,
          successCount: 1,
          failCount: 0,
          skipCount: 0,
          totalCount: 1
        }
      ]
    });
    vi.mocked(getChangeValues).mockResolvedValue(null);
    vi.mocked(listProductSyncTargets).mockResolvedValue({
      ...pageInfo,
      items: [
        {
          id: "77",
          targetType: "COPY",
          kolName: "测试达人",
          kolId: "9",
          kolCode: "K009",
          shopName: "子店铺",
          weidianItemId: "5566",
          status: "success",
          errorMessage: null,
          remark: null,
          finishedAt: "2026-12-13T06:30:01Z"
        }
      ]
    });
    vi.mocked(refreshSourceProduct).mockResolvedValue(product);
    vi.mocked(manuallySyncProduct).mockResolvedValue(null);
    const page = await openPage(["product:view", "product:edit"]);
    await page.get('[data-test="source-product-update-log"]').trigger("click");
    await flushPromises();
    expect(page.text()).toContain("母链接更新");
    await page
      .findAll("button")
      .find(button => button.text() === "重试任务")!
      .trigger("click");
    await flushPromises();
    expect(retrySyncTask).toHaveBeenCalledWith("42");
    expect(page.text()).toContain("图文");
    await page
      .findAll("button")
      .find(button => button.text() === "查看明细")
      ?.trigger("click");
    await flushPromises();
    await vi.waitFor(() => expect(document.body.textContent).toContain("测试达人"));
    expect(listProductSyncTargets).toHaveBeenCalledWith("42", 1, 50, "", "");
    await page
      .findAll("button")
      .find(button => button.text() === "手动拉取更新")
      ?.trigger("click");
    await flushPromises();
    expect(refreshSourceProduct).toHaveBeenCalledWith("31");
    await page
      .findAll("button")
      .find(button => button.text() === "手动同步")
      ?.trigger("click");
    await flushPromises();
    expect(manuallySyncProduct).toHaveBeenCalledWith("31");
    page.unmount();
  });

  it("saves the edited title, ordered gallery and SKU price and stock with the current revision", async () => {
    const originalImages = [
      "https://example.com/source.png",
      ...Array.from({ length: 12 }, (_, i) => `https://example.com/image-${i}.png`)
    ];
    vi.mocked(getSourceProduct).mockResolvedValue({
      ...product,
      remoteLoaded: true,
      revision: "9",
      images: originalImages,
      skus: [
        {
          merchantCode: "OLD",
          id: "5",
          attrValues: [{ attrTitle: "Color", attrValue: "White" }],
          price: "12.00",
          stock: 5,
          imageUrl: null
        }
      ]
    });
    const page = await openPage(["product:view", "product:edit"]);
    await page.get('[data-test="source-product-edit"]').trigger("click");
    await flushPromises();
    expect(page.text()).toContain("商品编辑");
    expect(page.text()).toContain("型号/价格");
    expect(page.text()).toContain("测试详情");
    expect(page.text()).toContain("服装鞋包 > 服装 > 男装");
    expect(page.get(".source-gallery img").attributes("src")).toBe(
      "https://example.com/source.png"
    );
    expect(page.get("textarea").attributes("maxlength")).toBe("100");
    await page.get("textarea").setValue(" 新标题 ");
    const picker = page.get<HTMLInputElement>('input[type="file"]');
    const openPicker = vi.spyOn(picker.element, "click");
    await page.get(".source-gallery__add").trigger("click");
    expect(openPicker).toHaveBeenCalledOnce();
    expect(picker.element.multiple).toBe(true);
    const files = [
      new File(["image"], "new.png", { type: "image/png" }),
      new File(["image"], "second.jpg", { type: "image/jpeg" })
    ];
    Object.defineProperty(picker.element, "files", {
      configurable: true,
      value: [...files, files[0]]
    });
    await picker.trigger("change");
    expect(uploadSourceProductImage).not.toHaveBeenCalled();
    Object.defineProperty(picker.element, "files", { value: files });
    await picker.trigger("change");
    await flushPromises();
    expect(uploadSourceProductImage).toHaveBeenNthCalledWith(1, "31", files[0]);
    expect(uploadSourceProductImage).toHaveBeenNthCalledWith(2, "31", files[1]);
    expect(page.find(".source-gallery .source-gallery__add").exists()).toBe(false);
    await page.findAll(".source-gallery__remove")[12].trigger("click");
    expect(page.find(".source-gallery .source-gallery__add").exists()).toBe(true);
    expect(page.get(".sku-actions").text()).toContain("新增 SKU");
    const skuTable = page.get(".el-table");
    await skuTable.get(".el-switch").trigger("click");
    await page.get(".edit-actions .el-button--primary").trigger("click");
    await flushPromises();
    expect(editSourceProduct).not.toHaveBeenCalled();
    await page.get(".sku-actions button").trigger("click");
    const code = skuTable.get<HTMLInputElement>(
      '[data-test="sku-code"] input, input[data-test="sku-code"]'
    );
    expect(code.element.value).toBe("OLD");
    await code.setValue("001-A");
    await skuTable.get('thead input[inputmode="decimal"]').setValue("79.50");
    await skuTable.get('thead input[inputmode="decimal"]').trigger("change");
    await skuTable.get('thead input[role="spinbutton"]').setValue("100");
    await skuTable.get('thead input[role="spinbutton"]').trigger("change");
    const save = page.findAll("button").find(button => button.text() === "保存");
    expect(save).toBeDefined();
    await save?.trigger("click");
    await flushPromises();
    expect(editSourceProduct).toHaveBeenCalledWith("31", {
      name: "新标题",
      category: product.category,
      rate: null,
      images: [
        ...originalImages.slice(0, -1),
        "https://example.com/new.png",
        "https://example.com/new.png"
      ],
      price: "79.50",
      stock: null,
      skus: [{ id: "5", price: "79.50", stock: 100, merchantCode: "001-A" }],
      expectedRevision: "9"
    });
    expect(listSourceProducts).toHaveBeenCalledTimes(2);
    page.unmount();
  });

  it("groups the model table by colour and orders each group by apparel size", async () => {
    const variant = (id: string, attributes: Array<[string, string]>) => ({
      id,
      attrValues: attributes.map(([attrTitle, attrValue]) => ({ attrTitle, attrValue })),
      price: "12.00",
      stock: 5,
      imageUrl: null
    });
    vi.mocked(getSourceProduct).mockResolvedValue({
      ...product,
      remoteLoaded: true,
      revision: "9",
      skus: [
        variant("1", [
          ["尺码", "L"],
          ["颜色", "红"]
        ]),
        variant("2", [
          ["尺码", "S"],
          ["颜色", "红"]
        ]),
        variant("3", [
          ["尺码", "XL"],
          ["颜色", "蓝"]
        ]),
        variant("4", [
          ["尺码", "XL"],
          ["颜色", "红"]
        ]),
        variant("5", [
          ["尺码", "M"],
          ["颜色", "红"]
        ]),
        variant("6", [
          ["尺码", "S"],
          ["颜色", "蓝"]
        ]),
        variant("7", [["尺码", "M"]]),
        variant("8", [["颜色", "红"]])
      ]
    });
    const page = await openPage(["product:view", "product:edit"]);
    await page.get('[data-test="source-product-edit"]').trigger("click");
    await flushPromises();
    const rows = page
      .get(".sku-table")
      .findAll(".el-table__body-wrapper tbody tr")
      .map(row =>
        row
          .findAll(".el-table__cell")
          .slice(0, 2)
          .map(cell => cell.text())
      );
    expect(rows).toEqual([
      ["红", "S"],
      ["红", "M"],
      ["红", "L"],
      ["红", "XL"],
      ["红", "—"],
      ["蓝", "S"],
      ["蓝", "XL"],
      ["—", "M"]
    ]);
    page.unmount();
  });

  it("sends independent product name and item ID and loads the model summary", async () => {
    const page = await openPage(["product:view"]);
    const inputs = page.findAll(".link-filters input");
    await inputs[0].setValue("测试母链接");
    await inputs[1].setValue("123456");
    await page.get('[data-test="search"]').trigger("click");
    await flushPromises();
    expect(listSourceProducts).toHaveBeenLastCalledWith(
      expect.objectContaining({ name: "测试母链接", itemId: "123456", page: 1 })
    );
    expect(page.get('[data-test="source-product-variants"]').text()).toContain("共 1 个型号");
    page.unmount();
  });

  it("shows the model price range in the list price column", async () => {
    vi.mocked(listSourceProducts).mockResolvedValue({
      items: [{ ...product, modelCount: 3, minPrice: "0.01", maxPrice: "100.00" }],
      page: 1,
      size: 20,
      total: "1"
    });
    const page = await openPage(["product:view"]);
    const cells = page
      .findAll(".el-table__body-wrapper tbody tr")[0]
      .findAll(".el-table__cell")
      .map(cell => cell.text());
    expect(cells[1]).toBe("¥0.01~100");
    page.unmount();
  });

  it("keeps the single price when models share one price or the product has no models", async () => {
    vi.mocked(listSourceProducts).mockResolvedValue({
      items: [
        { ...product, id: "31", minPrice: "12.00", maxPrice: "12.00" },
        { ...product, id: "32", minPrice: null, maxPrice: null }
      ],
      page: 1,
      size: 20,
      total: "2"
    });
    const page = await openPage(["product:view"]);
    const rows = page.findAll(".el-table__body-wrapper tbody tr");
    expect(rows[0].findAll(".el-table__cell")[1].text()).toBe("¥12.00");
    expect(rows[1].findAll(".el-table__cell")[1].text()).toBe("¥12.00");
    page.unmount();
  });

  it("adds a model from existing attribute values and submits attrValues without id", async () => {
    const sku = (id: string, color: string, size: string) => ({
      id,
      attrValues: [
        { attrTitle: "颜色", attrValue: color },
        { attrTitle: "尺码", attrValue: size }
      ],
      price: "12.00",
      stock: 5,
      imageUrl: null
    });
    vi.mocked(getSourceProduct).mockResolvedValue({
      ...product,
      remoteLoaded: true,
      revision: "9",
      images: ["https://example.com/source.png"],
      skus: [sku("5", "红", "S"), sku("6", "蓝", "M")]
    });
    const page = await openPage(["product:view", "product:edit"]);
    await page.get('[data-test="source-product-edit"]').trigger("click");
    await flushPromises();
    const addButton = page
      .findAllComponents({ name: "ElButton" })
      .find(button => button.text() === "新增 SKU");
    await addButton?.trigger("click");
    await flushPromises();
    const selects = page.findAllComponents({ name: "ElSelect" });
    expect(selects).toHaveLength(2);
    expect(
      selects[0].findAllComponents({ name: "ElOption" }).map(option => option.props("label"))
    ).toEqual(["红", "蓝"]);
    expect(
      selects[1].findAllComponents({ name: "ElOption" }).map(option => option.props("value"))
    ).toEqual(["S", "M"]);
    selects[0].vm.$emit("update:modelValue", "蓝");
    selects[1].vm.$emit("update:modelValue", "S");
    await flushPromises();
    const confirm = page
      .findAllComponents({ name: "ElButton" })
      .find(button => button.text() === "确定");
    await confirm?.trigger("click");
    await flushPromises();
    const save = page
      .findAllComponents({ name: "ElButton" })
      .find(button => button.text() === "保存");
    await save?.trigger("click");
    await flushPromises();
    expect(editSourceProduct).toHaveBeenCalledWith(
      "31",
      expect.objectContaining({
        skus: [
          { id: "5", price: "12.00", stock: 5 },
          { id: "6", price: "12.00", stock: 5 },
          {
            attrValues: [
              { attrTitle: "颜色", attrValue: "蓝" },
              { attrTitle: "尺码", attrValue: "S" }
            ],
            price: "12.00",
            stock: 0
          }
        ]
      })
    );
    page.unmount();
  });

  it("deletes a model and omits it from the payload and disables deleting the last row", async () => {
    vi.spyOn(ElMessageBox, "confirm").mockResolvedValue("confirm" as never);
    const sku = (id: string, color: string, size: string) => ({
      id,
      attrValues: [
        { attrTitle: "颜色", attrValue: color },
        { attrTitle: "尺码", attrValue: size }
      ],
      price: "12.00",
      stock: 5,
      imageUrl: null
    });
    vi.mocked(getSourceProduct).mockResolvedValue({
      ...product,
      remoteLoaded: true,
      revision: "9",
      images: ["https://example.com/source.png"],
      skus: [sku("5", "红", "S"), sku("6", "蓝", "M")]
    });
    const page = await openPage(["product:view", "product:edit"]);
    await page.get('[data-test="source-product-edit"]').trigger("click");
    await flushPromises();
    const deleteButtons = () =>
      page.findAllComponents({ name: "ElButton" }).filter(button => button.text() === "删除型号");
    expect(deleteButtons()).toHaveLength(2);
    await deleteButtons()[0].trigger("click");
    await flushPromises();
    expect(deleteButtons()).toHaveLength(1);
    expect(deleteButtons()[0].attributes("disabled")).toBeDefined();
    const save = page
      .findAllComponents({ name: "ElButton" })
      .find(button => button.text() === "保存");
    await save?.trigger("click");
    await flushPromises();
    expect(editSourceProduct).toHaveBeenCalledWith(
      "31",
      expect.objectContaining({ skus: [{ id: "6", price: "12.00", stock: 5 }] })
    );
    page.unmount();
  });

  it("uses stored SKU pictures and permits editing while a deleted model awaits sync", async () => {
    const sku = (id: string, size: string) => ({
      id,
      attrValues: [{ attrTitle: "Size", attrValue: size }],
      imageUrl: null,
      price: "12.00",
      stock: 5
    });
    vi.mocked(getSourceProduct).mockResolvedValue({
      ...product,
      remoteLoaded: true,
      revision: "9",
      images: ["https://example.com/product.png"],
      modelCount: 3,
      skus: [sku("5", "S"), sku("6", "M")].map(row => ({
        ...row,
        imageUrl: "https://example.com/" + row.attrValues[0].attrValue + ".png"
      }))
    });
    const page = await openPage(["product:view", "product:edit"]);
    await page.get('[data-test="source-product-edit"]').trigger("click");
    await flushPromises();
    expect(refreshSourceProduct).not.toHaveBeenCalled();
    expect(page.text()).not.toContain("型号或库存信息不完整");
    expect(page.findAll(".sku-image-tile img").map(img => img.attributes("src"))).toEqual([
      "https://example.com/S.png",
      "https://example.com/M.png"
    ]);
    page.unmount();
  });

  it("never submits a default zero for unknown stock", async () => {
    vi.mocked(getSourceProduct).mockResolvedValue({
      ...product,
      remoteLoaded: true,
      revision: "9",
      stock: null,
      price: "12.00",
      images: ["https://example.com/source.png"],
      skus: []
    });
    const page = await openPage(["product:view", "product:edit"]);
    await page.get('[data-test="source-product-edit"]').trigger("click");
    await flushPromises();
    const save = page.findAll("button").find(button => button.text() === "保存");
    expect(save).toBeDefined();
    await save!.trigger("click");
    await flushPromises();
    expect(editSourceProduct).not.toHaveBeenCalled();
    page.unmount();
  });

  it("still blocks saving when a model image is changed", async () => {
    vi.mocked(getSourceProduct).mockResolvedValue({
      ...product,
      remoteLoaded: true,
      revision: "9",
      images: ["https://example.com/source.png"],
      skus: [
        {
          id: "5",
          attrValues: [{ attrTitle: "颜色", attrValue: "红" }],
          price: "12.00",
          stock: 5,
          imageUrl: null
        }
      ]
    });
    const page = await openPage(["product:view", "product:edit"]);
    await page.get('[data-test="source-product-edit"]').trigger("click");
    await flushPromises();
    await page.get(".sku-image-add").trigger("click");
    const picker = page.findAll('input[type="file"]')[1];
    Object.defineProperty(picker.element, "files", {
      configurable: true,
      value: [new File(["image"], "sku.png", { type: "image/png" })]
    });
    await picker.trigger("change");
    await vi.waitFor(() => expect(page.find(".sku-image-tile img").exists()).toBe(true));
    const save = page
      .findAllComponents({ name: "ElButton" })
      .find(button => button.text() === "保存");
    await save?.trigger("click");
    await flushPromises();
    expect(editSourceProduct).not.toHaveBeenCalled();
    page.unmount();
  });

  it("only refreshes explicit targets after confirmation and ignores filters for all", async () => {
    const confirm = vi
      .spyOn(ElMessageBox, "confirm")
      .mockRejectedValueOnce("cancel")
      .mockRejectedValueOnce("cancel")
      .mockResolvedValue("confirm" as never);
    vi.mocked(listRefreshTargets).mockResolvedValue(["31", "32", "31"]);
    vi.mocked(refreshSourceProduct).mockResolvedValue(product);
    const page = await openPage(["product:view", "product:edit"]);
    expect(page.get('[data-test="source-product-variants"]').element.tagName).toBe("SPAN");
    const one = page.get('[data-test="source-product-update"]');
    const all = page.get('[data-test="source-pull-all"]');
    await one.trigger("click");
    await flushPromises();
    await all.trigger("click");
    await flushPromises();
    expect(confirm.mock.calls[0][0]).toContain("本条链接");
    expect(confirm.mock.calls[1][0]).toContain("所有链接");
    expect(listRefreshTargets).not.toHaveBeenCalled();
    expect(refreshSourceProduct).not.toHaveBeenCalled();
    await one.trigger("click");
    await flushPromises();
    expect(refreshSourceProduct).toHaveBeenCalledWith("31");
    await all.trigger("click");
    await flushPromises();
    expect(vi.mocked(refreshSourceProduct).mock.calls).toEqual([["31"], ["31"], ["32"]]);
    page.unmount();
  });

  it("blocks a legacy zero-stock item with a missing model baseline", async () => {
    vi.mocked(getSourceProduct).mockResolvedValue({
      ...product,
      revision: "8",
      remoteLoaded: false,
      stock: 0,
      skus: [],
      modelCount: 24
    });
    const page = await openPage(["product:view", "product:edit"]);
    await page.get('[data-test="source-product-edit"]').trigger("click");
    await flushPromises();
    expect(page.text()).toContain("型号或库存信息不完整");
    expect(refreshSourceProduct).not.toHaveBeenCalled();
    page.unmount();
  });

  it("shows incomplete model information on the read-only page instead of a single model", async () => {
    const reason =
      "微店当前未返回商品属性定义（attrList），无法读取型号属性。请先在微店后台新增或重新保存型号使属性定义恢复，再点「从微店刷新」。";
    vi.mocked(getSourceProduct).mockResolvedValue({
      ...product,
      revision: "8",
      remoteLoaded: false,
      syncStatus: "FAILED",
      lastError: reason,
      stock: null,
      skus: [],
      modelCount: 24
    });
    const page = await openPage(["product:view"]);
    await page.get('[data-test="source-product-detail"]').trigger("click");
    await flushPromises();
    const alert = page.get('[data-test="source-product-model-incomplete"]');
    expect(alert.text()).toContain("型号信息读取不完整");
    expect(alert.text()).toContain(reason);
    expect(page.text()).not.toContain("统一型号");
    page.unmount();
  });

  it("shows recovery guidance instead of single-model controls when a baseline is missing", async () => {
    vi.mocked(getSourceProduct).mockResolvedValue({
      ...product,
      revision: "8",
      remoteLoaded: false,
      stock: 0,
      skus: [],
      modelCount: 24
    });
    const page = await openPage(["product:view", "product:edit"]);
    await page.get('[data-test="source-product-edit"]').trigger("click");
    await flushPromises();
    const alert = page.get('[data-test="source-product-model-incomplete"]');
    expect(alert.text()).toContain("型号信息读取不完整");
    expect(alert.text()).toContain("微店后台");
    expect(page.text()).not.toContain("统一型号");
    expect(page.text()).toContain("型号或库存信息不完整");
    page.unmount();
  });

  it("treats model rows without readable attributes as incomplete", async () => {
    vi.mocked(getSourceProduct).mockResolvedValue({
      ...product,
      remoteLoaded: true,
      revision: "9",
      stock: null,
      skus: [
        {
          id: "5",
          attrValues: [],
          price: "12.00",
          stock: 5,
          imageUrl: null
        }
      ]
    });
    const page = await openPage(["product:view", "product:edit"]);
    await page.get('[data-test="source-product-edit"]').trigger("click");
    await flushPromises();
    const alert = page.get('[data-test="source-product-model-incomplete"]');
    expect(alert.text()).toContain("型号信息读取不完整");
    expect(page.text()).not.toContain("统一型号");
    page.unmount();
  });

  it("keeps the normal single-model display for a complete item without models", async () => {
    vi.mocked(getSourceProduct).mockResolvedValue({
      ...product,
      remoteLoaded: true,
      revision: "9",
      stock: 5,
      price: "12.00",
      images: ["https://example.com/source.png"],
      skus: []
    });
    const page = await openPage(["product:view", "product:edit"]);
    await page.get('[data-test="source-product-edit"]').trigger("click");
    await flushPromises();
    expect(page.find('[data-test="source-product-model-incomplete"]').exists()).toBe(false);
    expect(page.get(".el-radio.is-checked").text()).toContain("统一型号");
    expect(page.text()).toContain("价格与库存");
    page.unmount();
  });

  it("keeps the normal model table for a complete item with models", async () => {
    vi.mocked(getSourceProduct).mockResolvedValue({
      ...product,
      remoteLoaded: true,
      revision: "9",
      images: ["https://example.com/source.png"],
      skus: [
        {
          id: "5",
          attrValues: [{ attrTitle: "颜色", attrValue: "红" }],
          price: "12.00",
          stock: 5,
          imageUrl: null
        }
      ]
    });
    const page = await openPage(["product:view", "product:edit"]);
    await page.get('[data-test="source-product-edit"]').trigger("click");
    await flushPromises();
    expect(page.find('[data-test="source-product-model-incomplete"]').exists()).toBe(false);
    expect(page.get(".el-radio.is-checked").text()).toContain("多级型号");
    expect(page.get(".sku-table").text()).toContain("红");
    page.unmount();
  });

  it("loads registered IDs locally without importing details on open", async () => {
    vi.mocked(listShops).mockResolvedValue([
      { id: "3", shopName: "来源店", shopCode: "A", status: 1, channel: "WEIDIAN" }
    ]);
    vi.mocked(listPendingMothers).mockResolvedValue([{ shopId: "3", itemId: "123456" }]);
    const page = await openPage(["product:view", "product:edit"]);
    expect(listPendingMothers).not.toHaveBeenCalled();
    await page.get('[data-test="source-add"]').trigger("click");
    await flushPromises();
    expect(listPendingMothers).toHaveBeenCalledOnce();
    expect(document.querySelector('[data-test="pending-mothers"]')).toBeTruthy();
    expect(addSourceProduct).not.toHaveBeenCalled();
    page.unmount();
  });

  it("validates a sheet first and only imports unique IDs after confirmation", async () => {
    vi.mocked(listShops).mockResolvedValue([
      { id: "3", shopName: "来源店", shopCode: "A", status: 1, channel: "WEIDIAN" }
    ]);
    vi.mocked(parseSourceIds)
      .mockResolvedValueOnce(["bad"])
      .mockResolvedValueOnce(["123", "123", "456"]);
    vi.mocked(addSourceProduct)
      .mockRejectedValueOnce(new Error("已存在"))
      .mockResolvedValueOnce("32");
    const page = await openPage(["product:view", "product:edit"]);
    await page.get('[data-test="source-add"]').trigger("click");
    await flushPromises();
    document.querySelector<HTMLInputElement>('[data-test="batch-mode"] input')!.click();
    await flushPromises();
    expect(document.querySelector('[data-test="download-ids"]')?.getAttribute("href")).toBe(
      "/product-ids.xlsx"
    );
    const file = document.querySelector<HTMLInputElement>('[data-test="batch-file"]')!;
    Object.defineProperty(file, "files", { value: [new File([""], "items.xlsx")] });
    file.dispatchEvent(new Event("change"));
    await flushPromises();
    const submit = document.querySelector<HTMLButtonElement>('[data-test="source-add-submit"]')!;
    expect(submit.disabled).toBe(true);
    file.dispatchEvent(new Event("change"));
    await flushPromises();
    expect(addSourceProduct).not.toHaveBeenCalled();
    submit.click();
    await flushPromises();
    expect(vi.mocked(addSourceProduct).mock.calls).toEqual([
      ["3", "123"],
      ["3", "456"]
    ]);
    expect(document.body.textContent).toContain("123 · 已存在");
    page.unmount();
  });

  it("adds one existing item from an enabled shop", async () => {
    vi.mocked(listShops).mockResolvedValue([
      { id: "3", shopName: "来源店", shopCode: "A", status: 1, channel: "WEIDIAN" }
    ]);
    vi.mocked(addSourceProduct).mockResolvedValue("31");
    const page = await openPage(["product:view", "product:edit"]);
    await page.get('[data-test="source-add"]').trigger("click");
    await flushPromises();
    const input = document.querySelector<HTMLInputElement>(
      '[data-test="source-add-id"] input, input[data-test="source-add-id"]'
    )!;
    input.value = "123456";
    input.dispatchEvent(new Event("input"));
    await flushPromises();
    document.querySelector<HTMLButtonElement>('[data-test="source-add-submit"]')!.click();
    await flushPromises();
    expect(addSourceProduct).toHaveBeenCalledWith("3", "123456");
    expect(listSourceProducts).toHaveBeenLastCalledWith(
      expect.objectContaining({ itemId: "123456" })
    );
    page.unmount();
  });

  it("submits only selected products needing a status change after confirmation", async () => {
    vi.mocked(listSourceProducts).mockResolvedValue({
      items: [product, { ...product, id: "32", status: 0 }],
      total: "2",
      page: 1,
      size: 20
    });
    const confirm = vi
      .spyOn(ElMessageBox, "confirm")
      .mockRejectedValueOnce("cancel")
      .mockResolvedValue("confirm" as never);
    const page = await openPage(["product:view", "product:status"]);
    page.get<HTMLInputElement>('thead input[type="checkbox"]').element.click();
    await flushPromises();
    const off = await vi.waitFor(() => page.get('[data-test="batch-status-0"]'));
    await off.trigger("click");
    await flushPromises();
    expect(setSourceProductStatus).not.toHaveBeenCalled();
    await off.trigger("click");
    await flushPromises();
    expect(confirm).toHaveBeenCalledTimes(2);
    expect(setSourceProductStatus).toHaveBeenCalledExactlyOnceWith("31", 0);
    page.unmount();
  });

  it("confirms putting an off-sale item back on sale", async () => {
    vi.mocked(listSourceProducts).mockResolvedValue({
      items: [{ ...product, status: 0 }],
      page: 1,
      size: 20,
      total: "1"
    });
    vi.spyOn(ElMessageBox, "confirm").mockResolvedValue("confirm" as never);
    const page = await openPage(["product:view", "product:status"]);
    expect(page.find('[data-test="source-add"]').exists()).toBe(false);
    await page.get('[data-test="source-product-on-sale"]').trigger("click");
    await flushPromises();
    expect(setSourceProductStatus).toHaveBeenCalledWith("31", 1);
    page.unmount();
  });

  it("shows the last sync failure reason on the detail page", async () => {
    const reason =
      "微店当前未返回商品属性定义（attrList），无法读取型号属性。请先在微店后台新增或重新保存型号使属性定义恢复，再点「从微店刷新」。";
    vi.mocked(getSourceProduct).mockResolvedValue({
      ...product,
      revision: "8",
      remoteLoaded: false,
      syncStatus: "FAILED",
      lastError: reason,
      stock: null
    });
    const page = await openPage(["product:view", "product:edit"]);
    await page.get('[data-test="source-product-edit"]').trigger("click");
    await flushPromises();
    expect(page.get('[data-test="source-product-sync-failure"]').text()).toContain(reason);
    expect(page.text()).not.toContain("型号或库存信息不完整");
    page.unmount();
  });

  it("shows the failed sync state with its reason entry in the product list", async () => {
    vi.mocked(listSourceProducts).mockResolvedValue({
      items: [
        {
          ...product,
          syncStatus: "FAILED",
          lastError: "微店当前未返回商品属性定义（attrList）"
        }
      ],
      page: 1,
      size: 20,
      total: "1"
    });
    vi.mocked(listSyncHistory).mockResolvedValue({
      items: [],
      page: 1,
      size: 10,
      total: "0"
    });
    const page = await openPage(["product:view", "product:edit"]);
    const failed = page.get('[data-test="source-product-sync-failed"]');
    expect(failed.text()).toContain("同步失败");
    expect(failed.attributes("aria-label")).toContain("attrList");
    await failed.trigger("click");
    await flushPromises();
    expect(page.text()).toContain("母链接更新与同步日志");
    page.unmount();
  });

  it("reports a failed refresh with its real reason instead of success", async () => {
    const reason =
      "微店当前未返回商品属性定义（attrList），无法读取型号属性。请先在微店后台新增或重新保存型号使属性定义恢复，再点「从微店刷新」。";
    vi.spyOn(ElMessageBox, "confirm").mockResolvedValue("confirm" as never);
    const error = vi.spyOn(ElMessage, "error");
    vi.mocked(refreshSourceProduct).mockResolvedValue({
      ...product,
      remoteLoaded: false,
      syncStatus: "FAILED",
      lastError: reason
    });
    const page = await openPage(["product:view", "product:edit"]);
    await page.get('[data-test="source-product-update"]').trigger("click");
    await flushPromises();
    expect(refreshSourceProduct).toHaveBeenCalledWith("31");
    expect(error).toHaveBeenCalledWith(reason);
    page.unmount();
  });

  it("shows the sync failure reason when a refresh produced no task", async () => {
    const reason =
      "微店当前未返回商品属性定义（attrList），无法读取型号属性。请先在微店后台新增或重新保存型号使属性定义恢复，再点「从微店刷新」。";
    vi.mocked(getSourceProduct).mockResolvedValue({
      ...product,
      remoteLoaded: false,
      syncStatus: "FAILED",
      lastError: reason
    });
    vi.mocked(listSyncHistory).mockResolvedValue({
      items: [
        {
          productId: "31",
          itemId: "123456",
          title: "测试母链接",
          revision: "5",
          source: "WEIDIAN",
          changedFields: "name",
          updateTime: "2026-12-17T04:36:44Z",
          taskId: null,
          taskTime: null,
          triggerType: null,
          status: null,
          failure: null,
          successCount: 0,
          failCount: 0,
          skipCount: 0,
          totalCount: 0
        }
      ],
      page: 1,
      size: 10,
      total: "1"
    });
    const page = await openPage(["product:view", "product:edit"]);
    await page.get('[data-test="source-product-update-log"]').trigger("click");
    await flushPromises();
    expect(page.get('[data-test="update-log-sync-failure"]').text()).toContain(reason);
    expect(page.text()).not.toContain("本次更新未生成同步任务");
    expect(page.text().split(reason).length - 1).toBe(1);
    page.unmount();
  });

  it("keeps the normal no-task hint for a successful refresh without changes", async () => {
    vi.mocked(listSyncHistory).mockResolvedValue({
      items: [
        {
          productId: "31",
          itemId: "123456",
          title: "测试母链接",
          revision: "5",
          source: "WEIDIAN",
          changedFields: "name",
          updateTime: "2026-12-17T04:36:44Z",
          taskId: null,
          taskTime: null,
          triggerType: null,
          status: null,
          failure: null,
          successCount: 0,
          failCount: 0,
          skipCount: 0,
          totalCount: 0
        }
      ],
      page: 1,
      size: 10,
      total: "1"
    });
    const page = await openPage(["product:view", "product:edit"]);
    await page.get('[data-test="source-product-update-log"]').trigger("click");
    await flushPromises();
    expect(page.text()).toContain("本次更新未生成同步任务");
    expect(page.find('[data-test="update-log-sync-failure"]').exists()).toBe(false);
    page.unmount();
  });

  it("confirms off-sale and hides manual deletion", async () => {
    const confirm = vi
      .spyOn(ElMessageBox, "confirm")
      .mockRejectedValueOnce("cancel")
      .mockResolvedValue("confirm" as never);
    const page = await openPage(["product:view", "product:edit", "product:status"]);
    await page.get('[data-test="source-product-off-sale"]').trigger("click");
    await flushPromises();
    expect(setSourceProductStatus).not.toHaveBeenCalled();
    await page.get('[data-test="source-product-off-sale"]').trigger("click");
    await flushPromises();
    expect(setSourceProductStatus).toHaveBeenCalledWith("31", 0);
    expect(page.find('[data-test="source-product-delete"]').exists()).toBe(false);
    expect(confirm).toHaveBeenCalledTimes(2);
    page.unmount();
  });
});
