import { http } from "./http";
import type { OrderStatus } from "./orders";
import { isDemoMode } from "@/utils/demo-mode";
import { centsMoney, moneyCents } from "@/utils/money";
const demoFunds: FundSummary = {
  totalIncomeCny: "2400.00",
  commissionIncomeCny: "2400.00",
  estimatedCommissionCny: "5960.00",
  totalCommissionCny: "4680.00",
  withdrawnCny: "2400.00",
  withdrawingCny: "800.00",
  frozenCny: "1480.00",
  receivedPrepayCny: "0.00",
  availableCny: "1280.00",
  prepayDeductionCny: "0.00",
  prepayOutstandingCny: "0.00",
  asOf: "2026-10-24T08:00:00Z"
};
const demoDaily = [
  ["10-18", "4200", "390", 12],
  ["10-19", "5600", "720", 18],
  ["10-20", "4800", "540", 14],
  ["10-21", "8200", "980", 26],
  ["10-22", "7400", "860", 22],
  ["10-23", "9100", "1170", 30],
  ["10-24", "9300", "1300", 28]
].map(([date, salesCny, commissionCny, orderCount]) => ({
  date: `2026-${date}`,
  salesCny: String(salesCny),
  commissionCny: String(commissionCny),
  orderCount: Number(orderCount)
}));
const demoOrderBase = Date.now();
const demoOrderTimestamp = (daysAgo: number, minutesAgo = 0) =>
  new Date(demoOrderBase - (daysAgo * 24 * 60 + minutesAgo) * 60_000).toISOString();

const demoOrders: CreatorOrder[] = [
  {
    orderNo: "ST-20261024-0091",
    orderTime: demoOrderTimestamp(1, 20),
    payTime: demoOrderTimestamp(1),
    orderStatus: "COMPLETED",
    settlementStatus: "WITHDRAWABLE",
    payAmount: "1280.00",
    afterSales: false,
    refundAmount: "0.00",
    items: [
      {
        itemName: "Aurora Travel Kit",
        skuName: "Blue · Set of 2",
        quantity: 1,
        payAmount: "1280.00",
        refundAmount: "0.00",
        rateSnapshot: "0.12",
        commissionAmount: "153.60",
        settlementStatus: "WITHDRAWABLE"
      }
    ]
  },
  {
    orderNo: "ST-20261023-0172",
    orderTime: demoOrderTimestamp(2, 20),
    payTime: demoOrderTimestamp(2),
    orderStatus: "RECEIVED",
    settlementStatus: "FROZEN",
    payAmount: "860.00",
    afterSales: false,
    refundAmount: "0.00",
    items: [
      {
        itemName: "Luma Desk Lamp",
        skuName: "Warm White",
        quantity: 1,
        payAmount: "860.00",
        refundAmount: "0.00",
        rateSnapshot: "0.15",
        commissionAmount: "129.00",
        settlementStatus: "FROZEN"
      }
    ]
  },
  {
    orderNo: "ST-20261022-0218",
    orderTime: demoOrderTimestamp(3, 20),
    payTime: demoOrderTimestamp(3),
    orderStatus: "COMPLETED",
    settlementStatus: "WITHDRAWING",
    payAmount: "540.00",
    afterSales: false,
    refundAmount: "0.00",
    items: [
      {
        itemName: "Cloud Cotton Towel",
        skuName: "Ivory · 3 pcs",
        quantity: 1,
        payAmount: "540.00",
        refundAmount: "0.00",
        rateSnapshot: "0.10",
        commissionAmount: "54.00",
        settlementStatus: "WITHDRAWING"
      }
    ]
  },
  {
    orderNo: "ST-20261021-0306",
    orderTime: demoOrderTimestamp(4, 20),
    payTime: demoOrderTimestamp(4),
    orderStatus: "CLOSED",
    settlementStatus: "NO_COMMISSION",
    payAmount: "320.00",
    afterSales: false,
    refundAmount: "320.00",
    items: [
      {
        itemName: "Minimal Phone Stand",
        skuName: "Graphite",
        quantity: 1,
        payAmount: "320.00",
        refundAmount: "320.00",
        rateSnapshot: "0.08",
        commissionAmount: "0.00",
        settlementStatus: "NO_COMMISSION"
      }
    ]
  },
  {
    orderNo: "ST-20261020-0108",
    orderTime: demoOrderTimestamp(5, 20),
    payTime: demoOrderTimestamp(5),
    orderStatus: "COMPLETED",
    settlementStatus: "WITHDRAWN",
    payAmount: "960.00",
    afterSales: false,
    refundAmount: "0.00",
    items: [
      {
        itemName: "Sora Ceramic Mug",
        skuName: "Sand · 2 pcs",
        quantity: 1,
        payAmount: "960.00",
        refundAmount: "0.00",
        rateSnapshot: "0.12",
        commissionAmount: "115.20",
        settlementStatus: "WITHDRAWN"
      }
    ]
  }
];
const demoSettlementRecord: FundRecord = {
  id: "p-7",
  type: "SETTLEMENT",
  appliedAt: "2026-10-20T08:00:00Z",
  applicationNo: null,
  orderNo: "ST-20261024-0091",
  amount: "500.00",
  currency: "CNY",
  maskedRecipient: null,
  receivedAt: null,
  publicStatus: "AVAILABLE",
  sourceId: "7"
};
let demoWithdrawalPage = {
  items: [
    {
      id: "42",
      applicationNo: "WD-20261023-0042",
      amount: "800.00",
      currency: "CNY",
      status: "PENDING_REVIEW",
      createdAt: "2026-10-23T08:00:00Z",
      account: {
        id: "1",
        accountType: "PAYPAL" as const,
        account: "a***@mail.com",
        holderName: "Demo Creator",
        currency: "USD",
        network: null
      }
    }
  ],
  total: 1,
  page: 1,
  size: 20
};

