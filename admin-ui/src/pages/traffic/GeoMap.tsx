import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import axios from "axios";
import maplibregl from "maplibre-gl";
import "maplibre-gl/dist/maplibre-gl.css";
import { MapboxOverlay } from "@deck.gl/mapbox";
import { ScatterplotLayer } from "@deck.gl/layers";
import { FiExternalLink, FiGlobe, FiRefreshCw, FiSettings, FiSlash, FiX } from "react-icons/fi";
import { Link } from "react-router-dom";
import { useAuth } from "../../contexts/AuthContext";
import useThemeContext from "../../contexts/Themeprovider";
import { Card, Field, PageHeader, Pill, Segmented, Stat, ToggleRow, fmt, inputCls } from "../../components/ui/controls";
import { Acl, BlockMenu, useAcl } from "../protection/blocking";

type Range = "15m" | "1h" | "6h" | "24h" | "7d" | "30d";
const RANGES = (["15m", "1h", "6h", "24h", "7d", "30d"] as Range[]).map(r => ({ value: r, label: r }));

interface Provider { id: string; label: string; site: string; keyRequired: boolean; keyHint: string; defaultDailyLimit: number }
interface GeoStatus {
    enabled: boolean; provider: string; providers: Provider[]; apiKeySet: boolean; apiKeyHint: string; dailyLimit: number;
    located: number; queued: number; lookupsToday: number; lookupsSinceStart: number; paused: boolean; lastError: string | null;
}
interface Place {
    lat: number; lon: number; city: string | null; region: string | null; country: string | null; countryCode: string | null;
    requests: number; ips: number; errors4xx: number; errors5xx: number; blocked: number; lastSeen: number;
    hosts: string[]; apis: string[]; topIps: string[]; orgs: (string | null)[]; allIps?: string[];
}
// shortcut: matches exact IPs only, not a blocked CIDR range; upgrade if ranges get blocked often.
const isBlocked = (acl: Acl, ip: string) => acl.everywhere(ip) || acl.routesDenying(ip).length > 0;
const blockedIn = (acl: Acl, p: Place) => (p.allIps || p.topIps || []).filter(ip => isBlocked(acl, ip));

// Free vector basemaps from CARTO (OpenStreetMap data); no key needed.
const STYLE = {
    dark: "https://basemaps.cartocdn.com/gl/dark-matter-gl-style/style.json",
    light: "https://basemaps.cartocdn.com/gl/positron-gl-style/style.json",
};
const btn = "inline-flex h-9 items-center gap-1.5 rounded-xl border border-slate-200 px-3 text-[12.5px] font-semibold text-slate-700 hover:border-teal-400/50 disabled:opacity-50 dark:border-white/10 dark:text-slate-200";
const primary = "inline-flex h-10 items-center gap-2 rounded-xl bg-gradient-to-r from-teal-400 to-cyan-400 px-4 text-[13px] font-semibold text-slate-950 hover:brightness-110 disabled:opacity-60";
const errMsg = (e: any, d: string) => e?.response?.data?.message || d;
const placeName = (p: Place) => [p.city, p.region !== p.city ? p.region : null, p.country].filter(Boolean).join(", ") || `${p.lat.toFixed(2)}, ${p.lon.toFixed(2)}`;
/** Teal when healthy, amber when many 4xx, red when 5xx or blocked requests stand out. */
const color = (p: Place): [number, number, number, number] =>
    (p.errors5xx + p.blocked) / p.requests > 0.05 ? [244, 63, 94, 200] : p.errors4xx / p.requests > 0.2 ? [245, 158, 11, 200] : [45, 212, 191, 190];

