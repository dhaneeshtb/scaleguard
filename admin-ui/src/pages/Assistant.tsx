import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import axios from "axios";
import { FiAlertTriangle, FiArrowUp, FiCheck, FiClock, FiCpu, FiPlus, FiRotateCcw, FiSquare, FiTrash2, FiX } from "react-icons/fi";
import { useAuth } from "../contexts/AuthContext";
import { Card, Field, PageHeader, Pill, Segmented, ago, fmt, inputCls } from "../components/ui/controls";

/* The AI assistant (/assistant/*): ask in plain words, approve the changes it proposes, undo them from History. */

type Row = { label: string; from: string | null; to: string };
type Step = { title: string; rows?: Row[]; code?: string };
type Change = { n: number; status: string; steps: Step[]; warnings?: string[]; error?: string | null; logId?: string | null };
type Item = { type: "user" | "assistant" | "step" | "error" | "change"; text?: string; change?: Change };
type Chat = { id: string; running: boolean; model: string; provider: string; items: Item[] };
type Settings = {
    configured: boolean; provider: string; model: string; dailyTokenLimit: number; usedToday: number;
    providers: Record<string, { label: string; defaultModel: string; keyHint: string | null }>;
};
type LogRow = { id: string; ts: number; user: string; ip: string; node: string; request: string; steps: Step[]; status: string; error: string | null; undoneAt: number; undoneBy: string | null };
type View = "chat" | "history" | "settings";

const CHAT_KEY = "sg.assistant.chat";
const primary = "inline-flex h-9 items-center gap-2 rounded-xl bg-gradient-to-r from-teal-400 to-cyan-400 px-4 text-sm font-semibold text-slate-950 hover:brightness-110 disabled:opacity-60";
const quiet = "inline-flex h-9 items-center gap-2 rounded-xl px-3 text-sm font-semibold text-slate-600 hover:bg-slate-100 disabled:opacity-60 dark:text-slate-300 dark:hover:bg-white/5";
const EXAMPLES = ["Which servers are down right now?", "Why is my site slow today?", "Put a new website online", "Who is sending us the most requests?", "Do I need more servers?", "Take a server out for maintenance"];
const KEY_PAGES: Record<string, { name: string; url: string }> = {
    anthropic: { name: "platform.claude.com", url: "https://platform.claude.com/settings/keys" },
    openai: { name: "platform.openai.com", url: "https://platform.openai.com/api-keys" },
    gemini: { name: "aistudio.google.com", url: "https://aistudio.google.com/apikey" },
};
const STATUS: Record<string, { tone: "good" | "bad" | "warn" | "muted" | "info"; label: string }> = {
    pending: { tone: "warn", label: "Waiting for you" }, applying: { tone: "info", label: "Applying…" }, applied: { tone: "good", label: "Applied" },
    cancelled: { tone: "muted", label: "Declined" }, failed: { tone: "bad", label: "Failed" }, undone: { tone: "muted", label: "Undone" },
};

const messageOf = (e: any, otherwise: string) => e?.response?.data?.message || (e?.response ? otherwise : "Can't reach ScaleGuard.");

/** Bold, code and lists from the model's text, as React nodes so nothing in it can become markup. */
function inline(text: string) {
    return text.split(/(\*\*[^*]+\*\*|`[^`]+`)/g).map((s, i) =>
        s.startsWith("**") && s.length > 4 ? <strong key={i} className="font-semibold">{s.slice(2, -2)}</strong>
            : s.startsWith("`") && s.length > 2 ? <code key={i} className="break-all rounded bg-slate-100 px-1 py-0.5 font-mono text-xs dark:bg-white/[0.07]">{s.slice(1, -1)}</code>
                : s);
}

