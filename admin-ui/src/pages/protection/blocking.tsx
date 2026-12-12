import { useCallback, useEffect, useMemo, useState } from "react";
import { createPortal } from "react-dom";
import { Link } from "react-router-dom";
import axios from "axios";
import { useToast } from "@chakra-ui/react";
import { FiCheck, FiPlus, FiRefreshCw, FiSlash } from "react-icons/fi";
import { useAuth } from "../../contexts/AuthContext";
import { Card, PageHeader, Pill, Segmented, ago, fmt, inputCls } from "../../components/ui/controls";
import { Kpi } from "../traffic/Analytics";

/*
 * Blocking client IPs. Two lists, both compiled into in-memory IP sets on every node and saved to the database:
 * the gateway blocklist (every route, optionally timed) and each route's deny list. A blocked client gets 403 before
 * any other work. Every block and unblock asks for confirmation first.
 */

export interface Ask { title: string; body: React.ReactNode; action: string; danger: boolean; run: () => Promise<void>; icon?: React.ElementType; busyLabel?: string }

/** The block lists (GET /ratelimit) and the actions that change them; render `dialog` once on the page. */
export function useAcl() {
    const { auth } = useAuth() as any;
    const headers = useMemo(() => ({ Authorization: auth.data.token }), [auth]);
    const host = auth.data.host;
    const toast = useToast();
    const [data, setData] = useState<any>(null);
    const [ask, setAsk] = useState<Ask | null>(null);
    const reload = useCallback(() => axios.get(`${host}/ratelimit?scaleguard=true`, { headers }).then(r => setData(r.data)).catch(() => setData(null)), [host, headers]);
    useEffect(() => { reload(); }, [reload]);

    const post = async (path: string, body: any, done: string) => {
        try {
            const r = await axios.post(`${host}/ratelimit/${path}?scaleguard=true`, body, { headers });
            setData(r.data);
            toast({ title: done, status: "success", duration: 2500, position: "top-right" });
        } catch (e: any) {
            toast({ title: "Couldn't change the block", description: e?.response?.data?.message, status: "error", duration: 4000, position: "top-right" });
        }
    };
    const routeName = (r: any) => r.name || r.host;
    const ip = (v: string) => <span className="font-mono font-semibold text-slate-800 dark:text-slate-100">{v}</span>;

    return {
        data, reload,
        everywhere: (v: string) => (data?.access?.blocked || []).some((e: any) => e.value === v),
        routesDenying: (v: string): any[] => (data?.routes || []).filter((r: any) => String(r.ipDeny || "").split(/[,\s]+/).includes(v)),
        block: (v: string, ttlSeconds = 0) => setAsk({
            title: "Block on every route?", action: "Block everywhere", danger: true,
            body: <>Requests from {ip(v)} will get <b>403</b> on every route and every node{ttlSeconds ? <>, for {ttlLabel(ttlSeconds)}</> : <>, until you unblock it</>}. The admin console stays reachable.</>,
            run: () => post("access", { list: "blocked", values: v, note: "Blocked from the console", ttlSeconds }, `${v} blocked on every route`),
        }),
        unblock: (v: string) => setAsk({
            title: "Unblock everywhere?", action: "Unblock", danger: false,
            body: <>{ip(v)} will be able to reach every route again straight away (route-level blocks still apply).</>,
            run: () => post("access/remove", { list: "blocked", value: v }, `${v} unblocked`),
        }),
        deny: (v: string, route: any, on: boolean) => setAsk(on ? {
            title: `Block on ${routeName(route)}?`, action: "Block on this route", danger: true,
            body: <>Requests from {ip(v)} to <b>{routeName(route)}</b> <span className="font-mono text-[12px]">({route.host})</span> will get <b>403</b>. Other routes are not affected.</>,
            run: () => post("routeaccess", { route: route.id, ip: v, deny: true }, `${v} blocked on ${routeName(route)}`),
        } : {
            title: `Unblock on ${routeName(route)}?`, action: "Unblock", danger: false,
            body: <>{ip(v)} will be able to reach <b>{routeName(route)}</b> again straight away.</>,
            run: () => post("routeaccess", { route: route.id, ip: v, deny: false }, `${v} allowed on ${routeName(route)} again`),
        }),
        dialog: ask ? <Confirm ask={ask} onClose={() => setAsk(null)} /> : null,
    };
}
export type Acl = ReturnType<typeof useAcl>;

