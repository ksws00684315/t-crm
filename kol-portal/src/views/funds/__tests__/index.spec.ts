import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import ElementPlus, { ElDialog, ElMessageBox } from "element-plus";
import { createPinia } from "pinia";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import * as api from "@/api/creator";
import { uploadQrFile } from "@/api/payout-account";
import { enUS, i18n } from "@/locales";
import { ApiError } from "@/utils/http/error";
import FundsPage from "../index.vue";

const nav = vi.hoisted(() => ({
  route: { query: {} as Record<string, string> },
  push: vi.fn(),
  replace: vi.fn()
}));
vi.mock("vue-router", () => ({
  useRoute: () => nav.route,
  useRouter: () => ({ push: nav.push, replace: nav.replace })
}));
vi.mock("@/api/creator", () => ({
  getFundSummary: vi.fn(),
  getFundRecords: vi.fn(),
  getWithdrawalConditions: vi.fn(),
  getWithdrawalAccounts: vi.fn(),
  submitWithdrawal: vi.fn(),
  withdrawWithdrawal: vi.fn()
}));
vi.mock("@/api/payout-account", () => ({ uploadQrFile: vi.fn() }));

let wrapper: VueWrapper;
const conditions: api.WithdrawalConditions = {
  currency: "CNY",
  minimum: "200.00",
  version: 3,
  available: "1000.00",
  occupied: "0.00",
  frozen: "0.00",
  estimated: "1000.00",
  withdrawalFrozen: false,
  canApply: true,
  unverifiedCount: 0
};

beforeEach(() => {
  vi.resetAllMocks();
  nav.route.query = {};
  i18n.global.locale.value = "en-US";
  vi.mocked(api.getFundSummary).mockResolvedValue({
    fundSummary: {
      totalIncomeCny: "0.00",
      commissionIncomeCny: "0.00",
      estimatedCommissionCny: "1000.00",
      totalCommissionCny: "0.00",
      withdrawnCny: "0.00",
      withdrawingCny: "0.00",
      frozenCny: "0.00",
      receivedPrepayCny: "0.00",
      availableCny: "1000.00",
      prepayDeductionCny: "0.00",
      prepayOutstandingCny: "0.00",
      asOf: "2026-10-26T00:00:00Z"
    }
  });
  vi.mocked(api.getFundRecords).mockResolvedValue({ items: [], total: 0, page: 1, size: 20 });
  vi.mocked(api.getWithdrawalConditions).mockResolvedValue({ ...conditions });
  vi.mocked(api.getWithdrawalAccounts).mockResolvedValue([
    {
      id: "10",
      accountType: "PAYPAL",
      account: "p***@example.test",
      holderName: "Creator",
      currency: "USD",
      network: null,
      defaultAccount: true,
      maskedAccount: "p***@example.test"
    }
  ]);
});
afterEach(() => {
  wrapper?.unmount();
  document.body.innerHTML = "";
});

const dataTableStub = {
  name: "DataTable",
  props: ["rows"],
  template: '<div><slot v-for="row in rows" name="cell-amount" :row="row" /></div>'
};

function record(overrides: Partial<api.FundRecord> = {}): api.FundRecord {
  return {
    id: "42",
    type: "COMMISSION",
    appliedAt: "2026-10-25T00:00:00Z",
    applicationNo: "WD42",
    amount: "100.00",
    currency: "CNY",
    maskedRecipient: "PayPal · p***@example.test",
    receivedAt: null,
    publicStatus: "PENDING_REVIEW",
    sourceId: "42",
    ...overrides
  };
}
async function page(options: { realTable?: boolean } = {}) {
  wrapper = mount(FundsPage, {
    attachTo: document.body,
    global: {
      plugins: [ElementPlus, i18n, createPinia()],
      stubs: { RouterLink: true, ...(options.realTable ? {} : { DataTable: dataTableStub }) }
    }
  });
  await flushPromises();
}
async function apply() {
  await wrapper.get('[data-test="apply-withdrawal"]').trigger("click");
  await flushPromises();
}
async function submit(amount = "250.00") {
  await wrapper.get('[data-test="withdrawal-amount"]').setValue(amount);
  await wrapper.get('[data-test="submit-withdrawal"]').trigger("click");
  await flushPromises();
}
/** Element Plus debounces the visible error state by 100 ms. */
async function settleErrors() {
  await flushPromises();
  await new Promise(resolve => setTimeout(resolve, 120));
  await flushPromises();
}

