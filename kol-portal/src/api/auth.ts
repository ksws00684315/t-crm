import { http } from "./http";
import { isDemoMode } from "@/utils/demo-mode";

export interface KolProfile {
  kolCode: string;
  name: string;
  email: string;
  country: string | null;
  tenantName: string;
  systemId?: string;
  primaryPlatform?: string | null;
  primaryHandle?: string | null;
  reviewStatus?: "PENDING" | "APPROVED" | null;
  loginStatus?: "NORMAL" | "FROZEN" | "ABNORMAL" | null;
  relationStatus?: "PENDING_PROMOTION" | "PROMOTING" | "INVALID" | null;
  commissionRate?: string | null;
  rateEffectiveAt?: string | null;
  whatsapp?: string | null;
  phone?: string | null;
}

export interface AuthSession {
  tokenName: string;
  token: string;
  expiresIn: number;
  kol: KolProfile;
}

export interface CompanySelection {
  selectionToken: string;
  companies: { tenantId: string; tenantName: string }[];
}

let demoProfile: KolProfile = {
  kolCode: "KOL-DEMO-0821",
  systemId: "KOL-DEMO-0821",
  name: "林间风",
  email: "creator.demo@example.test",
  country: "CN",
  tenantName: "Spark Home",
  primaryPlatform: "TikTok",
  primaryHandle: "@linjianfeng"
};

export const login = (data: { email: string; password: string }) =>
  http.request<AuthSession | CompanySelection>({ method: "POST", url: "/auth/login", data });
export const loginDemo = (): AuthSession => {
  if (!isDemoMode) throw new Error("Demo sign in is only available in demo mode");
  return {
    tokenName: "X-Kol-Token",
    token: "demo-token",
    expiresIn: 3600,
    kol: demoProfile
  };
};
export const selectCompany = (data: { selectionToken: string; tenantId: string }) =>
  http.request<AuthSession>({ method: "POST", url: "/auth/login/select", data });
export const logout = () =>
  isDemoMode ? Promise.resolve(null) : http.request<null>({ method: "POST", url: "/auth/logout" });
export const activate = (data: { token: string; password: string }) =>
  http.request<AuthSession>({ method: "POST", url: "/auth/activate", data });
export const forgotPassword = (data: { email: string }) =>
  http.request<null>({ method: "POST", url: "/auth/forgot", data });
export const resetPassword = (data: { token: string; password: string }) =>
  http.request<null>({ method: "POST", url: "/auth/reset", data });
export const getMe = () =>
  isDemoMode
    ? Promise.resolve(demoProfile)
    : http.request<KolProfile>({ method: "GET", url: "/me" });
/** The nickname is set at registration and read-only afterwards (task 122). */
export const updateMe = (data: {
  primaryPlatform: string | null;
  primaryHandle: string | null;
}) => {
  if (isDemoMode) {
    demoProfile = { ...demoProfile, ...data };
    return Promise.resolve(demoProfile);
  }
  return http.request<KolProfile>({ method: "PUT", url: "/me", data });
};
export function updateMyContactInfo(data: { phone: string | null; whatsapp: string | null }) {
  if (isDemoMode) {
    demoProfile = { ...demoProfile, ...data };
    return Promise.resolve(demoProfile);
  }
  return http.request<KolProfile>({ method: "PUT", url: "/me/contact-info", data });
}

export const changePassword = (data: { oldPassword: string; newPassword: string }) =>
  isDemoMode
    ? Promise.resolve({
        tokenName: "X-Kol-Token",
        token: "demo-token",
        expiresIn: 3600,
        kol: demoProfile
      })
    : http.request<AuthSession>({ method: "PUT", url: "/me/password", data });
