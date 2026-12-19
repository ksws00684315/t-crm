import { reactive } from "vue";
const limits = {
  "poll.site-seconds": [60, 15, 3600],
  "poll.home-seconds": [60, 15, 3600],
  "poll.notification-seconds": [60, 15, 3600],
  "poll.analytics-seconds": [300, 60, 3600],
  "poll.prepay-seconds": [10, 5, 300],
  "poll.import-seconds": [1, 1, 60],
  "poll.import-failures": [3, 1, 10]
} as const;
type Key = keyof typeof limits;
const values = reactive<Partial<Record<Key, number>>>({});
export function configurePolling(input?: Record<string, number>) {
  for (const key of Object.keys(limits) as Key[]) {
    const [fallback, min, max] = limits[key];
    const n = input?.[key] ?? fallback;
    values[key] = Number.isInteger(n) && n >= min && n <= max ? n : fallback;
  }
}
export function pollingValue(key: Key) {
  return values[key] ?? limits[key][0];
}
