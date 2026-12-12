import { flushPromises, mount } from "@vue/test-utils";
import ElementPlus, { ElMessageBox } from "element-plus";
import { createPinia, setActivePinia } from "pinia";
import { KeepAlive, h, type VNode } from "vue";
import { RouterView, createMemoryHistory, createRouter } from "vue-router";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { listKolItems } from "@/api/product/kol-item";
import {
  deleteSourceProduct,
  editSourceProduct,
  getSourceDetailBlocks,
  getSourceInventory,
  getSourceProduct,
  listSourceProducts,
  takeSourceProductOffSale,
  uploadSourceProductImage
} from "@/api/product/source-product";
import { i18n } from "@/locales";
import { useUserStore } from "@/stores/user";
import LinksPage from "../index.vue";
import SourceProductPage from "../SourceProductPage.vue";

vi.mock("@/api/product/kol-item");
vi.mock("@/api/product/source-product");

const product = {
  id: "31",
  productCode: "P000031",
  shopId: "3",
  shopName: "来源店",
  weidianShopId: "321",
  weidianItemId: "123456",
  name: "测试母链接",
  category: null,
  imageUrl: "https://example.com/original.png",
  price: "12.00",
  priceCurrency: "CNY",
  status: 1 as const,
  createTime: "2026-12-12T00:00:00Z",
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
    vi.mocked(listSourceProducts).mockResolvedValue({
      items: [product],
      page: 1,
      size: 20,
      total: "1"
    });
    vi.mocked(getSourceInventory).mockResolvedValue({
      stock: "5",
      images: ["https://example.com/source.png"],
      categoryPath: "服装鞋包 > 服装 > 男装",
      variants: [{ name: "白色 / M", price: "12.00", stock: 5, code: "SKU-1" }]
    });
    vi.mocked(getSourceDetailBlocks).mockResolvedValue([{ text: "测试详情", imageUrl: null }]);
    vi.mocked(getSourceProduct).mockResolvedValue(product);
    vi.mocked(listKolItems).mockResolvedValue({ items: [], page: 1, size: 10, total: "0" });
    vi.mocked(editSourceProduct).mockResolvedValue(null);
    vi.mocked(uploadSourceProductImage).mockResolvedValue("https://example.com/new.png");
    vi.mocked(takeSourceProductOffSale).mockResolvedValue(null);
    vi.mocked(deleteSourceProduct).mockResolvedValue(null);
  });

  afterEach(() => {
    vi.restoreAllMocks();
    document.body.replaceChildren();
  });

  it("loads a read-only detail and queries only links for the selected CRM product", async () => {
    const page = await openPage(["product:view"]);
    expect(page.find('[data-test="source-product-edit"]').exists()).toBe(false);
    await page.get('[data-test="source-product-detail"]').trigger("click");
    await flushPromises();
    expect(getSourceProduct).toHaveBeenCalledWith("31");
    expect(listKolItems).toHaveBeenCalledWith({
      sourceProductId: "31",
      page: 1,
      size: 10,
      status: "ENABLED"
    });
    expect(document.body.textContent).toContain("关联的有效子链接");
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
    expect(page.find(".source-gallery__add").exists()).toBe(false);
    await page.findAll(".source-gallery__remove")[12].trigger("click");
    expect(page.find(".source-gallery__add").exists()).toBe(true);
    const skuTable = page.get(".el-table");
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
      category: null,
      rate: null,
      images: [
        ...originalImages.slice(0, -1),
        "https://example.com/new.png",
        "https://example.com/new.png"
      ],
      price: "79.50",
      stock: null,
      skus: [{ id: "5", price: "79.50", stock: 100 }],
      expectedRevision: "9"
    });
    expect(listSourceProducts).toHaveBeenCalledTimes(2);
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

  it("requires confirmation before taking a product off sale or deleting it", async () => {
    const confirm = vi
      .spyOn(ElMessageBox, "confirm")
      .mockRejectedValueOnce("cancel")
      .mockResolvedValue("confirm" as never);
    const page = await openPage(["product:view", "product:edit", "product:status"]);
    await page.get('[data-test="source-product-off-sale"]').trigger("click");
    await flushPromises();
    expect(takeSourceProductOffSale).not.toHaveBeenCalled();
    await page.get('[data-test="source-product-off-sale"]').trigger("click");
    await flushPromises();
    expect(takeSourceProductOffSale).toHaveBeenCalledWith("31");
    await page.get('[data-test="source-product-delete"]').trigger("click");
    await flushPromises();
    expect(deleteSourceProduct).toHaveBeenCalledWith("31");
    expect(confirm).toHaveBeenCalledTimes(3);
    page.unmount();
  });
});
