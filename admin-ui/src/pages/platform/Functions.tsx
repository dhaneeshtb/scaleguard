import { useCallback, useEffect, useMemo, useState } from "react";
import axios from "axios";
import CodeMirror from "@uiw/react-codemirror";
import { Link, useSearchParams } from "react-router-dom";
import { FiAlertTriangle, FiCheckCircle, FiCode, FiLink, FiLock, FiPlay, FiPlus, FiShield, FiTrash2, FiZap } from "react-icons/fi";
import { HiSparkles } from "react-icons/hi2";
import { useAuth } from "../../contexts/AuthContext";
import { Card, Field, PageHeader, Pill, SaveBar, Stat, ToggleRow, ago, fmt, inputCls } from "../../components/ui/controls";
import { useToast } from "../../components/ui/kit";

interface Def {
    id?: string; name: string; description?: string; code: string; enabled: boolean; methods: string[];
    timeoutMs: number; maxRequestBytes: number; maxResponseBytes: number; maxConcurrent: number; maxMemoryMb: number;
    networkEnabled: boolean; allowedHosts: string[]; allowPrivateNetworks: boolean; maxHttpCalls: number; maxHttpBytes: number;
    secrets: string[]; config: Record<string, string>;
    cache?: CacheCfg; routes?: { sourceId: string; name: string; host: string; path: string }[]; stats?: { inflight: number; total: number; failed: number };
}
interface CacheCfg { enabled: boolean; ttl: number; methods: string[]; pattern: string; keyHeaders: string[] }
interface Summary { id: string; name: string; description?: string; enabled: boolean; networkEnabled: boolean; methods: string[]; routes: number; total: number; failed: number; inflight: number; updated: number }
interface Overview { enabled: boolean; functions: Summary[]; secrets: string[]; limits: { maxTimeoutMs: number; maxBodyBytes: number }; defaults: Def }
interface Run { runId: string; at: number; method: string; path: string; status: number; ms: number; error?: string; detail?: string; logs: string[] }
interface TestResult { status: number; headers: Record<string, string>; body: string; error?: string; detail?: string; logs: string[]; ms: number; runId: string }

const METHODS = ["GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS"];
const clone = <T,>(x: T): T => JSON.parse(JSON.stringify(x));
const lines = (s: string) => s.split("\n").map(x => x.trim()).filter(Boolean);
const errText = (e: any, fb: string) => e?.response?.data?.message || fb;
const EXAMPLES: { name: string; code: string }[] = [
    { name: "Hello world", code: "// Whatever you return is the response (a Map or List becomes JSON).\nreturn [message: 'Hello from ScaleGuard', path: path, method: method]\n" },
    { name: "Echo the request", code: "// headers, query, body, method, path are ready-made variables.\nreturn [\n    method: method,\n    path: path,\n    query: query,                 // ?a=1&b=2  ->  [a:'1', b:'2']\n    userAgent: headers['user-agent'],\n    body: body                    // JSON -> Map/List, form -> Map, otherwise text\n]\n" },
    { name: "JSON API (GET + POST)", code: "if (method == 'GET') {\n    return [items: [[id: 1, name: 'one'], [id: 2, name: 'two']]]\n}\nif (method == 'POST') {\n    if (!body?.name) {\n        return res.status(400).json([error: 'name is required'])\n    }\n    return res.status(201).json([id: ctx.uuid(), name: body.name])\n}\nreturn res.status(405).json([error: 'use GET or POST'])\n" },
    { name: "Path parameter + headers", code: "// route /users/42  ->  id = 42\ndef id = path.tokenize('/').last()\nres.header('Cache-Control', 'max-age=60')\nreturn [user: id, requestedBy: headers['x-api-key'] ? 'api key' : 'anonymous']\n" },
    { name: "Redirect or plain text", code: "if (query.go) {\n    return res.redirect('https://example.com/' + ctx.urlEncode(query.go))\n}\nreturn res.text('ok\\n')\n" },
    { name: "Signed webhook (secret)", code: "// Tick the secret under Permissions first. Reads ctx.secret('WEBHOOK_KEY').\ndef expected = ctx.hmacSha256(ctx.secret('WEBHOOK_KEY'), rawBody)\nif (headers['x-signature'] != expected) {\n    log.warn('bad signature from ' + req.clientIp)\n    return res.status(401).json([error: 'bad signature'])\n}\nreturn [received: body]\n" },
    { name: "Call another API (needs network)", code: "// Turn on outbound network under Permissions.\ndef r = http.get('https://api.example.com/items/' + (query.id ?: '1'), [Accept: 'application/json'])\nif (!r.ok) {\n    return res.status(502).json([error: 'upstream ' + r.status])\n}\nreturn [upstream: r.json()]\n" },
];
const isDark = () => document.documentElement.classList.contains("dark");

