import { useCallback, useEffect, useMemo, useState } from "react";
import axios from "axios";
import { useToast } from "@chakra-ui/react";
import { Link, useSearchParams } from "react-router-dom";
import { FiAlertTriangle, FiArrowLeft, FiDatabase, FiExternalLink, FiGithub, FiLayout, FiLink, FiPlus, FiRefreshCw, FiRotateCcw, FiSettings, FiTrash2, FiUploadCloud } from "react-icons/fi";
import { useAuth } from "../../contexts/AuthContext";
import { Card, Field, PageHeader, Pill, SaveBar, Segmented, ToggleRow, ago, fmt, inputCls } from "../../components/ui/controls";
import { Ask, Confirm } from "../protection/blocking";

interface Deploy { id: string; sha: string; message: string; status: string; error?: string; at: number; doneAt: number; runUrl?: string; files: number; bytes: number }
interface Settings { name: string; repo: string; branch: string; rootDir: string; build: boolean; installCommand: string; buildCommand: string; outputDir: string; spa: boolean; storage: "local" | "s3" }
interface Site extends Settings { id: string; live?: string; error?: string; deploys: Deploy[]; routes: { sourceId: string; name: string; scheme: string; host: string; port: string; path: string }[] }
interface S3 { configured: boolean; endpoint?: string; region?: string; bucket?: string; prefix?: string; accessKey?: string }
interface Overview { github: { connected: boolean; owner?: string; url?: string; webhook?: boolean }; s3: S3; clustered: boolean; domain: string | null; sites: Site[] }
interface Repo { name: string; branch: string; private: boolean }

const NEW: Settings = { name: "", repo: "", branch: "main", rootDir: "", build: false, installCommand: "", buildCommand: "", outputDir: "", spa: false, storage: "local" };
const SETTING_KEYS = Object.keys(NEW) as (keyof Settings)[];
const pick = (s: Settings): Settings => SETTING_KEYS.reduce((o, k) => ({ ...o, [k]: s[k] ?? NEW[k] }), {} as Settings);
const STATUS: Record<string, { tone: "good" | "bad" | "warn" | "muted" | "info"; label: string }> = {
    building: { tone: "info", label: "Building" }, publishing: { tone: "info", label: "Publishing" }, ready: { tone: "muted", label: "Ready" },
    failed: { tone: "bad", label: "Failed" }, superseded: { tone: "muted", label: "Skipped" },
};
const errText = (e: any, fb: string) => e?.response?.data?.message || fb;
const size = (b: number) => b < 1024 * 1024 ? `${Math.max(1, Math.round(b / 1024))} KB` : `${(b / 1024 / 1024).toFixed(1)} MB`;
const urlOf = (r: Site["routes"][0]) => {
    const https = r.scheme === "https", std = r.port === (https ? "443" : "80") || r.host.includes(":");
    return `${https ? "https" : "http"}://${r.host}${std ? "" : ":" + r.port}${r.path || "/"}`;
};
const primary = "inline-flex h-10 items-center gap-2 rounded-xl bg-gradient-to-r from-teal-400 to-cyan-400 px-4 text-[13px] font-semibold text-slate-950 hover:brightness-110 disabled:opacity-50";
const secondary = "inline-flex h-10 items-center gap-2 rounded-xl border border-slate-200 px-4 text-[13px] font-semibold text-slate-700 hover:bg-slate-100 disabled:opacity-50 dark:border-white/10 dark:text-slate-200 dark:hover:bg-white/5";
const small = "inline-flex items-center gap-1.5 text-[12.5px] font-semibold text-slate-500 hover:text-teal-600 dark:hover:text-teal-300";
const note = "rounded-xl border border-amber-500/30 bg-amber-500/10 p-3.5 text-[12.5px] leading-relaxed text-amber-800 dark:text-amber-200";
const STATE_KEY = "sg-github-state";
const randomHex = () => Array.from(window.crypto.getRandomValues(new Uint8Array(16))).map(b => b.toString(16).padStart(2, "0")).join("");
const subdomainOf = (name: string) => name.toLowerCase().replace(/[^a-z0-9]+/g, "-").slice(0, 63).replace(/^-+|-+$/g, "");
const PART = 4 * 1024 * 1024;     // the admin API takes 10 MB bodies; base64 adds a third

/** Sends a zip in parts; the last one publishes it. */
async function upload(api: Api, siteId: string, file: File, progress: (percent: number) => void) {
    const uploadId = randomHex();
    for (let offset = 0; offset < file.size; offset += PART) {
        const last = offset + PART >= file.size;
        const data = await new Promise<string>((ok, no) => {
            const r = new FileReader();
            r.onload = () => ok(String(r.result).split(",")[1]);
            r.onerror = () => no(r.error);
            r.readAsDataURL(file.slice(offset, offset + PART));
        });
        await api("post", `/${siteId}/upload`, { uploadId, offset, data, ...(last ? { name: file.name } : {}) });
        progress(Math.round(Math.min(100, (offset + PART) / file.size * 100)));
    }
}

