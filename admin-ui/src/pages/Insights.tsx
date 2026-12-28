import { useCallback, useEffect, useMemo, useState } from "react";
import { Link } from "react-router-dom";
import axios from "axios";
import { FiAlertTriangle, FiCheckCircle, FiClock, FiCpu, FiEyeOff, FiRotateCcw, FiZap } from "react-icons/fi";
import { useAuth } from "../contexts/AuthContext";
import { Card, Field, PageHeader, Pill, Segmented, ToggleRow, ago, fmt, inputCls } from "../components/ui/controls";
import { Button, Modal, useToast } from "../components/ui/kit";
import { Steps } from "./Assistant";

/* Insights (/insights): every recommendation in one place. What the fixed rules found, the AI's short explanation, and changes an admin can approve. */

export interface Finding { key: string; kind: string; severity: 1 | 2 | 3; title: string; detail: string; action?: string; since: number; cause?: string; advice?: string; order?: number }
interface View {
    recording: boolean; checkedAt: number; findings: Finding[]; hidden: Finding[];
    ended: { title: string; kind: string; since: number; until: number }[];
    applied: { id: string; ts: number; user: string; title: string; reason: string; undone?: boolean }[];
    ai: { configured: boolean; on: boolean; provider: string; model: string; everyMinutes: number; dailyTokens: number; usedToday: number; busy: boolean; error?: string; summary?: string; summaryAt?: number; summaryModel?: string };
}
interface Plan { key: string; title: string; plan: string; steps: { title: string; rows?: any[] }[]; warnings: string[] }

const SEVERITY = { 1: { tone: "bad", label: "Act now" }, 2: { tone: "warn", label: "Look soon" }, 3: { tone: "muted", label: "Good to know" } } as const;
const KIND: Record<string, string> = { attack: "Attack", traffic: "Heavy traffic", server: "Server", risk: "Failure risk", setup: "Setup" };
const FILTERS = [["all", "All"], ["attack", "Attacks"], ["traffic", "Traffic"], ["server", "Servers"], ["risk", "Risks"], ["setup", "Setup"]] as const;
/** The page with the evidence behind a finding, by the start of its key. */
const PAGES: [string, string, string][] = [
    ["client:", "/analytics", "Analytics"], ["flood:", "/analytics", "Analytics"], ["spike:", "/analytics", "Analytics"], ["slow:", "/analytics", "Analytics"], ["errors:", "/analytics", "Analytics"], ["slo:", "/analytics", "Analytics"],
    ["server:", "/backends", "Backend health"], ["flapping:", "/backends", "Backend health"], ["weak:", "/backends", "Backend health"], ["memory:", "/backends", "Backend health"], ["cpu:", "/backends", "Backend health"],
    ["certificate:", "/certificates", "Certificates"], ["signin:", "/audit", "Admin sign-ins"], ["node:", "/cluster", "Cluster"], ["undo:", "/history", "Configuration history"],
    ["setup:certificate", "/certificates", "Certificates"], ["setup:firewall", "/firewall", "Firewall"], ["setup:ratelimit", "/ratelimit", "Rate limiting"], ["setup:alerts", "/alerts", "Alerts"], ["setup:analytics", "/analytics", "Analytics"], ["setup:crawl", "/seo", "SEO & AEO"], ["setup:", "/managehost", "Traffic setup"],
];
const msg = (e: any, d: string) => e?.response?.data?.message || (e?.response ? d : "Can't reach ScaleGuard.");
const muted = "text-xs text-slate-500 dark:text-slate-400";

