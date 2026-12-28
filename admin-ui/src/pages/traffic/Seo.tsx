import { useCallback, useEffect, useMemo, useState } from "react";
import axios from "axios";
import { FiAlertTriangle, FiArrowLeft, FiCheckCircle, FiCompass, FiCpu, FiFileText, FiFolder, FiGlobe, FiLayers, FiLink, FiMap, FiRefreshCw, FiTarget, FiTrendingUp, FiUserCheck, FiUsers } from "react-icons/fi";
import { Link } from "react-router-dom";
import { useAuth } from "../../contexts/AuthContext";
import { Card, PageHeader, Pill, Segmented, ago, fmt, inputCls } from "../../components/ui/controls";
import { Button, Switch } from "../../components/ui/kit";
import { updateSource } from "../../components/sourceupdate";
import { Bucket, SeriesDef, StackedBars, fillBuckets } from "../../components/charts/TimeCharts";
import { Breakdown, ErrorCard, Kpi, Skeleton, TopTable, humanBucket, ms, pct, statusTone } from "./Analytics";

type Range = "1h" | "6h" | "24h" | "7d" | "30d";
const RANGES: { value: Range; label: string }[] = ["1h", "6h", "24h", "7d", "30d"].map(r => ({ value: r as Range, label: r }));

const CATEGORY: Record<string, { label: string; tone: "info" | "good" | "warn" | "muted" | "bad"; hint: string }> = {
    search: { label: "Search", tone: "info", hint: "Search-engine crawler: indexes pages for search results (SEO)" },
    ai_search: { label: "AI search", tone: "good", hint: "Indexes pages so an AI assistant can cite them in answers (AEO)" },
    ai_user: { label: "AI live fetch", tone: "good", hint: "Fetched right now because someone asked an AI assistant about it (AEO)" },
    ai_training: { label: "AI training", tone: "warn", hint: "Collects pages to train AI models; doesn't send visitors" },
    seo_tool: { label: "SEO tool", tone: "muted", hint: "Third-party SEO crawler (backlink and ranking tools)" },
    social: { label: "Link preview", tone: "muted", hint: "Fetches a page to show a preview when a link is shared" },
};

const CRAWL_SERIES: SeriesDef[] = [
    { key: "search", label: "Search", color: "#2a78d6" },
    { key: "aiSearch", label: "AI search", color: "#7c5cd6" },
    { key: "aiUser", label: "AI live fetch", color: "#0ca30c" },
    { key: "aiTraining", label: "AI training", color: "#e3a008" },
];
const VISIT_SERIES: SeriesDef[] = [
    { key: "searchVisits", label: "From search engines", color: "#2a78d6" },
    { key: "aiVisits", label: "From AI assistants", color: "#7c5cd6" },
];

export default function Seo() {
    const { auth } = useAuth() as any;
    const headers = useMemo(() => ({ Authorization: auth.data.token }), [auth]);
    const host = auth.data.host;
    const [range, setRange] = useState<Range>("24h");
    const [route, setRoute] = useState("");
    const [routes, setRoutes] = useState<{ id: string; name: string; host: string }[]>([]);
    const [platform, setPlatform] = useState("");
    const [platforms, setPlatforms] = useState<string[]>([]);
    const [goals, setGoalsState] = useState(() => localStorage.getItem("sg.seo.goals") || "");
    const setGoals = (g: string) => { localStorage.setItem("sg.seo.goals", g); setGoalsState(g); };
    const [data, setData] = useState<any>(null);
    const [error, setError] = useState<string | null>(null);
    const [loading, setLoading] = useState(false);

    const load = useCallback(async () => {
        setLoading(true);
        try {
            const r = await axios.get(`${host}/analytics/seo?scaleguard=true&range=${range}${route ? `&route=${encodeURIComponent(route)}` : ""}${platform ? `&platform=${encodeURIComponent(platform)}` : ""}${goals ? `&goals=${encodeURIComponent(goals)}` : ""}`, { headers });
            setData(r.data);
            setRoutes(r.data?.seoRoutes || []);
            if (!platform) setPlatforms((r.data?.platforms || []).map((x: any) => x.platform));
            setError(null);
        } catch (e: any) {
            setError(e?.response?.status === 404 ? "This ScaleGuard server doesn't have SEO & AEO analytics yet. Update the server to the latest build."
                : e?.response?.data?.message || "Couldn't load the SEO & AEO report.");
        } finally { setLoading(false); }
    }, [host, headers, range, route, platform, goals]);

    useEffect(() => { load(); }, [load]);

    return (
        <div className="pb-14">
            <PageHeader icon={FiTrendingUp} eyebrow="Traffic" title="SEO & AEO"
                description="How search engines and AI assistants see your sites: which crawlers fetch them, what they get back, whether they read robots.txt, sitemaps and llms.txt, and how many people they send you. Built from the access log; nothing extra runs per request." />

            <div className="mb-4 flex flex-wrap items-center justify-end gap-2">
                <div className="w-44">
                    <select aria-label="Platform" value={platform} onChange={e => setPlatform(e.target.value)} className={`${inputCls} h-10`}>
                        <option value="">All platforms</option>
                        {(platform && !platforms.includes(platform) ? [...platforms, platform] : platforms).map(p => <option key={p} value={p}>{p}</option>)}
                    </select>
                </div>
                <div className="w-48">
                    <select aria-label="Route" value={route} onChange={e => setRoute(e.target.value)} className={`${inputCls} h-10`}>
                        <option value="">All SEO routes</option>
                        {routes.map(r => <option key={r.id} value={r.id}>{r.name}</option>)}
                    </select>
                </div>
                <Segmented id="seo-range" size="sm" value={range} onChange={setRange} options={RANGES} />
                <button aria-label="Refresh" onClick={load} className="rounded-lg p-2 text-slate-500 hover:bg-slate-100 dark:hover:bg-white/5">
                    <FiRefreshCw className={loading ? "animate-spin" : ""} />
                </button>
            </div>

            <RoutePicker auth={auth} onChange={load} />

            {platform && (
                <div className="mb-4 flex items-center gap-4 rounded-xl border border-violet-500/20 bg-violet-500/[0.06] px-4 py-2 text-sm text-slate-700 dark:text-slate-200">
                    <button onClick={() => setPlatform("")} className="flex items-center gap-1 font-medium text-violet-700 hover:underline dark:text-violet-300"><FiArrowLeft /> All platforms</button>
                    <span>Showing only <b>{platform}</b>: its crawlers and the visitors its search engine or assistant sends you.</span>
                </div>
            )}
            {error ? <ErrorCard message={error} /> : !data ? <Skeleton /> : !(data.seoRoutes || []).length ? <Off /> : <Report d={data} range={range} routeHosts={routes.filter(r => !route || r.id === route).map(r => r.host).filter(h => h && h !== "*")} onPlatform={setPlatform} goals={goals} onGoals={setGoals}
                audit={(site: string) => axios.get(`${host}/analytics/seoaudit?scaleguard=true&range=30d&host=${encodeURIComponent(site)}${route ? `&route=${encodeURIComponent(route)}` : ""}`, { headers }).then(r => r.data)} />}
        </div>
    );
}

interface Source { id: string; name?: string; host?: string; basePath?: string; scheme?: string; seo?: boolean | string }

