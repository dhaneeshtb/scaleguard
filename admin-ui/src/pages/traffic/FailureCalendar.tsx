import { useCallback, useEffect, useMemo, useState } from "react";
import axios from "axios";
import { FiCalendar, FiRefreshCw } from "react-icons/fi";
import { Card, Segmented, fmt } from "../../components/ui/controls";

/** One time slot of one server. Missing numbers mean nothing of that kind happened. */
interface Cell {
    slot: number; requests?: number; failures?: number; timeouts?: number; errors5xx?: number; p95?: number; avgMs?: number;
    checks?: number; checkFailures?: number; ejections?: number; checkMs?: number; lastReason?: string;
}
interface Server { server: string; groupId: string | null; address?: string; configured: boolean; backup?: boolean; enabled?: boolean; healthCheck?: boolean; cells: Cell[] }
interface Timeline { from: number; to: number; slotMs: number; slots: number; servers: Server[]; groups: { groupId: string; cells: { slot: number; unavailable: number }[] }[] }
type Range = "1" | "6" | "24" | "48" | "168";
type Metric = "failures" | "slowness";
const RANGES = [{ value: "1", label: "1h" }, { value: "6", label: "6h" }, { value: "24", label: "24h" }, { value: "48", label: "48h" }, { value: "168", label: "7d" }] as { value: Range; label: string }[];
const METRICS = [{ value: "failures", label: "Failures" }, { value: "slowness", label: "Slowness" }] as { value: Metric; label: string }[];

const bad = (c: Cell) => (c.failures || 0) + (c.checkFailures || 0);
const total = (c: Cell) => (c.requests || 0) + (c.checks || 0);
const median = (xs: number[]) => { if (!xs.length) return 0; const s = [...xs].sort((a, b) => a - b); return s[Math.floor(s.length / 2)]; };

/** Tailwind classes for a slot: grey = nothing happened, green = fine, amber → red = worse. */
function tone(c: Cell | undefined, metric: Metric, base: { p95: number; check: number }, unavailable: number): string {
    if (!c && !unavailable) return "bg-slate-100 dark:bg-white/[0.04]";
    if (metric === "failures") {
        const t = c ? total(c) : 0, rate = t ? (c ? bad(c) : 0) / t : 1;
        if (unavailable || (c?.ejections || 0) > 0) return rate >= 0.2 || unavailable ? "bg-rose-600" : "bg-orange-500";
        if (!c || !t) return "bg-slate-100 dark:bg-white/[0.04]";
        return rate === 0 ? "bg-emerald-400/50" : rate < 0.01 ? "bg-amber-300" : rate < 0.05 ? "bg-amber-500" : rate < 0.2 ? "bg-orange-500" : "bg-rose-600";
    }
    // slowness: this slot against the server's own usual, so a naturally slow API isn't always red
    const ratio = c?.p95 != null && base.p95 ? c.p95 / base.p95 : c?.checkMs != null && base.check ? c.checkMs / base.check : null;
    const abs = c?.p95 ?? c?.checkMs ?? 0;
    if (ratio == null) return "bg-slate-100 dark:bg-white/[0.04]";
    if (abs < 50 || ratio < 1.5) return "bg-emerald-400/50";
    return ratio < 3 ? "bg-amber-400" : ratio < 6 ? "bg-orange-500" : "bg-rose-600";
}

