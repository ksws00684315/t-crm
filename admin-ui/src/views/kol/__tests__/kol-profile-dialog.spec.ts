import { DOMWrapper, flushPromises, mount } from "@vue/test-utils";
import ElementPlus, { ElMessage, ElMessageBox } from "element-plus";
import { createPinia, setActivePinia } from "pinia";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import * as kolApi from "@/api/kol/kol";
import type { KolVO, Role } from "@/api/types";
import { i18n } from "@/locales";
import { notifyError } from "@/utils/notify";
import { useUserStore } from "@/stores/user";
import KolProfileDialog from "../KolProfileDialog.vue";

vi.mock("@/api/kol/kol");
vi.mock("@/utils/notify");

const kol: KolVO = {
  id: "9007199254740993",
  kolCode: "KOL-ASD001",
  name: "Alice",
  email: "alice@example.com",
  country: "US",
  socialAccounts: [
    { platform: "TikTok", handle: "@alice", url: null, followers: null, primary: true }
  ],
  bdUserId: "1",
  bdUserName: "BD Five",
  bdDiscord: "bd5#0001",
  referrer: "Sam",
  referrerCommission: "3%",
  bdWhatsapp: "+447700900123",
  defaultRate: "0.1550",
  status: 1,
  remark: null,
  whatsapp: null,
  phone: null,
  linkTemplateId: null,
  linkTemplateName: null,
  inviteCode: null,
  sheetUrl: null,
  registerSource: 1,
  accountStatus: 1,
  reviewStatus: "APPROVED",
  relationStatus: "PENDING_PROMOTION",
  displayRelationStatus: "PENDING_PROMOTION",
  loginStatus: "NORMAL",
  platforms: [],
  jumpTemplateId: null,
  configVersion: 1,
  inviteTime: "2026-10-05T01:02:03Z",
  createTime: "2026-10-05T01:02:03Z",
  updateTime: "2026-10-05T01:02:03Z",
  autoCleanupDays: null
};

function element(testId: string): DOMWrapper<Element> {
  const el = document.body.querySelector(`[data-test="${testId}"]`);
  if (!el) throw new Error(`missing ${testId}`);
  return new DOMWrapper(el);
}

function signIn(role: Role, permissions: string[] = []) {
  useUserStore().user = {
    id: "1",
    username: "me",
    nickname: "Me",
    email: null,
    role,
    postTemplate: role === "STAFF" ? "BD" : null,
    permissions,
    dataScope: "ALL",
    tenantId: "1",
    tenantName: "默认公司",
    status: 1,
    lastLoginTime: null,
    createTime: "2026-10-01T00:00:00Z"
  };
}

async function openDialog(overrides: Partial<KolVO> = {}, review = false) {
  const wrapper = mount(KolProfileDialog, {
    props: { modelValue: false, kol: { ...kol, ...overrides }, review },
    global: { plugins: [ElementPlus, i18n] },
    attachTo: document.body
  });
  await wrapper.setProps({ modelValue: true });
  await flushPromises();
  return wrapper;
}

