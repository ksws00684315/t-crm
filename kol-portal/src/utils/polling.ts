import { reactive } from "vue";
const limits = {
  "poll.site-seconds": [60, 15, 3600]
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
