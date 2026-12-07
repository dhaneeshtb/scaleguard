import { useCallback, useEffect, useMemo, useState } from "react";
import axios from "axios";
import { FiAlertTriangle, FiCompass, FiCpu, FiFileText, FiRefreshCw, FiTrendingUp, FiUsers } from "react-icons/fi";
import { useAuth } from "../../contexts/AuthContext";
import { Card, PageHeader, Pill, Segmented, ago, fmt, inputCls } from "../../components/ui/controls";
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
    const [routes, setRoutes] = useState<{ id: string; name: string }[]>([]);
    const [data, setData] = useState<any>(null);
    const [error, setError] = useState<string | null>(null);
    const [loading, setLoading] = useState(false);

    const load = useCallback(async () => {
        setLoading(true);
        try {
            const r = await axios.get(`${host}/analytics/seo?scaleguard=true&range=${range}${route ? `&route=${encodeURIComponent(route)}` : ""}`, { headers });
            setData(r.data);
            setError(null);
        } catch (e: any) {
            setError(e?.response?.status === 404 ? "This ScaleGuard server doesn't have SEO & AEO analytics yet. Update the server to the latest build."
                : e?.response?.data?.message || "Couldn't load the SEO & AEO report.");
        } finally { setLoading(false); }
    }, [host, headers, range, route]);

    useEffect(() => { load(); }, [load]);
    useEffect(() => {
        axios.get(`${host}/config/sourcesystems?scaleguard=true`, { headers })
            .then(r => setRoutes((r.data?.sourcesystems || []).map((s: any) => ({ id: s.id, name: s.name || s.host || s.id }))))
            .catch(() => setRoutes([]));
    }, [host, headers]);

    return (
        <div className="mx-auto max-w-7xl pb-16">
            <PageHeader icon={FiTrendingUp} eyebrow="Traffic" title="SEO & AEO"
                description="How search engines and AI assistants see your sites: which crawlers fetch them, what they get back, whether they read robots.txt, sitemaps and llms.txt, and how many people they send you. Built from the access log; nothing extra runs per request." />

            <div className="mb-5 flex flex-wrap items-center justify-end gap-2">
                <div className="w-48">
                    <select aria-label="Route" value={route} onChange={e => setRoute(e.target.value)} className={`${inputCls} h-9`}>
                        <option value="">All routes</option>
                        {routes.map(r => <option key={r.id} value={r.id}>{r.name}</option>)}
                    </select>
                </div>
                <Segmented id="seo-range" size="sm" value={range} onChange={setRange} options={RANGES} />
                <button aria-label="Refresh" onClick={load} className="rounded-lg p-2 text-slate-500 hover:bg-slate-100 dark:hover:bg-white/5">
                    <FiRefreshCw className={loading ? "animate-spin" : ""} />
                </button>
            </div>

            {error ? <ErrorCard message={error} /> : !data ? <Skeleton /> : <Report d={data} />}
        </div>
    );
}

