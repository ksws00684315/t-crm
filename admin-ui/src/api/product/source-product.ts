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
  skus?: Array<{
    id: string;
    attrValues: Array<{ attrTitle: string; attrValue: string }>;
    price: string;
    stock: number;
    imageUrl: string | null;
    forSale?: boolean;
  }>;
}

export type SourceProductSkuEdit =
  | { id: string; price: string; stock: number }
  | {
      attrValues: Array<{ attrTitle: string; attrValue: string }>;
      price: string;
      stock: number;
    };

export interface SourceProductEdit {
  name: string;
  category: string | null;
  rate: string | null;
  images: string[];
  price: string;
  stock?: number | null;
  skus?: SourceProductSkuEdit[];
  expectedRevision: string;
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

export function getSourceDetailBlocks(
  id: string
): Promise<Array<{ text: string | null; imageUrl: string | null }> | null> {
  return http.request({ method: "get", url: `/product/products/${id}/detail-blocks` });
}

export function getSourceInventory(id: string): Promise<ProductInventory | null> {
  return http.request({ method: "get", url: `/product/products/${id}/inventory` });
}

export function addSourceProduct(shopId: string, itemId: string): Promise<string> {
  return http.request({ method: "post", url: "/product/products", data: { shopId, itemId } });
}

export function setSourceProductStatus(id: string, status: 0 | 1): Promise<null> {
  return http.request({
    method: "put",
    url: `/product/products/${id}/status`,
    data: { status }
  });
}

export function listSourceProducts(query: SourceProductQuery): Promise<PageResult<SourceProduct>> {
  return http.request({ method: "get", url: "/product/products", params: query });
}

export function getSourceProduct(id: string): Promise<SourceProductDetail> {
  return http.request({ method: "get", url: `/product/products/${id}` });
}

export function refreshSourceProduct(id: string): Promise<SourceProductDetail> {
  return http.request({ method: "post", url: `/product/products/${id}/remote-refreshes` });
}

export function editSourceProduct(id: string, data: SourceProductEdit): Promise<null> {
  return http.request({ method: "put", url: `/product/products/${id}`, data });
}

export function uploadSourceProductImage(id: string, file: File): Promise<string> {
  const data = new FormData();
  data.append("file", file);
  return http.request({ method: "post", url: `/product/products/${id}/images`, data });
}
