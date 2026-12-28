import { useCallback, useEffect, useMemo, useState } from "react";
import axios from "axios";
import { FiActivity, FiAlertTriangle, FiDownload, FiHeart, FiRotateCcw, FiServer, FiSliders, FiZap } from "react-icons/fi";
import { useAuth } from "../../contexts/AuthContext";
import { Card, Field, PageHeader, Pill, SaveBar, ToggleRow, ago, fmt, inputCls } from "../../components/ui/controls";
import FailureCalendar from "./FailureCalendar";
import { useToast } from "../../components/ui/kit";

interface Settings {
    enabled: boolean;
    consecutiveFailures: number;
    baseEjectionSeconds: number;
    maxEjectionSeconds: number;
    failureStatuses: string;
    activeIntervalSeconds?: number;
}
interface Host {
    id: string; groupId: string; address: string; healthUrl: string | null; targets: string[];
    state: "healthy" | "probing" | "ejected" | "down"; activeCheck: "none" | "passing" | "failing";
    ejectedForSeconds: number; ejections: number; totalEjections: number; consecutiveFailures: number;
    requests: number; failures: number; lastFailure: string | null; lastFailureAt: number | null; activeConnections: number;
    load?: number | null; cpu?: number | null; memory?: number | null; gcPause?: number | null; lockWait?: number | null; javaAgent?: boolean;
}
interface Circuit {
    targetId: string; name: string; state: "closed" | "open" | "half_open"; requests: number; failures: number; errorPercent: number;
    retryInSeconds: number; opens: number; shortCircuited: number; serveLastGood: boolean;
    settings: { errorPercent: number; minRequests: number; windowSeconds: number; openSeconds: number };
}
interface View { settings: Settings; summary: { hosts: number; ejected: number; down: number }; hosts: Host[]; circuits?: Circuit[] }

const CIRCUIT: Record<Circuit["state"], { tone: "good" | "bad" | "warn"; label: string }> = {
    closed: { tone: "good", label: "Closed" },
    open: { tone: "bad", label: "Open" },
    half_open: { tone: "warn", label: "Trying" },
};

const editable = (s: Settings) => ({
    enabled: s.enabled, consecutiveFailures: s.consecutiveFailures, baseEjectionSeconds: s.baseEjectionSeconds,
    maxEjectionSeconds: s.maxEjectionSeconds, failureStatuses: s.failureStatuses,
});

const STATE: Record<Host["state"], { tone: "good" | "bad" | "warn" | "info"; label: string; help: string }> = {
    healthy: { tone: "good", label: "Healthy", help: "In rotation" },
    probing: { tone: "info", label: "Recovering", help: "Back in rotation after an ejection; one more failure ejects it again for longer" },
    ejected: { tone: "warn", label: "Ejected", help: "Out of rotation after failing real requests" },
    down: { tone: "bad", label: "Down", help: "Failing its health-check URL" },
};

/** What the server's own load report says, leaving out what it didn't send and what is fine. */
const loadParts = (h: Host) => [
    h.cpu != null && `CPU ${h.cpu}%`,
    h.memory != null && `memory ${h.memory}%`,
    !!h.gcPause && `garbage collection pauses ${h.gcPause}%`,
    !!h.lockWait && `${h.lockWait} thread${h.lockWait === 1 ? "" : "s"} waiting for locks`,
].filter(Boolean).join(", ");

