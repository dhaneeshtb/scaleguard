import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { Link as RouterLink, useNavigate } from "react-router-dom";
import axios from "axios";
import { AnimatePresence, motion } from "framer-motion";
import {
    FiAlertCircle, FiArrowLeft, FiArrowRight, FiCheck, FiChevronDown, FiCornerDownLeft, FiLayers,
    FiLock, FiPlus, FiRotateCcw, FiServer, FiShield, FiTrash2, FiZap, FiGitBranch, FiRadio, FiClock, FiCopy, FiTrendingUp,
    FiCode, FiCpu, FiExternalLink, FiRefreshCw, FiSearch,
} from "react-icons/fi";
import type { IconType } from "react-icons";
import { formatData, getBaseSchema, updateSource } from "./sourceupdate";
import { useAuth } from "../contexts/AuthContext";
import { Switch, useToast } from "./ui/kit";

export type EntityType = "sourcesystems" | "targetsystems" | "hostgroups";

const META: Record<EntityType, { noun: string; icon: IconType; tint: string; blurb: string }> = {
    sourcesystems: { noun: "Source system", icon: FiServer, tint: "from-cyan-400 to-teal-400", blurb: "Where traffic arrives: the hostname, port and path ScaleGuard listens on." },
    targetsystems: { noun: "Target system", icon: FiLayers, tint: "from-violet-400 to-indigo-400", blurb: "Where traffic goes: an upstream route backed by a host group." },
    hostgroups: { noun: "Host group member", icon: FiGitBranch, tint: "from-amber-400 to-orange-400", blurb: "One upstream server inside a host group, with its health check and weight." },
};

// ---------- value helpers ----------
const isTrue = (v: any) => v === true || v === "true";
/** Protocol switches default to on: only an explicit false turns them off. */
const isOn = (v: any) => v !== false && v !== "false";
/** Optional numbers: blank and negative mean "use the default" (sent as -1 so a saved override can be cleared). */
/** A route's login protection (server: LoginGuard.Config). Off by default; existing routes have none. */
const LOGIN_DEFAULTS = { enabled: false, paths: "", failStatuses: "401,403", maxFailures: 5, windowMinutes: 10, banAfter: 20, banMinutes: 60,
    wafBanAfter: 0, challenge: false, countries: "", countryMode: "allow", alertWebhook: "" };
const loginOf = (d: any) => ({ ...LOGIN_DEFAULTS, ...(d?.loginGuard || {}) });
/** A route's bot check (server: BotCheck.Config). Off by default; existing routes have none. */
const BOT_DEFAULTS = { enabled: false, type: "puzzle", paths: "", except: "" };
const botOf = (d: any) => ({ ...BOT_DEFAULTS, ...(d?.botCheck || {}) });
/** Sign-in in front of a route (server: SignIn.Config). Off by default; existing routes have none. */
const SIGNIN_DEFAULTS = { enabled: false, issuer: "", clientId: "", clientSecret: "", allow: "", paths: "", except: "", sessionHours: 12 };
/** The one question of the Sign-in section: what each answer does and when to pick it. */
const SIGNIN_CHOICES = [
    { value: "none", label: "Leave it as it is", what: "ScaleGuard does nothing about sign-in on this route.",
      when: "the route is public, is an API with its own tokens, or you are not sure yet." },
    { value: "protect", label: "Yes, it has its own login page. Protect it", what: "Users sign in exactly as before. ScaleGuard watches the login pages and slows down or blocks password guessing, bots and unwanted countries.",
      when: "the application already asks for a user name and password (a shop, a dashboard, WordPress, your own app)." },
    { value: "add", label: "No, it has none. Add a sign-in in front", what: "Visitors sign in with your provider (Google, Microsoft Entra, Okta, Keycloak or any OpenID Connect provider) before they reach the application. It needs no change and gets who signed in in the headers X-Forwarded-Email and X-Forwarded-User.",
      when: "the application is open to anyone who has the address (an internal tool, a staging site, a dashboard without accounts)." },
];
const signInOf = (d: any) => ({ ...SIGNIN_DEFAULTS, ...(d?.signIn || {}) });
/** Kinds of crawler a route can refuse (server: Crawlers.Policy). Search engines aren't among them. */
const CRAWLER_KINDS = [
    { key: "aiTraining", category: "ai_training", label: "AI training crawlers", hint: "Collect pages to train AI models and send no visitors. GPTBot, ClaudeBot, CCBot, Bytespider." },
    { key: "aiSearch", category: "ai_search", label: "AI search crawlers", hint: "Index pages so an AI assistant can cite and link them. OAI-SearchBot, PerplexityBot." },
    { key: "aiAssistants", category: "ai_user", label: "AI assistants fetching for a person", hint: "Read a page because someone just asked about it. ChatGPT-User, Claude-User." },
    { key: "seoTools", category: "seo_tool", label: "SEO tools", hint: "Backlink and ranking crawlers. AhrefsBot, SemrushBot." },
] as const;
const NUM_LOGIN = ["maxFailures", "windowMinutes", "banAfter", "banMinutes", "wafBanAfter"] as const;

const NUMERIC_DEFAULTS = ["connectTimeoutMs", "readTimeoutSeconds", "retries", "maxConns", "maxFails", "failTimeoutSeconds",
    "cbErrorPercent", "cbMinRequests", "cbWindowSeconds", "cbOpenSeconds", "lastGoodTtlSeconds", "healthIntervalSeconds", "slowStartSeconds", "keepaliveConnections"];
/** Loose IPv4/IPv6 address or CIDR check (the server validates precisely). */
const isCidr = (x: string) => {
    const [ip, bits, extra] = x.split("/");
    if (extra !== undefined || (bits !== undefined && !/^\d{1,3}$/.test(bits))) return false;
    if (/^\d{1,3}(\.\d{1,3}){3}$/.test(ip)) return ip.split(".").every(n => Number(n) <= 255) && (bits === undefined || Number(bits) <= 32);
    return /^[0-9a-fA-F:]+(\.\d{1,3}){0,4}$/.test(ip) && ip.includes(":") && (bits === undefined || Number(bits) <= 128);
};
const numText = (v: any) => (v === null || v === undefined || v === "" || Number(v) < 0 ? "" : String(v));
const asText = (v: any) => (v === null || v === undefined ? "" : String(v));
const parseMaybeJSON = (v: any, fallback: any) => {
    if (v === null || v === undefined || v === "") return fallback;
    if (typeof v === "object") return v;
    try { return JSON.parse(v); } catch { return fallback; }
};
const defaultPort = (scheme: string) => (scheme === "https" ? "443" : scheme === "http" ? "80" : "");

// ---------- small UI atoms ----------
const inputCls =
    "w-full h-11 rounded-xl border bg-white/80 px-4 text-base text-slate-900 outline-none transition " +
    "placeholder:text-slate-400 focus:border-teal-400 focus:ring-4 focus:ring-teal-400/15 " +
    "dark:bg-slate-950/40 dark:text-white";
const okBorder = "border-slate-200 dark:border-white/10";
const errBorder = "border-rose-400/70 dark:border-rose-400/60";

function Field({ label, required, hint, error, children, htmlFor, span = 1 }: {
    label: string; required?: boolean; hint?: React.ReactNode; error?: string; children: React.ReactNode; htmlFor?: string; span?: 1 | 2;
}) {
    return (
        <div className={`min-w-0 ${span === 2 ? "sm:col-span-2" : ""}`}>
            <label htmlFor={htmlFor} className="mb-2 flex items-center gap-1 text-xs font-medium text-slate-700 dark:text-slate-300">
                {label}{required && <span className="text-rose-400">*</span>}
            </label>
            {children}
            {error
                ? <p className="mt-2 flex items-center gap-1 text-xs text-rose-500 dark:text-rose-300"><FiAlertCircle className="shrink-0" />{error}</p>
                : hint ? <p className="mt-2 text-xs leading-relaxed text-slate-500 dark:text-slate-400">{hint}</p> : null}
        </div>
    );
}

function TextInput({ id, value, onChange, placeholder, error, mono, list, type = "text", inputMode }: {
    id: string; value: any; onChange: (v: string) => void; placeholder?: string; error?: boolean; mono?: boolean; list?: string; type?: string; inputMode?: any;
}) {
    return (
        <input id={id} type={type} inputMode={inputMode} list={list} value={asText(value)} placeholder={placeholder}
            onChange={e => onChange(e.target.value)} autoComplete="off" spellCheck={false}
            className={`${inputCls} ${error ? errBorder : okBorder} ${mono ? "font-mono text-sm" : ""}`} />
    );
}

function Segmented<T extends string>({ value, options, onChange, id }: { value: T; options: { value: T; label: string; sub?: string }[]; onChange: (v: T) => void; id: string }) {
    return (
        <div id={id} role="radiogroup" className="flex flex-wrap gap-1 rounded-xl border border-slate-200 bg-slate-100/70 p-1 dark:border-white/10 dark:bg-white/[0.03]">
            {options.map(o => {
                const active = o.value === value;
                return (
                    <button key={o.value} type="button" role="radio" aria-checked={active} onClick={() => onChange(o.value)}
                        className={`relative flex-1 whitespace-nowrap rounded-lg px-3 py-2 text-sm font-semibold transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-teal-400 ${active ? "text-slate-900 dark:text-white" : "text-slate-500 hover:text-slate-800 dark:text-slate-400 dark:hover:text-slate-200"}`}>
                        {active && <motion.span layoutId={`seg-${id}`} className="absolute inset-0 rounded-lg bg-white shadow-sm ring-1 ring-slate-200 dark:bg-slate-800 dark:ring-white/10" transition={{ type: "spring", stiffness: 500, damping: 38 }} />}
                        <span className="relative uppercase tracking-wide">{o.label}</span>
                        {o.sub && <span className="relative mt-0.5 block text-2xs font-normal normal-case tracking-normal text-slate-400">{o.sub}</span>}
                    </button>
                );
            })}
        </div>
    );
}

function Toggle({ id, label, description, checked, onChange, disabled, badge }: { id: string; label: string; description?: React.ReactNode; checked: boolean; onChange: (v: boolean) => void; disabled?: boolean; badge?: React.ReactNode }) {
    return (
        <label htmlFor={id} className={`flex items-start justify-between gap-4 rounded-xl border border-slate-200 bg-white/60 p-4 transition-colors dark:border-white/10 dark:bg-white/[0.02] sm:col-span-2 ${disabled ? "cursor-not-allowed opacity-55" : "cursor-pointer hover:border-teal-400/40"}`}>
            <span className="min-w-0">
                <span className="flex flex-wrap items-center gap-2 text-sm font-medium text-slate-800 dark:text-slate-100">{label}{badge}</span>
                {description && <span className="mt-0.5 block text-xs leading-relaxed text-slate-500 dark:text-slate-400">{description}</span>}
            </span>
            <Switch id={id} checked={checked} disabled={disabled} onChange={e => onChange(e.target.checked)} className="mt-0.5" />
        </label>
    );
}

const CAPTCHAS = [{ value: "turnstile", label: "Turnstile" }, { value: "hcaptcha", label: "hCaptcha" }, { value: "recaptcha", label: "reCAPTCHA v2" }] as const;

/** The CAPTCHA account all routes share. The secret is stored encrypted and never comes back. */
function CaptchaKeys() {
    const { auth } = useAuth() as any;
    const call = useCallback((method: "get" | "post" | "delete", data?: object) =>
        axios.request({ method, url: `${auth.data.host}/botcheck?scaleguard=true`, data, headers: { Authorization: auth.data.token } }).then(r => r.data), [auth]);
    const [saved, setSaved] = useState<{ provider?: string; siteKey?: string; secretSaved: boolean } | null>(null);
    const [f, setF] = useState({ provider: "turnstile", siteKey: "", secret: "" });
    const [state, setState] = useState<{ busy?: boolean; error?: string; done?: string }>({});
    const show = useCallback((v: any) => { setSaved(v); setF({ provider: v.provider || "turnstile", siteKey: v.siteKey || "", secret: "" }); }, []);
    useEffect(() => { call("get").then(show).catch(() => setState({ error: "Couldn't load the CAPTCHA keys." })); }, [call, show]);
    const run = (method: "post" | "delete", done: string) => {
        setState({ busy: true });
        call(method, method === "post" ? f : undefined).then(v => { show(v); setState({ done }); })
            .catch(e => setState({ error: e?.response?.data?.message || "Couldn't save the keys." }));
    };
    const keep = saved?.secretSaved && saved.provider === f.provider;
    return (
        <div className="grid min-w-0 gap-4 rounded-xl border border-slate-200 p-4 dark:border-white/10 sm:col-span-2 sm:grid-cols-2">
            <p className="text-xs text-slate-500 dark:text-slate-400 sm:col-span-2">
                <span className="font-medium text-slate-800 dark:text-slate-100">CAPTCHA keys, shared by all routes.</span> Create them in your account at the provider and add this route's host name there.
                {saved && !saved.secretSaved && " Until they are saved, visitors get the puzzle instead."}
            </p>
            <Field label="Provider" htmlFor="f-cap-provider" span={2}>
                <Segmented id="f-cap-provider" value={f.provider} onChange={v => setF({ ...f, provider: v })} options={[...CAPTCHAS]} />
            </Field>
            <Field label="Site key" htmlFor="f-cap-site"><TextInput id="f-cap-site" value={f.siteKey} onChange={v => setF({ ...f, siteKey: v.trim() })} mono /></Field>
            <Field label="Secret key" htmlFor="f-cap-secret" hint="Stored encrypted and never shown again.">
                <TextInput id="f-cap-secret" type="password" value={f.secret} onChange={v => setF({ ...f, secret: v.trim() })} placeholder={keep ? "Saved" : ""} mono />
            </Field>
            <div className="flex flex-wrap items-center gap-3 sm:col-span-2">
                <button type="button" disabled={state.busy || !f.siteKey || (!f.secret && !keep)} onClick={() => run("post", "Keys saved.")}
                    className="h-9 rounded-xl border border-slate-200 px-3 text-sm font-medium text-slate-700 hover:bg-slate-100 disabled:opacity-50 dark:border-white/10 dark:text-slate-200 dark:hover:bg-white/5">Save keys</button>
                {saved?.secretSaved && <button type="button" disabled={state.busy} onClick={() => run("delete", "Keys removed. Routes that ask for a CAPTCHA use the puzzle now.")}
                    className="h-9 rounded-xl px-3 text-sm font-medium text-rose-600 hover:bg-rose-50 disabled:opacity-50 dark:text-rose-300 dark:hover:bg-rose-500/10">Remove keys</button>}
                <span role="status" className={`text-xs ${state.error ? "text-rose-600 dark:text-rose-300" : "text-slate-500 dark:text-slate-400"}`}>{state.error || state.done}</span>
            </div>
        </div>
    );
}

function BotCheckFields({ value, onChange, errors }: { value: any; onChange: (v: any) => void; errors: { paths?: string; except?: string } }) {
    const put = (k: string, v: any) => onChange({ ...value, [k]: v });
    return (<>
        <Toggle id="f-bot-on" label="Check for bots" checked={isTrue(value.enabled)} onChange={v => put("enabled", v)}
            description="Search engines proved by their network (Google, Bing, Apple, Yandex, Baidu and others) always get through, as do robots.txt and sitemaps, so the site stays in search results. Other programs get 403: API clients, mobile apps, webhooks and AI crawlers. List their paths below, or check only some paths." />
        {isTrue(value.enabled) && (<>
            <Field label="Kind of check" htmlFor="f-bot-type" span={2} hint={value.type === "captcha" ? "Stops more bots. The provider sees your visitors." : "The browser solves it by itself in under a second. Nothing leaves your site."}>
                <Segmented id="f-bot-type" value={value.type === "captcha" ? "captcha" : "puzzle"} onChange={v => put("type", v)} options={[{ value: "puzzle", label: "Invisible puzzle" }, { value: "captcha", label: "CAPTCHA" }]} />
            </Field>
            {value.type === "captcha" && <CaptchaKeys />}
            <Field label="Only these paths" htmlFor="f-bot-paths" error={errors.paths} hint={<>Comma-separated, like <span className="font-mono">/search, /cart</span>. Blank is the whole route.</>}>
                <TextInput id="f-bot-paths" value={value.paths} onChange={v => put("paths", v)} placeholder="Whole route" mono error={!!errors.paths} />
            </Field>
            <Field label="Never these paths" htmlFor="f-bot-except" error={errors.except} hint={<>For APIs, webhooks and pages AI crawlers should read. <span className="font-mono">*</span> matches anything.</>}>
                <TextInput id="f-bot-except" value={value.except} onChange={v => put("except", v)} placeholder="/api, /webhooks" mono error={!!errors.except} />
            </Field>
        </>)}
    </>);
}