/** Every web route with its SEO & AEO switch, so routes can be chosen here instead of one by one in their settings. Open while none is on. */
function RoutePicker({ auth, onChange }: { auth: any; onChange: () => void }) {
    const [all, setAll] = useState<Source[] | null>(null);
    const [open, setOpen] = useState<boolean | null>(null);      // decided when the routes arrive, then only by the button
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState("");
    const { host, token } = auth.data;
    const read = useCallback(() => axios.get(`${host}/config/sourcesystems?scaleguard=true`, { headers: { Authorization: token } })
        .then(r => {
            const list: Source[] = (r.data?.sourcesystems || []).filter((s: Source) => s.scheme === "http" || s.scheme === "https");
            setAll(list);
            setOpen(o => o ?? !list.some(s => s.seo === true || s.seo === "true"));
        })
        .catch(e => setError(e?.response?.data?.message || "Couldn't load the routes.")), [host, token]);
    useEffect(() => { read(); }, [read]);
    const isOn = (s: Source) => s.seo === true || s.seo === "true";
    const change = async (list: Source[], on: boolean) => {
        setBusy(true);
        setError("");
        try {
            for (const s of list) await updateSource({ ...s, seo: on }, "sourcesystems", auth);
        } catch (e: any) {
            setError(e?.response?.data?.message || "Couldn't save the route.");
        } finally {
            await read();
            setBusy(false);
            onChange();
        }
    };
    if (!all) return error ? <p role="alert" className="mb-4 text-sm text-rose-600 dark:text-rose-300">{error}</p> : null;
    const on = all.filter(isOn), off = all.filter(s => !isOn(s));
    const shown = !!open;
    return (
        <Card className="mb-4" title="Routes analysed" icon={FiLayers}
            description={all.length ? `${on.length} of ${all.length} web routes. Search and AI visibility in one switch per route; it reads the access log already collected.` : undefined}
            right={all.length ? <Button size="sm" variant="outline" aria-expanded={shown} onClick={() => setOpen(!shown)}>{shown ? "Hide" : "Choose routes"}</Button> : undefined}>
            {error && <p role="alert" className="mb-3 text-sm text-rose-600 dark:text-rose-300">{error}</p>}
            {!all.length ? <p className="text-sm text-slate-600 dark:text-slate-300">There are no web routes yet. <Link className="underline" to="/managehost/sourcesystems/new">Add one</Link>, then switch it on here.</p> : shown && <>
                <ul className="max-h-80 divide-y divide-slate-200 overflow-y-auto dark:divide-white/[0.06]">{all.map(s => (
                    <li key={s.id} className="flex items-center justify-between gap-4 py-2">
                        <label htmlFor={`seo-${s.id}`} className="min-w-0 cursor-pointer">
                            <span className="block break-words text-sm font-medium text-slate-800 dark:text-slate-100">{s.name || s.host}</span>
                            <span className="block break-all font-mono text-xs text-slate-500 dark:text-slate-400">{s.scheme}://{s.host}{s.basePath && s.basePath !== "/" ? s.basePath : ""}</span>
                        </label>
                        <Switch id={`seo-${s.id}`} aria-label={`Analyse SEO & AEO for ${s.name || s.host}`} checked={isOn(s)} disabled={busy} onChange={e => change([s], e.target.checked)} />
                    </li>))}</ul>
                {all.length > 1 && <div className="mt-3 flex flex-wrap gap-2">
                    {off.length > 0 && <Button size="sm" tone="teal" isDisabled={busy} isLoading={busy} onClick={() => change(off, true)}>Turn on for all {all.length}</Button>}
                    {on.length > 0 && <Button size="sm" variant="outline" isDisabled={busy} onClick={() => change(on, false)}>Turn off for all</Button>}
                </div>}
            </>}
        </Card>
    );
}

/** No source has SEO & AEO switched on: nothing is analysed until one is. */
function Off() {
    return (
        <Card className="p-5 text-center">
            <FiTrendingUp className="mx-auto text-xl text-slate-400" />
            <h3 className="mt-4 text-base font-semibold text-slate-800 dark:text-slate-100">SEO &amp; AEO is off for every source</h3>
            <p className="mx-auto mt-1 max-w-lg text-sm text-slate-500">
                It only runs for the routes you switch on. Switch one on above, and its crawlers, AI assistants and search visits show up here.
            </p>
        </Card>
    );
}

