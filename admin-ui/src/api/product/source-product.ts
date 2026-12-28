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
  minPrice?: string | null;
  maxPrice?: string | null;
  status: 0 | 1;
  createTime: string | null;
  modelCount?: number;
  childCount?: number;
  stock?: number | string | null;
  salesQuantity?: string | null;
  updateTime: string | null;
  adjustedAt?: string | null;
  syncStatus?: string | null;
  lastError?: string | null;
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
    merchantCode?: string | null;
    forSale?: boolean;
  }>;
}

export type SourceProductSkuEdit =
  | { id: string; price: string; stock: number; merchantCode?: string }
  | {
      attrValues: Array<{ attrTitle: string; attrValue: string }>;
      price: string;
      stock: number;
      merchantCode?: string;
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
  adjustedOrder?: "asc" | "desc";
  page: number;
  size: number;
}

export function listRefreshTargets(): Promise<string[]> {
  return http.request({ method: "get", url: "/product/products/refresh-targets" });
}

export function getSourceDetailBlocks(
  id: string
): Promise<Array<{ text: string | null; imageUrl: string | null }> | null> {
  return http.request({ method: "get", url: `/product/products/${id}/detail-blocks` });
}

export function listPendingMothers(): Promise<Array<{ shopId: string; itemId: string }>> {
  return http.request({ method: "get", url: "/product/products/pending-mothers" });
}

export function parseSourceIds(file: File): Promise<string[]> {
  const data = new FormData();
  data.append("file", file);
  return http.request({ method: "post", url: "/product/products/parse-ids", data });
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

export interface ProductChild {
  itemId: string;
  creatorName: string;
  creatorCode: string;
  shopName: string;
  shopCode: string;
}

export function listProductChildren(id: string): Promise<ProductChild[]> {
  return http.request({ method: "get", url: `/product/products/${id}/children` });
}
