import { http } from "../http";
import type { PageResult } from "../types";

export interface SourceProduct {
  id: string;
  productCode: string;
  shopId: string;
  shopName: string | null;
  weidianShopId: string | null;
  weidianItemId: string;
  name: string;
  category: string | null;
  imageUrl: string | null;
  price: string | null;
  priceCurrency: string | null;
  status: 0 | 1;
  createTime: string | null;
  salesQuantity?: string | null;
  updateTime: string | null;
}

export interface SourceProductDetail extends SourceProduct {
  images?: string[];
  stock?: number | null;
  rate?: string | null;
  revision?: string | null;
  remoteLoaded?: boolean;
  previewModel?: "single" | "multiple";
  skus?: Array<{
    id: string;
    attrValues: Array<{ attrTitle: string; attrValue: string }>;
    price: string;
    stock: number;
    imageUrl: string | null;
    forSale?: boolean;
  }>;
}

export interface SourceProductEdit {
  name: string;
  category: string | null;
  rate: string | null;
  images: string[];
  price: string;
  stock?: number | null;
  skus?: Array<{ id: string; price: string; stock: number }>;
  expectedRevision: string;
  previewModel?: "single" | "multiple";
  previewSkus?: NonNullable<SourceProductDetail["skus"]>;
}

export interface SourceProductQuery {
  name?: string;
  itemId?: string;
  status?: 0 | 1;
  createdFrom?: string;
  createdTo?: string;
  minPrice?: number;
  maxPrice?: number;
  minSales?: number;
  maxSales?: number;
  page: number;
  size: number;
}

export interface ProductInventory {
  categories?: string[];
  images?: string[];
  categoryPath?: string | null;
  stock: string | null;
  variants: Array<{
    name: string | null;
    price: string | null;
    stock: number | null;
    code: string | null;
    options?: string[];
    imageUrl?: string | null;
  }>;
}

// Local preview only: synthetic Weidian payload for the seeded demonstration product.
const previewProductId = "1212000106";
const previewFixture = "/preview-fixtures/t1212-weidian/product.json";
type DetailBlock = { text: string | null; imageUrl: string | null };

let previewResponse:
  Promise<{ inventory: ProductInventory; detailBlocks: DetailBlock[] }> | undefined;

function readPreviewProduct() {
  previewResponse ??= fetch(previewFixture)
    .then(response => {
      if (!response.ok) throw new Error("Preview fixture unavailable");
      return response.json();
    })
    .catch(error => {
      previewResponse = undefined;
      throw error;
    });
  return previewResponse;
}

export function getSourceDetailBlocks(id: string): Promise<DetailBlock[] | null> {
  if (id === previewProductId) return readPreviewProduct().then(data => data.detailBlocks);
  return http.request({ method: "get", url: `/product/products/${id}/detail-blocks` });
}

export function getSourceInventory(id: string): Promise<ProductInventory | null> {
  if (id === previewProductId) return readPreviewProduct().then(data => data.inventory);
  return http.request({ method: "get", url: `/product/products/${id}/inventory` });
}

export function takeSourceProductOffSale(id: string): Promise<null> {
  return http.request({
    method: "put",
    url: `/product/products/${id}/status`,
    data: { status: 0 }
  });
}

export function listSourceProducts(query: SourceProductQuery): Promise<PageResult<SourceProduct>> {
  return http.request({ method: "get", url: "/product/products", params: query });
}

const previewEditKey = "tcrm-preview-weidian-product-edit";

function readPreviewEdits(): SourceProductEdit | undefined {
  const json = localStorage.getItem(previewEditKey);
  return json ? JSON.parse(json) : undefined;
}

export async function getSourceProduct(id: string): Promise<SourceProductDetail> {
  if (id !== previewProductId)
    return http.request<SourceProductDetail>({
      method: "get",
      url: `/product/products/${id}`
    });
  const product: SourceProductDetail = {
    id,
    productCode: "DEMO",
    shopId: "0",
    shopName: "模拟店铺",
    weidianShopId: null,
    weidianItemId: "991212000106",
    name: "OI! 圆领印花 T 恤（微店模拟）",
    category: "男装",
    imageUrl: "/preview-fixtures/t1212-weidian/white.png",
    price: "79.00",
    stock: 600,
    priceCurrency: "CNY",
    status: 1,
    createTime: null,
    updateTime: null
  };
  const { inventory } = await readPreviewProduct();
  const edited = readPreviewEdits();
  const skus =
    edited?.previewSkus ??
    inventory.variants.map((variant, index) => {
      const skuId = String(index + 1);
      const values = edited?.skus?.find(sku => sku.id === skuId);
      return {
        id: skuId,
        attrValues: (inventory.categories ?? []).map((attrTitle, position) => ({
          attrTitle,
          attrValue: variant.options?.[position] ?? ""
        })),
        price: values?.price ?? variant.price ?? "79.00",
        stock: values?.stock ?? variant.stock ?? 100,
        imageUrl: variant.imageUrl ?? null
      };
    });
  return {
    ...product,
    name: edited?.name ?? product.name,
    images: edited?.images ?? inventory.images,
    remoteLoaded: true,
    revision: "0",
    skus,
    previewModel: edited?.previewModel,
    price: edited?.price ?? product.price,
    stock: edited?.stock ?? product.stock
  };
}

export function refreshSourceProduct(id: string): Promise<SourceProductDetail> {
  return http.request({ method: "post", url: `/product/products/${id}/remote-refreshes` });
}

export function editSourceProduct(id: string, data: SourceProductEdit): Promise<null> {
  if (id === previewProductId) {
    localStorage.setItem(previewEditKey, JSON.stringify(data));
    return Promise.resolve(null);
  }
  return http.request({ method: "put", url: `/product/products/${id}`, data });
}

export async function uploadSourceProductImage(id: string, file: File): Promise<string> {
  if (id === previewProductId) {
    return new Promise<string>((resolve, reject) => {
      const reader = new FileReader();
      reader.onload = () => resolve(String(reader.result));
      reader.onerror = () => reject(reader.error);
      reader.readAsDataURL(file);
    });
  }
  const data = new FormData();
  data.append("file", file);
  const url = await http.request<string>({
    method: "post",
    url: `/product/products/${id}/images`,
    data
  });
  return url;
}