function ttlLabel(s: number) {
    return s % 86400 === 0 ? `${s / 86400} day${s > 86400 ? "s" : ""}` : `${s / 3600} hour${s > 3600 ? "s" : ""}`;
}

export function Confirm({ ask, onClose }: { ask: Ask; onClose: () => void }) {
    const Icon = ask.icon || FiSlash;
    const [busy, setBusy] = useState(false);
    useEffect(() => {
        const k = (e: KeyboardEvent) => { if (e.key === "Escape") onClose(); };
        window.addEventListener("keydown", k);
        return () => window.removeEventListener("keydown", k);
    }, [onClose]);
    const go = async () => { setBusy(true); await ask.run(); setBusy(false); onClose(); };
    return createPortal(
        <div className="fixed inset-0 z-[80] flex items-center justify-center bg-slate-950/50 p-4 backdrop-blur-sm" onClick={onClose}>
            <div role="alertdialog" aria-modal="true" aria-labelledby="sg-confirm-title" onClick={e => e.stopPropagation()}
                className="w-full max-w-md rounded-2xl border border-slate-200 bg-white p-5 shadow-2xl dark:border-white/10 dark:bg-slate-900">
                <h2 id="sg-confirm-title" className="flex items-center gap-2 text-[15px] font-semibold text-slate-900 dark:text-white">
                    <Icon className={ask.danger ? "text-rose-500" : "text-teal-500"} aria-hidden />{ask.title}
                </h2>
                <p className="mt-2 text-[13px] leading-relaxed text-slate-600 dark:text-slate-300">{ask.body}</p>
                <div className="mt-5 flex justify-end gap-2">
                    <button type="button" onClick={onClose} className="h-9 rounded-xl border border-slate-200 px-3 text-[12.5px] font-semibold text-slate-700 hover:bg-slate-50 dark:border-white/10 dark:text-slate-200 dark:hover:bg-white/5">Cancel</button>
                    <button type="button" autoFocus disabled={busy} onClick={go}
                        className={`h-9 rounded-xl px-3 text-[12.5px] font-semibold disabled:opacity-50 ${ask.danger ? "bg-rose-500 text-white hover:bg-rose-600" : "bg-gradient-to-r from-teal-400 to-cyan-400 text-slate-950 hover:brightness-110"}`}>
                        {busy ? ask.busyLabel || "Saving…" : ask.action}
                    </button>
                </div>
            </div>
        </div>, document.body);
}