/** Records a Java profile of one server and downloads it. The server's own administrator has to allow it there. */
function ProfileForm({ server, url, headers, onClose }: { server: Host; url: string; headers: object; onClose: () => void }) {
    const [f, setF] = useState({ port: "9911", secret: "", seconds: 30 });
    const [state, setState] = useState<{ busy?: boolean; error?: string; done?: boolean }>({});
    const record = async () => {
        setState({ busy: true });
        try {
            const r = await axios.post(`${url}/backends/${encodeURIComponent(server.id)}/profile?scaleguard=true`, { ...f, port: Number(f.port) || 0 }, { headers, responseType: "blob" });
            const a = document.createElement("a");
            a.href = URL.createObjectURL(r.data);
            a.download = `${server.address.replace(/^\w+:\/\//, "").replace(/[^\w.-]/g, "-")}-${new Date().toISOString().slice(0, 19).replace(/:/g, "")}.jfr`;
            a.click();
            setTimeout(() => URL.revokeObjectURL(a.href), 10_000);
            setState({ done: true });
        } catch (e: any) {
            let message = "Couldn't record the profile.";
            try { message = JSON.parse(await e.response.data.text()).message || message; } catch { /* no answer */ }
            setState({ error: message });
        }
    };
    return (
        <form onSubmit={e => { e.preventDefault(); record(); }} className="mt-3 space-y-3 rounded-xl border border-slate-200 p-4 dark:border-white/10">
            <p className="text-xs text-slate-500 dark:text-slate-400">
                Records what this Java server spends its time on, as a file for JDK Mission Control or your IDE. It works once the ScaleGuard agent on that server is started with <span className="font-mono">=profile=9911</span> and a secret.
                The file can contain class names, file paths and SQL, so share it with care.
            </p>
            <div className="grid gap-3 sm:grid-cols-3">
                <Field label="Agent's port" htmlFor={`pr-port-${server.id}`}><input id={`pr-port-${server.id}`} inputMode="numeric" className={`${inputCls} font-mono`} value={f.port} onChange={e => setF({ ...f, port: e.target.value.replace(/\D/g, "") })} /></Field>
                <Field label="Secret set on that server" htmlFor={`pr-secret-${server.id}`}><input id={`pr-secret-${server.id}`} type="password" autoComplete="off" required className={`${inputCls} font-mono`} value={f.secret} onChange={e => setF({ ...f, secret: e.target.value })} /></Field>
                <Field label="Length" htmlFor={`pr-len-${server.id}`}><select id={`pr-len-${server.id}`} className={inputCls} value={f.seconds} onChange={e => setF({ ...f, seconds: Number(e.target.value) })}>{[10, 30, 60].map(s => <option key={s} value={s}>{s} seconds</option>)}</select></Field>
            </div>
            <div className="flex flex-wrap items-center gap-3">
                <button type="submit" disabled={state.busy} className="inline-flex h-9 items-center gap-2 rounded-xl border border-slate-200 px-3 text-sm font-medium text-slate-700 hover:bg-slate-100 disabled:opacity-60 dark:border-white/10 dark:text-slate-200 dark:hover:bg-white/5">
                    <FiDownload aria-hidden /> {state.busy ? `Recording for ${f.seconds} seconds…` : "Record and download"}
                </button>
                <button type="button" onClick={onClose} className="h-9 rounded-xl px-3 text-sm text-slate-500 hover:bg-slate-100 dark:text-slate-400 dark:hover:bg-white/5">Close</button>
                <span role="status" className={`min-w-0 text-xs ${state.error ? "text-rose-600 dark:text-rose-300" : "text-slate-500 dark:text-slate-400"}`}>{state.error || (state.done && "Downloaded.")}</span>
            </div>
        </form>
    );
}