describe("creator profile dialog password reset (task 147)", () => {
  beforeEach(() => {
    document.body.innerHTML = "";
    setActivePinia(createPinia());
    vi.mocked(kolApi.resetKolPassword).mockReset();
    vi.mocked(kolApi.editKol).mockReset();
    vi.mocked(kolApi.reviewKol).mockReset();
    vi.mocked(notifyError).mockReset();
    i18n.global.locale.value = "zh-CN";
  });

  afterEach(() => {
    document.body.innerHTML = "";
    vi.restoreAllMocks();
  });

  it("shows the entry to a super administrator for an activated creator only", async () => {
    signIn("SUPER_ADMIN");
    await openDialog();
    expect(element("reset-password").text()).toBe("重置密码");
    expect(element("reset-password").element.closest(".el-dialog__footer")).not.toBeNull();
    expect(element("profile-email").find('[data-test="copy"]').exists()).toBe(true);

    document.body.innerHTML = "";
    await openDialog({ accountStatus: 0 });
    expect(document.body.querySelector('[data-test="reset-password"]')).toBeNull();

    document.body.innerHTML = "";
    signIn("STAFF", ["kol:edit"]);
    await openDialog();
    expect(document.body.querySelector('[data-test="reset-password"]')).toBeNull();

    document.body.innerHTML = "";
    signIn("SUPER_ADMIN");
    await openDialog({}, true);
    expect(document.body.querySelector('[data-test="reset-password"]')).toBeNull();
  });

  it("resets after the confirmation and shows the generated password once", async () => {
    signIn("SUPER_ADMIN");
    vi.spyOn(ElMessageBox, "confirm").mockResolvedValue({ action: "confirm" } as never);
    vi.mocked(kolApi.resetKolPassword).mockResolvedValue({ password: "23456789Abcdefgh" });
    const success = vi.spyOn(ElMessage, "success").mockImplementation(() => ({}) as never);

    await openDialog();
    await element("reset-password").trigger("click");
    await flushPromises();

    expect(kolApi.resetKolPassword).toHaveBeenCalledWith("9007199254740993");
    expect(
      document.body.querySelector('[data-test="reset-password-result"] [data-test="value"]')
        ?.textContent
    ).toBe("23456789Abcdefgh");
    expect(success).toHaveBeenCalled();
  });

  it("calls nothing when the confirmation is cancelled", async () => {
    signIn("SUPER_ADMIN");
    vi.spyOn(ElMessageBox, "confirm").mockRejectedValue("cancel");

    await openDialog();
    await element("reset-password").trigger("click");
    await flushPromises();

    expect(kolApi.resetKolPassword).not.toHaveBeenCalled();
    expect(document.body.querySelector('[data-test="reset-password-result"]')).toBeNull();
  });

  it("reports a failure without showing a password", async () => {
    signIn("SUPER_ADMIN");
    vi.spyOn(ElMessageBox, "confirm").mockResolvedValue({ action: "confirm" } as never);
    vi.mocked(kolApi.resetKolPassword).mockRejectedValue(new Error("COMMON_NOT_FOUND"));

    await openDialog();
    await element("reset-password").trigger("click");
    await flushPromises();

    expect(notifyError).toHaveBeenCalled();
    expect(document.body.querySelector('[data-test="reset-password-result"]')).toBeNull();
  });

  it("clears the one-time password when the dialog reopens", async () => {
    signIn("SUPER_ADMIN");
    vi.spyOn(ElMessageBox, "confirm").mockResolvedValue({ action: "confirm" } as never);
    vi.mocked(kolApi.resetKolPassword).mockResolvedValue({ password: "23456789Abcdefgh" });

    const wrapper = await openDialog();
    await element("reset-password").trigger("click");
    await flushPromises();
    expect(document.body.querySelector('[data-test="reset-password-result"]')).not.toBeNull();

    await wrapper.setProps({ modelValue: false });
    await flushPromises();
    await wrapper.setProps({ modelValue: true });
    await flushPromises();
    expect(document.body.querySelector('[data-test="reset-password-result"]')).toBeNull();
  });
});