/** Block a client IP on every route or on chosen routes. The menu floats over the page so no card can clip it. */
export function BlockMenu({ ip, acl }: { ip: string; acl: Acl }) {
    const [at, setAt] = useState<{ top: number; right: number } | null>(null);
    if (!ip || !acl.data) return null;
    const close = () => setAt(null);
    const all = acl.everywhere(ip);
    const denying = acl.routesDenying(ip);
    const item = "flex w-full items-center justify-between gap-3 rounded-lg px-2.5 py-1.5 text-left text-[12.5px] hover:bg-slate-100 dark:hover:bg-white/[0.06]";
    return (
        <div className="relative inline-block text-left font-sans">
            <button type="button" aria-expanded={at !== null} aria-label={`Block ${ip}`} onClick={e => {
                if (at) return close();
                const b = e.currentTarget.getBoundingClientRect();
                setAt({ top: Math.min(b.bottom + 4, window.innerHeight - 340), right: window.innerWidth - b.right });
            }} className={`inline-flex h-7 items-center gap-1 rounded-lg border px-2 text-[11.5px] font-semibold ${all || denying.length
                ? "border-rose-400/40 bg-rose-500/10 text-rose-700 dark:text-rose-300" : "border-slate-200 text-slate-600 hover:bg-slate-50 dark:border-white/10 dark:text-slate-300 dark:hover:bg-white/5"}`}>
                <FiSlash aria-hidden /> {all ? "Blocked" : denying.length ? `Blocked on ${denying.length}` : "Block"}
            </button>
            {at && createPortal(
                <>
                    <div className="fixed inset-0 z-[60]" onClick={close} />
                    <div role="menu" style={{ top: Math.max(8, at.top), right: at.right }} onKeyDown={e => e.key === "Escape" && close()}
                        className="fixed z-[61] w-64 rounded-xl border border-slate-200 bg-white p-1.5 shadow-xl dark:border-white/10 dark:bg-slate-900">
                        <p className="px-2.5 pb-1 pt-0.5 text-[11px] text-slate-500">{ip}</p>
                        <button role="menuitem" className={item} onClick={() => { close(); all ? acl.unblock(ip) : acl.block(ip); }}>
                            <span className={all ? "" : "font-semibold text-rose-600 dark:text-rose-300"}>{all ? "Unblock everywhere" : "Block on every route…"}</span>
                            {all && <FiCheck className="text-rose-500" aria-hidden />}
                        </button>
                        {(acl.data.routes || []).length > 0 && <p className="mt-1 border-t border-slate-100 px-2.5 pb-1 pt-2 text-[11px] text-slate-500 dark:border-white/[0.06]">Only on a route</p>}
                        <div className="max-h-56 overflow-y-auto">
                            {(acl.data.routes || []).map((r: any) => {
                                const on = denying.some(d => d.id === r.id);
                                return (
                                    <button key={r.id} role="menuitemcheckbox" aria-checked={on} className={item} onClick={() => { close(); acl.deny(ip, r, !on); }}>
                                        <span className="min-w-0 truncate">{r.name || r.host}<span className="ml-1.5 font-mono text-[11px] text-slate-400">{r.host}</span></span>
                                        {on && <FiCheck className="shrink-0 text-rose-500" aria-hidden />}
                                    </button>
                                );
                            })}
                        </div>
                        <Link to="/blocked" onClick={close} className="mt-1 block border-t border-slate-100 px-2.5 pt-1.5 text-[11px] text-teal-600 hover:underline dark:border-white/[0.06] dark:text-teal-300">All blocked IPs →</Link>
                    </div>
                </>, document.body)}
        </div>
    );
}

interface BlockRow { ip: string; route?: any; since?: number; expires?: number | null; note?: string }

/** One row per block: every-route entries first, then each route's denied IPs. */
function blockRows(acl: Acl): BlockRow[] {
    if (!acl.data) return [];
    return [
        ...(acl.data.access?.blocked || []).map((e: any) => ({ ip: e.value, since: e.addedAt, expires: e.expiresAt, note: e.note })),
        ...(acl.data.routes || []).flatMap((r: any) => String(r.ipDeny || "").split(/[,\s]+/).filter(Boolean).map(ip => ({ ip, route: r }))),
    ];
}

export const placeOf = (g: any) => g ? [g.city, g.region !== g.city ? g.region : null, g.country || g.country_code].filter(Boolean).join(", ") : "";

