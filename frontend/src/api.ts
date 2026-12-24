export interface Auction {
  auctionId: number;
  campusId: number;
  sellerId: number;
  title: string;
  description: string;
  startingPriceCents: number;
  currentPriceCents: number;
  minIncrementCents: number;
  leaderUserId: number | null;
  startAt: string;
  endAt: string;
  status: string;
  version: number;
}

export type AuctionCard = Pick<Auction, 'auctionId' | 'campusId' | 'title' |
  'currentPriceCents' | 'minIncrementCents' | 'leaderUserId' | 'endAt' | 'status'> & { summary: string };

export interface AuctionPage {
  items: AuctionCard[];
  nextCursor: string | null;
}

export interface Bid {
  userId: number;
  amountCents: number;
  version: number;
  createdAt: string;
}

export interface BidResult {
  requestId: string;
  state: string;
  amountCents: number;
  version: number;
}

export interface Trade {
  tradeId: number;
  auctionId: number;
  buyerId: number;
  sellerId: number;
  amountCents: number;
  status: string;
  paymentDeadline: string;
  buyerConfirmed: boolean;
  sellerConfirmed: boolean;
  version: number;
}

export interface Wallet {
  userId: number;
  availableCents: number;
  frozenCents: number;
  version: number;
}

export class ApiError extends Error {
  constructor(message: string, readonly status: number) {
    super(message);
    this.name = 'ApiError';
  }
}

const storedUserId = Number(localStorage.getItem('auction_user_id') || '1001');
let currentUserId = Number.isSafeInteger(storedUserId) && storedUserId > 0 ? storedUserId : 1001;

export function getUserId() {
  return currentUserId;
}

export function setUserId(userId: number) {
  currentUserId = userId;
  localStorage.setItem('auction_user_id', String(userId));
}

async function request<T>(path: string, method = 'GET', body?: unknown, extraHeaders: Record<string, string> = {}): Promise<T> {
  const headers: Record<string, string> = { 'X-User-Id': String(currentUserId), ...extraHeaders };
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  const response = await fetch(path, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const text = await response.text();
  let data: unknown;
  try {
    data = text ? JSON.parse(text) : undefined;
  } catch {
    data = text;
  }
  if (!response.ok) {
    const errorBody = data as { message?: string; error?: string } | undefined;
    throw new ApiError(errorBody?.message || errorBody?.error || '请求失败，请稍后重试', response.status);
  }
  return data as T;
}

export const api = {
  auctionPage: ({ status, query, cursor, mine }: {
    status?: string; query?: string; cursor?: string | null; mine?: boolean;
  } = {}) => {
    const params = new URLSearchParams();
    if (status && status !== 'ALL') params.set('status', status);
    if (query) params.set('query', query);
    if (cursor) params.set('cursor', cursor);
    if (mine) params.set('mine', 'true');
    return request<AuctionPage>(`/api/auctions/page?${params}`);
  },
  auction: (id: number) => request<Auction>(`/api/auctions/${id}`),
  bids: (id: number) => request<Bid[]>(`/api/auctions/${id}/bids`),
  publish: (body: {
    campusId: number;
    title: string;
    description: string;
    startingPriceCents: number;
    minIncrementCents: number;
    startAt: string;
    endAt: string;
  }) => request<Auction>('/api/auctions', 'POST', body),
  bid: (id: number, requestId: string, body: { amountCents: number; expectedVersion: number }) =>
    request<BidResult>(`/api/auctions/${id}/bids`, 'POST', body, { 'X-Request-Id': requestId }),
  trades: (cursor: number | null = null) =>
    request<{ items: Trade[]; nextCursor: number | null }>(
      cursor === null ? '/api/me/trades/page' : `/api/me/trades/page?cursor=${cursor}`,
    ),
  wallet: () => request<Wallet>('/api/me/wallet'),
  pay: (tradeId: number) => request<Trade>(`/api/trades/${tradeId}/pay`, 'POST'),
  confirmHandoff: (tradeId: number) => request<Trade>(`/api/trades/${tradeId}/handoff/confirm`, 'POST'),
};

export function yuan(cents: number) {
  return `¥${(cents / 100).toFixed(2)}`;
}

export function formatDate(value: string) {
  return new Intl.DateTimeFormat('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' }).format(new Date(value));
}

export function auctionStatus(status: string) {
  const labels: Record<string, string> = {
    SCHEDULED: '即将开始', LIVE: '正在竞拍', ENDED_UNSOLD: '流拍结束',
    ENDED_AWAITING_PAYMENT: '待买家付款', PAID_AWAITING_HANDOFF: '待线下交接',
    PAYMENT_EXPIRED: '支付超时', COMPLETED: '交易完成',
  };
  return labels[status] || status;
}

export function tradeStatus(status: string) {
  const labels: Record<string, string> = {
    AWAITING_PAYMENT: '待支付', PAID_AWAITING_HANDOFF: '待双方交接确认',
    PAYMENT_EXPIRED: '支付超时关闭', COMPLETED: '交易完成',
  };
  return labels[status] || status;
}