export default function Functions() {
    const { auth } = useAuth() as any;
    const toast = useToast();
    const headers = useMemo(() => ({ Authorization: auth.data.token }), [auth]);
    const host = auth.data.host;
    const [params, setParams] = useSearchParams();
    const id = params.get("id");

    const [overview, setOverview] = useState<Overview | null>(null);
    const [def, setDef] = useState<Def | null>(null);
    const [saved, setSaved] = useState<string>("");
    const [saving, setSaving] = useState(false);
    const [hostsText, setHostsText] = useState("");
    const [configText, setConfigText] = useState("");
    const [check, setCheck] = useState<{ ok: boolean; error: string } | null>(null);
    const [sources, setSources] = useState<any[]>([]);
    const [attachTo, setAttachTo] = useState("");
    const [runs, setRuns] = useState<Run[]>([]);
    const [cache, setCache] = useState<CacheCfg>({ enabled: false, ttl: 60, methods: ["GET"], pattern: "/", keyHeaders: [] });
    const [cacheKeys, setCacheKeys] = useState("");
    const [secretName, setSecretName] = useState("");
    const [secretValue, setSecretValue] = useState("");

    const api = useCallback((method: string, path: string, data?: any) =>
        axios.request({ method, url: `${host}/functions${path}?scaleguard=true`, data, headers }), [host, headers]);

    const loadOverview = useCallback(async () => {
        const r = await api("get", "");
        setOverview(r.data);
        return r.data as Overview;
    }, [api]);

    const open = useCallback((d: Def) => {
        setDef(clone(d));
        setSaved(JSON.stringify(d));
        setHostsText((d.allowedHosts || []).join("\n"));
        setConfigText(Object.entries(d.config || {}).map(([k, v]) => `${k}=${v}`).join("\n"));
        setCheck(null);
        const c: CacheCfg = d.cache || { enabled: false, ttl: 60, methods: ["GET"], pattern: "/", keyHeaders: [] };
        setCache(c);
        setCacheKeys((c.keyHeaders || []).join(", "));
    }, []);

    useEffect(() => { loadOverview().catch(e => toast({ title: errText(e, "Couldn't load functions"), status: "error" })); }, []);
    useEffect(() => {
        axios.get(`${host}/config/sourcesystems?scaleguard=true`, { headers }).then(r => setSources(r.data.sourcesystems || [])).catch(() => { });
    }, [host, headers]);
    useEffect(() => {
        if (!id) return;
        api("get", `/${id}`).then(r => open(r.data)).catch(e => toast({ title: errText(e, "Function not found"), status: "error" }));
    }, [id]);
    useEffect(() => {
        if (!id) return;
        const t = setInterval(() => api("get", `/${id}/runs`).then(r => setRuns(r.data.runs)).catch(() => { }), 4000);
        api("get", `/${id}/runs`).then(r => setRuns(r.data.runs)).catch(() => { });
        return () => clearInterval(t);
    }, [id, api]);

    const current = useMemo<Def | null>(() => {
        if (!def) return null;
        const config: Record<string, string> = {};
        lines(configText).forEach(l => { const i = l.indexOf("="); if (i > 0) config[l.slice(0, i).trim()] = l.slice(i + 1).trim(); });
        return { ...def, allowedHosts: lines(hostsText), config };
    }, [def, hostsText, configText]);
    const dirty = !!current && JSON.stringify({ ...current, routes: undefined, stats: undefined }) !== JSON.stringify({ ...JSON.parse(saved || "{}"), routes: undefined, stats: undefined });

    const set = (patch: Partial<Def>) => setDef(d => (d ? { ...d, ...patch } : d));
    const num = (k: keyof Def) => (e: React.ChangeEvent<HTMLInputElement>) => set({ [k]: Number(e.target.value) } as any);

    const save = async () => {
        if (!current) return;
        setSaving(true);
        try {
            const r = current.id ? await api("post", `/${current.id}`, current) : await api("post", "", current);
            open(r.data);
            setParams({ id: r.data.id });
            loadOverview();
            toast({ title: "Function saved — live on every node", status: "success", duration: 2500 });
        } catch (e: any) {
            toast({ title: errText(e, "Couldn't save"), status: "error", duration: 8000 });
        } finally { setSaving(false); }
    };

    const create = () => {
        if (!overview) return;
        const d = { ...clone(overview.defaults), name: "", enabled: true } as Def;
        setParams({});
        open(d);
        setSaved("");
    };

    const remove = async () => {
        if (!current?.id || !window.confirm(`Delete function "${current.name}"?`)) return;
        try { await api("delete", `/${current.id}`); setParams({}); setDef(null); loadOverview(); }
        catch (e: any) { toast({ title: errText(e, "Couldn't delete"), status: "error" }); }
    };

    const runCheck = async () => {
        const r = await api("post", "/check", { code: current?.code });
        setCheck(r.data);
    };

    const attach = async () => {
        if (!current?.id || !attachTo) return;
        try {
            await api("post", `/${current.id}/attach`, { sourceId: attachTo });
            const r = await api("get", `/${current.id}`);
            setDef(d => (d ? { ...d, routes: r.data.routes } : d));
            loadOverview();
            toast({ title: "Route now answers with this function", status: "success" });
        } catch (e: any) { toast({ title: errText(e, "Couldn't attach"), status: "error" }); }
    };

    const saveCache = async () => {
        if (!current?.id) return;
        try {
            const r = await api("post", `/${current.id}/cache`, { ...cache, keyHeaders: cacheKeys.split(",").map(x => x.trim()).filter(Boolean) });
            setCache(r.data.cache);
            toast({ title: cache.enabled ? `Responses cached for ${cache.ttl}s` : "Caching turned off", status: "success", duration: 2500 });
        } catch (e: any) { toast({ title: errText(e, "Couldn't save caching"), status: "error" }); }
    };

    const addSecret = async () => {
        try {
            await api("put", `/secrets/${secretName}`, { value: secretValue });
            setSecretName(""); setSecretValue("");
            loadOverview();
        } catch (e: any) { toast({ title: errText(e, "Couldn't save the secret"), status: "error" }); }
    };

    // ---- test panel
    const [tm, setTm] = useState("GET");
    const [tpath, setTpath] = useState("/");
    const [tquery, setTquery] = useState("");
    const [theaders, setTheaders] = useState("");
    const [tbody, setTbody] = useState("");
    const [tres, setTres] = useState<TestResult | null>(null);
    const [testing, setTesting] = useState(false);
    const runTest = async () => {
        if (!current?.id) return;
        setTesting(true);
        const h: Record<string, string> = {};
        lines(theaders).forEach(l => { const i = l.indexOf(":"); if (i > 0) h[l.slice(0, i).trim()] = l.slice(i + 1).trim(); });
        try {
            const r = await api("post", `/${current.id}/test`, { method: tm, path: tpath, query: tquery, headers: h, body: tbody });
            setTres(r.data);
            api("get", `/${current.id}/runs`).then(x => setRuns(x.data.runs));
        } catch (e: any) { toast({ title: errText(e, "Test failed"), status: "error" }); }
        finally { setTesting(false); }
    };

    if (!overview) return <div className="p-4 text-slate-500">Loading…</div>;

    return (
        <div className="pb-14">
            <PageHeader icon={FiZap} eyebrow="Platform" title="Cloud functions"
                description="Small Groovy programs that answer a route directly — no backend needed. They run in a sandbox and can do only what you allow below."
                actions={<button type="button" onClick={create} className="inline-flex h-10 items-center gap-2 rounded-xl bg-gradient-to-r from-teal-400 to-cyan-400 px-4 text-sm font-semibold text-slate-950"><FiPlus /> New function</button>} />

            {!overview.enabled && (
                <div className="mb-4 rounded-xl border border-amber-500/30 bg-amber-500/10 p-4 text-sm text-amber-800 dark:text-amber-200">
                    Cloud functions are switched off on this server (<code>scaleguard.functions=false</code>). Routes that use them answer 503.
                </div>
            )}

            {!current && (
                <Card title="Functions" description="Pick one to edit, or create a new one.">
                    {overview.functions.length === 0 && <p className="text-sm text-slate-500">No functions yet.</p>}
                    <div className="divide-y divide-slate-200 dark:divide-white/10">
                        {overview.functions.map(f => (
                            <button key={f.id} type="button" onClick={() => setParams({ id: f.id })} className="flex w-full items-center justify-between gap-4 py-2 text-left">
                                <span className="min-w-0">
                                    <span className="block truncate text-base font-semibold text-slate-900 dark:text-white">{f.name}</span>
                                    <span className="block truncate text-xs text-slate-500">{f.description || "No description"} · {f.methods.length ? f.methods.join(", ") : "any method"}</span>
                                </span>
                                <span className="flex shrink-0 items-center gap-2">
                                    <Pill tone={f.enabled ? "good" : "muted"}>{f.enabled ? "enabled" : "disabled"}</Pill>
                                    {f.networkEnabled && <Pill tone="warn">network</Pill>}
                                    <Pill tone={f.routes ? "info" : "muted"}>{f.routes} route{f.routes === 1 ? "" : "s"}</Pill>
                                    <span className="text-xs tabular-nums text-slate-500">{fmt(f.total)} runs{f.failed ? `, ${fmt(f.failed)} failed` : ""}</span>
                                </span>
                            </button>
                        ))}
                    </div>
                </Card>
            )}

            {current && (
                <div className="space-y-4">
                    <Card title="Function" icon={FiCode} right={current.id && <button type="button" onClick={remove} className="inline-flex items-center gap-2 text-xs font-semibold text-rose-600"><FiTrash2 /> Delete</button>}>
                        <div className="grid gap-4 sm:grid-cols-2">
                            <Field label="Name" htmlFor="fn-name"><input id="fn-name" className={inputCls} value={current.name} onChange={e => set({ name: e.target.value })} /></Field>
                            <Field label="Description" htmlFor="fn-desc"><input id="fn-desc" className={inputCls} value={current.description || ""} onChange={e => set({ description: e.target.value })} /></Field>
                        </div>
                        <div className="mt-4"><ToggleRow id="fn-enabled" label="Enabled" description="A disabled function answers 503 on every route that uses it." checked={current.enabled} onChange={v => set({ enabled: v })} /></div>
                        <div className="mt-4">
                            <div className="grid gap-4 lg:grid-cols-[minmax(0,3fr)_minmax(0,2fr)]">
                                <div className="min-w-0">
                            <Field label="Code (Groovy)" hint={<>Ready-made variables: <code>method</code>, <code>path</code>, <code>headers</code>, <code>query</code>, <code>body</code> (JSON/form parsed), <code>rawBody</code>; plus <code>req</code>, <code>res</code>, <code>ctx</code>, <code>log</code>, <code>http</code>, <code>config</code>. Return a Map/List (JSON) or text, or use <code>res.status(201).json(…)</code>. Imports, classes, annotations, reflection, files, threads and System are not allowed.</>}>
                                <div className="overflow-hidden rounded-xl border border-slate-200 text-sm dark:border-white/10">
                                    <CodeMirror value={current.code} height="320px" theme={isDark() ? "dark" : "light"} onChange={v => set({ code: v })} />
                                </div>
                            </Field>
                            <div className="mt-2 flex flex-wrap items-center gap-4">
                                <select aria-label="Load an example" className="h-10 rounded-xl border border-slate-200 bg-transparent px-2 text-xs dark:border-white/10" value="" onChange={e => { const ex = EXAMPLES.find(x => x.name === e.target.value); if (ex && (current.code.trim() === "" || window.confirm("Replace the code with this example?"))) set({ code: ex.code }); }}>
                                    <option value="">Load an example…</option>
                                    {EXAMPLES.map(x => <option key={x.name} value={x.name}>{x.name}</option>)}
                                </select>
                                <button type="button" onClick={runCheck} className="h-10 rounded-xl border border-slate-200 px-3 text-xs font-semibold dark:border-white/10">Check code</button>
                                {check && (check.ok ? <Pill tone="good"><FiCheckCircle /> compiles</Pill> : <span className="text-xs text-rose-600">{check.error}</span>)}
                            </div>
                                </div>
                                <CodeChat code={current.code} onCode={code => { set({ code }); setCheck(null); }} runs={runs} host={host} headers={headers} />
                            </div>
                        </div>
                    </Card>

                    <Card title="Request & limits" icon={FiShield} description="Hard limits the sandbox enforces on every run.">
                        <Field label="HTTP methods" hint="Leave all unchecked to answer every method. Other methods get 405 with an Allow header; the script also sees req.method.">
                            <div className="flex flex-wrap gap-2">
                                {METHODS.map(m => (
                                    <label key={m} className="inline-flex items-center gap-2 rounded-lg border border-slate-200 px-3 py-1 text-xs dark:border-white/10">
                                        <input type="checkbox" checked={current.methods.includes(m)} onChange={e => set({ methods: e.target.checked ? [...current.methods, m] : current.methods.filter(x => x !== m) })} /> {m}
                                    </label>
                                ))}
                            </div>
                        </Field>
                        <div className="mt-4 grid gap-4 sm:grid-cols-3">
                            <Field label="Time limit (ms)" hint={`Max ${fmt(overview.limits.maxTimeoutMs)}`}><input type="number" className={inputCls} value={current.timeoutMs} onChange={num("timeoutMs")} /></Field>
                            <Field label="Max concurrent runs" hint="More are answered 503."><input type="number" className={inputCls} value={current.maxConcurrent} onChange={num("maxConcurrent")} /></Field>
                            <Field label="Allocation budget (MB)" hint="Stops runaway memory use."><input type="number" className={inputCls} value={current.maxMemoryMb} onChange={num("maxMemoryMb")} /></Field>
                            <Field label="Max request body (bytes)" hint="Larger requests get 413."><input type="number" className={inputCls} value={current.maxRequestBytes} onChange={num("maxRequestBytes")} /></Field>
                            <Field label="Max response body (bytes)" hint="Larger responses get 502."><input type="number" className={inputCls} value={current.maxResponseBytes} onChange={num("maxResponseBytes")} /></Field>
                        </div>
                    </Card>

                    <Card title="Permissions" icon={FiLock} description="Everything here is off by default. Review the code before you turn anything on.">
                        <div className="mb-4 flex gap-4 rounded-xl border border-amber-500/30 bg-amber-500/10 p-4 text-xs leading-relaxed text-amber-900 dark:text-amber-100">
                            <FiAlertTriangle className="mt-0.5 shrink-0 text-base" />
                            <span>The sandbox keeps functions away from the gateway's files, processes and settings, but it runs inside the gateway's JVM and is not a hard security boundary. Only let people you trust edit functions, read the code before enabling network access, and never give a function more than it needs. Outbound calls leave from this server's network position.</span>
                        </div>
                        <ToggleRow id="fn-net" label="Allow outbound network calls" description="Lets the function call other servers through the http client, only to the hosts listed below." checked={current.networkEnabled} onChange={v => set({ networkEnabled: v })} />
                        {current.networkEnabled && (
                            <div className="mt-4 space-y-4">
                                <Field label="Allowed hosts (one per line)" hint={<>Leave empty to allow any public host. To restrict: <code>[http://|https://]host[:port]</code>, no scheme means https on port 443, <code>*.example.com</code> matches subdomains; anything else is refused, including redirects. Private and metadata addresses are blocked either way.</>}>
                                    <textarea className={`${inputCls} h-28 py-2 font-mono`} value={hostsText} onChange={e => setHostsText(e.target.value)} placeholder={"api.example.com\nhttps://*.partner.io:8443"} />
                                </Field>
                                <ToggleRow id="fn-priv" label="Also allow private networks (danger)" description="Permits loopback, 10/8, 172.16/12, 192.168/16, CGNAT and IPv6 ULA targets — i.e. servers inside your network, or this gateway itself. Cloud-metadata and link-local addresses stay blocked." checked={current.allowPrivateNetworks} onChange={v => set({ allowPrivateNetworks: v })} />
                                <div className="grid gap-4 sm:grid-cols-2">
                                    <Field label="Max outbound calls per run"><input type="number" className={inputCls} value={current.maxHttpCalls} onChange={num("maxHttpCalls")} /></Field>
                                    <Field label="Max outbound response (bytes)"><input type="number" className={inputCls} value={current.maxHttpBytes} onChange={num("maxHttpBytes")} /></Field>
                                </div>
                            </div>
                        )}
                        <div className="mt-4">
                            <Field label="Secrets this function may read" hint="ctx.secret('NAME') returns the value only for the names ticked here. Values are write-only and shared across the cluster.">
                                <div className="flex flex-wrap gap-2">
                                    {overview.secrets.length === 0 && <span className="text-xs text-slate-500">No secrets defined yet.</span>}
                                    {overview.secrets.map(s => (
                                        <span key={s} className="inline-flex items-center gap-2 rounded-lg border border-slate-200 px-3 py-1 text-xs dark:border-white/10">
                                            <label className="inline-flex items-center gap-2"><input type="checkbox" checked={current.secrets.includes(s)} onChange={e => set({ secrets: e.target.checked ? [...current.secrets, s] : current.secrets.filter(x => x !== s) })} /> {s}</label>
                                            <button type="button" title="Delete secret" aria-label={`Delete secret ${s}`} className="text-rose-500" onClick={async () => { if (window.confirm(`Delete secret ${s} for all functions?`)) { await api("delete", `/secrets/${s}`); loadOverview(); } }}><FiTrash2 /></button>
                                        </span>
                                    ))}
                                </div>
                            </Field>
                            <div className="mt-2 flex flex-wrap gap-2">
                                <input aria-label="Secret name" className={`${inputCls} max-w-[200px]`} placeholder="NAME" value={secretName} onChange={e => setSecretName(e.target.value)} />
                                <input aria-label="Secret value" type="password" className={`${inputCls} max-w-[260px]`} placeholder="value (write-only)" value={secretValue} onChange={e => setSecretValue(e.target.value)} />
                                <button type="button" onClick={addSecret} disabled={!secretName || !secretValue} className="h-10 rounded-xl border border-slate-200 px-3 text-xs font-semibold disabled:opacity-50 dark:border-white/10">Save secret</button>
                            </div>
                        </div>
                        <div className="mt-4">
                            <Field label="Config values (KEY=value per line)" hint="Not secret. Read as config.KEY.">
                                <textarea className={`${inputCls} h-20 py-2 font-mono`} value={configText} onChange={e => setConfigText(e.target.value)} />
                            </Field>
                        </div>
                    </Card>

                    {current.id && (
                        <Card title="Routes" icon={FiLink} description="A route answered by this function never contacts a host group; auth, rate limits, WAF, IP rules, CORS and logging still apply.">
                            {(current.routes || []).map(r => <p key={r.sourceId} className="mb-1 text-sm"><Pill tone="info">route</Pill> {r.name || r.host} — {r.host}{r.path}</p>)}
                            {(current.routes || []).length === 0 && <p className="mb-2 text-sm text-slate-500">Not attached to a route yet.</p>}
                            <div className="mt-4 flex flex-wrap gap-2">
                                <select aria-label="Route" className={`${inputCls} max-w-sm`} value={attachTo} onChange={e => setAttachTo(e.target.value)}>
                                    <option value="">Choose a route…</option>
                                    {sources.map(s => <option key={s.id} value={s.id}>{s.name || s.host} — {s.host}{s.basePath || ""}</option>)}
                                </select>
                                <button type="button" onClick={attach} disabled={!attachTo || dirty} className="h-10 rounded-xl bg-slate-900 px-4 text-xs font-semibold text-white disabled:opacity-50 dark:bg-white dark:text-slate-900">Use for this route</button>
                            </div>
                            <p className="mt-2 text-xs text-slate-500">This replaces that route's current target. The URL and methods are the route's host and path plus the methods ticked above; to serve several URLs make one route per path.</p>
                        </Card>
                    )}

                    {current.id && (
                        <Card title="Response caching" icon={FiZap} description="Same cache as proxied targets: a matching request is answered from the cache without running the function until the TTL ends.">
                            <ToggleRow id="fn-cache" label="Cache responses" description="Only successful (2xx) answers are stored. Answers with Cache-Control: private / no-store / no-cache or Set-Cookie never are. Needs the function attached to a route; applies to every route that uses it." checked={cache.enabled} onChange={v => setCache({ ...cache, enabled: v })} />
                            {cache.enabled && (
                                <div className="mt-4 space-y-4">
                                    <div className="grid gap-4 sm:grid-cols-3">
                                        <Field label="TTL (seconds)" hint="How long an answer is reused."><input type="number" className={inputCls} value={cache.ttl} onChange={e => setCache({ ...cache, ttl: Number(e.target.value) })} /></Field>
                                        <Field label="Path starts with" hint="Only paths under this prefix are cached."><input className={inputCls} value={cache.pattern} onChange={e => setCache({ ...cache, pattern: e.target.value })} /></Field>
                                        <Field label="Methods">
                                            <div className="flex flex-wrap gap-2 pt-1">
                                                {["GET", "HEAD", "POST"].map(m => (
                                                    <label key={m} className="inline-flex items-center gap-2 text-xs"><input type="checkbox" checked={cache.methods.includes(m)} onChange={e => setCache({ ...cache, methods: e.target.checked ? [...cache.methods, m] : cache.methods.filter(x => x !== m) })} /> {m}</label>
                                                ))}
                                            </div>
                                        </Field>
                                    </div>
                                    <Field label="Also tell requests apart by these headers" hint="Comma separated. Requests are matched on method, host, full URL with query string and these headers. If the answer depends on who calls (tenant, language, API key), list that header, or it will be shared.">
                                        <input className={inputCls} value={cacheKeys} onChange={e => setCacheKeys(e.target.value)} placeholder="x-tenant, accept-language" />
                                    </Field>
                                </div>
                            )}
                            <button type="button" onClick={saveCache} disabled={(current.routes || []).length === 0} className="mt-4 h-10 rounded-xl border border-slate-200 px-4 text-xs font-semibold disabled:opacity-50 dark:border-white/10">Save caching</button>
                            {(current.routes || []).length === 0 && <span className="ml-3 text-xs text-slate-500">Attach a route first.</span>}
                        </Card>
                    )}

                    {current.id && (
                        <Card title="Test" icon={FiPlay} description="Runs the saved function on this node exactly as a real request would (same limits and permissions).">
                            <div className="grid gap-4 sm:grid-cols-[110px_1fr_1fr]">
                                <select aria-label="Method" className={inputCls} value={tm} onChange={e => setTm(e.target.value)}>{METHODS.map(m => <option key={m}>{m}</option>)}</select>
                                <input aria-label="Path" className={inputCls} value={tpath} onChange={e => setTpath(e.target.value)} placeholder="/path" />
                                <input aria-label="Query" className={inputCls} value={tquery} onChange={e => setTquery(e.target.value)} placeholder="a=1&b=2" />
                            </div>
                            <div className="mt-4 grid gap-4 sm:grid-cols-2">
                                <textarea aria-label="Headers" className={`${inputCls} h-24 py-2 font-mono`} value={theaders} onChange={e => setTheaders(e.target.value)} placeholder={"Header: value"} />
                                <textarea aria-label="Body" className={`${inputCls} h-24 py-2 font-mono`} value={tbody} onChange={e => setTbody(e.target.value)} placeholder='{"name": "test"}' />
                            </div>
                            <button type="button" onClick={runTest} disabled={testing || dirty} className="mt-4 inline-flex h-10 items-center gap-2 rounded-xl bg-gradient-to-r from-teal-400 to-cyan-400 px-4 text-sm font-semibold text-slate-950 disabled:opacity-50"><FiPlay /> {dirty ? "Save first" : "Run"}</button>
                            {tres && (
                                <div className="mt-4 space-y-2">
                                    <div className="flex items-center gap-2"><Pill tone={tres.status < 400 ? "good" : "bad"}>{tres.status}</Pill><span className="text-xs text-slate-500">{tres.ms} ms</span>{tres.error && <Pill tone="bad">{tres.error}</Pill>}</div>
                                    {tres.detail && <p className="text-xs text-rose-600">{tres.detail}</p>}
                                    <pre className="max-h-64 overflow-auto rounded-xl border border-slate-200 p-4 text-xs dark:border-white/10">{tres.body}</pre>
                                    {tres.logs.length > 0 && <pre className="max-h-40 overflow-auto rounded-xl bg-slate-100 p-4 text-xs dark:bg-white/5">{tres.logs.join("\n")}</pre>}
                                </div>
                            )}
                        </Card>
                    )}

                    {current.id && (
                        <Card title="Recent runs" description="The last 50 runs on this node (cluster nodes keep their own).">
                            <div className="mb-4 grid grid-cols-3 gap-4">
                                <Stat label="Total" value={fmt(current.stats?.total ?? 0)} /><Stat label="Failed" value={fmt(current.stats?.failed ?? 0)} tone={(current.stats?.failed ?? 0) > 0 ? "warn" : undefined} /><Stat label="Running" value={fmt(current.stats?.inflight ?? 0)} />
                            </div>
                            {runs.length === 0 && <p className="text-sm text-slate-500">No runs yet.</p>}
                            <div className="divide-y divide-slate-200 dark:divide-white/10">
                                {runs.map(r => (
                                    <details key={r.runId} className="py-2">
                                        <summary className="flex cursor-pointer items-center gap-2 text-xs">
                                            <Pill tone={r.status < 400 ? "good" : "bad"}>{r.status}</Pill><span className="font-mono">{r.method} {r.path}</span>
                                            <span className="text-slate-500">{r.ms} ms · {ago(r.at)}</span>{r.error && <Pill tone="bad">{r.error}</Pill>}
                                        </summary>
                                        {r.detail && <p className="mt-1 text-xs text-rose-600">{r.detail}</p>}
                                        {r.logs.length > 0 && <pre className="mt-1 overflow-auto rounded-lg bg-slate-100 p-2 text-xs dark:bg-white/5">{r.logs.join("\n")}</pre>}
                                    </details>
                                ))}
                            </div>
                        </Card>
                    )}
                    <button type="button" onClick={() => { setParams({}); setDef(null); }} className="text-xs font-semibold text-slate-500">← All functions</button>
                </div>
            )}
            <SaveBar dirty={dirty || (!!current && !current.id)} saving={saving} onSave={save} onDiscard={() => { if (id) { api("get", `/${id}`).then(r => open(r.data)); } else { setDef(null); } }} label={current?.id ? "Save changes" : "Create function"} />
        </div>
    );
}


interface ChatItem { who: "you" | "ai"; text: string; error?: string; before?: string; after?: string; undone?: boolean }

/** The assistant beside the code: what it writes goes into the editor, unsaved, and each change can be taken back. It sees only the code and the failed runs. */
function CodeChat({ code, onCode, runs, host, headers }: { code: string; onCode: (code: string) => void; runs: Run[]; host: string; headers: Record<string, string> }) {
    const [items, setItems] = useState<ChatItem[]>([]);
    const [text, setText] = useState("");
    const [busy, setBusy] = useState(false);
    const [noKey, setNoKey] = useState(false);
    const failed = runs.filter(r => r.error || r.status >= 500).slice(0, 3);
    const examples = ["Return 400 when the body has no email", "Answer only GET and POST", "Explain this code", ...(failed.length ? ["Why did the last runs fail?"] : [])];

    const send = async (message: string) => {
        if (!message.trim() || busy) return;
        setBusy(true);
        setText("");
        setItems(l => [...l, { who: "you", text: message.trim() }]);
        try {
            const r = await axios.post(`${host}/assistant/code?scaleguard=true`, {
                instruction: message.trim(), code,
                runs: failed.map(f => `${f.method} ${f.path} → ${f.status}: ${f.error || ""} ${f.detail || ""}\n${(f.logs || []).join("\n")}`).join("\n\n"),
            }, { headers });
            const made: string | undefined = r.data.code;
            if (made !== undefined && made !== code) onCode(made);
            setItems(l => [...l, { who: "ai", text: r.data.summary, error: r.data.error, ...(made !== undefined && made !== code ? { before: code, after: made } : {}) }]);
        } catch (e: any) {
            const m = e?.response?.data?.message || (e?.response ? "The assistant couldn't answer." : "Can't reach ScaleGuard.");
            setNoKey(/API key/i.test(m));
            setItems(l => [...l, { who: "ai", text: "", error: m }]);
        } finally { setBusy(false); }
    };
    const undo = (i: number) => { onCode(items[i].before!); setItems(l => l.map((x, n) => n === i ? { ...x, undone: true } : x)); };
    const last = items.reduce((n, x, i) => x.after !== undefined ? i : n, -1);

    return (
        <section aria-label="Assistant" className="flex h-[420px] min-w-0 flex-col rounded-xl border border-slate-200 dark:border-white/10 lg:h-auto lg:min-h-[420px]">
            <h3 className="flex items-center gap-2 border-b border-slate-200 px-3 py-2 text-xs font-semibold text-slate-700 dark:border-white/10 dark:text-slate-200"><HiSparkles className="text-teal-500" aria-hidden />Assistant</h3>
            <div className="min-h-0 flex-1 space-y-3 overflow-y-auto p-3" aria-live="polite">
                {!items.length && <>
                    <p className="text-xs leading-relaxed text-slate-500 dark:text-slate-400">Say what the function should do. The code on the left is rewritten, and nothing is saved until you press Save.</p>
                    <div className="grid gap-2">{examples.map(x => <button key={x} type="button" disabled={busy} onClick={() => send(x)}
                        className="rounded-lg border border-slate-200 px-3 py-1.5 text-left text-xs text-slate-700 hover:border-teal-400/60 dark:border-white/10 dark:text-slate-200">{x}</button>)}</div>
                </>}
                {items.map((it, i) => it.who === "you"
                    ? <div key={i} className="flex justify-end"><p className="max-w-[90%] whitespace-pre-wrap break-words rounded-lg bg-slate-100 px-3 py-1.5 text-xs text-slate-900 dark:bg-white/[0.07] dark:text-white">{it.text}</p></div>
                    : <div key={i} className="space-y-1.5 text-xs">
                        {it.text && <p className="whitespace-pre-wrap break-words leading-relaxed text-slate-800 dark:text-slate-100">{it.text}</p>}
                        {it.after !== undefined && <p className="flex flex-wrap items-center gap-2 text-slate-500 dark:text-slate-400">
                            {it.undone ? "Taken back." : <><FiCheckCircle className="text-emerald-500" aria-hidden />In the editor, not saved yet.</>}
                            {!it.undone && i === last && code === it.after && <button type="button" onClick={() => undo(i)} className="font-semibold underline">Undo</button>}
                        </p>}
                        {it.error && <p role="alert" className="break-words text-rose-600 dark:text-rose-300">{it.after !== undefined ? "It doesn't compile yet: " : ""}{it.error}</p>}
                        {noKey && it.error && i === items.length - 1 && <Link className="underline" to="/assistant">Add an AI key on the Assistant page</Link>}
                    </div>)}
                {busy && <p className="flex items-center gap-2 text-xs text-slate-500 dark:text-slate-400"><span className="h-3 w-3 animate-spin rounded-full border-2 border-slate-300 border-t-teal-500 motion-reduce:animate-none" />Writing…</p>}
            </div>
            <form onSubmit={e => { e.preventDefault(); send(text); }} className="flex items-end gap-2 border-t border-slate-200 p-2 dark:border-white/10">
                <textarea aria-label="Ask the assistant about this code" rows={Math.min(4, text.split("\n").length)} maxLength={2000} value={text} onChange={e => setText(e.target.value)}
                    onKeyDown={e => { if (e.key === "Enter" && !e.shiftKey && !e.nativeEvent.isComposing) { e.preventDefault(); send(text); } }}
                    placeholder="Describe a change, or ask" className={`${inputCls} !h-auto min-h-[36px] resize-none !px-3 !py-2 text-xs`} />
                <button type="submit" disabled={busy || !text.trim()} aria-label="Send" className="h-9 shrink-0 rounded-xl bg-gradient-to-r from-teal-400 to-cyan-400 px-3 text-xs font-semibold text-slate-950 disabled:opacity-60">Send</button>
            </form>
        </section>
    );
}