export type SettlementStatus =
  "WITHDRAWN" | "FROZEN" | "INVALID" | "NO_COMMISSION" | "WITHDRAWING" | "WITHDRAWABLE";

export interface CreatorAnalyticsOverview {
  asOf: string;
  salesCny: string;
  paidOrderCount: number;
  commissionCny: string;
  withdrawnCny: string;
  withdrawingCny: string;
  frozenCny: string;
  daily: { date: string; salesCny: string; commissionCny: string; orderCount: number }[];
}

/** Cumulative sales of the signed-in creator, before refunds; unlike the overview it has no range. */
export interface CreatorSalesTotal {
  salesCny: string;
  asOf: string;
}

/** Order summary under the same filters as the order list (task 92; §2.4 of task 115). */
export interface CreatorOrderSummary {
  /** 订单销售额: the orders' pay-amount sum, freight and refunds included. */
  orderSalesCny: string;
  /** Confirmed successful refunds. The field name is kept for API compatibility. */
  estimatedRefundCny: string;
  /** Sum of verified line bases, including freight. Null if any basis is unavailable. */
  commissionBaseCny: string | null;
  /** 预估总佣金: the rows' estimated commissions summed. */
  estimatedCommissionCny: string | null;
}

export interface FundSummary {
  totalIncomeCny: string;
  commissionIncomeCny: string;
  estimatedCommissionCny: string;
  totalCommissionCny: string;
  withdrawnCny: string;
  withdrawingCny: string;
  frozenCny: string;
  receivedPrepayCny: string;
  availableCny: string;
  prepayDeductionCny: string;
  prepayOutstandingCny: string;
  asOf: string;
}

export interface FundRecord {
  id: string;
  type: "COMMISSION" | "SETTLEMENT";
  appliedAt: string | null;
  applicationNo: string | null;
  orderNo?: string | null;
  amount: string;
  currency: string;
  maskedRecipient: string | null;
  receivedAt: string | null;
  publicStatus: string;
  sourceId: string;
}

export interface FundRecordPage {
  items: FundRecord[];
  total: number | string;
  page: number;
  size: number;
}

export interface CreatorOrderLine {
  imageUrl?: string | null;
  itemId?: string;
  itemName: string;
  skuName: string | null;
  quantity: number;
  payAmount: string;
  refundAmount: string;
  rateSnapshot?: string | null;
  commissionAmount?: string | null;
  settlementStatus?: SettlementStatus | null;
}

