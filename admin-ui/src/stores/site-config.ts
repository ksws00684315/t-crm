import { configurePolling, pollingValue } from "@/utils/polling";
import { ref } from "vue";
import { getAdminSiteConfig } from "@/api/system/site-config";

export const siteName = ref("SparkTrack");
export const uploadBaseUrl = ref("");
const loaded = ref(false);
export function isSiteConfigLoaded(): boolean {
  return loaded.value;
}
let started = false;
let refreshTimer: number | undefined;
let generation = 0;
let failures = 0;

function schedule() {
  window.clearTimeout(refreshTimer);
  if (!started || document.hidden) return;
  const seconds = pollingValue("poll.site-seconds");
  refreshTimer = window.setTimeout(
    () => void loadSiteConfig(),
    seconds * 1000 * Math.pow(2, Math.min(failures, 3))
  );
}
export async function loadSiteConfig(): Promise<void> {
  const id = ++generation;
  window.clearTimeout(refreshTimer);
  try {
    const config = await getAdminSiteConfig();
    if (id !== generation) return;
    siteName.value = config.siteName || "SparkTrack";
    uploadBaseUrl.value = config.uploadBaseUrl || "";

    configurePolling(config.polling);
    failures = 0;
  } catch {
    // Keep the most recent successful response during a transient outage.
    if (id === generation) failures++;
  } finally {
    if (id === generation) {
      loaded.value = true;

      schedule();
    }
  }
}
export function startSiteConfigRefresh(): void {
  if (started) return;
  started = true;
  document.addEventListener("visibilitychange", () => {
    if (document.hidden) window.clearTimeout(refreshTimer);
    else void loadSiteConfig();
  });
  void loadSiteConfig();
}
