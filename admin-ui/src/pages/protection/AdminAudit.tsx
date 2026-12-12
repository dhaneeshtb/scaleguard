import { useCallback, useEffect, useMemo, useState } from "react";
import axios from "axios";
import { FiCheck, FiRefreshCw, FiUserCheck, FiX } from "react-icons/fi";
import { useAuth } from "../../contexts/AuthContext";
import { Card, PageHeader, Pill, Segmented, ago, fmt, inputCls } from "../../components/ui/controls";
import { Kpi } from "../traffic/Analytics";
import { BlockMenu, placeOf, useAcl } from "./blocking";

/* Audit history of admin console sign-ins (GET /audit): who signed in, failed attempts, from where and with what. */

type Range = "24h" | "7d" | "30d" | "90d" | "all";
const RANGES: { value: Range; label: string }[] = (["24h", "7d", "30d", "90d", "all"] as Range[]).map(r => ({ value: r, label: r === "all" ? "All" : r }));
type Outcome = "" | "success" | "failure";
const OUTCOMES: { value: Outcome; label: string }[] = [{ value: "", label: "All" }, { value: "success", label: "Signed in" }, { value: "failure", label: "Failed" }];

/** "Chrome 131 on macOS" from a user agent; the full string is in the tooltip. */
export function browserOf(ua?: string) {
    if (!ua) return "";
    const b = /Edg\/(\d+)/.exec(ua) ? `Edge ${/Edg\/(\d+)/.exec(ua)![1]}`
        : /Firefox\/(\d+)/.exec(ua) ? `Firefox ${/Firefox\/(\d+)/.exec(ua)![1]}`
            : /Chrome\/(\d+)/.exec(ua) ? `Chrome ${/Chrome\/(\d+)/.exec(ua)![1]}`
                : /Version\/(\d+).*Safari/.exec(ua) ? `Safari ${/Version\/(\d+).*Safari/.exec(ua)![1]}`
                    : ua.split(/[ /]/)[0];
    const os = /Windows/.test(ua) ? "Windows" : /iPhone|iPad/.test(ua) ? "iOS" : /Mac OS X|Macintosh/.test(ua) ? "macOS" : /Android/.test(ua) ? "Android" : /Linux/.test(ua) ? "Linux" : "";
    return os ? `${b} on ${os}` : b;
}