export default function GeoMap() {
    const { auth } = useAuth() as any;
    const headers = useMemo(() => ({ Authorization: auth.data.token }), [auth]);
    const host = auth.data.host;
    const { theme } = useThemeContext();
    const [range, setRange] = useState<Range>("24h");
    const [source, setSource] = useState("");   // "" = all sources
    const [sources, setSources] = useState<{ id: string; name?: string; host?: string; port?: string }[]>([]);
    const [data, setData] = useState<{ places: Place[]; totals: any; geoip: GeoStatus } | null>(null);
    const [error, setError] = useState<string | null>(null);
    const [loading, setLoading] = useState(false);
    const [sel, setSel] = useState<Place | null>(null);
    const [showSettings, setShowSettings] = useState(false);
    const [onlyBlocked, setOnlyBlocked] = useState(false);
    const acl = useAcl();

    const load = useCallback(async () => {
        setLoading(true);
        try {
            const r = await axios.get(`${host}/analytics/geo?scaleguard=true&range=${range}${source ? `&route=${encodeURIComponent(source)}` : ""}`, { headers });
            setData(r.data);
            setError(null);
        } catch (e: any) { setError(errMsg(e, "Couldn't load the map data.")); } finally { setLoading(false); }
    }, [host, headers, range, source]);
    useEffect(() => {
        axios.get(`${host}/config/sourcesystems?scaleguard=true`, { headers })
            .then(r => setSources(Array.isArray(r.data?.sourcesystems) ? r.data.sourcesystems : []))
            .catch(() => setSources([]));
    }, [host, headers]);
    useEffect(() => setSel(null), [source, range, onlyBlocked]);   // a selected place may not exist in the new view
    useEffect(() => { load(); const t = setInterval(load, 60_000); return () => clearInterval(t); }, [load]);

    const geoip = data?.geoip;
    const allPlaces = useMemo(() => data?.places || [], [data]);
    // places with a client IP that is blocked now (everywhere or on a route)
    const blockedPlaces = useMemo(() => new Set(allPlaces.filter(p => blockedIn(acl, p).length)), [allPlaces, acl.data]);   // acl itself is new each render
    const places = useMemo(() => onlyBlocked ? allPlaces.filter(p => blockedPlaces.has(p)) : allPlaces, [allPlaces, blockedPlaces, onlyBlocked]);
    const t = data?.totals;

    return (
        <div>
            <PageHeader icon={FiGlobe} eyebrow="Traffic" title="Visitor map"
                description="Where requests come from: every client IP placed on the map, with the systems and APIs it called. Each public IP is looked up once and kept in the analytics database."
                actions={<div className="flex flex-wrap items-center gap-2">
                    <select aria-label="Source" className={`${inputCls} !h-9 !w-56`} value={source} onChange={e => setSource(e.target.value)}>
                        <option value="">All sources</option>
                        {sources.map(s => <option key={s.id} value={s.id}>{s.name || `${s.host}:${s.port}`}</option>)}
                    </select>
                    <Segmented id="geo-range" value={range} options={RANGES} onChange={setRange} size="sm" />
                    <button type="button" className={`${btn} ${onlyBlocked ? "!border-rose-400/60 !text-rose-600 dark:!text-rose-300" : ""}`} aria-pressed={onlyBlocked}
                        onClick={() => setOnlyBlocked(b => !b)} title="Show only places with a blocked client IP"><FiSlash /> Blocked only</button>
                    <button type="button" className={btn} onClick={load} disabled={loading} aria-label="Refresh"><FiRefreshCw className={loading ? "animate-spin" : ""} /></button>
                    <button type="button" className={btn} onClick={() => setShowSettings(s => !s)}><FiSettings /> IP location</button>
                </div>} />

            {geoip && (showSettings || !geoip.enabled) && <GeoSettings host={host} headers={headers} status={geoip} onSaved={() => { setShowSettings(false); load(); }} />}
            {geoip?.enabled && geoip.lastError && (
                <p role="alert" className="mb-4 rounded-xl border border-amber-300/50 bg-amber-50 px-4 py-2.5 text-[13px] text-amber-800 dark:border-amber-400/20 dark:bg-amber-400/10 dark:text-amber-200">
                    {geoip.lastError}{geoip.paused ? " Lookups are paused; saving the settings again resumes them." : ""}
                </p>
            )}
            {error && <p className="mb-4 text-[13px] text-rose-600 dark:text-rose-300">{error}</p>}
            {acl.dialog}

            {t && (
                <div className="mb-4 grid grid-cols-2 gap-3 md:grid-cols-5">
                    <Stat label="Requests placed" value={`${fmt(t.located)} of ${fmt(t.requests)}`} />
                    <Stat label="Places" value={fmt(places.length)} />
                    <Stat label="Countries" value={fmt(t.countries)} />
                    <Stat label="Client IPs" value={fmt(t.ips)} />
                    <Stat label="Lookups today" tone={geoip?.paused ? "warn" : undefined}
                        value={geoip ? `${fmt(geoip.lookupsToday)}${geoip.dailyLimit ? ` / ${fmt(geoip.dailyLimit)}` : ""}${geoip.queued ? ` · ${fmt(geoip.queued)} queued` : ""}` : "—"} />
                </div>
            )}

            <div className="grid gap-4 xl:grid-cols-[1fr_22rem]">
                <div className="relative h-[560px] overflow-hidden rounded-2xl border border-slate-200 dark:border-white/10">
                    <PlacesMap places={places} blocked={blockedPlaces} dark={theme !== "light"} selected={sel} onSelect={setSel} />
                    {!places.length && data && (
                        <div className="pointer-events-none absolute inset-x-0 top-4 mx-auto w-fit rounded-xl bg-white/90 px-4 py-2 text-[12.5px] text-slate-600 shadow dark:bg-slate-900/90 dark:text-slate-300">
                            {!geoip?.enabled ? "Turn on IP location to place requests on the map." : onlyBlocked ? "No requests from blocked IPs in this range." : "No located requests in this range yet."}
                        </div>
                    )}
                    <Legend />
                </div>
                {sel ? <PlaceDetail p={sel} acl={acl} onClose={() => setSel(null)} /> : (
                    <Card title="Top places" className="max-h-[560px] overflow-auto">
                        {!places.length && <p className="text-[12.5px] text-slate-500">Nothing yet.</p>}
                        <ul className="space-y-1">
                            {places.slice(0, 50).map((p, i) => (
                                <li key={i}>
                                    <button type="button" onClick={() => setSel(p)} className="flex w-full items-center gap-3 rounded-lg px-2 py-1.5 text-left hover:bg-slate-50 dark:hover:bg-white/[0.04]">
                                        <span className="h-2.5 w-2.5 shrink-0 rounded-full" style={{ background: `rgb(${color(p).slice(0, 3).join(",")})` }} />
                                        <span className="min-w-0 flex-1 truncate text-[12.5px] text-slate-700 dark:text-slate-200">{placeName(p)}</span>
                                        {blockedPlaces.has(p) && <FiSlash className="shrink-0 text-rose-500" aria-label="Has blocked IPs" />}
                                        <span className="text-[12px] tabular-nums text-slate-500">{fmt(p.requests)}</span>
                                    </button>
                                </li>
                            ))}
                        </ul>
                    </Card>
                )}
            </div>
        </div>
    );
}

