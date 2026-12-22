import { expect, it, vi } from "vitest";
import { getKolSiteConfig } from "@/api/site-config";
import { siteName, startSiteConfigRefresh } from "../site-config";
vi.mock("@/api/site-config", () => ({ getKolSiteConfig: vi.fn() }));
it("refreshes at the configured interval, backs off and keeps prior values", async () => {
  vi.useFakeTimers();
  try {
    const api = vi.mocked(getKolSiteConfig);
    api
      .mockResolvedValueOnce({ siteName: "Demo", polling: { "poll.site-seconds": 90 } })
      .mockRejectedValueOnce(new Error())
      .mockResolvedValue({ siteName: "Other" });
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
