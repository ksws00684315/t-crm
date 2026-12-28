import { ref } from "vue";
import { listKols } from "@/api/kol/kol";
import type { KolVO } from "@/api/types";
import { notifyError } from "@/utils/notify";

/** Show one batch of matches. A new keyword always searches the visible creator list. */
export function useKolSearch(size: number, accept: (kol: KolVO) => boolean = () => true) {
  const kolOptions = ref<KolVO[]>([]);
  const kolSearching = ref(false);
  let generation = 0;

  function resetKols() {
    generation++;
    kolOptions.value = [];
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
      if (id === generation) kolOptions.value = result.items.filter(accept);
    } catch (error) {
      if (id === generation) notifyError(error);
    } finally {
      if (id === generation) kolSearching.value = false;
    }
  }

  return { kolOptions, kolSearching, resetKols, searchKols };
}
