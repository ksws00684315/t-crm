import type { App } from "vue";
import type { Router } from "vue-router";

type Kind = "vue" | "router" | "promise" | "script" | "resource" | "http" | "network" | "timeout";
let pageName: (() => unknown) | undefined;
const pending: string[] = [];
const recent = new Map<string, number>();
const seen = new WeakSet<object>();
let sentAt: number[] = [];
const endpoint = "/admin-api/public/client-errors";

function browser() {
  const ua = navigator.userAgent;
  return /Edg\//.test(ua)
    ? "edge"
    : /Firefox\//.test(ua)
      ? "firefox"
      : /Chrome\//.test(ua)
        ? "chrome"
        : /Safari\//.test(ua)
          ? "safari"
          : "other";
}
function send(body: string) {
  if (!navigator.onLine) {
    if (pending.length < 5) pending.push(body);
    return;
  }
  // Keep the reporter out of the normal interceptor chain. No cookies, token or referrer.
  void fetch(endpoint, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body,
    credentials: "omit",
    referrerPolicy: "no-referrer",
    keepalive: true
  }).catch(() => undefined);
}

export function reportClientError(
  kind: Kind,
  error: unknown,
  status = 0,
  traceId?: string | null
): string | null {
  try {
    if (!pageName) return null;
    if (error instanceof Error && seen.has(error)) return null;
    const route = pageName();
    const page =
      typeof route === "string" && /^[a-zA-Z0-9_-]{1,64}$/.test(route) ? route : "unknown";
    const errorType =
      error instanceof Error &&
      ["TypeError", "RangeError", "ReferenceError", "SyntaxError", "Error"].includes(error.name)
        ? error.name
        : "Other";
    // Only a compiled asset and coordinates. No arbitrary text from error messages or stacks.
    const frame =
      error instanceof Error
        ? (error.stack?.match(/\/assets\/([a-zA-Z0-9_-]{1,80}\.js:\d{1,8}:\d{1,8})\b/)?.[1] ?? "")
        : "";
    const requestTrace = traceId && /^[a-f0-9]{32}$/.test(traceId) ? traceId : null;
    const now = Date.now();
    const key = [page, kind, status, errorType, frame].join("|");
    sentAt = sentAt.filter(t => now - t < 60000);
    if (sentAt.length >= 10 || now - (recent.get(key) ?? -Infinity) < 15000) return null;
    for (const [id, t] of recent) if (now - t >= 15000) recent.delete(id);
    recent.set(key, now);
    sentAt.push(now);
    if (error instanceof Error) seen.add(error);
    const eventId = Array.from(crypto.getRandomValues(new Uint8Array(16)), v =>
      v.toString(16).padStart(2, "0")
    ).join("");
    send(
      JSON.stringify({
        kind,
        page,
        status,
        eventId,
        requestTrace,
        errorType,
        frame,
        build: __APP_VERSION__,
        browser: browser()
      })
    );
    return eventId;
  } catch {
    return null;
  }
}
export function installClientErrors(app: App, router: Router) {
  if (pageName) return;
  pageName = () => router.currentRoute.value.name;
  const previous = app.config.errorHandler;
  app.config.errorHandler = (error, instance, info) => {
    reportClientError("vue", error);
    previous?.(error, instance, info);
  };
  router.onError(error => {
    reportClientError("router", error);
  });
  window.addEventListener(
    "error",
    (event: Event) => {
      if (event instanceof ErrorEvent) reportClientError("script", event.error);
      else if (
        event.target instanceof HTMLScriptElement ||
        event.target instanceof HTMLLinkElement ||
        event.target instanceof HTMLImageElement
      )
        reportClientError("resource", null);
    },
    true
  );
  window.addEventListener("unhandledrejection", event => {
    reportClientError("promise", event.reason);
  });
  window.addEventListener("online", () => {
    for (const body of pending.splice(0)) send(body);
  });
}
