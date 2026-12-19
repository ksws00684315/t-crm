import { expect, it, vi } from "vitest";
import { getAdminSiteConfig } from "@/api/system/site-config";
import { siteName, startSiteConfigRefresh } from "../site-config";
vi.mock("@/api/system/site-config", () => ({ getAdminSiteConfig: vi.fn() }));
it("refreshes at the configured interval, backs off and keeps prior values", async () => {
  vi.useFakeTimers();
  try {
    const api = vi.mocked(getAdminSiteConfig);
    api
      .mockResolvedValueOnce({
        siteName: "Demo",
        uploadBaseUrl: "https://upload.example.com",
        polling: { "poll.site-seconds": 90 }
      })
      .mockRejectedValueOnce(new Error())
      .mockResolvedValue({ siteName: "Other", uploadBaseUrl: "https://upload.example.com" });
    startSiteConfigRefresh();
    startSiteConfigRefresh();
    await vi.advanceTimersByTimeAsync(89999);
    expect(api).toHaveBeenCalledTimes(1);
    await vi.advanceTimersByTimeAsync(1);
    expect(api).toHaveBeenCalledTimes(2);
    expect(siteName.value).toBe("Demo");
    await vi.advanceTimersByTimeAsync(179999);
    expect(api).toHaveBeenCalledTimes(2);
    await vi.advanceTimersByTimeAsync(1);
    expect(siteName.value).toBe("Other");
    vi.spyOn(document, "hidden", "get").mockReturnValue(true);
    document.dispatchEvent(new Event("visibilitychange"));
    await vi.advanceTimersByTimeAsync(180000);
    expect(api).toHaveBeenCalledTimes(3);
  } finally {
    vi.restoreAllMocks();
    vi.useRealTimers();
  }
});