export default function Insights() {
    const { auth } = useAuth() as any;
    const { host, token } = auth.data;
    const headers = useMemo(() => ({ Authorization: token }), [token]);
    const toast = useToast();
    const [view, setView] = useState<View | null>(null);
    const [error, setError] = useState("");
    const [busy, setBusy] = useState(false);
    const [plan, setPlan] = useState<Plan | null>(null);
    const [planError, setPlanError] = useState("");
    const [filter, setFilter] = useState<string>("all");

    const load = useCallback(() => axios.get(`${host}/insights?scaleguard=true`, { headers }).then(r => { setView(r.data); setError(""); }).catch(e => setError(msg(e, "Couldn't load the insights."))), [host, headers]);
    const aiBusy = !!view?.ai.busy;
    useEffect(() => { load(); const t = setInterval(load, aiBusy ? 2_000 : 30_000); return () => clearInterval(t); }, [load, aiBusy]);

    const post = async (path: string, body: object) => (await axios.post(`${host}/insights/${path}?scaleguard=true`, body, { headers })).data;
    const act = async (path: string, body: object, done?: string) => {
        setBusy(true);
        try {
            setView(await post(path, body));
            if (done) toast({ title: done, status: "success", duration: 3000, position: "top-right" });
        } catch (e: any) {
            toast({ title: "That didn't work", description: msg(e, "The control plane refused it."), status: "error", duration: 6000, position: "top-right" });
        } finally { setBusy(false); }
    };
    const preview = async (f: Finding) => {
        setBusy(true);
        setPlanError("");
        try { setPlan({ key: f.key, title: f.title, ...(await post("plan", { key: f.key })) }); }
        catch (e: any) { toast({ title: "This can't be done", description: msg(e, "Couldn't prepare the change."), status: "error", duration: 6000, position: "top-right" }); }
        finally { setBusy(false); }
    };
    const apply = async () => {
        setBusy(true);
        try {
            setView(await post("apply", { plan: plan!.plan }));
            setPlan(null);
            toast({ title: "Applied", description: "You can undo it under Applied from here.", status: "success", duration: 4000, position: "top-right" });
        } catch (e: any) { setPlanError(msg(e, "The change failed.")); } finally { setBusy(false); }
    };

    const all = [...(view?.findings || [])].sort((a, b) => a.severity - b.severity || (a.order ?? 99) - (b.order ?? 99));
    const findings = all.filter(f => filter === "all" || f.kind === filter);
    const ai = view?.ai;

    return (
        <div className="pb-4">
            <PageHeader icon={FiZap} eyebrow="AI" title="Insights" description="Every recommendation in one place, most urgent first: attacks, load, servers, failure risks and setup. Nothing changes until you approve it." />
            {error && <p role="alert" className="mb-3 text-sm text-rose-600 dark:text-rose-300">{error}</p>}
            {!view || !ai ? !error && <p className="text-sm text-slate-500">Loading…</p> : <div className="grid gap-4 lg:grid-cols-3">
                <div className="grid min-w-0 content-start gap-4 lg:col-span-2">
                    <dl className="grid grid-cols-3 gap-3">{([1, 2, 3] as const).map(s => <div key={s} className="sg-card px-4 py-3">
                        <dt><Pill tone={SEVERITY[s].tone}>{SEVERITY[s].label}</Pill></dt>
                        <dd className="mt-1 text-xl font-semibold tabular-nums text-slate-900 dark:text-white">{all.filter(f => f.severity === s).length}</dd>
                    </div>)}</dl>
                    {!view.recording && <p className="flex gap-2 rounded-xl border border-amber-500/30 bg-amber-500/10 px-4 py-3 text-sm text-amber-800 dark:text-amber-200"><FiAlertTriangle className="mt-0.5 shrink-0" aria-hidden />
                        <span>Request analytics is off, so only servers, load reports, certificates and admin sign-ins are checked. <Link className="underline" to="/analytics">Turn it on</Link></span></p>}
                    <Card title="Recommendations" icon={FiZap} description={view.checkedAt ? `Checked ${ago(view.checkedAt)}.` : "The first check runs within a minute of starting."}
                        right={ai.configured && all.some(f => f.kind !== "setup") ? <Button size="sm" variant="outline" isLoading={ai.busy} isDisabled={busy || ai.busy} onClick={() => act("explain", {})}>{ai.busy ? "Explaining…" : "Explain now"}</Button> : undefined}>
                        {all.length > 0 && <div className="mb-4 overflow-x-auto"><Segmented id="insights-kind" size="sm" value={filter} onChange={setFilter}
                            options={FILTERS.filter(([k]) => k === "all" || k === filter || all.some(f => f.kind === k)).map(([value, label]) => ({ value: value as string, label: `${label} ${value === "all" ? all.length : all.filter(f => f.kind === value).length}` }))} /></div>}
                        {ai.summary && filter !== "setup" && <div className="mb-4 rounded-xl border border-teal-500/25 bg-teal-500/[0.07] px-4 py-3">
                            <p className="break-words text-sm text-slate-800 dark:text-slate-100">{ai.summary}</p>
                            <p className={`mt-1 ${muted}`}>{ai.summaryModel}, {ago(ai.summaryAt!)}. AI can be wrong.</p>
                        </div>}
                        {ai.error && <p role="alert" className="mb-4 text-xs text-amber-700 dark:text-amber-300">AI explanation: {ai.error}</p>}
                        {!findings.length ? <p className="flex items-center gap-2 text-sm text-slate-600 dark:text-slate-300"><FiCheckCircle className="shrink-0 text-emerald-500" aria-hidden />{view.checkedAt ? filter === "all" ? "Nothing needs your attention." : "Nothing here now." : "Waiting for the first check."}</p>
                            : <ul className="divide-y divide-slate-200 dark:divide-white/[0.06]">
                                {findings.map(f => (
                                    <li key={f.key} className="py-3 first:pt-0 last:pb-0">
                                        <div className="flex flex-wrap items-center gap-2"><Pill tone={SEVERITY[f.severity].tone}>{SEVERITY[f.severity].label}</Pill><span className={muted}>{KIND[f.kind] || f.kind} · since {ago(f.since)}</span></div>
                                        <h3 className="mt-1.5 break-words text-sm font-semibold text-slate-900 dark:text-white">{f.title}</h3>
                                        <p className="mt-0.5 break-words text-sm text-slate-600 dark:text-slate-300">{f.detail}</p>
                                        {f.cause && <p className="mt-1.5 flex gap-2 break-words text-xs text-slate-600 dark:text-slate-300"><FiCpu className="mt-0.5 shrink-0 text-teal-500" aria-label="AI" /><span>{f.cause} {f.advice}</span></p>}
                                        <div className="mt-2 flex flex-wrap gap-2">
                                            {f.action && <Button size="sm" tone="teal" isDisabled={busy} onClick={() => preview(f)}>{f.action}…</Button>}
                                            <Button size="sm" variant="outline" isDisabled={busy} leftIcon={<FiEyeOff />} aria-label={`${f.kind === "setup" ? "Hide for a month" : "Hide for a day"}: ${f.title}`} onClick={() => act("dismiss", { key: f.key })}>{f.kind === "setup" ? "Hide for a month" : "Hide for a day"}</Button>
                                            <PageLink f={f} />
                                        </div>
                                    </li>
                                ))}
                            </ul>}
                        {view.hidden.length > 0 && <details className="mt-4 text-sm">
                            <summary className={`cursor-pointer ${muted}`}>{view.hidden.length} hidden</summary>
                            <ul className="mt-2 space-y-2">{view.hidden.map(f => <li key={f.key} className="flex flex-wrap items-center justify-between gap-2 text-xs text-slate-600 dark:text-slate-300"><span className="min-w-0 break-words">{f.title}</span>
                                <Button size="sm" variant="outline" isDisabled={busy} onClick={() => act("dismiss", { key: f.key, hide: false })}>Show again</Button></li>)}</ul>
                        </details>}
                    </Card>
                    {view.ended.length > 0 && <Card title="Earlier" icon={FiClock} description="Problems that are over.">
                        <ul className="space-y-2">{view.ended.map((e, i) => <li key={i} className="flex flex-wrap justify-between gap-x-3 text-sm text-slate-700 dark:text-slate-200"><span className="min-w-0 break-words">{e.title}</span>
                            <span className={muted} title={`${new Date(e.since).toLocaleString()} – ${new Date(e.until).toLocaleString()}`}>ended {ago(e.until)}</span></li>)}</ul>
                    </Card>}
                </div>
                <div className="grid min-w-0 content-start gap-4">
                    <AiSettings ai={ai} busy={busy} save={b => act("settings", b, "Saved")} />
                    {view.applied.length > 0 && <Card title="Applied from here" icon={FiRotateCcw}>
                        <ul className="space-y-3">{view.applied.map(a => <li key={a.id} className="flex items-start justify-between gap-3">
                            <div className="min-w-0"><p className="break-words text-sm font-medium text-slate-900 dark:text-white">{a.title}</p><p className={muted}>{a.user} · {ago(a.ts)}</p></div>
                            {a.undone ? <Pill tone="muted">Undone</Pill> : <Button size="sm" variant="outline" isDisabled={busy} onClick={() => act("undo", { id: a.id }, "Undone")}>Undo</Button>}
                        </li>)}</ul>
                    </Card>}
                </div>
            </div>}
            {plan && <Modal isOpen onClose={() => !busy && setPlan(null)}>
                <div className="p-5">
                    <h2 className="break-words text-base font-semibold text-slate-900 dark:text-white">{plan.title}</h2>
                    <p className="mb-3 mt-1 text-sm text-slate-600 dark:text-slate-300">This is what changes when you press Apply:</p>
                    <Steps steps={plan.steps} />
                    {plan.steps.some(s => s.title.startsWith("Block")) && <p className={`mt-3 ${muted}`}>An office or mobile network can share one address, so everyone behind it is blocked too.</p>}
                    {plan.warnings.map(w => <p key={w} className="mt-3 flex gap-2 text-xs text-amber-700 dark:text-amber-300"><FiAlertTriangle className="mt-0.5 shrink-0" aria-hidden />{w}</p>)}
                    {planError && <p role="alert" className="mt-3 text-sm text-rose-600 dark:text-rose-300">{planError}</p>}
                    <div className="mt-5 flex justify-end gap-2">
                        <Button size="sm" variant="outline" isDisabled={busy} onClick={() => setPlan(null)}>Cancel</Button>
                        <Button size="sm" tone="teal" isLoading={busy} onClick={apply}>Apply</Button>
                    </div>
                </div>
            </Modal>}
        </div>
    );
}