export interface CreatorOrder {
  orderNo: string;
  orderTime?: string | null;
  payTime: string;
  orderStatus: string;
  settlementStatus?: SettlementStatus | null;
  payAmount: string;
  refundAmount: string;
  items: CreatorOrderLine[];
  /** The order is in after-sales (task 113): unreleased commission counts 0, released is frozen. */
  afterSales: boolean;
}

export interface CreatorOrderPage {
  items: CreatorOrder[];
  total: number | string;
  page: number;
  size: number;
}

export function getCreatorAnalytics(params: { from: string; to: string }) {
  if (isDemoMode)
    return Promise.resolve({
      asOf: demoFunds.asOf,
      salesCny: "48600.00",
      paidOrderCount: 168,
      commissionCny: "5960.00",
      withdrawnCny: demoFunds.withdrawnCny,
      withdrawingCny: demoFunds.withdrawingCny,
      frozenCny: demoFunds.frozenCny,
      daily: demoDaily
    });
  return http
    .request<
      Omit<CreatorAnalyticsOverview, "paidOrderCount" | "daily"> & {
        paidOrderCount: string | number;
        daily: (Omit<CreatorAnalyticsOverview["daily"][number], "orderCount"> & {
          orderCount: string | number;
        })[];
      }
    >({
      method: "GET",
      url: "/analytics/overview",
      params
    })
    .then(overview => ({
      ...overview,
      paidOrderCount: Number(overview.paidOrderCount),
      daily: overview.daily.map(day => ({ ...day, orderCount: Number(day.orderCount) }))
    }));
}

export function getSalesTotal(): Promise<CreatorSalesTotal> {
  if (isDemoMode) return Promise.resolve({ salesCny: "158600.00", asOf: demoFunds.asOf });
  return http.request<CreatorSalesTotal>({ method: "GET", url: "/analytics/sales-total" });
}

export function getFundSummary() {
  if (isDemoMode) return Promise.resolve({ fundSummary: demoFunds });
  return http
    .request<{
      asOf: string;
      income: {
        estimated: string;
        available: string;
        occupied: string;
        cumulativePaid: string;
        frozen: string;
        deducted: string;
        pendingDeduction: string;
        prepayPaid: string;
        paid: string;
        commissionPaid: string;
      };
    }>({ method: "GET", url: "/commissions/overview" })
    .then(({ income, asOf }) => ({
      fundSummary: {
        totalIncomeCny: income.paid,
        commissionIncomeCny: income.commissionPaid,
        estimatedCommissionCny: income.estimated,
        totalCommissionCny: centsMoney(
          moneyCents(income.commissionPaid) +
            moneyCents(income.occupied) +
            moneyCents(income.frozen)
        ),
        // Owner decision 2026-10-26: commission withdrawals exclude received advances.
        withdrawnCny: income.commissionPaid,
        withdrawingCny: income.occupied,
        frozenCny: income.frozen,
        receivedPrepayCny: income.prepayPaid,
        availableCny: income.available,
        prepayDeductionCny: income.deducted,
        prepayOutstandingCny: income.pendingDeduction,
        asOf
      }
    }));
}

export function getFundRecords(params: { page: number; size: number }) {
  if (isDemoMode) {
    // Newest application first: every withdrawal in any status plus the paid advance.
    const all = [
      ...demoWithdrawalPage.items
        .filter(item => item.status !== "WITHDRAWN")
        .map((item): FundRecord => ({
          id: item.id,
          type: "COMMISSION",
          appliedAt: item.createdAt,
          applicationNo: item.applicationNo,
          amount: item.amount,
          currency: item.currency,
          maskedRecipient: item.account
            ? `${item.account.accountType} · ${item.account.account}`
            : null,
          receivedAt: null,
          publicStatus: item.status,
          sourceId: item.id
        })),
      demoSettlementRecord
    ].sort((a, b) => String(b.appliedAt).localeCompare(String(a.appliedAt)));
    const start = (params.page - 1) * params.size;
    return Promise.resolve({
      items: all.slice(start, start + params.size),
      total: all.length,
      page: params.page,
      size: params.size
    });
  }
  return http.request<FundRecordPage>({ method: "GET", url: "/fund-records", params });
}

export interface WithdrawalAccountOption {
  id: string;
  accountType: "PAYPAL" | "USDT";
  account: string;
  holderName: string | null;
  currency: string | null;
  network: string | null;
  defaultAccount?: boolean;
  maskedAccount?: string | null;
}

