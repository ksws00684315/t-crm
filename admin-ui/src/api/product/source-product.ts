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

export function takeSourceProductOffSale(id: string): Promise<null> {
  return http.request({
    method: "put",
    url: `/product/products/${id}/status`,
    data: { status: 0 }
  });
}

export function deleteSourceProduct(id: string): Promise<null> {
  return http.request({ method: "delete", url: `/product/products/${id}` });
}

export function listSourceProducts(query: SourceProductQuery): Promise<PageResult<SourceProduct>> {
  return http.request({ method: "get", url: "/product/products", params: query });
}

export function getSourceProduct(id: string): Promise<SourceProduct> {
  return http.request({ method: "get", url: `/product/products/${id}` });
}

export function editSourceProduct(
  id: string,
  data: { name: string; imageUrl?: string | null; titleOnly?: boolean }
): Promise<null> {
  return http.request({ method: "patch", url: `/product/products/${id}`, data });
}
