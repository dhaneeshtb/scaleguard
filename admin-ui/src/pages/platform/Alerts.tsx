import { useCallback, useEffect, useMemo, useState } from "react";
import axios from "axios";
import { FiAlertTriangle, FiBell, FiCheck, FiClock, FiEdit2, FiMail, FiPlus, FiSend, FiSliders, FiTrash2, FiX } from "react-icons/fi";
import { useAuth } from "../../contexts/AuthContext";
import { Card, Field, PageHeader, Pill, Segmented, ToggleRow, ago, inputCls } from "../../components/ui/controls";

/* Alerts (/alerts): where messages go, what raises them, what is wrong now and what was sent. */

type Channel = {
    id: string; type: "email" | "webhook"; name: string; hint?: string;
    host?: string; port?: number; security?: string; user?: string; from?: string; to?: string;
    delivery?: { ts: number; error: string | null } | null;
};
type Rule = { on: boolean; days?: number; percent?: number; blocked?: number; failures?: number };
type Event = { kind: "started" | "ongoing" | "ended"; key: string; title: string; detail: string; since: number; ts: number };
type View = { channels: Channel[]; rules: Record<string, Rule>; open: { key: string; title: string; detail: string; since: number }[]; recent: Event[]; analytics: boolean };
type Call = (method: "get" | "post" | "delete", path: string, body?: object) => Promise<View>;

const primary = "inline-flex h-9 items-center gap-2 rounded-xl bg-gradient-to-r from-teal-400 to-cyan-400 px-4 text-sm font-semibold text-slate-950 hover:brightness-110 disabled:opacity-60";
const quiet = "inline-flex h-9 items-center gap-2 rounded-xl border border-slate-200 px-3 text-sm font-medium text-slate-600 hover:bg-slate-100 disabled:opacity-60 dark:border-white/10 dark:text-slate-300 dark:hover:bg-white/5";
const messageOf = (e: any, fallback: string) => e?.response?.data?.message || fallback;

const RULES: { id: string; label: string; text: string; traffic?: boolean; limit?: { field: "days" | "percent" | "blocked" | "failures"; before: string; after: string; min: number; max: number } }[] = [
    { id: "server", label: "Server down", text: "A server failed its health checks or live requests for a minute." },
    { id: "pressure", label: "Server under pressure", text: "Processor or memory nearly full for 5 minutes, on servers that report their load.", limit: { field: "percent", before: "From", after: "% used", min: 50, max: 100 } },
    { id: "certificate", label: "Certificate expiring", text: "Renewal normally happens well before this, so this means it isn't working.", limit: { field: "days", before: "Tell me", after: "days before", min: 1, max: 60 } },
    { id: "errors", label: "Error spike", text: "Too many failed requests on a route, out of at least 50 in 5 minutes.", traffic: true, limit: { field: "percent", before: "From", after: "% failing", min: 1, max: 100 } },
    { id: "slo", label: "Objective at risk", text: "A route with an availability objective (set on the route) fails so often that it will miss it.", traffic: true },
    { id: "attack", label: "Possible attack", text: "Many requests blocked by the firewall, rate limits or IP blocks in 5 minutes.", traffic: true, limit: { field: "blocked", before: "From", after: "blocked", min: 10, max: 1000000 } },
    { id: "signin", label: "Failed admin sign-ins", text: "Someone may be guessing the password of this console. Counted over 10 minutes.", limit: { field: "failures", before: "From", after: "failures", min: 1, max: 1000 } },
    { id: "node", label: "Cluster node offline", text: "Another ScaleGuard server in the cluster can't be reached for a minute." },
    { id: "agent", label: "Agent or tunnel down", text: "A control agent that was connected stopped calling in for a minute, or a tunnel to one of its applications has no connection." },
    { id: "undo", label: "Change undone automatically", text: "ScaleGuard took back a configuration change because requests got worse after it. Turn that on in Configuration history." },
];

function Problem({ text }: { text: string }) {
    return <p role="alert" className="flex gap-2 text-sm text-rose-600 dark:text-rose-300"><FiX className="mt-0.5 shrink-0" aria-hidden /><span className="min-w-0 break-words">{text}</span></p>;
}