function Report({ d, range, routeHosts, onPlatform, goals, onGoals, audit }: {
    d: any; range: Range; routeHosts: string[]; onPlatform: (p: string) => void; goals: string; onGoals: (g: string) => void; audit: (site: string) => Promise<any>;
}) {
    const t = d.totals || {};
    const pv = d.previous || {};
    const ai = (t.aiSearch || 0) + (t.aiUser || 0) + (t.aiTraining || 0);
    const referred = (t.searchVisits || 0) + (t.aiVisits || 0);
    const buckets: Bucket[] = useMemo(() => fillBuckets(d.series || [], d.from, d.to, d.bucketMs,
        ["search", "aiSearch", "aiUser", "aiTraining", "searchVisits", "aiVisits"]), [d]);

    if (d.status && !d.status.available) {
        return <ErrorCard message={`Request analytics is off or unavailable (${d.status.reason || "disabled"}). SEO & AEO reports are built from it: turn it on under Analytics → Settings.`} />;
    }
    // every routed site can be audited, with or without traffic
    const sites = Array.from(new Set<string>([...(d.content || []).map((r: any) => r.host), ...routeHosts].filter(Boolean)));
    if (!t.requests) {
        return (
            <div className="space-y-4">
            <div className="sg-card p-10 text-center">
                <FiCompass className="mx-auto mb-4 text-xl text-slate-400" />
                <p className="text-base font-semibold text-slate-800 dark:text-slate-100">No requests in this time range</p>
                <p className="mt-1 text-sm text-slate-500">Crawlers and visitors show up here once traffic reaches your routes. You can still audit a site below.</p>
            </div>
            <SiteAudit sites={sites} audit={audit} />
            </div>
        );
    }
    const sources = (d.sources || []).map((s: any) => ({ ...s, requests: s.visits }));
    const crawlErrorPct = t.crawls ? t.crawlErrors / t.crawls : 0;

    return (
        <div className="space-y-4">
            <div className="grid grid-cols-2 gap-4 md:grid-cols-3 xl:grid-cols-6">
                <Kpi label="Search crawls" value={fmt(t.search)} sub={`${fmt(t.seoTools)} by SEO tools`} />
                <Kpi label="AI crawls" value={fmt(ai)} sub={`${fmt(t.aiSearch)} search · ${fmt(t.aiUser)} live · ${fmt(t.aiTraining)} training`} />
                <Kpi label="Crawl errors" value={pct(t.crawlErrors, t.crawls)} sub={`${fmt(t.crawlErrors)} × 4xx/5xx to crawlers`} tone={crawlErrorPct > 0.05 ? "bad" : crawlErrorPct > 0.01 ? "warn" : undefined} />
                <Kpi label="Visits from search" value={fmt(t.searchVisits)} sub={`${trendText(t.searchVisits, pv.searchVisits)} vs previous ${range}`} />
                <Kpi label="Visits from AI" value={fmt(t.aiVisits)} sub={`${trendText(t.aiVisits, pv.aiVisits)} vs previous ${range}`} />
                <Kpi label="AI share of referrals" value={pct(t.aiVisits, referred)} sub="of search + AI visits" />
            </div>

            <div className="grid grid-cols-1 gap-4 xl:grid-cols-2">
                <Card icon={FiCpu} title="Crawler activity" description={`Search and AI crawler requests per ${humanBucket(d.bucketMs)}`}>
                    <StackedBars buckets={buckets} series={CRAWL_SERIES} bucketMs={d.bucketMs} />
                </Card>
                <Card icon={FiUsers} title="Visitors sent to you" description={`People arriving from search engines and AI assistants per ${humanBucket(d.bucketMs)}`}>
                    <StackedBars buckets={buckets} series={VISIT_SERIES} bucketMs={d.bucketMs} unit="visits" />
                </Card>
            </div>

            <Focus rows={d.content || []} range={range} />

            <Leads l={d.leads} goals={goals} onGoals={onGoals} range={range} />

            <SiteAudit sites={sites} audit={audit} />

            {!d.platform && <Platforms rows={d.platforms || []} range={range} onPick={onPlatform} />}

            {!d.platform && <Backlinks rows={d.backlinks || []} range={range} />}

            <ContentTable rows={d.content || []} sections={d.sections || []} range={range} />

            <Card title="Crawlers" description="Who fetched your pages. Many IPs for one crawler is normal for Google and Bing; a big name on one odd IP may be an impostor using its user agent.">
                {!d.bots?.length ? <p className="text-sm text-slate-500">No crawlers in this time range.</p> : (
                    <div className="overflow-x-auto">
                        <table className="w-full text-sm">
                            <thead>
                                <tr className="text-left text-xs text-slate-500 dark:text-slate-400">
                                    <th className="pb-2 font-medium">Crawler</th>
                                    <th className="pb-2 font-medium">Kind</th>
                                    {["Requests", "IPs", "Pages", "Redirects", "Not found", "5xx", "p95", "Last seen"].map(h => <th key={h} className="pb-2 text-right font-medium">{h}</th>)}
                                </tr>
                            </thead>
                            <tbody>
                                {d.bots.map((b: any) => {
                                    const c = CATEGORY[b.category] || { label: b.category, tone: "muted" as const, hint: "" };
                                    return (
                                        <tr key={b.bot} className="border-t border-slate-100 dark:border-white/[0.05]">
                                            <td className="py-2 pr-3"><span className="font-medium text-slate-800 dark:text-slate-100">{b.bot}</span>{" "}
                                                {d.platform ? <span className="text-xs text-slate-500">{b.owner}</span>
                                                    : <button onClick={() => onPlatform(b.owner)} title={`Show only ${b.owner}`} className="text-xs text-slate-500 hover:text-violet-600 hover:underline">{b.owner}</button>}</td>
                                            <td className="py-2 pr-3"><span title={c.hint}><Pill tone={c.tone}>{c.label}</Pill></span></td>
                                            <Num>{fmt(b.requests)}</Num>
                                            <Num>{fmt(b.ips)}</Num>
                                            <Num>{fmt(b.pages)}</Num>
                                            <Num>{fmt(b.redirects)}</Num>
                                            <Num warn={b.notFound > 0}>{fmt(b.notFound)}</Num>
                                            <Num bad={b.errors > 0}>{fmt(b.errors)}</Num>
                                            <Num>{ms(b.p95)}</Num>
                                            <Num>{ago(b.lastSeen)}</Num>
                                        </tr>
                                    );
                                })}
                            </tbody>
                        </table>
                    </div>
                )}
            </Card>

            <div className="grid gap-4 lg:grid-cols-2">
                <Card icon={FiAlertTriangle} title="Crawl errors" description="Pages that answered search or AI crawlers with an error. Fix or redirect these: they drop out of search results and AI answers.">
                    {!d.crawlErrors?.length ? <p className="text-sm text-slate-500">None. Every crawled page answered without an error.</p> : (
                        <ul className="divide-y divide-slate-100 dark:divide-white/[0.05]">
                            {d.crawlErrors.map((e: any, i: number) => (
                                <li key={i} className="flex items-center justify-between gap-4 py-2 text-sm">
                                    <span className="min-w-0">
                                        <PagePath host={e.host} path={e.path} />
                                        <span className="block text-xs text-slate-500">{e.bots}</span>
                                    </span>
                                    <span className="flex shrink-0 items-center gap-2"><Pill tone={statusTone(e.status)}>{e.status}</Pill><span className="font-mono text-xs tabular-nums">{fmt(e.requests)}</span></span>
                                </li>
                            ))}
                        </ul>
                    )}
                </Card>
                <Card icon={FiFileText} title="robots.txt, sitemaps and llms.txt" description="Which crawlers read your discovery files, and what they got the last time.">
                    {!d.discovery?.length ? <p className="text-sm text-slate-500">No crawler fetched robots.txt, a sitemap or llms.txt in this time range.</p> : (
                        <ul className="divide-y divide-slate-100 dark:divide-white/[0.05]">
                            {d.discovery.map((x: any, i: number) => (
                                <li key={i} className="flex items-center justify-between gap-4 py-2 text-sm">
                                    <span className="min-w-0"><PagePath host={x.host} path={x.path} /><span className="block text-xs text-slate-500">{x.bot}</span></span>
                                    <span className="flex shrink-0 items-center gap-2 text-xs text-slate-500"><Pill tone={statusTone(x.lastStatus)}>{x.lastStatus}</Pill>{fmt(x.requests)} × · {ago(x.lastSeen)}</span>
                                </li>
                            ))}
                        </ul>
                    )}
                </Card>
            </div>

            <div className="grid gap-4 md:grid-cols-2">
                <Breakdown title="AI assistants sending visitors" rows={sources.filter((s: any) => s.kind === "ai")} label={(r: any) => r.source}
                    empty="No visits from AI assistants yet. Visits are counted from the referrer (and ChatGPT's utm_source)." />
                <Breakdown title="Search engines sending visitors" rows={sources.filter((s: any) => s.kind === "search")} label={(r: any) => r.source}
                    empty="No visits from search engines in this time range." />
            </div>

            <TopTable title="Most crawled pages" rows={d.pages} empty="No pages crawled yet." cols={[
                    { label: "Page", render: (r: any) => <PagePath host={r.host} path={r.path} note={r.bots && `by ${r.bots}`} /> },
                    { label: "Search", num: true, render: (r: any) => fmt(r.search) },
                    { label: "AI", num: true, render: (r: any) => fmt(r.ai) },
                    { label: "Errors", num: true, render: (r: any) => <span className={r.errors ? "text-rose-600 dark:text-rose-300" : ""}>{fmt(r.errors)}</span> }]} />
            <div className="grid gap-4 lg:grid-cols-2">
                <TopTable title="Landing pages from AI" rows={(d.aiLanding || []).map((r: any) => ({ ...r, requests: r.visits }))} empty="No visits from AI assistants yet." cols={[
                    { label: "Page", render: (r: any) => <PagePath host={r.host} path={r.path} note={`from ${r.sources}`} /> },
                    { label: "Visits", num: true, render: (r: any) => fmt(r.visits) }]} />
                <TopTable title="Landing pages from search" rows={(d.searchLanding || []).map((r: any) => ({ ...r, requests: r.visits }))} empty="No visits from search engines yet." cols={[
                    { label: "Page", render: (r: any) => <PagePath host={r.host} path={r.path} note={`from ${r.sources}`} /> },
                    { label: "Visits", num: true, render: (r: any) => fmt(r.visits) }]} />
            </div>

            <p className="text-xs text-slate-500 dark:text-slate-400">
                Crawlers are recognised by their user agent; visitors by the page that linked to you (the referrer) or ChatGPT's <code>utm_source</code>.
                Clicks from Google's AI Overviews arrive as Google search, and apps that send no referrer count as direct visits.
            </p>
        </div>
    );
}

const bytes = (v: number) => v >= 1e9 ? `${(v / 1e9).toFixed(1)} GB` : v >= 1e6 ? `${(v / 1e6).toFixed(1)} MB` : v >= 1e3 ? `${(v / 1e3).toFixed(1)} kB` : `${v} B`;
function Num({ children, warn, bad }: { children: React.ReactNode; warn?: boolean; bad?: boolean }) {
    const c = bad ? "text-rose-600 dark:text-rose-300" : warn ? "text-amber-600 dark:text-amber-300" : "text-slate-700 dark:text-slate-200";
    return <td className={`py-2 pl-3 text-right font-mono text-xs tabular-nums ${c}`}>{children}</td>;
}

// ------------------------------------------------------------------ content insights

const visits = (r: any) => (r.searchVisits || 0) + (r.aiVisits || 0);
const crawls = (r: any) => (r.searchCrawls || 0) + (r.aiCrawls || 0);

/** "+40%", "−25%", "new", "gone" or "no change" for this period against the previous one. */
function trendText(cur = 0, prev = 0) {
    if (!prev) return cur ? "new" : "no change";
    if (!cur) return "gone";
    const p = Math.round(100 * (cur - prev) / prev);
    return p === 0 ? "no change" : `${p > 0 ? "+" : "−"}${Math.abs(p)}%`;
}