/** Sign-in with an OpenID Connect provider before visitors reach the route. The secret is write-only: a saved one shows as "Saved". */
function SignInFields({ value, onChange, callback }: { value: any; onChange: (v: any) => void; callback: string }) {
    const put = (k: string, v: any) => onChange({ ...value, [k]: v });
    const saved = asText(value.clientSecret).startsWith("enc:");
    return (<>
        {isTrue(value.enabled) && (<>
            <Field label="Address to register at the provider" htmlFor="f-signin-callback" span={2} hint="Add this as an allowed redirect URI where you create the client ID.">
                <input id="f-signin-callback" readOnly value={callback} onFocus={e => e.currentTarget.select()} className={`${inputCls} ${okBorder} font-mono text-sm`} />
            </Field>
            <Field label="Provider's issuer URL" htmlFor="f-signin-issuer" span={2} hint={<>Google: <span className="font-mono">https://accounts.google.com</span>. Microsoft: <span className="font-mono">https://login.microsoftonline.com/TENANT/v2.0</span>.</>}>
                <TextInput id="f-signin-issuer" value={value.issuer} onChange={v => put("issuer", v)} placeholder="https://accounts.google.com" mono />
            </Field>
            <Field label="Client ID" htmlFor="f-signin-id"><TextInput id="f-signin-id" value={value.clientId} onChange={v => put("clientId", v)} mono /></Field>
            <Field label="Client secret" htmlFor="f-signin-secret" hint="Stored encrypted and never shown again.">
                <input id="f-signin-secret" type="password" autoComplete="off" value={saved ? "" : asText(value.clientSecret)} placeholder={saved ? "Saved. Type to replace it" : ""} onChange={e => put("clientSecret", e.target.value)} className={`${inputCls} ${okBorder} font-mono text-sm`} />
            </Field>
            <Field label="Who may come in" htmlFor="f-signin-allow" span={2} hint={<>E-mail addresses and domains, comma-separated, like <span className="font-mono">ann@example.com, @example.com</span>. Blank lets in anyone the provider signs in, which for Google is anyone with a Google account.</>}>
                <TextInput id="f-signin-allow" value={value.allow} onChange={v => put("allow", v)} placeholder="@example.com" mono />
            </Field>
            <Field label="Only these paths" htmlFor="f-signin-paths" hint="Blank is the whole route."><TextInput id="f-signin-paths" value={value.paths} onChange={v => put("paths", v)} placeholder="Whole route" mono /></Field>
            <Field label="Never these paths" htmlFor="f-signin-except" hint="For webhooks, health checks and APIs with their own keys."><TextInput id="f-signin-except" value={value.except} onChange={v => put("except", v)} placeholder="/health, /webhooks" mono /></Field>
            <Field label="Stay signed in for" htmlFor="f-signin-hours" hint={<>Signing out: <span className="font-mono">/.scaleguard/signin/logout</span>.</>}>
                <span className="flex items-center gap-2">
                    <input id="f-signin-hours" inputMode="numeric" value={asText(value.sessionHours)} onChange={e => put("sessionHours", Number(e.target.value.replace(/[^\d]/g, "")) || 0)} className={`${inputCls} ${okBorder} w-24 font-mono text-sm`} />
                    <span className="text-xs text-slate-500">hours</span>
                </span>
            </Field>
        </>)}
    </>);
}

/** Allow or block per kind of crawler, and the robots.txt lines that say the same. Blocking is enforced with 403 whatever robots.txt says. */
function CrawlerFields({ value, onChange, host, token }: { value: any; onChange: (v: any) => void; host: string; token: string }) {
    const [known, setKnown] = useState<{ name: string; category: string }[]>([]);
    useEffect(() => { axios.get(`${host}/analytics/crawlers?scaleguard=true`, { headers: { Authorization: token } }).then(r => setKnown(r.data?.crawlers || [])).catch(() => undefined); }, [host, token]);
    const blocked = CRAWLER_KINDS.filter(k => value?.[k.key] === "block");
    const robots = blocked.flatMap(k => known.filter(c => c.category === k.category).map(c => `User-agent: ${c.name}`)).concat(blocked.length ? ["Disallow: /"] : []).join("\n");
    return (<>
        <p className="col-span-2 text-xs leading-relaxed text-slate-500 dark:text-slate-400">Search engines such as Google and Bing have no switch here: they are never blocked, so the site keeps its place in search results.</p>
        {CRAWLER_KINDS.map(k => (
            <Field key={k.key} label={k.label} htmlFor={`f-crawl-${k.key}`} span={2} hint={k.hint}>
                <Segmented id={`f-crawl-${k.key}`} value={value?.[k.key] === "block" ? "block" : "allow"} onChange={v => onChange({ aiTraining: "allow", aiSearch: "allow", aiAssistants: "allow", seoTools: "allow", ...(value || {}), [k.key]: v })}
                    options={[{ value: "allow", label: "Allow" }, { value: "block", label: "Block" }]} />
            </Field>))}
        {blocked.length > 0 && known.length > 0 && <Field label="Also say it in robots.txt" htmlFor="f-crawl-robots" span={2}
            hint={<>Blocked crawlers get 403 from ScaleGuard either way. Adding these lines to your site's <span className="font-mono">robots.txt</span> tells the well-behaved ones not to try.{value?.aiSearch === "block" || value?.aiAssistants === "block" ? " Blocking AI search or assistants means AI answers stop citing this site." : ""}</>}>
            <textarea id="f-crawl-robots" readOnly rows={Math.min(8, robots.split("\n").length)} value={robots} onFocus={e => e.currentTarget.select()} className={`${inputCls} ${okBorder} !h-auto py-2 font-mono text-xs`} />
        </Field>}
    </>);
}

/** Small monospace tag. */
function Tag({ children }: { children: React.ReactNode }) {
    return <span className="rounded-md border border-slate-200 bg-slate-50 px-1.5 py-px font-mono text-2xs font-medium text-slate-500 dark:border-white/10 dark:bg-white/[0.04] dark:text-slate-400">{children}</span>;
}

/** Optional number with a default shown as the placeholder; blank = default. */
function OptionalNumber({ id, value, onChange, placeholder, unit }: { id: string; value: any; onChange: (v: number | null) => void; placeholder: string; unit?: string }) {
    return (
        <div className="flex items-center gap-2">
            <input id={id} inputMode="numeric" value={numText(value)} placeholder={placeholder} autoComplete="off"
                onChange={e => { const t = e.target.value.replace(/[^\d]/g, ""); onChange(t === "" ? null : parseInt(t, 10)); }}
                className={`${inputCls} ${okBorder} font-mono text-sm`} />
            {unit && <span className="shrink-0 text-xs text-slate-500">{unit}</span>}
        </div>
    );
}

function SelectInput({ id, value, onChange, children, error }: { id: string; value: any; onChange: (v: string) => void; children: React.ReactNode; error?: boolean }) {
    return (
        <div className="relative">
            <select id={id} value={asText(value)} onChange={e => onChange(e.target.value)}
                className={`${inputCls} ${error ? errBorder : okBorder} appearance-none pr-10`}>
                {children}
            </select>
            <FiChevronDown className="pointer-events-none absolute right-3.5 top-1/2 -translate-y-1/2 text-slate-400" />
        </div>
    );
}

function Section({ id, icon: Icon, title, description, children, collapsible, defaultOpen = true, badge }: {
    id: string; icon: IconType; title: string; description?: React.ReactNode; children: React.ReactNode; collapsible?: boolean; defaultOpen?: boolean; badge?: React.ReactNode;
}) {
    const [open, setOpen] = useState(defaultOpen);
    const header = (
        <div className="flex items-start gap-4">
            <span className="mt-0.5 flex h-8 w-8 shrink-0 items-center justify-center rounded-lg border border-slate-200 bg-white text-slate-500 dark:border-white/10 dark:bg-white/[0.03] dark:text-slate-300"><Icon className="text-base" /></span>
            <div className="min-w-0 flex-1 text-left">
                <h2 className="flex items-center gap-2 text-base font-semibold text-slate-900 dark:text-white">{title}{badge}</h2>
                {description && <p className="mt-0.5 text-xs text-slate-500 dark:text-slate-400">{description}</p>}
            </div>
            {collapsible && <FiChevronDown className={`mt-2 text-slate-400 transition-transform ${open ? "rotate-180" : ""}`} />}
        </div>
    );
    return (
        <section id={id} className="sg-card scroll-mt-24 p-5">
            {collapsible
                ? <button type="button" className="w-full rounded-lg focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-teal-400" onClick={() => setOpen(o => !o)} aria-expanded={open}>{header}</button>
                : header}
            <AnimatePresence initial={false}>
                {open && (
                    <motion.div initial={{ height: 0, opacity: 0 }} animate={{ height: "auto", opacity: 1 }} exit={{ height: 0, opacity: 0 }} transition={{ duration: 0.22 }} className="overflow-hidden">
                        <div className="grid gap-4 pt-3.5 sm:grid-cols-2">{children}</div>
                    </motion.div>
                )}
            </AnimatePresence>
        </section>
    );
}

/** Editable list of header name → value pairs, stored as a plain object. */
function KeyValueEditor({ id, value, onChange, valuePlaceholder = "value", keyOnly }: { id: string; value: any; onChange: (v: Record<string, string>) => void; valuePlaceholder?: string; keyOnly?: boolean }) {
    const obj = parseMaybeJSON(value, {}) || {};
    const [rows, setRows] = useState<{ k: string; v: string }[]>(() => Object.entries(obj).map(([k, v]) => ({ k, v: asText(v) })));
    const push = (next: { k: string; v: string }[]) => {
        setRows(next);
        const out: Record<string, string> = {};
        next.forEach(r => { if (r.k.trim()) out[r.k.trim()] = r.v; });
        onChange(out);
    };
    return (
        <div className="space-y-2">
            {rows.length === 0 && <p className="rounded-xl border border-dashed border-slate-300 px-3 py-2 text-xs text-slate-500 dark:border-white/10">None yet.</p>}
            {rows.map((r, i) => (
                <div key={i} className="flex gap-2">
                    <input id={`${id}-k${i}`} aria-label="Header name" value={r.k} placeholder="X-Header-Name" spellCheck={false}
                        onChange={e => push(rows.map((x, j) => j === i ? { ...x, k: e.target.value } : x))}
                        className={`${inputCls} ${okBorder} h-10 min-w-0 flex-1 font-mono text-xs`} />
                    {!keyOnly && <input id={`${id}-v${i}`} aria-label="Header value" value={r.v} placeholder={valuePlaceholder} spellCheck={false}
                        onChange={e => push(rows.map((x, j) => j === i ? { ...x, v: e.target.value } : x))}
                        className={`${inputCls} ${okBorder} h-10 min-w-0 flex-1 font-mono text-xs`} />}
                    <button type="button" onClick={() => push(rows.filter((_, j) => j !== i))} aria-label="Remove header"
                        className="flex h-10 w-10 shrink-0 items-center justify-center rounded-xl border border-slate-200 text-slate-400 hover:border-rose-400/50 hover:text-rose-500 dark:border-white/10"><FiTrash2 /></button>
                </div>
            ))}
            <button type="button" onClick={() => setRows([...rows, { k: "", v: "" }])}
                className="inline-flex items-center gap-2 rounded-lg px-2 py-2 text-xs font-semibold text-teal-600 hover:bg-teal-500/10 dark:text-teal-300">
                <FiPlus /> Add header
            </button>
        </div>
    );
}

/**
 * Cache rules (List<CachedResource>), edited as a form or as JSON. The form covers pattern, method, TTL, whether the
 * response is cached and the headers that vary the cache key; any other field (async, ...) is kept as is, and both
 * modes edit the same list.
 */
const CACHE_METHODS = [{ v: "GET", l: "GET" }, { v: "HEAD", l: "HEAD" }, { v: "POST", l: "POST" }, { v: "PUT", l: "PUT" }, { v: "DELETE", l: "DELETE" }, { v: "*", l: "Any" }];
const headerList = (v: any): string[] => (Array.isArray(v) ? v : asText(v).split(",")).map((h: any) => asText(h).trim()).filter(Boolean);

export function CacheRulesEditor({ id, value, onChange }: { id: string; value: any; onChange: (v: any[]) => void }) {
    const parsed = parseMaybeJSON(value, []);
    const rules: any[] = Array.isArray(parsed) ? parsed : [];
    const [mode, setMode] = useState<"form" | "json">("form");
    const [text, setText] = useState("");
    const [jsonErr, setJsonErr] = useState<string | null>(null);
    // the headers field keeps what's typed (trailing comma and all) until it loses focus
    const [headerDraft, setHeaderDraft] = useState<Record<number, string>>({});
    const put = (i: number, patch: any) => onChange(rules.map((x, j) => j === i ? { ...x, ...patch } : x));

    const toJson = () => { setText(JSON.stringify(rules, null, 2)); setJsonErr(null); setMode("json"); };
    const editJson = (t: string) => {
        setText(t);
        let v: any;
        try { v = JSON.parse(t); } catch (e: any) { setJsonErr(`Not valid JSON: ${e?.message || e}`); return; }
        if (!Array.isArray(v)) { setJsonErr("Use a list of rules: [ { \"pattern\": \"/api/\", ... } ]"); return; }
        const bad = v.findIndex((r: any) => !r || typeof r !== "object" || Array.isArray(r));
        if (bad >= 0) { setJsonErr(`Rule ${bad + 1} must be an object.`); return; }
        setJsonErr(null);
        onChange(v);
    };
    const toForm = () => { if (!jsonErr) setMode("form"); };

    return (
        <div className="space-y-2">
            <div className="flex items-center justify-between gap-2">
                <span className="text-xs text-slate-500 dark:text-slate-400">{rules.length} rule{rules.length === 1 ? "" : "s"} · first match wins</span>
                <div role="radiogroup" aria-label="Edit cache rules as" className="inline-flex rounded-lg border border-slate-200 bg-slate-100/70 p-0.5 text-xs font-semibold dark:border-white/10 dark:bg-white/[0.03]">
                    {(["form", "json"] as const).map(m => (
                        <button key={m} type="button" role="radio" aria-checked={mode === m} onClick={() => m === "json" ? toJson() : toForm()}
                            disabled={m === "form" && !!jsonErr} title={m === "form" && jsonErr ? "Fix the JSON first" : undefined}
                            className={`rounded-md px-3 py-1 transition-colors disabled:cursor-not-allowed disabled:opacity-50 ${mode === m ? "bg-white text-slate-900 shadow-sm ring-1 ring-slate-200 dark:bg-slate-800 dark:text-white dark:ring-white/10" : "text-slate-500 hover:text-slate-800 dark:text-slate-400 dark:hover:text-slate-200"}`}>
                            {m === "form" ? "Form" : "JSON"}
                        </button>
                    ))}
                </div>
            </div>

            {mode === "json" ? (
                <div>
                    <textarea id={`${id}-json`} aria-label="Cache rules as JSON" value={text} onChange={e => editJson(e.target.value)} spellCheck={false}
                        rows={Math.min(18, Math.max(6, text.split("\n").length + 1))}
                        className={`${inputCls} ${jsonErr ? "border-rose-400/70" : okBorder} !h-auto min-h-[160px] w-full resize-y py-2 font-mono text-xs leading-[1.55]`} />
                    {jsonErr
                        ? <p className="mt-1 text-xs text-rose-500">{jsonErr} Changes apply once it's valid.</p>
                        : <p className="mt-1 text-xs text-slate-500 dark:text-slate-400">Fields: <code>pattern</code>, <code>method</code> (<code>*</code> = any), <code>ttl</code> (seconds), <code>cached</code>, <code>keyLookupHeaders</code>, <code>collapse</code>, <code>async</code>.</p>}
                </div>
            ) : (
                <>
                    {rules.length === 0 && <p className="rounded-xl border border-dashed border-slate-300 px-3 py-2 text-xs text-slate-500 dark:border-white/10">No cache rules. Add a URL pattern to cache its responses at the edge.</p>}
                    {rules.map((r, i) => {
                        const cached = r.cached === true || r.cached === "true";
                        const headers = headerList(r.keyLookupHeaders);
                        const extra = Object.keys(r).filter(k => !["pattern", "method", "ttl", "cached", "collapse", "keyLookupHeaders"].includes(k) && r[k] !== null && r[k] !== undefined && r[k] !== "" && r[k] !== false);
                        return (
                            <div key={i} className="rounded-xl border border-slate-200 p-4 dark:border-white/10">
                                <div className="flex items-end gap-2">
                                    <label className="min-w-0 flex-1">
                                        <span className="mb-1 block text-2xs font-semibold uppercase tracking-wide text-slate-400">Path prefix</span>
                                        <input id={`${id}-p${i}`} value={asText(r.pattern)} placeholder="/api/catalog/" spellCheck={false}
                                            onChange={e => put(i, { pattern: e.target.value })}
                                            className={`${inputCls} ${okBorder} h-10 w-full font-mono text-xs`} />
                                    </label>
                                    <button type="button" onClick={() => onChange(rules.filter((_, j) => j !== i))} aria-label={`Remove rule ${asText(r.pattern) || i + 1}`}
                                        className="flex h-10 w-10 shrink-0 items-center justify-center rounded-xl border border-slate-200 text-slate-400 hover:border-rose-400/50 hover:text-rose-500 dark:border-white/10"><FiTrash2 /></button>
                                </div>
                                <div className="mt-2 flex flex-wrap items-end gap-2">
                                    <label className="w-[108px]">
                                        <span className="mb-1 block text-2xs font-semibold uppercase tracking-wide text-slate-400">Method</span>
                                        <select id={`${id}-m${i}`} value={asText(r.method).toUpperCase() || "GET"} onChange={e => put(i, { method: e.target.value })}
                                            className={`${inputCls} ${okBorder} h-10 w-full px-2 text-xs`}>
                                            {CACHE_METHODS.map(m => <option key={m.v} value={m.v}>{m.l}</option>)}
                                        </select>
                                    </label>
                                    <label className="relative w-[108px]">
                                        <span className="mb-1 block text-2xs font-semibold uppercase tracking-wide text-slate-400">Keep for</span>
                                        <input id={`${id}-t${i}`} inputMode="numeric" value={asText(r.ttl ?? 300)}
                                            onChange={e => put(i, { ttl: parseInt(e.target.value.replace(/\D/g, "") || "0", 10) || 0 })}
                                            className={`${inputCls} ${okBorder} h-10 w-full pr-6 text-right font-mono text-xs`} />
                                        <span className="pointer-events-none absolute bottom-3 right-2 text-2xs text-slate-400">s</span>
                                    </label>
                                    <label className="flex h-10 cursor-pointer items-center gap-2 whitespace-nowrap px-1 text-xs text-slate-700 dark:text-slate-200">
                                        <Switch id={`${id}-c${i}`} size="sm" checked={cached} onChange={e => put(i, { cached: e.target.checked })} />
                                        Cache responses
                                    </label>
                                    {cached && (
                                        <label className="flex h-10 cursor-pointer items-center gap-2 whitespace-nowrap px-1 text-xs text-slate-700 dark:text-slate-200" title="When many clients miss the same item at once, one request goes to the server and the others wait for its answer (5 seconds at most).">
                                            <Switch id={`${id}-w${i}`} size="sm" checked={r.collapse === true || r.collapse === "true"} onChange={e => put(i, { collapse: e.target.checked })} />
                                            Send identical requests once
                                        </label>
                                    )}
                                </div>
                                <label className="mt-2 block">
                                    <span className="mb-1 block text-2xs font-semibold uppercase tracking-wide text-slate-400">Vary by headers <span className="font-normal normal-case tracking-normal">(part of the cache key)</span></span>
                                    <input id={`${id}-h${i}`} value={headerDraft[i] ?? headers.join(", ")} placeholder="Accept-Language, Authorization" spellCheck={false}
                                        onChange={e => setHeaderDraft(d => ({ ...d, [i]: e.target.value }))}
                                        onBlur={e => { const l = headerList(e.target.value); put(i, { keyLookupHeaders: l.length ? l : undefined }); setHeaderDraft(d => { const n = { ...d }; delete n[i]; return n; }); }}
                                        className={`${inputCls} ${okBorder} h-10 w-full font-mono text-xs`} />
                                </label>
                                {!cached && <p className="mt-2 text-xs text-slate-500 dark:text-slate-400">Not cached: the rule only picks calls for “Serve last good response”.</p>}
                                {extra.length > 0 && <p className="mt-2 text-xs text-slate-500 dark:text-slate-400">Also set in JSON: {extra.map(k => <code key={k} className="mr-1">{k}</code>)}</p>}
                            </div>
                        );
                    })}
                    <button type="button" onClick={() => onChange([...rules, { pattern: "", method: "GET", ttl: 300, cached: true }])}
                        className="inline-flex items-center gap-2 rounded-lg px-2 py-2 text-xs font-semibold text-teal-600 hover:bg-teal-500/10 dark:text-teal-300">
                        <FiPlus /> Add cache rule
                    </button>
                </>
            )}
        </div>
    );
}

/** Request mirrors (List<MirrorPolicy>): shadow copies of this target's traffic to other systems. */
const mirrorList = (v: any): any[] => { const l = parseMaybeJSON(v, []); return Array.isArray(l) ? l : []; };
const isUrl = (x: string) => /^https?:\/\/[^\s/]+/i.test(x.trim());

/** Kafka engines from the Async Engines page, for mirrors delivered through Kafka. */
function useKafkaEngines() {
    const { auth } = useAuth() as any;
    const [engines, setEngines] = useState<{ id: string; name: string; brokers: string }[]>([]);
    useEffect(() => {
        axios.get(`${auth.data.host}/asyncengines?scaleguard=true`, { headers: { Authorization: auth.data.token } })
            .then(r => setEngines(Object.values(r.data || {}).filter((o: any) => o?.type === "kafka")
                .map((o: any) => ({ id: o.id, name: o.name, brokers: o.payload?.brokers || "" }))))
            .catch(() => setEngines([]));
    }, [auth]);
    return engines;
}

type Delivery = "direct" | "embedded" | "kafka";
const deliveryOf = (m: any): Delivery => (!isTrue(m.durable) ? "direct" : asText(m.transport).toLowerCase() === "kafka" ? "kafka" : "embedded");

/** A mirror goes to an existing target (its hosts, health checks and load balancing) or to a URL typed in. */
const mirrorsToTarget = (m: any) => m.target !== undefined && m.target !== null;
const mirrorDestOk = (m: any) => mirrorsToTarget(m) ? !!asText(m.target).trim() : isUrl(asText(m.url));

type PickItem = { key: string; title: React.ReactNode; sub?: React.ReactNode; search: string; editTo?: string; editLabel?: string; onPick?: () => void | Promise<void> };

/** A searchable list of existing records to click instead of typing an ID; the chosen one is ticked. */
function PickList({ items, value, onChange, label, searchPlaceholder, empty }: {
    items: PickItem[]; value: string; onChange: (key: string) => void; label: string; searchPlaceholder: string; empty: React.ReactNode;
}) {
    const [q, setQ] = useState("");
    const [busy, setBusy] = useState("");
    const shown = items.filter(i => !q || i.search.toLowerCase().includes(q.toLowerCase()));
    return (
        <div className="space-y-2">
            {items.length > 5 && (
                <div className="relative">
                    <FiSearch className="pointer-events-none absolute left-3 top-1/2 -translate-y-1/2 text-slate-400" />
                    <input aria-label={searchPlaceholder} value={q} onChange={e => setQ(e.target.value)} placeholder={searchPlaceholder}
                        className="h-10 w-full rounded-xl border border-slate-200 bg-white pl-9 pr-3 text-sm outline-none focus:border-teal-400 dark:border-white/10 dark:bg-white/[0.03]" />
                </div>
            )}
            <div role="radiogroup" aria-label={label} className="max-h-80 space-y-2 overflow-y-auto pr-1">
                {!items.length ? <p className="py-2 text-sm text-slate-500">{empty}</p>
                    : !shown.length ? <p className="py-2 text-sm text-slate-500">Nothing matches “{q}”.</p>
                    : shown.map(i => {
                        const selected = i.key === value;
                        return (
                            <div key={i.key} className="flex items-stretch gap-2">
                                <button type="button" role="radio" aria-checked={selected} disabled={!!busy}
                                    onClick={async () => { if (!i.onPick) { onChange(i.key); return; } setBusy(i.key); try { await i.onPick(); } finally { setBusy(""); } }}
                                    className={`flex w-full items-start gap-4 rounded-xl border px-4 py-2 text-left transition-colors ${selected
                                        ? "border-teal-400/60 bg-teal-400/[0.07] ring-1 ring-teal-400/30" : "border-slate-200 hover:border-slate-300 hover:bg-slate-50 dark:border-white/10 dark:hover:border-white/20 dark:hover:bg-white/[0.03]"}`}>
                                    <span className={`mt-0.5 flex h-4 w-4 shrink-0 items-center justify-center rounded-full border ${selected ? "border-teal-500 bg-teal-500 text-white" : "border-slate-300 dark:border-white/20"}`}>{selected && <FiCheck className="text-2xs" />}</span>
                                    <span className="min-w-0 flex-1">
                                        <span className="block text-sm font-semibold text-slate-900 dark:text-white">{i.title}</span>
                                        {(i.sub || busy === i.key) && <span className="block font-mono text-xs text-slate-500 [overflow-wrap:anywhere]">{busy === i.key ? "Connecting…" : i.sub}</span>}
                                    </span>
                                </button>
                                {i.editTo && (
                                    <RouterLink to={i.editTo} target="_blank" title="Open in a new tab" aria-label={i.editLabel || "Open in a new tab"}
                                        className="flex items-center rounded-xl border border-slate-200 px-3 text-slate-400 hover:text-slate-700 dark:border-white/10 dark:hover:text-slate-200"><FiExternalLink /></RouterLink>
                                )}
                            </div>
                        );
                    })}
            </div>
        </div>
    );
}

/** Reload + "New …" (opens in a new tab, so the form being edited is kept). */
function PickActions({ newTo, newLabel, onReload }: { newTo?: string; newLabel: string; onReload: () => void }) {
    return (
        <div className="flex items-center gap-1">
            <button type="button" onClick={onReload} title="Reload the list" aria-label="Reload the list" className="rounded-lg p-2 text-slate-500 hover:bg-slate-100 dark:hover:bg-white/5"><FiRefreshCw /></button>
            {newTo && <RouterLink to={newTo} target="_blank"
                className="inline-flex items-center gap-2 rounded-lg border border-slate-200 px-3 py-2 text-xs font-semibold text-slate-600 hover:bg-slate-50 dark:border-white/10 dark:text-slate-300 dark:hover:bg-white/5">
                <FiPlus /> {newLabel} <FiExternalLink className="text-2xs opacity-60" />
            </RouterLink>}
        </div>
    );
}

/**
 * Where a route sends its traffic: one of the existing target systems (by group ID) or a cloud function. A function
 * runs through its own target (scheme "function"), which the server creates the first time it is picked.
 */
function TargetPicker({ value, onChange, targets, functions, error, onPickFunction, onReload }: {
    value: string; onChange: (groupId: string) => void; targets: any[]; functions: { id: string; name: string }[]; error?: string;
    onPickFunction: (fn: { id: string; name: string }) => Promise<void>; onReload: () => void;
}) {
    const isFnTarget = (t: any) => asText(t.scheme).toLowerCase() === "function";
    const current = targets.find(t => (t.groupId || t.id) === value);
    const [mode, setMode] = useState<"target" | "function">(current && isFnTarget(current) ? "function" : "target");
    const currentIsFn = current ? isFnTarget(current) : null;
    useEffect(() => { if (currentIsFn !== null) setMode(currentIsFn ? "function" : "target"); }, [currentIsFn]);

    // targets that share a group ID are one destination (the route balances across them)
    const targetItems: PickItem[] = useMemo(() => {
        const m = new Map<string, any[]>();
        targets.filter(t => !isFnTarget(t)).forEach(t => { const g = t.groupId || t.id; if (g) m.set(g, [...(m.get(g) || []), t]); });
        return Array.from(m.entries()).map(([g, members]) => {
            const t = members[0];
            return {
                key: g, editTo: `/managehost/targetsystems/${t.id}`, editLabel: `Edit ${t.name || g}`,
                search: g + " " + members.map(x => `${x.name} ${x.hostGroupId} ${x.basePath}`).join(" "),
                title: <>{t.name || g}{members.length > 1 && <span className="ml-1.5 text-xs font-normal text-slate-500">+{members.length - 1} more in this group</span>}</>,
                sub: asText(t.scheme) === "site" ? `Hosted site · group ${g}` : `${asText(t.scheme) || "https"} → ${t.hostGroupId ? `backends ${t.hostGroupId}` : "no backends"}${t.basePath && t.basePath !== "/" ? ` · ${t.basePath}` : ""} · group ${g}`,
            };
        });
    }, [targets]);
    const fnItems: PickItem[] = functions.map(f => {
        const g = targets.find(t => isFnTarget(t) && asText(t.host) === f.id)?.groupId;
        return {
            key: g || `fn:${f.id}`, search: `${f.name} ${f.id}`, onPick: g ? undefined : () => onPickFunction(f),
            title: <span className="flex items-center gap-2"><FiCode className="text-slate-400" />{f.name}</span>,
            sub: g ? `runs as target ${g}` : "first use creates its target",
        };
    });

    return (
        <div className="space-y-4">
            <div className="flex flex-wrap items-center justify-between gap-2">
                <Segmented id="f-target-mode" value={mode} onChange={setMode} options={[
                    { value: "target", label: "Target system", sub: "Proxy to your servers" }, { value: "function", label: "Cloud function", sub: "Answer with a script" },
                ]} />
                <PickActions newTo={mode === "target" ? "/managehost/targetsystems/new" : "/functions"} newLabel={mode === "target" ? "New target" : "New function"} onReload={onReload} />
            </div>
            {mode === "target"
                ? <PickList key="t" items={targetItems} value={value} onChange={onChange} label="Target systems" searchPlaceholder="Search targets by name, group or backend"
                    empty={<>No target systems yet. Create one with <b>New target</b>, then reload.</>} />
                : <PickList key="f" items={fnItems} value={value} onChange={onChange} label="Cloud functions" searchPlaceholder="Search functions"
                    empty={<>No cloud functions yet. Write one with <b>New function</b>, then reload.</>} />}
            {value && !current && <p className="text-xs text-amber-600 dark:text-amber-300">No target system has the group ID <span className="font-mono">{value}</span>, so this route can't forward traffic yet. Pick one above.</p>}
            {error && <p className="text-xs text-rose-600 dark:text-rose-300">{error}</p>}
            <details className="text-xs text-slate-500">
                <summary className="cursor-pointer select-none">Type a group ID instead</summary>
                <div className="mt-2 max-w-sm"><TextInput id="f-target" value={value} onChange={onChange} placeholder="t-my-service" mono error={!!error} /></div>
            </details>
        </div>
    );
}

/** A host group to pick: the servers (host groups records) that share a group ID, with their addresses. */
function HostGroupPicker({ id, value, onChange, hostGroups, error, onReload, newGroup, placeholder, newServer = true }: {
    id: string; value: string; onChange: (groupId: string) => void; hostGroups: any[]; error?: string; onReload: () => void;
    newGroup: string; placeholder: string; newServer?: boolean;
}) {
    const items: PickItem[] = useMemo(() => {
        const m = new Map<string, any[]>();
        hostGroups.forEach(h => { if (h?.groupId) m.set(h.groupId, [...(m.get(h.groupId) || []), h]); });
        return Array.from(m.entries()).map(([g, members]) => {
            const active = members.filter(h => h.active !== false && h.active !== "false");
            return {
                key: g, editTo: `/managehost/hostgroups/${members[0].id}`, editLabel: `Edit a server in ${g}`,
                search: g + " " + members.map(h => `${h.name || ""} ${h.host}:${h.port}`).join(" "),
                title: <>{g}<span className="ml-1.5 text-xs font-normal text-slate-500">{members.length} server{members.length > 1 ? "s" : ""}{active.length < members.length ? `, ${members.length - active.length} disabled` : ""}</span></>,
                sub: members.slice(0, 4).map(h => `${asText(h.scheme) ? h.scheme + "://" : ""}${h.host}${h.port ? ":" + h.port : ""}`).join("  ·  ") + (members.length > 4 ? `  · +${members.length - 4} more` : ""),
            };
        });
    }, [hostGroups]);
    const unknown = value && !items.some(i => i.key === value);
    return (
        <div className="space-y-4">
            <div className="flex justify-end"><PickActions newTo={newServer ? "/managehost/hostgroups/new" : undefined} newLabel="New server" onReload={onReload} /></div>
            <PickList items={items} value={value} onChange={onChange} label="Host groups" searchPlaceholder="Search groups by ID or server address"
                empty={<>No host groups yet. Add a server with <b>New server</b>, then reload.</>} />
            {unknown && <p className="text-xs text-amber-600 dark:text-amber-300">No server is in the group <span className="font-mono">{value}</span> yet.</p>}
            {error && <p className="text-xs text-rose-600 dark:text-rose-300">{error}</p>}
            <details className="text-xs text-slate-500" open={!items.length || !!unknown}>
                <summary className="cursor-pointer select-none">{newGroup}</summary>
                <div className="mt-2 max-w-sm"><TextInput id={id} value={value} onChange={onChange} placeholder={placeholder} mono error={!!error} /></div>
            </details>
        </div>
    );
}

function MirrorsEditor({ id, value, onChange, showErrors, targets, hostGroups, selfId }: { id: string; value: any; onChange: (v: any[]) => void; showErrors: boolean; targets: any[]; hostGroups: any[]; selfId?: string }) {
    // HTTP targets other than this one (a target mirrored to itself would apply every write twice), by name
    const choices = targets.filter(t => t?.id && t.id !== selfId && ["http", "https"].includes(asText(t.scheme).toLowerCase()))
        .sort((a, b) => asText(a.name || a.id).localeCompare(asText(b.name || b.id)));
    const hostsOf = (t: any) => hostGroups.filter(h => h?.groupId && h.groupId === t.hostGroupId);
    const addr = (h: any) => `${asText(h.host)}${h.port ? `:${h.port}` : ""}`;
    const label = (t: any) => {
        const hs = hostsOf(t);
        return `${asText(t.name).trim() || "Unnamed target"} — ${asText(t.scheme).toLowerCase()} · ${hs.length ? addr(hs[0]) + (hs.length > 1 ? ` +${hs.length - 1} more` : "") : "no hosts"}`;
    };
    const engines = useKafkaEngines();
    const list = mirrorList(value);
    const setDelivery = (i: number, d: Delivery) => onChange(list.map((x, j) => j === i
        ? { ...x, durable: d !== "direct", transport: d === "direct" ? undefined : d, ...(d === "direct" ? { ledger: false } : {}) } : x));
    const put = (i: number, k: string, v: any) => onChange(list.map((x, j) => j === i ? { ...x, [k]: v } : x));
    const num = (v: any) => (v === null || v === undefined || v === "" || Number(v) <= 0 ? "" : String(v));
    const names = list.map(m => asText(m.name).trim());
    return (
        <div className="space-y-4">
            {list.length === 0 && <p className="rounded-xl border border-dashed border-slate-300 px-3 py-2 text-xs text-slate-500 dark:border-white/10">No mirrors. Add one to send a copy of this target's requests to another system, for example the new system during a migration.</p>}
            {list.map((m, i) => {
                const nameErr = showErrors && (!names[i] ? "Name it." : names.indexOf(names[i]) !== i ? "Names must be unique." : undefined);
                const toTarget = mirrorsToTarget(m);
                const urlErr = showErrors && !toTarget && !isUrl(asText(m.url)) ? "Use a URL like http://new-system:8080" : undefined;
                const targetErr = showErrors && toTarget && !asText(m.target).trim() ? "Choose a target." : undefined;
                const picked = choices.find(t => t.id === asText(m.target));
                const enabled = !isTrue(m.disabled);
                const delivery = deliveryOf(m);
                const kafkaErr = showErrors && delivery === "kafka" && !asText(m.kafkaEngine) ? "Choose a Kafka engine." : undefined;
                const onPrimary = (["success", "accepted", "any"].includes(asText(m.onPrimary).toLowerCase()) ? asText(m.onPrimary).toLowerCase()
                    : m.onlyIfPrimaryOk === false || m.onlyIfPrimaryOk === "false" ? "any" : "accepted") as "success" | "accepted" | "any";
                const mode = (["sync", "strict"].includes(asText(m.mode).toLowerCase()) ? asText(m.mode).toLowerCase() : "async") as "async" | "sync" | "strict";
                return (
                    <div key={i} className={`rounded-2xl border p-4 ${enabled ? "border-slate-200 dark:border-white/10" : "border-dashed border-slate-300 opacity-70 dark:border-white/10"}`}>
                        <div className="grid grid-cols-[minmax(0,1fr)_40px] gap-2">
                            <Field label="Name" htmlFor={`${id}-n${i}`} error={nameErr || undefined}>
                                <TextInput id={`${id}-n${i}`} value={asText(m.name)} onChange={v => put(i, "name", v.replace(/[:/\s]/g, "-"))} placeholder="new-system" error={!!nameErr} />
                            </Field>
                            <button type="button" onClick={() => onChange(list.filter((_, j) => j !== i))} aria-label={`Remove mirror ${names[i] || i + 1}`}
                                className="mt-[22px] flex h-10 w-10 items-center justify-center rounded-xl border border-slate-200 text-slate-400 hover:border-rose-400/50 hover:text-rose-500 dark:border-white/10"><FiTrash2 /></button>
                        </div>
                        <div className="mt-2">
                            <Field label="Mirror to" htmlFor={`${id}-dst${i}`}>
                                <Segmented id={`${id}-dst${i}`} value={toTarget ? "target" : "url"}
                                    onChange={v => onChange(list.map((x, j) => {
                                        if (j !== i) return x;
                                        const { target, ...rest } = x;
                                        return v === "target" ? { ...rest, target: target ?? "" } : rest;
                                    }))}
                                    options={[{ value: "target", label: "Existing target", sub: "its hosts and health checks" }, { value: "url", label: "New system", sub: "type a URL" }]} />
                            </Field>
                            {toTarget ? (
                                <Field label="Target" htmlFor={`${id}-t${i}`} error={targetErr}
                                    hint={picked ? "Each copy goes to this target's best healthy host, using its scheme, port and base path. The request's path and query are appended."
                                        : choices.length ? "Pick the system that should receive the copies." : "No other HTTP target yet: create one, or mirror to a URL."}>
                                    <SelectInput id={`${id}-t${i}`} value={asText(m.target)} onChange={v => put(i, "target", v)} error={!!targetErr}>
                                        <option value="">Choose…</option>
                                        {choices.map(t => <option key={t.id} value={t.id}>{label(t)}</option>)}
                                        {asText(m.target) && !picked && <option value={asText(m.target)}>{asText(m.target)} (not found)</option>}
                                    </SelectInput>
                                    {picked && (
                                        <div className="mt-2 rounded-xl border border-slate-200 bg-slate-50/60 px-3 py-2 text-xs dark:border-white/10 dark:bg-white/[0.03]">
                                            <div className="flex items-baseline justify-between gap-2">
                                                <span className="font-semibold text-slate-800 dark:text-slate-100">{asText(picked.name).trim() || "Unnamed target"}</span>
                                                <span className="font-mono text-2xs text-slate-400">{picked.id}</span>
                                            </div>
                                            <div className="mt-1 text-slate-500 dark:text-slate-400">
                                                {asText(picked.scheme).toUpperCase()} · host group <span className="font-mono">{asText(picked.hostGroupId) || "none"}</span>
                                                {asText(picked.basePath) && asText(picked.basePath) !== "/" && <> · base path <span className="font-mono">{asText(picked.basePath)}</span></>}
                                            </div>
                                            <ul className="mt-2 space-y-0.5">
                                                {hostsOf(picked).length === 0 && <li className="text-amber-600 dark:text-amber-300">No hosts in this group yet: copies will wait until it has one.</li>}
                                                {hostsOf(picked).map((h, k) => {
                                                    const down = h.active === false || h.reachable === false;
                                                    return (
                                                        <li key={k} className="flex items-center gap-2 font-mono text-xs">
                                                            <span className={`h-1.5 w-1.5 rounded-full ${down ? "bg-rose-400" : "bg-emerald-400"}`} aria-hidden />
                                                            {asText(h.scheme || picked.scheme).toLowerCase()}://{addr(h)}
                                                            <span className="font-sans text-2xs text-slate-400">{asText(h.type).toLowerCase() === "standby" ? "backup" : "active"}{h.active === false ? " · marked down" : h.reachable === false ? " · unreachable" : ""}</span>
                                                        </li>
                                                    );
                                                })}
                                            </ul>
                                        </div>
                                    )}
                                </Field>
                            ) : (
                                <Field label="URL" htmlFor={`${id}-u${i}`} error={urlErr} hint="The request's path and query are appended.">
                                    <TextInput id={`${id}-u${i}`} value={asText(m.url)} onChange={v => put(i, "url", v)} placeholder="http://new-system:8080" mono error={!!urlErr} />
                                </Field>
                            )}
                        </div>
                        <div className="mt-2 grid grid-cols-2 gap-2">
                            <Field label="Methods" htmlFor={`${id}-m${i}`} hint="Blank = all.">
                                <TextInput id={`${id}-m${i}`} value={asText(m.methods)} onChange={v => put(i, "methods", v.toUpperCase())} placeholder="POST,PUT" mono />
                            </Field>
                            <Field label="Path pattern" htmlFor={`${id}-p${i}`} hint="Regex; blank = all.">
                                <TextInput id={`${id}-p${i}`} value={asText(m.pattern)} onChange={v => put(i, "pattern", v)} placeholder="^/api/" mono />
                            </Field>
                        </div>
                        <div className="mt-4">
                            <Field label="Client waits for this mirror?" htmlFor={`${id}-mode${i}`}
                                hint={mode === "strict" ? "The client's answer waits for the mirror. If the mirror fails, the client gets 502 even though the primary already handled the request, so use it with requests that are safe to retry."
                                    : mode === "sync" ? "The client's answer waits for the mirror, but a mirror failure is ignored: the client still gets the primary's answer. Durable mirrors retry the failed copy from their queue."
                                    : "The client gets the primary's answer right away; the mirror is sent in the background and its failures never reach the client."}>
                                <Segmented id={`${id}-mode${i}`} value={mode} onChange={v => put(i, "mode", v)}
                                    options={[{ value: "async", label: "Async", sub: "don't wait" }, { value: "sync", label: "Sync", sub: "wait, ignore failure" }, { value: "strict", label: "Strict", sub: "wait, fail with it" }]} />
                            </Field>
                        </div>
                        <div className="mt-4">
                            <Field label="Send a copy when the primary…" htmlFor={`${id}-op${i}`}
                                hint={onPrimary === "success" ? "Pure backup: only requests the primary answered with 2xx, so the mirror never gets a write the primary didn't commit (redirects, refusals and errors are skipped)."
                                    : onPrimary === "accepted" ? "Requests the primary answered below 400 (2xx and redirects); refused and failed ones are skipped."
                                    : "Every request the primary answered, whatever the status. Requests it never served (blocked, cached, circuit open) are still skipped."}>
                                <Segmented id={`${id}-op${i}`} value={onPrimary} onChange={v => onChange(list.map((x, j) => j === i ? { ...x, onPrimary: v, onlyIfPrimaryOk: undefined } : x))}
                                    options={[{ value: "success", label: "Succeeded", sub: "2xx · pure backup" }, { value: "accepted", label: "Accepted", sub: "below 400" }, { value: "any", label: "Any answer", sub: "even errors" }]} />
                            </Field>
                        </div>
                        <div className="mt-2 space-y-2">
                            <Toggle id={`${id}-e${i}`} label="Enabled" checked={enabled} onChange={v => put(i, "disabled", !v)} />
                        </div>
                        <div className="mt-4">
                            <Field label="Delivery" htmlFor={`${id}-dl${i}`}
                                hint={delivery === "kafka" ? "Copies go to a Kafka topic, one partition per mirror, so order holds across every ScaleGuard node. One node at a time delivers them in order, retrying until the mirror takes each one."
                                    : delivery === "embedded" ? "Copies are kept in this node's DuckDB and sent one at a time in arrival order. If the mirror is down or paused they wait, and it catches up when it's back."
                                    : "Sent once, not stored, like Envoy's shadowing. Failures are counted, not retried."}>
                                <Segmented id={`${id}-dl${i}`} value={delivery} onChange={v => setDelivery(i, v)}
                                    options={[{ value: "direct", label: "Direct", sub: "fire and forget" }, { value: "embedded", label: "Embedded", sub: "DuckDB queue" }, { value: "kafka", label: "Kafka", sub: "topic per mirror" }]} />
                            </Field>
                        </div>
                        {delivery === "kafka" && (
                            <div className="mt-2 grid grid-cols-2 gap-2">
                                <Field label="Kafka engine" htmlFor={`${id}-ke${i}`} error={kafkaErr}
                                    hint={engines.length ? "Brokers come from the engine." : <>No Kafka engine yet: add one on <RouterLink to="/asyncengines" className="font-semibold text-teal-600 hover:underline dark:text-teal-300">Async Engines</RouterLink>.</>}>
                                    <SelectInput id={`${id}-ke${i}`} value={asText(m.kafkaEngine)} onChange={v => put(i, "kafkaEngine", v)} error={!!kafkaErr}>
                                        <option value="">Choose…</option>
                                        {engines.map(e => <option key={e.id} value={e.id}>{e.name}{e.brokers ? ` (${e.brokers})` : ""}</option>)}
                                    </SelectInput>
                                </Field>
                                <Field label="Topic" htmlFor={`${id}-tp${i}`} hint="Blank = one per mirror.">
                                    <TextInput id={`${id}-tp${i}`} value={asText(m.topic)} onChange={v => put(i, "topic", v)} placeholder="scaleguard-mirror…" mono />
                                </Field>
                            </div>
                        )}
                        {delivery !== "direct" && (
                            <div className="mt-2">
                                <Toggle id={`${id}-lg${i}`} label="Ledger: hash-chained record of every write" checked={isTrue(m.ledger)} onChange={v => put(i, "ledger", v)}
                                    description={<>Every copy gets a numbered entry chained to the previous one by SHA-256, in delivery order, and carries it to the mirror (<span className="font-mono">X-ScaleGuard-Ledger-Seq/-Hash/-Prev</span>, plus an <span className="font-mono">Idempotency-Key</span>), so it can refuse gaps and drop duplicates. Verify the chain and the sync state on the Mirroring page.</>} />
                            </div>
                        )}
                        <div className="mt-2 grid grid-cols-2 gap-2">
                            <Field label="Share of requests" htmlFor={`${id}-pc${i}`}>
                                <OptionalNumber id={`${id}-pc${i}`} value={num(m.percent)} onChange={v => put(i, "percent", v)} placeholder="100" unit="%" />
                            </Field>
                            <Field label="Timeout" htmlFor={`${id}-t${i}`}>
                                <OptionalNumber id={`${id}-t${i}`} value={num(m.timeoutSeconds)} onChange={v => put(i, "timeoutSeconds", v)} placeholder="10" unit="s" />
                            </Field>
                            {isTrue(m.durable) && (
                                <Field label="Give up after" htmlFor={`${id}-a${i}`} span={2} hint="Then the copy is set aside as dead and delivery goes on. Blank = never.">
                                    <OptionalNumber id={`${id}-a${i}`} value={num(m.maxAttempts)} onChange={v => put(i, "maxAttempts", v)} placeholder="Never" unit="attempts" />
                                </Field>
                            )}
                        </div>
                    </div>
                );
            })}
            <button type="button" onClick={() => onChange([...list, { name: list.length ? `mirror-${list.length + 1}` : "new-system", url: "", ...(choices.length ? { target: "" } : {}), durable: true, onPrimary: "success" }])}
                className="inline-flex items-center gap-2 rounded-lg px-2 py-2 text-xs font-semibold text-teal-600 hover:bg-teal-500/10 dark:text-teal-300">
                <FiPlus /> Add mirror
            </button>
        </div>
    );
}

// ---------- validation ----------
function validate(type: EntityType, o: any): Record<string, string> {
    const e: Record<string, string> = {};
    const scheme = o.scheme;
    const need = (k: string, msg: string) => { if (!asText(o[k]).trim()) e[k] = msg; };
    const port = (k: string) => {
        const p = asText(o[k]).trim();
        if (!p) e[k] = "Enter a port.";
        else if (!/^\d+$/.test(p) || +p < 1 || +p > 65535) e[k] = "Use a number between 1 and 65535.";
    };
    const cidrList = (k: string) => {
        const bad = asText(o[k]).split(/[,\s]+/).filter(x => x && !isCidr(x));
        if (bad.length) e[k] = `Not an IP or CIDR range: ${bad.join(", ")}`;
    };
    if (type === "sourcesystems") {
        cidrList("ipAllow"); cidrList("ipDeny");
        const lg = loginOf(o), words = (v: any) => asText(v).split(/[,\s]+/).filter(Boolean);
        if (lg.enabled) {
            if (!words(lg.paths).length && !(Number(lg.wafBanAfter) > 0)) e["login.paths"] = "Enter the login paths to protect, like /login.";
            else if (words(lg.paths).some(x => /[?#]/.test(x))) e["login.paths"] = "Paths only, without ? or #.";
            const st = words(lg.failStatuses).find(x => !/^[1-5]\d\d$/.test(x));
            if (st) e["login.failStatuses"] = `Not an HTTP status: ${st}`;
            const cc = words(lg.countries).find(x => !/^[A-Za-z]{2}$/.test(x));
            if (cc) e["login.countries"] = `Use two-letter country codes (IN, US, AE): ${cc}`;
            if (asText(lg.alertWebhook).trim() && !/^https?:\/\/\S+$/i.test(asText(lg.alertWebhook).trim())) e["login.alertWebhook"] = "Use an http:// or https:// URL.";
            NUM_LOGIN.forEach(k => { if (!(Number(lg[k]) >= 0)) e[`login.${k}`] = "Use a number, 0 or more."; });
            if (!(Number(lg.windowMinutes) >= 1 && Number(lg.windowMinutes) <= 1440)) e["login.windowMinutes"] = "1 to 1440 minutes.";
            if (!(Number(lg.banMinutes) >= 1 && Number(lg.banMinutes) <= 43200)) e["login.banMinutes"] = "1 minute to 30 days (43200).";
        }
        const bot = botOf(o);
        if (isTrue(bot.enabled)) (["paths", "except"] as const).forEach(k => { if (/[?#]/.test(asText(bot[k]))) e[`bot.${k}`] = "Paths only, without ? or #."; });
        const badScope = asText(o.oauthScopes).split(/[\s,]+/).find(x => x && !/^[\x21\x23-\x5B\x5D-\x7E]+$/.test(x));
        if (badScope) e.oauthScopes = `“${badScope}” isn't a valid scope.`;
        const httpsUrl = (v: any) => /^(https:\/\/|http:\/\/(localhost|127\.0\.0\.1)[:/])\S+$/i.test(asText(v).trim());
        if (asText(o.tokenIssuer).trim()) {
            if (!httpsUrl(o.tokenIssuer)) e.tokenIssuer = "Use the issuer's https:// address.";
            if (!asText(o.tokenAudience).trim()) e.tokenAudience = "Enter the audience, or tokens made for other apps would be accepted.";
            if (asText(o.tokenJwksUrl).trim() && !httpsUrl(o.tokenJwksUrl)) e.tokenJwksUrl = "Use an https:// address.";
        }
        if (Number(o.hstsDays) > 730) e.hstsDays = "730 days at most.";
        const slo = Number(asText(o.sloTarget) || 0);
        if (isNaN(slo) || (slo !== 0 && (slo < 90 || slo > 99.99))) e.sloTarget = "Use 90 to 99.99, or leave it blank.";
        need("name", "Give this source a name.");
        if (scheme !== "tcp") need("host", "Enter the hostname clients will call.");
        port("port");
        if (scheme === "kafka") need("basePath", "Enter at least one topic.");
        need("target", "Choose where traffic should go.");
        if (isTrue(o.async) && !asText(o.asyncEngine)) e.asyncEngine = "Pick an async engine.";
    } else if (type === "targetsystems") {
        need("name", "Give this target a name.");
        if (scheme !== "function" && scheme !== "site") need("hostGroupId", "Choose the host group that serves this target.");
        const ms = mirrorList(o.mirrors), names = ms.map((m: any) => asText(m.name).trim());
        if (ms.some((m: any, i: number) => !names[i] || names.indexOf(names[i]) !== i || !mirrorDestOk(m))) e.mirrors = "Each mirror needs a unique name, and a target or an http(s) URL.";
        else if (ms.some((m: any) => deliveryOf(m) === "kafka" && !asText(m.kafkaEngine))) e.mirrors = "Choose a Kafka engine for each mirror delivered through Kafka.";
    } else {
        need("host", "Enter the server hostname or IP.");
        port("port");
        need("groupId", "Choose or name a host group.");
        const lf = parseFloat(asText(o.loadFactor));
        if (asText(o.loadFactor) !== "" && (isNaN(lf) || lf < 0 || lf > 1)) e.loadFactor = "Use a value from 0 to 1.";
        if (asText(o.priority) !== "" && !/^-?\d+$/.test(asText(o.priority))) e.priority = "Use a whole number.";
        const hi = asText(o.healthIntervalSeconds);
        if (hi !== "" && hi !== "-1" && !(/^\d+$/.test(hi) && +hi >= 1 && +hi <= 3600)) e.healthIntervalSeconds = "Use 1 to 3600 seconds.";
        const hs = asText(o.healthStatuses).trim();
        if (hs && !hs.split(",").every(p => { const m = p.trim().match(/^(\d{3})(?:\s*-\s*(\d{3}))?$/); return !!m && +m[1] >= 100 && +(m[2] || m[1]) <= 599 && +m[1] <= +(m[2] || m[1]); }))
            e.healthStatuses = "Use status codes or ranges from 100 to 599, like 200, 204 or 200-399.";
    }
    return e;
}

// ---------- the editor ----------
export default function EntityEditor({ type, id }: { type: EntityType; id?: string }) {
    const navigate = useNavigate();
    const toast = useToast();
    const { auth } = useAuth() as any;
    const isNew = !id || id === "new";
    const meta = META[type] || META.hostgroups;
    const Icon = meta.icon;

    const [original, setOriginal] = useState<any>(null);
    const [draft, setDraft] = useState<any>(null);
    const [loadError, setLoadError] = useState<string | null>(null);
    const [saving, setSaving] = useState(false);
    const [showErrors, setShowErrors] = useState(false);
    const [formVersion, setFormVersion] = useState(0);

    const [certificates, setCertificates] = useState<any[]>([]);
    const [engines, setEngines] = useState<any[]>([]);
    const [apps, setApps] = useState<any[]>([]);
    const [targets, setTargets] = useState<any[]>([]);
    const [functions, setFunctions] = useState<{ id: string; name: string }[]>([]);
    const [hostGroups, setHostGroups] = useState<any[]>([]);

    const headers = useMemo(() => ({ Authorization: auth?.data?.token }), [auth]);
    const host = auth?.data?.host;

    // Load the record being edited.
    useEffect(() => {
        let cancelled = false;
        setLoadError(null);
        if (isNew) {
            const base = { ...getBaseSchema(type) };
            // Start new records blank instead of with placeholder values.
            if (type === "sourcesystems") { base.host = ""; base.port = defaultPort(base.scheme); }
            if (type === "hostgroups") { base.host = ""; base.port = ""; base.groupId = ""; }
            setOriginal(base); setDraft(base);
            return;
        }
        axios.get(`${host}/config/${type}/${id}?scaleguard=true`, { headers })
            .then(r => {
                const rec = (r.data?.[type] || [])[0];
                if (cancelled) return;
                if (!rec) { setLoadError("This record no longer exists. It may have been deleted."); return; }
                const merged = { ...getBaseSchema(type), ...rec };
                setOriginal(merged);
                // Targets made by older Quick Mapping have no name (it's required): suggest one from the group ID
                // ("t-ckdemo" -> "ckdemo") as an unsaved change, so saving names it.
                const unnamed = type === "targetsystems" && !asText(rec.name).trim() && asText(rec.groupId).trim();
                setDraft(unnamed ? { ...merged, name: asText(rec.groupId).trim().replace(/^t-/, "") } : merged);
            })
            .catch(() => { if (!cancelled) setLoadError("Couldn't load this record. Check that the control plane is reachable."); });
        return () => { cancelled = true; };
    }, [type, id, isNew, host, headers]);

    // Reference data for pickers. Failures just leave the pickers empty.
    useEffect(() => {
        const get = (path: string) => axios.get(`${host}${path}${path.includes("?") ? "&" : "?"}scaleguard=true`, { headers }).then(r => r.data).catch(() => null);
        if (type === "sourcesystems") {
            get("/certificates").then(d => Array.isArray(d) && setCertificates(formatData(d)));
            get("/asyncengines").then(d => d && setEngines(Object.values(d)));
            get("/apps").then(d => Array.isArray(d) && setApps(d));
            get("/config/targetsystems").then(d => setTargets(d?.targetsystems || []));
            get("/functions").then(d => setFunctions(d?.functions || []));
        }
        if (type === "targetsystems" || type === "hostgroups") {
            get("/config/hostgroups").then(d => setHostGroups(d?.hostgroups || []));
        }
        if (type === "targetsystems") get("/config/targetsystems").then(d => setTargets(d?.targetsystems || []));
    }, [type, host, headers]);

    const set = useCallback((k: string, v: any) => setDraft((d: any) => ({ ...d, [k]: v })), []);

    // the route's target picker: reload after creating a target or function in another tab; a picked function gets its target
    const reloadRouting = useCallback(() => {
        const get = (path: string) => axios.get(`${host}${path}?scaleguard=true`, { headers }).then(r => r.data).catch(() => null);
        get("/config/targetsystems").then(d => d && setTargets(d.targetsystems || []));
        get("/functions").then(d => d && setFunctions(d.functions || []));
    }, [host, headers]);
    const reloadHostGroups = useCallback(() => {
        axios.get(`${host}/config/hostgroups?scaleguard=true`, { headers }).then(r => setHostGroups(r.data?.hostgroups || [])).catch(() => {});
    }, [host, headers]);
    const pickFunction = useCallback(async (fn: { id: string; name: string }) => {
        try {
            const r = await axios.post(`${host}/functions/${encodeURIComponent(fn.id)}/target?scaleguard=true`, {}, { headers });
            const t = await axios.get(`${host}/config/targetsystems?scaleguard=true`, { headers });
            setTargets(t.data?.targetsystems || []);
            set("target", r.data.groupId);
        } catch (e: any) {
            toast({ title: `Couldn't connect ${fn.name}`, description: e?.response?.data?.message || "Check that the control plane is reachable.", status: "error", duration: 4000, isClosable: true, position: "top-right" });
        }
    }, [host, headers, set, toast]);
    const setScheme = (s: string) => setDraft((d: any) => {
        const next = { ...d, scheme: s };
        // Keep the port sensible when switching between http and https.
        if ("port" in d && (asText(d.port) === "" || asText(d.port) === defaultPort(d.scheme))) next.port = defaultPort(s) || d.port;
        return next;
    });

    const errors = useMemo(() => (draft ? validate(type, draft) : {}), [type, draft]);
    const errorCount = Object.keys(errors).length;
    const dirty = useMemo(() => !!draft && JSON.stringify(draft) !== JSON.stringify(original), [draft, original]);
    const err = (k: string) => (showErrors ? errors[k] : undefined);

    const save = useCallback(async () => {
        if (!draft) return;
        if (Object.keys(validate(type, draft)).length) {
            setShowErrors(true);
            toast({ title: "Some fields need attention", description: "Fix the highlighted fields, then save again.", status: "warning", duration: 3500, isClosable: true, position: "top-right" });
            return;
        }
        setSaving(true);
        try {
            const out = { ...draft };
            ["includeHeaders", "excludeHeaders"].forEach(k => { if (k in out) out[k] = parseMaybeJSON(out[k], {}); });
            if ("cachedResources" in out) out.cachedResources = (parseMaybeJSON(out.cachedResources, []) || []).filter((r: any) => asText(r?.pattern).trim());
            if (type === "sourcesystems") {
                out.async = isTrue(out.async);
                ["ipAllow", "ipDeny"].forEach(k => { out[k] = asText(out[k]).split(/[,\s]+/).filter(Boolean).join(","); });
                out.oauthScopes = asText(out.oauthScopes).split(/[,\s]+/).filter(Boolean).join(" ");
                ["http2", "http3", "grpc"].forEach(k => { out[k] = isOn(out[k]); });
                out.seo = isTrue(out.seo);
                out.httpsRedirect = isTrue(out.httpsRedirect);
                out.hstsDays = Number(out.hstsDays) || 0;       // 0 turns these off; a blank would leave the saved value
                out.sloTarget = Number(out.sloTarget) || 0;
                ["tokenIssuer", "tokenAudience", "tokenJwksUrl"].forEach(k => { out[k] = asText(out[k]).trim(); });
                if (out.signIn) {
                    const si = signInOf(out), list = (v: any) => asText(v).split(/[,\s]+/).filter(Boolean).join(", ");
                    out.signIn = { ...si, enabled: isTrue(si.enabled), issuer: asText(si.issuer).trim(), clientId: asText(si.clientId).trim(), allow: list(si.allow), paths: list(si.paths), except: list(si.except), sessionHours: Number(si.sessionHours) || 12 };
                }
                if (out.botCheck) {
                    const bot = botOf(out), list = (v: any) => asText(v).split(/[,\s]+/).filter(Boolean).join(", ");
                    out.botCheck = { enabled: isTrue(bot.enabled), type: bot.type, paths: list(bot.paths), except: list(bot.except) };
                }
                if (out.loginGuard) {
                    const lg = loginOf(out), list = (v: any) => asText(v).split(/[,\s]+/).filter(Boolean).join(", ");
                    out.loginGuard = { ...lg, enabled: isTrue(lg.enabled), challenge: isTrue(lg.challenge), paths: list(lg.paths), failStatuses: list(lg.failStatuses).replace(/ /g, ""),
                        countries: list(lg.countries).toUpperCase(), alertWebhook: asText(lg.alertWebhook).trim(), ...Object.fromEntries(NUM_LOGIN.map(k => [k, Number(lg[k])])) };
                }
            }
            // Blank optional numbers go out as -1 so the server falls back to its default (null wouldn't clear a saved value).
            NUMERIC_DEFAULTS.forEach(k => { if (k in out) out[k] = out[k] === null || out[k] === "" || out[k] === undefined ? -1 : Number(out[k]); });
            if (type === "targetsystems") {
                // blank numbers inside a mirror are left out (server default); [] clears all mirrors
                out.mirrors = mirrorList(out.mirrors).map((m: any) => {
                    const c: any = { ...m, name: asText(m.name).trim(), url: asText(m.url).trim() };
                    if (mirrorsToTarget(m)) { c.target = asText(m.target).trim(); c.url = ""; } else delete c.target;
                    ["percent", "maxAttempts", "timeoutSeconds"].forEach(k => { if (c[k] === null || c[k] === "" || Number(c[k]) <= 0) delete c[k]; else c[k] = Number(c[k]); });
                    return c;
                });
                out.tlsVerify = isTrue(out.tlsVerify);
                out.tlsServerName = asText(out.tlsServerName).trim();
                out.affinityKey = asText(out.affinityKey).trim() || "ip";
            }
            if (type === "hostgroups") {
                out.priority = parseInt(asText(out.priority) || "0", 10) || 0;
                out.loadFactor = parseFloat(asText(out.loadFactor) || "0") || 0;
            }
            await updateSource(out, type, auth);
            setOriginal(draft);
            toast({ title: isNew ? `${meta.noun} created` : "Changes saved", status: "success", duration: 2200, position: "top-right" });
            navigate("/home");
        } catch (e: any) {
            const msg = e?.response?.data?.message || e?.response?.statusText || e?.message || "The control plane rejected the request.";
            toast({ title: "Couldn't save", description: String(msg), status: "error", duration: 6000, isClosable: true, position: "top-right" });
        } finally {
            setSaving(false);
        }
    }, [draft, type, auth, isNew, meta.noun, navigate, toast]);

    const discard = () => { setDraft(original); setShowErrors(false); setFormVersion(v => v + 1); };

    // ⌘S / Ctrl+S saves.
    const saveRef = useRef(save);
    saveRef.current = save;
    useEffect(() => {
        const onKey = (e: KeyboardEvent) => {
            if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "s") { e.preventDefault(); saveRef.current(); }
        };
        window.addEventListener("keydown", onKey);
        return () => window.removeEventListener("keydown", onKey);
    }, []);

    // Warn before closing the tab with unsaved edits.
    useEffect(() => {
        if (!dirty) return;
        const h = (e: BeforeUnloadEvent) => { e.preventDefault(); e.returnValue = ""; };
        window.addEventListener("beforeunload", h);
        return () => window.removeEventListener("beforeunload", h);
    }, [dirty]);

    // ---------- states ----------
    if (loadError) {
        return (
            <div className="mx-auto max-w-lg py-20 text-center">
                <div className="mx-auto mb-4 flex h-12 w-12 items-center justify-center rounded-2xl bg-rose-500/10 text-rose-500"><FiAlertCircle /></div>
                <p className="text-base font-semibold text-slate-900 dark:text-white">{loadError}</p>
                <RouterLink to="/home" className="mt-4 inline-flex items-center gap-2 text-sm font-semibold text-teal-600 dark:text-teal-300"><FiArrowLeft /> Back to overview</RouterLink>
            </div>
        );
    }
    if (!draft) {
        return (
            <div className="mx-auto max-w-6xl space-y-4">
                <div className="h-16 w-72 animate-pulse rounded-xl bg-slate-200/70 dark:bg-white/[0.04]" />
                <div className="grid gap-4 lg:grid-cols-[minmax(0,1fr)_320px]">
                    <div className="space-y-4">{[0, 1, 2].map(i => <div key={i} className="sg-card h-48 animate-pulse" />)}</div>
                    <div className="sg-card h-64 animate-pulse" />
                </div>
            </div>
        );
    }

    const scheme = asText(draft.scheme) || "https";
    const rlNum = draft.rateLimit === null || draft.rateLimit === undefined || draft.rateLimit === "" ? -1 : Number(draft.rateLimit);
    const rlMode: "default" | "custom" | "unlimited" = rlNum < 0 ? "default" : rlNum === 0 ? "unlimited" : "custom";
    const isHttp = scheme === "http" || scheme === "https";
    const affinityMode = asText(draft.affinityKey).startsWith("header:") ? "header" : asText(draft.affinityKey) || "ip";
    const isSite = scheme === "site";   // a hosted site: like a function target, but without caching rules (the site sets its own)
    const isFn = scheme === "function" || isSite;   // no host group, upstream path, headers or connection settings
    const h2On = isOn(draft.http2);
    const h3On = scheme === "https" && isOn(draft.http3);
    const grpcOn = h2On && isOn(draft.grpc);
    const protocolChips = [
        { label: "HTTP/1.1", on: true }, { label: "HTTP/2", on: h2On }, { label: "HTTP/3", on: h3On }, { label: "gRPC", on: grpcOn },
    ];
    const title = asText(draft.name) || (type === "hostgroups" && draft.host ? `${draft.host}${draft.port ? ":" + draft.port : ""}` : "")
        || (!isNew ? asText(draft.groupId) || asText(draft.host) : "") || `New ${meta.noun.toLowerCase()}`;

    // ---------- section content per type ----------
    const sourceSections = (
        <>
            <Section id="sec-identity" icon={FiServer} title="Listener" description="The address clients call. ScaleGuard answers requests that match it.">
                <Field label="Name" required htmlFor="f-name" error={err("name")} hint="Shown in the dashboard and logs." span={2}>
                    <TextInput id="f-name" value={draft.name} onChange={v => set("name", v)} placeholder="Public API" error={!!err("name")} />
                </Field>
                <Field label="Protocol" required htmlFor="f-scheme" span={2}>
                    <Segmented id="f-scheme" value={scheme} onChange={setScheme} options={[
                        { value: "https", label: "HTTPS" }, { value: "http", label: "HTTP" }, { value: "tcp", label: "TCP" }, { value: "kafka", label: "Kafka" },
                    ]} />
                </Field>
                {scheme !== "tcp" && (
                    <Field label="Hostname" required htmlFor="f-host" error={err("host")} hint="The domain clients use, for example api.example.com.">
                        <TextInput id="f-host" value={draft.host} onChange={v => set("host", v)} placeholder="api.example.com" mono error={!!err("host")} />
                    </Field>
                )}
                <Field label="Port" required htmlFor="f-port" error={err("port")} hint={scheme === "https" ? "443 is standard for HTTPS." : scheme === "http" ? "80 is standard for HTTP." : undefined}>
                    <TextInput id="f-port" value={draft.port} onChange={v => set("port", v.replace(/[^\d]/g, ""))} placeholder={defaultPort(scheme) || "9000"} inputMode="numeric" mono error={!!err("port")} />
                </Field>
                {scheme !== "tcp" && (
                    <Field label={scheme === "kafka" ? "Topics" : "Path prefix"} required={scheme === "kafka"} htmlFor="f-base" error={err("basePath")} span={2}
                        hint={scheme === "kafka" ? "Comma-separated topic names, for example orders,payments." : "Only requests under this path match. Use / to match everything."}>
                        <TextInput id="f-base" value={scheme === "kafka" && draft.basePath === "/" ? "" : draft.basePath} onChange={v => set("basePath", v)} placeholder={scheme === "kafka" ? "orders,payments" : "/"} mono error={!!err("basePath")} />
                    </Field>
                )}
            </Section>

            <Section id="sec-routing" icon={FiArrowRight} title="Routing" description="Where matched traffic is forwarded.">
                <div className="sm:col-span-2">
                    <p className="mb-2 text-sm font-medium text-slate-700 dark:text-slate-200">Send traffic to <span className="text-rose-500">*</span></p>
                    <TargetPicker value={asText(draft.target)} onChange={v => set("target", v)} targets={targets} functions={functions}
                        error={err("target")} onPickFunction={pickFunction} onReload={reloadRouting} />
                </div>
                <Field label="Group ID" htmlFor="f-group" hint="Optional label to group related sources.">
                    <TextInput id="f-group" value={draft.groupId} onChange={v => set("groupId", v)} placeholder="s-public" mono />
                </Field>
            </Section>

            {isHttp && (
                <Section id="sec-protocols" icon={FiRadio} title="Protocols" description="What clients can speak to this route. HTTP/1.1 always works; turn the others on or off per route.">
                    <div className="flex flex-wrap gap-2 sm:col-span-2" aria-label="Enabled protocols">
                        {protocolChips.map(c => (
                            <span key={c.label} className={`rounded-full border px-3 py-0.5 text-xs font-semibold ${c.on ? "border-teal-400/40 bg-teal-400/10 text-teal-700 dark:text-teal-300" : "border-slate-200 text-slate-400 line-through dark:border-white/10"}`}>{c.label}</span>
                        ))}
                    </div>
                    <Toggle id="f-http2" label="HTTP/2" checked={h2On} onChange={v => set("http2", v)}
                        description={scheme === "https"
                            ? "Negotiated during the TLS handshake (ALPN h2). Browsers get multiplexed requests on one connection; required for gRPC."
                            : "h2c with prior knowledge on plain HTTP, as used by gRPC clients without TLS. Browsers only use HTTP/2 over HTTPS."} />
                    <Toggle id="f-http3" label="HTTP/3 (QUIC)" checked={h3On} disabled={scheme !== "https"} onChange={v => set("http3", v)}
                        description={scheme !== "https"
                            ? "HTTP/3 always runs over TLS: switch the listener to HTTPS to offer it."
                            : <>Served over UDP on port {asText(draft.port) || "443"} with the same certificate, and advertised with <span className="font-mono">Alt-Svc: h3=":{asText(draft.port) || "443"}"</span> so browsers switch on their next request. Faster on lossy and mobile networks. Open UDP {asText(draft.port) || "443"} in your firewall.</>} />
                    <Toggle id="f-grpc" label="gRPC" checked={grpcOn} disabled={!h2On} onChange={v => set("grpc", v)}
                        description={!h2On
                            ? "gRPC needs HTTP/2. Turn HTTP/2 on to proxy gRPC calls."
                            : "Requests with content-type application/grpc are relayed message by message to the target over HTTP/2 (h2c, or h2 over TLS for an HTTPS target): unary and streaming calls, trailers intact. When off, gRPC clients get UNIMPLEMENTED."} />
                </Section>
            )}

            {isHttp && (
                <Section id="sec-slo" icon={FiTrendingUp} title="Availability objective" description="Get an alert when this route fails so often that it will miss its goal. Needs an alert channel (Alerts page) and request analytics.">
                    <Field label="Requests that must succeed" htmlFor="f-slo" span={2} error={err("sloTarget")}
                        hint={Number(draft.sloTarget) >= 90 && Number(draft.sloTarget) < 100
                            ? `Allows ${Math.round((100 - Number(draft.sloTarget)) * 1000)} failed requests in 100,000. You're told when they are used up at least 6 times too fast.`
                            : "For example 99.9. Blank = no objective."}>
                        <span className="flex items-center gap-2">
                            <input id="f-slo" inputMode="decimal" value={Number(draft.sloTarget) === 0 ? "" : asText(draft.sloTarget)} placeholder="99.9" onChange={e => set("sloTarget", e.target.value.replace(/[^\d.]/g, ""))}
                                className={`${inputCls} ${err("sloTarget") ? errBorder : okBorder} w-28 font-mono text-sm`} />
                            <span className="text-xs text-slate-500">percent</span>
                        </span>
                    </Field>
                </Section>
            )}

            {isHttp && (
                <Section id="sec-seo" icon={FiTrendingUp} title="SEO & AEO" description="Search and AI visibility analysis for this route. Off by default; only routes switched on here appear on the SEO & AEO page.">
                    <Toggle id="f-seo" label="Analyse SEO & AEO" checked={isTrue(draft.seo)} onChange={v => set("seo", v)}
                        description="Classifies this route's traffic into search crawlers, AI assistants and the visits they send, and lets you audit the site (robots.txt, sitemaps, llms.txt, pages). Uses the access log already collected; no extra requests to your users." />
                </Section>
            )}

            {isHttp && (
                <Section id="sec-tls" icon={FiLock} title="TLS certificate" description="How ScaleGuard proves this hostname to clients.">
                    <Toggle id="f-auto" label="Get and renew a certificate automatically" description="ScaleGuard requests a free certificate for the hostname and renews it before it expires."
                        checked={isTrue(draft.autoProcure)} onChange={v => set("autoProcure", v)} />
                    {!isTrue(draft.autoProcure) && (
                        <Field label="Use an existing certificate" htmlFor="f-cert" span={2} hint={certificates.length ? undefined : "No certificates are installed yet. Add one on the Certificates page."}>
                            <SelectInput id="f-cert" value={draft.certificateId} onChange={v => set("certificateId", v)}>
                                <option value="">No certificate</option>
                                {certificates.map((c: any) => (
                                    <option key={c.id} value={c.id}>{(c.json?.identifiers || []).map((s: any) => s.value).join(", ") || c.id}</option>
                                ))}
                            </SelectInput>
                        </Field>
                    )}
                    {scheme === "https" && (<>
                        <Toggle id="f-redirect" label="Redirect http:// to https://" checked={isTrue(draft.httpsRedirect)} onChange={v => set("httpsRedirect", v)}
                            description="Visitors of this host and path over plain HTTP are sent here (308), even if an HTTP route matches too. Certificate checks keep working." />
                        <Field label="Browsers remember to use HTTPS for" htmlFor="f-hsts" span={2} error={err("hstsDays")}
                            hint="Strict-Transport-Security. Until it runs out, browsers refuse plain HTTP and certificate errors for this host, so start with 1 day and raise it later (180 is common). Blank = off.">
                            <span className="flex items-center gap-2">
                                <input id="f-hsts" inputMode="numeric" value={Number(draft.hstsDays) > 0 ? asText(draft.hstsDays) : ""} placeholder="off" onChange={e => set("hstsDays", Number(e.target.value.replace(/[^\d]/g, "")))}
                                    className={`${inputCls} ${err("hstsDays") ? errBorder : okBorder} w-28 font-mono text-sm`} />
                                <span className="text-xs text-slate-500">days</span>
                            </span>
                        </Field>
                    </>)}
                </Section>
            )}

            <Section id="sec-security" icon={FiShield} title="App security" description="Require an OAuth 2.0 access token. Requests without a valid token for the app get 401 (gRPC: UNAUTHENTICATED).">
                <Field label="Security app" htmlFor="f-sec" span={2} hint={apps.length ? <>Clients get tokens at <span className="font-mono">/oauth2/token</span> on this route's address. Manage apps and clients on the App Security page.</> : "No security apps yet. Create one on the App Security page."}>
                    <SelectInput id="f-sec" value={draft.secappid} onChange={v => set("secappid", v)}>
                        <option value="">{asText(draft.tokenIssuer).trim() ? "None" : "None — open to everyone"}</option>
                        {apps.map((a: any) => <option key={a.id} value={a.id}>{a.name || a.id}</option>)}
                    </SelectInput>
                </Field>
                <Field label="Tokens from your own sign-in service" htmlFor="f-issuer" span={2} error={err("tokenIssuer")}
                    hint="Google, Microsoft Entra, Auth0, Okta, Keycloak or any OpenID Connect issuer, exactly as in the token's iss. ScaleGuard checks the token and passes it on; users sign in as before. Blank = off.">
                    <TextInput id="f-issuer" value={draft.tokenIssuer} onChange={v => set("tokenIssuer", v)} placeholder="https://login.example.com/" mono error={!!err("tokenIssuer")} />
                </Field>
                {asText(draft.tokenIssuer).trim() ? (<>
                    <Field label="Audience" required htmlFor="f-aud" error={err("tokenAudience")} hint="The aud your API's tokens carry. Several: separate with spaces.">
                        <TextInput id="f-aud" value={draft.tokenAudience} onChange={v => set("tokenAudience", v)} placeholder="orders-api" mono error={!!err("tokenAudience")} />
                    </Field>
                    <Field label="Key set address" htmlFor="f-jwks" error={err("tokenJwksUrl")} hint="Blank = found automatically.">
                        <TextInput id="f-jwks" value={draft.tokenJwksUrl} onChange={v => set("tokenJwksUrl", v)} placeholder="https://…/jwks.json" mono error={!!err("tokenJwksUrl")} />
                    </Field>
                </>) : null}
                {draft.secappid || asText(draft.tokenIssuer).trim() ? (
                    <Field label="Required scopes" htmlFor="f-oscopes" span={2} error={err("oauthScopes")}
                        hint="Space-separated. A token must carry all of them, otherwise 403 insufficient_scope. Blank = any valid token.">
                        <TextInput id="f-oscopes" value={draft.oauthScopes} onChange={v => set("oauthScopes", v)} placeholder="orders:read" mono error={!!err("oauthScopes")} />
                    </Field>
                ) : null}
            </Section>

            <Section id="sec-protect" icon={FiShield} title="Rate limit, access & firewall" description="Protect this route from floods, unwanted clients and common attacks.">
                <Field label="Requests per client" htmlFor="f-rl" span={2}
                    hint={rlMode === "default" ? "Follows the default on the Rate limiting page." : rlMode === "unlimited" ? "No limit for this route." : `About ${(Math.max(1, Number(draft.rateLimit) || 0) / 60).toFixed(1)} requests per second per client.`}>
                    <div className="flex flex-wrap items-center gap-2">
                        <Segmented id="f-rl" value={rlMode} onChange={v => set("rateLimit", v === "default" ? -1 : v === "unlimited" ? 0 : (Number(draft.rateLimit) > 0 ? draft.rateLimit : 6000))} options={[
                            { value: "default", label: "Default" }, { value: "custom", label: "Custom" }, { value: "unlimited", label: "Unlimited" },
                        ]} />
                        {rlMode === "custom" && (
                            <span className="flex items-center gap-2">
                                <input id="f-rl-value" inputMode="numeric" value={asText(draft.rateLimit)} onChange={e => set("rateLimit", parseInt(e.target.value.replace(/[^\d]/g, "") || "1", 10))}
                                    className={`${inputCls} ${okBorder} w-32 font-mono text-sm`} />
                                <span className="text-xs text-slate-500">per minute</span>
                            </span>
                        )}
                    </div>
                </Field>
                <Field label="Allow only these clients" htmlFor="f-ipAllow" error={err("ipAllow")}
                    hint={<>IPs or CIDR ranges, comma-separated. Everyone else gets 403. Blank = open to all.</>}>
                    <TextInput id="f-ipAllow" value={draft.ipAllow} onChange={v => set("ipAllow", v)} placeholder="10.0.0.0/8, 192.168.1.20" mono error={!!err("ipAllow")} />
                </Field>
                <Field label="Always refuse" htmlFor="f-ipDeny" error={err("ipDeny")}
                    hint={<>Refused on this route only (the Rate limiting page has a gateway-wide blocklist).</>}>
                    <TextInput id="f-ipDeny" value={draft.ipDeny} onChange={v => set("ipDeny", v)} placeholder="203.0.113.0/24" mono error={!!err("ipDeny")} />
                </Field>
                {!isNew && (
                    <RouterLink to={`/firewall?route=${id}`} className="flex items-center justify-between rounded-xl border border-slate-200 bg-white/60 p-4 text-sm font-medium text-slate-800 transition-colors hover:border-teal-400/40 dark:border-white/10 dark:bg-white/[0.02] dark:text-slate-100 sm:col-span-2">
                        <span>Web application firewall rules for this route<span className="mt-0.5 block text-xs font-normal text-slate-500 dark:text-slate-400">SQL injection, XSS, path traversal and more — configured on the Firewall page.</span></span>
                        <FiArrowRight className="shrink-0 text-slate-400" />
                    </RouterLink>
                )}
            </Section>

            {isHttp && (() => {
                const lg = loginOf(draft), setLg = (k: string, v: any) => set("loginGuard", { ...lg, [k]: v });
                const si = signInOf(draft);
                const signInMode = isTrue(si.enabled) ? "add" : isTrue(lg.enabled) ? "protect" : "none";
                // one choice at a time: an application either has a login page or it has none. The other one's settings are kept, only switched off.
                const setSignInMode = (m: string) => setDraft((d: any) => ({ ...d, loginGuard: { ...loginOf(d), enabled: m === "protect" }, signIn: { ...signInOf(d), enabled: m === "add" } }));
                const num = (k: string, label: string, hint: string, unit?: string) => (
                    <Field label={label} htmlFor={`f-lg-${k}`} error={err(`login.${k}`)} hint={hint}>
                        <span className="flex items-center gap-2">
                            <input id={`f-lg-${k}`} inputMode="numeric" value={asText((lg as any)[k])} onChange={e => setLg(k, e.target.value.replace(/[^\d]/g, ""))}
                                className={`${inputCls} ${err(`login.${k}`) ? errBorder : okBorder} w-28 font-mono text-sm`} />
                            {unit && <span className="text-xs text-slate-500">{unit}</span>}
                        </span>
                    </Field>
                );
                return (
                    <Section id="sec-login" icon={FiLock} title="Sign-in" collapsible defaultOpen={signInMode !== "none"}
                        badge={<Tag>{signInMode === "add" ? "Added by ScaleGuard" : signInMode === "protect" ? "Protecting the app's own login" : "Off"}</Tag>}
                        description="Either protect the login page your application already has, or add a sign-in in front of an application that has none. Off by default.">
                        <fieldset className="grid gap-2 sm:col-span-2">
                            <legend className="mb-2 text-sm font-medium text-slate-800 dark:text-slate-100">Does this application have its own login page?</legend>
                            {SIGNIN_CHOICES.map(c => (
                                <label key={c.value} htmlFor={`f-signin-${c.value}`} className={`flex cursor-pointer items-start gap-3 rounded-xl border p-4 transition-colors ${signInMode === c.value ? "border-teal-400/70 bg-teal-500/5" : "border-slate-200 bg-white/60 hover:border-teal-400/40 dark:border-white/10 dark:bg-white/[0.02]"}`}>
                                    <input type="radio" id={`f-signin-${c.value}`} name="f-signin-mode" className="mt-1 accent-teal-500" checked={signInMode === c.value} onChange={() => setSignInMode(c.value)} />
                                    <span className="min-w-0">
                                        <span className="block text-sm font-medium text-slate-800 dark:text-slate-100">{c.label}</span>
                                        <span className="mt-0.5 block text-xs leading-relaxed text-slate-500 dark:text-slate-400">{c.what}</span>
                                        <span className="mt-1 block text-xs leading-relaxed text-slate-500 dark:text-slate-400"><span className="font-medium text-slate-700 dark:text-slate-300">Use it when:</span> {c.when}</span>
                                    </span>
                                </label>
                            ))}
                        </fieldset>
                        {isTrue(lg.enabled) && isTrue(si.enabled) && (
                            <p className="rounded-lg border border-amber-400/40 bg-amber-500/5 p-3 text-xs text-amber-700 dark:text-amber-300 sm:col-span-2">
                                This route has both on: login protection is also running. It stays that way until you pick an option above, which keeps only that one.
                            </p>
                        )}
                        {signInMode === "add" && (
                            <SignInFields value={si} onChange={v => set("signIn", v)}
                                callback={`${scheme}://${asText(draft.host).split(":")[0] || "your-host"}${asText(draft.port) && asText(draft.port) !== (scheme === "https" ? "443" : "80") ? `:${asText(draft.port)}` : ""}/.scaleguard/signin/callback`} />
                        )}
                        {signInMode === "protect" && (<>
                            <Field label="Login paths" htmlFor="f-lg-paths" span={2} error={err("login.paths")}
                                hint={<>Comma-separated. <span className="font-mono">/login</span> also covers <span className="font-mono">/login/…</span>; <span className="font-mono">*</span> matches anything (<span className="font-mono">/api/*/auth</span>). The rules below apply to these paths only.</>}>
                                <TextInput id="f-lg-paths" value={lg.paths} onChange={v => setLg("paths", v)} placeholder="/login, /api/auth/token" mono error={!!err("login.paths")} />
                            </Field>
                            <Field label="Failed sign-in answers" htmlFor="f-lg-fail" error={err("login.failStatuses")}
                                hint="Your app's responses that mean wrong password. Usually 401 or 403.">
                                <TextInput id="f-lg-fail" value={lg.failStatuses} onChange={v => setLg("failStatuses", v)} placeholder="401,403" mono error={!!err("login.failStatuses")} />
                            </Field>
                            {num("windowMinutes", "Counting window", "Failures are counted per client IP over this time.", "minutes")}
                            {num("maxFailures", "Slow down after", "Failed sign-ins, then that IP's sign-ins get 429 until the window ends. 0 = off.", "failures")}
                            {num("banAfter", "Block the IP after", "Failed sign-ins, then the IP is blocked on every route and node. 0 = off.", "failures")}
                            {num("banMinutes", "Block for", "How long an automatic block lasts. It shows on the Blocked IPs page, where you can lift it.", "minutes")}
                            {num("wafBanAfter", "Block after firewall hits", "Requests the firewall refuses on this route (any path), then the IP is blocked. 0 = off.", "hits")}
                            <Toggle id="f-lg-chk" label="Bot check before the login page" checked={isTrue(lg.challenge)} onChange={v => setLg("challenge", v)}
                                description="Browsers solve a short puzzle (under a second) once every 12 hours, then go straight through. Scripts that don't run JavaScript get 403. Leave off if a mobile app or API client calls these paths directly." />
                            <Field label="Countries" htmlFor="f-lg-cc" error={err("login.countries")}
                                hint="Two-letter codes. Needs IP location on (Visitor map). An IP not located yet is let through. Blank = any country.">
                                <TextInput id="f-lg-cc" value={lg.countries} onChange={v => setLg("countries", v)} placeholder="IN, AE" mono error={!!err("login.countries")} />
                            </Field>
                            <Field label="Country rule" htmlFor="f-lg-ccmode">
                                <Segmented id="f-lg-ccmode" value={lg.countryMode === "deny" ? "deny" : "allow"} onChange={v => setLg("countryMode", v)} options={[
                                    { value: "allow", label: "Only these" }, { value: "deny", label: "All but these" },
                                ]} />
                            </Field>
                            <Field label="Alert webhook" htmlFor="f-lg-hook" span={2} error={err("login.alertWebhook")}
                                hint="Slack, Teams, Discord or any URL that takes a JSON POST. Sent when an IP is slowed down or blocked; at most 20 a minute per route. Blank = no alerts.">
                                <TextInput id="f-lg-hook" value={lg.alertWebhook} onChange={v => setLg("alertWebhook", v)} placeholder="https://hooks.slack.com/services/…" mono error={!!err("login.alertWebhook")} />
                            </Field>
                        </>)}
                    </Section>
                );
            })()}

            {isHttp && (
                <Section id="sec-bot" icon={FiCpu} title="Bot check" collapsible defaultOpen={isTrue(botOf(draft).enabled)}
                    description="Visitors prove they use a real browser before they reach this route, then go straight through for 12 hours. Off by default.">
                    <BotCheckFields value={botOf(draft)} onChange={v => set("botCheck", v)} errors={{ paths: err("bot.paths"), except: err("bot.except") }} />
                </Section>
            )}

            {isHttp && (
                <Section id="sec-crawlers" icon={FiCpu} title="AI crawlers" collapsible defaultOpen={CRAWLER_KINDS.some(k => draft.crawlers?.[k.key] === "block")}
                    description="Choose which kinds of crawler may read this route. All allowed by default.">
                    <CrawlerFields value={draft.crawlers} onChange={v => set("crawlers", v)} host={auth.data.host} token={auth.data.token} />
                </Section>
            )}

            {isHttp && (
                <Section id="sec-advanced" icon={FiZap} title="Async processing & auth" description="Queue requests through an async engine and look up JWT keys." collapsible
                    defaultOpen={isTrue(draft.async) || !!draft.callbackId || !!draft.jwtKeylookup}>
                    <Toggle id="f-async" label="Process requests asynchronously" description="Requests are accepted right away and delivered to the upstream through an async engine."
                        checked={isTrue(draft.async)} onChange={v => set("async", v)} />
                    {isTrue(draft.async) && (
                        <Field label="Async engine" required htmlFor="f-engine" error={err("asyncEngine")} span={2} hint={engines.length ? undefined : "No async engines yet. Create one on the Async Engines page."}>
                            <SelectInput id="f-engine" value={draft.asyncEngine} onChange={v => set("asyncEngine", v)} error={!!err("asyncEngine")}>
                                <option value="">Choose an engine…</option>
                                {engines.map((e: any) => <option key={e.name} value={e.name}>{e.name} · {e.type}</option>)}
                            </SelectInput>
                        </Field>
                    )}
                    <Field label="Callback ID" htmlFor="f-cb" hint="Identifies the callback for async responses.">
                        <TextInput id="f-cb" value={draft.callbackId} onChange={v => set("callbackId", v)} placeholder="cb-orders" mono />
                    </Field>
                    <Field label="JWT key lookup" htmlFor="f-jwt" hint="Reference to the key used to verify tokens.">
                        <TextInput id="f-jwt" value={draft.jwtKeylookup} onChange={v => set("jwtKeylookup", v || null)} placeholder="jwks-main" mono />
                    </Field>
                </Section>
            )}
        </>
    );

    const targetSections = (
        <>
            <Section id="sec-identity" icon={FiLayers} title={isSite ? "Site target" : isFn ? "Function target" : "Upstream route"} description={isFn ? "Sources route here using the group ID." : "Which host group serves this route, and over which protocol."}>
                <Field label="Name" required htmlFor="f-name" error={err("name")} span={2}>
                    <TextInput id="f-name" value={draft.name} onChange={v => set("name", v)} placeholder="Orders API backend" error={!!err("name")} />
                </Field>
                {isSite ? (
                    <div className="rounded-xl border border-slate-200 bg-slate-50/70 p-4 text-xs leading-relaxed text-slate-600 dark:border-white/10 dark:bg-white/[0.02] dark:text-slate-300 sm:col-span-2">
                        This target serves a <b>hosted site</b>, so it has no host group or upstream path.
                        Its deploys and settings are under <a className="font-semibold underline" href={`${process.env.PUBLIC_URL || ""}/sites?id=${encodeURIComponent(asText(draft.host))}`}>Platform → Sites</a>.
                    </div>
                ) : isFn ? (
                    <div className="rounded-xl border border-slate-200 bg-slate-50/70 p-4 text-xs leading-relaxed text-slate-600 dark:border-white/10 dark:bg-white/[0.02] dark:text-slate-300 sm:col-span-2">
                        This target is answered by a <b>cloud function</b> ({asText(draft.host) || "unknown"}), so it has no host group or upstream path.
                        Edit the code, limits and permissions under <a className="font-semibold underline" href={`${process.env.PUBLIC_URL || ""}/functions?id=${encodeURIComponent(asText(draft.host))}`}>Platform → Cloud functions</a>.
                    </div>
                ) : (
                <Field label="Protocol to upstream" required htmlFor="f-scheme" span={2}>
                    <Segmented id="f-scheme" value={scheme} onChange={setScheme} options={[
                        { value: "https", label: "HTTPS" }, { value: "http", label: "HTTP" }, { value: "tcp", label: "TCP" }, { value: "kafka", label: "Kafka" },
                    ]} />
                </Field>
                )}
                {!isFn && (
                    <div className="sm:col-span-2">
                        <p className="mb-2 text-sm font-medium text-slate-700 dark:text-slate-200">Host group <span className="text-rose-500">*</span> <span className="font-normal text-slate-500">· the servers that handle this target</span></p>
                        <HostGroupPicker id="f-hg" value={asText(draft.hostGroupId)} onChange={v => set("hostGroupId", v)} hostGroups={hostGroups}
                            error={err("hostGroupId")} onReload={reloadHostGroups} newGroup="Type a group ID instead" placeholder="h-orders" />
                    </div>
                )}
                <Field label="Group ID" htmlFor="f-group" hint="Sources route here using this ID.">
                    <TextInput id="f-group" value={draft.groupId} onChange={v => set("groupId", v)} placeholder="t-orders" mono />
                </Field>
                {isHttp && (
                    <Field label="Upstream path prefix" htmlFor="f-base" span={2} hint="Prepended to the request path when forwarding. Use / to keep paths as they are.">
                        <TextInput id="f-base" value={draft.basePath} onChange={v => set("basePath", v)} placeholder="/" mono />
                    </Field>
                )}
            </Section>

            {isHttp && (
                <Section id="sec-upstream" icon={FiClock} title="Upstream connection" description="How ScaleGuard talks to the servers in the host group.">
                    <div className="rounded-xl border border-slate-200 bg-slate-50/70 p-4 text-xs leading-relaxed text-slate-600 dark:border-white/10 dark:bg-white/[0.02] dark:text-slate-300 sm:col-span-2">
                        Requests reach the servers over <b>HTTP/1.1 with keep-alive</b>, whatever the client used (HTTP/1.1, HTTP/2 or HTTP/3).
                        {" "}gRPC calls go over <b>HTTP/2</b>: {scheme === "https" ? <><span className="font-mono">h2</span> over TLS</> : <>cleartext <span className="font-mono">h2c</span></>}.
                    </div>
                    <Field label="Load balancing" htmlFor="f-lb" span={2} hint={asText(draft.lbStrategy).toUpperCase() === "LEAST_LOADED"
                        ? <>Servers report how busy they are in the <span className="font-mono">endpoint-load-metrics</span> response header. Until they do, this works like least connections.</>
                        : "How requests are shared among the servers in the host group."}>
                        <SelectInput id="f-lb" value={asText(draft.lbStrategy).toUpperCase() || "ROUND_ROBIN"} onChange={v => set("lbStrategy", v)}>
                            <option value="ROUND_ROBIN">Round robin (default)</option>
                            <option value="LEAST_CONNECTIONS">Least connections</option>
                            <option value="LEAST_LOADED">Least loaded, by reported CPU and memory</option>
                            <option value="WEIGHTED">By server weight</option>
                            <option value="ACTIVE_STANDBY">Active / standby</option>
                            <option value="SESSION_AFFINITY">Same server for the same visitor</option>
                        </SelectInput>
                    </Field>
                    {asText(draft.lbStrategy).toUpperCase() === "SESSION_AFFINITY" && (
                        <Field label="Recognise a visitor by" htmlFor="f-affinity" span={2}
                            hint={affinityMode === "cookie" ? <>ScaleGuard sets a cookie named <span className="font-mono">sg_affinity</span>. Best for apps that keep sign-ins in a server's memory.</>
                                : affinityMode === "header" ? "Requests with the same value go to the same server. Requests without the header are shared evenly."
                                : "Everyone behind one office or mobile network address goes to the same server."}>
                            <div className="grid gap-2 sm:grid-cols-2">
                                <SelectInput id="f-affinity" value={affinityMode} onChange={v => set("affinityKey", v === "header" ? "header:" : v)}>
                                    <option value="ip">IP address (default)</option>
                                    <option value="cookie">A cookie ScaleGuard sets</option>
                                    <option value="header">A request header</option>
                                </SelectInput>
                                {affinityMode === "header" && <TextInput id="f-affinity-header" value={asText(draft.affinityKey).slice(7)} onChange={v => set("affinityKey", `header:${v.trim()}`)} placeholder="X-User-Id" mono />}
                            </div>
                        </Field>
                    )}
                    <Field label="Slow start" htmlFor="f-slow" hint="A new or recovered server gets its share of requests gradually over this time. Blank is off.">
                        <OptionalNumber id="f-slow" value={draft.slowStartSeconds} onChange={v => set("slowStartSeconds", v)} placeholder="Off" unit="seconds" />
                    </Field>
                    <Field label="Connections kept open" htmlFor="f-keep" hint="Idle connections per server and processor core, reused by HTTP/2 and HTTP/3 visitors so requests skip connecting. 32 is a good start. Blank is off.">
                        <OptionalNumber id="f-keep" value={draft.keepaliveConnections} onChange={v => set("keepaliveConnections", v)} placeholder="Off" unit="connections" />
                    </Field>
                    <Field label="Connect timeout" htmlFor="f-cto" hint={<>Give up on a server that doesn't accept the connection.</>}>
                        <OptionalNumber id="f-cto" value={draft.connectTimeoutMs} onChange={v => set("connectTimeoutMs", v)} placeholder="5000 (default)" unit="ms" />
                    </Field>
                    <Field label="Response timeout" htmlFor="f-rto" hint={<>Answer 504 when a server goes quiet mid-request.</>}>
                        <OptionalNumber id="f-rto" value={draft.readTimeoutSeconds} onChange={v => set("readTimeoutSeconds", v)} placeholder="60 (default)" unit="seconds" />
                    </Field>
                    <Field label="Retries on another server" htmlFor="f-retries" hint={<>When a server refuses the connection, try the next one. 0 turns it off.</>}>
                        <OptionalNumber id="f-retries" value={draft.retries} onChange={v => set("retries", v)} placeholder="1 (default)" />
                    </Field>
                    {scheme === "https" && (
                        <>
                            <Toggle id="f-tlsverify" label="Verify the server's certificate" checked={isTrue(draft.tlsVerify)} onChange={v => set("tlsVerify", v)}
                                description="Reject servers whose certificate isn't trusted or doesn't match the name below. Off by default so self-signed internal certificates work." />
                            <Field label="TLS server name (SNI)" htmlFor="f-sni" span={2} hint={<>Sent in the TLS handshake and checked against the certificate. Leave blank to use each server's host. Set it when servers are addressed by IP.</>}>
                                <TextInput id="f-sni" value={draft.tlsServerName} onChange={v => set("tlsServerName", v)} placeholder="api.internal.example.com" mono />
                            </Field>
                        </>
                    )}
                </Section>
            )}

            {isHttp && (
                <Section id="sec-headers" icon={FiCornerDownLeft} title="Request headers" description="Add or strip headers on requests forwarded to the upstream.">
                    <Field label="Add these headers" htmlFor="f-inc-k0" span={2}>
                        <KeyValueEditor key={`inc-${formVersion}`} id="f-inc" value={draft.includeHeaders} onChange={v => set("includeHeaders", v)} />
                    </Field>
                    <Field label="Remove these headers" htmlFor="f-exc-k0" span={2}>
                        <KeyValueEditor key={`exc-${formVersion}`} id="f-exc" value={draft.excludeHeaders} onChange={v => set("excludeHeaders", v)} valuePlaceholder="(optional)" />
                    </Field>
                </Section>
            )}

            {(isHttp || (isFn && !isSite)) && (
                <Section id="sec-cache" icon={FiZap} title="Edge caching" description={isFn ? "Serve repeat function answers from the cache instead of running the function." : "Serve repeat responses from ScaleGuard instead of the upstream."}>
                    <Toggle id="f-cache" label="Enable caching" description="Only URLs that match a rule below are cached." checked={isTrue(draft.enableCache)} onChange={v => set("enableCache", v)} />
                    {(isTrue(draft.enableCache) || (isHttp && isTrue(draft.serveLastGood))) && (
                        <Field label="Cache rules" htmlFor="f-rules-p0" span={2}
                            hint={isTrue(draft.enableCache) ? "Pattern, method and how long to keep the response. With “Serve last good response” on, the same rules pick the calls that get a fallback."
                                : "Caching is off: these rules only pick which calls get a last-good fallback (every GET already does), e.g. POST /api/search."}>
                            <CacheRulesEditor id="f-rules" value={draft.cachedResources} onChange={v => set("cachedResources", v)} />
                        </Field>
                    )}
                </Section>
            )}

            {isHttp && (
                <Section id="sec-resilience" icon={FiShield} title="Resilience" description="Stop calling an upstream that keeps failing, and keep clients served with the last good answers meanwhile.">
                    <Toggle id="f-cb" label="Circuit breaker" checked={isTrue(draft.circuitBreaker)} onChange={v => set("circuitBreaker", v)}
                        description="When too many recent requests fail (5xx, timeouts, refused connections), stop sending requests for a while, then let one trial request decide whether to resume." />
                    {isTrue(draft.circuitBreaker) && (
                        <>
                            <Field label="Open at error rate" htmlFor="f-cb-pct" hint="Share of failed requests in the window.">
                                <OptionalNumber id="f-cb-pct" value={draft.cbErrorPercent} onChange={v => set("cbErrorPercent", v)} placeholder="50 (default)" unit="%" />
                            </Field>
                            <Field label="Minimum requests" htmlFor="f-cb-min" hint="Don't judge on fewer requests than this.">
                                <OptionalNumber id="f-cb-min" value={draft.cbMinRequests} onChange={v => set("cbMinRequests", v)} placeholder="20 (default)" />
                            </Field>
                            <Field label="Window" htmlFor="f-cb-win" hint="How far back requests are counted (up to 120).">
                                <OptionalNumber id="f-cb-win" value={draft.cbWindowSeconds} onChange={v => set("cbWindowSeconds", v)} placeholder="10 (default)" unit="seconds" />
                            </Field>
                            <Field label="Stay open for" htmlFor="f-cb-open" hint="Then one trial request goes through.">
                                <OptionalNumber id="f-cb-open" value={draft.cbOpenSeconds} onChange={v => set("cbOpenSeconds", v)} placeholder="30 (default)" unit="seconds" />
                            </Field>
                        </>
                    )}
                    <Toggle id="f-lastgood" label="Serve last good response" checked={isTrue(draft.serveLastGood)} onChange={v => set("serveLastGood", v)}
                        description={<>Remember the last successful answer for each request (same method, URL, host, rule headers and body) and send it instead of an error while the circuit is open or the upstream fails. Clients see <span className="font-mono">X-ScaleGuard-Fallback</span>. Covers every GET; add cache rules for other calls.</>} />
                    {isTrue(draft.serveLastGood) && (
                        <Field label="Keep last good answers for" htmlFor="f-lg-ttl" hint="Older answers are not served.">
                            <OptionalNumber id="f-lg-ttl" value={draft.lastGoodTtlSeconds} onChange={v => set("lastGoodTtlSeconds", v)} placeholder="86400 (1 day)" unit="seconds" />
                        </Field>
                    )}
                </Section>
            )}

            {isHttp && (
                <Section id="sec-mirrors" icon={FiCopy} title="Mirroring" badge={mirrorList(draft.mirrors).length ? <Tag>{mirrorList(draft.mirrors).length}</Tag> : undefined}
                    description={<>Send a copy of each request to other systems to keep them in sync. Clients only get this target's answer. Watch delivery on the <RouterLink to="/mirrors" className="font-semibold text-teal-600 hover:underline dark:text-teal-300">Mirroring</RouterLink> page.</>}>
                    <div className="sm:col-span-2">
                        <MirrorsEditor key={`mir-${formVersion}`} id="f-mir" value={draft.mirrors} onChange={v => set("mirrors", v)} showErrors={showErrors} targets={targets} hostGroups={hostGroups} selfId={id} />
                        {showErrors && errors.mirrors && <p className="mt-2 text-xs text-rose-500">{errors.mirrors}</p>}
                    </div>
                </Section>
            )}
        </>
    );

    const lf = Math.max(0, Math.min(1, parseFloat(asText(draft.loadFactor)) || 0));
    const hostGroupSections = (
        <>
            <Section id="sec-identity" icon={FiServer} title="Server" description="The upstream server and how ScaleGuard checks its health.">
                <Field label="Protocol" required htmlFor="f-scheme" span={2}>
                    <Segmented id="f-scheme" value={scheme} onChange={setScheme} options={[
                        { value: "https", label: "HTTPS" }, { value: "http", label: "HTTP" }, { value: "tcp", label: "TCP" },
                    ]} />
                </Field>
                <Field label="Host" required htmlFor="f-host" error={err("host")} hint="Hostname or IP address.">
                    <TextInput id="f-host" value={draft.host} onChange={v => set("host", v)} placeholder="10.0.1.12" mono error={!!err("host")} />
                </Field>
                <Field label="Port" required htmlFor="f-port" error={err("port")}>
                    <TextInput id="f-port" value={draft.port} onChange={v => set("port", v.replace(/[^\d]/g, ""))} placeholder="8080" inputMode="numeric" mono error={!!err("port")} />
                </Field>
                <Field label="Health check path" htmlFor="f-health" hint="ScaleGuard calls this path on the server (or a full URL) to decide whether it can take traffic; any 2xx is healthy. Leave empty to skip checks.">
                    <TextInput id="f-health" value={draft.health} onChange={v => set("health", v)} placeholder="/healthz" mono />
                </Field>
                <Field label="Check every" htmlFor="f-healthint" error={err("healthIntervalSeconds")} hint={asText(draft.health).trim() ? "How often the path is called, 1 to 3600 seconds. Blank = every 10 seconds." : "Set a health check path to use this."}>
                    <OptionalNumber id="f-healthint" value={draft.healthIntervalSeconds} onChange={v => set("healthIntervalSeconds", v)} placeholder="10" unit="seconds" />
                </Field>
                {(asText(draft.scheme) || "https").toLowerCase() !== "tcp" && (
                    <Field label="Healthy status codes" htmlFor="f-healthcodes" span={2} error={err("healthStatuses")}
                        hint={asText(draft.health).trim() ? "Responses that count as healthy: codes or ranges, like 200, 204 or 200-399. Blank = any 2xx." : "Set a health check path to use this."}>
                        <TextInput id="f-healthcodes" value={draft.healthStatuses} onChange={v => set("healthStatuses", v)} placeholder="200-299" mono error={!!err("healthStatuses")} />
                    </Field>
                )}
            </Section>

            <Section id="sec-group" icon={FiGitBranch} title="Group & role" description="Which group this server joins and whether it takes traffic now.">
                <div className="sm:col-span-2">
                    <p className="mb-2 text-sm font-medium text-slate-700 dark:text-slate-200">Host group <span className="text-rose-500">*</span> <span className="font-normal text-slate-500">· servers in the same group are balanced together</span></p>
                    <HostGroupPicker id="f-group" value={asText(draft.groupId)} onChange={v => set("groupId", v)} hostGroups={hostGroups}
                        error={err("groupId")} onReload={reloadHostGroups} newGroup="Start a new group" placeholder="h-orders" newServer={false} />
                </div>
                <Field label="Role" required htmlFor="f-type" span={2}>
                    <Segmented id="f-type" value={(asText(draft.type) || "active").toLowerCase()} onChange={v => set("type", v)} options={[
                        { value: "active", label: "Active", sub: "Takes traffic" }, { value: "standby", label: "Backup", sub: "Only when actives can't" },
                    ]} />
                </Field>
                <Toggle id="f-active" label="Enabled" badge={draft.active === false || draft.active === "false" ? <Tag>disabled</Tag> : undefined}
                    description="Turn off to drain this server without deleting it. Backup servers take traffic only when no active server can."
                    checked={draft.active !== false && draft.active !== "false"} onChange={v => set("active", v)} />
            </Section>

            {scheme !== "tcp" && (
                <Section id="sec-limits" icon={FiShield} title="Limits & failure handling" description="Protect this server from overload and decide when it's taken out of rotation.">
                    <Field label="Max connections" htmlFor="f-maxconns" hint={<>Open connections from ScaleGuard to this server. When reached, requests go to other servers. Blank = unlimited.</>}>
                        <OptionalNumber id="f-maxconns" value={draft.maxConns} onChange={v => set("maxConns", v)} placeholder="unlimited" />
                    </Field>
                    <Field label="Failures before ejecting" htmlFor="f-maxfails" hint={<>Failed requests in a row (errors, 502/503/504, timeouts). Blank = the Backend health setting.</>}>
                        <OptionalNumber id="f-maxfails" value={draft.maxFails} onChange={v => set("maxFails", v)} placeholder="5 (default)" />
                    </Field>
                    <Field label="Ejection time" htmlFor="f-failtimeout" span={2} hint={<>How long the server stays out after being ejected; doubles if it fails again right away. Blank = the Backend health setting.</>}>
                        <OptionalNumber id="f-failtimeout" value={draft.failTimeoutSeconds} onChange={v => set("failTimeoutSeconds", v)} placeholder="10 (default)" unit="seconds" />
                    </Field>
                </Section>
            )}

            <Section id="sec-balance" icon={FiZap} title="Load balancing" description="How much traffic this server gets compared with the rest of its group.">
                <Field label="Load factor" htmlFor="f-lf" error={err("loadFactor")} span={2} hint="Share of the group's traffic, from 0 to 1.">
                    <div className="flex items-center gap-4">
                        <input id="f-lf" type="range" min={0} max={1} step={0.05} value={lf} onChange={e => set("loadFactor", e.target.value)}
                            className="h-2 min-w-0 flex-1 cursor-pointer appearance-none rounded-full bg-slate-200 accent-teal-500 dark:bg-white/10" />
                        <span className="w-16 rounded-lg border border-slate-200 py-2 text-center font-mono text-sm tabular-nums text-slate-800 dark:border-white/10 dark:text-slate-100">{lf.toFixed(2)}</span>
                    </div>
                </Field>
                <Field label="Priority" htmlFor="f-prio" error={err("priority")} hint="Lower numbers are tried first within a role (active/standby strategy).">
                    <TextInput id="f-prio" value={draft.priority} onChange={v => set("priority", v.replace(/[^\d-]/g, ""))} placeholder="0" inputMode="numeric" mono error={!!err("priority")} />
                </Field>
            </Section>
        </>
    );

    // ---------- summary rail ----------
    const listenUrl = type === "sourcesystems"
        ? (scheme === "tcp" ? `tcp://*:${asText(draft.port) || "?"}` : `${scheme}://${asText(draft.host) || "host"}${draft.port && draft.port !== defaultPort(scheme) ? ":" + draft.port : ""}${scheme === "kafka" ? "  ·  " + (asText(draft.basePath) || "topics") : asText(draft.basePath) || "/"}`)
        : type === "hostgroups"
            ? `${scheme}://${asText(draft.host) || "host"}:${asText(draft.port) || "?"}${asText(draft.health)}`
            : `${scheme}://<${asText(draft.hostGroupId) || "host group"}>${isHttp ? asText(draft.basePath) || "/" : ""}`;

    const flow = type === "sourcesystems"
        ? [{ k: "Clients", v: isHttp ? `${listenUrl}  ·  ${protocolChips.filter(c => c.on).map(c => c.label).join(", ")}` : listenUrl }, { k: "ScaleGuard", v: isTrue(draft.async) ? `queued via ${asText(draft.asyncEngine) || "engine"}` : "route & balance" }, { k: "Target", v: (() => { const t = targets.find((x: any) => (x.groupId || x.id) === asText(draft.target)); return !asText(draft.target) ? "not set" : t ? `${t.name || t.groupId}${asText(t.scheme) === "function" ? "" : ` (${t.groupId || t.id})`}` : asText(draft.target); })() }]
        : type === "targetsystems"
            ? [{ k: "Sources", v: asText(draft.groupId) ? `route to ${draft.groupId}` : "group ID not set" }, { k: "ScaleGuard", v: isTrue(draft.enableCache) ? "cache + balance" : "balance" }, { k: "Host group", v: `${asText(draft.hostGroupId) || "not set"}${isHttp ? `  ·  HTTP/1.1, gRPC over ${scheme === "https" ? "h2" : "h2c"}${isTrue(draft.tlsVerify) && scheme === "https" ? ", TLS verified" : ""}` : ""}` }]
            : [{ k: "Host group", v: asText(draft.groupId) || "not set" }, { k: "This server", v: listenUrl }, { k: "Role", v: `${(asText(draft.type) || "active").toLowerCase() === "standby" ? "backup" : "active"}${draft.active === false ? " · down" : ""}${Number(draft.maxConns) > 0 ? ` · max ${draft.maxConns} conns` : ""}` }];

    return (
        <div className="pb-14">
            {/* Header */}
            <div className="mb-4 flex flex-col gap-2 sm:flex-row sm:items-end sm:justify-between">
                <div className="min-w-0">
                    <RouterLink to="/home" className="mb-2 inline-flex items-center gap-2 text-xs font-medium text-slate-500 hover:text-slate-900 dark:text-slate-400 dark:hover:text-white">
                        <FiArrowLeft /> Overview
                    </RouterLink>
                    <div className="flex items-center gap-4">
                        <span className={`flex h-8 w-8 shrink-0 items-center justify-center rounded-xl bg-gradient-to-br ${meta.tint} text-slate-950 shadow-glow`}><Icon className="text-base" /></span>
                        <div className="min-w-0">
                            <p className="sg-eyebrow">{isNew ? `New ${meta.noun.toLowerCase()}` : meta.noun}</p>
                            <h1 className="truncate text-lg font-bold tracking-tight text-slate-900 dark:text-white">{title}</h1>
                        </div>
                    </div>
                    <p className="mt-1 text-xs text-slate-500 dark:text-slate-400">{meta.blurb}</p>
                </div>
                {!isNew && <span className="max-w-full self-start truncate rounded-lg sm:self-auto border border-slate-200 px-3 py-1 font-mono text-2xs text-slate-500 dark:border-white/10 dark:text-slate-400" title={id}>ID {id}</span>}
            </div>

            <div className="grid items-start gap-4 lg:grid-cols-[minmax(0,1fr)_320px]">
                <form key={formVersion} className="min-w-0 space-y-4" onSubmit={e => { e.preventDefault(); save(); }} noValidate>
                    {type === "sourcesystems" ? sourceSections : type === "targetsystems" ? targetSections : hostGroupSections}
                    <button type="submit" hidden />
                </form>

                {/* Summary rail */}
                <aside className="space-y-4 lg:sticky lg:top-16">
                    <div className="sg-card sg-ring-gradient overflow-hidden p-5">
                        <p className="sg-eyebrow">Live preview</p>
                        <ol className="relative mt-4 space-y-4">
                            <span className="absolute bottom-3 left-[9px] top-3 w-px bg-gradient-to-b from-teal-400 via-cyan-400 to-violet-400 opacity-60" />
                            {flow.map((s, i) => (
                                <li key={i} className="relative flex gap-4">
                                    <span className={`relative z-10 mt-0.5 h-[19px] w-[19px] shrink-0 rounded-full border-2 ${i === 1 ? "border-teal-400 bg-teal-400/20" : "border-slate-300 bg-white dark:border-white/20 dark:bg-slate-900"}`} />
                                    <div className="min-w-0">
                                        <p className="text-2xs font-semibold uppercase tracking-[0.12em] text-slate-400">{s.k}</p>
                                        <p className="break-all font-mono text-xs text-slate-800 dark:text-slate-100">{s.v}</p>
                                    </div>
                                </li>
                            ))}
                        </ol>
                    </div>

                    <div className="sg-card p-5">
                        <p className="sg-eyebrow">Ready to save</p>
                        {errorCount === 0 ? (
                            <p className="mt-4 flex items-center gap-2 text-sm font-medium text-emerald-600 dark:text-emerald-300"><FiCheck /> All required fields are filled.</p>
                        ) : (
                            <ul className="mt-4 space-y-2">
                                {Object.entries(errors).map(([k, m]) => (
                                    <li key={k}>
                                        <button type="button" onClick={() => { setShowErrors(true); document.getElementById(`f-${k === "basePath" ? "base" : k === "hostGroupId" ? "hg" : k === "groupId" ? "group" : k === "asyncEngine" ? "engine" : k === "loadFactor" ? "lf" : k === "priority" ? "prio" : k}`)?.focus(); }}
                                            className="flex w-full items-start gap-2 rounded-lg text-left text-xs text-amber-700 hover:underline dark:text-amber-300">
                                            <FiAlertCircle className="mt-0.5 shrink-0" /> {m}
                                        </button>
                                    </li>
                                ))}
                            </ul>
                        )}
                        <p className="mt-4 border-t border-slate-200 pt-3 text-xs text-slate-500 dark:border-white/[0.06] dark:text-slate-400">
                            Press <span className="sg-kbd">⌘</span> <span className="sg-kbd">S</span> to save from anywhere on the page.
                        </p>
                    </div>
                </aside>
            </div>

            {/* Sticky action bar */}
            <div className="fixed inset-x-0 bottom-0 z-30 border-t border-slate-200/80 bg-white/80 backdrop-blur-xl dark:border-white/[0.06] dark:bg-slate-950/70 md:left-[var(--sg-sidebar,0px)]"
                style={{ paddingBottom: "env(safe-area-inset-bottom, 0px)" }}>
                <div className="mx-auto flex h-12 max-w-[1920px] items-center gap-4 px-4 sm:px-5">
                    <AnimatePresence mode="wait" initial={false}>
                        {dirty ? (
                            <motion.span key="dirty" initial={{ opacity: 0, y: 4 }} animate={{ opacity: 1, y: 0 }} exit={{ opacity: 0, y: -4 }}
                                className="flex items-center gap-2 text-sm font-medium text-amber-600 dark:text-amber-300">
                                <span className="h-2 w-2 rounded-full bg-amber-400" /> Unsaved changes
                            </motion.span>
                        ) : (
                            <motion.span key="clean" initial={{ opacity: 0, y: 4 }} animate={{ opacity: 1, y: 0 }} exit={{ opacity: 0, y: -4 }}
                                className="text-sm text-slate-500 dark:text-slate-400">
                                {isNew ? "Fill in the required fields to create it." : "No changes yet."}
                            </motion.span>
                        )}
                    </AnimatePresence>
                    <div className="ml-auto flex items-center gap-2">
                        {dirty && !isNew && (
                            <button type="button" onClick={discard} className="inline-flex h-10 items-center gap-2 rounded-xl px-4 text-sm font-semibold text-slate-600 hover:bg-slate-100 dark:text-slate-300 dark:hover:bg-white/5">
                                <FiRotateCcw /> Discard
                            </button>
                        )}
                        <RouterLink to="/home" className="hidden h-10 items-center rounded-xl px-4 text-sm font-semibold text-slate-600 hover:bg-slate-100 dark:text-slate-300 dark:hover:bg-white/5 sm:inline-flex">Cancel</RouterLink>
                        <button type="button" onClick={save} disabled={saving || (!dirty && !isNew)}
                            className="inline-flex h-10 items-center gap-2 rounded-xl bg-gradient-to-r from-teal-400 to-cyan-400 px-4 text-sm font-semibold text-slate-950 shadow-glow transition hover:brightness-110 disabled:cursor-not-allowed disabled:opacity-40 disabled:shadow-none">
                            {saving ? <span className="h-4 w-4 animate-spin rounded-full border-2 border-slate-950/30 border-t-slate-950" /> : <FiCheck />}
                            {isNew ? `Create ${meta.noun.toLowerCase()}` : "Save changes"}
                        </button>
                    </div>
                </div>
            </div>
        </div>
    );
}