describe("creator fund records list states", () => {
  it("hides the empty copy and the pager when loading fails", async () => {
    vi.mocked(api.getFundRecords).mockRejectedValue(new Error("network"));
    await page({ realTable: true });
    expect(wrapper.text()).toContain(enUS.funds.loadFailed);
    expect(wrapper.text()).not.toContain(enUS.funds.empty);
    expect(wrapper.text()).not.toContain(enUS.table.total.replace("{total}", "0"));
    expect(wrapper.find(".data-table__empty").exists()).toBe(false);
    expect(wrapper.find(".data-table__pager").exists()).toBe(false);
    expect(wrapper.find(".fund-records-pager").exists()).toBe(false);
  });

  it("shows the empty copy without a pager on an empty list", async () => {
    await page({ realTable: true });
    expect(wrapper.text()).toContain(enUS.funds.empty);
    expect(wrapper.find(".data-table__pager").exists()).toBe(false);
    expect(wrapper.find(".fund-records-pager").exists()).toBe(false);
  });
});

describe("funds page title and masked accounts (task 104)", () => {
  it("puts the only page title at the top of the first card and shows the fund activity heading", async () => {
    await page({ realTable: true });
    const card = wrapper.get('[data-test="progress-card"]');
    expect(card.get(".funds-heading").element.firstElementChild?.tagName).toBe("H1");
    expect(wrapper.findAll("h1")).toHaveLength(1);
    expect(wrapper.get(".data-table__page-title").text()).toBe(enUS.funds.recordsTitle);
    expect(wrapper.find('[data-test="progress-card"]').text()).not.toContain(
      enUS.funds.recordsTitle
    );
  });

  it("shows the event and time without the payout account", async () => {
    vi.mocked(api.getFundRecords).mockResolvedValue({
      items: [record()],
      total: 1,
      page: 1,
      size: 20
    });
    await page({ realTable: true });
    const event = wrapper.get(".records-table tbody .record-event");
    expect(event.findAll("strong, small")).toHaveLength(2);
    expect(event.text()).toContain(enUS.funds.withdrawal);
    expect(wrapper.text()).not.toContain("p***@example.test");
  });
});

