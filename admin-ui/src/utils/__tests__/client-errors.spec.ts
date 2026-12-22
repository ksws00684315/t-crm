import { expect, it, vi } from "vitest";
import { createApp } from "vue";
import type { Router } from "vue-router";
import { installClientErrors, reportClientError } from "../client-errors";
it("limits duplicate reports and sends a route name and asset location only", () => {
  const fetcher = vi.fn().mockResolvedValue({});
  vi.stubGlobal("fetch", fetcher);
  try {
    const router = {
      currentRoute: { value: { name: "Login", fullPath: "/reset?token=private" } },
      onError: vi.fn()
    } as unknown as Router;
    installClientErrors(createApp({}), router);
    const err = new TypeError("private@example.invalid");
    err.stack = "at https://private.example/assets/chunk-a.js:2:31";
    const id = reportClientError("http", err, 500, "a".repeat(32));
    expect(id).toMatch(/^[0-9a-f]{32}$/);
    reportClientError("http", new TypeError("private"), 500);
    reportClientError("http", new TypeError("private"), 500);
    reportClientError("promise", err);
    expect(fetcher).toHaveBeenCalledTimes(2);
    const request = fetcher.mock.calls[0][1];
    expect(request.credentials).toBe("omit");
    expect(request.body).not.toContain("private");
    expect(JSON.parse(request.body)).toMatchObject({
      page: "Login",
      frame: "chunk-a.js:2:31",
      requestTrace: "a".repeat(32),
      eventId: id
    });
  } finally {
    vi.unstubAllGlobals();
  }
});
