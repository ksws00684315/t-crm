import { http } from "../http";
import type { PageResult } from "../types";

export interface HistoryFilters {
  parent: string;
  child: string;
  source: string;
  field: string;
}

export interface SyncHistoryRow {
  productId: string;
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
  kolId: string | null;
  kolCode: string | null;
  kolName: string | null;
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

export interface RevisionValues {
  name?: string;
  price?: number;
  stock?: number;
  status?: number;
  images?: string[];
  detail?: { text?: string; url?: string; faceUrl?: string }[];
  skus?: {
    key: string;
    attributes: { attrValue: string }[];
    price: number;
    stock: number;
    image?: string;
  }[];
}

export function getChangeValues(
  id: string,
  revision: string
): Promise<{ before: RevisionValues; after: RevisionValues } | null> {
  return http.request({ method: "get", url: `/product/products/${id}/update-logs/${revision}` });
}

export function listProductSyncTargets(
  id: string,
  page: number,
  size: number,
  status: string,
  itemId: string
): Promise<PageResult<ProductSyncTarget>> {
  return http.request({
    method: "get",
    url: `/product/sync-tasks/${id}/items`,
    params: {
      page,
      size,
      targetType: "COPY",
      status: status || undefined,
      itemId: itemId || undefined
    }
  });
}

export function manuallySyncProduct(id: string): Promise<null> {
  return http.request({ method: "post", url: `/product/products/${id}/syncs` });
}

export function retrySyncTask(taskId: string): Promise<null> {
  return http.request({ method: "post", url: `/product/sync-tasks/${taskId}/retries` });
}

export function retryFailedCopies(taskId: string): Promise<null> {
  return http.request({ method: "post", url: `/product/sync-tasks/${taskId}/failed-copy-retries` });
}