export interface WithdrawalRecord {
  id: string;
  applicationNo: string;
  amount: string;
  currency: string;
  status: string;
  createdAt: string;
  account: WithdrawalAccountOption | null;
}

/** Map the current withdrawal contract to the portal presentation model. */
interface WithdrawalResponse extends Omit<WithdrawalRecord, "amount" | "account"> {
  amount: string;
  account: {
    id: string | null;
    type: "PAYPAL" | "USDT";
    account: string;
    holder: string | null;
    currency: string | null;
    network: string | null;
  } | null;
}

function withdrawalRecord(item: WithdrawalResponse): WithdrawalRecord {
  return {
    id: item.id,
    applicationNo: item.applicationNo,
    amount: item.amount,
    currency: item.currency,
    status: item.status,
    createdAt: item.createdAt,
    account: item.account
      ? {
          id: item.account.id ?? "",
          accountType: item.account.type,
          account: item.account.account,
          holderName: item.account.holder,
          currency: item.account.currency,
          network: item.account.network
        }
      : null
  };
}

export interface WithdrawalConditions {
  currency: string;
  minimum: string;
  version: number;
  available: string;
  occupied: string;
  frozen: string;
  estimated: string;
  withdrawalFrozen: boolean;
  canApply: boolean;
  unverifiedCount: number;
}

export function getWithdrawalConditions(): Promise<WithdrawalConditions> {
  if (isDemoMode)
    return Promise.resolve({
      currency: "CNY",
      minimum: "200.00",
      version: 1,
      available: demoFunds.availableCny,
      occupied: demoFunds.withdrawingCny,
      frozen: demoFunds.frozenCny,
      estimated: demoFunds.estimatedCommissionCny,
      withdrawalFrozen: false,
      canApply: true,
      unverifiedCount: 0
    });
  return http
    .request<Omit<WithdrawalConditions, "unverifiedCount"> & { unverifiedCount: string | number }>({
      method: "GET",
      url: "/withdrawals/conditions"
    })
    .then(conditions => ({ ...conditions, unverifiedCount: Number(conditions.unverifiedCount) }));
}

export function getWithdrawalAccounts() {
  if (isDemoMode)
    return Promise.resolve([
      {
        id: "1",
        accountType: "PAYPAL" as const,
        account: "a***@mail.com",
        holderName: "Demo Creator",
        currency: "USD",
        network: null,
        defaultAccount: true,
        maskedAccount: "a***@mail.com"
      }
    ]);
  return http
    .request<
      {
        id: string;
        type: "PAYPAL" | "USDT";
        account: string;
        holder: string | null;
        currency: string | null;
        network: string | null;
        defaultAccount?: boolean;
        maskedAccount?: string | null;
      }[]
    >({
      method: "GET",
      url: "/withdrawals/recipient-options"
    })
    .then(rows =>
      rows.map(row => ({
        id: row.id,
        accountType: row.type,
        account: row.account,
        holderName: row.holder,
        currency: row.currency,
        network: row.network,
        defaultAccount: row.defaultAccount,
        maskedAccount: row.maskedAccount
      }))
    );
}

export function getWithdrawals(params: { page: number; size: number }) {
  if (isDemoMode)
    return Promise.resolve({ ...demoWithdrawalPage, page: params.page, size: params.size });
  return http
    .request<{
      items: WithdrawalResponse[];
      total: number | string;
      page: number;
      size: number;
    }>({ method: "GET", url: "/withdrawals", params })
    .then(page => ({
      ...page,
      items: page.items.map(withdrawalRecord)
    }));
}