function Trend({ cur, prev }: { cur: number; prev: number }) {
    const txt = trendText(cur, prev);
    const c = !prev && cur ? "text-emerald-600 dark:text-emerald-300" : !cur && prev ? "text-rose-600 dark:text-rose-300"
        : cur > prev * 1.2 ? "text-emerald-600 dark:text-emerald-300" : cur < prev * 0.8 ? "text-rose-600 dark:text-rose-300" : "text-slate-500";
    return <span className={c} title={`${fmt(cur)} now, ${fmt(prev)} in the previous period`}>{!cur && !prev ? "–" : txt}</span>;
}

/** What a page's numbers suggest doing; the same rules drive the Focus card and the page table's filter. */
const SIGNALS: { key: string; label: string; tone: "good" | "bad" | "warn" | "info"; what: string; test: (r: any) => boolean; rank: (r: any) => number; metric: (r: any) => string }[] = [
    { key: "errors", label: "Fix errors", tone: "bad", what: "Crawlers got an error. Fix or redirect these first: an error page drops out of search results and AI answers.",
        test: r => r.crawlErrors > 0, rank: r => r.crawlErrors, metric: r => `${fmt(r.crawlErrors)} errors` },
    { key: "ai", label: "Used by AI", tone: "good", what: "AI assistants fetch these live for people's questions, or send visitors from them. Keep them accurate and current, and write more like them.",
        test: r => r.aiLive > 0 || r.aiVisits > 0, rank: r => 3 * r.aiLive + r.aiVisits, metric: r => `${fmt(r.aiLive)} live · ${fmt(r.aiVisits)} visits` },
    { key: "noclicks", label: "Crawled, no clicks", tone: "warn", what: "Search and AI crawlers read these, but nobody arrives from them. Improve the title and description, and answer the question in the first lines.",
        test: r => crawls(r) >= 3 && !visits(r) && !r.prevVisits && !r.crawlErrors, rank: r => crawls(r), metric: r => `${fmt(crawls(r))} crawls · 0 visits` },
    { key: "stale", label: "Not recrawled", tone: "info", what: "People find these from search or AI, but search crawlers didn't come back this period. Add them to the sitemap and link to them from other pages.",
        test: r => visits(r) > 0 && !r.searchCrawls, rank: r => visits(r), metric: r => `${fmt(visits(r))} visits · 0 search crawls` },
    { key: "losing", label: "Losing visits", tone: "bad", what: "Fewer visitors from search and AI than the previous period. Check whether the content is out of date or a competitor now ranks above it.",
        test: r => r.prevVisits >= 2 && visits(r) <= r.prevVisits / 2, rank: r => r.prevVisits - visits(r), metric: r => `${fmt(visits(r))} now · ${fmt(r.prevVisits)} before` },
    { key: "growing", label: "Growing", tone: "good", what: "More visitors than the previous period. Build on these: related pages, internal links, fresher detail.",
        test: r => r.prevVisits > 0 && visits(r) >= 2 && visits(r) >= 1.5 * r.prevVisits, rank: r => visits(r) - (r.prevVisits || 0), metric: r => `${fmt(visits(r))} now · ${fmt(r.prevVisits)} before` },
];

/** A page as its site and full path; long paths wrap instead of being cut off. */
function PagePath({ host, path, note }: { host?: string; path: string; note?: string }) {
    return (
        <span className="block min-w-0" title={`${host || ""}${path}${note ? `\n${note}` : ""}`}>
            {host && <span className="block text-2xs text-slate-500 [overflow-wrap:anywhere] dark:text-slate-400">{host}</span>}
            <span className="block font-mono text-xs text-slate-800 [overflow-wrap:anywhere] dark:text-slate-100">{path}</span>
            {note && <span className="block text-xs text-slate-500 dark:text-slate-400">{note}</span>}
        </span>
    );
}

function Focus({ rows, range }: { rows: any[]; range: Range }) {
    const groups = SIGNALS.map(s => ({ s, rows: rows.filter(s.test).sort((a, b) => s.rank(b) - s.rank(a)) })).filter(g => g.rows.length);
    return (
        <Card icon={FiTarget} title="What to work on" description={`Pages grouped by what their crawls and visits suggest, compared with the previous ${range}. Each page shows its site above the path.`}>
            {!groups.length ? <p className="text-sm text-slate-500">Nothing stands out yet. Pages show up here once crawlers and visitors reach them.</p> : (
                <div className="grid gap-4 md:grid-cols-2 xl:grid-cols-3">
                    {groups.map(({ s, rows }) => (
                        <div key={s.key} className="rounded-xl border border-slate-200 p-4 dark:border-white/[0.07]">
                            <div className="mb-1 flex items-center justify-between gap-2"><Pill tone={s.tone}>{s.label}</Pill><span className="text-xs text-slate-500">{fmt(rows.length)} {rows.length === 1 ? "page" : "pages"}</span></div>
                            <p className="mb-4 text-xs leading-relaxed text-slate-500 dark:text-slate-400">{s.what}</p>
                            <ul className="space-y-2">
                                {rows.slice(0, 5).map(r => (
                                    <li key={r.host + r.path} className="flex items-start justify-between gap-4 text-xs">
                                        <PagePath host={r.host} path={r.path} />
                                        <span className="shrink-0 font-mono text-xs tabular-nums text-slate-500">{s.metric(r)}</span>
                                    </li>
                                ))}
                            </ul>
                        </div>
                    ))}
                </div>
            )}
        </Card>
    );
}

function Platforms({ rows, range, onPick }: { rows: any[]; range: Range; onPick: (p: string) => void }) {
    return (
        <Card icon={FiGlobe} title="By platform" description={`Each company's crawlers and the visitors its search engine or assistant sends you (Google = Googlebot + Google search + Gemini; OpenAI = GPTBot, OAI-SearchBot, ChatGPT-User + ChatGPT). "Crawls per visit" is what a platform takes for each visitor it sends; block the ones that only take under AI crawlers in a route's settings. Click one for its own report.`}>
            {!rows.length ? <p className="text-sm text-slate-500">No search or AI platform reached your sites in this time range.</p> : (
                <div className="overflow-x-auto">
                    <table className="w-full text-sm">
                        <thead>
                            <tr className="text-left text-xs text-slate-500 dark:text-slate-400">
                                <th className="pb-2 font-medium">Platform</th>
                                {["Search crawls", "AI crawls", "AI live fetches", "Data to crawlers", "Visits", "Crawls per visit", `vs previous ${range}`, "Visitors", "Pages", "Crawl errors"].map(h => <th key={h} className="pb-2 pl-3 text-right font-medium">{h}</th>)}
                            </tr>
                        </thead>
                        <tbody>
                            {rows.map(r => (
                                <tr key={r.platform} onClick={() => onPick(r.platform)} className="cursor-pointer border-t border-slate-100 hover:bg-slate-50 dark:border-white/[0.05] dark:hover:bg-white/[0.03]">
                                    <td className="py-2 pr-3 font-medium text-violet-700 dark:text-violet-300">{r.platform}</td>
                                    <Num>{fmt(r.searchCrawls)}</Num>
                                    <Num>{fmt(r.aiCrawls)}</Num>
                                    <Num>{fmt(r.aiLive)}</Num>
                                    <Num>{bytes(r.crawlBytes || 0)}</Num>
                                    <Num>{fmt(visits(r))}</Num>
                                    <Num warn={!visits(r) && crawls(r) >= 100}>{visits(r) ? fmt(Math.round(crawls(r) / visits(r))) : crawls(r) ? "no visits" : "–"}</Num>
                                    <Num><Trend cur={visits(r)} prev={r.prevVisits} /></Num>
                                    <Num>{fmt(r.visitors)}</Num>
                                    <Num>{fmt(r.pages)}</Num>
                                    <Num bad={r.crawlErrors > 0}>{fmt(r.crawlErrors)}</Num>
                                </tr>
                            ))}
                        </tbody>
                    </table>
                </div>
            )}
        </Card>
    );
}

type View = "pages" | "sections";

