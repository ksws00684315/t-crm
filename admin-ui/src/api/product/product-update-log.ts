import { http } from "../http";
import type { PageResult } from "../types";

export interface ProductUpdateEntry {
  revision: string;
  origin: string;
  updateTime: string;
  changedFields: string[];
}

export interface ProductSyncTask {
  id: string;
  basedOnRevision: string;
  triggerType: string;
  status: string;
  createTime: string;
  finishedAt: string | null;
  errorMessage: string | null;
  successCount: number;
  failCount: number;
  skipCount: number;
  totalCount: number;
}

export interface ProductSyncTarget {
  id: string;
  targetType: string;
  shopName: string | null;
  weidianItemId: string;
  status: string;
  errorMessage: string | null;
  remark: string | null;
  finishedAt: string | null;
}

export function listProductUpdates(
  id: string,
  page: number,
  size: number
): Promise<PageResult<ProductUpdateEntry>> {
  return http.request({
    method: "get",
    url: `/product/products/${id}/update-logs`,
    params: { page, size }
  });
}

export function listProductSyncTasks(
  id: string,
  page: number,
  size: number
): Promise<PageResult<ProductSyncTask>> {
  return http.request({
    method: "get",
    url: `/product/products/${id}/sync-tasks`,
    params: { page, size, childCounts: true }
  });
}

export function listProductSyncTargets(
  id: string,
  page: number,
  size: number
): Promise<PageResult<ProductSyncTarget>> {
  return http.request({
    method: "get",
    url: `/product/sync-tasks/${id}/items`,
    params: { page, size, targetType: "COPY" }
  });
}

export function manuallySyncProduct(id: string): Promise<null> {
  return http.request({ method: "post", url: `/product/products/${id}/syncs` });
}