export default function AdminAudit() {
    const { auth } = useAuth() as any;
    const headers = useMemo(() => ({ Authorization: auth.data.token }), [auth]);
    const host = auth.data.host;
    const acl = useAcl();
    const [range, setRange] = useState<Range>("30d");
    const [outcome, setOutcome] = useState<Outcome>("");
    const [q, setQ] = useState("");
    const [data, setData] = useState<any>(null);
    const [error, setError] = useState("");

    const load = useCallback(() => {
        axios.get(`${host}/audit?scaleguard=true&range=${range}&outcome=${outcome}&q=${encodeURIComponent(q.trim())}&limit=500`, { headers })
            .then(r => { setData(r.data); setError(""); })
            .catch(e => setError(e?.response?.data?.message || "Couldn't load the audit history."));
    }, [host, headers, range, outcome, q]);
    useEffect(() => { const t = setTimeout(load, 250); return () => clearTimeout(t); }, [load]);

    const rows: any[] = data?.rows || [];
    const failedIps = new Set(rows.filter(r => !r.ok).map(r => r.ip)).size;
    const last = rows.find(r => r.ok);

    return (
        <div className="mx-auto max-w-7xl pb-16">
            <PageHeader icon={FiUserCheck} eyebrow="Protect" title="Admin sign-ins"
                description={`Every sign-in to this console, successful or not: who, when, from which IP and browser, and on which node. Kept ${data?.keepDays ?? 365} days. Passwords are never recorded.`}
                actions={<div className="flex items-center gap-2">
                    <Segmented id="audit-range" size="sm" value={range} onChange={setRange} options={RANGES} />
                    <button aria-label="Refresh" onClick={load} className="rounded-lg p-2 text-slate-500 hover:bg-slate-100 dark:hover:bg-white/5"><FiRefreshCw /></button>
                </div>} />

            <div className="mb-5 grid gap-4 sm:grid-cols-2 lg:grid-cols-4">
                <Kpi label="Successful sign-ins" value={fmt(data?.success ?? 0)} sub={range === "all" ? "all time" : `last ${range}`} />
                <Kpi label="Failed attempts" value={fmt(data?.failure ?? 0)} sub={range === "all" ? "all time" : `last ${range}`} tone={data?.failure ? "bad" : undefined} />
                <Kpi label="IPs with failures" value={fmt(failedIps)} sub="in the rows shown" tone={failedIps ? "warn" : undefined} />
                <Kpi label="Last sign-in" value={last ? ago(last.ts) : "–"} sub={last ? `${last.user} from ${last.ip}` : undefined} />
            </div>

            <Card icon={FiUserCheck} title={`History${rows.length ? ` (${rows.length}${rows.length >= 500 ? "+" : ""})` : ""}`} description="Newest first. Block an IP that keeps failing from its row."
                right={<div className="flex items-center gap-2">
                    <Segmented id="audit-outcome" size="sm" value={outcome} onChange={setOutcome} options={OUTCOMES} />
                    <input aria-label="Find in history" placeholder="User, IP, browser or node…" value={q} onChange={e => setQ(e.target.value)} className={`${inputCls} h-9 !w-56`} />
                </div>}>
                {error ? <p className="text-[13px] text-rose-600 dark:text-rose-300">{error}</p>
                    : !data ? <p className="text-[13px] text-slate-500">Loading…</p>
                        : !rows.length ? <p className="text-[13px] text-slate-500">No sign-ins {q || outcome ? "match these filters" : "in this period"}.</p>
                            : <div className="-mx-2 overflow-x-auto">
                                <table className="w-full min-w-[860px] text-[12.5px]">
                                    <thead><tr className="text-left text-[11.5px] text-slate-500 dark:text-slate-400">{["When", "Result", "User", "IP", "Location", "Browser", "Node", ""].map(h => <th key={h} className="px-2 pb-2 font-medium">{h}</th>)}</tr></thead>
                                    <tbody>
                                        {rows.map((r, i) => (
                                            <tr key={i} className="border-t border-slate-100 dark:border-white/[0.05]">
                                                <td className="whitespace-nowrap px-2 py-2" title={new Date(r.ts).toLocaleString()}>{new Date(r.ts).toLocaleString()}<span className="ml-1 text-[11.5px] text-slate-400">· {ago(r.ts)}</span></td>
                                                <td className="px-2 py-2">{r.ok ? <Pill tone="good"><FiCheck className="mr-1 inline" aria-hidden />Signed in</Pill>
                                                    : <span><Pill tone="bad"><FiX className="mr-1 inline" aria-hidden />Failed</Pill>{r.reason && <span className="ml-2 text-[11.5px] text-slate-500">{r.reason}</span>}</span>}</td>
                                                <td className="px-2 py-2 font-medium">{r.user || <span className="text-slate-400">–</span>}</td>
                                                <td className="px-2 py-2 font-mono">{r.ip}</td>
                                                <td className="px-2 py-2">{placeOf(r) || <span className="text-slate-400">–</span>}{r.org && <div className="text-[11.5px] text-slate-400">{r.org}</div>}</td>
                                                <td className="max-w-[200px] truncate px-2 py-2" title={r.userAgent}>{browserOf(r.userAgent) || <span className="text-slate-400">–</span>}</td>
                                                <td className="px-2 py-2 text-slate-500">{r.node || "–"}</td>
                                                <td className="px-2 py-2 text-right">{!r.ok && r.ip && <BlockMenu ip={r.ip} acl={acl} />}</td>
                                            </tr>
                                        ))}
                                    </tbody>
                                </table>
                            </div>}
            </Card>
            {acl.dialog}
        </div>
    );
}