/** Websites that link here, known from the visits they send: a link nobody follows can't be seen from the server. */
function Backlinks({ rows, range }: { rows: any[]; range: Range }) {
    const total = rows.reduce((n, r) => n + (r.visits || 0), 0);
    return (
        <Card icon={FiLink} title="Backlinks" description={`Other websites people arrived from in this ${range}, with the page that links to you and where they landed. A link shows up here the first time someone follows it. "Read on" is the share of its visitors who opened a second page: the links worth having. Search engines and AI assistants are in the tables above.`}>
            {!rows.length ? <p className="text-sm text-slate-500">Nobody arrived from another website in this time range.</p> : (<>
                <div className="overflow-x-auto">
                    <table className="w-full text-sm">
                        <thead>
                            <tr className="text-left text-xs text-slate-500 dark:text-slate-400">
                                <th scope="col" className="pb-2 font-medium">Website</th>
                                {["Visits", "Share", `vs previous ${range}`, "Visitors", "Read on"].map(h => <th scope="col" key={h} className="pb-2 pl-3 text-right font-medium">{h}</th>)}
                                <th scope="col" className="pb-2 pl-4 font-medium">Links from</th>
                                <th scope="col" className="pb-2 pl-4 font-medium">Lands on</th>
                                <th scope="col" className="pb-2 pl-3 text-right font-medium">Last visit</th>
                            </tr>
                        </thead>
                        <tbody>
                            {rows.map(r => (
                                <tr key={r.domain} className="border-t border-slate-100 align-top dark:border-white/[0.05]">
                                    <td className="py-2 pr-3 font-medium text-slate-900 dark:text-white"><span className="break-all">{r.domain}</span>{!r.prevVisits && <span className="ml-2"><Pill tone="good">New</Pill></span>}</td>
                                    <Num>{fmt(r.visits)}</Num>
                                    <Num>{pct(r.visits, total)}</Num>
                                    <Num><Trend cur={r.visits} prev={r.prevVisits} /></Num>
                                    <Num>{fmt(r.visitors)}</Num>
                                    <Num warn={r.visitors >= 5 && !r.readOn}>{pct(r.readOn, r.visitors)}</Num>
                                    <td className="max-w-[16rem] py-2 pl-4 text-xs text-slate-600 dark:text-slate-300"><span className="break-all font-mono">{r.topFrom || "not sent"}</span>{r.linkingPages > 1 && <span className="text-slate-500"> +{r.linkingPages - 1} more</span>}</td>
                                    <td className="max-w-[12rem] py-2 pl-4 text-xs text-slate-600 dark:text-slate-300"><span className="break-all font-mono">{r.topPage}</span>{r.pages > 1 && <span className="text-slate-500"> +{r.pages - 1} more</span>}</td>
                                    <td className="whitespace-nowrap py-2 pl-3 text-right text-xs text-slate-500">{ago(r.lastSeen)}</td>
                                </tr>
                            ))}
                        </tbody>
                    </table>
                </div>
                <p className="mt-3 text-xs text-slate-500 dark:text-slate-400">A referrer is whatever the browser sends, so it can be made up: a website with one visit and nobody reading on is often referrer spam. Some sites and apps send none, and their visits can't be counted here.</p>
            </>)}
        </Card>
    );
}

function ContentTable({ rows, sections, range }: { rows: any[]; sections: any[]; range: Range }) {
    const [view, setView] = useState<View>("pages");
    const [filter, setFilter] = useState("all");
    const [q, setQ] = useState("");
    const [all, setAll] = useState(false);
    const base = view === "pages" ? rows : sections;
    const key = view === "pages" ? "path" : "section";
    const sig = SIGNALS.find(s => s.key === filter);
    const shown = base.filter(r => (!sig || sig.test(r)) && (!q || `${r.host || ""}${r[key]}`.toLowerCase().includes(q.toLowerCase())));
    const list = all ? shown : shown.slice(0, 25);
    return (
        <Card icon={view === "pages" ? FiLayers : FiFolder} title="Content performance"
            description={`Every page (or section: the first part of the path) with its crawls and visits, and the change against the previous ${range}. Each row shows the site above the path.`}
            right={<Segmented id="seo-content-view" size="sm" value={view} onChange={v => { setView(v); setAll(false); }} options={[{ value: "pages", label: "Pages" }, { value: "sections", label: "Sections" }]} />}>
            <div className="mb-4 flex flex-wrap items-center gap-2">
                <input aria-label="Filter by site or path" placeholder="Filter by site or path" value={q} onChange={e => setQ(e.target.value)} className={`${inputCls} h-8 w-56`} />
                <div className="flex flex-wrap gap-1">
                    {[{ key: "all", label: "All" }, ...SIGNALS].map(s => (
                        <button key={s.key} onClick={() => setFilter(s.key)} aria-pressed={filter === s.key}
                            className={`rounded-full border px-3 py-0.5 text-xs font-medium ${filter === s.key ? "border-violet-500/40 bg-violet-500/10 text-violet-700 dark:text-violet-300" : "border-slate-200 text-slate-500 hover:bg-slate-50 dark:border-white/10 dark:hover:bg-white/5"}`}>
                            {s.label}
                        </button>
                    ))}
                </div>
            </div>
            {!shown.length ? <p className="text-sm text-slate-500">No {view} match.</p> : (
                <div className="overflow-x-auto">
                    <table className="w-full table-fixed text-sm">
                        <thead>
                            <tr className="text-left text-xs text-slate-500 dark:text-slate-400">
                                <th className="w-[30%] pb-2 font-medium">{view === "pages" ? "Page" : "Section"}</th>
                                {view === "sections" && <th className="pb-2 pl-3 text-right font-medium">Pages</th>}
                                {[["Search crawls", "Googlebot, Bingbot, …"], ["AI crawls", "AI search indexes and training crawlers"], ["AI live", "Fetched by an AI assistant for someone's question right now"],
                                    ["From search", "Visits from search engines"], ["From AI", "Visits from AI assistants"], ["Trend", `Visits against the previous ${range}`],
                                    ["Errors", "Error answers to crawlers"], ["Last crawled", "Last search-engine crawl"]].map(([h, tip]) =>
                                    <th key={h} title={tip} className="pb-2 pl-3 text-right font-medium">{h}</th>)}
                                {view === "pages" && <th className="w-[16%] pb-2 pl-3 font-medium">Signals</th>}
                            </tr>
                        </thead>
                        <tbody>
                            {list.map(r => (
                                <tr key={r.host + r[key]} className="border-t border-slate-100 align-top dark:border-white/[0.05]">
                                    <td className="py-2 pr-3"><PagePath host={r.host} path={r[key]} /></td>
                                    {view === "sections" && <Num>{fmt(r.pages)}</Num>}
                                    <Num>{fmt(r.searchCrawls)}</Num>
                                    <Num>{fmt(r.aiCrawls)}</Num>
                                    <Num>{fmt(r.aiLive)}</Num>
                                    <Num>{fmt(r.searchVisits)}</Num>
                                    <Num>{fmt(r.aiVisits)}</Num>
                                    <Num><Trend cur={visits(r)} prev={r.prevVisits} /></Num>
                                    <Num bad={r.crawlErrors > 0}>{fmt(r.crawlErrors)}</Num>
                                    <Num>{r.lastSearchCrawl ? ago(r.lastSearchCrawl) : "–"}</Num>
                                    {view === "pages" && (
                                        <td className="py-2 pl-3"><div className="flex flex-wrap gap-1">
                                            {SIGNALS.filter(s => s.test(r)).map(s => <span key={s.key} title={s.what}><Pill tone={s.tone}>{s.label}</Pill></span>)}
                                        </div></td>
                                    )}
                                </tr>
                            ))}
                        </tbody>
                    </table>
                </div>
            )}
            {shown.length > 25 && (
                <button onClick={() => setAll(!all)} className="mt-4 text-xs font-medium text-violet-700 hover:underline dark:text-violet-300">
                    {all ? "Show fewer" : `Show all ${fmt(shown.length)}`}
                </button>
            )}
        </Card>
    );
}

