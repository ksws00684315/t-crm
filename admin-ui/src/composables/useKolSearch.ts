import { ref } from "vue";
import { listKols } from "@/api/kol/kol";
import type { KolVO } from "@/api/types";
import { notifyError } from "@/utils/notify";

/** Show one batch of matches. A new keyword always searches the visible creator list. */
export function useKolSearch(size: number, accept: (kol: KolVO) => boolean = () => true) {
  const kolOptions = ref<KolVO[]>([]);
  const kolSearching = ref(false);
  const truncated = ref(false);
  let generation = 0;

  function resetKols() {
    generation++;
    kolOptions.value = [];
    truncated.value = false;
    kolSearching.value = false;
  }

  async function searchKols(text: string) {
    resetKols();
    const keyword = text.trim();
    if (!keyword) return;
    const id = generation;
    kolSearching.value = true;
    try {
      const result = await listKols({ keyword, page: 1, size });
      if (id === generation) {
        const visible = result.items.filter(accept);
        kolOptions.value = visible;
        // total counts every server-side keyword match, while options only hold the first batch
        // (and status-filtering callers show an even smaller subset). Warn whenever the dropdown
        // shows fewer creators than the total number of matches so users refine the keyword.
        truncated.value = Number(result.total) > visible.length;
      }
    } catch (error) {
      if (id === generation) notifyError(error);
    } finally {
      if (id === generation) kolSearching.value = false;
    }
  }

  return { kolOptions, kolSearching, truncated, resetKols, searchKols };
}