function Report({ d }: { d: any }) {
    const t = d.totals || {};
    const ai = (t.aiSearch || 0) + (t.aiUser || 0) + (t.aiTraining || 0);
    const referred = (t.searchVisits || 0) + (t.aiVisits || 0);
    const buckets: Bucket[] = useMemo(() => fillBuckets(d.series || [], d.from, d.to, d.bucketMs,
        ["search", "aiSearch", "aiUser", "aiTraining", "searchVisits", "aiVisits"]), [d]);

    if (d.status && !d.status.available) {
        return <ErrorCard message={`Request analytics is off or unavailable (${d.status.reason || "disabled"}). SEO & AEO reports are built from it: turn it on under Analytics → Settings.`} />;
    }
    if (!t.requests) {
        return (
            <div className="sg-card p-10 text-center">
                <FiCompass className="mx-auto mb-3 text-2xl text-slate-400" />
                <p className="text-[14px] font-semibold text-slate-800 dark:text-slate-100">No requests in this time range</p>
                <p className="mt-1 text-[13px] text-slate-500">Crawlers and visitors show up here once traffic reaches your routes.</p>
            </div>
        );
    }
    const sources = (d.sources || []).map((s: any) => ({ ...s, requests: s.visits }));
    const crawlErrorPct = t.crawls ? t.crawlErrors / t.crawls : 0;

    return (
        <div className="space-y-5">
            <div className="grid grid-cols-2 gap-3 md:grid-cols-3 xl:grid-cols-6">
                <Kpi label="Search crawls" value={fmt(t.search)} sub={`${fmt(t.seoTools)} by SEO tools`} />
                <Kpi label="AI crawls" value={fmt(ai)} sub={`${fmt(t.aiSearch)} search · ${fmt(t.aiUser)} live · ${fmt(t.aiTraining)} training`} />
                <Kpi label="Crawl errors" value={pct(t.crawlErrors, t.crawls)} sub={`${fmt(t.crawlErrors)} × 4xx/5xx to crawlers`} tone={crawlErrorPct > 0.05 ? "bad" : crawlErrorPct > 0.01 ? "warn" : undefined} />
                <Kpi label="Visits from search" value={fmt(t.searchVisits)} sub="people, by referrer" />
                <Kpi label="Visits from AI" value={fmt(t.aiVisits)} sub="ChatGPT, Perplexity, Claude, …" />
                <Kpi label="AI share of referrals" value={pct(t.aiVisits, referred)} sub="of search + AI visits" />
            </div>

            <div className="grid gap-5 xl:grid-cols-2">
                <Card icon={FiCpu} title="Crawler activity" description={`Search and AI crawler requests per ${humanBucket(d.bucketMs)}`}>
                    <StackedBars buckets={buckets} series={CRAWL_SERIES} bucketMs={d.bucketMs} />
                </Card>
                <Card icon={FiUsers} title="Visitors sent to you" description={`People arriving from search engines and AI assistants per ${humanBucket(d.bucketMs)}`}>
                    <StackedBars buckets={buckets} series={VISIT_SERIES} bucketMs={d.bucketMs} unit="visits" />
                </Card>
            </div>

            <Card title="Crawlers" description="Who fetched your pages. Many IPs for one crawler is normal for Google and Bing; a big name on one odd IP may be an impostor using its user agent.">
                {!d.bots?.length ? <p className="text-[13px] text-slate-500">No crawlers in this time range.</p> : (
                    <div className="overflow-x-auto">
                        <table className="w-full text-[13px]">
                            <thead>
                                <tr className="text-left text-[11.5px] text-slate-500 dark:text-slate-400">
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
                                            <td className="py-2 pr-3"><span className="font-medium text-slate-800 dark:text-slate-100">{b.bot}</span> <span className="text-[11.5px] text-slate-500">{b.owner}</span></td>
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

            <div className="grid gap-5 lg:grid-cols-2">
                <Card icon={FiAlertTriangle} title="Crawl errors" description="Pages that answered search or AI crawlers with an error. Fix or redirect these: they drop out of search results and AI answers.">
                    {!d.crawlErrors?.length ? <p className="text-[13px] text-slate-500">None. Every crawled page answered without an error.</p> : (
                        <ul className="divide-y divide-slate-100 dark:divide-white/[0.05]">
                            {d.crawlErrors.map((e: any, i: number) => (
                                <li key={i} className="flex items-center justify-between gap-3 py-2 text-[13px]">
                                    <span className="min-w-0">
                                        <span className="block truncate font-mono text-[12px] text-slate-800 dark:text-slate-100">{e.path}</span>
                                        <span className="block truncate text-[11.5px] text-slate-500">{e.bots}</span>
                                    </span>
                                    <span className="flex shrink-0 items-center gap-2"><Pill tone={statusTone(e.status)}>{e.status}</Pill><span className="font-mono text-[12px] tabular-nums">{fmt(e.requests)}</span></span>
                                </li>
                            ))}
                        </ul>
                    )}
                </Card>
                <Card icon={FiFileText} title="robots.txt, sitemaps and llms.txt" description="Which crawlers read your discovery files, and what they got the last time.">
                    {!d.discovery?.length ? <p className="text-[13px] text-slate-500">No crawler fetched robots.txt, a sitemap or llms.txt in this time range.</p> : (
                        <ul className="divide-y divide-slate-100 dark:divide-white/[0.05]">
                            {d.discovery.map((x: any, i: number) => (
                                <li key={i} className="flex items-center justify-between gap-3 py-2 text-[13px]">
                                    <span className="min-w-0 truncate"><span className="font-mono text-[12px] text-slate-800 dark:text-slate-100">{x.path}</span> <span className="text-slate-500">· {x.bot}</span></span>
                                    <span className="flex shrink-0 items-center gap-2 text-[11.5px] text-slate-500"><Pill tone={statusTone(x.lastStatus)}>{x.lastStatus}</Pill>{fmt(x.requests)} × · {ago(x.lastSeen)}</span>
                                </li>
                            ))}
                        </ul>
                    )}
                </Card>
            </div>

            <div className="grid gap-5 md:grid-cols-2">
                <Breakdown title="AI assistants sending visitors" rows={sources.filter((s: any) => s.kind === "ai")} label={(r: any) => r.source}
                    empty="No visits from AI assistants yet. Visits are counted from the referrer (and ChatGPT's utm_source)." />
                <Breakdown title="Search engines sending visitors" rows={sources.filter((s: any) => s.kind === "search")} label={(r: any) => r.source}
                    empty="No visits from search engines in this time range." />
            </div>

            <div className="grid gap-5 lg:grid-cols-3">
                <TopTable title="Most crawled pages" rows={d.pages} empty="No pages crawled yet." cols={[
                    { label: "Page", render: (r: any) => <span className="font-mono text-[12px]">{r.path}</span> },
                    { label: "Search", num: true, render: (r: any) => fmt(r.search) },
                    { label: "AI", num: true, render: (r: any) => fmt(r.ai) },
                    { label: "Errors", num: true, render: (r: any) => <span className={r.errors ? "text-rose-600 dark:text-rose-300" : ""}>{fmt(r.errors)}</span> }]} />
                <TopTable title="Landing pages from AI" rows={(d.aiLanding || []).map((r: any) => ({ ...r, requests: r.visits }))} empty="No visits from AI assistants yet." cols={[
                    { label: "Page", render: (r: any) => <span className="font-mono text-[12px]" title={r.sources}>{r.path}</span> },
                    { label: "Visits", num: true, render: (r: any) => fmt(r.visits) }]} />
                <TopTable title="Landing pages from search" rows={(d.searchLanding || []).map((r: any) => ({ ...r, requests: r.visits }))} empty="No visits from search engines yet." cols={[
                    { label: "Page", render: (r: any) => <span className="font-mono text-[12px]" title={r.sources}>{r.path}</span> },
                    { label: "Visits", num: true, render: (r: any) => fmt(r.visits) }]} />
            </div>

            <p className="text-[12px] text-slate-500 dark:text-slate-400">
                Crawlers are recognised by their user agent; visitors by the page that linked to you (the referrer) or ChatGPT's <code>utm_source</code>.
                Clicks from Google's AI Overviews arrive as Google search, and apps that send no referrer count as direct visits.
            </p>
        </div>
    );
}

function Num({ children, warn, bad }: { children: React.ReactNode; warn?: boolean; bad?: boolean }) {
    const c = bad ? "text-rose-600 dark:text-rose-300" : warn ? "text-amber-600 dark:text-amber-300" : "text-slate-700 dark:text-slate-200";
    return <td className={`py-2 pl-3 text-right font-mono text-[12px] tabular-nums ${c}`}>{children}</td>;
}