/** The blocked-IP table: where each is blocked, since when, its place and refusals; each row unblocks (with a confirm). */
function BlockTable({ acl, rows, stats, places, rangeLabel }: { acl: Acl; rows: BlockRow[]; stats?: Record<string, any>; places?: Record<string, any>; rangeLabel?: string }) {
    return (
        <div className="-mx-2 overflow-x-auto">
            <table className="w-full min-w-[760px] text-[12.5px]">
                <thead><tr className="text-left text-[11.5px] text-slate-500 dark:text-slate-400">
                    {["IP or range", "Location", "Blocked on", "Since", `Refused${rangeLabel ? ` (${rangeLabel})` : ""}`, "Last attempt", ""].map(h => <th key={h} className="px-2 pb-2 font-medium">{h}</th>)}
                </tr></thead>
                <tbody>
                    {rows.map(r => {
                        const st = stats?.[r.ip], geo = st?.country || st?.country_code ? st : places?.[r.ip], where = placeOf(geo), org = geo?.org;
                        return (
                            <tr key={r.ip + (r.route?.id || "*")} className="border-t border-slate-100 dark:border-white/[0.05]">
                                <td className="px-2 py-2 font-mono">{r.ip}</td>
                                <td className="max-w-[220px] px-2 py-2" title={[where, org].filter(Boolean).join(" · ")}>
                                    <div className="truncate">{where || <span className="text-slate-400">–</span>}</div>
                                    {org && <div className="truncate text-[11.5px] text-slate-400">{org}</div>}
                                </td>
                                <td className="px-2 py-2">{r.route ? <span>{r.route.name || r.route.host}</span> : <Pill tone="bad">Every route</Pill>}{r.note && <span className="ml-2 text-[11.5px] text-slate-400">{r.note}</span>}</td>
                                <td className="whitespace-nowrap px-2 py-2 text-slate-500">{r.since ? ago(r.since) : "–"}{r.expires ? <span className="ml-1 text-[11.5px]">· until {new Date(r.expires).toLocaleString()}</span> : null}</td>
                                <td className="px-2 py-2 font-mono tabular-nums">{st ? fmt(st.refused) : "0"}</td>
                                <td className="whitespace-nowrap px-2 py-2 text-slate-500">{st?.last_ms ? ago(st.last_ms) : "–"}</td>
                                <td className="px-2 py-2 text-right">
                                    <button onClick={() => r.route ? acl.deny(r.ip, r.route, false) : acl.unblock(r.ip)}
                                        className="h-7 rounded-lg border border-slate-200 px-2.5 text-[11.5px] font-semibold text-slate-700 hover:bg-slate-50 dark:border-white/10 dark:text-slate-200 dark:hover:bg-white/5">Unblock</button>
                                </td>
                            </tr>
                        );
                    })}
                </tbody>
            </table>
        </div>
    );
}

/** Refusals and places for the blocked IPs. Asking for a place also queues a GeoIP lookup for an IP not looked up yet. */
function useBlockStats(rows: BlockRow[], range: string) {
    const { auth } = useAuth() as any;
    const headers = useMemo(() => ({ Authorization: auth.data.token }), [auth]);
    const host = auth.data.host;
    const [stats, setStats] = useState<any>(null);
    const ipsKey = Array.from(new Set(rows.map(r => r.ip))).join(",");
    const load = useCallback(() => {
        axios.get(`${host}/analytics/blocked?scaleguard=true&range=${range}${ipsKey ? `&ips=${encodeURIComponent(ipsKey)}` : ""}`, { headers })
            .then(r => setStats(r.data)).catch(() => setStats({ clients: [], places: [] }));
    }, [host, headers, range, ipsKey]);
    useEffect(() => { load(); }, [load]);
    const byIp: Record<string, any> = Object.fromEntries((stats?.clients || []).map((c: any) => [c.ip, c]));
    const places: Record<string, any> = Object.fromEntries((stats?.places || []).map((c: any) => [c.ip, c]));
    return { stats, load, byIp, places };
}

/** A short list on the Analytics page, linking to the full Blocked IPs page. */
export function BlockedList({ acl }: { acl: Acl }) {
    const rows = blockRows(acl);
    const { byIp, places } = useBlockStats(rows.slice(0, 8), "24h");
    if (!acl.data) return null;
    return (
        <div className="mt-5">
            <Card icon={FiSlash} title={`Blocked IPs${rows.length ? ` (${rows.length})` : ""}`} description="Refused with 403 straight from memory, before any other work."
                right={<Link to="/blocked" className="inline-flex h-9 items-center rounded-xl border border-slate-200 px-3 text-[12.5px] font-semibold text-slate-700 hover:bg-slate-50 dark:border-white/10 dark:text-slate-200 dark:hover:bg-white/5">Open Blocked IPs</Link>}>
                {!rows.length ? <p className="text-[13px] text-slate-500">No blocked IPs. Use <b>Block</b> next to a client to block it everywhere or on one route.</p>
                    : <BlockTable acl={acl} rows={rows.slice(0, 8)} stats={byIp} places={places} rangeLabel="24h" />}
                {rows.length > 8 && <p className="mt-2 text-[12px] text-slate-500">and {rows.length - 8} more on the <Link to="/blocked" className="text-teal-600 hover:underline dark:text-teal-300">Blocked IPs</Link> page.</p>}
            </Card>
        </div>
    );
}

