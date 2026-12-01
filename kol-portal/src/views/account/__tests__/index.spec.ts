import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import ElementPlus from "element-plus";
import { createPinia } from "pinia";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { getMe, updateMe, updateMyContactInfo } from "@/api/auth";
import { listPayoutAccounts } from "@/api/payout-account";
import { ApiError } from "@/utils/http/error";
import { i18n } from "@/locales";
import AccountPage from "../index.vue";

vi.mock("@/api/auth", () => ({
  getMe: vi.fn(),
  updateMe: vi.fn(),
  updateMyContactInfo: vi.fn(),
  changePassword: vi.fn()
}));
vi.mock("@/api/payout-account", () => ({
  listPayoutAccounts: vi.fn(),
  createPayoutAccount: vi.fn(),
  updatePayoutAccount: vi.fn(),
  uploadQrFile: vi.fn(),
  setDefaultPayoutAccount: vi.fn()
}));
let wrapper: VueWrapper;
beforeEach(() => {
  localStorage.clear();
  vi.clearAllMocks();
  vi.mocked(getMe).mockResolvedValue({
    kolCode: "t60_creator",
    name: "Creator",
    email: "t60_creator@example.test",
    tenantName: "t60_company",
    country: null,
    primaryPlatform: "TikTok",
    primaryHandle: "creator"
  });
  vi.mocked(listPayoutAccounts).mockResolvedValue([]);
});
afterEach(() => wrapper?.unmount());
async function page() {
  wrapper = mount(AccountPage, {
    global: { plugins: [ElementPlus, i18n, createPinia()], stubs: { RouterLink: true } }
  });
  await flushPromises();
}
/** Element Plus debounces the visible error state by 100 ms. */
async function settleErrors() {
  await flushPromises();
  await new Promise(resolve => setTimeout(resolve, 120));
  await flushPromises();
}

