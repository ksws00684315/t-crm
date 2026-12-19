import { reportClientError } from "../client-errors";
import axios, { type AxiosAdapter, type AxiosInstance, type AxiosRequestConfig } from "axios";
import type { Envelope, FieldErrorVO } from "@/api/types";
import { KOL_BASE_URL, KOL_TOKEN_HEADER } from "@/api/constants";
import { ApiError, NETWORK_ERROR } from "./error";

export interface HttpOptions {
  baseURL?: string;
  /** Supplies the current token, or null when signed out. */
  getToken: () => string | null;
  /** Supplies the current UI language, sent as Accept-Language on every request (spec 03 section 6). */
  getLanguage: () => string;
  /** Called on every HTTP 401, before the error is thrown. */
  onUnauthorized: (error: ApiError) => void;
  /** Test hook. */
  adapter?: AxiosAdapter;
}

/** A file returned by a non-JSON endpoint (`Content-Disposition: attachment`). */
export interface DownloadedFile {
  blob: Blob;
}

export interface Http {
  instance: AxiosInstance;
  /** Resolves with `data` of a successful envelope, otherwise throws {@link ApiError}. */
  request<T>(config: AxiosRequestConfig): Promise<T>;
  /**
   * Fetches a file as a blob so the token stays in the header instead of the URL; failures carry
   * the JSON envelope and throw {@link ApiError} like `request`.
   */
  download(config: AxiosRequestConfig): Promise<DownloadedFile>;
}

function isEnvelope(body: unknown): body is Envelope<unknown> {
  return typeof body === "object" && body !== null && "code" in body && "data" in body;
}

function fieldNames(data: unknown): string[] {
  if (!Array.isArray(data)) return [];
  return (data as Partial<FieldErrorVO>[])
    .map(item => item.field)
    .filter((field): field is string => typeof field === "string" && field.length > 0);
}

function toApiError(status: number, body: unknown, responseTrace: string | null): ApiError {
  if (isEnvelope(body)) {
    return new ApiError({
      status,
      errorCode: body.errorCode,
      traceId: body.traceId ?? responseTrace,
      fields: body.errorCode === "COMMON_VALIDATION_FAILED" ? fieldNames(body.data) : []
    });
  }
  // Not an envelope (proxy error page, gateway timeout, ...).
  return new ApiError({ status, errorCode: null, traceId: responseTrace });
}

/** Reads a JSON envelope out of an error response that was requested as a blob. */
async function blobBody(data: unknown): Promise<unknown> {
  if (!(data instanceof Blob)) return data;
  try {
    return JSON.parse(await data.text());
  } catch {
    return null;
  }
}

export function createHttp(options: HttpOptions): Http {
  const instance = axios.create({
    baseURL: options.baseURL ?? KOL_BASE_URL,
    timeout: 15000,
    headers: { "Content-Type": "application/json" },
    adapter: options.adapter,
    // Handle every status ourselves so the envelope of an error response is available.
    validateStatus: () => true
  });

  instance.interceptors.request.use(config => {
    const token = options.getToken();
    if (token) config.headers.set(KOL_TOKEN_HEADER, token);
    config.headers.set("Accept-Language", options.getLanguage());
    return config;
  });

  async function request<T>(config: AxiosRequestConfig): Promise<T> {
    let status: number;
    let body: unknown;
    let responseTrace: string | null = null;
    try {
      const response = await instance.request(config);
      status = response.status;
      responseTrace = response.headers?.["x-trace-id"] ?? null;
      body = response.data;
    } catch (cause) {
      const timeout =
        axios.isAxiosError(cause) && ["ECONNABORTED", "ETIMEDOUT"].includes(cause.code ?? "");
      const eventId = axios.isCancel(cause)
        ? null
        : reportClientError(timeout ? "timeout" : "network", cause);
      throw new ApiError({ status: 0, errorCode: NETWORK_ERROR, traceId: eventId });
    }
    if (status >= 200 && status < 300 && isEnvelope(body) && body.code === 0) {
      return body.data as T;
    }
    const error = toApiError(status, body, responseTrace);
    if (status >= 500 || (status >= 200 && status < 300 && !error.errorCode))
      reportClientError("http", error, status, error.traceId);
    if (status === 401) options.onUnauthorized(error);
    throw error;
  }

  async function download(config: AxiosRequestConfig): Promise<DownloadedFile> {
    let status: number;
    let body: unknown;
    let responseTrace: string | null = null;
    try {
      const response = await instance.request({ ...config, responseType: "blob" });
      status = response.status;
      responseTrace = response.headers?.["x-trace-id"] ?? null;
      body = response.data;
    } catch (cause) {
      const timeout =
        axios.isAxiosError(cause) && ["ECONNABORTED", "ETIMEDOUT"].includes(cause.code ?? "");
      const eventId = axios.isCancel(cause)
        ? null
        : reportClientError(timeout ? "timeout" : "network", cause);
      throw new ApiError({ status: 0, errorCode: NETWORK_ERROR, traceId: eventId });
    }
    if (status >= 200 && status < 300 && body instanceof Blob) {
      return { blob: body };
    }
    const error = toApiError(status, await blobBody(body), responseTrace);
    if (status >= 500 || (status >= 200 && status < 300 && !error.errorCode))
      reportClientError("http", error, status, error.traceId);
    if (status === 401) options.onUnauthorized(error);
    throw error;
  }

  return { instance, request, download };
}