describe("creator profile dialog read-only switch and grouped inviter information (task 156)", () => {
  beforeEach(() => {
    document.body.innerHTML = "";
    setActivePinia(createPinia());
    vi.mocked(kolApi.editKol).mockReset();
    vi.mocked(notifyError).mockReset();
    i18n.global.locale.value = "zh-CN";
  });

  afterEach(() => {
    document.body.innerHTML = "";
    vi.restoreAllMocks();
  });

  function inputOf(testId: string): HTMLInputElement {
    // Element Plus forwards fallthrough attributes to the inner <input>, so data-test sits on it.
    const input = document.body.querySelector(`[data-test="${testId}"]`);
    if (!(input instanceof HTMLInputElement)) throw new Error(`missing input for ${testId}`);
    return input;
  }

  it("opens as a detail view, unlocks on Edit, and sends the business accounts", async () => {
    signIn("STAFF", ["kol:edit"]);
    const wrapper = await openDialog();

    // Read-only is a label/value view like the creator detail drawer, not a disabled form.
    expect(document.body.querySelector('[data-test="profile-view"]')).not.toBeNull();
    expect(document.body.querySelector('[data-test="profile-name"]')).toBeNull();
    expect(element("profile-view-name").text()).toBe("Alice");
    expect(element("profile-view-referrer").text()).toBe("Sam");
    expect(element("profile-view-referrerCommission").text()).toBe("3%");
    expect(document.body.querySelector('[data-test="profile-edit"]')).not.toBeNull();
    expect(document.body.querySelector('[data-test="profile-save"]')).toBeNull();

    expect(element("profile-inviter").text()).toBe("BD Five");
    expect(element("profile-code").text()).toMatch(/^KOL-/);
    expect(element("profile-bd-discord-view").text()).toContain("bd5#0001");
    expect(element("profile-bd-whatsapp-view").text()).toContain("+447700900123");
    expect(document.body.querySelector('[data-test="profile-bd-discord"]')).toBeNull();

    await element("profile-edit").trigger("click");
    await flushPromises();
    expect(inputOf("profile-name").disabled).toBe(false);
    expect(inputOf("profile-bd-discord").disabled).toBe(false);
    expect(document.body.querySelector('[data-test="profile-edit"]')).toBeNull();

    await element("profile-bd-discord").setValue("bd9#0001");
    await element("profile-bd-whatsapp").setValue("+447700900999");
    vi.mocked(kolApi.editKol).mockResolvedValue(null);
    await element("profile-save").trigger("click");
    await flushPromises();

    expect(kolApi.editKol).toHaveBeenCalledWith(
      "9007199254740993",
      expect.objectContaining({
        referrer: "Sam",
        referrerCommission: "3%",
        bdDiscord: "bd9#0001",
        bdWhatsapp: "+447700900999"
      })
    );
    expect(wrapper.emitted("update:modelValue")?.at(-1)).toEqual([false]);
    wrapper.unmount();
  });

  it("edits the business accounts while reviewing and sends them for approval", async () => {
    signIn("SUPER_ADMIN");
    vi.mocked(kolApi.reviewKol).mockReset().mockResolvedValue(null);
    const wrapper = await openDialog({ reviewStatus: "PENDING" }, true);

    await element("profile-social-url").setValue("https://example.test/alice");
    // The inviter name stays read-only; the business accounts are stored per creator (task 176).
    expect(element("profile-inviter").text()).toBe("BD Five");
    expect(inputOf("profile-bd-discord").disabled).toBe(false);
    expect(inputOf("profile-bd-discord").value).toBe("bd5#0001");
    expect(inputOf("profile-bd-whatsapp").value).toBe("+447700900123");
    await element("profile-bd-discord").setValue("bd9#0001");
    await element("profile-bd-whatsapp").setValue("+447700900999");
    await element("profile-save").trigger("click");
    await flushPromises();

    expect(kolApi.reviewKol).toHaveBeenCalledWith(
      kol.id,
      expect.objectContaining({
        primaryUrl: "https://example.test/alice",
        referrer: "Sam",
        referrerCommission: "3%",
        bdDiscord: "bd9#0001",
        bdWhatsapp: "+447700900999"
      })
    );
    wrapper.unmount();
  });

  it("shows the invalid field and keeps inviter edits when validation fails", async () => {
    signIn("STAFF", ["kol:edit"]);
    const wrapper = await openDialog();
    await element("profile-edit").trigger("click");
    await flushPromises();
    await element("profile-name").setValue("");
    await element("profile-bd-discord").setValue("bd9#0001");

    await element("profile-save").trigger("click");
    await flushPromises();

    expect(inputOf("profile-name").closest(".el-form-item")?.classList.contains("is-error")).toBe(
      true
    );
    expect(inputOf("profile-bd-discord").value).toBe("bd9#0001");
    expect(kolApi.editKol).not.toHaveBeenCalled();
    wrapper.unmount();
  });

  it("loads, saves and clears the creator Discord independently of the business account", async () => {
    signIn("STAFF", ["kol:edit"]);
    const wrapper = await openDialog({ discord: "creator.name" });
    expect(element("profile-discord-view").text()).toContain("creator.name");
    await element("profile-edit").trigger("click");
    await flushPromises();
    expect(document.body.textContent).not.toContain(i18n.global.t("kol.inviterHint"));
    expect(document.body.textContent).not.toContain(i18n.global.t("kol.inviterAccountsHint"));
    await element("profile-discord").setValue(" updated.creator ");
    vi.mocked(kolApi.editKol).mockResolvedValue(null);
    await element("profile-save").trigger("click");
    await flushPromises();
    expect(kolApi.editKol).toHaveBeenLastCalledWith(
      kol.id,
      expect.objectContaining({
        discord: "updated.creator",
        bdDiscord: "bd5#0001"
      })
    );
    await element("profile-discord").setValue("");
    await element("profile-save").trigger("click");
    await flushPromises();
    expect(kolApi.editKol).toHaveBeenLastCalledWith(
      kol.id,
      expect.objectContaining({ discord: null })
    );
    wrapper.unmount();
  });

  it.each([
    ["tiktok", "@alice"],
    ["TikTok", ""],
    ["TikTok", "x".repeat(65)]
  ])("blocks invalid review details: %s / %s", async (platform, handle) => {
    signIn("STAFF", ["kol:edit"]);
    vi.mocked(kolApi.reviewKol).mockReset();
    const wrapper = await openDialog(
      {
        reviewStatus: "PENDING",
        socialAccounts: [{ platform, handle, url: null, followers: null, primary: true }]
      },
      true
    );
    await element("profile-save").trigger("click");
    await flushPromises();
    expect(kolApi.reviewKol).not.toHaveBeenCalled();
    expect(document.body.querySelector(".el-form-item.is-error")).not.toBeNull();
    expect(
      document.body
        .querySelector('[data-test="profile-name"]')
        ?.closest(".el-form-item")
        ?.classList.contains("is-required")
    ).toBe(true);
    wrapper.unmount();
  });

  it("keeps absent social details optional during review", async () => {
    signIn("STAFF", ["kol:edit"]);
    vi.mocked(kolApi.reviewKol).mockReset().mockResolvedValue(null);
    const wrapper = await openDialog({ reviewStatus: "PENDING", socialAccounts: [] }, true);
    await element("profile-save").trigger("click");
    await flushPromises();
    expect(kolApi.reviewKol).toHaveBeenCalledWith(
      kol.id,
      expect.objectContaining({ primaryPlatform: null, primaryHandle: null })
    );
    wrapper.unmount();
  });

  it("shows plain creator contacts and platform without an avatar", async () => {
    signIn("STAFF", ["kol:edit"]);
    const wrapper = await openDialog({
      discord: "creator",
      whatsapp: "+8613800000000",
      phone: "+8613900000000"
    });
    expect(document.body.querySelector(".profile-avatar")).toBeNull();
    expect(document.body.querySelector(".profile-platform-tag")).toBeNull();
    expect(
      document.body.querySelectorAll('.profile-section--contact [data-test="copy"]')
    ).toHaveLength(1);
    expect(element("profile-discord-view").text()).toBe("creator");
    wrapper.unmount();
  });

  it("goes back to read-only when an edited profile is reopened", async () => {
    signIn("STAFF", ["kol:edit"]);
    const wrapper = await openDialog();
    await element("profile-edit").trigger("click");
    await flushPromises();
    expect(document.body.querySelector('[data-test="profile-save"]')).not.toBeNull();

    await wrapper.setProps({ modelValue: false });
    await flushPromises();
    await wrapper.setProps({ modelValue: true });
    await flushPromises();

    expect(document.body.querySelector('[data-test="profile-save"]')).toBeNull();
    expect(document.body.querySelector('[data-test="profile-edit"]')).not.toBeNull();
    expect(document.body.querySelector('[data-test="profile-view"]')).not.toBeNull();
    wrapper.unmount();
  });
});

