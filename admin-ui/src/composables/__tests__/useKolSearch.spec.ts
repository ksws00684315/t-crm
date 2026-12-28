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
