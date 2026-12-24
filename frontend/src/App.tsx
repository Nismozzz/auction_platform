import { FormEvent, useCallback, useEffect, useRef, useState } from 'react';
import { ApiError, api, auctionStatus, formatDate, getUserId, setUserId, tradeStatus, yuan } from './api';
import type { Auction, AuctionCard as AuctionCardData, Bid, Trade, Wallet } from './api';

type Page = { name: 'square' | 'publish' | 'mine' | 'wallet' | 'detail'; auctionId?: number };

const PEOPLE = [
  { id: 1001, name: '小林', role: '发布者' },
  { id: 1002, name: '阿宁', role: '校园同学' },
  { id: 2001, name: '小周', role: '竞拍者' },
  { id: 2002, name: '小陈', role: '竞拍者' },
];

function usePage() {
  const read = (): Page => {
    const path = window.location.hash.replace(/^#/, '') || '/square';
    const detail = path.match(/^\/auction\/(\d+)$/);
    if (detail) return { name: 'detail', auctionId: Number(detail[1]) };
    if (path === '/publish' || path === '/mine' || path === '/wallet') return { name: path.slice(1) as Page['name'] };
    return { name: 'square' };
  };
  const [page, setPage] = useState<Page>(read);
  useEffect(() => {
    const update = () => setPage(read());
    window.addEventListener('hashchange', update);
    return () => window.removeEventListener('hashchange', update);
  }, []);
  return page;
}

function Icon({ name, size = 18 }: { name: string; size?: number }) {
  const paths: Record<string, string> = {
    grid: 'M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h6v6h-6z',
    plus: 'M12 5v14M5 12h14',
    wallet: 'M4 6.5A2.5 2.5 0 0 1 6.5 4H20v16H6.5A2.5 2.5 0 0 1 4 17.5zM4 8h16M15.5 13h.01',
    receipt: 'M6 3h12v18l-3-2-3 2-3-2-3 2zM9 8h6M9 12h6',
    arrow: 'M5 12h14M13 6l6 6-6 6',
    clock: 'M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18zM12 7v5l3 2',
    search: 'm20 20-4.3-4.3M17 10a7 7 0 1 1-14 0 7 7 0 0 1 14 0z',
    chevron: 'm7 10 5 5 5-5',
    sparkle: 'm12 3 1.8 5.2L19 10l-5.2 1.8L12 17l-1.8-5.2L5 10l5.2-1.8zM19 16l.7 2.3L22 19l-2.3.7L19 22l-.7-2.3L16 19l2.3-.7z',
  };
  return <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d={paths[name] || paths.grid} /></svg>;
}

function App() {
  const page = usePage();
  const [userId, setCurrentUserId] = useState(getUserId());
  const [toast, setToast] = useState('');
  const [mobileMenu, setMobileMenu] = useState(false);
  const person = PEOPLE.find((item) => item.id === userId) || PEOPLE[0];

  const notify = useCallback((message: string) => setToast(message), []);
  useEffect(() => {
    if (!toast) return;
    const timer = window.setTimeout(() => setToast(''), 3200);
    return () => window.clearTimeout(timer);
  }, [toast]);
  useEffect(() => setMobileMenu(false), [page]);

  const title = page.name === 'publish' ? '发布竞拍' : page.name === 'mine' ? '我的竞拍与交易' : page.name === 'wallet' ? '模拟钱包' : page.name === 'detail' ? '竞拍详情' : '竞拍广场';
  const switchIdentity = (next: number) => {
    setUserId(next);
    setCurrentUserId(next);
    notify(`已切换为 ${PEOPLE.find((item) => item.id === next)?.name || next}`);
  };

  return <div className="app-shell">
    {mobileMenu && <button className="nav-scrim" aria-label="关闭导航" onClick={() => setMobileMenu(false)} />}
    <aside className={`sidebar ${mobileMenu ? 'sidebar-open' : ''}`}>
      <a href="#/square" className="brand"><span className="brand-mark"><Icon name="receipt" size={21} /></span><span>竞拍集<small>CAMPUS SECOND LIFE</small></span></a>
      <div className="campus-card"><span className="campus-emblem">校</span><span><strong>校园交易站</strong><small>当前校区 · 01</small></span><i /></div>
      <a href="#/publish" className={`publish-link ${page.name === 'publish' ? 'selected' : ''}`}><Icon name="plus" />发布一件闲置<Icon name="arrow" size={16} /></a>
      <div className="nav-caption">我的工作台</div>
      <nav className="side-nav" aria-label="主导航">
        <NavLink href="#/square" active={page.name === 'square' || page.name === 'detail'} icon="grid">竞拍广场</NavLink>
        <NavLink href="#/mine" active={page.name === 'mine'} icon="receipt">我的竞拍与交易</NavLink>
        <NavLink href="#/wallet" active={page.name === 'wallet'} icon="wallet">模拟钱包</NavLink>
      </nav>
      <div className="sidebar-note"><Icon name="sparkle" size={22} /><strong>闲置有好去处。</strong><p>让校园里的好物，<br />遇见刚好需要的人。</p></div>
      <div className="sidebar-bottom">
        <a className="balance-shortcut" href="#/wallet"><span>模拟可用余额</span><strong>打开钱包 <Icon name="arrow" size={13} /></strong></a>
        <div className="profile-line"><span className="avatar">{person.name.slice(0, 1)}</span><span className="profile-copy"><strong>{person.name}</strong><small>{person.role} · 演示身份</small></span><label className="sr-only" htmlFor="identity-switch">切换演示身份</label><select id="identity-switch" value={userId} onChange={(event) => switchIdentity(Number(event.target.value))}>{PEOPLE.map((item) => <option key={item.id} value={item.id}>{item.id}</option>)}</select></div>
      </div>
    </aside>
    <div className="workspace">
      <header className="topbar">
        <button className="mobile-menu-button" aria-label="打开导航" aria-expanded={mobileMenu} onClick={() => setMobileMenu((open) => !open)}>☰</button>
        <div className="breadcrumb">工作台 <span>/</span> <strong>{title}</strong></div>
        <div className="topbar-right"><span className="demo-pill"><i />演示环境</span><span className="top-campus">校园交易站</span><span className="top-avatar">{person.name.slice(0, 1)}</span></div>
      </header>
      <main className="main-content" id="main-content">
        {page.name === 'square' && <SquarePage userId={userId} />}
        {page.name === 'detail' && page.auctionId !== undefined && <DetailPage key={page.auctionId} auctionId={page.auctionId} userId={userId} notify={notify} />}
        {page.name === 'publish' && <PublishPage userId={userId} notify={notify} />}
        {page.name === 'mine' && <MinePage key={userId} userId={userId} notify={notify} />}
        {page.name === 'wallet' && <WalletPage userId={userId} />}
        <footer className="footer"><span>竞拍集 · 校园闲置物品限时竞拍</span><span>模拟交易环境</span></footer>
      </main>
    </div>
    {toast && <div className="toast" role="status">{toast}</div>}
  </div>;
}

function NavLink({ href, active, icon, children }: { href: string; active: boolean; icon: string; children: string }) {
  return <a href={href} className={`nav-link ${active ? 'active' : ''}`} aria-current={active ? 'page' : undefined}><Icon name={icon} size={18} />{children}</a>;
}

function PageHeading({ eyebrow, title, subtitle, action }: { eyebrow: string; title: string; subtitle: string; action?: React.ReactNode }) {
  return <div className="page-heading"><div><span className="eyebrow">{eyebrow}</span><h1>{title}<span className="heading-dot">.</span></h1><p>{subtitle}</p></div>{action}</div>;
}

function useAuctionPages(status: string, query: string, mine: boolean, userId: number) {
  const [auctions, setAuctions] = useState<AuctionCardData[]>([]);
  const [cursor, setCursor] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const sequence = useRef(0);
  const load = useCallback(async (after: string | null = null) => {
    const requestId = ++sequence.current;
    setLoading(true);
    setError('');
    if (!after) {
      setAuctions([]);
      setCursor(null);
    }
    try {
      const page = await api.auctionPage({ status, query, cursor: after, mine });
      if (sequence.current !== requestId) return;
      setAuctions((previous) => after ? [...previous, ...page.items] : page.items);
      setCursor(page.nextCursor);
    } catch (reason) {
      if (sequence.current === requestId) setError((reason as Error).message);
    } finally {
      if (sequence.current === requestId) setLoading(false);
    }
  }, [status, query, mine, userId]);
  useEffect(() => {
    setLoading(true);
    setCursor(null);
    const timer = window.setTimeout(() => void load(), query ? 250 : 0);
    return () => { window.clearTimeout(timer); ++sequence.current; };
  }, [load, query]);
  return { auctions, cursor, loading, error, load };
}

function SquarePage({ userId }: { userId: number }) {
  const [status, setStatus] = useState('ALL');
  const [query, setQuery] = useState('');
  const { auctions, cursor, loading, error, load } = useAuctionPages(status, query.trim(), false, userId);

  return <div className="page square-page">
    <PageHeading eyebrow="CAMPUS FINDS, FAIR BIDS" title="竞拍广场" subtitle="发现一件好物，出一个刚好的价格。" action={<button className="button button-light" onClick={() => void load()} disabled={loading}>↻ <span>刷新</span></button>} />
    <section className="market-hero"><div className="hero-copy"><span className="hero-label"><Icon name="sparkle" size={14} />校园好物，正在寻找下一位主人</span><h2>好东西，<br /><em>值得遇见。</em></h2><p>从数码到生活好物，参与一场简单透明的限时竞拍。</p><a className="button button-primary" href="#/publish">发布闲置 <Icon name="arrow" size={16} /></a></div><div className="hero-art" aria-hidden="true"><div className="art-sun" /><div className="art-orbit orbit-one" /><div className="art-orbit orbit-two" /><div className="art-card"><span>JUST FOUND</span><div className="art-object">◉</div><strong>校园好物</strong><small>SECOND LIFE, FIRST CHOICE</small></div><div className="art-spark spark-a">✳</div><div className="art-spark spark-b">✳</div></div><span className="hero-stamp">GOOD FINDS<br />LIVE HERE</span></section>
    <section className="market-section">
      <div className="section-heading"><div><span className="eyebrow">THE MARKETPLACE</span><h2>看看大家在拍什么</h2><p>每一件闲置，都值得一个新开始。</p></div><a className="text-link" href="#/publish">发布一件闲置 <Icon name="arrow" size={15} /></a></div>
      <div className="market-controls"><label className="search-box"><Icon name="search" size={17} /><input value={query} onChange={(event) => setQuery(event.target.value)} maxLength={160} placeholder="搜索物品或描述" aria-label="搜索竞拍" /></label><div className="filter-tabs" role="tablist" aria-label="竞拍状态">{[['ALL', '全部'], ['OPEN', '进行中'], ['ENDED', '已结束']].map(([value, label]) => <button key={value} role="tab" aria-selected={status === value} className={status === value ? 'selected' : ''} onClick={() => setStatus(value)}>{label}</button>)}</div></div>
      {error && <ErrorBanner message={error} onRetry={() => void load(cursor)} />}
      {loading && !auctions.length ? <div className="card-grid">{[1, 2, 3].map((item) => <div key={item} className="auction-skeleton" />)}</div> : auctions.length ? <div className="card-grid">{auctions.map((auction, index) => <AuctionCard key={auction.auctionId} auction={auction} index={index} />)}</div> : <EmptyState title={query ? '没有找到相关竞拍' : '这里还没有竞拍'} detail={query ? '试试换个关键词。' : '发布一件闲置，开启第一场竞拍。'} action={<a href="#/publish" className="button button-primary">发布闲置</a>} />}
      {cursor && <button className="button button-light" disabled={loading} onClick={() => void load(cursor)}>{loading ? '加载中…' : '加载更多'}</button>}
    </section>
  </div>;
}

function AuctionCard({ auction, index = 0 }: { auction: AuctionCardData; index?: number }) {
  return <article className="auction-card" style={{ animationDelay: `${index * 55}ms` }}>
    <a className={`item-art item-art-${index % 4}`} href={`#/auction/${auction.auctionId}`} aria-label={`查看${auction.title}详情`}><span className="item-art-label">CAMPUS<br />REUSE</span><span className="item-symbol">{['◉', '▱', '⌁', '◒'][index % 4]}</span><span className="item-number">NO. {String(auction.auctionId).padStart(3, '0')}</span><span className="item-arrow"><Icon name="arrow" size={16} /></span></a>
    <div className="auction-card-body"><div className="card-meta"><StatusPill status={auction.status} /><span>校区 0{auction.campusId}</span></div><a className="card-title" href={`#/auction/${auction.auctionId}`}>{auction.title}</a><p className="card-description">{auction.summary}</p><div className="price-row"><span>当前价<strong>{yuan(auction.currentPriceCents)}</strong></span><span>最低加价<strong>{yuan(auction.minIncrementCents)}</strong></span></div><div className="card-footer"><span><Icon name="clock" size={15} />{['SCHEDULED', 'LIVE'].includes(auction.status) ? `截止 ${formatDate(auction.endAt)}` : '竞拍已结束'}</span><a href={`#/auction/${auction.auctionId}`} className="card-link">查看详情 <Icon name="arrow" size={14} /></a></div></div>
  </article>;
}

function StatusPill({ status, trade = false }: { status: string; trade?: boolean }) {
  const live = !trade && ['LIVE', 'SCHEDULED'].includes(status);
  return <span className={`status-pill ${live ? 'status-live' : 'status-closed'}`}><i />{trade ? tradeStatus(status) : auctionStatus(status)}</span>;
}

function DetailPage({ auctionId, userId, notify }: { auctionId: number; userId: number; notify: (message: string) => void }) {
  const [auction, setAuction] = useState<Auction | null>(null);
  const [bids, setBids] = useState<Bid[]>([]);
  const [amount, setAmount] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const load = useCallback(async () => {
    try {
      const [detail, history] = await Promise.all([api.auction(auctionId), api.bids(auctionId)]);
      setAuction(detail);
      setBids(history);
      setAmount(((detail.currentPriceCents + detail.minIncrementCents) / 100).toFixed(2));
    } catch (reason) { setError((reason as Error).message); }
  }, [auctionId]);
  useEffect(() => { void load(); }, [load]);
  const submitBid = async (event: FormEvent) => {
    event.preventDefault();
    if (!auction || busy) return;
    const cents = Math.round(Number(amount) * 100);
    if (!Number.isSafeInteger(cents) || cents <= 0) { setError('请输入有效的出价金额。'); return; }
    setBusy(true); setError('');
    const storageKey = `auction-bid-request:${userId}:${auction.auctionId}`;
    const saved = localStorage.getItem(storageKey);
    let pending: { requestId: string; amountCents: number; expectedVersion: number } | null = null;
    try { pending = saved ? JSON.parse(saved) as { requestId: string; amountCents: number; expectedVersion: number } : null; }
    catch { localStorage.removeItem(storageKey); }
    const operation = pending || { requestId: crypto.randomUUID(), amountCents: cents, expectedVersion: auction.version };
    if (!pending) localStorage.setItem(storageKey, JSON.stringify(operation));
    try {
      await api.bid(auction.auctionId, operation.requestId, { amountCents: operation.amountCents, expectedVersion: operation.expectedVersion });
      localStorage.removeItem(storageKey);
      notify('出价已提交');
      await load();
    } catch (reason) {
      if (reason instanceof ApiError && reason.status < 500) localStorage.removeItem(storageKey);
      setError(reason instanceof ApiError && reason.status >= 500 ? '请求结果尚未确认。再次提交将复用同一请求编号。' : (reason as Error).message);
    }
    finally { setBusy(false); }
  };
  if (!auction) return <div className="page"><PageHeading eyebrow="AUCTION DETAIL" title="竞拍详情" subtitle="正在读取竞拍信息。" /><ErrorBanner message={error || '加载中…'} onRetry={() => void load()} /></div>;

  return <div className="page detail-page"><PageHeading eyebrow={`AUCTION NO. ${auction.auctionId}`} title="竞拍详情" subtitle="出价由服务端数据库校验，页面价格仅用于展示。" action={<a className="button button-light" href="#/square">← 返回广场</a>} />
    <div className="detail-layout"><section className="detail-main panel"><div className={`detail-art item-art-${auction.auctionId % 4}`}><span className="item-art-label">CAMPUS<br />REUSE</span><span className="detail-symbol">◉</span><span className="item-number">A GOOD FIND, AGAIN</span></div><div className="detail-copy"><div className="detail-topline"><StatusPill status={auction.status} /><span>校区 0{auction.campusId}</span><span>发布者 #{auction.sellerId}</span></div><h2>{auction.title}</h2><p>{auction.description}</p><div className="detail-price"><span>当前领先价</span><strong>{yuan(auction.currentPriceCents)}</strong><small>起拍 {yuan(auction.startingPriceCents)} · 每次至少加价 {yuan(auction.minIncrementCents)}</small></div><div className="detail-dates"><span><small>开始时间</small><strong>{formatDate(auction.startAt)}</strong></span><span><small>截止时间</small><strong>{formatDate(auction.endAt)}</strong></span><span><small>竞拍版本</small><strong>v{auction.version}</strong></span></div>
      <form className="bid-form" onSubmit={submitBid}><label htmlFor="bid-amount">输入你的出价<span>金额单位：元</span></label><div className="bid-input-row"><div className="money-input"><span>¥</span><input id="bid-amount" inputMode="decimal" value={amount} onChange={(event) => setAmount(event.target.value)} /></div><button className="button button-primary" type="submit" disabled={busy}>{busy ? '提交中…' : '确认出价'} <Icon name="arrow" size={16} /></button></div><p>提交时会再次校验竞拍状态、时间、当前价格和版本。</p>{error && <ErrorBanner message={error} />}</form>
    </div></section>
    <aside className="detail-aside"><section className="panel leader-panel"><span className="eyebrow">CURRENT LEADER</span><h3>领先信息</h3><div className="leader-user"><span className="avatar avatar-large">{auction.leaderUserId === userId ? '我' : auction.leaderUserId ? '竞' : '—'}</span><span><strong>{auction.leaderUserId === userId ? '你暂时领先' : auction.leaderUserId ? `同学 #${auction.leaderUserId}` : '等待第一位出价者'}</strong><small>当前状态以竞拍详情为准</small></span></div></section><section className="panel bids-panel"><div className="panel-heading"><div><span className="eyebrow">BID HISTORY</span><h3>出价记录</h3></div><span className="record-count">{bids.length} 条</span></div>{bids.length ? <ol className="bid-list">{bids.map((bid) => <li key={`${bid.version}-${bid.userId}`}><span className="bid-rank">{String(bid.version).padStart(2, '0')}</span><span className="bid-user">同学 #{bid.userId}<small>{formatDate(bid.createdAt)}</small></span><strong>{yuan(bid.amountCents)}</strong></li>)}</ol> : <div className="inline-empty">还没有出价记录。</div>}</section></aside></div>
  </div>;
}

function PublishPage({ userId, notify }: { userId: number; notify: (message: string) => void }) {
  const toLocalValue = (date: Date) => new Date(date.getTime() - date.getTimezoneOffset() * 60000).toISOString().slice(0, 16);
  const [title, setTitle] = useState('');
  const [description, setDescription] = useState('');
  const [starting, setStarting] = useState('10');
  const [increment, setIncrement] = useState('1');
  const [startAt, setStartAt] = useState(() => toLocalValue(new Date(Date.now() + 60_000)));
  const [endAt, setEndAt] = useState(() => toLocalValue(new Date(Date.now() + 3_600_000)));
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [published, setPublished] = useState<Auction | null>(null);

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    const startCents = Math.round(Number(starting) * 100);
    const incrementCents = Math.round(Number(increment) * 100);
    if (!title.trim() || !description.trim()) { setError('请补充物品名称和描述。'); return; }
    if (!Number.isSafeInteger(startCents) || !Number.isSafeInteger(incrementCents) || startCents < 1 || incrementCents < 1) { setError('起拍价和最低加价都需要大于 0。'); return; }
    if (new Date(endAt) <= new Date(startAt)) { setError('结束时间需要晚于开始时间。'); return; }
    setBusy(true); setError('');
    try {
      const created = await api.publish({ campusId: 1, title: title.trim(), description: description.trim(), startingPriceCents: startCents, minIncrementCents: incrementCents, startAt: new Date(startAt).toISOString(), endAt: new Date(endAt).toISOString() });
      setPublished(created);
      notify('竞拍已发布');
    } catch (reason) { setError((reason as Error).message); }
    finally { setBusy(false); }
  };

  if (published) return <div className="page"><PageHeading eyebrow="READY TO GO" title="竞拍已发布" subtitle="物品已经进入校园竞拍广场。" /><section className="panel publish-success"><span className="success-mark">✓</span><span className="eyebrow">AUCTION NO. {published.auctionId}</span><h2>{published.title}</h2><p>{published.description}</p><div className="success-price"><span>起拍价</span><strong>{yuan(published.startingPriceCents)}</strong><span>最低加价 {yuan(published.minIncrementCents)}</span></div><div className="success-actions"><a className="button button-primary" href={`#/auction/${published.auctionId}`}>查看竞拍 <Icon name="arrow" size={16} /></a><a className="button button-light" href="#/square">返回广场</a></div></section></div>;

  return <div className="page"><PageHeading eyebrow="CREATE AN AUCTION" title="发布一件闲置" subtitle="写清楚物品情况，设置起拍价与竞拍时间。" action={<a className="button button-light" href="#/square">← 返回广场</a>} />
    <div className="publish-layout"><form className="panel publish-form" onSubmit={submit}><FormSection number="01" title="介绍这件物品" note="清晰的描述能让竞拍者更了解物品。"><label className="field-label" htmlFor="item-title">物品名称 <span>必填</span></label><input id="item-title" value={title} onChange={(event) => setTitle(event.target.value)} maxLength={160} placeholder="例如：九成新机械键盘" /><label className="field-label field-spaced" htmlFor="item-description">物品描述 <span>成色、配件与交接说明</span></label><textarea id="item-description" value={description} onChange={(event) => setDescription(event.target.value)} rows={5} maxLength={2000} placeholder="介绍物品的使用情况、瑕疵和可交接时间地点。" /><div className="field-foot">{description.length} / 2000 字</div></FormSection>
      <FormSection number="02" title="设置竞拍规则" note="价格以人民币元填写，提交时换算为整数分。"><div className="form-two-col"><div><label className="field-label" htmlFor="starting-price">起拍价 <span>人民币</span></label><div className="money-input"><span>¥</span><input id="starting-price" inputMode="decimal" value={starting} onChange={(event) => setStarting(event.target.value)} /></div></div><div><label className="field-label" htmlFor="min-increment">最低加价幅度 <span>每次至少增加</span></label><div className="money-input"><span>¥</span><input id="min-increment" inputMode="decimal" value={increment} onChange={(event) => setIncrement(event.target.value)} /></div></div></div><div className="form-two-col date-fields"><div><label className="field-label" htmlFor="start-at">开始时间</label><input id="start-at" type="datetime-local" value={startAt} onChange={(event) => setStartAt(event.target.value)} /></div><div><label className="field-label" htmlFor="end-at">结束时间</label><input id="end-at" type="datetime-local" value={endAt} onChange={(event) => setEndAt(event.target.value)} /></div></div></FormSection>
      <div className="publish-disclosure"><span>i</span><p>当前使用演示身份 <strong>#{userId}</strong> 发布。成交后通过模拟余额完成支付，双方线下交接确认。</p></div>{error && <ErrorBanner message={error} />}<div className="form-submit"><span>发布后，竞拍状态由服务端时间与数据库状态决定。</span><button className="button button-primary" disabled={busy}>{busy ? '发布中…' : '发布竞拍'} <Icon name="arrow" size={16} /></button></div>
    </form><aside className="publish-preview panel"><span className="eyebrow">LIVE PREVIEW</span><h3>物品预览</h3><div className="preview-art"><span>ITEM<br />01</span><strong>{title.trim() ? title.slice(0, 1) : '好'}</strong><small>CAMPUS FIND</small></div><h4>{title.trim() || '你的物品名称'}</h4><p>{description.trim() || '物品描述将在这里展示。'}</p><div className="preview-price"><span>起拍价</span><strong>¥{Number(starting || 0).toFixed(2)}</strong></div><div className="preview-meta"><span>最低加价 <strong>¥{Number(increment || 0).toFixed(2)}</strong></span><span>发布者 <strong>#{userId}</strong></span></div></aside></div>
  </div>;
}

function FormSection({ number, title, note, children }: { number: string; title: string; note: string; children: React.ReactNode }) {
  return <section className="form-section"><div className="form-section-heading"><span>{number}</span><div><h2>{title}</h2><p>{note}</p></div></div>{children}</section>;
}

function MinePage({ userId, notify }: { userId: number; notify: (message: string) => void }) {
  const { auctions, cursor, loading, error: auctionError, load: loadAuctions } = useAuctionPages('ALL', '', true, userId);
  const [trades, setTrades] = useState<Trade[]>([]);
  const [error, setError] = useState('');
  const [busyTrade, setBusyTrade] = useState<number | null>(null);
  const [tradeCursor, setTradeCursor] = useState<number | null>(null);
  const [tradesLoading, setTradesLoading] = useState(true);
  const tradeRequest = useRef(0);
  const loadTrades = useCallback(async (after: number | null = null) => {
    const requestId = ++tradeRequest.current;
    setTradesLoading(true);
    setError('');
    try {
      const page = await api.trades(after);
      if (tradeRequest.current !== requestId) return;
      setTrades(previous => after === null ? page.items : [...previous, ...page.items]);
      setTradeCursor(page.nextCursor);
    } catch (reason) {
      if (tradeRequest.current === requestId) setError((reason as Error).message);
    } finally {
      if (tradeRequest.current === requestId) setTradesLoading(false);
    }
  }, []);
  const load = async () => { await Promise.all([loadAuctions(), loadTrades()]); };
  useEffect(() => {
    void loadTrades();
    return () => { ++tradeRequest.current; };
  }, [loadTrades]);
  const action = async (trade: Trade, operation: 'pay' | 'confirm') => {
    setBusyTrade(trade.tradeId); setError('');
    try { if (operation === 'pay') await api.pay(trade.tradeId); else await api.confirmHandoff(trade.tradeId); notify(operation === 'pay' ? '模拟支付成功，金额已冻结' : '交接确认已提交'); await load(); }
    catch (reason) { setError((reason as Error).message); }
    finally { setBusyTrade(null); }
  };
  const hasContent = auctions.length > 0 || trades.length > 0;
  return <div className="page"><PageHeading eyebrow="YOUR CAMPUS ACTIVITY" title="我的竞拍与交易" subtitle="追踪自己发布、领先和完成中的校园交易。" action={<button className="button button-light" onClick={() => void load()}>↻ 刷新</button>} />{(error || auctionError) && <ErrorBanner message={error || auctionError} />}
    {!hasContent && !error && !auctionError && !loading && !tradesLoading ? <EmptyState title="还没有竞拍记录" detail="发布一件闲置，或去广场参与竞拍。" action={<a className="button button-primary" href="#/square">前往竞拍广场</a>} /> : <><section className="mine-section"><div className="section-heading compact-heading"><div><span className="eyebrow">AUCTIONS</span><h2>我的竞拍</h2></div><span className="record-count">{auctions.length} 件</span></div>{auctions.length ? <div className="card-grid">{auctions.map((auction, index) => <AuctionCard key={auction.auctionId} auction={auction} index={index} />)}</div> : <div className="inline-empty">还没有发布或领先的竞拍。</div>}{cursor && <button className="button button-light" disabled={loading} onClick={() => void loadAuctions(cursor)}>加载更多</button>}</section><section className="mine-section"><div className="section-heading compact-heading"><div><span className="eyebrow">TRADES</span><h2>交易进度</h2></div><span className="record-count">{trades.length} 笔</span></div>{trades.length ? <div className="trade-list">{trades.map((trade) => <article key={trade.tradeId} className="trade-row"><div className="trade-id"><span>TRADE NO. {trade.tradeId}</span><a href={`#/auction/${trade.auctionId}`}>竞拍 #{trade.auctionId}</a></div><div className="trade-amount"><small>成交金额</small><strong>{yuan(trade.amountCents)}</strong></div><div className="trade-progress"><StatusPill status={trade.status} trade /><small>{trade.status === 'AWAITING_PAYMENT' ? `支付截止 ${formatDate(trade.paymentDeadline)}` : `买家${trade.buyerConfirmed ? '已' : '待'}确认 · 卖家${trade.sellerConfirmed ? '已' : '待'}确认`}</small></div><div className="trade-action">{trade.status === 'AWAITING_PAYMENT' && trade.buyerId === userId && <button className="button button-primary" disabled={busyTrade === trade.tradeId} onClick={() => void action(trade, 'pay')}>{busyTrade === trade.tradeId ? '处理中…' : '模拟支付'}</button>}{trade.status === 'PAID_AWAITING_HANDOFF' && <button className="button button-primary" disabled={busyTrade === trade.tradeId} onClick={() => void action(trade, 'confirm')}>{busyTrade === trade.tradeId ? '提交中…' : '确认线下交接'}</button>}{trade.status === 'COMPLETED' && <span className="complete-label">✓ 已完成</span>}</div></article>)}</div> : <div className="inline-empty">竞拍结束并产生买家后，交易会显示在这里。</div>}{tradeCursor !== null && <button className="button button-light" disabled={tradesLoading} onClick={() => void loadTrades(tradeCursor)}>加载更多交易</button>}</section></>}
  </div>;
}

function WalletPage({ userId }: { userId: number }) {
  const [wallet, setWallet] = useState<Wallet | null>(null);
  const [error, setError] = useState('');
  const load = useCallback(() => api.wallet().then(setWallet).catch((reason: Error) => setError(reason.message)), []);
  useEffect(() => { void load(); }, [load, userId]);
  return <div className="page"><PageHeading eyebrow="SIMULATED WALLET" title="模拟钱包" subtitle="仅用于项目演示，余额不代表真实资金。" action={<button className="button button-light" onClick={() => void load()}>↻ 刷新余额</button>} />{error && <ErrorBanner message={error} onRetry={() => void load()} />}{wallet && <><section className="wallet-hero"><div><span className="eyebrow">AVAILABLE BALANCE</span><p>用户 #{wallet.userId}</p><strong>{yuan(wallet.availableCents)}</strong><span className="wallet-safe">模拟余额 · 不接入真实支付渠道</span></div><div className="wallet-mark"><Icon name="wallet" size={36} /></div></section><div className="wallet-stat-grid"><article className="panel wallet-stat"><span>可用余额</span><strong>{yuan(wallet.availableCents)}</strong><small>用于竞拍成交后的模拟支付</small></article><article className="panel wallet-stat"><span>冻结余额</span><strong>{yuan(wallet.frozenCents)}</strong><small>交易完成前暂时冻结</small></article><article className="panel wallet-stat"><span>账户版本</span><strong>v{wallet.version}</strong><small>每次余额变动都会递增</small></article></div><section className="panel wallet-explainer"><span className="eyebrow">HOW IT WORKS</span><h2>从支付到交接</h2><div className="wallet-steps"><span><i>01</i><strong>模拟支付</strong><small>买家可用余额转入冻结</small></span><span><i>02</i><strong>线下交接</strong><small>买卖双方分别确认</small></span><span><i>03</i><strong>模拟结算</strong><small>确认完成后转入卖家余额</small></span></div></section></>}</div>;
}

function ErrorBanner({ message, onRetry }: { message: string; onRetry?: () => void }) {
  return <div className="error-banner" role="alert"><span>!</span><p>{message}</p>{onRetry && <button onClick={onRetry}>重试</button>}</div>;
}

function EmptyState({ title, detail, action }: { title: string; detail: string; action: React.ReactNode }) {
  return <div className="empty-state"><span className="empty-symbol">◌</span><h2>{title}</h2><p>{detail}</p>{action}</div>;
}

export default App;
