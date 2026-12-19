import { onBeforeUnmount, onMounted, watch } from "vue";
import { pollingValue } from "@/utils/polling";
import { createVisibilityPoller } from "@/utils/visibility-polling";

/**
 * Calls `load` immediately, then on a fixed interval. The interval pauses while the tab is hidden
 * and runs once as soon as the tab is visible again. Component-bound wrapper around
 * {@link createVisibilityPoller}; stores and other non-component callers use that directly.
 */
export function useVisibilityPolling(load: () => void | Promise<void>, intervalMs?: number): void {
  const interval = () => intervalMs ?? pollingValue("poll.notification-seconds") * 1000;
  let poller: ReturnType<typeof createVisibilityPoller> | undefined;
  function start() {
    poller?.stop();
    poller = createVisibilityPoller(load, interval());
    poller.start();
  }
  onMounted(start);
  watch(interval, start);
  onBeforeUnmount(() => poller?.stop());
}