/** Leads (goal requests: a form sent, a thank-you page) by where the visitor first came from. */
function Leads({ l, goals, onGoals, range }: { l: any; goals: string; onGoals: (g: string) => void; range: Range }) {
    const [draft, setDraft] = useState(goals);
    useEffect(() => setDraft(goals), [goals]);
    const t = l?.totals || {};
    const rows = (l?.bySource || []) as any[];
    const editor = (
        <form onSubmit={e => { e.preventDefault(); onGoals(draft.trim()); }} className="flex flex-wrap items-center gap-2">
            <input aria-label="Goals" value={draft} onChange={e => setDraft(e.target.value)} placeholder="POST /contact, /thank-you"
                title="Requests that mean a lead, separated by commas: a path (/thank-you), a method and path (POST /contact), or a prefix (/book/*)"
                className={`${inputCls} h-8 w-72 font-mono text-xs`} />
            <button type="submit" disabled={draft.trim() === goals} className="h-8 rounded-lg bg-violet-600 px-3 text-xs font-medium text-white disabled:opacity-40">Save goals</button>
        </form>
    );
    return (
        <Card icon={FiUserCheck} title="Leads by source" right={editor}
            description={`Which search engines and AI assistants send people who become leads. A lead is a visitor who reaches a goal (sends the contact form, sees the thank-you page) after arriving from that source in this ${range}.`}>
            {!l ? (
                <p className="text-sm text-slate-500">Set your goals to start: the request a visitor makes when they become a lead, such as <code>POST /contact</code> (the form is sent) or <code>/thank-you</code>. Saved in this browser.</p>
            ) : (
                <div className="grid gap-4 lg:grid-cols-[3fr_2fr]">
                    <div>
                        <div className="mb-4 grid grid-cols-3 gap-4">
                            <Kpi label="Leads" value={fmt(t.leads)} sub="all visitors who reached a goal" />
                            <Kpi label="From search & AI" value={fmt(t.fromSearchAndAi)} sub={pct(t.fromSearchAndAi, t.leads) + " of leads"} />
                            <Kpi label="Conversion" value={pct(t.fromSearchAndAi, t.visitors)} sub={`of ${fmt(t.visitors)} search & AI visitors`} />
                        </div>
                        {!rows.length ? <p className="text-sm text-slate-500">No visitors from search engines or AI assistants in this time range.</p> : (
                            <table className="w-full text-sm">
                                <thead><tr className="text-left text-xs text-slate-500 dark:text-slate-400">
                                    <th className="pb-2 font-medium">Source</th>
                                    {["Visitors", "Leads", "Conversion"].map(h => <th key={h} className="pb-2 pl-3 text-right font-medium">{h}</th>)}
                                </tr></thead>
                                <tbody>
                                    {rows.map(r => (
                                        <tr key={r.source} className="border-t border-slate-100 dark:border-white/[0.05]">
                                            <td className="py-2 pr-3"><span className="font-medium text-slate-800 dark:text-slate-100">{r.source}</span>{" "}
                                                <Pill tone={r.kind === "ai" ? "good" : "info"}>{r.kind === "ai" ? "AI" : "Search"}</Pill></td>
                                            <Num>{fmt(r.visitors)}</Num>
                                            <Num>{fmt(r.leads)}</Num>
                                            <Num>{pct(r.leads, r.visitors)}</Num>
                                        </tr>
                                    ))}
                                </tbody>
                            </table>
                        )}
                    </div>
                    <div>
                        <p className="mb-2 text-xs font-medium text-slate-500 dark:text-slate-400">Pages where leads started</p>
                        {!l.byLanding?.length ? <p className="text-sm text-slate-500">No leads from search or AI yet.</p> : (
                            <ul className="divide-y divide-slate-100 dark:divide-white/[0.05]">
                                {l.byLanding.map((r: any) => (
                                    <li key={r.host + r.path} className="flex items-start justify-between gap-4 py-2 text-sm">
                                        <PagePath host={r.host} path={r.path} note={`from ${r.sources}`} />
                                        <span className="shrink-0 font-mono text-xs tabular-nums">{fmt(r.leads)} of {fmt(r.visitors)}</span>
                                    </li>
                                ))}
                            </ul>
                        )}
                    </div>
                </div>
            )}
            <p className="mt-4 text-xs text-slate-500">A visitor is one IP address, credited to the first search engine or AI assistant that sent them in this period. People sharing an office or mobile network IP count as one.</p>
        </Card>
    );
}