describe("creator phone fields with a country selector (task 161)", () => {
  beforeEach(() => {
    document.body.innerHTML = "";
    setActivePinia(createPinia());
    vi.mocked(kolApi.editKol).mockReset();
    vi.mocked(notifyError).mockReset();
    i18n.global.locale.value = "zh-CN";
  });

  afterEach(() => {
    document.body.innerHTML = "";
    vi.restoreAllMocks();
  });

  function inputOf(testId: string): HTMLInputElement {
    // Element Plus forwards fallthrough attributes to the inner <input>, so data-test sits on it.
    const input = document.body.querySelector(`[data-test="${testId}"]`);
    if (!(input instanceof HTMLInputElement)) throw new Error(`missing input for ${testId}`);
    return input;
  }

  it("splits a stored number and saves it back as E.164", async () => {
    signIn("STAFF", ["kol:edit"]);
    const wrapper = await openDialog({ whatsapp: "+491716422826" });
    await element("profile-edit").trigger("click");
    await flushPromises();

    expect(inputOf("profile-whatsapp").value).toBe("1716422826");
    const segment = inputOf("profile-whatsapp").closest(".phone-input");
    expect(segment?.querySelector(".phone-input__code")?.textContent).toContain("德国 +49");

    await element("profile-whatsapp").setValue("171 642 9999");
    vi.mocked(kolApi.editKol).mockResolvedValue(null);
    await element("profile-save").trigger("click");
    await flushPromises();

    expect(kolApi.editKol).toHaveBeenCalledWith(
      "9007199254740993",
      expect.objectContaining({ whatsapp: "+491716429999", phone: null })
    );
    wrapper.unmount();
  });
});
