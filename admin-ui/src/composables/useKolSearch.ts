import { computed, ref } from "vue";
import { listKols } from "@/api/kol/kol";
import type { KolVO } from "@/api/types";
import { notifyError } from "@/utils/notify";

/** Page the visible creator list. The raw count includes inactive rows filtered by token creation. */
export function useKolSearch(size: number, accept: (kol: KolVO) => boolean = () => true) {
  const kolOptions = ref<KolVO[]>([]);
  const kolSearching = ref(false);
  const moreLoading = ref(false);
  const loaded = ref(0);
  const total = ref(0);
  const hasMore = computed(() => loaded.value < total.value);
  let generation = 0;
  let keyword = "";
  let page = 0;

  function resetKols() {
    generation++;
    keyword = "";
    page = 0;
    loaded.value = total.value = 0;
    kolOptions.value = [];
    kolSearching.value = moreLoading.value = false;
  }
  async function fetchPage() {
    const id = generation;
    const busy = page === 0 ? kolSearching : moreLoading;
    busy.value = true;
    try {
      const result = await listKols({ keyword, page: page + 1, size });
      if (id !== generation) return;
      const merged = new Map(kolOptions.value.map(kol => [kol.id, kol]));
      for (const kol of result.items) if (accept(kol)) merged.set(kol.id, kol);
      kolOptions.value = [...merged.values()];
      page++;
      loaded.value += result.items.length;
      total.value = result.items.length ? Number(result.total) : loaded.value;
    } catch (error) {
      if (id === generation) notifyError(error);
    } finally {
      if (id === generation) busy.value = false;
    }
  }
  async function searchKols(text: string) {
    resetKols();
    keyword = text.trim();
    if (keyword) await fetchPage();
  }
  async function loadMoreKols() {
    if (hasMore.value && !moreLoading.value) await fetchPage();
  }
  return {
    kolOptions,
    kolSearching,
    moreLoading,
    loaded,
    total,
    hasMore,
    resetKols,
    searchKols,
    loadMoreKols
  };
}
