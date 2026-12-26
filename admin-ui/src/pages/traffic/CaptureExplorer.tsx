import { useCallback, useEffect, useMemo, useState } from "react";
import { createPortal } from "react-dom";
import axios from "axios";
import { FiChevronDown, FiChevronUp, FiCopy, FiDatabase, FiExternalLink, FiSend, FiX } from "react-icons/fi";
import { Card, Pill, fmt, inputCls } from "../../components/ui/controls";

type Body = string | { base64: string } | null;
interface Row {
    seq: number; ts_ms: number; trace_id: string | null; method: string; host: string | null; uri: string; status: number;
    duration_ms: number; backend: string | null; req_bytes: number | null; resp_bytes: number | null; req_truncated: boolean; resp_truncated: boolean;
    // the client and where it is (place fields stay empty until IP location has looked the IP up)
    client_ip: string | null; city: string | null; region: string | null; country: string | null; country_code: string | null;
    org: string | null; lat: number | null; lon: number | null;
}
interface Full extends Row {
    req_headers: [string, string][]; req_body: Body; resp_headers: [string, string][]; resp_body: Body;
}
interface Sent {
    sent: { method: string; url: string; bodyBytes: number }; status?: number; durationMs: number; headers?: Record<string, string[]>;
    body?: Body; bodyBytes?: number; bodyTruncated?: boolean; comparison?: string; matches?: boolean; error?: string; droppedHeaders?: string[];
}

const PAGE = 500;
const btn = "inline-flex h-8 items-center gap-1.5 rounded-lg border border-slate-200 px-2.5 text-[12px] font-semibold text-slate-700 hover:border-teal-400/50 disabled:opacity-50 dark:border-white/10 dark:text-slate-200";
const primary = "inline-flex h-9 items-center gap-2 rounded-xl bg-gradient-to-r from-teal-400 to-cyan-400 px-4 text-[13px] font-semibold text-slate-950 hover:brightness-110 disabled:opacity-60";
const errMsg = (e: any, d: string) => e?.response?.data?.message || d;
// the server drops these when sending (it sets its own), so they aren't offered for editing
const SKIP = new Set(["host", "connection", "content-length", "expect", "upgrade", "keep-alive", "proxy-connection", "te", "trailer", "transfer-encoding"]);