export default function Sites() {
    const { auth } = useAuth() as any;
    const toast = useToast();
    const headers = useMemo(() => ({ Authorization: auth.data.token }), [auth]);
    const host = auth.data.host;
    const [params, setParams] = useSearchParams();
    const id = params.get("id");
    const creating = params.get("new") === "1";
    const [data, setData] = useState<Overview | null>(null);
    const [ask, setAsk] = useState<Ask | null>(null);
    const [org, setOrg] = useState("");
    const [connecting, setConnecting] = useState(false);
    const [showS3, setShowS3] = useState(false);

    const api = useCallback((method: string, path: string, body?: any) =>
        axios.request({ method, url: `${host}/sites${path}?scaleguard=true`, data: body, headers }).then(r => r.data), [host, headers]);
    const load = useCallback(() => api("get", "").then(setData), [api]);
    const fail = (e: any, fb: string) => toast({ title: errText(e, fb), status: "error", duration: 9000, isClosable: true });

    useEffect(() => { load().catch(e => fail(e, "Couldn't load sites")); }, []);
    const working = !!data?.sites.some(s => (s.build && !s.deploys.length) || s.deploys.some(d => d.status === "building" || d.status === "publishing"));
    useEffect(() => {
        const t = setInterval(() => { load().catch(() => { }); }, working ? 4000 : 15000);
        return () => clearInterval(t);
    }, [load, working]);

    // GitHub sends the browser back here: first with a one-time code for the new app, then after the app was given repositories
    useEffect(() => {
        const code = params.get("code");
        if (code) {
            const expected = window.sessionStorage.getItem(STATE_KEY);
            window.sessionStorage.removeItem(STATE_KEY);
            setParams({}, { replace: true });
            if (!expected || expected !== params.get("state")) { toast({ title: "That GitHub link wasn't started from this page. Press Connect GitHub again.", status: "error" }); return; }
            setConnecting(true);
            api("post", "/github/connect", { code }).then(d => { window.location.href = d.github.url + "/installations/new"; })
                .catch(e => { setConnecting(false); fail(e, "Couldn't connect GitHub"); });
        } else if (params.get("installation_id")) {
            setParams({ new: "1" }, { replace: true });
            toast({ title: "GitHub is connected. Choose a repository.", status: "success" });
        }
    }, []);

    const connect = async () => {
        setConnecting(true);
        try {
            const r = await api("post", "/github/manifest", { returnUrl: window.location.origin + (process.env.PUBLIC_URL || "") + "/sites", apiUrl: host, org: org.trim() });
            const state = randomHex();
            window.sessionStorage.setItem(STATE_KEY, state);
            const f = document.createElement("form");      // GitHub takes the app's description as a form post
            f.method = "post";
            f.action = `${r.action}?state=${state}`;
            const i = document.createElement("input");
            i.type = "hidden"; i.name = "manifest"; i.value = JSON.stringify(r.manifest);
            f.appendChild(i);
            document.body.appendChild(f);
            f.submit();
        } catch (e) { setConnecting(false); fail(e, "Couldn't start the GitHub connection"); }
    };

    const disconnect = () => setAsk({
        title: "Disconnect GitHub?", action: "Disconnect", danger: true, icon: FiAlertTriangle,
        body: <>Sites stay online as they are, but new pushes won't be deployed until you connect again. The app also stays on GitHub; delete it there if you no longer need it.</>,
        run: async () => { try { setData(await api("delete", "/github")); } catch (e) { fail(e, "Couldn't disconnect"); } },
    });

    if (!data) return <div className="p-6 text-slate-500">Loading…</div>;
    const site = id ? data.sites.find(s => s.id === id) : undefined;

    return (
        <div className="mx-auto max-w-5xl pb-24">
            <PageHeader icon={FiLayout} eyebrow="Platform" title="Sites"
                description="Host websites with no backend to run. Upload a zip, or connect GitHub and every push goes live by itself."
                actions={!creating && !site && <button type="button" onClick={() => setParams({ new: "1" })} className={primary}><FiPlus /> New site</button>} />
            {ask && <Confirm ask={ask} onClose={() => setAsk(null)} />}
            {(creating || id) && <button type="button" onClick={() => setParams({})} className={`${small} mb-4`}><FiArrowLeft /> All sites</button>}

            {!data.github.connected && !creating && !site && (
                <Card title="Connect GitHub" icon={FiGithub} description="GitHub asks you to create a private app that belongs to you, then which repositories it may use. You do this once." className="mb-5">
                    <div className="flex flex-wrap items-end gap-3">
                        <button type="button" onClick={connect} disabled={connecting} className={primary}><FiGithub /> {connecting ? "Opening GitHub…" : "Connect GitHub"}</button>
                        <details className="text-[12.5px] text-slate-500">
                            <summary className="cursor-pointer select-none">The repositories belong to an organization</summary>
                            <div className="mt-2 w-64"><input aria-label="Organization name" value={org} onChange={e => setOrg(e.target.value)} placeholder="organization name" className={inputCls} /></div>
                        </details>
                    </div>
                    <p className="mt-4 text-[12px] leading-relaxed text-slate-500">The app may read and write code, because ScaleGuard adds a small workflow file to repositories that need a build. The build runs on GitHub, never on this server.</p>
                </Card>
            )}

            {creating ? <NewSite data={data} api={api} host={host} headers={headers} fail={fail} setUpS3={() => { setParams({}); setShowS3(true); }}
                done={s => { load().catch(() => { }); setParams({ id: s }); }} />
                : site ? <SiteDetail key={site.id} site={site} data={data} api={api} host={host} headers={headers} load={load} fail={fail} setAsk={setAsk} close={() => setParams({})} />
                    : id ? <p className="text-[13px] text-slate-500">This site no longer exists.</p> : (
                        <>
                            {(data.github.connected || data.sites.length > 0) && <Card title="Your sites" icon={FiLayout}>
                                {data.sites.length === 0 && <p className="text-[13px] text-slate-500">No sites yet. Press <b>New site</b> and upload a zip or choose a repository.</p>}
                                <div className="divide-y divide-slate-200 dark:divide-white/10">
                                    {data.sites.map(s => (
                                        <button key={s.id} type="button" onClick={() => setParams({ id: s.id })} className="flex w-full flex-wrap items-center justify-between gap-3 py-3 text-left">
                                            <span className="min-w-0">
                                                <span className="block truncate text-[14px] font-semibold text-slate-900 dark:text-white">{s.name}</span>
                                                <span className="block truncate text-[12px] text-slate-500">{s.routes[0] ? urlOf(s.routes[0]) : "No address yet"} · {s.repo ? `${s.repo} · ${s.branch}` : "Uploaded"}</span>
                                            </span>
                                            <span className="flex shrink-0 items-center gap-2"><SiteStatus site={s} /><Pill tone="muted">{s.storage === "s3" ? "S3" : "This server"}</Pill></span>
                                        </button>
                                    ))}
                                </div>
                            </Card>}
                            <div className="mt-5 grid gap-5 lg:grid-cols-2">
                                {data.github.connected && <Card title="GitHub" icon={FiGithub} right={<button type="button" onClick={disconnect} className={small}>Disconnect</button>}>
                                    <p className="text-[13px] text-slate-600 dark:text-slate-300">Connected to <b>{data.github.owner}</b>. {data.github.webhook ? "GitHub announces each push, and ScaleGuard also checks every minute." : "ScaleGuard checks for new pushes every minute."}</p>
                                    <a href={`${data.github.url}/installations/new`} target="_blank" rel="noreferrer" className={`${small} mt-3`}><FiExternalLink /> Choose repositories on GitHub</a>
                                </Card>}
                                <S3Card s3={data.s3} open={showS3} setOpen={setShowS3} api={api} setData={setData} fail={fail} />
                            </div>
                        </>
                    )}
        </div>
    );
}