describe("creator profile validation", () => {
  it("keeps the nickname above the creator code as read-only text (task 122)", async () => {
    await page();
    const identity = wrapper.get('[data-test="identity-card"]');
    const nickname = identity.get('[data-test="profile-name"]');
    expect(nickname.find("input").exists()).toBe(false);
    expect(nickname.text()).toBe("Creator");
    expect(identity.get('[data-test="profile-system-id"]').text()).toContain("t60_creator");
    expect(wrapper.text()).toContain(i18n.global.t("account.nicknameHint"));
    expect(identity.get('[data-test="commission-rate"]').text()).toContain(
      i18n.global.t("account.ratePending")
    );
    expect(identity.find("details").exists()).toBe(false);
  });

  it("submits only the primary social slot, never the nickname", async () => {
    vi.mocked(updateMe).mockResolvedValue({
      kolCode: "t60_creator",
      name: "Creator",
      email: "t60_creator@example.test",
      tenantName: "t60_company",
      country: null,
      primaryPlatform: "YouTube",
      primaryHandle: "@creator"
    });
    await page();
    await wrapper.get('[data-test="promotion-edit"]').trigger("click");
    await wrapper.get('[data-test="profile-platform"] input[value="YouTube"]').setValue();
    await wrapper.get('[data-test="profile-handle"]').setValue("@creator");
    await wrapper.get('[data-test="profile-save"]').trigger("click");
    await flushPromises();
    expect(updateMe).toHaveBeenCalledWith({
      primaryPlatform: "YouTube",
      primaryHandle: "@creator"
    });
  });
  it("shows email and system ID as plain CopyText (L-101)", async () => {
    await page();
    // L-101: email / system ID are CopyText, not read-only inputs (other fields may use inputs).
    const emailItem = wrapper.get('[data-test="profile-email"]');
    const systemItem = wrapper.get('[data-test="profile-system-id"]');
    expect(emailItem.find("input").exists()).toBe(false);
    expect(systemItem.find("input").exists()).toBe(false);
    expect(emailItem.get('[data-test="value"]').text()).toBe("t60_creator@example.test");
    expect(systemItem.get('[data-test="value"]').text()).toBe("t60_creator");
    expect(emailItem.find('[data-test="copy"]').exists()).toBe(true);
    expect(systemItem.find('[data-test="copy"]').exists()).toBe(true);
  });

  it("saves and clears optional contact rows without changing the promotion account", async () => {
    const profile = await getMe();
    await page();
    expect(wrapper.get('[data-test="contact-value-phone"]').text()).toBe(
      i18n.global.t("account.contactEmpty")
    );
    await wrapper.get('[data-test="edit-contact-info"]').trigger("click");
    await wrapper.get('input[data-test="contact-input-phone"]').setValue("123");
    const form = wrapper.get("form.identity-contact-form");
    await form.trigger("submit");
    expect(updateMyContactInfo).not.toHaveBeenCalled();

    vi.mocked(updateMyContactInfo).mockResolvedValue({
      ...profile,
      phone: "+12025550123",
      whatsapp: null
    });
    await wrapper.get('input[data-test="contact-input-phone"]').setValue("+12025550123");
    await form.trigger("submit");
    await flushPromises();
    expect(updateMyContactInfo).toHaveBeenCalledWith({ phone: "+12025550123", whatsapp: null });
    expect(wrapper.get('[data-test="contact-value-phone"]').text()).toContain("+12025550123");

    vi.mocked(updateMyContactInfo).mockResolvedValue({
      ...profile,
      phone: null,
      whatsapp: "+12025550124"
    });
    await wrapper.get('[data-test="edit-contact-info"]').trigger("click");
    await wrapper.get('input[data-test="contact-input-phone"]').setValue("");
    await wrapper.get('input[data-test="contact-input-whatsapp"]').setValue("+12025550124");
    await form.trigger("submit");
    await flushPromises();
    expect(updateMyContactInfo).toHaveBeenLastCalledWith({ phone: null, whatsapp: "+12025550124" });
    expect(wrapper.get('[data-test="promotion-entry"]').text()).toContain("creator");
    expect(updateMe).not.toHaveBeenCalled();
  });

  it("shows the three cards together and opens the password form from the footer", async () => {
    await page();
    expect(wrapper.findAll("h1")).toHaveLength(1);
    expect(wrapper.find('[role="tab"]').exists()).toBe(false);
    for (const card of ["identity-card", "promotion-card", "payout-card"]) {
      expect(wrapper.find(`[data-test="${card}"]`).exists()).toBe(true);
    }
    expect(wrapper.find('[data-test="promotion-entry"]').exists()).toBe(true);
    expect(wrapper.find('[data-test="profile-handle"]').exists()).toBe(false);
    expect(wrapper.find('[data-test="payout-card"] [data-test="type-input"]').exists()).toBe(true);
    expect(wrapper.find('[data-test="password-form"]').exists()).toBe(false);
    await wrapper.get('[data-test="open-password"]').trigger("click");
    expect(wrapper.find('[data-test="password-form"]').exists()).toBe(true);
  });

  it("shows the promotion form directly for incomplete profiles", async () => {
    const profile = await getMe();
    vi.mocked(getMe).mockResolvedValue({ ...profile, primaryPlatform: null, primaryHandle: null });
    await page();
    expect(wrapper.find('[data-test="promotion-entry"]').exists()).toBe(false);
    expect(wrapper.get<HTMLInputElement>('[data-test="profile-handle"]').element.value).toBe("");
    expect(
      wrapper.find('[data-test="profile-platform"] input[value="TikTok"]:checked').exists()
    ).toBe(true);
  });

  it("requires a platform name for Other and restores it when editing", async () => {
    const profile = await getMe();
    vi.mocked(updateMe).mockResolvedValue({
      ...profile,
      primaryPlatform: "Pinterest",
      primaryHandle: "creator"
    });
    await page();
    await wrapper.get('[data-test="promotion-edit"]').trigger("click");
    await wrapper.get('[data-test="profile-platform"] input[value="Other"]').setValue();
    await wrapper.get('[data-test="profile-save"]').trigger("click");
    await settleErrors();
    expect(updateMe).not.toHaveBeenCalled();
    const input = wrapper.get('input[data-test="profile-custom-platform"]');
    expect(input.element.closest(".el-form-item")?.textContent).toContain(
      i18n.global.t("account.platformNameRequired")
    );
    await input.setValue(" Pinterest ");
    await wrapper.get('[data-test="profile-save"]').trigger("click");
    await flushPromises();
    expect(updateMe).toHaveBeenCalledWith({
      primaryPlatform: "Pinterest",
      primaryHandle: "creator"
    });
    expect(wrapper.get('[data-test="promotion-entry"]').text()).toContain("Pinterest");
    await wrapper.get('[data-test="promotion-edit"]').trigger("click");
    expect(
      (wrapper.get('input[data-test="profile-custom-platform"]').element as HTMLInputElement).value
    ).toBe("Pinterest");
  });

  it("enforces the backend handle length instead of allowing 255 characters", async () => {
    await page();
    await wrapper.get('[data-test="promotion-edit"]').trigger("click");
    expect(wrapper.get('[data-test="profile-handle"]').attributes("maxlength")).toBe("128");
    await wrapper.get('[data-test="profile-handle"]').setValue("x".repeat(129));
    await wrapper.get('[data-test="profile-save"]').trigger("click");
    expect(updateMe).not.toHaveBeenCalled();
  });
  it("checks the platform and trimmed handle as a pair", async () => {
    await page();
    await wrapper.get('[data-test="promotion-edit"]').trigger("click");
    await wrapper.get('[data-test="profile-handle"]').setValue("   ");
    await wrapper.get('[data-test="profile-save"]').trigger("click");
    expect(updateMe).not.toHaveBeenCalled();
  });
});

describe("creator profile feedback (task 104)", () => {
  it("shows the platform and handle pair error under the handle field", async () => {
    await page();
    await wrapper.get('[data-test="promotion-edit"]').trigger("click");
    await wrapper.get('[data-test="profile-handle"]').setValue("");
    await wrapper.get('[data-test="profile-save"]').trigger("click");
    await settleErrors();
    const field = wrapper.get('[data-test="profile-handle"]').element.closest(".el-form-item");
    expect(field?.textContent).toContain(i18n.global.t("register.socialPairRequired"));
    wrapper.unmount();
  });

  it("keeps the retry only for a failed profile load", async () => {
    vi.mocked(getMe).mockRejectedValue(
      new ApiError({ status: 500, errorCode: "COMMON_INTERNAL_ERROR", traceId: "t104-load" })
    );
    await page();
    expect(wrapper.find('[data-test="load-retry"]').exists()).toBe(true);
    expect(wrapper.text()).toContain("t104-load");
    wrapper.unmount();
  });
});