function PageLink({ f }: { f: Finding }) {
    const p = PAGES.find(([start]) => f.key.startsWith(start));
    return p ? <Link to={p[1]} className="self-center px-1 text-xs font-medium text-teal-700 underline-offset-2 hover:underline dark:text-teal-300">Open {p[2]}</Link> : null;
}

function AiSettings({ ai, busy, save }: { ai: View["ai"]; busy: boolean; save: (b: object) => void }) {
    const [model, setModel] = useState(ai.model);
    const [every, setEvery] = useState(String(ai.everyMinutes));
    const [limit, setLimit] = useState(String(ai.dailyTokens));
    useEffect(() => { setModel(ai.model); setEvery(String(ai.everyMinutes)); setLimit(String(ai.dailyTokens)); }, [ai.model, ai.everyMinutes, ai.dailyTokens]);
    if (!ai.configured) return (
        <Card title="AI explanations" icon={FiCpu}>
            <p className="text-sm text-slate-600 dark:text-slate-300">The checks work without AI. To also get likely causes and advice, <Link className="underline" to="/assistant">add a Claude, ChatGPT or Gemini key</Link>.</p>
        </Card>
    );
    const dirty = model.trim() !== ai.model || every !== String(ai.everyMinutes) || limit !== String(ai.dailyTokens);
    return (
        <Card title="AI explanations" icon={FiCpu}>
            <ToggleRow id="insights-ai" label="Explain automatically" checked={ai.on} disabled={busy} onChange={on => save({ ai: on })}
                description={`Asks ${ai.provider} only when something new turns up. It gets figures and your route and server names, never visitors' addresses or requests.`} />
            <form className="mt-4 space-y-3" onSubmit={e => { e.preventDefault(); save({ ...(model.trim() !== ai.model ? { model: model.trim() } : {}), everyMinutes: Number(every) || 0, dailyTokens: Number(limit) || 0 }); }}>
                <Field label="Model" htmlFor="ins-model" hint="A small model is enough. Leave empty for the default."><input id="ins-model" className={`${inputCls} font-mono`} value={model} onChange={e => setModel(e.target.value)} /></Field>
                <Field label="At most once every (minutes)" htmlFor="ins-every"><input id="ins-every" type="number" min={15} max={1440} className={inputCls} value={every} onChange={e => setEvery(e.target.value)} /></Field>
                <Field label="Daily token limit" htmlFor="ins-limit" hint={`${fmt(ai.usedToday)} used today. Resets at midnight UTC.`}><input id="ins-limit" type="number" min={5000} step={1000} className={inputCls} value={limit} onChange={e => setLimit(e.target.value)} /></Field>
                <Button size="sm" tone="teal" type="submit" isDisabled={!dirty || busy} isLoading={busy && dirty}>Save</Button>
            </form>
        </Card>
    );
}