function SiteStatus({ site }: { site: Site }) {
    const last = site.deploys[0];
    const busy = last && (last.status === "building" || last.status === "publishing");
    return (
        <>
            {busy ? <Pill tone="info">{STATUS[last.status].label}</Pill> : last?.status === "failed" ? <Pill tone="bad">Last deploy failed</Pill> : null}
            {site.error && <Pill tone="warn">Needs attention</Pill>}
            <Pill tone={site.live ? "good" : "muted"}>{site.live ? "Live" : busy ? "First deploy" : "Not live yet"}</Pill>
        </>
    );
}

/** Where the site comes from and how it is built; used for a new site and in its settings. */
function BuildFields({ d, set }: { d: Settings; set: (p: Partial<Settings>) => void }) {
    return (
        <div className="space-y-4">
            <ToggleRow id="site-build" label="Build the site first" checked={d.build} onChange={v => set({ build: v, ...(v && !d.buildCommand ? { installCommand: "npm install", buildCommand: "npm run build", outputDir: d.outputDir || "dist" } : {}) })}
                description="For React, Vue, Next.js and similar. GitHub Actions runs the build, and ScaleGuard adds the workflow file to your repository. Off: the files are published as they are." />
            {d.build && (
                <div className="grid gap-4 sm:grid-cols-2">
                    <Field label="Install command" htmlFor="site-install"><input id="site-install" value={d.installCommand} onChange={e => set({ installCommand: e.target.value })} className={`${inputCls} font-mono`} /></Field>
                    <Field label="Build command" htmlFor="site-buildcmd"><input id="site-buildcmd" value={d.buildCommand} onChange={e => set({ buildCommand: e.target.value })} className={`${inputCls} font-mono`} /></Field>
                </div>
            )}
            <div className="grid gap-4 sm:grid-cols-2">
                <Field label={d.build ? "Folder the build writes to" : "Folder to publish"} htmlFor="site-out" hint={d.build ? "Often dist, build or out." : "Empty publishes everything. Files starting with a dot never are."}>
                    <input id="site-out" value={d.outputDir} onChange={e => set({ outputDir: e.target.value })} className={`${inputCls} font-mono`} />
                </Field>
            </div>
            <SpaToggle d={d} set={set} />
        </div>
    );
}