/** Sitemap coverage and page health for one site, run on demand (it fetches the site's pages). */
function SiteAudit({ sites, audit }: { sites: string[]; audit: (site: string) => Promise<any> }) {
    const [site, setSite] = useState("");
    const [r, setR] = useState<any>(null);
    const [busy, setBusy] = useState(false);
    const [err, setErr] = useState<string | null>(null);
    const chosen = site || sites[0] || "";
    const run = async () => {
        setBusy(true); setErr(null);
        try { setR(await audit(chosen)); }
        catch (e: any) { setErr(e?.response?.status === 404 ? "This ScaleGuard server doesn't have the site audit yet. Update the server to the latest build." : e?.response?.data?.message || "The audit failed."); }
        finally { setBusy(false); }
    };
    const cov = r?.coverage;
    const issues = (r?.health || []).filter((h: any) => h.issues?.length)
        .sort((a: any, b: any) => errors(b) - errors(a) || (b.search + b.ai + 5 * b.visits) - (a.search + a.ai + 5 * a.visits));
    const clean = (r?.health || []).length - issues.length;
    // beside the title on wide screens, under it on a phone, where there is no room for both
    const controls = (layout: string, width: string) => (
        <div className={`${layout} items-center gap-2`}>
            <select aria-label="Site" value={chosen} onChange={e => { setSite(e.target.value); setR(null); }} title={chosen} className={`${inputCls} h-8 ${width}`}>
                {!sites.length && <option value="">No routed sites</option>}
                {sites.map(s => <option key={s} value={s}>{s}</option>)}
            </select>
            <button onClick={run} disabled={!chosen || busy} className="flex h-8 shrink-0 items-center gap-2 whitespace-nowrap rounded-lg bg-violet-600 px-3 text-xs font-medium text-white disabled:opacity-40">
                <FiRefreshCw className={busy ? "animate-spin" : ""} />{busy ? "Auditing…" : r ? "Run again" : "Run audit"}
            </button>
        </div>);
    return (
        <Card icon={FiMap} title="Site audit"
            description="Reads the site's robots.txt and sitemaps, compares them with the last 30 days of crawls, and fetches its main pages the way a crawler does to find what keeps them out of search results and AI answers."
            right={controls("hidden shrink-0 sm:flex", "!w-56")}>
            {controls("mb-4 flex sm:hidden", "min-w-0 flex-1")}
            {err && <p className="mb-4 text-sm text-rose-600 dark:text-rose-300">{err}</p>}
            {r?.error ? <p className="text-sm text-rose-600 [overflow-wrap:anywhere] dark:text-rose-300">{r.error}</p> : !r ? <p className="text-sm text-slate-500">{busy ? `Fetching ${chosen}'s sitemaps and pages; this can take up to a minute.` : "Pick a site and run the audit. It fetches up to 40 pages, so it runs only when you ask."}</p> : (
                <div className="space-y-4">
                    <Compliance score={r.score} items={r.checklist || []} />
                    <Keywords rows={r.keywords || []} pages={(r.health || []).filter((h: any) => h.title !== undefined).length} />
                    <div className="grid grid-cols-2 gap-4 md:grid-cols-4">
                        <Kpi label="Pages in sitemaps" value={fmt(cov.urls)} sub={`${fmt(cov.sitemaps.length)} sitemap${cov.sitemaps.length === 1 ? "" : "s"} · robots.txt ${r.robots.status}`} />
                        <Kpi label="Crawled by search" value={pct(cov.crawledBySearch, cov.urls)} sub={`${fmt(cov.crawledBySearch)} of ${fmt(cov.urls)} in 30 days`} tone={cov.urls && cov.crawledBySearch / cov.urls < 0.5 ? "warn" : undefined} />
                        <Kpi label="Crawled by AI" value={pct(cov.crawledByAi, cov.urls)} sub={`${fmt(cov.crawledByAi)} of ${fmt(cov.urls)} in 30 days`} />
                        <Kpi label="Never crawled" value={fmt(cov.notCrawledCount)} sub="in the sitemap, fetched by nobody" tone={cov.notCrawledCount ? "warn" : undefined} />
                    </div>
                    {(r.notes || []).length || cov.sitemaps.some((m: any) => m.error) || !r.robots.sitemaps.length ? (
                        <ul className="space-y-2 rounded-xl border border-amber-500/20 bg-amber-500/[0.05] p-4 text-xs text-slate-700 dark:text-slate-200">
                            {(r.notes || []).map((n: any) => (
                                <li key={n.text} className="flex items-start gap-2"><Pill tone={n.level === "error" ? "bad" : "warn"}>{n.level === "error" ? "Fix" : "Note"}</Pill><span className="[overflow-wrap:anywhere]">{n.text}</span></li>
                            ))}
                            {!r.robots.sitemaps.length && <li>robots.txt lists no sitemap: add <code>Sitemap: {r.base}/sitemap.xml</code> so every crawler finds it.</li>}
                            {cov.sitemaps.filter((m: any) => m.error).map((m: any) => <li key={m.url} className="[overflow-wrap:anywhere]"><span className="font-mono">{m.readFrom || m.url}</span>: {m.error}</li>)}
                        </ul>
                    ) : null}
                    <div className="grid gap-4 xl:grid-cols-3">
                        <PathList title="In the sitemap, never crawled" hint="Nobody fetched these in 30 days: link them from crawled pages and check they're worth indexing." rows={cov.notCrawled} total={cov.notCrawledCount} />
                        <PathList title="Crawled by AI, not by search" hint="AI crawlers read these but search engines don't: check internal links and that the page is indexable." rows={cov.noSearch} total={cov.noSearchCount} />
                        <PathList title="Crawled, but not in the sitemap" hint="Crawlers found these elsewhere. Add the ones that matter to the sitemap, and redirect or remove the rest." rows={cov.notInSitemap} total={cov.notInSitemap.length} />
                    </div>
                    <div>
                        <p className="mb-2 flex items-center gap-2 text-sm font-semibold text-slate-800 dark:text-slate-100">
                            Page health <span className="text-xs font-normal text-slate-500">{fmt(issues.length)} with issues · {fmt(clean)} clean, of {fmt((r.health || []).length)} checked</span>
                        </p>
                        {!issues.length ? <p className="flex items-center gap-2 text-sm text-emerald-700 dark:text-emerald-300"><FiCheckCircle /> Every checked page looks right to crawlers.</p> : (
                            <ul className="divide-y divide-slate-100 dark:divide-white/[0.05]">
                                {issues.map((h: any) => (
                                    <li key={h.path} className="grid gap-2 py-2 text-sm md:grid-cols-[2fr_3fr]">
                                        <span className="min-w-0">
                                            <PagePath path={h.path} note={[h.title ? `“${h.title}”` : null, h.status ? `${h.status} · ${fmt(h.ms)} ms` : null,
                                                `${fmt(h.search)} search · ${fmt(h.ai)} AI crawls · ${fmt(h.visits)} visits`, h.inSitemap ? "in sitemap" : "not in sitemap"].filter(Boolean).join(" · ")} />
                                        </span>
                                        <ul className="space-y-1">
                                            {h.issues.map((i: any) => (
                                                <li key={i.text} className="flex items-start gap-2 text-xs">
                                                    <Pill tone={i.level === "error" ? "bad" : "warn"}>{i.level === "error" ? "Fix" : "Improve"}</Pill>
                                                    <span className="text-slate-700 [overflow-wrap:anywhere] dark:text-slate-200">{i.text}</span>
                                                </li>
                                            ))}
                                        </ul>
                                    </li>
                                ))}
                            </ul>
                        )}
                    </div>
                    <p className="text-xs text-slate-500">Fetched from {r.base} as “ScaleGuard-SEO-Audit”, which these reports don't count as a crawler. Sites that serve crawlers different pages may look different to Googlebot.</p>
                </div>
            )}
        </Card>
    );
}

const CHECK: Record<string, { tone: "good" | "bad" | "warn" | "muted"; label: string }> = {
    pass: { tone: "good", label: "Pass" }, warn: { tone: "warn", label: "Improve" }, fail: { tone: "bad", label: "Fix" }, skip: { tone: "muted", label: "N/A" },
};

/** The site's own keywords, ranked by relevance (where on the checked pages each one appears). */
function Keywords({ rows, pages }: { rows: any[]; pages: number }) {
    const [all, setAll] = useState(false);
    if (!rows.length) return null;
    const shown = all ? rows : rows.slice(0, 15);
    const where = (k: any) => [["Title", k.inTitle], ["H1", k.inH1], ["URL", k.inUrl], ["Description", k.inDescription]].filter(([, n]) => n > 0);
    return (
        <div className="rounded-xl border border-slate-200 p-4 dark:border-white/[0.07]">
            <p className="text-sm font-semibold text-slate-800 dark:text-slate-100">Keywords <span className="text-xs font-normal text-slate-500">ranked by relevance, from {fmt(pages)} checked page{pages === 1 ? "" : "s"}</span></p>
            <p className="mb-4 mt-0.5 text-xs leading-relaxed text-slate-500 dark:text-slate-400">
                What the site tells search engines and AI it's about. A word or phrase scores by where it appears on each page (title 5, H1 4, URL 3, description 3, each body use 1 up to 10), summed over pages; the top one is 100.
                Search engines don't share the queries people type, so this is the site's own wording, not search rankings.
            </p>
            <div className="overflow-x-auto">
                <table className="min-w-full text-left text-xs">
                    <thead><tr className="text-2xs uppercase tracking-wide text-slate-500">
                        <th className="py-2 pr-3 font-medium">#</th><th className="py-2 pr-3 font-medium">Keyword</th><th className="py-2 pr-3 font-medium">Relevance</th>
                        <th className="py-2 pr-3 font-medium">Pages</th><th className="py-2 pr-3 font-medium">Appears in</th><th className="py-2 pr-3 font-medium">Body uses</th><th className="py-2 font-medium">Strongest pages</th>
                    </tr></thead>
                    <tbody className="divide-y divide-slate-100 dark:divide-white/[0.05]">
                        {shown.map((k: any, i: number) => (
                            <tr key={k.keyword} className="align-top text-slate-700 dark:text-slate-200">
                                <td className="py-2 pr-3 tabular-nums text-slate-400">{i + 1}</td>
                                <td className="py-2 pr-3 font-medium text-slate-800 dark:text-slate-100">{k.keyword}</td>
                                <td className="py-2 pr-3">
                                    <span className="flex items-center gap-2">
                                        <span className="h-1.5 w-20 overflow-hidden rounded-full bg-slate-200 dark:bg-white/10"><span className="block h-full rounded-full bg-violet-500" style={{ width: `${k.relevance}%` }} /></span>
                                        <span className="tabular-nums">{k.relevance}</span>
                                    </span>
                                </td>
                                <td className="py-2 pr-3 tabular-nums">{fmt(k.pages)}</td>
                                <td className="py-2 pr-3">
                                    <span className="flex flex-wrap gap-1">
                                        {where(k).map(([w, n]) => <Pill key={w} tone="info">{w}{n > 1 ? ` ×${n}` : ""}</Pill>)}
                                        {!k.inTitle && !k.inH1 && <span title="Only in the text: if this is what the site is about, put it in a title or H1"><Pill tone="warn">Not in a title or H1</Pill></span>}
                                    </span>
                                </td>
                                <td className="py-2 pr-3 tabular-nums">
                                    {fmt(k.bodyUses)} <span className="text-slate-500">· {k.density}%</span>
                                    {k.density > 3 && <span className="ml-1" title="Over 3% of the words: reads as keyword stuffing"><Pill tone="bad">Overused</Pill></span>}
                                </td>
                                <td className="py-2 font-mono text-xs text-slate-500 [overflow-wrap:anywhere]">{(k.topPages || []).join(", ")}</td>
                            </tr>
                        ))}
                    </tbody>
                </table>
            </div>
            {rows.length > 15 && <button onClick={() => setAll(!all)} className="mt-2 text-xs font-medium text-violet-700 hover:underline dark:text-violet-300">{all ? "Show the top 15" : `Show all ${rows.length}`}</button>}
        </div>
    );
}

