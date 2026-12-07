import { useCallback, useEffect, useMemo, useState } from "react";
import { Link } from "react-router-dom";
import axios from "axios";
import { useToast } from "@chakra-ui/react";
import { FiCopy, FiPause, FiPlay, FiRotateCcw, FiShield, FiSkipForward, FiTrash2 } from "react-icons/fi";
import { useAuth } from "../../contexts/AuthContext";
import { Card, PageHeader, Pill, Stat, ago, fmt } from "../../components/ui/controls";

interface Event { ts: number; method: string; uri: string; primaryStatus: number; mirrorStatus: number; result: string; error?: string }
interface Mirror {
    key: string; targetId: string; targetName: string; name: string; configured: boolean; url?: string; enabled?: boolean;
    durable?: boolean; transport?: "direct" | "embedded" | "kafka"; topic?: string; ledger?: boolean; ledgerSeq?: number; mode?: "async" | "sync" | "strict"; percent?: number; methods?: string; pattern?: string; onPrimary?: "success" | "accepted" | "any"; mirrorTarget?: string; mirrorTargetName?: string; maxAttempts?: number;
    paused: boolean; pending: number; lagMs: number; rejectedQueued: number; dead: number;
    sent: number; delivered: number; rejected: number; failed: number; mismatched: number; dropped: number; skipped: number; inFlight: number; clientFailures?: number;
    lastError: string | null; lastErrorMs: number; lastDeliveredMs: number; recent: Event[];
}
interface LedgerCheck { entries: number; intact: boolean; brokenAt?: string; headSeq: number; headHash: string | null; outcomes: Record<string, number>; diverged: number; inSync: boolean }
interface LedgerRow { seq: number; ts: number; method: string; uri: string; primaryStatus: number; mirrorStatus: number; outcome: string; prevHash: string; hash: string }
interface QueueRow { seq: number; ts_ms: number; method: string; uri: string; primary_status: number; state: string; attempts: number; mirror_status: number | null; last_error: string | null }

const btn = "inline-flex h-8 items-center gap-1.5 rounded-lg border border-slate-200 px-2.5 text-[12px] font-semibold text-slate-700 hover:border-teal-400/50 disabled:opacity-50 dark:border-white/10 dark:text-slate-200";
const errMsg = (e: any, d: string) => e?.response?.data?.message || d;
const dur = (ms: number) => (ms < 1000 ? "0 s" : ms < 60_000 ? `${Math.round(ms / 1000)} s` : ms < 3_600_000 ? `${Math.round(ms / 60_000)} min` : `${(ms / 3_600_000).toFixed(1)} h`);

function Num({ label, value, tone }: { label: string; value: React.ReactNode; tone?: string }) {
    return (
        <div className="min-w-0">
            <p className="text-[11px] text-slate-500">{label}</p>
            <p className={`font-mono text-[14px] font-semibold tabular-nums ${tone || "text-slate-800 dark:text-slate-100"}`}>{value}</p>
        </div>
    );
}