export default function FailureCalendar({ host, headers }: { host: string; headers: any }) {
    const [range, setRange] = useState<Range>("24");
    const [metric, setMetric] = useState<Metric>("failures");
    const [data, setData] = useState<Timeline | null>(null);
    const [error, setError] = useState<string | null>(null);
    const [loading, setLoading] = useState(false);
    const [focus, setFocus] = useState<{ server: string; slot: number } | null>(null);
    const [pinned, setPinned] = useState(false);

    const load = useCallback(async () => {
        setLoading(true);
        try {
            const r = await axios.get(`${host}/backends/timeline?scaleguard=true&hours=${range}`, { headers });
            setData(r.data); setError(null);
        } catch (e: any) { setError(e?.response?.data?.message || "Couldn't load the failure calendar."); } finally { setLoading(false); }
    }, [host, headers, range]);
    useEffect(() => { load(); const t = setInterval(load, 60_000); return () => clearInterval(t); }, [load]);
    useEffect(() => { setFocus(null); setPinned(false); }, [range]);

    const view = useMemo(() => {
        if (!data) return null;
        const unavailable: Record<string, Record<number, number>> = {};
        data.groups.forEach(g => { unavailable[g.groupId] = Object.fromEntries(g.cells.map(c => [c.slot, c.unavailable])); });
        const groups: Record<string, Server[]> = {};
        data.servers.forEach(s => { (groups[s.groupId || "—"] ||= []).push(s); });
        const rows = Object.entries(groups).map(([groupId, servers]) => ({
            groupId, unavailable: unavailable[groupId] || {},
            servers: servers.map(s => {
                const bySlot: Record<number, Cell> = Object.fromEntries(s.cells.map(c => [c.slot, c]));
                const sum = (k: keyof Cell) => s.cells.reduce((a, c) => a + (Number(c[k]) || 0), 0);
                const req = sum("requests"), fail = sum("failures"), checks = sum("checks"), checkFail = sum("checkFailures");
                return {
                    ...s, bySlot,
                    base: { p95: median(s.cells.filter(c => c.p95 != null && (c.requests || 0) > 0).map(c => c.p95!)), check: median(s.cells.filter(c => c.checkMs != null).map(c => c.checkMs!)) },
                    totals: { req, fail, checks, checkFail, ejections: sum("ejections"), uptime: checks ? (checks - checkFail) / checks : null },
                };
            }),
        }));
        // the worst moments across every server, for "when did it fail?"
        const worst = rows.flatMap(g => g.servers.flatMap(s => s.cells.filter(c => bad(c) > 0 || (c.ejections || 0) > 0).map(c => ({ server: s.server, c }))))
            .sort((a, b) => bad(b.c) + (b.c.ejections || 0) * 5 - bad(a.c) - (a.c.ejections || 0) * 5).slice(0, 6);
        return { rows, worst };
    }, [data]);

    const at = (slot: number) => data!.from + slot * data!.slotMs;
    const multiDay = data ? data.to - data.from > 24 * 3600_000 : false;
    const time = (ms: number) => new Date(ms).toLocaleString(undefined, multiDay ? { month: "short", day: "numeric", hour: "2-digit", minute: "2-digit" } : { hour: "2-digit", minute: "2-digit" });
    const slotLabel = (slot: number) => `${time(at(slot))} – ${new Date(at(slot + 1)).toLocaleTimeString(undefined, { hour: "2-digit", minute: "2-digit" })}`;
    const hover = (server: string, slot: number) => { if (!pinned) setFocus({ server, slot }); };
    const pick = (server: string, slot: number) => { setFocus({ server, slot }); setPinned(true); };

    const detail = useMemo(() => {
        if (!focus || !view) return null;
        for (const g of view.rows) for (const s of g.servers) if (s.server === focus.server) return { s, c: s.bySlot[focus.slot], unavailable: g.unavailable[focus.slot] || 0 };
        return null;
    }, [focus, view]);

    return (
        <Card icon={FiCalendar} title="Failure calendar"
            description="Every server, slot by slot: failed requests, slow responses, failed health checks and ejections. Hover a slot for details; click to keep it."
            right={<div className="flex flex-wrap items-center gap-2">
                <Segmented id="fc-metric" value={metric} options={METRICS} onChange={setMetric} size="sm" />
                <Segmented id="fc-range" value={range} options={RANGES} onChange={setRange} size="sm" />
                <button type="button" onClick={load} aria-label="Refresh" className="rounded-lg p-2 text-slate-500 hover:bg-slate-100 dark:hover:bg-white/5"><FiRefreshCw className={loading ? "animate-spin" : ""} /></button>
            </div>}>
            {error && <p className="text-[13px] text-rose-600 dark:text-rose-300">{error}</p>}
            {data && view && (
                <div>
                    {!view.rows.length && <p className="text-[12.5px] text-slate-500">No servers or traffic in this range.</p>}
                    <div className="space-y-4">
                        {view.rows.map(g => (
                            <div key={g.groupId}>
                                <p className="mb-1.5 text-[11px] font-semibold uppercase tracking-wider text-slate-500">{g.groupId}</p>
                                <div className="space-y-1">
                                    {Object.keys(g.unavailable).length > 0 && (
                                        <Row label={<span className="text-rose-600 dark:text-rose-300">No server available</span>} slots={data.slots}
                                            cls={i => g.unavailable[i] ? "bg-rose-600" : "bg-transparent"} focus={null}
                                            onHover={() => {}} onPick={() => {}}
                                            right={<span className="text-rose-600 dark:text-rose-300">{fmt(Object.values(g.unavailable).reduce((a, b) => a + b, 0))} refused</span>} />
                                    )}
                                    {g.servers.map(s => (
                                        <Row key={s.server} slots={data.slots}
                                            label={<span title={s.address || s.server} className={s.configured ? "" : "text-slate-400 line-through"}>
                                                {s.server}{s.backup ? <span className="ml-1 text-[10px] text-slate-500">backup</span> : null}{s.enabled === false ? <span className="ml-1 text-[10px] text-slate-500">off</span> : null}
                                            </span>}
                                            cls={i => tone(s.bySlot[i], metric, s.base, g.unavailable[i] || 0)}
                                            focus={focus?.server === s.server ? focus.slot : null}
                                            onHover={i => hover(s.server, i)} onPick={i => pick(s.server, i)}
                                            right={<span className={s.totals.fail + s.totals.checkFail + s.totals.ejections ? "text-rose-600 dark:text-rose-300" : "text-slate-500"}>
                                                {fmt(s.totals.fail)} failed / {fmt(s.totals.req)}{s.totals.uptime != null ? ` · ${(s.totals.uptime * 100).toFixed(s.totals.uptime === 1 ? 0 : 1)}% up` : ""}
                                            </span>} />
                                    ))}
                                </div>
                            </div>
                        ))}
                    </div>
                    <Axis from={data.from} slots={data.slots} slotMs={data.slotMs} time={time} />
                    <Legend metric={metric} />

                    <div className="mt-4 grid gap-4 lg:grid-cols-2">
                        <div className="rounded-xl border border-slate-200 p-3 text-[12.5px] dark:border-white/10" aria-live="polite">
                            {!detail ? <p className="text-slate-500">Hover a slot to see what happened then.</p> : (
                                <div>
                                    <div className="mb-2 flex items-center justify-between gap-2">
                                        <p className="font-semibold text-slate-900 dark:text-white"><span className="font-mono">{detail.s.server}</span> · {slotLabel(focus!.slot)}</p>
                                        {pinned && <button type="button" onClick={() => setPinned(false)} className="text-[11.5px] text-teal-600 hover:underline dark:text-teal-300">Unpin</button>}
                                    </div>
                                    <SlotFacts c={detail.c} unavailable={detail.unavailable} base={detail.s.base.p95} />
                                </div>
                            )}
                        </div>
                        <div className="rounded-xl border border-slate-200 p-3 text-[12.5px] dark:border-white/10">
                            <p className="mb-2 font-semibold text-slate-900 dark:text-white">Worst moments</p>
                            {!view.worst.length ? <p className="text-slate-500">No failures in this range.</p> : (
                                <ul className="space-y-1">
                                    {view.worst.map(w => (
                                        <li key={w.server + w.c.slot}>
                                            <button type="button" onClick={() => pick(w.server, w.c.slot)} className="flex w-full items-center gap-2 rounded-md px-1.5 py-1 text-left hover:bg-slate-50 dark:hover:bg-white/[0.04]">
                                                <span className="w-32 shrink-0 tabular-nums text-slate-500">{time(at(w.c.slot))}</span>
                                                <span className="min-w-0 flex-1 truncate font-mono text-slate-700 dark:text-slate-200">{w.server}</span>
                                                <span className="shrink-0 text-rose-600 dark:text-rose-300">
                                                    {[w.c.failures ? `${fmt(w.c.failures)} failed` : "", w.c.checkFailures ? `${fmt(w.c.checkFailures)} check${w.c.checkFailures === 1 ? "" : "s"} failed` : "", w.c.ejections ? `${w.c.ejections} ejected` : ""].filter(Boolean).join(" · ")}
                                                </span>
                                            </button>
                                        </li>
                                    ))}
                                </ul>
                            )}
                        </div>
                    </div>
                </div>
            )}
        </Card>
    );
}