function ChannelForm({ channel, call, onDone, onCancel }: { channel?: Channel; call: Call; onDone: (v: View) => void; onCancel?: () => void }) {
    const [type, setType] = useState<"email" | "webhook">(channel?.type ?? "email");
    const [f, setF] = useState({
        name: channel?.name ?? "", secret: "", host: channel?.host ?? "", port: String(channel?.port ?? 587), security: channel?.security ?? "starttls",
        user: channel?.user ?? "", from: channel?.from ?? "", to: channel?.to ?? "",
    });
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState("");
    const set = (k: keyof typeof f) => (e: React.ChangeEvent<HTMLInputElement>) => setF({ ...f, [k]: e.target.value });
    const save = () => {
        setBusy(true);
        setError("");
        const common = { id: channel?.id, type, name: f.name, secret: f.secret || undefined };
        call("post", "/channels", type === "webhook" ? common : { ...common, host: f.host, port: Number(f.port) || 0, security: f.security, user: f.user, from: f.from, to: f.to })
            .then(onDone).catch(e => setError(messageOf(e, "Couldn't save the channel."))).finally(() => setBusy(false));
    };
    return (
        <form onSubmit={e => { e.preventDefault(); save(); }} className="max-w-2xl space-y-4">
            {!channel && <Segmented id="alert-type" size="sm" value={type} onChange={t => { setType(t); setError(""); }} options={[{ value: "email", label: "Email" }, { value: "webhook", label: "Slack, Discord or webhook" }]} />}
            <Field label="Name" htmlFor="al-name"><input id="al-name" required maxLength={60} value={f.name} onChange={set("name")} placeholder={type === "email" ? "On-call email" : "Slack #ops"} className={inputCls} /></Field>
            {type === "webhook"
                ? <Field label="Webhook address" htmlFor="al-secret" hint={channel ? `One at ${channel.hint} is saved. Enter another to replace it.` : "In Slack: an app's Incoming Webhooks page. In Discord: channel settings, Integrations. Any other URL gets a JSON POST."}>
                    <input id="al-secret" type="password" autoComplete="off" required={!channel} value={f.secret} onChange={set("secret")} placeholder={channel ? "Saved" : "https://…"} className={`${inputCls} font-mono`} />
                </Field>
                : <>
                    <div className="grid gap-4 sm:grid-cols-2">
                        <Field label="Send to" htmlFor="al-to" hint="Separate several with commas."><input id="al-to" required value={f.to} onChange={set("to")} placeholder="you@example.com" className={inputCls} /></Field>
                        <Field label="From" htmlFor="al-from"><input id="al-from" required value={f.from} onChange={set("from")} placeholder="scaleguard@example.com" className={inputCls} /></Field>
                        <Field label="Mail server" htmlFor="al-host"><input id="al-host" required value={f.host} onChange={set("host")} placeholder="smtp.gmail.com" className={`${inputCls} font-mono`} /></Field>
                        <Field label="Port" htmlFor="al-port"><input id="al-port" type="number" min={1} max={65535} required value={f.port} onChange={set("port")} className={inputCls} /></Field>
                    </div>
                    <Field label="Encryption">
                        <Segmented id="alert-security" size="sm" value={f.security} onChange={v => setF({ ...f, security: v, port: ({ starttls: "587", ssl: "465", none: "25" } as Record<string, string>)[v] })}
                            options={[{ value: "starttls", label: "STARTTLS" }, { value: "ssl", label: "SSL" }, { value: "none", label: "None" }]} />
                    </Field>
                    <div className="grid gap-4 sm:grid-cols-2">
                        <Field label="User name" htmlFor="al-user" hint="Leave empty if the server needs no sign-in."><input id="al-user" autoComplete="off" value={f.user} onChange={set("user")} className={inputCls} /></Field>
                        <Field label="Password" htmlFor="al-secret" hint="Gmail needs an app password. Stored encrypted and never shown again."><input id="al-secret" type="password" autoComplete="new-password" value={f.secret} onChange={set("secret")} placeholder={channel?.user ? "Saved" : ""} className={inputCls} /></Field>
                    </div>
                </>}
            {error && <Problem text={error} />}
            <div className="flex flex-wrap items-center gap-3">
                <button type="submit" disabled={busy} className={primary}>{busy ? "Sending a test…" : "Send test and save"}</button>
                {onCancel && <button type="button" onClick={onCancel} className={quiet}>Cancel</button>}
            </div>
        </form>
    );
}