export function submitWithdrawal(data: {
  amount: string;
  payoutAccountId?: string;
  account?: {
    type: "PAYPAL" | "USDT";
    account: string;
    currency?: string;
    network?: string;
    holder?: string;
    qrFileId?: string;
  };
  note: string;
  previousId?: string;
  idempotencyKey: string;
}) {
  if (isDemoMode) {
    const record = {
      id: `demo-${Date.now()}`,
      applicationNo: "WD-DEMO-0001",
      amount: data.amount,
      currency: "CNY",
      status: "PENDING_REVIEW",
      createdAt: new Date().toISOString(),
      account: {
        id: data.payoutAccountId ?? "manual",
        accountType: "PAYPAL" as const,
        account: "a***@mail.com",
        holderName: "Demo Creator",
        currency: "USD",
        network: null
      }
    };
    demoWithdrawalPage = {
      ...demoWithdrawalPage,
      items: [record, ...demoWithdrawalPage.items],
      total: Number(demoWithdrawalPage.total) + 1
    };
    return Promise.resolve(record);
  }
  return http
    .request<WithdrawalResponse>({ method: "POST", url: "/withdrawals", data })
    .then(withdrawalRecord);
}

export function withdrawWithdrawal(id: string) {
  if (isDemoMode) {
    demoWithdrawalPage = {
      ...demoWithdrawalPage,
      items: demoWithdrawalPage.items.map(item =>
        item.id === id ? { ...item, status: "WITHDRAWN" } : item
      )
    };
    return Promise.resolve();
  }
  return http.request({ method: "PUT", url: `/withdrawals/${id}/withdraw`, data: {} });
}

export interface CreatorOrderQuery {
  payFrom?: string;
  payTo?: string;
  orderFrom?: string;
  orderTo?: string;
  orderStatus?: OrderStatus;
  orderNo?: string;
  productName?: string;
  settlementStatus?: SettlementStatus;
  page: number;
  size: number;
}

export function getCreatorOrders(params: CreatorOrderQuery) {
  if (isDemoMode) {
    const items = demoOrders.filter(
      order =>
        (!params.orderNo || order.orderNo.toLowerCase().includes(params.orderNo.toLowerCase())) &&
        (!params.productName ||
          order.items.some(item =>
            item.itemName.toLowerCase().includes(params.productName!.toLowerCase())
          )) &&
        (!params.orderStatus || order.orderStatus === params.orderStatus) &&
        (!params.orderFrom || (order.orderTime != null && order.orderTime >= params.orderFrom)) &&
        (!params.orderTo || (order.orderTime != null && order.orderTime < params.orderTo)) &&
        (!params.settlementStatus || order.settlementStatus === params.settlementStatus)
    );
    const start = (params.page - 1) * params.size;
    return Promise.resolve({
      items: items.slice(start, start + params.size),
      total: items.length,
      page: params.page,
      size: params.size
    });
  }
  return http.request<CreatorOrderPage>({ method: "GET", url: "/orders", params });
}

export type CreatorOrderFilter = Omit<CreatorOrderQuery, "page" | "size">;

/** Same filters as {@link getCreatorOrders} without paging; the amounts follow the list rows. */
export function getCreatorOrderSummary(params: CreatorOrderFilter): Promise<CreatorOrderSummary> {
  if (isDemoMode) {
    const zero = (): bigint => 0n;
    let orderSales = zero();
    let estimatedRefund = zero();
    let estimatedCommission = zero();
    for (const order of demoOrders.filter(
      order =>
        (!params.orderNo || order.orderNo.toLowerCase().includes(params.orderNo.toLowerCase())) &&
        (!params.productName ||
          order.items.some(item =>
            item.itemName.toLowerCase().includes(params.productName!.toLowerCase())
          )) &&
        (!params.orderStatus || order.orderStatus === params.orderStatus) &&
        (!params.orderFrom || (order.orderTime != null && order.orderTime >= params.orderFrom)) &&
        (!params.orderTo || (order.orderTime != null && order.orderTime < params.orderTo)) &&
        (!params.settlementStatus || order.settlementStatus === params.settlementStatus)
    )) {
      const pay = moneyCents(order.payAmount);
      orderSales += pay;
      estimatedRefund += moneyCents(order.refundAmount);
      for (const item of order.items) {
        estimatedCommission += moneyCents(item.commissionAmount ?? "0");
      }
    }
    return Promise.resolve({
      orderSalesCny: centsMoney(orderSales),
      estimatedRefundCny: centsMoney(estimatedRefund),
      commissionBaseCny: centsMoney(orderSales - estimatedRefund),
      estimatedCommissionCny: centsMoney(estimatedCommission)
    });
  }
  return http.request<CreatorOrderSummary>({ method: "GET", url: "/orders/summary", params });
}