function SpaToggle({ d, set }: { d: Settings; set: (p: Partial<Settings>) => void }) {
    return <ToggleRow id="site-spa" label="Single-page app" checked={d.spa} onChange={v => set({ spa: v })}
        description="Page addresses that aren't files open index.html, so the app's own router can show them." />;
}

type Api = (method: string, path: string, body?: any) => Promise<any>;

type NewSiteProps = { data: Overview; api: Api; host: string; headers: any; fail: (e: any, fb: string) => void; done: (id: string) => void; setUpS3: () => void };

function NewSite(p: NewSiteProps) {
    const [from, setFrom] = useState<"upload" | "github">(p.data.github.connected ? "github" : "upload");
    return (
        <Card title="New site" icon={FiPlus} right={p.data.github.connected && <Segmented id="site-from" size="sm" value={from} onChange={setFrom} options={[{ value: "upload", label: "Upload a zip" }, { value: "github", label: "From GitHub" }]} />}>
            {from === "github" ? <GitHubSite {...p} /> : <UploadedSite {...p} />}
        </Card>
    );
}

function StorageField({ d, set, data, setUpS3 }: { d: Settings; set: (p: Partial<Settings>) => void; data: Overview; setUpS3: () => void }) {
    return (
        <Field label="Keep the files" hint={d.storage === "s3" ? "Private bucket. Files are also cached here, so visitors don't wait for S3." : data.s3.configured ? "On this server's disk." : <button type="button" className="underline" onClick={setUpS3}>Set up S3 to keep them there instead</button>}>
            <div><Segmented id="site-storage" value={d.storage} onChange={v => set({ storage: v })} options={[{ value: "local", label: "This server" }, ...(data.s3.configured ? [{ value: "s3" as const, label: "S3" }] : [])]} /></div>
        </Field>
    );
}

const CLUSTER_NOTE = <p className={note}>This gateway is a cluster. Files kept on one server can't be served by the others, so choose S3.</p>;

function ZipPicker({ file, onPick, disabled }: { file: File | null; onPick: (f: File) => void; disabled?: boolean }) {
    return (
        <label className={`flex flex-col items-center justify-center gap-1 rounded-xl border-2 border-dashed border-slate-300 px-4 py-6 text-center text-[13px] text-slate-600 focus-within:border-teal-400 dark:border-white/15 dark:text-slate-300 ${disabled ? "opacity-60" : "cursor-pointer hover:border-teal-400/60"}`}
            onDragOver={e => e.preventDefault()} onDrop={e => { e.preventDefault(); const f = e.dataTransfer.files?.[0]; if (f && !disabled) onPick(f); }}>
            <FiUploadCloud className="text-[20px] text-teal-500" aria-hidden />
            <span className="font-semibold">{file ? `${file.name} (${size(file.size)})` : "Choose a zip"}</span>
            <span className="text-[12px] text-slate-500">or drop it here. It needs an index.html at the top.</span>
            <input type="file" aria-label="Zip of the site" accept=".zip,application/zip" disabled={disabled} className="sr-only" onChange={e => { const f = e.target.files?.[0]; e.target.value = ""; if (f) onPick(f); }} />
        </label>
    );
}

/** Says which DNS record is missing while names under the system hostname don't reach this server. */
function DomainNote({ domain, api }: { domain: string; api: Api }) {
    const [ready, setReady] = useState(true);
    useEffect(() => { api("get", "/domain").then(r => setReady(r.ready)).catch(() => { }); }, [api]);
    if (ready) return null;
    return <p className={note}>Addresses under {domain} don't reach this server yet. Where you manage its DNS, add one record: <b>CNAME</b>, name <b>*.{domain}</b>, value <b>{domain}</b>. You do this once, and it covers every site.</p>;
}