describe("withdrawal field validation (task 104)", () => {
  it("shows an amount error under the field instead of a page-level alert", async () => {
    await page();
    await apply();
    await submit("100.00");
    await settleErrors();
    const field = wrapper.get('[data-test="withdrawal-amount-field"]');
    expect(field.text()).toContain("¥200.00");
    expect(field.classes()).toContain("is-error");
    expect(wrapper.find(".el-dialog .el-alert").exists()).toBe(false);
  });

  it("defaults to the full available amount and requires PayPal details without saved accounts", async () => {
    vi.mocked(api.getWithdrawalAccounts).mockResolvedValue([]);
    await page();
    await apply();
    expect((wrapper.get('[data-test="withdrawal-amount"]').element as HTMLInputElement).value).toBe(
      "1000.00"
    );
    const amount = wrapper.get('[data-test="withdrawal-amount"]');
    await amount.setValue("220.00");
    await wrapper.get('[data-test="withdrawal-fill-amount"]').trigger("click");
    expect((amount.element as HTMLInputElement).value).toBe("1000.00");
    expect(wrapper.get('[data-test="submit-withdrawal"]').attributes("disabled")).toBeDefined();
    expect(wrapper.find('[data-test="withdrawal-recipient"]').exists()).toBe(false);
    await wrapper.get('[data-test="withdrawal-account"]').setValue("creator@example.test");
    await wrapper.get('[data-test="withdrawal-holder"]').setValue("Creator");
    expect(wrapper.get('[data-test="submit-withdrawal"]').attributes("disabled")).toBeUndefined();
    await wrapper.get('input[data-test="withdrawal-currency"]').setValue("cad");
    expect(wrapper.get('[data-test="submit-withdrawal"]').text()).toBe(enUS.funds.submit);
    await submit("250.00");
    expect(api.submitWithdrawal).toHaveBeenCalledWith(
      expect.objectContaining({
        amount: "250.00",
        account: {
          type: "PAYPAL",
          account: "creator@example.test",
          holder: "Creator",
          currency: "CAD"
        }
      })
    );
  });

  it("requires an explicit choice when there are saved accounts but no default", async () => {
    const [savedAccount] = await api.getWithdrawalAccounts();
    vi.mocked(api.getWithdrawalAccounts).mockResolvedValue([
      { ...savedAccount, defaultAccount: false }
    ]);
    await page();
    await apply();

    expect(wrapper.get('[data-test="withdrawal-recipient"]').text()).toContain(
      enUS.funds.chooseExistingAccount
    );
    expect(wrapper.find('[data-test="withdrawal-account"]').exists()).toBe(false);
    expect(wrapper.get('[data-test="submit-withdrawal"]').attributes("disabled")).toBeDefined();

    await wrapper.get('#withdrawal-account-choices input[value="10"]').setValue();
    expect(wrapper.get('[data-test="submit-withdrawal"]').attributes("disabled")).toBeUndefined();
    expect(wrapper.find('[data-test="withdrawal-account"]').exists()).toBe(false);

    await wrapper.get('[data-test="withdrawal-switch-account"]').trigger("click");
    await wrapper.get('#withdrawal-account-choices input[value="manual"]').setValue();
    expect(wrapper.find('[data-test="withdrawal-account"]').exists()).toBe(true);
  });

  it("starts with the default recipient and lets the creator switch or enter new details", async () => {
    const [defaultOption] = await api.getWithdrawalAccounts();
    vi.mocked(api.getWithdrawalAccounts).mockResolvedValue([
      {
        ...defaultOption,
        id: "11",
        defaultAccount: false,
        accountType: "USDT",
        maskedAccount: "TDe****5Hj4",
        network: "TRC20"
      },
      defaultOption
    ]);
    await page();
    await apply();
    expect(wrapper.get('[data-test="withdrawal-recipient"]').text()).toContain(
      "PayPal · p***@example.test"
    );
    expect(wrapper.find('[data-test="withdrawal-account"]').exists()).toBe(false);
    const toggle = wrapper.get('[data-test="withdrawal-switch-account"]');
    await toggle.trigger("click");
    await wrapper.get('#withdrawal-account-choices input[value="11"]').setValue();
    expect(wrapper.get('[data-test="withdrawal-recipient"]').text()).toContain(
      "USDT · TDe****5Hj4"
    );
    await toggle.trigger("click");
    await wrapper.get('#withdrawal-account-choices input[value="manual"]').setValue();
    expect(wrapper.get('[data-test="withdrawal-recipient"]').text()).toContain(
      enUS.funds.newAccountHeading
    );
    expect(wrapper.find('[data-test="withdrawal-account"]').exists()).toBe(true);
    expect((wrapper.get('[data-test="withdrawal-amount"]').element as HTMLInputElement).value).toBe(
      "1000.00"
    );
  });
});