const bytes = (n: number | null | undefined) => n == null ? "—" : n < 1024 ? `${n} B` : n < 1 << 20 ? `${(n / 1024).toFixed(1)} KB` : `${(n / (1 << 20)).toFixed(1)} MB`;
const time = (ms: number) => { const d = new Date(ms); return d.toLocaleTimeString([], { hour12: false }) + "." + String(d.getMilliseconds()).padStart(3, "0"); };
const statusCls = (s: number) => s >= 500 ? "text-rose-600 dark:text-rose-300" : s >= 400 ? "text-amber-600 dark:text-amber-300" : s >= 300 ? "text-sky-600 dark:text-sky-300" : s > 0 ? "text-emerald-600 dark:text-emerald-300" : "text-slate-400";
const isBinary = (b: Body): b is { base64: string } => b != null && typeof b !== "string";
/** Text bodies pretty-printed when they are JSON. */
const pretty = (b: Body) => {
    if (b == null || b === "") return "";
    if (isBinary(b)) return `(binary, ${fmt(Math.round(b.base64.length * 0.75))} bytes)`;
    try { return JSON.stringify(JSON.parse(b), null, 2); } catch { return b; }
};
/** "Kista, Stockholm County, Sweden": the parts that are known, without repeats. */
const place = (r: Row) => [r.city, r.region !== r.city ? r.region : null, r.country].filter(Boolean).join(", ");
const copy = (t: string) => navigator.clipboard?.writeText(t);
const shq = (s: string) => "'" + s.replace(/'/g, "'\\''") + "'";

function Headers({ list }: { list: [string, string][] }) {
    if (!list.length) return <p className="text-[12px] text-slate-400">(none)</p>;
    return (
        <table className="w-full text-[12px]">
            <tbody>
                {list.map(([n, v], i) => (
                    <tr key={i} className="border-t border-slate-100 align-top first:border-0 dark:border-white/[0.05]">
                        <td className="w-1/3 py-1 pr-3 font-mono font-semibold text-slate-600 dark:text-slate-300">{n}</td>
                        <td className="break-all py-1 font-mono text-slate-800 dark:text-slate-200">{v}</td>
                    </tr>
                ))}
            </tbody>
        </table>
    );
}

function BodyView({ body, truncated }: { body: Body; truncated?: boolean }) {
    const t = pretty(body);
    return (
        <div className="relative">
            {!!t && !isBinary(body) && <button type="button" aria-label="Copy body" className={`${btn} absolute right-2 top-2 h-7`} onClick={() => copy(t)}><FiCopy /></button>}
            <pre className="max-h-[28rem] overflow-auto whitespace-pre-wrap break-all rounded-lg bg-slate-100 p-3 font-mono text-[12px] text-slate-700 dark:bg-white/[0.04] dark:text-slate-300">{t || "(empty)"}</pre>
            {truncated && <p className="mt-1 text-[11.5px] text-amber-600 dark:text-amber-300">Cut at the recording's maximum body size.</p>}
        </div>
    );
}

/** Who sent the request and where they are, from the captured client IP and the IP location table. */
function ClientCard({ c }: { c: Row }) {
    if (!c.client_ip) return null;
    const located = c.lat != null && c.lon != null;
    const rows: [string, React.ReactNode][] = [
        ["IP", <span className="font-mono">{c.client_ip}</span>],
        ["Location", place(c) || <span className="text-slate-400">Not located (a private address, or IP location is off or hasn't looked it up yet)</span>],
        ...(c.org ? [["Network", c.org] as [string, React.ReactNode]] : []),
        ...(located ? [["Coordinates", <a className="font-mono text-teal-600 hover:underline dark:text-teal-300" target="_blank" rel="noreferrer"
            href={`https://www.openstreetmap.org/?mlat=${c.lat}&mlon=${c.lon}#map=10/${c.lat}/${c.lon}`}>{c.lat!.toFixed(4)}, {c.lon!.toFixed(4)} <FiExternalLink className="inline" /></a>] as [string, React.ReactNode]] : []),
    ];
    return (
        <Section title="Client">
            <table className="w-full text-[12.5px]"><tbody>
                {rows.map(([k, v]) => (
                    <tr key={k} className="border-t border-slate-100 align-top first:border-0 dark:border-white/[0.05]">
                        <td className="w-1/3 py-1 pr-3 font-semibold text-slate-600 dark:text-slate-300">{k}</td>
                        <td className="break-all py-1 text-slate-800 dark:text-slate-200">{v}</td>
                    </tr>
                ))}
            </tbody></table>
        </Section>
    );
}

function Section({ title, children }: { title: string; children: React.ReactNode }) {
    return <div className="min-w-0 space-y-2"><p className="sg-eyebrow">{title}</p>{children}</div>;
}

/** Every request a recording captured, as a filterable table; each one can be opened in full and sent to any server. */
export default function CaptureExplorer({ api, headers, recording, onClose }: {
    api: (p: string, q?: string) => string; headers: Record<string, string>;
    recording: { id: string; name: string }; onClose: () => void;
}) {
    const [q, setQ] = useState("");
    const [method, setMethod] = useState("");
    const [status, setStatus] = useState("");
    const [client, setClient] = useState("");
    const [order, setOrder] = useState<"desc" | "asc">("desc");
    const [debouncedClient, setDebouncedClient] = useState("");
    const [debounced, setDebounced] = useState("");
    const [rows, setRows] = useState<Row[]>([]);
    const [total, setTotal] = useState<number | null>(null);
    const [more, setMore] = useState(false);
    const [error, setError] = useState<string | null>(null);
    const [seq, setSeq] = useState<number | null>(null);
    const [tab, setTab] = useState<Tab>("request");

    useEffect(() => { const t = setTimeout(() => setDebounced(q.trim()), 300); return () => clearTimeout(t); }, [q]);
    useEffect(() => { const t = setTimeout(() => setDebouncedClient(client.trim()), 300); return () => clearTimeout(t); }, [client]);
    const filter = useMemo(() => `&q=${encodeURIComponent(debounced)}&method=${encodeURIComponent(method)}&status=${encodeURIComponent(status)}`
        + `&client=${encodeURIComponent(debouncedClient)}&order=${order}`, [debounced, method, status, debouncedClient, order]);
    const base = `/recordings/${recording.id}/captures`;

    // cursor: the last row's seq (0 = first page); newest first pages with before=, oldest first with after=
    const fetchPage = useCallback(async (cursor: number) => {
        try {
            const r = await axios.get(api(base, `&summary=true&limit=${PAGE}&${order === "desc" ? "before" : "after"}=${cursor}${filter}`), { headers });
            const page: Row[] = r.data || [];
            setRows(prev => cursor === 0 ? page : [...prev, ...page]);
            setMore(page.length === PAGE);
            setError(null);
        } catch (e: any) { setError(errMsg(e, "Couldn't load the captured requests.")); }
    }, [api, base, filter, headers, order]);

    useEffect(() => {
        setRows([]); setTotal(null);
        fetchPage(0);
        axios.get(api(base, `&count=true${filter}`), { headers }).then(r => setTotal(r.data.total)).catch(() => setTotal(null));
    }, [fetchPage, api, base, filter, headers]);

    return (
        <>
            <Card title={`Captured requests — ${recording.name}`} icon={FiDatabase} className="mb-3"
                description="Every recorded request with its response. Filter, then click a row to see it in full and send it to any server."
                right={<button type="button" aria-label="Close" className={btn} onClick={onClose}><FiX /></button>}>
                <div className="mb-3 flex flex-wrap items-center gap-2">
                    <input aria-label="Search path" className={`${inputCls} max-w-xs font-mono`} placeholder="Search path, e.g. /orders" value={q} onChange={e => setQ(e.target.value)} />
                    <input aria-label="Client IP or place" className={`${inputCls} !w-56`} placeholder="Client IP, city or country" value={client} onChange={e => setClient(e.target.value)} />
                    <select aria-label="Method" className={`${inputCls} !w-36`} value={method} onChange={e => setMethod(e.target.value)}>
                        <option value="">All methods</option>
                        {["GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS"].map(m => <option key={m}>{m}</option>)}
                    </select>
                    <select aria-label="Status" className={`${inputCls} !w-36`} value={status} onChange={e => setStatus(e.target.value)}>
                        <option value="">All statuses</option>
                        <optgroup label="Class">{["2xx", "3xx", "4xx", "5xx"].map(s => <option key={s}>{s}</option>)}</optgroup>
                        <optgroup label="Code">{[200, 201, 204, 301, 302, 304, 400, 401, 403, 404, 409, 422, 429, 500, 502, 503, 504].map(s => <option key={s}>{s}</option>)}</optgroup>
                    </select>
                    <select aria-label="Order" className={`${inputCls} !w-40`} value={order} onChange={e => setOrder(e.target.value as "desc" | "asc")}>
                        <option value="desc">Newest first</option>
                        <option value="asc">Oldest first</option>
                    </select>
                    <span className="ml-auto text-[12px] tabular-nums text-slate-500">
                        {total == null ? "…" : `Showing ${fmt(rows.length)} of ${fmt(total)}`}
                    </span>
                </div>
                {error && <p className="mb-2 text-[13px] text-rose-600 dark:text-rose-300">{error}</p>}
                <div className="max-h-[60vh] overflow-auto rounded-lg border border-slate-200 dark:border-white/10">
                    <table className="w-full min-w-[900px] text-[12px]">
                        <thead className="sticky top-0 z-10 bg-slate-50 dark:bg-slate-900">
                            <tr className="text-left text-[11px] uppercase tracking-wide text-slate-500">
                                {["#", "Time", "Method", "Path", "Status", "Time taken", "Request", "Response", "Client", "Backend"].map(h =>
                                    <th key={h} className="whitespace-nowrap px-2.5 py-2 font-medium">{h}</th>)}
                            </tr>
                        </thead>
                        <tbody className="font-mono">
                            {rows.map(r => (
                                <tr key={r.seq} onClick={() => setSeq(r.seq)} aria-selected={seq === r.seq}
                                    className={`cursor-pointer border-t border-slate-100 dark:border-white/[0.05] ${seq === r.seq ? "bg-teal-400/10" : "hover:bg-slate-50 dark:hover:bg-white/[0.03]"}`}>
                                    <td className="px-2.5 py-1.5 tabular-nums text-slate-400">{r.seq}</td>
                                    <td className="whitespace-nowrap px-2.5 py-1.5 tabular-nums text-slate-500">{time(r.ts_ms)}</td>
                                    <td className="px-2.5 py-1.5 font-semibold text-slate-600 dark:text-slate-300">{r.method}</td>
                                    <td className="max-w-[28rem] truncate px-2.5 py-1.5 text-slate-800 dark:text-slate-100" title={r.uri}>{r.uri}</td>
                                    <td className={`px-2.5 py-1.5 font-semibold tabular-nums ${statusCls(r.status)}`}>{r.status}</td>
                                    <td className="whitespace-nowrap px-2.5 py-1.5 tabular-nums text-slate-500">{Math.round(r.duration_ms)} ms</td>
                                    <td className="whitespace-nowrap px-2.5 py-1.5 tabular-nums text-slate-500">{bytes(r.req_bytes)}{r.req_truncated ? " ✂" : ""}</td>
                                    <td className="whitespace-nowrap px-2.5 py-1.5 tabular-nums text-slate-500">{bytes(r.resp_bytes)}{r.resp_truncated ? " ✂" : ""}</td>
                                    <td className="max-w-[14rem] truncate px-2.5 py-1.5 font-sans text-slate-600 dark:text-slate-300" title={[r.client_ip, place(r), r.org].filter(Boolean).join(" · ")}>
                                        {place(r) ? <>{r.city || r.region || r.country}{r.country_code ? <span className="text-slate-400">, {r.country_code}</span> : null}</> : <span className="font-mono text-slate-500">{r.client_ip || "—"}</span>}
                                    </td>
                                    <td className="truncate px-2.5 py-1.5 text-slate-500">{r.backend || "—"}</td>
                                </tr>
                            ))}
                            {!rows.length && <tr><td colSpan={10} className="px-3 py-4 text-center font-sans text-[13px] text-slate-500">{total === 0 ? "No requests match." : "Loading…"}</td></tr>}
                        </tbody>
                    </table>
                </div>
                {more && <div className="mt-3 flex justify-center"><button type="button" className={btn} onClick={() => fetchPage(rows[rows.length - 1].seq)}>Load {PAGE} more</button></div>}
            </Card>
            {seq != null && (() => {
                const i = rows.findIndex(r => r.seq === seq);
                const go = (d: number) => rows[i + d] ? () => setSeq(rows[i + d].seq) : undefined;
                return <CaptureDetail key={seq} api={api} headers={headers} base={base} seq={seq} tab={tab} setTab={setTab}
                    prev={go(-1)} next={go(1)} onClose={() => setSeq(null)} />;
            })()}
        </>
    );
}

type Tab = "request" | "response" | "location" | "send";
const TABS: [Tab, string][] = [["request", "Request"], ["response", "Response"], ["location", "Location"], ["send", "Send to server"]];

/** One captured request in a side drawer: Esc closes, ↑/↓ (or K/J) move to the neighbouring row. */
function CaptureDetail({ api, headers, base, seq, tab, setTab, prev, next, onClose }: {
    api: (p: string, q?: string) => string; headers: Record<string, string>; base: string; seq: number;
    tab: Tab; setTab: (t: Tab) => void; prev?: () => void; next?: () => void; onClose: () => void;
}) {
    const [c, setC] = useState<Full | null>(null);
    const [error, setError] = useState<string | null>(null);
    const [target, setTarget] = useState(() => localStorage.getItem("sg.replay.target") || "");
    const [m, setM] = useState("");
    const [uri, setUri] = useState("");
    const [hdrs, setHdrs] = useState("");
    const [body, setBody] = useState("");
    const [sending, setSending] = useState(false);
    const [res, setRes] = useState<Sent | null>(null);

    useEffect(() => {
        axios.get(api(`${base}/${seq}`), { headers }).then(r => {
            const f: Full = r.data;
            setC(f);
            setM(f.method);
            setUri(f.uri);
            setHdrs(f.req_headers.filter(([n]) => !SKIP.has(n.toLowerCase())).map(([n, v]) => `${n}: ${v}`).join("\n"));
            setBody(isBinary(f.req_body) ? "" : f.req_body || "");
        }).catch(e => setError(errMsg(e, "Couldn't load this request.")));
    }, [api, base, seq, headers]);

    useEffect(() => {
        const onKey = (e: KeyboardEvent) => {
            if (e.key === "Escape") return onClose();
            const t = e.target as HTMLElement;
            if (/^(INPUT|TEXTAREA|SELECT)$/.test(t.tagName) || e.metaKey || e.ctrlKey || e.altKey) return;
            if ((e.key === "ArrowUp" || e.key === "k") && prev) { e.preventDefault(); prev(); }
            if ((e.key === "ArrowDown" || e.key === "j") && next) { e.preventDefault(); next(); }
        };
        window.addEventListener("keydown", onKey);
        return () => window.removeEventListener("keydown", onKey);
    }, [onClose, prev, next]);

    const drawer = (head: React.ReactNode, content: React.ReactNode) => createPortal(
        <div className="fixed inset-0 z-50 flex justify-end">
            <div className="absolute inset-0 bg-slate-950/40 backdrop-blur-[1px]" onClick={onClose} />
            <aside role="dialog" aria-modal="true" aria-label={`Request #${seq}`}
                className="relative flex h-full w-[min(960px,94vw)] flex-col border-l border-slate-200 bg-white shadow-2xl dark:border-white/10 dark:bg-slate-900">
                <div className="flex items-start gap-3 border-b border-slate-200 px-3.5 py-2 dark:border-white/10">
                    <div className="min-w-0 flex-1">{head}</div>
                    <div className="flex shrink-0 gap-1.5">
                        <button type="button" aria-label="Previous request" title="Previous (↑)" className={btn} disabled={!prev} onClick={prev}><FiChevronUp /></button>
                        <button type="button" aria-label="Next request" title="Next (↓)" className={btn} disabled={!next} onClick={next}><FiChevronDown /></button>
                        <button type="button" aria-label="Close" title="Close (Esc)" className={btn} onClick={onClose}><FiX /></button>
                    </div>
                </div>
                {content}
            </aside>
        </div>, document.body);

    if (error) return drawer(<p className="font-semibold">Request #{seq}</p>, <p className="p-3.5 text-[13px] text-rose-600 dark:text-rose-300">{error}</p>);
    if (!c) return drawer(<p className="font-semibold">Request #{seq}</p>, <p className="p-3.5 text-[13px] text-slate-500">Loading…</p>);

    const binary = isBinary(c.req_body);
    const headerList = () => hdrs.split("\n").map(l => { const i = l.indexOf(":"); return i > 0 ? [l.slice(0, i).trim(), l.slice(i + 1).trim()] : null; }).filter(Boolean) as [string, string][];
    const origin = target.trim().replace(/\/+$/, "") || (c.host ? `http://${c.host}` : "");
    const curl = ["curl -i -X " + m, shq(origin + uri), ...headerList().map(([n, v]) => "-H " + shq(`${n}: ${v}`)),
        ...(!binary && body ? ["--data-binary " + shq(body)] : [])].join(" \\\n  ");

    const send = async () => {
        setSending(true);
        setRes(null);
        localStorage.setItem("sg.replay.target", target.trim());
        try {
            const original = isBinary(c.req_body) ? null : c.req_body || "";
            const r = await axios.post(api(`${base}/${seq}/send`), {
                target: target.trim(), method: m, uri, headers: headerList(),
                ...(binary || body === original ? {} : { body }),
            }, { headers });
            setRes(r.data);
        } catch (e: any) {
            setRes({ sent: { method: m, url: origin + uri, bodyBytes: 0 }, durationMs: 0, error: errMsg(e, "Couldn't send the request.") });
        } finally { setSending(false); }
    };

    return drawer(
        <>
            <p className="flex items-center gap-2 text-[12px] text-slate-500">
                <span className="tabular-nums">#{c.seq}</span>
                <span className={`font-mono font-semibold ${statusCls(c.status)}`}>{c.status}</span>
                <span className="tabular-nums">{Math.round(c.duration_ms)} ms</span>
            </p>
            <p className="mt-0.5 break-all font-mono text-[13.5px] font-semibold text-slate-800 dark:text-slate-100">{c.method} {c.uri}</p>
            <p className="mt-0.5 text-[11.5px] text-slate-500">{new Date(c.ts_ms).toLocaleString()}{c.host ? ` · ${c.host}` : ""}{c.backend ? ` · served by ${c.backend}` : ""}{c.trace_id ? ` · trace ${c.trace_id}` : ""}</p>
            {c.client_ip && <p className="mt-0.5 text-[11.5px] text-slate-500">From <span className="font-mono">{c.client_ip}</span>{place(c) ? ` · ${place(c)}` : ""}</p>}
        </>,
        <>
            <div role="tablist" className="flex items-center gap-1 border-b border-slate-200 px-3.5 dark:border-white/10">
                {TABS.map(([k, label]) => (
                    <button key={k} type="button" role="tab" aria-selected={tab === k} onClick={() => setTab(k)}
                        className={`-mb-px border-b-2 px-3 py-2.5 text-[12.5px] font-semibold ${tab === k ? "border-teal-400 text-slate-900 dark:text-white" : "border-transparent text-slate-500 hover:text-slate-800 dark:hover:text-slate-200"}`}>
                        {label}
                    </button>
                ))}
                <button type="button" className={`${btn} ml-auto`} onClick={() => copy(curl)}><FiCopy /> Copy as cURL</button>
            </div>
            <div className="min-h-0 flex-1 overflow-auto p-3.5" role="tabpanel">
                {tab === "location" && (c.client_ip ? <ClientCard c={c} />
                    : <p className="text-[13px] text-slate-500">This capture has no client IP.</p>)}
                {tab === "request" && <div className="space-y-3">
                    <Section title="Headers"><Headers list={c.req_headers} /></Section>
                    <Section title={`Body${c.req_bytes != null ? ` (${bytes(c.req_bytes)})` : ""}`}><BodyView body={c.req_body} truncated={c.req_truncated} /></Section>
                </div>}
                {tab === "response" && <div className="space-y-3">
                    <Section title="Headers"><Headers list={c.resp_headers} /></Section>
                    <Section title={`Body${c.resp_bytes != null ? ` (${bytes(c.resp_bytes)})` : ""}`}><BodyView body={c.resp_body} truncated={c.resp_truncated} /></Section>
                </div>}
                {tab === "send" && <div>
                <div className="grid gap-3 md:grid-cols-[8rem_1fr]">
                    <select aria-label="Method to send" className={`${inputCls} font-mono`} value={m} onChange={e => setM(e.target.value)}>
                        {Array.from(new Set([c.method, "GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS"])).map(x => <option key={x}>{x}</option>)}
                    </select>
                    <div className="flex min-w-0 gap-2">
                        <input aria-label="Target server" className={`${inputCls} !w-64 shrink-0 font-mono`} placeholder="http://new-server:8080" value={target} onChange={e => setTarget(e.target.value)} />
                        <input aria-label="Path to send" className={`${inputCls} min-w-0 flex-1 font-mono`} value={uri} onChange={e => setUri(e.target.value)} />
                    </div>
                </div>
                <div className="mt-3 grid gap-3 lg:grid-cols-2">
                    <label className="block text-[12px] text-slate-500">Headers (Name: value, one per line)
                        <textarea rows={8} className={`${inputCls} mt-1 h-auto py-2 font-mono text-[12px]`} value={hdrs} onChange={e => setHdrs(e.target.value)} />
                    </label>
                    <label className="block text-[12px] text-slate-500">Body{binary ? " (binary: sent as recorded)" : ""}
                        <textarea rows={8} disabled={binary} className={`${inputCls} mt-1 h-auto py-2 font-mono text-[12px]`} value={binary ? pretty(c.req_body) : body} onChange={e => setBody(e.target.value)} />
                    </label>
                </div>
                <div className="mt-3 flex items-center justify-end gap-3">
                    {m !== "GET" && m !== "HEAD" && <span className="text-[12px] text-amber-600 dark:text-amber-300">{m} may change data on the target server.</span>}
                    <button type="button" className={primary} disabled={sending || !target.trim()} onClick={send}><FiSend /> {sending ? "Sending…" : "Send"}</button>
                </div>

                {res && (
                    <div className="mt-4 space-y-3 rounded-xl border border-slate-200 p-4 dark:border-white/10" role="status">
                        <div className="flex flex-wrap items-center gap-2 text-[12.5px]">
                            <span className="break-all font-mono text-slate-500">{res.sent.method} {res.sent.url}</span>
                            <span className="ml-auto flex items-center gap-2">
                                {res.status != null && <span className={`font-mono font-semibold ${statusCls(res.status)}`}>{res.status}</span>}
                                <span className="tabular-nums text-slate-500">{Math.round(res.durationMs)} ms</span>
                                {res.matches != null && <Pill tone={res.matches ? "good" : "warn"}>{res.matches ? "Same as recorded" : "Differs"}</Pill>}
                            </span>
                        </div>
                        {res.error && <p className="text-[13px] text-rose-600 dark:text-rose-300">{res.error}</p>}
                        {res.matches === false && <p className="text-[12.5px] text-amber-700 dark:text-amber-300">{res.comparison}</p>}
                        {res.droppedHeaders?.length ? <p className="text-[12px] text-slate-500">Not sent (refused by the HTTP client): {res.droppedHeaders.join(", ")}</p> : null}
                        {res.headers && (
                            <div className="grid gap-4 lg:grid-cols-2">
                                <Section title="Response headers">
                                    <Headers list={Object.entries(res.headers).flatMap(([n, vs]) => vs.map(v => [n, v] as [string, string]))} />
                                </Section>
                                <Section title={`Response body (${bytes(res.bodyBytes)})`}>
                                    <BodyView body={res.body ?? null} />
                                    {res.bodyTruncated && <p className="text-[11.5px] text-amber-600 dark:text-amber-300">Showing the first 1 MB.</p>}
                                </Section>
                            </div>
                        )}
                    </div>
                )}
                </div>}
            </div>
        </>
    );
}