function PlacesMap({ places, blocked, dark, selected, onSelect }: { places: Place[]; blocked: Set<Place>; dark: boolean; selected: Place | null; onSelect: (p: Place | null) => void }) {
    const el = useRef<HTMLDivElement>(null);
    const map = useRef<maplibregl.Map | null>(null);
    const overlay = useRef<MapboxOverlay | null>(null);

    useEffect(() => {
        if (!el.current) return;
        const m = new maplibregl.Map({ container: el.current, style: dark ? STYLE.dark : STYLE.light, center: [15, 25], zoom: 1.4, attributionControl: { compact: true } as any });
        m.addControl(new maplibregl.NavigationControl({ showCompass: false }), "top-right");
        const o = new MapboxOverlay({ interleaved: false, layers: [] });
        m.addControl(o as any);
        map.current = m;
        overlay.current = o;
        return () => { m.remove(); map.current = null; overlay.current = null; };
    }, []);   // created once; the theme effect below swaps the style

    useEffect(() => { map.current?.setStyle(dark ? STYLE.dark : STYLE.light); }, [dark]);

    useEffect(() => {
        const max = Math.max(1, ...places.map(p => p.requests));
        overlay.current?.setProps({
            layers: [new ScatterplotLayer<Place>({
                id: "places", data: places, pickable: true, stroked: true, radiusUnits: "pixels",
                getPosition: p => [p.lon, p.lat], getRadius: p => 4 + 26 * Math.sqrt(p.requests / max),
                getFillColor: color,
                // a red ring marks a place with a blocked client IP
                getLineColor: p => p === selected ? [255, 255, 255, 255] : blocked.has(p) ? [244, 63, 94, 255] : [255, 255, 255, 90],
                getLineWidth: p => p === selected ? 2 : blocked.has(p) ? 3 : 1, lineWidthUnits: "pixels",
                updateTriggers: { getLineColor: [selected, blocked], getLineWidth: [selected, blocked] },
                onClick: info => onSelect((info.object as Place) || null),
            })],
            getTooltip: ({ object }: any) => object && {
                text: `${placeName(object)}\n${fmt(object.requests)} requests · ${fmt(object.ips)} IPs`,
                style: { fontSize: "12px", borderRadius: "8px", padding: "6px 8px" },
            },
        });
    }, [places, blocked, selected, onSelect]);

    useEffect(() => {
        if (selected && map.current) map.current.flyTo({ center: [selected.lon, selected.lat], zoom: Math.max(map.current.getZoom(), 4), speed: 1.4 });
    }, [selected]);

    return <div ref={el} className="h-full w-full" aria-label="Map of request locations" role="region" />;
}