const VERDICT: Record<string, { label: string; text: string; ring: string }> = {
    compliant: { label: "Compliant", text: "Every SEO & AEO check passes.", ring: "text-emerald-500" },
    incomplete: { label: "Missing items", text: "No violations, but some things search engines and AI assistants look for are missing.", ring: "text-amber-500" },
    violations: { label: "Violations", text: "Some checks fail: these keep pages out of search results or AI answers. Fix them first.", ring: "text-rose-500" },
    unknown: { label: "Not checked", text: "The site couldn't be checked.", ring: "text-slate-400" },
};

/** Compliance score, what violates and what's missing (each with its fix), and the full checklist. */
function Compliance({ score, items }: { score?: any; items: any[] }) {
    const [all, setAll] = useState(false);
    if (!score || !items.length) return null;
    const v = VERDICT[score.verdict] || VERDICT.unknown;
    const list = (title: string, status: string) => {
        const rows = items.filter(i => i.status === status);
        return !rows.length ? null : (
            <div>
                <p className="mb-2 text-xs font-semibold uppercase tracking-wide text-slate-500">{title} · {rows.length}</p>
                <ul className="space-y-2">
                    {rows.map(i => (
                        <li key={i.item} className="flex items-start gap-2 text-xs">
                            <Pill tone={CHECK[status].tone}>{CHECK[status].label}</Pill>
                            <span className="min-w-0">
                                <span className="font-medium text-slate-800 dark:text-slate-100">{i.item}</span>
                                <span className="text-slate-500 [overflow-wrap:anywhere]"> · {i.detail}</span>
                                <span className="block text-slate-600 dark:text-slate-300">{i.fix}</span>
                            </span>
                        </li>
                    ))}
                </ul>
            </div>
        );
    };
    return (
        <div className="space-y-4 rounded-xl border border-slate-200 p-4 dark:border-white/[0.07]">
            <div className="flex flex-wrap items-center gap-4">
                <div className={`relative h-20 w-20 shrink-0 ${v.ring}`} role="img" aria-label={`Compliance score ${score.score} out of 100`}>
                    <svg viewBox="0 0 36 36" className="h-20 w-20 -rotate-90">
                        <circle cx="18" cy="18" r="15.9" fill="none" stroke="currentColor" strokeOpacity="0.15" strokeWidth="3" />
                        <circle cx="18" cy="18" r="15.9" fill="none" stroke="currentColor" strokeWidth="3" strokeLinecap="round" strokeDasharray={`${score.score} 100`} />
                    </svg>
                    <span className="absolute inset-0 flex items-center justify-center text-xl font-semibold text-slate-800 dark:text-white">{score.score}</span>
                </div>
                <div className="min-w-0 flex-1">
                    <p className="flex items-center gap-2 text-base font-semibold text-slate-800 dark:text-slate-100">
                        SEO & AEO compliance <Pill tone={score.verdict === "compliant" ? "good" : score.verdict === "violations" ? "bad" : score.verdict === "incomplete" ? "warn" : "muted"}>{v.label}</Pill>
                    </p>
                    <p className="mt-0.5 text-xs text-slate-500">{v.text}</p>
                    <p className="mt-1 text-xs text-slate-600 dark:text-slate-300">
                        {fmt(score.passed)} passed · {fmt(score.violations)} violation{score.violations === 1 ? "" : "s"} · {fmt(score.missing)} missing{score.notChecked ? ` · ${fmt(score.notChecked)} not checked` : ""}
                    </p>
                </div>
            </div>
            {list("Violations: must fix", "fail")}
            {list("Missing: should add", "warn")}
            <button onClick={() => setAll(!all)} className="text-xs font-medium text-violet-700 hover:underline dark:text-violet-300">
                {all ? "Hide the full checklist" : `Show the full checklist (${items.length} checks)`}
            </button>
            {all && <Checklist items={items} />}
        </div>
    );
}

/** The generic SEO & AEO checklist, grouped, failures first within each group. */
function Checklist({ items }: { items: any[] }) {
    if (!items.length) return null;
    const order = ["fail", "warn", "skip", "pass"];
    const groups = Array.from(new Set<string>(items.map(i => i.group)));
    const n = (s: string) => items.filter(i => i.status === s).length;
    return (
        <div>
            <p className="mb-2 flex items-center gap-2 text-sm font-semibold text-slate-800 dark:text-slate-100">
                All checks <span className="text-xs font-normal text-slate-500">{fmt(n("pass"))} pass · {fmt(n("warn"))} to improve · {fmt(n("fail"))} to fix{n("skip") ? ` · ${fmt(n("skip"))} not checked` : ""}</span>
            </p>
            <div className="grid gap-4 xl:grid-cols-2">
                {groups.map(g => (
                    <div key={g} className="rounded-xl border border-slate-200 p-4 dark:border-white/[0.07]">
                        <p className="mb-2 text-xs font-semibold uppercase tracking-wide text-slate-500">{g}</p>
                        <ul className="divide-y divide-slate-100 dark:divide-white/[0.05]">
                            {items.filter(i => i.group === g).sort((a, b) => order.indexOf(a.status) - order.indexOf(b.status)).map(i => (
                                <li key={i.item} className="flex items-start gap-2 py-2 text-xs">
                                    <span className="w-16 shrink-0"><Pill tone={(CHECK[i.status] || CHECK.skip).tone}>{(CHECK[i.status] || CHECK.skip).label}</Pill></span>
                                    <span className="min-w-0">
                                        <span className="font-medium text-slate-800 dark:text-slate-100">{i.item}</span>
                                        <span className="text-slate-500 [overflow-wrap:anywhere]"> · {i.detail}</span>
                                        {i.status !== "pass" && i.status !== "skip" && <span className="block text-slate-600 dark:text-slate-300">{i.fix}</span>}
                                    </span>
                                </li>
                            ))}
                        </ul>
                    </div>
                ))}
            </div>
        </div>
    );
}

const errors = (h: any) => (h.issues || []).filter((i: any) => i.level === "error").length;

function PathList({ title, hint, rows, total }: { title: string; hint: string; rows: any[]; total: number }) {
    const [all, setAll] = useState(false);
    return (
        <div className="rounded-xl border border-slate-200 p-4 dark:border-white/[0.07]">
            <div className="mb-1 flex items-center justify-between gap-2"><span className="text-sm font-semibold text-slate-800 dark:text-slate-100">{title}</span><span className="text-xs text-slate-500">{fmt(total)}</span></div>
            <p className="mb-2 text-xs leading-relaxed text-slate-500 dark:text-slate-400">{hint}</p>
            {!rows.length ? <p className="text-xs text-emerald-700 dark:text-emerald-300">None.</p> : (
                <ul className="space-y-2">
                    {(all ? rows : rows.slice(0, 8)).map(r => (
                        <li key={r.path} className="flex items-start justify-between gap-4 text-xs">
                            <PagePath path={r.path} />
                            {(r.search || r.ai || r.visits) ? <span className="shrink-0 font-mono text-xs tabular-nums text-slate-500" title="search crawls · AI crawls · visits">{fmt(r.search)} · {fmt(r.ai)} · {fmt(r.visits)}</span> : null}
                        </li>
                    ))}
                </ul>
            )}
            {rows.length > 8 && <button onClick={() => setAll(!all)} className="mt-2 text-xs font-medium text-violet-700 hover:underline dark:text-violet-300">{all ? "Show fewer" : `Show ${fmt(rows.length - 8)} more`}{total > rows.length ? ` (first ${fmt(rows.length)} of ${fmt(total)})` : ""}</button>}
        </div>
    );
}