describe("creator withdrawal application", () => {
  it("renders foreign-currency history amounts without a CNY symbol", async () => {
    vi.mocked(api.getFundRecords).mockResolvedValue({
      items: [
        {
          id: "p-1",
          type: "SETTLEMENT",
          appliedAt: null,
          applicationNo: "P1",
          amount: "100.00",
          currency: "USD",
          maskedRecipient: null,
          receivedAt: null,
          publicStatus: "PAID",
          sourceId: "1"
        }
      ],
      total: 1,
      page: 1,
      size: 20
    });
    await page();
    expect(wrapper.get('[data-test="fund-record-amount"]').text()).toBe("$100.00");
    const card = wrapper.get('[data-test="fund-record-card"]');
    expect(card.text()).toContain("P1");
    expect(card.text()).toContain("$100.00");
  });

  it("resets history to the first page when changing page size", async () => {
    await page();
    const table = wrapper.findComponent({ name: "DataTable" });
    table.vm.$emit("update:page", 2);
    await flushPromises();
    expect(api.getFundRecords).toHaveBeenLastCalledWith({ page: 2, size: 20 });
    vi.mocked(api.getFundRecords).mockClear();
    table.vm.$emit("update:size", 50);
    table.vm.$emit("update:page", 1);
    await flushPromises();
    expect(api.getFundRecords).toHaveBeenCalledTimes(1);
    expect(api.getFundRecords).toHaveBeenLastCalledWith({ page: 1, size: 50 });
  });
  it("does not send the button event as previousId on a new application", async () => {
    await page();
    await apply();
    await submit();
    expect(api.submitWithdrawal).toHaveBeenCalledWith({
      amount: "250.00",
      payoutAccountId: "10",
      note: "",
      idempotencyKey: expect.any(String)
    });
  });

  it("prefills the rejected amount and sends its id on resubmission", async () => {
    vi.mocked(api.getFundRecords).mockResolvedValue({
      items: [record({ id: "42", publicStatus: "REJECTED", amount: "325.50" })],
      total: 1,
      page: 1,
      size: 20
    });
    await page();
    await wrapper.get('[data-test="resubmit-withdrawal"]').trigger("click");
    await flushPromises();
    expect((wrapper.get('[data-test="withdrawal-amount"]').element as HTMLInputElement).value).toBe(
      "325.50"
    );
    await wrapper.get('[data-test="submit-withdrawal"]').trigger("click");
    await flushPromises();
    expect(api.submitWithdrawal).toHaveBeenCalledWith(
      expect.objectContaining({ amount: "325.50", previousId: "42" })
    );
  });

  it("shows the server block reason and disables a frozen application", async () => {
    vi.mocked(api.getWithdrawalConditions).mockResolvedValue({
      ...conditions,
      withdrawalFrozen: true,
      canApply: false
    });
    await page();
    await apply();
    expect(wrapper.get('[data-test="withdrawal-conditions"]').text()).toContain(
      i18n.global.t("funds.withdrawalFrozen")
    );
    expect(wrapper.get('[data-test="submit-withdrawal"]').attributes("disabled")).toBeDefined();
    expect(api.submitWithdrawal).not.toHaveBeenCalled();
  });

  it("shows a visible error when withdrawal conditions cannot load", async () => {
    vi.mocked(api.getWithdrawalConditions).mockRejectedValue(
      new ApiError({ status: 503, errorCode: "COMMON_INTERNAL_ERROR", traceId: "t60-conditions" })
    );
    await page();
    await apply();
    expect(wrapper.text()).toContain("t60-conditions");
    expect(wrapper.get('[data-test="submit-withdrawal"]').attributes("disabled")).toBeDefined();
  });

  it("reuses the key after a lost response but renews it when the request changes", async () => {
    vi.mocked(api.submitWithdrawal).mockRejectedValue(
      new ApiError({ status: 0, errorCode: "NETWORK_ERROR", traceId: null })
    );
    await page();
    await apply();
    await submit();
    await submit();
    await submit("300.00");
    const calls = vi.mocked(api.submitWithdrawal).mock.calls;
    expect(calls).toHaveLength(3);
    expect(calls[0][0].idempotencyKey).toBe(calls[1][0].idempotencyKey);
    expect(calls[2][0].idempotencyKey).not.toBe(calls[1][0].idempotencyKey);
  });

  it("uploads and sends an inline USDT QR file using a string id", async () => {
    vi.mocked(api.getWithdrawalAccounts).mockResolvedValue([]);
    let finishUpload!: (value: { fileId: string }) => void;
    vi.mocked(uploadQrFile).mockImplementation(
      () =>
        new Promise(resolve => {
          finishUpload = resolve;
        })
    );
    await page();
    await apply();
    await wrapper.get('[data-test="withdrawal-account-type"] input[value="USDT"]').setValue();
    await flushPromises();
    await wrapper.get('[data-test="withdrawal-account"]').setValue("T1234567890");
    await wrapper.get('input[data-test="withdrawal-network"]').setValue("Polygon PoS");
    expect(wrapper.find('[data-test="withdrawal-holder"]').exists()).toBe(false);
    expect(wrapper.get('[data-test="submit-withdrawal"]').attributes("disabled")).toBeDefined();
    const input = wrapper.get('[data-test="withdrawal-qr"] input[type="file"]');
    const file = new File(["png"], "t60-qr.png", { type: "image/png" });
    Object.defineProperty(input.element, "files", { value: [file] });
    await input.trigger("change");
    expect(wrapper.findComponent(ElDialog).props("showClose")).toBe(false);
    expect(wrapper.findComponent(ElDialog).props("closeOnPressEscape")).toBe(false);
    expect(wrapper.get('[data-test="submit-withdrawal"]').attributes("disabled")).toBeDefined();
    finishUpload({ fileId: "9007199254740993" });
    await flushPromises();
    await submit();
    expect(uploadQrFile).toHaveBeenCalledWith(file);
    expect(api.submitWithdrawal).toHaveBeenCalledWith(
      expect.objectContaining({
        account: {
          type: "USDT",
          account: "T1234567890",
          network: "Polygon PoS",
          qrFileId: "9007199254740993"
        }
      })
    );
  });
});