function MirrorCard({ m, act, api, headers }: { m: Mirror; act: (m: Mirror, action: string, q?: string, confirm?: string) => void; api: (p: string, q?: string) => string; headers: any }) {
    const [open, setOpen] = useState<"recent" | "rejected" | "dead" | "ledger" | null>(null);
    const [rows, setRows] = useState<QueueRow[]>([]);
    const [ledger, setLedger] = useState<{ verify: LedgerCheck; entries: LedgerRow[] } | null>(null);
    const [ledgerErr, setLedgerErr] = useState<string | null>(null);
    const verify = useCallback(() => {
        setLedgerErr(null);
        // verifying reads the whole chain: on opening the tab and on request only, not on every refresh
        axios.get(api(`/mirrors/${encodeURIComponent(m.key)}/ledger`, "&last=50"), { headers })
            .then(r => setLedger(r.data)).catch(e => setLedgerErr(errMsg(e, "Couldn't read the ledger.")));
    }, [api, headers, m.key]);
    useEffect(() => { if (open === "ledger") verify(); }, [open, verify]);
    useEffect(() => {
        if (open !== "rejected" && open !== "dead") return;
        axios.get(api(`/mirrors/${encodeURIComponent(m.key)}/queue`, `&state=${open}&limit=100`), { headers })
            .then(r => setRows(Array.isArray(r.data) ? r.data : [])).catch(() => setRows([]));
    }, [open, m.key, m.dead, m.rejectedQueued, api, headers]);

    const stuck = m.durable && m.pending > 0 && !m.paused && m.lastError && Date.now() - m.lastErrorMs < 60_000;
    const lagTone = m.lagMs > 60_000 ? "text-amber-600 dark:text-amber-300" : undefined;
    return (
        <Card className="mb-4">
            <div className="flex flex-wrap items-start justify-between gap-3">
                <div className="min-w-0">
                    <div className="flex flex-wrap items-center gap-2">
                        <h3 className="text-[15px] font-semibold text-slate-900 dark:text-white">{m.name}</h3>
                        {!m.configured ? <Pill tone="warn">Removed from target</Pill>
                            : m.enabled === false ? <Pill tone="muted">Disabled</Pill>
                            : m.paused ? <Pill tone="warn">Paused</Pill>
                            : stuck ? <Pill tone="bad">Retrying</Pill>
                            : <Pill tone="good">● Mirroring</Pill>}
                        {m.configured && m.onPrimary === "success" && <Pill tone="info">Primary 2xx only</Pill>}
                        {m.configured && <Pill tone={m.mode === "strict" ? "warn" : "info"}>{m.mode === "strict" ? "Strict: client waits, fails with it" : m.mode === "sync" ? "Sync: client waits" : "Async"}</Pill>}
                        {m.configured && <Pill tone="info">{m.transport === "kafka" ? `Kafka · ${m.topic}` : m.transport === "embedded" ? "Embedded queue, in order" : "Fire and forget"}</Pill>}
                        {m.ledger && <Pill tone="info">Ledger #{fmt(m.ledgerSeq ?? 0)}</Pill>}
                    </div>
                    <p className="mt-1 truncate font-mono text-[12px] text-slate-500">
                        {m.targetName} → {m.mirrorTargetName ? <>target {m.mirrorTargetName}</> : m.url || "?"}
                        {m.configured && <> · {m.methods || "all methods"} · {m.pattern || "all paths"}{m.percent !== 100 ? ` · ${m.percent}%` : ""}</>}
                    </p>
                </div>
                <div className="flex flex-wrap gap-1.5">
                    {m.paused
                        ? <button type="button" className={btn} onClick={() => act(m, "resume")}><FiPlay /> Resume</button>
                        : <button type="button" className={btn} onClick={() => act(m, "pause", "", m.durable ? undefined : `"${m.name}" is fire and forget: copies are dropped, not stored, while it's paused. Pause anyway?`)}><FiPause /> Pause</button>}
                    {m.durable && m.pending > 0 && (
                        <button type="button" className={btn} title="Set the oldest waiting copy aside as dead so the rest can go"
                            onClick={() => act(m, "skip", "", "Set the oldest waiting copy aside as dead and go on with the next one?")}><FiSkipForward /> Skip head</button>
                    )}
                    {m.rejectedQueued + m.dead > 0 && (
                        <button type="button" className={btn} onClick={() => act(m, "retry")}><FiRotateCcw /> Retry {fmt(m.rejectedQueued + m.dead)}</button>
                    )}
                    {m.pending + m.rejectedQueued + m.dead > 0 && (
                        <button type="button" className={btn}
                            onClick={() => act(m, "purge", "", `Delete all ${fmt(m.pending + m.rejectedQueued + m.dead)} stored copies for "${m.name}"? Waiting copies will never reach the mirror. This can't be undone.`)}><FiTrash2 /> Purge</button>
                    )}
                </div>
            </div>

            <div className="mt-4 grid grid-cols-3 gap-3 sm:grid-cols-5 lg:grid-cols-10">
                {m.durable || m.pending > 0 ? <Num label="Waiting" value={fmt(m.pending)} tone={m.pending > 0 ? "text-sky-600 dark:text-sky-300" : undefined} /> : <Num label="In flight" value={fmt(m.inFlight)} />}
                <Num label="Behind by" value={m.pending > 0 ? dur(m.lagMs) : "—"} tone={lagTone} />
                <Num label="Delivered" value={fmt(m.delivered)} tone="text-emerald-600 dark:text-emerald-300" />
                <Num label="Rejected (4xx)" value={fmt(m.rejected)} tone={m.rejected ? "text-amber-600 dark:text-amber-300" : undefined} />
                <Num label="Failed tries" value={fmt(m.failed)} tone={m.failed ? "text-rose-600 dark:text-rose-300" : undefined} />
                <Num label="Differs from primary" value={fmt(m.mismatched)} tone={m.mismatched ? "text-amber-600 dark:text-amber-300" : undefined} />
                <Num label="Dead" value={fmt(m.dead)} tone={m.dead ? "text-rose-600 dark:text-rose-300" : undefined} />
                <Num label="Dropped" value={fmt(m.dropped)} tone={m.dropped ? "text-rose-600 dark:text-rose-300" : undefined} />
                {m.mode === "strict" && <Num label="Client requests failed" value={fmt(m.clientFailures ?? 0)} tone={m.clientFailures ? "text-rose-600 dark:text-rose-300" : undefined} />}
                <Num label="Last delivered" value={m.lastDeliveredMs ? ago(m.lastDeliveredMs) : "—"} />
            </div>

            {m.lastError && (
                <p className="mt-3 rounded-lg bg-rose-500/[0.06] px-3 py-2 font-mono text-[12px] text-rose-700 dark:text-rose-300">
                    {m.lastError} <span className="text-slate-500">· {ago(m.lastErrorMs)}</span>
                </p>
            )}

            <div className="mt-3 flex flex-wrap gap-1.5">
                {(["recent", "rejected", "dead", "ledger"] as const).map(k => {
                    const n = k === "recent" ? m.recent.length : k === "rejected" ? m.rejectedQueued : k === "dead" ? m.dead : 1;
                    if (k === "ledger" ? !m.ledger : k !== "recent" && !n) return null;
                    return (
                        <button key={k} type="button" onClick={() => setOpen(o => (o === k ? null : k))}
                            className={`rounded-lg px-2.5 py-1 text-[12px] font-semibold ${open === k ? "bg-teal-500/15 text-teal-700 dark:text-teal-300" : "text-slate-500 hover:bg-slate-500/10"}`}>
                            {k === "recent" ? `Recent problems (${n})` : k === "rejected" ? `Rejected copies (${fmt(n)})` : k === "dead" ? `Dead copies (${fmt(n)})` : "Ledger"}
                        </button>
                    );
                })}
            </div>

            {open === "recent" && (
                <ul className="mt-2">
                    {m.recent.length === 0 && <li className="py-2 text-[12.5px] text-slate-500">Nothing yet: every copy got the same kind of answer as the primary.</li>}
                    {m.recent.map((e, i) => (
                        <li key={i} className="flex items-center gap-3 border-b border-slate-100 py-1.5 last:border-0 dark:border-white/[0.05]">
                            <Pill tone={e.result === "mismatch" || e.result === "rejected" ? "warn" : "bad"}>{e.result}</Pill>
                            <span className="w-14 shrink-0 font-mono text-[11.5px] font-semibold text-slate-500">{e.method}</span>
                            <span className="min-w-0 flex-1 truncate font-mono text-[12px] text-slate-800 dark:text-slate-200" title={e.error || ""}>{e.uri}{e.error ? ` — ${e.error}` : ""}</span>
                            <span className="shrink-0 font-mono text-[12px] tabular-nums text-slate-500">{e.primaryStatus} / {e.mirrorStatus || "—"}</span>
                            <span className="w-16 shrink-0 text-right text-[11.5px] text-slate-400">{ago(e.ts)}</span>
                        </li>
                    ))}
                </ul>
            )}
            {open === "ledger" && (
                <div className="mt-2">
                    {ledgerErr && <p className="text-[12.5px] text-rose-600 dark:text-rose-300">{ledgerErr}</p>}
                    {ledger && (
                        <>
                            <div className="flex flex-wrap items-center gap-2 rounded-xl bg-slate-500/[0.06] px-3 py-2.5">
                                {ledger.verify.intact ? <Pill tone="good">Chain intact</Pill> : <Pill tone="bad">Chain broken: {ledger.verify.brokenAt}</Pill>}
                                {ledger.verify.inSync ? <Pill tone="good">Both systems in sync</Pill>
                                    : <Pill tone="warn">{ledger.verify.diverged ? `${fmt(ledger.verify.diverged)} diverged` : `${fmt(ledger.verify.outcomes.pending ?? 0)} not delivered yet`}</Pill>}
                                <span className="text-[12px] text-slate-500">
                                    {fmt(ledger.verify.entries)} entries · {Object.entries(ledger.verify.outcomes).map(([k, v]) => `${fmt(v)} ${k}`).join(" · ")}
                                </span>
                                <span className="min-w-0 truncate font-mono text-[11.5px] text-slate-500" title={ledger.verify.headHash || ""}>head #{ledger.verify.headSeq} {ledger.verify.headHash?.slice(0, 16)}…</span>
                                <button type="button" className={`${btn} ml-auto`} onClick={verify}><FiShield /> Verify again</button>
                            </div>
                            <ul className="mt-2">
                                {ledger.entries.slice().reverse().map(e => (
                                    <li key={e.seq} className="flex items-center gap-3 border-b border-slate-100 py-1.5 last:border-0 dark:border-white/[0.05]">
                                        <span className="w-12 shrink-0 font-mono text-[11.5px] tabular-nums text-slate-400">#{e.seq}</span>
                                        <Pill tone={e.outcome === "delivered" ? "good" : e.outcome === "pending" ? "info" : "warn"}>{e.outcome}</Pill>
                                        <span className="w-14 shrink-0 font-mono text-[11.5px] font-semibold text-slate-500">{e.method}</span>
                                        <span className="min-w-0 flex-1 truncate font-mono text-[12px] text-slate-800 dark:text-slate-200">{e.uri}</span>
                                        <span className="shrink-0 font-mono text-[11px] text-slate-400" title={`hash ${e.hash}\nprev ${e.prevHash}`}>{e.hash.slice(0, 10)}…</span>
                                        <span className="shrink-0 font-mono text-[12px] tabular-nums text-slate-500">{e.primaryStatus} / {e.mirrorStatus || "—"}</span>
                                    </li>
                                ))}
                            </ul>
                        </>
                    )}
                </div>
            )}
            {(open === "rejected" || open === "dead") && (
                <ul className="mt-2">
                    {rows.map(r => (
                        <li key={r.seq} className="flex items-center gap-3 border-b border-slate-100 py-1.5 last:border-0 dark:border-white/[0.05]">
                            <span className="w-12 shrink-0 font-mono text-[11.5px] tabular-nums text-slate-400">#{r.seq}</span>
                            <span className="w-14 shrink-0 font-mono text-[11.5px] font-semibold text-slate-500">{r.method}</span>
                            <span className="min-w-0 flex-1 truncate font-mono text-[12px] text-slate-800 dark:text-slate-200" title={r.last_error || ""}>{r.uri}{r.last_error ? ` — ${r.last_error}` : ""}</span>
                            <span className="shrink-0 font-mono text-[12px] tabular-nums text-slate-500">{r.primary_status} / {r.mirror_status || "—"} · {r.attempts}×</span>
                            <span className="w-16 shrink-0 text-right text-[11.5px] text-slate-400">{ago(r.ts_ms)}</span>
                        </li>
                    ))}
                </ul>
            )}
        </Card>
    );
}

export default function Mirrors() {
    const { auth } = useAuth() as any;
    const toast = useToast();
    const headers = useMemo(() => ({ Authorization: auth.data.token }), [auth]);
    const host = auth.data.host;
    const api = useCallback((p: string, q = "") => `${host}/traffic${p}?scaleguard=true${q}`, [host]);
    const [mirrors, setMirrors] = useState<Mirror[] | null>(null);
    const [storage, setStorage] = useState(true);
    const [loadError, setLoadError] = useState<string | null>(null);

    const load = useCallback(async () => {
        try {
            const r = await axios.get(api("/mirrors"), { headers });
            setMirrors(r.data?.mirrors || []);
            setStorage(r.data?.stats?.durableStorage !== false);
            setLoadError(null);
        } catch (e: any) {
            setLoadError(e?.response?.status === 404 ? "This ScaleGuard server doesn't support mirroring yet. Update the server to the latest build." : errMsg(e, "Couldn't load mirrors."));
        }
    }, [api, headers]);
    useEffect(() => { load(); const t = setInterval(load, 2000); return () => clearInterval(t); }, [load]);

    const act = async (m: Mirror, action: string, q = "", confirm?: string) => {
        if (confirm && !window.confirm(confirm)) return;
        try {
            const r = await axios.post(api(`/mirrors/${encodeURIComponent(m.key)}/${action}`, q), "", { headers });
            const n = r.data?.requeued ?? r.data?.deleted ?? r.data?.skipped;
            toast({ title: { pause: "Paused", resume: "Resumed", retry: `${fmt(n)} copies queued again`, skip: "Skipped the oldest copy", purge: `${fmt(n)} copies deleted` }[action] || "Done", status: "success", duration: 2200, position: "top-right" });
            load();
        } catch (e: any) {
            toast({ title: "Couldn't do that", description: errMsg(e, "The server refused."), status: "error", duration: 5000, isClosable: true, position: "top-right" });
        }
    };

    const sum = (k: keyof Mirror) => (mirrors || []).reduce((n, m) => n + (Number(m[k]) || 0), 0);
    const maxLag = Math.max(0, ...(mirrors || []).map(m => m.lagMs));

    return (
        <div className="mx-auto max-w-6xl">
            <PageHeader icon={FiCopy} eyebrow="Traffic" title="Mirroring"
                description="Copies of live requests sent to other systems to keep them in sync, like Envoy's request mirroring. Durable mirrors store every copy and deliver in order, so a system that's down or paused catches up later. Add mirrors on a target, under Mirroring." />

            {loadError && <Card className="mb-5"><p className="text-[13px] text-rose-600 dark:text-rose-300">{loadError}</p></Card>}
            {!storage && <Card className="mb-5"><p className="text-[13px] text-amber-700 dark:text-amber-300">Analytics storage (DuckDB) isn't available on this node, so durable mirrors drop their copies. Fire-and-forget mirrors still work.</p></Card>}

            <div className="mb-5 grid grid-cols-2 gap-3 md:grid-cols-4">
                <Stat label="Mirrors" value={fmt(mirrors?.length ?? 0)} />
                <Stat label="Waiting to deliver" value={fmt(sum("pending"))} tone={sum("pending") ? "warn" : undefined} />
                <Stat label="Furthest behind" value={maxLag ? dur(maxLag) : "Caught up"} tone={maxLag > 60_000 ? "warn" : maxLag ? undefined : "good"} />
                <Stat label="Delivered (since start)" value={fmt(sum("delivered"))} tone="good" />
            </div>

            {mirrors && mirrors.length === 0 && (
                <Card>
                    <p className="text-[13px] text-slate-600 dark:text-slate-300">No mirrors yet. Open a target system from the <Link to="/home" className="font-semibold text-teal-600 hover:underline dark:text-teal-300">Overview</Link>, and add one under <span className="font-semibold">Mirroring</span>.</p>
                </Card>
            )}
            {(mirrors || []).map(m => <MirrorCard key={m.key} m={m} act={act} api={api} headers={headers} />)}
            <p className="mt-2 text-[12px] text-slate-500">Counts are for this node since it started; waiting, rejected and dead copies are stored and survive restarts.</p>
        </div>
    );
}