function ChannelRow({ c, call, onView, onEdit }: { c: Channel; call: Call; onView: (v: View) => void; onEdit: () => void }) {
    const [busy, setBusy] = useState(false);
    const [note, setNote] = useState("");
    const [confirm, setConfirm] = useState(false);
    const test = () => {
        setBusy(true);
        setNote("");
        call("post", `/channels/${c.id}/test`).then(v => { onView(v); setNote("Test sent."); })
            .catch(() => call("get", "").then(onView)).catch(() => setNote("Couldn't send the test.")).finally(() => setBusy(false));
    };
    const remove = () => call("delete", `/channels/${c.id}`).then(onView).catch(e => setNote(messageOf(e, "Couldn't remove it.")));
    const failed = c.delivery?.error;
    return (
        <li className="flex flex-col gap-2 border-t border-slate-100 py-3 first:border-0 dark:border-white/[0.05] sm:flex-row sm:items-center sm:justify-between">
            <div className="flex min-w-0 items-start gap-3">
                {c.type === "email" ? <FiMail className="mt-1 shrink-0 text-slate-400" aria-hidden /> : <FiSend className="mt-1 shrink-0 text-slate-400" aria-hidden />}
                <div className="min-w-0">
                    <p className="flex flex-wrap items-center gap-2 text-sm font-medium">{c.name}{failed ? <Pill tone="bad">Not delivering</Pill> : <Pill tone="good"><FiCheck aria-hidden />Working</Pill>}</p>
                    <p className="break-words sg-caption">{c.type === "email" ? `${c.to} through ${c.host}` : c.hint}{c.delivery && ` · last message ${ago(c.delivery.ts)}`}</p>
                    {failed && <p className="mt-1 break-words text-xs text-rose-600 dark:text-rose-300">{failed}</p>}
                    {note && <p role="status" className="mt-1 text-xs text-slate-600 dark:text-slate-300">{note}</p>}
                </div>
            </div>
            <div className="flex shrink-0 gap-2">
                {confirm ? <>
                    <button type="button" onClick={remove} className={`${quiet} !text-rose-600 dark:!text-rose-300`}>Remove</button>
                    <button type="button" onClick={() => setConfirm(false)} className={quiet}>Keep</button>
                </> : <>
                    <button type="button" disabled={busy} onClick={test} className={quiet}>{busy ? "Sending…" : "Send test"}</button>
                    <button type="button" onClick={onEdit} aria-label={`Edit ${c.name}`} title="Edit" className={quiet}><FiEdit2 aria-hidden /></button>
                    <button type="button" onClick={() => setConfirm(true)} aria-label={`Remove ${c.name}`} title="Remove" className={quiet}><FiTrash2 aria-hidden /></button>
                </>}
            </div>
        </li>
    );
}

function RuleRow({ r, view, call, onView }: { r: typeof RULES[number]; view: View; call: Call; onView: (v: View) => void }) {
    const rule = view.rules[r.id], l = r.limit;
    const saved = l ? String(rule[l.field]) : "";
    const [value, setValue] = useState(saved);
    const [error, setError] = useState("");
    useEffect(() => setValue(saved), [saved]);
    const save = (change: object) => { setError(""); call("post", "/rules", { [r.id]: change }).then(onView).catch(e => { setError(messageOf(e, "Couldn't save.")); setValue(saved); }); };
    return (
        <div>
            <ToggleRow id={`rule-${r.id}`} label={r.label} checked={rule.on} onChange={on => save({ on })}
                description={<>{r.text}{r.traffic && !view.analytics && <span className="text-amber-600 dark:text-amber-300"> Needs request analytics, which is off.</span>}</>} />
            {l && rule.on && <label className="mt-2 flex items-center gap-2 px-3 text-xs text-slate-600 dark:text-slate-300">{l.before}
                <input type="number" min={l.min} max={l.max} value={value} onChange={e => setValue(e.target.value)} onBlur={() => value !== saved && save({ [l.field]: Number(value) })}
                    onKeyDown={e => e.key === "Enter" && e.currentTarget.blur()} aria-label={`${r.label}: ${l.after}`} className={`${inputCls} !h-8 !w-24 !px-2`} />{l.after}</label>}
            {error && <p role="alert" className="mt-1 px-3 text-xs text-rose-600 dark:text-rose-300">{error}</p>}
        </div>
    );
}