describe("commission progress (task 92 section 4.1)", () => {
  function summary(overrides: Partial<api.FundSummary>): api.FundSummary {
    return {
      totalIncomeCny: "0.00",
      commissionIncomeCny: "0.00",
      estimatedCommissionCny: "1000.00",
      totalCommissionCny: "0.00",
      withdrawnCny: "200.00",
      withdrawingCny: "100.00",
      frozenCny: "300.00",
      receivedPrepayCny: "0.00",
      availableCny: "400.00",
      prepayDeductionCny: "0.00",
      prepayOutstandingCny: "0.00",
      asOf: "2026-10-26T00:00:00Z",
      ...overrides
    };
  }
  const step = (key: string) => wrapper.get(`[data-test="step-${key}-amount"]`).text();

  it("combines the paid and occupied balances in the withdrawals card", async () => {
    vi.mocked(api.getFundSummary).mockResolvedValue({ fundSummary: summary({}) });
    await page();
    expect(wrapper.findAll('[data-test^="step-"]:not([data-test$="-amount"])')).toHaveLength(3);
    expect(step("frozen")).toBe("¥300.00");
    expect(step("withdrawable")).toBe("¥400.00");
    expect(wrapper.find('[data-test="step-withdrawing"]').exists()).toBe(false);
    expect(step("withdrawn")).toBe("¥300.00");
    expect(wrapper.text()).toContain("Paid ¥200.00 + in progress ¥100.00");
    expect(wrapper.text()).toContain(enUS.funds.stepFrozenCaption);
    expect(wrapper.text()).toContain(enUS.funds.stepWithdrawableCaption);
    // The totals that only the workspace shows are not repeated here.
    expect(wrapper.text()).not.toContain("Estimated");
  });

  it("shows the remaining amount and disables withdrawal below the configured minimum", async () => {
    vi.mocked(api.getFundSummary).mockResolvedValue({
      fundSummary: summary({ availableCny: "68.55" })
    });
    await page();
    const card = wrapper.get('[data-test="step-withdrawable"]');
    expect(card.text()).toContain("Below minimum");
    expect(card.text()).toContain("¥131.45");
    expect(card.text()).toContain("34%");
    expect(Number(card.get("progress").attributes("value"))).toBe(34.27);
    expect(card.get('[data-test="apply-withdrawal"]').attributes("disabled")).toBeDefined();
  });

  it("allows opening the withdrawal form at the exact minimum", async () => {
    vi.mocked(api.getFundSummary).mockResolvedValue({
      fundSummary: summary({ availableCny: "200.00" })
    });
    await page();
    const card = wrapper.get('[data-test="step-withdrawable"]');
    expect(card.find("progress").exists()).toBe(false);
    expect(card.get('[data-test="apply-withdrawal"]').attributes("disabled")).toBeUndefined();
  });

  it("shows a negative withdrawable amount in red", async () => {
    vi.mocked(api.getFundSummary).mockResolvedValue({
      fundSummary: summary({ availableCny: "-25.50" })
    });
    await page();
    expect(step("withdrawable")).toBe("-¥25.50");
    expect(wrapper.get('[data-test="step-withdrawable-amount"]').classes()).toContain("negative");
  });

  it("explains the repaid and outstanding advance, and hides the line when both are zero", async () => {
    await page();
    expect(wrapper.find('[data-test="prepay-note"]').exists()).toBe(false);
    wrapper.unmount();
    vi.mocked(api.getFundSummary).mockResolvedValue({
      fundSummary: summary({ prepayDeductionCny: "200.00", prepayOutstandingCny: "300.00" })
    });
    await page();
    expect(wrapper.get('[data-test="prepay-note"]').text()).toBe(
      "Advances deducted: ¥200.00. Pending deduction: ¥300.00."
    );
  });

  it("shows the note when only the outstanding part is not zero", async () => {
    vi.mocked(api.getFundSummary).mockResolvedValue({
      fundSummary: summary({ prepayOutstandingCny: "300.00" })
    });
    await page();
    expect(wrapper.get('[data-test="prepay-note"]').text()).toContain("¥0.00");
  });
});