function Legend() {
    const dot = (bg: string, ring?: boolean) => <span className="inline-block h-2.5 w-2.5 rounded-full" style={{ background: bg, boxShadow: ring ? "0 0 0 2px rgb(244,63,94)" : undefined }} />;
    return (
        <div className="pointer-events-none absolute bottom-3 left-3 flex flex-wrap gap-x-3 gap-y-1 rounded-lg bg-white/90 px-2.5 py-1.5 text-[11px] text-slate-600 shadow dark:bg-slate-900/85 dark:text-slate-300">
            <span className="flex items-center gap-1.5">{dot("rgb(45,212,191)")} Healthy</span>
            <span className="flex items-center gap-1.5">{dot("rgb(245,158,11)")} Many 4xx</span>
            <span className="flex items-center gap-1.5">{dot("rgb(244,63,94)")} 5xx or refused</span>
            <span className="flex items-center gap-1.5">{dot("transparent", true)} Has a blocked IP</span>
        </div>
    );
}

function List({ title, items }: { title: string; items: (string | null)[] }) {
    const xs = items.filter(Boolean) as string[];
    if (!xs.length) return null;
    return (
        <div>
            <p className="sg-eyebrow mb-1.5">{title}</p>
            <ul className="space-y-1">{xs.map(x => <li key={x} className="break-all font-mono text-[12px] text-slate-700 dark:text-slate-200">{x}</li>)}</ul>
        </div>
    );
}

function PlaceDetail({ p, acl, onClose }: { p: Place; acl: Acl; onClose: () => void }) {
    const blocked = blockedIn(acl, p);
    const ips = Array.from(new Set([...blocked, ...(p.topIps || [])]));   // blocked IPs first, so they're never cut off
    return (
        <Card title={placeName(p)} className="max-h-[560px] overflow-auto"
            right={<button type="button" aria-label="Close" className={btn} onClick={onClose}><FiX /></button>}>
            <div className="mb-4 flex flex-wrap gap-2">
                <Pill tone="info">{fmt(p.requests)} requests</Pill>
                <Pill tone="muted">{fmt(p.ips)} IPs</Pill>
                {p.errors4xx > 0 && <Pill tone="warn">{fmt(p.errors4xx)} 4xx</Pill>}
                {p.errors5xx > 0 && <Pill tone="bad">{fmt(p.errors5xx)} 5xx</Pill>}
                {p.blocked > 0 && <Pill tone="bad">{fmt(p.blocked)} refused</Pill>}
                {blocked.length > 0 && <Pill tone="bad">{fmt(blocked.length)} blocked IP{blocked.length === 1 ? "" : "s"}</Pill>}
            </div>
            <div className="space-y-4">
                <List title="Systems (hosts)" items={p.hosts} />
                <List title="APIs" items={p.apis} />
                <div>
                    <p className="sg-eyebrow mb-1.5">Client IPs</p>
                    <ul className="space-y-1">
                        {ips.map(ip => {
                            const routes = acl.routesDenying(ip).length;
                            return (
                                <li key={ip} className="flex items-center gap-2">
                                    <span className="min-w-0 flex-1 break-all font-mono text-[12px] text-slate-700 dark:text-slate-200">{ip}</span>
                                    {acl.everywhere(ip) ? <Pill tone="bad">blocked</Pill> : routes > 0 && <Pill tone="warn">blocked on {routes} route{routes === 1 ? "" : "s"}</Pill>}
                                    <BlockMenu ip={ip} acl={acl} />
                                </li>
                            );
                        })}
                    </ul>
                    {p.ips > ips.length && <p className="mt-1.5 text-[11.5px] text-slate-500">Top {ips.length} of {fmt(p.ips)} IPs. <Link to="/blocked" className="text-teal-600 hover:underline dark:text-teal-300">Blocked IPs</Link> blocks any IP or range.</p>}
                </div>
                <List title="Network" items={p.orgs} />
                <p className="text-[11.5px] text-slate-500">Last request {new Date(p.lastSeen).toLocaleString()}</p>
            </div>
        </Card>
    );
}