export default function Alerts() {
    const { auth } = useAuth() as any;
    const { host, token } = auth.data;
    const [view, setView] = useState<View | null>(null);
    const [error, setError] = useState("");
    const [editing, setEditing] = useState<Channel | "new" | null>(null);
    const call = useMemo<Call>(() => (method, path, data) => axios.request({ method, url: `${host}/alerts${path}?scaleguard=true`, data, headers: { Authorization: token } }).then(r => r.data), [host, token]);
    const load = useCallback(() => { call("get", "").then(v => { setView(v); setError(""); }).catch(e => setError(messageOf(e, "Couldn't load the alerts."))); }, [call]);
    useEffect(() => { load(); const t = setInterval(load, 15000); return () => clearInterval(t); }, [load]);

    const none = view && !view.channels.length;
    const done = (v: View) => { setView(v); setEditing(null); };
    return (
        <div className="space-y-4 pb-14">
            <PageHeader icon={FiBell} eyebrow="Platform" title="Alerts" description="Get a message when something goes wrong, and another when it's over." />
            {error && <Problem text={error} />}
            {!view ? !error && <p className="text-sm text-slate-500">Loading…</p> : <>
                {!none && <Card icon={view.open.length ? FiAlertTriangle : FiCheck} title={view.open.length ? `Open problems (${view.open.length})` : "No open problems"}
                    description={view.open.length ? undefined : "Checked every 30 seconds."}>
                    {view.open.length > 0 && <ul className="space-y-3">{view.open.map(o => (
                        <li key={o.key} className="text-sm"><p className="font-medium text-rose-600 dark:text-rose-300">{o.title} <span className="text-xs font-normal text-slate-500">· started {ago(o.since)}</span></p>
                            <p className="text-xs text-slate-600 dark:text-slate-300">{o.detail}</p></li>))}</ul>}
                </Card>}
                <Card icon={FiSend} title="Where alerts go" description={none ? "Nothing is watched until you add a channel. A test message is sent before it's saved." : "Every channel gets every alert."}
                    right={!none && !editing && <button type="button" onClick={() => setEditing("new")} className={quiet}><FiPlus aria-hidden />Add</button>}>
                    {none || editing ? <ChannelForm key={editing && editing !== "new" ? editing.id : "new"} channel={editing && editing !== "new" ? editing : undefined} call={call} onDone={done} onCancel={none ? undefined : () => setEditing(null)} />
                        : <ul>{view.channels.map(c => <ChannelRow key={c.id} c={c} call={call} onView={setView} onEdit={() => setEditing(c)} />)}</ul>}
                </Card>
                <Card icon={FiSliders} title="What to tell me about" description="Changes save by themselves.">
                    <div className="grid gap-4 md:grid-cols-2">{RULES.map(r => <RuleRow key={r.id} r={r} view={view} call={call} onView={setView} />)}</div>
                </Card>
                {view.recent.length > 0 && <Card icon={FiClock} title="Recent alerts" description="The last 100, newest first.">
                    <ul>{view.recent.map((e, i) => (
                        <li key={i} className="flex flex-wrap items-baseline gap-x-3 gap-y-1 border-t border-slate-100 py-2 text-sm first:border-0 dark:border-white/[0.05]">
                            <Pill tone={e.kind === "ended" ? "good" : e.kind === "ongoing" ? "warn" : "bad"}>{e.kind === "ended" ? "Resolved" : e.kind === "ongoing" ? "Still open" : "Problem"}</Pill>
                            <span className="min-w-0 flex-1 basis-60"><span className="font-medium">{e.title}</span>{e.detail && <span className="block sg-caption">{e.detail}</span>}</span>
                            <time className="text-xs text-slate-500" title={new Date(e.ts).toLocaleString()}>{ago(e.ts)}</time>
                        </li>))}</ul>
                </Card>}
            </>}
        </div>
    );
}