function Row({ label, right, slots, cls, focus, onHover, onPick }: {
    label: React.ReactNode; right: React.ReactNode; slots: number; cls: (i: number) => string; focus: number | null;
    onHover: (i: number) => void; onPick: (i: number) => void;
}) {
    return (
        <div className="flex items-center gap-2">
            <div className="w-44 shrink-0 truncate font-mono text-[11.5px] text-slate-700 dark:text-slate-200">{label}</div>
            <div className="flex h-6 min-w-0 flex-1 gap-px" role="row">
                {Array.from({ length: slots }, (_, i) => (
                    <button key={i} type="button" aria-label={`slot ${i + 1}`} onMouseEnter={() => onHover(i)} onFocus={() => onHover(i)} onClick={() => onPick(i)}
                        className={`h-full min-w-[3px] flex-1 rounded-[2px] ${cls(i)} ${focus === i ? "ring-2 ring-slate-900 dark:ring-white" : ""}`} />
                ))}
            </div>
            <div className="hidden w-48 shrink-0 truncate text-right text-[11.5px] tabular-nums md:block">{right}</div>
        </div>
    );
}

function Axis({ from, slots, slotMs, time }: { from: number; slots: number; slotMs: number; time: (ms: number) => string }) {
    const marks = 6, step = Math.max(1, Math.round(slots / marks));
    return (
        <div className="mt-1 flex items-center gap-2">
            <div className="w-44 shrink-0" />
            <div className="relative h-4 min-w-0 flex-1 text-[10.5px] tabular-nums text-slate-500">
                {Array.from({ length: Math.ceil(slots / step) }, (_, k) => k * step).map(i => (
                    <span key={i} className="absolute -translate-x-1/2 whitespace-nowrap" style={{ left: `${(i / slots) * 100}%` }}>{time(from + i * slotMs)}</span>
                ))}
            </div>
            <div className="hidden w-48 shrink-0 md:block" />
        </div>
    );
}