function UploadedSite({ data, api, fail, done, setUpS3 }: NewSiteProps) {
    const toast = useToast();
    const [d, setD] = useState<Settings>({ ...NEW, storage: data.s3.configured ? "s3" : "local" });
    const [sub, setSub] = useState<string | null>(null);       // null = follows the name
    const [file, setFile] = useState<File | null>(null);
    const [percent, setPercent] = useState<number | null>(null);
    const set = (p: Partial<Settings>) => setD(x => ({ ...x, ...p }));
    const subdomain = sub ?? subdomainOf(d.name);
    // the same address (or name, without one) again is a new version of that site, not a second site
    const existing = data.sites.find(s => !s.repo && (data.domain ? s.routes.some(r => r.host === `${subdomain.trim().toLowerCase()}.${data.domain}`) : s.name === d.name.trim()));
    const create = async () => {
        setPercent(0);
        let id = existing?.id || "";
        try {
            if (!id) id = (await api("post", "", { ...d, subdomain: data.domain ? subdomain : "" })).id;
            await upload(api, id, file!, setPercent);
            toast({ title: "Uploaded. Publishing now.", status: "success" });
            done(id);
        } catch (e) {
            fail(e, "Couldn't upload the site");
            if (id) done(id); else setPercent(null);      // the site exists: its page takes another zip
        }
    };
    return (
        <div className="space-y-5">
            <div className="grid gap-4 sm:grid-cols-2">
                <Field label="Name" htmlFor="site-name"><input id="site-name" value={d.name} onChange={e => set({ name: e.target.value })} placeholder="shop" className={inputCls} /></Field>
                {data.domain ? <Field label="Address" htmlFor="site-sub" hint="You can add your own domain later.">
                    <div className="flex items-center gap-2"><input id="site-sub" value={subdomain} onChange={e => setSub(e.target.value)} placeholder="shop" className={inputCls} /><span className="shrink-0 text-[13px] text-slate-500">.{data.domain}</span></div>
                </Field> : <Field label="Address"><p className="text-[13px] text-slate-500">Set the system hostname (System, top right) to get an address automatically. You can also add one after uploading.</p></Field>}
            </div>
            {data.domain && <DomainNote domain={data.domain} api={api} />}
            <ZipPicker file={file} disabled={percent !== null} onPick={f => { setFile(f); if (!d.name) set({ name: f.name.replace(/\.zip$/i, "") }); }} />
            {existing ? <p className={note}><b>{existing.name}</b> is already there. This zip becomes its new version at the same address, and you can roll back.</p> : <>
                <StorageField d={d} set={set} data={data} setUpS3={setUpS3} />
                {data.clustered && d.storage === "local" && CLUSTER_NOTE}
                <SpaToggle d={d} set={set} />
            </>}
            <button type="button" onClick={create} disabled={percent !== null || !file || !d.name.trim() || (!!data.domain && !subdomain)} className={primary}><FiUploadCloud /> {percent === null ? existing ? `Update ${existing.name}` : "Upload and publish" : `Uploading ${percent}%`}</button>
        </div>
    );
}