export default function BackendHealth() {
    const { auth } = useAuth() as any;
    const toast = useToast();
    const headers = useMemo(() => ({ Authorization: auth.data.token }), [auth]);
    const host = auth.data.host;

    const [view, setView] = useState<View | null>(null);
    const [draft, setDraft] = useState<ReturnType<typeof editable> | null>(null);
    const [saving, setSaving] = useState(false);
    const [error, setError] = useState<string | null>(null);
    const [loadError, setLoadError] = useState<string | null>(null);
    const [profiling, setProfiling] = useState<string | null>(null);

    const load = useCallback(async (resetDraft: boolean) => {
        try {
            const r = await axios.get(`${host}/backends?scaleguard=true`, { headers });
            setView(r.data);
            setLoadError(null);
            if (resetDraft) setDraft(editable(r.data.settings));
        } catch (e: any) {
            setLoadError(e?.response?.status === 404 ? "This ScaleGuard server doesn't support backend health settings yet. Update the server to the latest build." : "Couldn't load backend health.");
        }
    }, [host, headers]);

    useEffect(() => { load(true); }, [load]);
    useEffect(() => {
        const t = setInterval(() => load(false), 3000);
        return () => clearInterval(t);
    }, [load]);

    const dirty = !!draft && !!view && JSON.stringify(draft) !== JSON.stringify(editable(view.settings));

    const save = async () => {
        if (!draft) return;
        setSaving(true); setError(null);
        try {
            const r = await axios.post(`${host}/backends/settings?scaleguard=true`, draft, { headers });
            setView(r.data); setDraft(editable(r.data.settings));
            toast({ title: "Health settings saved", description: "Applied immediately.", status: "success", duration: 2500, position: "top-right" });
        } catch (e: any) {
            setError(e?.response?.data?.message || "Couldn't save the settings.");
        } finally { setSaving(false); }
    };

    const reset = async (h: Host) => {
        try {
            const r = await axios.post(`${host}/backends/${encodeURIComponent(h.id)}/reset?scaleguard=true`, {}, { headers });
            setView(r.data);
            toast({ title: `${h.address} is back in rotation`, status: "success", duration: 2200, position: "top-right" });
        } catch (e: any) {
            toast({ title: "Couldn't restore the host", description: e?.response?.data?.message, status: "error", duration: 4000, position: "top-right" });
        }
    };

    const closeCircuit = async (c: Circuit) => {
        try {
            const r = await axios.post(`${host}/backends/circuits/${encodeURIComponent(c.targetId)}/reset?scaleguard=true`, {}, { headers });
            setView(r.data);
            toast({ title: `Circuit for ${c.name} closed`, status: "success", duration: 2200, position: "top-right" });
        } catch (e: any) {
            toast({ title: "Couldn't close the circuit", description: e?.response?.data?.message, status: "error", duration: 4000, position: "top-right" });
        }
    };

    if (loadError) return <div className="sg-card mx-auto max-w-xl p-5 text-center"><FiAlertTriangle className="mx-auto mb-4 text-xl text-amber-500" /><p className="text-base text-slate-700 dark:text-slate-200">{loadError}</p></div>;
    if (!view || !draft) return <div className="space-y-4">{[0, 1, 2].map(i => <div key={i} className="sg-card h-40 animate-pulse" />)}</div>;

    const maxBackoff = Math.min(draft.maxEjectionSeconds, draft.baseEjectionSeconds * 8);

    return (
        <div className="pb-14">
            <PageHeader icon={FiHeart} eyebrow="Traffic" title="Backend health"
                description="ScaleGuard polls each backend's health URL and also watches real requests. A backend that keeps failing is taken out of rotation within seconds and tried again later, so clients don't wait for the next poll." />

            <div className="mb-4"><FailureCalendar host={host} headers={headers} /></div>

            <div className="grid items-start gap-4 lg:grid-cols-[minmax(0,1fr)_340px]">
                <div className="min-w-0 space-y-4">
                    {!!view.circuits?.length && (
                        <Card icon={FiZap} title="Circuit breakers" description="Per upstream route. Turn them on in the route's Resilience settings.">
                            <ul className="divide-y divide-slate-100 dark:divide-white/[0.05]">
                                {view.circuits.map(c => (
                                    <li key={c.targetId} className="flex flex-wrap items-center gap-4 py-2">
                                        <Pill tone={CIRCUIT[c.state].tone}>{CIRCUIT[c.state].label}</Pill>
                                        <div className="min-w-0 flex-1">
                                            <p className="truncate text-sm font-semibold text-slate-800 dark:text-slate-100">{c.name}</p>
                                            <p className="text-xs text-slate-500 dark:text-slate-400">
                                                {c.state === "open" ? <>Not sending requests upstream · one trial request in {c.retryInSeconds}s</>
                                                    : c.state === "half_open" ? <>The next request is a trial: success closes the circuit, failure opens it again</>
                                                    : <>{fmt(c.failures)} of {fmt(c.requests)} failed in the last {c.settings.windowSeconds}s ({c.errorPercent}%) · opens at {c.settings.errorPercent}% of ≥ {c.settings.minRequests} requests</>}
                                            </p>
                                            <p className="text-xs text-slate-500 dark:text-slate-400">
                                                Opened {fmt(c.opens)}× · {fmt(c.shortCircuited)} requests not sent · {c.serveLastGood ? "serving last good answers while open" : "503 while open"}
                                            </p>
                                        </div>
                                        {c.state !== "closed" && (
                                            <button onClick={() => closeCircuit(c)} className="inline-flex items-center gap-1 rounded-lg px-3 py-1 text-xs font-semibold text-teal-600 hover:bg-teal-500/10 dark:text-teal-300">
                                                <FiRotateCcw /> Close now
                                            </button>
                                        )}
                                    </li>
                                ))}
                            </ul>
                        </Card>
                    )}
                    <Card icon={FiServer} title="Backends" description="Live state · refreshes every 3 s">
                        {view.hosts.length === 0 ? (
                            <p className="text-sm text-slate-500">No backend hosts configured yet.</p>
                        ) : (
                            <ul className="divide-y divide-slate-100 dark:divide-white/[0.05]">
                                {view.hosts.map(h => {
                                    const st = STATE[h.state];
                                    const failRate = h.requests ? (100 * h.failures / h.requests) : 0;
                                    return (
                                        <li key={h.id} className="py-2">
                                            <div className="flex flex-wrap items-center justify-between gap-4">
                                                <div className="min-w-0">
                                                    <p className="truncate font-mono text-sm font-semibold text-slate-800 dark:text-slate-100">{h.address}</p>
                                                    <p className="truncate text-xs text-slate-500 dark:text-slate-400">
                                                        {h.targets.length ? h.targets.join(", ") : h.groupId}
                                                        {" · "}health URL {h.activeCheck === "none" ? "not set" : h.activeCheck}
                                                    </p>
                                                </div>
                                                <div className="flex items-center gap-2">
                                                    {h.javaAgent && (
                                                        <button onClick={() => setProfiling(profiling === h.id ? null : h.id)} aria-expanded={profiling === h.id}
                                                            className="inline-flex items-center gap-1 rounded-lg px-3 py-1 text-xs font-semibold text-teal-600 hover:bg-teal-500/10 dark:text-teal-300">
                                                            <FiActivity aria-hidden /> Profile
                                                        </button>
                                                    )}
                                                    <span title={st.help}><Pill tone={st.tone}>{st.label}{h.state === "ejected" ? ` · ${h.ejectedForSeconds}s` : ""}</Pill></span>
                                                    {(h.state === "ejected" || h.state === "probing") && (
                                                        <button onClick={() => reset(h)} className="inline-flex items-center gap-1 rounded-lg px-3 py-1 text-xs font-semibold text-teal-600 hover:bg-teal-500/10 dark:text-teal-300">
                                                            <FiRotateCcw aria-hidden /> Restore now
                                                        </button>
                                                    )}
                                                </div>
                                            </div>
                                            <div className="mt-2 flex flex-wrap gap-x-4 gap-y-1 text-xs text-slate-500 dark:text-slate-400">
                                                <span>{fmt(h.requests)} requests</span>
                                                <span className={h.failures ? "text-rose-600 dark:text-rose-300" : ""}>{fmt(h.failures)} failed{h.requests ? ` (${failRate.toFixed(failRate < 1 ? 2 : 1)}%)` : ""}</span>
                                                <span>{fmt(h.totalEjections)} ejection{h.totalEjections === 1 ? "" : "s"}</span>
                                                <span>{fmt(h.activeConnections)} open connection{h.activeConnections === 1 ? "" : "s"}</span>
                                                {h.load != null && (
                                                    <span title="Reported by the server itself, averaged over about a second. Used by the least-loaded strategy."
                                                        className={h.load >= 90 ? "font-semibold text-rose-600 dark:text-rose-300" : h.load >= 75 ? "text-amber-600 dark:text-amber-300" : ""}>
                                                        {h.load}% busy{loadParts(h) && ` (${loadParts(h)})`}
                                                    </span>
                                                )}
                                                {h.lastFailure && <span className="min-w-0 truncate">Last failure {h.lastFailureAt ? ago(h.lastFailureAt) : ""}: <span className="font-mono">{h.lastFailure}</span></span>}
                                            </div>
                                            {profiling === h.id && <ProfileForm server={h} url={host} headers={headers} onClose={() => setProfiling(null)} />}
                                        </li>
                                    );
                                })}
                            </ul>
                        )}
                    </Card>

                    <Card icon={FiSliders} title="Passive health checks" description="Decide when a backend is taken out of rotation based on the requests it serves.">
                        <div className="space-y-4">
                            <ToggleRow id="ph-enabled" label="Eject backends that fail requests"
                                description="Failures are connection errors, resets, the status codes below and gRPC UNAVAILABLE. If every backend of a service is ejected, ScaleGuard keeps using them rather than failing all traffic."
                                checked={draft.enabled} onChange={v => setDraft({ ...draft, enabled: v })} />
                            <div className={`grid gap-4 sm:grid-cols-2 ${draft.enabled ? "" : "pointer-events-none opacity-50"}`}>
                                <Field label="Failures in a row before ejecting" htmlFor="ph-fails" hint="Lower reacts faster; higher tolerates the odd error.">
                                    <input id="ph-fails" inputMode="numeric" className={`${inputCls} font-mono`} value={draft.consecutiveFailures}
                                        onChange={e => setDraft({ ...draft, consecutiveFailures: parseInt(e.target.value.replace(/\D/g, "") || "0", 10) })} />
                                </Field>
                                <Field label="Status codes that count as failures" htmlFor="ph-status" hint="Comma-separated, e.g. 502,503,504.">
                                    <input id="ph-status" className={`${inputCls} font-mono`} value={draft.failureStatuses}
                                        onChange={e => setDraft({ ...draft, failureStatuses: e.target.value })} />
                                </Field>
                                <Field label="First ejection lasts (seconds)" htmlFor="ph-base" hint={<>Doubles each time it fails again: {draft.baseEjectionSeconds}s, {Math.min(draft.maxEjectionSeconds, draft.baseEjectionSeconds * 2)}s, {Math.min(draft.maxEjectionSeconds, draft.baseEjectionSeconds * 4)}s, {maxBackoff}s…</>}>
                                    <input id="ph-base" inputMode="numeric" className={`${inputCls} font-mono`} value={draft.baseEjectionSeconds}
                                        onChange={e => setDraft({ ...draft, baseEjectionSeconds: parseInt(e.target.value.replace(/\D/g, "") || "0", 10) })} />
                                </Field>
                                <Field label="Longest ejection (seconds)" htmlFor="ph-max" error={error || undefined}>
                                    <input id="ph-max" inputMode="numeric" className={`${inputCls} font-mono`} value={draft.maxEjectionSeconds}
                                        onChange={e => setDraft({ ...draft, maxEjectionSeconds: parseInt(e.target.value.replace(/\D/g, "") || "0", 10) })} />
                                </Field>
                            </div>
                        </div>
                    </Card>
                </div>

                <aside className="space-y-4 lg:sticky lg:top-24">
                    <Card icon={FiActivity} title="Right now">
                        <dl className="grid grid-cols-3 divide-x divide-slate-200 rounded-xl border border-slate-200 text-center dark:divide-white/[0.07] dark:border-white/[0.07]">
                            {[
                                { label: "Backends", value: view.summary.hosts, tone: "text-slate-900 dark:text-white" },
                                { label: "Ejected", value: view.summary.ejected, tone: view.summary.ejected ? "text-amber-600 dark:text-amber-300" : "text-slate-900 dark:text-white" },
                                { label: "Down", value: view.summary.down, tone: view.summary.down ? "text-rose-600 dark:text-rose-300" : "text-slate-900 dark:text-white" },
                            ].map(s => (
                                <div key={s.label} className="px-2 py-2">
                                    <dd className={`text-xl font-bold tabular-nums ${s.tone}`}>{fmt(s.value)}</dd>
                                    <dt className="mt-0.5 text-xs text-slate-500 dark:text-slate-400">{s.label}</dt>
                                </div>
                            ))}
                        </dl>
                    </Card>
                    <Card title="How it works">
                        <ul className="list-disc space-y-2 pl-4 text-xs text-slate-600 dark:text-slate-300">
                            <li>Health URLs are polled every {view.settings.activeIntervalSeconds ?? 10}s, all backends in parallel.</li>
                            <li>Between polls, real requests are watched. A backend that fails {draft.consecutiveFailures} in a row is ejected.</li>
                            <li>If ScaleGuard can't connect to a backend, the request is retried once on another backend before the client sees an error.</li>
                            <li>When an ejection ends, the backend gets real traffic again. A success restores it fully.</li>
                        </ul>
                    </Card>
                </aside>
            </div>

            <SaveBar dirty={dirty} saving={saving} onSave={save} onDiscard={() => { setDraft(editable(view.settings)); setError(null); }} />
        </div>
    );
}