function Legend({ metric }: { metric: Metric }) {
    const sw = (c: string, l: string) => <span className="flex items-center gap-1.5"><span className={`inline-block h-2.5 w-2.5 rounded-[2px] ${c}`} />{l}</span>;
    return (
        <div className="mt-3 flex flex-wrap gap-x-4 gap-y-1 text-[11px] text-slate-500">
            {sw("bg-slate-100 dark:bg-white/[0.08]", "No traffic or checks")}
            {sw("bg-emerald-400/50", metric === "failures" ? "No failures" : "Usual speed")}
            {metric === "failures" ? <>{sw("bg-amber-300", "Under 1% failed")}{sw("bg-amber-500", "1–5%")}{sw("bg-orange-500", "5–20% or ejected")}{sw("bg-rose-600", "20%+ or no server available")}</>
                : <>{sw("bg-amber-400", "1.5–3× slower than usual")}{sw("bg-orange-500", "3–6×")}{sw("bg-rose-600", "6× or more")}</>}
        </div>
    );
}

function SlotFacts({ c, unavailable, base }: { c: Cell | undefined; unavailable: number; base: number }) {
    if (!c && !unavailable) return <p className="text-slate-500">No requests and no health checks in this slot.</p>;
    const row = (k: string, v: React.ReactNode, bad?: boolean) => (
        <div className="flex justify-between gap-3"><dt className="text-slate-500">{k}</dt><dd className={`tabular-nums ${bad ? "font-semibold text-rose-600 dark:text-rose-300" : "text-slate-800 dark:text-slate-100"}`}>{v}</dd></div>
    );
    return (
        <dl className="space-y-1">
            {unavailable > 0 && row("Refused: no server available", fmt(unavailable), true)}
            {c?.requests != null && row("Requests", fmt(c.requests))}
            {c?.requests != null && row("Failed", `${fmt(c.failures || 0)}${c.requests ? ` (${(((c.failures || 0) / c.requests) * 100).toFixed(1)}%)` : ""}`, (c.failures || 0) > 0)}
            {!!c?.errors5xx && row("5xx responses", fmt(c.errors5xx), true)}
            {!!c?.timeouts && row("Timeouts", fmt(c.timeouts), true)}
            {c?.p95 != null && row("p95 / average", <>{c.p95} ms / {c.avgMs} ms{base ? <span className="text-slate-500"> (usual p95 {base} ms)</span> : null}</>, base > 0 && c.p95 >= 3 * base && c.p95 >= 50)}
            {c?.checks != null && row("Health checks", `${fmt(c.checks)}, ${fmt(c.checkFailures || 0)} failed`, (c.checkFailures || 0) > 0)}
            {c?.checkMs != null && row("Check response time", `${c.checkMs} ms`)}
            {!!c?.ejections && row("Taken out of rotation", `${c.ejections}×`, true)}
            {c?.lastReason && <p className="mt-2 break-words rounded-lg bg-rose-500/10 px-2 py-1.5 font-mono text-[11.5px] text-rose-700 dark:text-rose-300">{c.lastReason}</p>}
        </dl>
    );
}