function GitHubSite({ data, api, host, headers, fail, done, setUpS3 }: NewSiteProps) {
    const toast = useToast();
    const [repos, setRepos] = useState<Repo[] | null>(null);
    const [d, setD] = useState<Settings>({ ...NEW, storage: data.s3.configured ? "s3" : "local" });
    const [address, setAddress] = useState("");
    const [found, setFound] = useState<{ framework: string; note?: string } | null>(null);
    const [looking, setLooking] = useState(false);
    const [saving, setSaving] = useState(false);
    const set = (p: Partial<Settings>) => setD(x => ({ ...x, ...p }));
    useEffect(() => { api("get", "/github/repos").then(r => setRepos(r.repos)).catch(e => { setRepos([]); fail(e, "Couldn't list your repositories"); }); }, []);

    const look = async (repo: string, branch: string, rootDir: string) => {
        setLooking(true); setFound(null);
        try {
            const { framework, note: n, ...settings } = await api("post", "/github/detect", { repo, branch, rootDir });
            set(settings);
            setFound({ framework, note: n });
        } catch (e) { fail(e, "Couldn't read the repository"); } finally { setLooking(false); }
    };
    const choose = (repo: string) => {
        const r = repos?.find(x => x.name === repo);
        set({ repo, ...(r ? { branch: r.branch, name: repo.split("/")[1] } : {}) });
        if (r) look(repo, r.branch, d.rootDir);
    };
    const create = async () => {
        let url = address.trim();
        if (url && !/^https?:\/\//.test(url)) url = "https://" + url;
        setSaving(true);
        try {
            const s: Site = await api("post", "", d);
            if (url) {
                try { await axios.post(`${host}/config/quickmapping?scaleguard=true`, { name: d.name, sourceURL: url, siteId: s.id }, { headers }); }
                catch (e) { fail(e, "The site was created, but its address couldn't be added. Add it on the site's page."); }
            }
            toast({ title: d.build ? "Site created. GitHub is building it." : "Site created. Publishing now.", status: "success" });
            done(s.id);
        } catch (e) { fail(e, "Couldn't create the site"); } finally { setSaving(false); }
    };

    return (
            <div className="space-y-5">
                <div className="grid gap-4 sm:grid-cols-2">
                    <Field label="Repository" htmlFor="site-repo" hint={repos && !repos.length ? <>No repositories yet. <a className="underline" target="_blank" rel="noreferrer" href={`${data.github.url}/installations/new`}>Choose them on GitHub</a>, then reload.</>
                        : <a className="underline" target="_blank" rel="noreferrer" href={`${data.github.url}/installations/new`}>Missing one? Give the app access to it.</a>}>
                        <select id="site-repo" value={d.repo} onChange={e => choose(e.target.value)} disabled={!repos} className={inputCls}>
                            <option value="">{repos ? "Choose a repository…" : "Loading repositories…"}</option>
                            {(repos || []).map(r => <option key={r.name} value={r.name}>{r.name}{r.private ? " (private)" : ""}</option>)}
                        </select>
                    </Field>
                    <Field label="Branch" htmlFor="site-branch" hint="Every push to it goes live."><input id="site-branch" value={d.branch} onChange={e => set({ branch: e.target.value })} className={inputCls} /></Field>
                    <Field label="Name" htmlFor="site-name"><input id="site-name" value={d.name} onChange={e => set({ name: e.target.value })} placeholder="shop" className={inputCls} /></Field>
                    <Field label="Address" htmlFor="site-address" hint="Point its DNS here first and the certificate is made for you. You can also add it later."><input id="site-address" value={address} onChange={e => setAddress(e.target.value)} placeholder="https://shop.example.com" className={inputCls} /></Field>
                    <Field label="Project folder" htmlFor="site-root" hint="Only if the site isn't at the top of the repository.">
                        <div className="flex gap-2">
                            <input id="site-root" value={d.rootDir} onChange={e => set({ rootDir: e.target.value })} placeholder="apps/web" className={`${inputCls} font-mono`} />
                            <button type="button" className={secondary} disabled={!d.repo || looking} onClick={() => look(d.repo, d.branch, d.rootDir)}>Detect</button>
                        </div>
                    </Field>
                    <StorageField d={d} set={set} data={data} setUpS3={setUpS3} />
                </div>
                {data.clustered && d.storage === "local" && CLUSTER_NOTE}
                {looking && <p className="text-[13px] text-slate-500">Looking at the repository…</p>}
                {found && <p className="text-[13px] text-slate-600 dark:text-slate-300">Detected: <b>{found.framework}</b>. Check the settings below.</p>}
                {found?.note && <p className={note}>{found.note}</p>}
                {d.repo && !looking && <BuildFields d={d} set={set} />}
                <button type="button" onClick={create} disabled={saving || looking || !d.repo || !d.name.trim()} className={primary}>{saving ? "Creating…" : "Deploy"}</button>
            </div>
    );
}

function SiteDetail({ site, data, api, host, headers, load, fail, setAsk, close }: {
    site: Site; data: Overview; api: Api; host: string; headers: any; load: () => Promise<void>; fail: (e: any, fb: string) => void; setAsk: (a: Ask) => void; close: () => void;
}) {
    const toast = useToast();
    const [edit, setEdit] = useState<Settings | null>(null);
    const [saving, setSaving] = useState(false);
    const [sources, setSources] = useState<any[]>([]);
    const [attachTo, setAttachTo] = useState("");
    const [address, setAddress] = useState("");
    const [percent, setPercent] = useState<number | null>(null);
    const suggested = data.domain && !site.routes.some(r => r.host.endsWith("." + data.domain)) ? subdomainOf(site.name) : "";
    const newVersion = async (f: File) => {
        setPercent(0);
        await act(() => upload(api, site.id, f, setPercent), "Uploaded. Publishing now.", "Couldn't upload the zip");
        setPercent(null);
    };
    useEffect(() => { axios.get(`${host}/config/sourcesystems?scaleguard=true`, { headers }).then(r => setSources(r.data.sourcesystems || [])).catch(() => { }); }, [host, headers]);
    const d = edit || pick(site);
    const set = (p: Partial<Settings>) => setEdit({ ...d, ...p });

    const act = async (work: () => Promise<any>, ok: string, bad: string) => {
        try { await work(); await load(); toast({ title: ok, status: "success", duration: 3000 }); } catch (e) { fail(e, bad); }
    };
    const save = async () => {
        setSaving(true);
        await act(async () => { await api("post", `/${site.id}`, d); setEdit(null); }, "Settings saved", "Couldn't save the settings");
        setSaving(false);
    };
    const addAddress = () => {
        const url = /^https?:\/\//.test(address.trim()) ? address.trim() : "https://" + address.trim();
        return act(async () => { await axios.post(`${host}/config/quickmapping?scaleguard=true`, { name: `${site.name}-${new URL(url).host}`, sourceURL: url, siteId: site.id }, { headers }); setAddress(""); },
            "Address added", "Couldn't add the address");
    };
    const remove = () => setAsk({
        title: `Delete ${site.name}?`, action: "Delete site", danger: true, icon: FiTrash2, busyLabel: "Deleting…",
        body: <>All its stored deploys are deleted{site.storage === "s3" ? " from S3 and this server" : ""}{site.build ? <>, and the ScaleGuard workflow file is removed from {site.repo}</> : null}. This can't be undone.{site.repo ? " Your code on GitHub stays." : ""}</>,
        run: async () => { try { await api("delete", `/${site.id}`); close(); await load(); } catch (e) { fail(e, "Couldn't delete the site"); } },
    });
    const rollBack = (p: Deploy) => setAsk({
        title: "Serve this version?", action: "Serve it", danger: false, icon: FiRotateCcw,
        body: <>Visitors get <b>{p.message || p.sha.slice(0, 7)}</b> right away. The next {site.repo ? "push" : "upload"} goes live as usual.</>,
        run: () => act(() => api("post", `/${site.id}/live`, { deployId: p.id }), "That version is live", "Couldn't switch"),
    });

    return (
        <div className="space-y-5">
            {site.error && <p className={note}><FiAlertTriangle className="mr-1.5 inline" />{site.error}</p>}
            <Card title={site.name} icon={FiLayout} description={site.repo ? `${site.repo} · ${site.branch}` : "Uploaded as a zip"} right={<span className="flex items-center gap-2"><SiteStatus site={site} /></span>}>
                <div className="space-y-2">
                    {site.routes.map(r => <p key={r.sourceId} className="flex items-center justify-between gap-3 text-[13.5px]">
                        <a href={urlOf(r)} target="_blank" rel="noreferrer" className="inline-flex min-w-0 items-center gap-1.5 truncate font-semibold text-teal-700 underline dark:text-teal-300">{urlOf(r)} <FiExternalLink /></a>
                        <Link to={`/managehost/sourcesystems/${r.sourceId}`} className={small}>Route settings</Link>
                    </p>)}
                    {!site.routes.length && <p className="text-[13px] text-slate-500">No address yet, so nobody can open this site.</p>}
                    {suggested && <button type="button" className={secondary} onClick={() => act(() => api("post", `/${site.id}/address`, { subdomain: suggested }), "Address added", "Couldn't add the address")}><FiPlus /> Use {suggested}.{data.domain}</button>}
                    {data.domain && <DomainNote domain={data.domain} api={api} />}
                </div>
                <div className="mt-5 grid gap-4 sm:grid-cols-2">
                    <Field label="Add an address" htmlFor="site-add">
                        <div className="flex gap-2"><input id="site-add" value={address} onChange={e => setAddress(e.target.value)} placeholder="https://shop.example.com" className={inputCls} />
                            <button type="button" onClick={addAddress} disabled={!address.trim()} className={secondary}>Add</button></div>
                    </Field>
                    <Field label="Or use an existing route" htmlFor="site-attach">
                        <div className="flex gap-2"><select id="site-attach" value={attachTo} onChange={e => setAttachTo(e.target.value)} className={inputCls}>
                            <option value="">Choose a route…</option>
                            {sources.filter(s => !site.routes.some(r => r.sourceId === s.id)).map(s => <option key={s.id} value={s.id}>{s.name || s.host} ({s.host}{s.basePath || ""})</option>)}
                        </select>
                            <button type="button" disabled={!attachTo} className={secondary} onClick={() => act(async () => { await api("post", `/${site.id}/attach`, { sourceId: attachTo }); setAttachTo(""); }, "The route now serves this site", "Couldn't use that route")}><FiLink /> Use</button></div>
                    </Field>
                </div>
            </Card>

            <Card title="Deploys" icon={FiRefreshCw} description="The last 10 good ones are kept."
                right={site.repo && data.github.connected && <button type="button" onClick={() => act(() => api("post", `/${site.id}/deploy`), site.build ? "Build requested on GitHub" : "Deploying again", "Couldn't deploy")} className={small}><FiRefreshCw /> Deploy again</button>}>
                {!site.repo && <div className="mb-4">{percent === null ? <ZipPicker file={null} onPick={newVersion} /> : <p role="status" className="text-[13px] text-slate-500">Uploading {percent}%</p>}</div>}
                {!site.deploys.length && <p className="text-[13px] text-slate-500">{!site.repo ? "Nothing uploaded yet." : site.build ? "Waiting for GitHub to start the first build…" : "Fetching the first version…"}</p>}
                <div className="divide-y divide-slate-200 dark:divide-white/10">
                    {site.deploys.map(p => (
                        <div key={p.id} className="flex flex-wrap items-center justify-between gap-3 py-3">
                            <div className="min-w-0">
                                <p className="truncate text-[13.5px] font-medium text-slate-900 dark:text-white">{p.sha && <span className="mr-2 font-mono text-[12px] text-slate-500">{p.sha.slice(0, 7)}</span>}{p.message}</p>
                                <p className="text-[12px] text-slate-500">{ago(p.at)}{p.files ? ` · ${fmt(p.files)} files, ${size(p.bytes)}` : ""}</p>
                                {p.error && <p className="mt-0.5 text-[12px] text-rose-600 dark:text-rose-300">{p.error}</p>}
                            </div>
                            <div className="flex shrink-0 items-center gap-3">
                                {p.runUrl && <a href={p.runUrl} target="_blank" rel="noreferrer" className={small}><FiExternalLink /> Build log</a>}
                                {p.id !== site.live && p.status === "ready" && <button type="button" onClick={() => rollBack(p)} className={small}><FiRotateCcw /> Roll back</button>}
                                {p.id === site.live ? <Pill tone="good">Live</Pill> : <Pill tone={STATUS[p.status]?.tone || "muted"}>{STATUS[p.status]?.label || p.status}</Pill>}
                            </div>
                        </div>
                    ))}
                </div>
            </Card>

            <Card title="Settings" icon={FiSettings} description={`Files are kept ${site.storage === "s3" ? "in S3" : "on this server"}. To move them, create the site again.`}
                right={<button type="button" onClick={remove} className="inline-flex items-center gap-1.5 text-[12.5px] font-semibold text-rose-600 dark:text-rose-300"><FiTrash2 /> Delete</button>}>
                <div className="mb-4 grid gap-4 sm:grid-cols-3">
                    <Field label="Name" htmlFor="site-name"><input id="site-name" value={d.name} onChange={e => set({ name: e.target.value })} className={inputCls} /></Field>
                    {site.repo && <>
                        <Field label="Branch" htmlFor="site-branch"><input id="site-branch" value={d.branch} onChange={e => set({ branch: e.target.value })} className={inputCls} /></Field>
                        <Field label="Project folder" htmlFor="site-root"><input id="site-root" value={d.rootDir} onChange={e => set({ rootDir: e.target.value })} className={`${inputCls} font-mono`} /></Field>
                    </>}
                </div>
                {site.repo ? <BuildFields d={d} set={set} /> : <SpaToggle d={d} set={set} />}
            </Card>
            <SaveBar dirty={!!edit && JSON.stringify(edit) !== JSON.stringify(pick(site))} saving={saving} onSave={save} onDiscard={() => setEdit(null)} />
        </div>
    );
}

function S3Card({ s3, open, setOpen, api, setData, fail }: { s3: S3; open: boolean; setOpen: (v: boolean) => void; api: Api; setData: (d: Overview) => void; fail: (e: any, fb: string) => void }) {
    const toast = useToast();
    const [f, setF] = useState({ endpoint: s3.endpoint || "", region: s3.region || "us-east-1", bucket: s3.bucket || "", prefix: s3.prefix || "", accessKey: s3.accessKey || "", secretKey: "" });
    const [saving, setSaving] = useState(false);
    const input = (k: keyof typeof f, label: string, placeholder: string, hint?: string) => (
        <Field label={label} htmlFor={`s3-${k}`} hint={hint}><input id={`s3-${k}`} type={k === "secretKey" ? "password" : "text"} autoComplete="off" value={f[k]} onChange={e => setF({ ...f, [k]: e.target.value })} placeholder={placeholder} className={inputCls} /></Field>
    );
    const save = async () => {
        setSaving(true);
        try { setData(await api("post", "/s3", f)); setF({ ...f, secretKey: "" }); setOpen(false); toast({ title: "S3 works and is saved", status: "success" }); }
        catch (e) { fail(e, "Couldn't use that bucket"); } finally { setSaving(false); }
    };
    return (
        <Card title="S3 storage" icon={FiDatabase} right={<button type="button" onClick={() => setOpen(!open)} className={small}>{open ? "Close" : s3.configured ? "Change" : "Set up"}</button>}>
            {!open && <p className="text-[13px] text-slate-600 dark:text-slate-300">{s3.configured ? <>New sites can keep their files in the bucket <b>{s3.bucket}</b>.</> : "Optional. Keep site files in Amazon S3, Cloudflare R2, MinIO or another S3-compatible service."}</p>}
            {open && <div className="space-y-4">
                {input("bucket", "Bucket", "my-sites", "It can stay private; visitors never talk to S3.")}
                {input("region", "Region", "us-east-1", "Use auto for Cloudflare R2.")}
                {input("endpoint", "Endpoint", "https://<account>.r2.cloudflarestorage.com", "Leave empty for Amazon S3.")}
                {input("prefix", "Folder in the bucket", "optional")}
                {input("accessKey", "Access key", "AKIA…")}
                {input("secretKey", "Secret key", s3.configured ? "saved; leave empty to keep it" : "")}
                <button type="button" onClick={save} disabled={saving} className={primary}>{saving ? "Testing the bucket…" : "Test and save"}</button>
            </div>}
        </Card>
    );
}