function GeoSettings({ host, headers, status, onSaved }: { host: string; headers: any; status: GeoStatus; onSaved: () => void }) {
    const [enabled, setEnabled] = useState(status.enabled || !status.apiKeySet);
    const [provider, setProvider] = useState(status.provider);
    const [key, setKey] = useState("");
    const [daily, setDaily] = useState(status.dailyLimit);
    const [saving, setSaving] = useState(false);
    const [error, setError] = useState<string | null>(null);
    const p = status.providers.find(x => x.id === provider) || status.providers[0];
    const keptKey = status.apiKeySet && provider === status.provider;

    const save = async () => {
        setSaving(true);
        setError(null);
        try {
            await axios.post(`${host}/analytics/geoip?scaleguard=true`, { enabled, provider, dailyLimit: daily, ...(key.trim() ? { apiKey: key.trim() } : {}) }, { headers });
            setKey("");
            onSaved();
        } catch (e: any) { setError(errMsg(e, "Couldn't save the settings.")); } finally { setSaving(false); }
    };

    return (
        <Card title="IP location" icon={FiGlobe} className="mb-5"
            description="Looks up where client IPs are, using the service you choose. Private and local addresses are never sent, each public IP is looked up once and stored in the analytics database, and lookups stop at the daily limit.">
            <div className="grid gap-4 md:grid-cols-2">
                <ToggleRow id="geo-enabled" label="Locate client IPs" description="Covers every request ScaleGuard logs: routed traffic, recordings, replays and mirrored routes." checked={enabled} onChange={setEnabled} />
                <Field label="Service" htmlFor="geo-provider" hint={<a href={p.site} target="_blank" rel="noreferrer" className="inline-flex items-center gap-1 text-teal-600 hover:underline dark:text-teal-300">Get a key at {p.site.replace(/^https?:\/\/(www\.)?/, "")} <FiExternalLink /></a>}>
                    <select id="geo-provider" className={inputCls} value={provider}
                        onChange={e => { const n = status.providers.find(x => x.id === e.target.value)!; setProvider(n.id); setDaily(n.defaultDailyLimit); setKey(""); }}>
                        {status.providers.map(x => <option key={x.id} value={x.id}>{x.label}{x.keyRequired ? "" : " (works without a key)"}</option>)}
                    </select>
                </Field>
                <Field label={p.keyHint} htmlFor="geo-key" hint={keptKey ? `A key ending ${status.apiKeyHint} is saved. Leave blank to keep it.` : p.keyRequired ? "Required." : "Optional."}>
                    <input id="geo-key" type="password" autoComplete="off" className={`${inputCls} font-mono`} value={key} onChange={e => setKey(e.target.value)}
                        placeholder={keptKey ? `Saved (${status.apiKeyHint})` : p.keyHint} />
                </Field>
                <Field label="Daily lookup limit" htmlFor="geo-daily" hint="0 = no limit. Matches your plan's daily allowance; lookups resume the next day (UTC).">
                    <input id="geo-daily" type="number" min={0} className={inputCls} value={daily} onChange={e => setDaily(Math.max(0, Number(e.target.value) || 0))} />
                </Field>
            </div>
            {error && <p className="mt-3 text-[13px] text-rose-600 dark:text-rose-300">{error}</p>}
            <div className="mt-4 flex items-center justify-end gap-3">
                {status.enabled && <span className="text-[12px] text-slate-500">{fmt(status.located)} IPs stored · {fmt(status.lookupsSinceStart)} lookups since restart</span>}
                <button type="button" className={primary} disabled={saving} onClick={save}>{saving ? "Saving…" : "Save"}</button>
            </div>
        </Card>
    );
}