describe("L-123 (task 135): status label fallback", () => {
  /** Cast keeps the malformed payloads the backend must never send but the page must survive. */
  const broken = (value: unknown) => record({ publicStatus: value as string });

  it("renders every known status with its copy and never a language key", async () => {
    vi.mocked(api.getFundRecords).mockResolvedValue({
      items: [
        ...(["PENDING_REVIEW", "PENDING_PAYMENT", "PAID", "REJECTED", "WITHDRAWN"] as const).map(
          (status, index) =>
            record({ id: String(index), applicationNo: `WD${index}`, publicStatus: status })
        )
      ],
      total: 5,
      page: 1,
      size: 20
    });
    await page({ realTable: true });
    const labels = wrapper
      .findAll('.records-table tbody [data-test="fund-record-status"]')
      .map(tag => tag.text());
    expect(labels).toEqual([
      enUS.funds.status.PENDING_REVIEW,
      enUS.funds.status.PENDING_PAYMENT,
      enUS.funds.status.PAID,
      enUS.funds.status.REJECTED,
      enUS.funds.status.WITHDRAWN
    ]);
    expect(wrapper.text()).not.toContain("funds.status.");
  });

  it.each([undefined, null, "", "SOMETHING_NEW"])(
    "shows the neutral label for the unknown status %j instead of the raw value",
    async value => {
      vi.mocked(api.getFundRecords).mockResolvedValue({
        items: [broken(value)],
        total: 1,
        page: 1,
        size: 20
      });
      await page({ realTable: true });
      const tag = wrapper.get('[data-test="fund-record-status"]');
      expect(tag.text()).toBe(enUS.funds.statusUnknown);
      expect(tag.text()).not.toContain("funds.status.");
      expect(tag.text()).not.toContain("undefined");
    }
  );
});

