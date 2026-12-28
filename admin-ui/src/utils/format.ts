import { i18n, translate } from "@/locales";
import type { LocaleId } from "@/utils/locale";
import { isSupportedLocale } from "@/utils/locale";

/** Current UI language for Intl formatters; falls back when i18n is not ready. */
function currentLocale(): LocaleId {
  const value = i18n.global.locale.value;
  return isSupportedLocale(value) ? value : "zh-CN";
}

/** Formats an ISO 8601 instant for display in the operator's local time zone and language. */
export function formatInstant(value: string | null | undefined, timeZone?: string): string {
  if (!value) return "-";
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return "-";
  return new Intl.DateTimeFormat(currentLocale(), {
    timeZone,
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
    hour12: false
  }).format(date);
}

/** Display an instant through minute precision, as requested for creator invitations. */
export function formatInstantToMinute(value: string | null | undefined): string {
  const full = formatInstant(value);
  return full === "-" ? full : full.slice(0, -3);
}

/**
 * "Name (code)" with locale-aware brackets: fullwidth for zh-CN, halfwidth for en-US.
 * Prefer this over hardcoding （） or () in templates.
 */
export function formatNameWithCode(
  name: string | null | undefined,
  code: string | null | undefined
): string {
  return translate("common.nameWithCode", { name: name ?? "", code: code ?? "" });
}

/** "Code (name)" with the same locale-aware brackets as {@link formatNameWithCode}. */
export function formatCodeWithName(
  code: string | null | undefined,
  name: string | null | undefined
): string {
  return translate("common.codeWithName", { code: code ?? "", name: name ?? "" });
}

/** Round the display only, without converting arbitrary-length amounts to floats. */
function yuan(whole: string, fraction = ""): string {
  const cents =
    BigInt((whole || "0") + fraction.padEnd(2, "0").slice(0, 2)) +
    (fraction.charAt(2) >= "5" ? 1n : 0n);
  const digits = cents.toString().padStart(3, "0");
  return digits.slice(0, -2).replace(/\B(?=(\d{3})+(?!\d))/g, ",") + "." + digits.slice(-2);
}

const CURRENCY_SYMBOLS: Record<string, string> = { CNY: "¥", USD: "$", EUR: "€", GBP: "£" };

const AMOUNT_PATTERN = /^([+-]?)(\d*)(?:\.(\d+))?$/;

/** Inserts thousands separators into the integer part without converting to a float. */
function groupIntegerPart(integerPart: string): string {
  return integerPart.replace(/\B(?=(\d{3})+(?!\d))/g, ",");
}

/**
 * Symbol-style money for both consoles (owner decision 2026-11-02): "¥1,234.56", "-¥5.00",
 * "1,234 JPY". The symbol follows the business currency; unknown codes use "amount CODE".
 * Grouping happens on the decimal string so no backend precision is lost to floating point.
 */
export function formatAmountWithCurrency(
  amount: string | null | undefined,
  currency?: string | null
): string {
  if (amount === null || amount === undefined || amount === "") return "-";
  const text = String(amount).trim();
  const code = (currency || "CNY").toUpperCase();
  const match = AMOUNT_PATTERN.exec(text);
  if (!match) return text;
  const [, sign = "", rawInteger = "", fraction] = match;
  const integerPart = groupIntegerPart(rawInteger.replace(/^0+(?=\d)/, "") || "0");
  if (code === "CNY" && (rawInteger || fraction)) {
    const value = yuan(rawInteger, fraction);
    return (value === "0.00" ? "" : sign) + "¥" + value;
  }
  const value = fraction === undefined ? integerPart : `${integerPart}.${fraction}`;
  const symbol = CURRENCY_SYMBOLS[code];
  return symbol ? `${sign}${symbol}${value}` : `${sign}${value} ${code}`;
}

/** Format pieces for one range endpoint; `key` is the canonical numeric value. */
function parseRangeEndpoint(text: string): { sign: string; digits: string; key: string } | null {
  const match = AMOUNT_PATTERN.exec(text);
  if (!match) return null;
  const [, sign = "", rawInteger = "", fraction] = match;
  const integerPart = groupIntegerPart(rawInteger.replace(/^0+(?=\d)/, "") || "0");
  const trimmed = fraction === undefined ? "" : fraction.replace(/0+$/, "");
  const digits = trimmed ? `${integerPart}.${trimmed}` : integerPart;
  const canonicalInteger = rawInteger.replace(/^0+(?=\d)/, "") || "0";
  const canonical = trimmed ? `${canonicalInteger}.${trimmed}` : canonicalInteger;
  const key = canonical === "0" ? "0" : `${sign === "-" ? "-" : ""}${canonical}`;
  return { sign, digits, key };
}

/**
 * Range for a multi-model product price (task 184): the currency symbol appears only before the
 * first number ("¥0.01~100", "0.01~100 USD") and decimals keep their actual precision with
 * trailing zeros removed. Returns null when an endpoint is missing, invalid or numerically equal,
 * so callers fall back to the single-value formatter.
 */
export function formatAmountRangeWithCurrency(
  min: string | null | undefined,
  max: string | null | undefined,
  currency?: string | null
): string | null {
  if (min === null || min === undefined || max === null || max === undefined) return null;
  const minText = String(min).trim();
  const maxText = String(max).trim();
  if (!minText || !maxText) return null;
  const minParts = parseRangeEndpoint(minText);
  const maxParts = parseRangeEndpoint(maxText);
  if (!minParts || !maxParts || minParts.key === maxParts.key) return null;
  const code = (currency || "CNY").toUpperCase();
  const symbol = CURRENCY_SYMBOLS[code];
  const first = symbol
    ? `${minParts.sign}${symbol}${minParts.digits}`
    : `${minParts.sign}${minParts.digits}`;
  const range = `${first}~${maxParts.sign}${maxParts.digits}`;
  return symbol ? range : `${range} ${code}`;
}

/** Kept as a named alias so existing call sites share the same formatting rules. */
export function formatPrice(
  price: string | null | undefined,
  currency: string | null | undefined
): string {
  return formatAmountWithCurrency(price, currency);
}
