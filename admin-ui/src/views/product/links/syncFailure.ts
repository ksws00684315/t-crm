import type { SourceProductDetail } from "@/api/product/source-product";

export interface RefreshFailure {
  failed: boolean;
  reason: string | null;
}

/** Maps a refresh response to its real outcome; a non-2xx response already threw. */
export function refreshFailure(
  detail: Pick<SourceProductDetail, "syncStatus" | "lastError" | "remoteLoaded"> | null | undefined
): RefreshFailure {
  if (!detail) return { failed: false, reason: null };
  if (detail.syncStatus === "FAILED") {
    return { failed: true, reason: detail.lastError?.trim() || null };
  }
  return { failed: detail.remoteLoaded === false, reason: null };
}