type Range = "1h" | "24h" | "7d" | "30d";
const RANGES: { value: Range; label: string }[] = ["1h", "24h", "7d", "30d"].map(r => ({ value: r as Range, label: r }));
const DURATIONS: [number, string][] = [[0, "Permanently"], [3600, "For 1 hour"], [86400, "For 24 hours"], [7 * 86400, "For 7 days"], [30 * 86400, "For 30 days"]];

/** The Blocked IPs page: every block with its stats, a form to block an IP or range, and Unblock on each row. */
export default function BlockedIps() {
    const { auth } = useAuth() as any;
    const headers = useMemo(() => ({ Authorization: auth.data.token }), [auth]);
    const host = auth.data.host;
    const acl = useAcl();
    const [range, setRange] = useState<Range>("24h");
    const [q, setQ] = useState("");
    const [form, setForm] = useState({ ip: "", scope: "*", ttl: 0 });

    const rows = blockRows(acl);
    const { stats, load, byIp, places } = useBlockStats(rows, range);
    const blockedIps = new Set(rows.map(r => r.ip));
    const unlisted = (stats?.clients || []).filter((c: any) => !blockedIps.has(c.ip));   // refused by a rule that's since removed, or a range entry
    const shown = rows.filter(r => {
        const t = q.trim().toLowerCase();
        return !t || r.ip.includes(t) || String(r.route?.name || r.route?.host || "every route").toLowerCase().includes(t) || placeOf(byIp[r.ip] || places[r.ip]).toLowerCase().includes(t);
    });
    const refused = (stats?.clients || []).reduce((a: number, c: any) => a + (c.refused || 0), 0);
    const routes = acl.data?.routes || [];
    const submit = (e: React.FormEvent) => {
        e.preventDefault();
        const ip = form.ip.trim();
        if (!ip) return;
        const route = routes.find((r: any) => r.id === form.scope);
        if (route) acl.deny(ip, route, true); else acl.block(ip, form.ttl);
    };

    return (
        <div className="mx-auto max-w-7xl pb-16">
            <PageHeader icon={FiSlash} eyebrow="Protect" title="Blocked IPs"
                description="Every client blocked on all routes or on one route, how often each is still trying, and where it's from. Blocks are checked in memory on every node before any other work; blocked clients get 403."
                actions={<div className="flex items-center gap-2">
                    <Segmented id="blocked-range" size="sm" value={range} onChange={setRange} options={RANGES} />
                    <button aria-label="Refresh" onClick={() => { acl.reload(); load(); }} className="rounded-lg p-2 text-slate-500 hover:bg-slate-100 dark:hover:bg-white/5"><FiRefreshCw /></button>
                </div>} />

            <div className="mb-5 grid gap-4 sm:grid-cols-2 lg:grid-cols-4">
                <Kpi label="Blocked everywhere" value={fmt((acl.data?.access?.blocked || []).length)} sub="IPs and ranges" />
                <Kpi label="Route blocks" value={fmt(rows.filter(r => r.route).length)} sub={`on ${routes.filter((r: any) => r.ipDeny).length} route(s)`} />
                <Kpi label="Requests refused" value={fmt(refused)} sub={`last ${range}`} tone={refused ? "bad" : undefined} />
                <Kpi label="Clients refused" value={fmt((stats?.clients || []).length)} sub={`last ${range}`} />
            </div>

            <Card icon={FiPlus} title="Block an IP or range" description="A single address (203.0.113.7) or a CIDR range (203.0.113.0/24, 2001:db8::/32).">
                <form onSubmit={submit} className="grid gap-2 sm:grid-cols-[1fr_220px_170px_auto]">
                    <input aria-label="IP or CIDR range" placeholder="203.0.113.7 or 203.0.113.0/24" value={form.ip} onChange={e => setForm({ ...form, ip: e.target.value })} className={`${inputCls} h-9 font-mono`} />
                    <select aria-label="Block on" value={form.scope} onChange={e => setForm({ ...form, scope: e.target.value })} className={`${inputCls} h-9`}>
                        <option value="*">Every route</option>
                        {routes.map((r: any) => <option key={r.id} value={r.id}>Only {r.name || r.host}</option>)}
                    </select>
                    <select aria-label="Duration" value={form.scope === "*" ? form.ttl : 0} disabled={form.scope !== "*"} onChange={e => setForm({ ...form, ttl: Number(e.target.value) })} className={`${inputCls} h-9`}
                        title={form.scope !== "*" ? "Route blocks last until you unblock them" : undefined}>
                        {DURATIONS.map(([v, l]) => <option key={v} value={v}>{l}</option>)}
                    </select>
                    <button type="submit" disabled={!form.ip.trim()} className="inline-flex h-9 items-center justify-center gap-1.5 rounded-xl bg-rose-500 px-4 text-[12.5px] font-semibold text-white hover:bg-rose-600 disabled:opacity-50"><FiSlash aria-hidden /> Block…</button>
                </form>
            </Card>

            <div className="mt-5">
                <Card icon={FiSlash} title={`Blocked (${rows.length})`} description="Unblocking takes effect straight away on every node."
                    right={rows.length > 0 ? <input aria-label="Find a blocked IP" placeholder="Find IP, route or place…" value={q} onChange={e => setQ(e.target.value)} className={`${inputCls} h-9 !w-56`} /> : undefined}>
                    {!rows.length ? <p className="text-[13px] text-slate-500">Nothing is blocked. Block an IP above, or from the Clients list and access log rows on the Analytics page.</p>
                        : !shown.length ? <p className="text-[13px] text-slate-500">No block matches “{q}”.</p>
                            : <BlockTable acl={acl} rows={shown} stats={byIp} places={places} rangeLabel={range} />}
                </Card>
            </div>

            {unlisted.length > 0 && (
                <div className="mt-5">
                    <Card title="Also refused" description={`Clients refused in the last ${range} that aren't on a list by their own address: inside a blocked range, refused by a route's allow-list, or since unblocked.`}>
                        <div className="-mx-2 overflow-x-auto">
                            <table className="w-full min-w-[640px] text-[12.5px]">
                                <thead><tr className="text-left text-[11.5px] text-slate-500 dark:text-slate-400">{["Client", "Location", "Routes tried", "Refused", "Last attempt", ""].map(h => <th key={h} className="px-2 pb-2 font-medium">{h}</th>)}</tr></thead>
                                <tbody>
                                    {unlisted.map((c: any) => (
                                        <tr key={c.ip} className="border-t border-slate-100 dark:border-white/[0.05]">
                                            <td className="px-2 py-2 font-mono">{c.ip}</td>
                                            <td className="px-2 py-2">{placeOf(c) || <span className="text-slate-400">–</span>}</td>
                                            <td className="max-w-[220px] truncate px-2 py-2">{(c.routes || []).join(", ")}</td>
                                            <td className="px-2 py-2 font-mono tabular-nums">{fmt(c.refused)}</td>
                                            <td className="px-2 py-2 text-slate-500">{ago(c.last_ms)}</td>
                                            <td className="px-2 py-2 text-right"><BlockMenu ip={c.ip} acl={acl} /></td>
                                        </tr>
                                    ))}
                                </tbody>
                            </table>
                        </div>
                    </Card>
                </div>
            )}
            {acl.dialog}
        </div>
    );
}
