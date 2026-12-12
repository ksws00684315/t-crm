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
  updateTime: string | null;
}

export interface SourceProductQuery {
  keyword?: string;
  shopId?: string;
  status?: 0 | 1;
  page: number;
  size: number;
}

export function listSourceProducts(query: SourceProductQuery): Promise<PageResult<SourceProduct>> {
  return http.request({ method: "get", url: "/product/products", params: query });
}

export function getSourceProduct(id: string): Promise<SourceProduct> {
  return http.request({ method: "get", url: `/product/products/${id}` });
}

export function editSourceProduct(
  id: string,
  data: { name: string; imageUrl: string | null }
): Promise<null> {
  return http.request({ method: "patch", url: `/product/products/${id}`, data });
}