function Prose({ text }: { text: string }) {
    return (
        <div className="space-y-1.5 text-sm leading-relaxed text-slate-800 dark:text-slate-100">
            {text.split("\n").filter(l => l.trim()).map((l, i) => {
                const item = /^\s*([-*•]|\d+[.)])\s+(.*)$/.exec(l);
                return item ? <p key={i} className="flex gap-2 pl-1"><span className="shrink-0 text-slate-400">{/\d/.test(item[1]) ? item[1] : "•"}</span><span className="min-w-0">{inline(item[2])}</span></p>
                    : <p key={i}>{inline(l.replace(/^#+\s*/, ""))}</p>;
            })}
        </div>
    );
}

export function Steps({ steps }: { steps: Step[] }) {
    return (
        <ul className="space-y-2">
            {steps.map((s, i) => (
                <li key={i} className="text-sm">
                    <p className="break-words font-medium text-slate-900 dark:text-white">{s.title}</p>
                    {!!s.rows?.length && <dl className="mt-1 space-y-0.5 text-xs">
                        {s.rows.map((r, j) => (
                            <div key={j} className="flex gap-3">
                                <dt className="w-36 shrink-0 text-slate-500 dark:text-slate-400">{r.label}</dt>
                                <dd className="min-w-0 whitespace-pre-line break-words text-slate-800 dark:text-slate-200">
                                    {r.from !== null && r.from !== undefined && <><span className="text-slate-400 line-through">{r.from}</span><span aria-label="becomes" className="mx-1.5 text-slate-400">→</span></>}
                                    <span className="font-medium">{r.to}</span>
                                </dd>
                            </div>
                        ))}
                    </dl>}
                    {s.code && <pre tabIndex={0} aria-label={`Code of: ${s.title}`} className="mt-2 max-h-72 overflow-auto rounded-lg border border-slate-200 bg-slate-50 p-3 font-mono text-xs leading-relaxed text-slate-800 dark:border-white/10 dark:bg-black/30 dark:text-slate-200">{s.code}</pre>}
                </li>
            ))}
        </ul>
    );
}

function ChangeCard({ change, busy, onAct }: { change: Change; busy: boolean; onAct: (c: Change, act: "apply" | "cancel" | "undo") => void }) {
    const s = STATUS[change.status] || STATUS.pending;
    return (
        <section aria-label="Proposed change" className="max-w-2xl rounded-xl border border-slate-200 bg-white/70 p-4 dark:border-white/10 dark:bg-white/[0.03]">
            <div className="mb-3 flex items-center justify-between gap-3">
                <h2 className="text-sm font-semibold text-slate-900 dark:text-white">Proposed change</h2>
                <Pill tone={s.tone}>{s.label}</Pill>
            </div>
            <Steps steps={change.steps} />
            {change.warnings?.map(w => <p key={w} className="mt-3 flex gap-2 text-xs text-amber-700 dark:text-amber-300"><FiAlertTriangle className="mt-0.5 shrink-0" aria-hidden />{w}</p>)}
            {change.error && <p role="alert" className="mt-3 text-xs text-rose-600 dark:text-rose-300">{change.error}</p>}
            {change.status === "pending" && <div className="mt-4 flex gap-2">
                <button type="button" disabled={busy} onClick={() => onAct(change, "apply")} className={primary}><FiCheck aria-hidden />Apply</button>
                <button type="button" disabled={busy} onClick={() => onAct(change, "cancel")} className={quiet}>Cancel</button>
            </div>}
            {change.status === "applied" && change.logId && <button type="button" disabled={busy} onClick={() => onAct(change, "undo")} className={`${quiet} -ml-3 mt-2`}><FiRotateCcw aria-hidden />Undo</button>}
        </section>
    );
}

/** The chat itself. Other pages embed it with what the admin has open there ({@code context}) and a key of their own for the chat they resume. */
export function AssistantChat({ api, onSettings, usage, context, storageKey = CHAT_KEY, examples = EXAMPLES, heading = "What do you need?",
    intro = "Ask about your servers and traffic, or describe a change. You see every change before it is made.", sizeCls = "h-[calc(100vh-150px)] min-h-[420px]", onChanged }: {
    api: Api; onSettings?: () => void; usage?: () => void; context?: string; storageKey?: string; examples?: string[]; heading?: string; intro?: string; sizeCls?: string; onChanged?: () => void;
}) {
    const [chat, setChat] = useState<Chat | null>(null);
    const [text, setText] = useState("");
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState("");
    const end = useRef<HTMLDivElement>(null);
    const running = !!chat?.running;

    useEffect(() => {   // back to the chat after visiting another page
        setChat(null);
        const id = sessionStorage.getItem(storageKey);
        if (id) api.get(`conversations/${id}`).then(setChat).catch(() => sessionStorage.removeItem(storageKey));
    }, [api, storageKey]);

    useEffect(() => {
        if (!running || !chat) return;
        const t = setTimeout(() => api.get(`conversations/${chat.id}`).then(c => { setChat(c); setError(""); if (!c.running) usage?.(); })
            .catch(e => {
                setError(messageOf(e, "Couldn't load the answer."));
                setChat({ ...chat, running: !e?.response });   // keep trying while ScaleGuard can't be reached
            }), 1000);
        return () => clearTimeout(t);
    }, [api, chat, running, usage]);

    const count = chat?.items.length ?? 0;
    useEffect(() => { if (count) end.current?.scrollIntoView({ block: "end" }); }, [count, running]);

    const send = (message: string) => {
        if (!message.trim() || busy || running) return;
        setBusy(true);
        setError("");
        api.post("chat", { message, conversationId: chat?.id, context })
            .then(c => { setChat(c); setText(""); sessionStorage.setItem(storageKey, c.id); })
            .catch(e => setError(messageOf(e, "Couldn't send the message.")))
            .finally(() => setBusy(false));
    };
    const act = async (c: Change, what: "apply" | "cancel" | "undo") => {
        if (!chat) return;
        setBusy(true);
        setError("");
        try {
            if (what === "undo") await api.post(`changes/${c.logId}/undo`, {});
            else await api.post(`conversations/${chat.id}/changes/${c.n}/${what}`, {});
        } catch (e) {
            if (what === "undo" || !(e as any)?.response) setError(messageOf(e, "That didn't work."));   // a failed apply is shown on its card
        }
        await api.get(`conversations/${chat.id}`).then(setChat).catch(() => undefined);
        if (what !== "cancel") onChanged?.();
        setBusy(false);
    };
    const fresh = () => { sessionStorage.removeItem(storageKey); setChat(null); setError(""); };

    return (
        <div className={`sg-card flex flex-col ${sizeCls}`}>
            <div className="flex-1 space-y-4 overflow-y-auto p-4 sm:p-5" aria-live="polite">
                {!count && <div className="mx-auto max-w-xl pt-6">
                    <h2 className="text-base font-semibold text-slate-900 dark:text-white">{heading}</h2>
                    <p className="mt-1 text-sm text-slate-500 dark:text-slate-400">{intro}</p>
                    <div className="mt-4 grid gap-2 sm:grid-cols-2">
                        {examples.map(x => <button key={x} type="button" onClick={() => send(x)} disabled={busy}
                            className="rounded-xl border border-slate-200 bg-white/60 px-3 py-2 text-left text-sm text-slate-700 hover:border-teal-400/60 dark:border-white/10 dark:bg-white/[0.02] dark:text-slate-200">{x}</button>)}
                    </div>
                </div>}
                {chat?.items.map((it, i) =>
                    it.type === "user" ? <div key={i} className="flex justify-end"><p className="max-w-[85%] whitespace-pre-wrap break-words rounded-xl bg-slate-100 px-3 py-2 text-sm text-slate-900 dark:bg-white/[0.07] dark:text-white">{it.text}</p></div>
                        : it.type === "assistant" ? <div key={i} className="max-w-2xl break-words"><Prose text={it.text || ""} /></div>
                            : it.type === "step" ? <p key={i} className="!mt-2 flex items-center gap-2 text-xs text-slate-500 dark:text-slate-400"><FiCheck aria-hidden />{it.text}</p>
                                : it.type === "error" ? <p key={i} role="alert" className="max-w-2xl text-sm text-rose-600 dark:text-rose-300">{it.text}</p>
                                    : it.change && <ChangeCard key={i} change={it.change} busy={busy || running} onAct={act} />)}
                {running && <p className="flex items-center gap-2 text-xs text-slate-500 dark:text-slate-400"><span className="h-3 w-3 animate-spin rounded-full border-2 border-slate-300 border-t-teal-500 motion-reduce:animate-none" />Working…</p>}
                <div ref={end} />
            </div>
            <form onSubmit={e => { e.preventDefault(); send(text); }} className="border-t border-slate-200 p-3 dark:border-white/[0.07]">
                {error && <p role="alert" className="mb-2 text-xs text-rose-600 dark:text-rose-300">{error}</p>}
                <div className="flex items-end gap-2">
                    {!!count && <button type="button" onClick={fresh} disabled={running} aria-label="New chat" title="New chat" className={`${quiet} !px-2.5`}><FiPlus aria-hidden /></button>}
                    <textarea aria-label="Message" rows={Math.min(6, text.split("\n").length)} maxLength={8000} value={text} onChange={e => setText(e.target.value)}
                        onKeyDown={e => { if (e.key === "Enter" && !e.shiftKey && !e.nativeEvent.isComposing) { e.preventDefault(); send(text); } }}
                        placeholder="Ask, or describe a change" className={`${inputCls} !h-auto min-h-[36px] resize-none !px-3 !py-2`} />
                    {running ? <button type="button" onClick={() => chat && api.post(`conversations/${chat.id}/stop`, {}).catch(() => undefined)} aria-label="Stop" title="Stop" className={`${quiet} !px-2.5`}><FiSquare aria-hidden /></button>
                        : <button type="submit" disabled={busy || !text.trim()} aria-label="Send" title="Send" className={`${primary} !px-2.5`}><FiArrowUp aria-hidden /></button>}
                </div>
                {chat && <p className="mt-2 text-xs text-slate-500 dark:text-slate-400">Answered by {chat.model}, which can be wrong.{onSettings && <> <button type="button" onClick={onSettings} className="underline">Settings</button></>}</p>}
            </form>
        </div>
    );
}

function History({ api }: { api: Api }) {
    const [rows, setRows] = useState<LogRow[] | null>(null);
    const [error, setError] = useState("");
    const [busy, setBusy] = useState("");
    useEffect(() => { api.get("changes").then(setRows).catch(e => setError(messageOf(e, "Couldn't load the history."))); }, [api]);
    const undo = (id: string) => {
        setBusy(id);
        setError("");
        api.post(`changes/${id}/undo`, {}).then(setRows).catch(e => setError(messageOf(e, "Couldn't undo it."))).finally(() => setBusy(""));
    };
    return (
        <Card icon={FiClock} title="Changes made with the assistant" description="Newest first, with who approved them. Undo works as long as nothing else has changed the same settings since.">
            {error && <p role="alert" className="mb-3 text-sm text-rose-600 dark:text-rose-300">{error}</p>}
            {!rows ? !error && <p className="text-sm text-slate-500">Loading…</p>
                : !rows.length ? <p className="text-sm text-slate-500 dark:text-slate-400">No changes yet.</p>
                    : <ul className="divide-y divide-slate-100 dark:divide-white/[0.05]">
                        {rows.map(r => {
                            const s = r.status === "applying" ? { tone: "bad" as const, label: "Interrupted" } : STATUS[r.status] || STATUS.applied;
                            return (
                                <li key={r.id} className="flex flex-col gap-3 py-3 sm:flex-row sm:justify-between">
                                    <div className="min-w-0 space-y-2">
                                        <p className="text-xs text-slate-500 dark:text-slate-400" title={new Date(r.ts).toLocaleString()}>{ago(r.ts)} · {r.user || "unknown"} from {r.ip}{r.node ? ` · ${r.node}` : ""}</p>
                                        <Steps steps={r.steps} />
                                        <p className="break-words text-xs text-slate-500 dark:text-slate-400">Asked: {r.request}</p>
                                        {r.error && <p className="text-xs text-rose-600 dark:text-rose-300">{r.error}</p>}
                                        {r.undoneBy && <p className="text-xs text-slate-500 dark:text-slate-400">Undone by {r.undoneBy} {ago(r.undoneAt)}</p>}
                                    </div>
                                    <div className="flex shrink-0 items-start gap-2"><Pill tone={s.tone}>{s.label}</Pill>
                                        {r.status === "applied" && <button type="button" disabled={!!busy} onClick={() => undo(r.id)} className={`${quiet} !h-7`}><FiRotateCcw aria-hidden />{busy === r.id ? "Undoing…" : "Undo"}</button>}</div>
                                </li>
                            );
                        })}
                    </ul>}
        </Card>
    );
}

function SettingsView({ api, settings, onSaved }: { api: Api; settings: Settings; onSaved: (s: Settings, first: boolean) => void }) {
    const [provider, setProvider] = useState(settings.provider);
    const [model, setModel] = useState(settings.model);
    const [key, setKey] = useState("");
    const [limit, setLimit] = useState(String(settings.dailyTokenLimit));
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState("");
    const [saved, setSaved] = useState(false);
    const p = settings.providers[provider];

    const pick = (id: string) => { setProvider(id); setModel(id === settings.provider ? settings.model : settings.providers[id].defaultModel); setKey(""); setError(""); setSaved(false); };
    const post = (body: object, done: (s: Settings) => void) => {
        setBusy(true);
        setError("");
        setSaved(false);
        api.post("settings", body).then(done).catch(e => setError(messageOf(e, "Couldn't save the settings."))).finally(() => setBusy(false));
    };
    const save = () => post({ provider, model: model.trim(), apiKey: key.trim() || undefined, dailyTokenLimit: Number(limit) || 0 },
        s => { setKey(""); setModel(s.model); setSaved(true); onSaved(s, !settings.configured); });

    return (
        <Card icon={FiCpu} title="AI provider" description="The assistant uses your own account with the provider, which bills you for it.">
            <form onSubmit={e => { e.preventDefault(); save(); }} className="max-w-xl space-y-4">
                <Segmented id="ai-provider" size="sm" value={provider} onChange={pick} options={Object.entries(settings.providers).map(([value, x]) => ({ value, label: x.label }))} />
                <Field label="API key" htmlFor="ai-key" hint={<>{p.keyHint ? `A key ending in ${p.keyHint} is saved. Enter another to replace it. ` : ""}Create one at <a className="underline" href={KEY_PAGES[provider]?.url} target="_blank" rel="noreferrer">{KEY_PAGES[provider]?.name}</a>. It is stored encrypted on this server and never shown again.</>}>
                    <div className="flex gap-2">
                        <input id="ai-key" type="password" autoComplete="off" value={key} onChange={e => setKey(e.target.value)} placeholder={p.keyHint ? "Saved" : "Paste your key"} className={`${inputCls} font-mono`} />
                        {p.keyHint && <button type="button" disabled={busy} aria-label={`Remove the ${p.label} key`} title="Remove key" onClick={() => post({ removeKey: provider }, s => onSaved(s, false))} className={`${quiet} !h-10`}><FiTrash2 aria-hidden /></button>}
                    </div>
                </Field>
                <div className="grid gap-4 sm:grid-cols-2">
                    <Field label="Model" htmlFor="ai-model" hint={`Recommended: ${p.defaultModel}`}>
                        <input id="ai-model" value={model} onChange={e => setModel(e.target.value)} placeholder={p.defaultModel} className={`${inputCls} font-mono`} />
                    </Field>
                    <Field label="Daily token limit" htmlFor="ai-limit" hint={`${fmt(settings.usedToday)} used today on this node. Resets at midnight UTC.`}>
                        <input id="ai-limit" type="number" min={10000} step={10000} value={limit} onChange={e => setLimit(e.target.value)} className={inputCls} />
                    </Field>
                </div>
                <p className="text-xs leading-relaxed text-slate-500 dark:text-slate-400">
                    Your questions go to {p.label}, with what the assistant looks up to answer them: route names, server addresses, traffic figures, and visitors' IP addresses and requested paths.
                    Passwords, keys, certificates, request headers and query strings are never sent.
                </p>
                {error && <p role="alert" className="flex gap-2 text-sm text-rose-600 dark:text-rose-300"><FiX className="mt-0.5 shrink-0" aria-hidden />{error}</p>}
                <div className="flex items-center gap-3">
                    <button type="submit" disabled={busy || (!key.trim() && !p.keyHint)} className={primary}>{busy ? "Checking the key…" : "Save"}</button>
                    {saved && <span role="status" className="text-sm text-emerald-600 dark:text-emerald-300">Saved and working.</span>}
                </div>
            </form>
        </Card>
    );
}

type Api = { get: (path: string) => Promise<any>; post: (path: string, body: object) => Promise<any> };

export function useAssistantApi(): Api {
    const { auth } = useAuth() as any;
    const { host, token } = auth.data;
    return useMemo<Api>(() => {
        const headers = { Authorization: token };
        return {
            get: path => axios.get(`${host}/assistant/${path}?scaleguard=true`, { headers }).then(r => r.data),
            post: (path, body) => axios.post(`${host}/assistant/${path}?scaleguard=true`, body, { headers }).then(r => r.data),
        };
    }, [host, token]);
}

export default function Assistant() {
    const api = useAssistantApi();
    const [view, setView] = useState<View>("chat");
    const [settings, setSettings] = useState<Settings | null>(null);
    const [error, setError] = useState("");
    const load = useCallback(() => { api.get("settings").then(s => { setSettings(s); setError(""); }).catch(e => setError(messageOf(e, "Couldn't load the assistant."))); }, [api]);
    useEffect(load, [load]);
    const shown: View = settings && !settings.configured && view === "chat" ? "settings" : view;

    return (
        <div className="pb-4">
            <PageHeader icon={FiCpu} eyebrow="AI" title="Assistant" description="Set up and run your sites by asking. Nothing changes until you press Apply."
                actions={<Segmented id="assistant-view" size="sm" value={shown} onChange={setView}
                    options={[...(settings?.configured ? [{ value: "chat" as View, label: "Chat" }] : []), { value: "history", label: "History" }, { value: "settings", label: "Settings" }]} />} />
            {error && <p role="alert" className="mb-3 text-sm text-rose-600 dark:text-rose-300">{error}</p>}
            {!settings ? !error && <p className="text-sm text-slate-500">Loading…</p>
                : shown === "history" ? <History api={api} />
                    : shown === "settings" ? <SettingsView api={api} settings={settings} onSaved={(s, first) => { setSettings(s); if (first && s.configured) setView("chat"); }} />
                        : <AssistantChat api={api} onSettings={() => setView("settings")} usage={load} />}
        </div>
    );
}