describe("withdrawal actions and the ?apply=1 link (task 92 sections 4.2, 4.3)", () => {
  it("opens the application dialog once for ?apply=1 and removes the parameter", async () => {
    nav.route.query = { apply: "1", other: "keep" };
    await page();
    expect(api.getWithdrawalConditions).toHaveBeenCalledTimes(1);
    expect(wrapper.findComponent(ElDialog).props("modelValue")).toBe(true);
    expect(nav.replace).toHaveBeenCalledWith({ query: { other: "keep" } });
  });

  it("does not open the dialog without the parameter", async () => {
    await page();
    expect(api.getWithdrawalConditions).toHaveBeenCalledTimes(1);
    expect(wrapper.findComponent(ElDialog).props("modelValue")).toBe(false);
    expect(nav.replace).not.toHaveBeenCalled();
  });

  it("puts the withdrawal action in the withdrawable card and opens account management separately", async () => {
    await page();
    const card = wrapper.get('[data-test="action-card"]');
    expect(card.find('[data-test="apply-withdrawal"]').exists()).toBe(false);
    expect(
      wrapper.get('[data-test="step-withdrawable"] [data-test="apply-withdrawal"]').text()
    ).toBe(enUS.funds.apply);
    await card.get('[data-test="manage-accounts"]').trigger("click");
    expect(wrapper.findAllComponents(ElDialog).some(dialog => dialog.props("modelValue"))).toBe(
      true
    );
    expect(nav.push).not.toHaveBeenCalled();
    // No second apply button or accounts link remains elsewhere on the page.
    expect(wrapper.findAll('[data-test="apply-withdrawal"]')).toHaveLength(1);
  });

  it("keeps the page title and the withdrawal actions when the overview fails to load", async () => {
    vi.mocked(api.getFundSummary).mockRejectedValue(new Error("down"));
    await page();
    expect(wrapper.find('[data-test="progress-card"]').exists()).toBe(true);
    expect(wrapper.get('[data-test="progress-card"]').get("h1").text()).toBe(enUS.funds.title);
    expect(wrapper.find('[data-test="apply-withdrawal"]').exists()).toBe(true);
    expect(wrapper.find('[data-test="manage-accounts"]').exists()).toBe(true);
  });

  it("requests the records from the server page by page and not the old withdrawal list", async () => {
    await page();
    expect(api.getFundRecords).toHaveBeenCalledTimes(1);
    expect(api.getFundRecords).toHaveBeenCalledWith({ page: 1, size: 20 });
    expect("getWithdrawals" in api).toBe(false);
  });

  const allStatuses = [
    ["PENDING_REVIEW", enUS.funds.status.PENDING_REVIEW],
    ["PENDING_PAYMENT", enUS.funds.status.PENDING_PAYMENT],
    ["PAID", enUS.funds.status.PAID],
    ["REJECTED", enUS.funds.status.REJECTED],
    ["WITHDRAWN", enUS.funds.status.WITHDRAWN]
  ] as const;

  async function pageWithEveryStatus() {
    vi.mocked(api.getFundRecords).mockResolvedValue({
      items: [
        ...allStatuses.map(([status], index) =>
          record({ id: String(10 + index), applicationNo: `WD${index}`, publicStatus: status })
        ),
        record({
          id: "p-1",
          type: "SETTLEMENT",
          applicationNo: null,
          orderNo: "ORDER-1",
          publicStatus: "AVAILABLE",
          receivedAt: "2026-10-26T00:00:00Z"
        })
      ],
      total: 6,
      page: 1,
      size: 20
    });
    await page({ realTable: true });
    return wrapper.get(".records-table");
  }

  it("lists withdrawal and order settlement statuses with the correct colours", async () => {
    const table = await pageWithEveryStatus();
    const rows = table.findAll("tbody tr");
    expect(rows).toHaveLength(6);
    // Element Plus also renders each column once, hidden, to measure it: only count the body.
    const statusTags = table.findAll('tbody [data-test="fund-record-status"]');
    const tags = statusTags.map(tag => tag.text());
    expect(tags).toEqual([...allStatuses.map(([, label]) => label), enUS.funds.status.AVAILABLE]);
    const kinds = statusTags.map(tag =>
      tag
        .get(".el-tag")
        .classes()
        .find(name => name.startsWith("el-tag--") && name !== "el-tag--light")
    );
    // waiting, waiting, success, danger, info, success
    expect(kinds).toEqual([
      "el-tag--warning",
      "el-tag--warning",
      "el-tag--success",
      "el-tag--danger",
      "el-tag--info",
      "el-tag--success"
    ]);
    expect(table.text()).toContain(enUS.funds.settlement);
    expect(table.text()).toContain("ORDER-1");
    expect(table.text()).toContain(enUS.funds.withdrawal);
  });

  it("offers cancel only while under review and reapply only after a rejection", async () => {
    const table = await pageWithEveryStatus();
    expect(table.findAll('[data-test="cancel-withdrawal"]')).toHaveLength(1);
    expect(table.findAll('[data-test="resubmit-withdrawal"]')).toHaveLength(1);
    const rows = table.findAll("tbody tr");
    // The review row (first) has the cancel action; the rejected row (fourth) the reapply one.
    expect(rows[0].find('[data-test="cancel-withdrawal"]').exists()).toBe(true);
    expect(rows[3].find('[data-test="resubmit-withdrawal"]').exists()).toBe(true);
    for (const index of [1, 2, 4, 5]) {
      expect(rows[index].find('[data-test="row-actions"]').exists()).toBe(false);
    }
  });

  it("withdraws a request under review after the confirmation and reloads", async () => {
    vi.spyOn(ElMessageBox, "confirm").mockResolvedValue("confirm" as never);
    vi.mocked(api.withdrawWithdrawal).mockResolvedValue(undefined);
    const table = await pageWithEveryStatus();
    vi.mocked(api.getFundRecords).mockClear();
    await table.get('[data-test="cancel-withdrawal"]').trigger("click");
    await flushPromises();
    expect(api.withdrawWithdrawal).toHaveBeenCalledWith("10");
    expect(api.getFundRecords).toHaveBeenCalledTimes(1);
  });

  it("leaves the request untouched when the confirmation is declined", async () => {
    vi.spyOn(ElMessageBox, "confirm").mockRejectedValue("cancel");
    const table = await pageWithEveryStatus();
    await table.get('[data-test="cancel-withdrawal"]').trigger("click");
    await flushPromises();
    expect(api.withdrawWithdrawal).not.toHaveBeenCalled();
  });

  it("shows the status and the actions on the phone cards too", async () => {
    await pageWithEveryStatus();
    const cards = wrapper.findAll('[data-test="fund-record-card"]');
    expect(cards).toHaveLength(6);
    expect(cards[0].text()).toContain(enUS.funds.status.PENDING_REVIEW);
    expect(cards[0].find('[data-test="cancel-withdrawal"]').exists()).toBe(true);
    expect(cards[3].find('[data-test="resubmit-withdrawal"]').exists()).toBe(true);
    expect(cards[2].find('[data-test="row-actions"]').exists()).toBe(false);
    expect(cards[2].get('[data-test="fund-card-action-placeholder"]').text()).toBe("-");
    expect(cards[0].find('[data-test="fund-card-action-placeholder"]').exists()).toBe(false);
  });
});
