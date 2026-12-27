import { expect, it, vi } from "vitest";
import { listKols } from "@/api/kol/kol";
import type { KolVO } from "@/api/types";
import { useKolSearch } from "../useKolSearch";

vi.mock("@/api/kol/kol", () => ({ listKols: vi.fn() }));
const result = (id: string, status = 1) => ({
  items: [{ id, status } as KolVO],
  total: "2",
  page: 1,
  size: 1
});
it("can page past inactive creators and ignores earlier searches", async () => {
  const search = useKolSearch(1, kol => kol.status === 1);
  const api = vi.mocked(listKols);
  api.mockResolvedValueOnce(result("a", 0)).mockResolvedValueOnce(result("b"));
  await search.searchKols(" x ");
  expect(search.kolOptions.value).toEqual([]);
  expect(search.hasMore.value).toBe(true);
  await search.loadMoreKols();
  expect(api).toHaveBeenLastCalledWith({ keyword: "x", page: 2, size: 1 });
  expect(search.kolOptions.value[0].id).toBe("b");
  expect(search.hasMore.value).toBe(false);
  api.mockResolvedValueOnce(result("old")).mockResolvedValueOnce(result("new"));
  await Promise.all([search.searchKols("old"), search.searchKols("new")]);
  expect(search.kolOptions.value.map(k => k.id)).toEqual(["new"]);
});

it("appends the next page without replacing earlier creators or duplicating ids", async () => {
  const search = useKolSearch(1);
  const api = vi.mocked(listKols);
  api.mockResolvedValueOnce(result("first")).mockResolvedValueOnce(result("second"));
  await search.searchKols("creator");
  await Promise.all([search.loadMoreKols(), search.loadMoreKols()]);
  expect(search.kolOptions.value.map(kol => kol.id)).toEqual(["first", "second"]);
  await search.searchKols("");
  expect(search.kolOptions.value).toEqual([]);
  expect(search.hasMore.value).toBe(false);
});
