import { http } from "../http";
import type { PageResult } from "../types";

export interface HistoryFilters {
  parent: string;
  child: string;
  source: string;
  field: string;
}

export interface SyncHistoryRow {
  itemId: string;
  title: string;
  revision: string;
  updateTime: string | null;
  source: string | null;
  changedFields: string | null;
  taskId: string | null;
  taskTime: string | null;
  triggerType: string | null;
  status: string | null;
  failure: string | null;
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

export function listSyncHistory(
  filters: HistoryFilters,
  page: number,
  size: number
): Promise<PageResult<SyncHistoryRow>> {
  const active = Object.fromEntries(Object.entries(filters).filter(([, value]) => value));
  return http.request({
    method: "get",
    url: "/product/sync-history",
    params: { ...active, page, size }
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
