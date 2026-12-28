import { beforeEach, expect, it, vi } from "vitest";
import { listKols } from "@/api/kol/kol";
import type { KolVO } from "@/api/types";
import { useKolSearch } from "../useKolSearch";

vi.mock("@/api/kol/kol", () => ({ listKols: vi.fn() }));
beforeEach(() => vi.clearAllMocks());
const result = (id: string, status = 1) => ({
  items: [{ id, status } as KolVO],
  total: "2",
  page: 1,
  size: 1
});
it("only fetches the first batch and searches again when the keyword is refined", async () => {
  const search = useKolSearch(1, kol => kol.status === 1);
  const api = vi.mocked(listKols);
  api.mockResolvedValueOnce(result("a", 0)).mockResolvedValueOnce(result("b"));
  await search.searchKols(" x ");
  expect(search.kolOptions.value).toEqual([]);
  expect(api).toHaveBeenCalledExactlyOnceWith({ keyword: "x", page: 1, size: 1 });
  await search.searchKols("xb");
  expect(api).toHaveBeenLastCalledWith({ keyword: "xb", page: 1, size: 1 });
  expect(search.kolOptions.value.map(k => k.id)).toEqual(["b"]);
});

it("ignores superseded searches and clears results even while a request is pending", async () => {
  const search = useKolSearch(1);
  const api = vi.mocked(listKols);
  api.mockResolvedValueOnce(result("old")).mockResolvedValueOnce(result("new"));
  await Promise.all([search.searchKols("old"), search.searchKols("new")]);
  expect(search.kolOptions.value.map(k => k.id)).toEqual(["new"]);
  api.mockResolvedValueOnce(result("stale"));
  await Promise.all([search.searchKols("more"), search.searchKols(" ")]);
  expect(search.kolOptions.value).toEqual([]);
  expect(search.kolSearching.value).toBe(false);
});

it("flags truncation from backend total and resets it on new searches, reset and blank input", async () => {
  const search = useKolSearch(2, kol => kol.status === 1);
  const api = vi.mocked(listKols);
  // Two fetched rows include a filtered-out inactive creator; total still exceeds visible options.
  api.mockResolvedValueOnce({
    items: [{ id: "a", status: 1 } as KolVO, { id: "b", status: 0 } as KolVO],
    total: "5",
    page: 1,
    size: 2
  });
  await search.searchKols("a");
  expect(search.kolOptions.value.map(k => k.id)).toEqual(["a"]);
  expect(search.truncated.value).toBe(true);

  // All matching candidates fit in one response: no truncation hint.
  api.mockResolvedValueOnce({
    items: [{ id: "c", status: 1 } as KolVO, { id: "d", status: 1 } as KolVO],
    total: "2",
    page: 1,
    size: 2
  });
  await search.searchKols("cd");
  expect(search.truncated.value).toBe(false);

  api.mockResolvedValueOnce({
    items: [{ id: "e", status: 1 } as KolVO],
    total: "20",
    page: 1,
    size: 2
  });
  await search.searchKols("e");
  expect(search.truncated.value).toBe(true);
  search.resetKols();
  expect(search.truncated.value).toBe(false);
  expect(search.kolOptions.value).toEqual([]);

  api.mockResolvedValueOnce({
    items: [{ id: "e", status: 1 } as KolVO],
    total: "20",
    page: 1,
    size: 2
  });
  await search.searchKols("e");
  expect(search.truncated.value).toBe(true);
  await search.searchKols("   ");
  expect(search.truncated.value).toBe(false);
});

it("does not let superseded or post-reset responses overwrite truncated", async () => {
  const search = useKolSearch(1);
  const api = vi.mocked(listKols);
  let resolveOld!: (value: ReturnType<typeof result>) => void;
  const oldPromise = new Promise<ReturnType<typeof result>>(resolve => {
    resolveOld = resolve;
  });
  api.mockReturnValueOnce(oldPromise).mockResolvedValueOnce({ ...result("new"), total: "1" });
  const first = search.searchKols("old");
  const second = search.searchKols("new");
  await second;
  expect(search.truncated.value).toBe(false);
  resolveOld({ ...result("old"), total: "99" });
  await first;
  expect(search.truncated.value).toBe(false);
  expect(search.kolOptions.value.map(k => k.id)).toEqual(["new"]);

  let resolvePending!: (value: ReturnType<typeof result>) => void;
  api.mockReturnValueOnce(
    new Promise(resolve => {
      resolvePending = resolve;
    })
  );
  const pending = search.searchKols("pending");
  search.resetKols();
  resolvePending({ ...result("late"), total: "50" });
  await pending;
  expect(search.truncated.value).toBe(false);
  expect(search.kolOptions.value).toEqual([]);
});
