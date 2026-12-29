import { useCallback, useEffect, useMemo, useState } from "react";
import axios from "axios";
import { Link } from "react-router-dom";
import { FiActivity, FiCheckCircle, FiCopy, FiDatabase, FiFolder, FiKey, FiLink, FiPlus, FiRefreshCw, FiShare2, FiSliders, FiTerminal, FiTrash2 } from "react-icons/fi";
import { useAuth } from "../../contexts/AuthContext";
import { Card, Field, PageHeader, Pill, ago, inputCls } from "../../components/ui/controls";
import { Ask, Confirm } from "../protection/blocking";
import { Switch, useToast } from "../../components/ui/kit";

interface Connection { id: string; name: string; type: "s3" | "sftp" | "ftp"; endpoint: string; region: string; bucket: string; accessKey: string; host: string; port: number; user: string; path: string; hostKey: string; tls: string; tlsVerify: boolean }
const where = (c: Connection) => c.type === "sftp" ? `SFTP ${c.user}@${c.host}:${c.port}${c.path ? " " + c.path : ""}` : c.type === "ftp" ? `${c.tls === "none" ? "FTP (unencrypted)" : "FTPS"} ${c.user}@${c.host}:${c.port}${c.path ? " " + c.path : ""}` : `${c.bucket} · ${c.endpoint || "AWS " + c.region} · key ${c.accessKey}`;
interface Share { name: string; connection: string; prefix: string }
interface PartnerKey { id: string; label: string; grants: Record<string, string[]>; expires: number; enabled: boolean; created: number; oauthClient: string; sftp: boolean; sshKeys: string[] }
interface Overview { connections: Connection[]; shares: Share[]; keys: PartnerKey[]; rights: string[]; endpoints: { sourceId: string; name: string; url: string; share?: string; app?: string }[]; key?: PartnerKey; secret?: string;
    routes?: { sourceId: string; name: string; host: string; target: string }[]; oauth?: { label: string; client_id: string; client_secret: string; token_path: string; otherApp: string[] };
    sftp?: { port: number; running: boolean; fingerprint: string | null }; oauthClients?: { clientid: string; name: string }[] }
type Sftp = NonNullable<Overview["sftp"]>;
type Clients = NonNullable<Overview["oauthClients"]>;
interface Activity { columns: string[]; rows: any[][] }
type Api = (method: "get" | "post" | "delete", path: string, body?: any) => Promise<any>;

const errText = (e: any, fb: string) => e?.response?.data?.message || fb;
const primary = "inline-flex h-10 items-center gap-2 rounded-xl bg-gradient-to-r from-teal-400 to-cyan-400 px-4 text-sm font-semibold text-slate-950 hover:brightness-110 disabled:opacity-50";
const small = "inline-flex items-center gap-1.5 text-xs font-semibold text-slate-500 hover:text-teal-600 disabled:opacity-50 dark:hover:text-teal-300";
const row = "flex flex-wrap items-center justify-between gap-x-4 gap-y-2 border-t border-slate-200/70 py-3 first:border-t-0 first:pt-0 dark:border-white/5";
const mono = "font-mono text-xs text-slate-600 dark:text-slate-300";
const empty = "text-xs text-slate-500 dark:text-slate-400";
const readable = (path: string) => { try { return decodeURIComponent(path); } catch { return path; } };
const size = (b: number) => b < 1024 ? `${b} B` : b < 1024 * 1024 ? `${Math.round(b / 1024)} KB` : `${(b / 1024 / 1024).toFixed(1)} MB`;

const EMPTY_CONN = { type: "s3", name: "", endpoint: "", region: "us-east-1", bucket: "", accessKey: "", secretKey: "", host: "", port: "", user: "", path: "", privateKey: "", hostKey: "", tls: "explicit", allowPlain: false, tlsVerify: true };

function ConnectionForm({ api, done }: { api: Api; done: (o: Overview) => void }) {
    const [d, setD] = useState(EMPTY_CONN);
    const [busy, setBusy] = useState(false);
    const toast = useToast();
    const set = (k: keyof typeof d) => (e: React.ChangeEvent<HTMLInputElement | HTMLSelectElement | HTMLTextAreaElement>) => setD({ ...d, [k]: e.target.value });
    const save = async () => {
        setBusy(true);
        try { done(await api("post", "/connections", { ...d, port: Number(d.port) || 0 })); setD({ ...EMPTY_CONN, type: d.type }); }
        catch (e) { toast({ title: errText(e, "Couldn't save the storage"), status: "error", duration: 9000, isClosable: true }); } finally { setBusy(false); }
    };
    const s3 = d.type === "s3", sftp = d.type === "sftp", ftp = d.type === "ftp";
    const ready = s3 ? d.bucket && d.accessKey && d.secretKey : d.host && d.user && (d.secretKey || (sftp && d.privateKey)) && (!ftp || d.tls !== "none" || d.allowPlain);
    return (
        <div className="mt-4 grid gap-3 sm:grid-cols-3">
            <Field label="Kind" htmlFor="ds-type">
                <select id="ds-type" className={inputCls} value={d.type} onChange={set("type")}>
                    <option value="s3">S3 bucket (AWS, R2, MinIO…)</option>
                    <option value="sftp">SFTP server (also for scp)</option>
                    <option value="ftp">FTP server</option>
                </select>
            </Field>
            {s3 ? <>
                <Field label="Bucket" htmlFor="ds-bucket"><input id="ds-bucket" className={inputCls} value={d.bucket} onChange={set("bucket")} placeholder="company-data" /></Field>
                <Field label="Region" htmlFor="ds-region"><input id="ds-region" className={inputCls} value={d.region} onChange={set("region")} /></Field>
                <Field label="Endpoint" htmlFor="ds-endpoint" hint="Empty for AWS. For R2, MinIO and others: https://host"><input id="ds-endpoint" className={inputCls} value={d.endpoint} onChange={set("endpoint")} placeholder="AWS" /></Field>
                <Field label="Access key" htmlFor="ds-ak"><input id="ds-ak" className={inputCls} value={d.accessKey} onChange={set("accessKey")} autoComplete="off" /></Field>
                <Field label="Secret key" htmlFor="ds-sk" hint="Stored encrypted. Never shown again."><input id="ds-sk" type="password" className={inputCls} value={d.secretKey} onChange={set("secretKey")} autoComplete="new-password" /></Field>
            </> : <>
                <Field label="Host" htmlFor="ds-host"><input id="ds-host" className={inputCls} value={d.host} onChange={set("host")} placeholder={sftp ? "sftp.partner.com" : "ftp.partner.com"} /></Field>
                <Field label="Port" htmlFor="ds-port"><input id="ds-port" className={inputCls} inputMode="numeric" value={d.port} onChange={set("port")} placeholder={sftp ? "22" : "21"} /></Field>
                <Field label="Login name" htmlFor="ds-user"><input id="ds-user" className={inputCls} value={d.user} onChange={set("user")} autoComplete="off" /></Field>
                <Field label="Password" htmlFor="ds-pw" hint="Stored encrypted. Never shown again."><input id="ds-pw" type="password" className={inputCls} value={d.secretKey} onChange={set("secretKey")} autoComplete="new-password" /></Field>
                <Field label="Folder on the server" htmlFor="ds-path" hint="Empty = where the login lands."><input id="ds-path" className={inputCls} value={d.path} onChange={set("path")} placeholder="/data/exchange" /></Field>
                {sftp && <>
                    <div className="sm:col-span-2"><Field label="Private key (instead of, or with, the password)" htmlFor="ds-pk" hint="Unencrypted ECDSA or RSA key. Stored encrypted."><textarea id="ds-pk" className={`${inputCls} h-20 py-2 font-mono text-xs`} value={d.privateKey} onChange={set("privateKey")} placeholder="-----BEGIN OPENSSH PRIVATE KEY-----" /></Field></div>
                    <Field label="Host key" htmlFor="ds-hk" hint="Empty: read from the server now and shown here to compare. Later a different key is refused."><input id="ds-hk" className={inputCls} value={d.hostKey} onChange={set("hostKey")} placeholder="SHA256:…" /></Field>
                </>}
                {ftp && <>
                    <Field label="Encryption" htmlFor="ds-tls">
                        <select id="ds-tls" className={inputCls} value={d.tls} onChange={set("tls")}>
                            <option value="explicit">FTPS (explicit TLS, usual)</option>
                            <option value="implicit">FTPS (implicit TLS)</option>
                            <option value="none">None (plain FTP)</option>
                        </select>
                    </Field>
                    {d.tls === "none"
                        ? <label className="flex items-start gap-2 pt-6 text-xs text-amber-700 dark:text-amber-300"><input type="checkbox" className="mt-0.5" checked={d.allowPlain} onChange={e => setD({ ...d, allowPlain: e.target.checked })} /> I understand the password and the files travel unencrypted between ScaleGuard and this server.</label>
                        : <label className="flex items-start gap-2 pt-6 text-xs text-slate-600 dark:text-slate-300"><input type="checkbox" className="mt-0.5" checked={d.tlsVerify} onChange={e => setD({ ...d, tlsVerify: e.target.checked })} /> The server's certificate must be valid for its name (leave on).</label>}
                </>}
            </>}
            <div className="flex items-start pt-6"><button className={primary} disabled={busy || !ready} onClick={save}><FiPlus /> Add storage</button></div>
        </div>
    );
}

function ShareForm({ api, connections, done }: { api: Api; connections: Connection[]; done: () => void }) {
    const [d, setD] = useState({ name: "", connection: "", prefix: "" });
    const [busy, setBusy] = useState(false);
    const toast = useToast();
    const connection = d.connection || connections[0]?.id || "";
    const save = async () => {
        setBusy(true);
        try { await api("post", "/shares", { ...d, connection }); setD({ name: "", connection: "", prefix: "" }); done(); }
        catch (e) { toast({ title: errText(e, "Couldn't save the share"), status: "error" }); } finally { setBusy(false); }
    };
    return (
        <div className="mt-4 grid gap-3 sm:grid-cols-4">
            <Field label="Name partners see" htmlFor="ds-share" hint="They use it as the bucket name."><input id="ds-share" className={inputCls} value={d.name} onChange={e => setD({ ...d, name: e.target.value.toLowerCase() })} placeholder="acme-inbox" /></Field>
            <Field label="Storage" htmlFor="ds-conn">
                <select id="ds-conn" className={inputCls} value={connection} onChange={e => setD({ ...d, connection: e.target.value })}>
                    {connections.map(c => <option key={c.id} value={c.id}>{c.name}</option>)}
                </select>
            </Field>
            <Field label="Folder" htmlFor="ds-prefix" hint="Partners see only what is inside. Empty = everything in the storage."><input id="ds-prefix" className={inputCls} value={d.prefix} onChange={e => setD({ ...d, prefix: e.target.value })} placeholder="partners/acme" /></Field>
            <div className="flex items-start pt-6"><button className={primary} disabled={busy || !d.name || !connection} onClick={save}><FiPlus /> Add share</button></div>
        </div>
    );
}

function KeyForm({ api, shares, rights, created }: { api: Api; shares: Share[]; rights: string[]; created: (o: Overview) => void }) {
    const [label, setLabel] = useState("");
    const [until, setUntil] = useState("");
    const [grants, setGrants] = useState<Record<string, string[]>>({});
    const [busy, setBusy] = useState(false);
    const toast = useToast();
    const toggle = (share: string, right: string) => {
        const have = grants[share] || [];
        setGrants({ ...grants, [share]: have.includes(right) ? have.filter(r => r !== right) : [...have, right] });
    };
    const any = Object.values(grants).some(g => g.length);
    const save = async () => {
        setBusy(true);
        try {
            const o = await api("post", "/keys", { label, grants, expires: until ? new Date(until + "T23:59:59").getTime() : 0 });
            setLabel(""); setUntil(""); setGrants({});
            created(o);
        } catch (e) { toast({ title: errText(e, "Couldn't create the key"), status: "error" }); } finally { setBusy(false); }
    };
    return (
        <div className="mt-4 space-y-3">
            <div className="grid gap-3 sm:grid-cols-4">
                <Field label="Partner" htmlFor="ds-label"><input id="ds-label" className={inputCls} value={label} onChange={e => setLabel(e.target.value)} placeholder="Acme Ltd" /></Field>
                <Field label="Valid until" htmlFor="ds-until" hint="Empty = until you switch it off."><input id="ds-until" type="date" className={inputCls} value={until} onChange={e => setUntil(e.target.value)} /></Field>
            </div>
            <div className="space-y-2">
                {shares.map(s => (
                    <div key={s.name} className="flex flex-wrap items-center gap-x-4 gap-y-1 text-sm">
                        <span className={`${mono} w-40 truncate`}>{s.name}</span>
                        {rights.map(r => (
                            <label key={r} className="inline-flex items-center gap-1.5 text-xs text-slate-600 dark:text-slate-300">
                                <input type="checkbox" checked={(grants[s.name] || []).includes(r)} onChange={() => toggle(s.name, r)} /> {r}
                            </label>
                        ))}
                    </div>
                ))}
            </div>
            <button className={primary} disabled={busy || !label.trim() || !any} onClick={save}><FiKey /> Create key</button>
        </div>
    );
}

/** The other ways a partner may sign in besides the S3 key: SFTP/SCP and a ScaleGuard OAuth client. */
function KeyAccess({ api, k, clients, sftpOn, saved }: { api: Api; k: PartnerKey; clients: Clients; sftpOn: boolean; saved: (o: Overview) => void }) {
    const [sftp, setSftp] = useState(k.sftp);
    const [sshKeys, setSshKeys] = useState((k.sshKeys || []).join("\n"));
    const [oauthClient, setOauthClient] = useState(k.oauthClient || "");
    const [busy, setBusy] = useState(false);
    const toast = useToast();
    const save = async () => {
        setBusy(true);
        try { saved(await api("post", `/keys/${k.id}`, { sftp, sshKeys: sshKeys.split("\n").map(l => l.trim()).filter(Boolean), oauthClient })); toast({ title: "Saved", status: "success" }); }
        catch (e) { toast({ title: errText(e, "Couldn't save"), status: "error", duration: 9000, isClosable: true }); } finally { setBusy(false); }
    };
    return (
        <div className="mb-3 w-full space-y-3 rounded-xl border border-slate-200 p-4 dark:border-white/10">
            <label className="flex items-center gap-3 text-sm text-slate-800 dark:text-slate-200">
                <Switch aria-label="SFTP and SCP" checked={sftp} onChange={() => setSftp(!sftp)} /> May use SFTP and SCP
                {sftp && !sftpOn && <span className={empty}>(the SFTP listener is off: set its port above)</span>}
            </label>
            {sftp && (
                <Field label="SSH public keys" htmlFor={`ssh-${k.id}`} hint={<>One per line (ECDSA or RSA). Without a key the partner signs in with user name <b>{k.id}</b> and the secret key as password.</>}>
                    <textarea id={`ssh-${k.id}`} className={`${inputCls} h-20 py-2 font-mono text-xs`} value={sshKeys} onChange={e => setSshKeys(e.target.value)} placeholder="ecdsa-sha2-nistp256 AAAA… partner@laptop" />
                </Field>
            )}
            <Field label="OAuth client" htmlFor={`oc-${k.id}`} hint="Lets that ScaleGuard OAuth client use this access with a token (and, with SFTP on, with its client id and secret). The address's route must ask for the client's app under Sign-in.">
                <select id={`oc-${k.id}`} className={`${inputCls} max-w-sm`} value={oauthClient} onChange={e => setOauthClient(e.target.value)}>
                    <option value="">None</option>
                    {clients.map(c => <option key={c.clientid} value={c.clientid}>{c.name} ({c.clientid})</option>)}
                </select>
            </Field>
            <div className="flex flex-wrap items-center gap-4">
                <button className={primary} disabled={busy} onClick={save}>Save</button>
                <button className={small} disabled={busy} onClick={async () => {
                    setBusy(true);
                    try { const o: Overview = await api("post", `/keys/${k.id}/oauth`); setOauthClient(o.oauth?.client_id || ""); saved(o); }
                    catch (e) { toast({ title: errText(e, "Couldn't create the credentials"), status: "error", duration: 9000, isClosable: true }); } finally { setBusy(false); }
                }}><FiKey /> {k.oauthClient ? "New OAuth secret" : "Create OAuth credentials"}</button>
                <span className={empty}>One step: makes the OAuth client, links it here and sets the addresses to accept its tokens.</span>
            </div>
        </div>
    );
}

/** Shown once, right after OAuth credentials were made: the secret can't be read again. */
function NewOAuth({ o, endpoint, share, onClose }: { o: NonNullable<Overview["oauth"]>; endpoint: string; share: string; onClose: () => void }) {
    const toast = useToast();
    const text = `Client id:     ${o.client_id}\nClient secret: ${o.client_secret}\nToken URL:     ${endpoint}${o.token_path}\n\n`
        + `curl -u ${o.client_id}:${o.client_secret} -d grant_type=client_credentials ${endpoint}${o.token_path}\n`
        + `curl -H "Authorization: Bearer TOKEN" ${endpoint}/${share}`;
    return (
        <div className="mb-4 rounded-xl border border-teal-500/40 bg-teal-500/10 p-4">
            <div className="mb-2 flex items-center gap-2 text-sm font-semibold text-slate-900 dark:text-white"><FiCheckCircle className="text-teal-500" /> OAuth credentials for {o.label}. Copy them now: the secret is not shown again.</div>
            <pre className="overflow-x-auto rounded-lg bg-slate-950/90 p-3 font-mono text-xs leading-relaxed text-slate-100">{text}</pre>
            {o.otherApp?.length > 0 && <p className="mt-2 text-xs text-amber-700 dark:text-amber-300">These addresses ask for another app's tokens and were left as they are: {o.otherApp.join(", ")}</p>}
            <div className="mt-3 flex gap-4">
                <button className={small} onClick={() => navigator.clipboard.writeText(text).then(() => toast({ title: "Copied", status: "success" }))}><FiCopy /> Copy</button>
                <button className={small} onClick={onClose}>I've saved it</button>
            </div>
        </div>
    );
}

function SftpCard({ api, sftp, saved }: { api: Api; sftp: Sftp; saved: (o: Overview) => void }) {
    const [port, setPort] = useState(sftp.port ? String(sftp.port) : "");
    const [busy, setBusy] = useState(false);
    const toast = useToast();
    const save = async (value: number) => {
        setBusy(true);
        try { saved(await api("post", "/settings", { sftpPort: value })); if (!value) setPort(""); }
        catch (e) { toast({ title: errText(e, "Couldn't save"), status: "error" }); } finally { setBusy(false); }
    };
    return (
        <Card title="SFTP and SCP" icon={FiTerminal} description="Optional. Partners you allow below reach the same shares as folders with any SFTP or SCP program. File transfer only: no shell, no commands, no port forwarding."
            right={sftp.port ? <Pill tone={sftp.running ? "good" : "bad"}>{sftp.running ? `On, port ${sftp.port}` : "Could not start"}</Pill> : <Pill tone="muted">Off</Pill>}>
            <div className="flex flex-wrap items-end gap-3">
                <Field label="Port" htmlFor="ds-sftp-port"><input id="ds-sftp-port" className={`${inputCls} w-32`} inputMode="numeric" value={port} onChange={e => setPort(e.target.value.replace(/\D/g, ""))} placeholder="2022" /></Field>
                <button className={primary} disabled={busy || !port} onClick={() => save(Number(port))}>{sftp.port ? "Change port" : "Switch on"}</button>
                {sftp.port > 0 && <button className={small} disabled={busy} onClick={() => save(0)}>Switch off</button>}
            </div>
            {sftp.port > 0 && !sftp.running && <p className="mt-3 text-xs text-rose-500">The port could not be opened. Another program may be using it (2222 is ScaleGuard's tunnel port).</p>}
            {sftp.fingerprint && <p className={`${empty} mt-3`}>Host key, for partners to compare on first connect: <span className={mono}>{sftp.fingerprint}</span></p>}
            <p className={`${empty} mt-2`}>Open this port in your firewall for the partners' addresses only. After 5 wrong passwords an address is refused for 15 minutes.</p>
        </Card>
    );
}

/** Shown once, right after a key is created: the secret can't be read again. */
function NewKey({ o, endpoint, onClose }: { o: Overview; endpoint: string; onClose: () => void }) {
    const toast = useToast();
    const share = Object.keys(o.key!.grants)[0] || "share";
    const text = `Endpoint:   ${endpoint}\nBucket:     ${Object.keys(o.key!.grants).join(", ")}\nAccess key: ${o.key!.id}\nSecret key: ${o.secret}\n\naws s3 ls s3://${share}/ --endpoint-url ${endpoint}\ncurl -u ${o.key!.id}:${o.secret} ${endpoint}/${share}/`;
    return (
        <div className="mb-4 rounded-xl border border-teal-500/40 bg-teal-500/10 p-4">
            <div className="mb-2 flex items-center gap-2 text-sm font-semibold text-slate-900 dark:text-white"><FiCheckCircle className="text-teal-500" /> Key for {o.key!.label} created. Copy it now: the secret is not shown again.</div>
            <pre className="overflow-x-auto rounded-lg bg-slate-950/90 p-3 font-mono text-xs leading-relaxed text-slate-100">{text}</pre>
            <div className="mt-3 flex gap-4">
                <button className={small} onClick={() => navigator.clipboard.writeText(text).then(() => toast({ title: "Copied", status: "success" }))}><FiCopy /> Copy</button>
                <button className={small} onClick={onClose}>I've saved it</button>
            </div>
        </div>
    );
}

export default function DataSharing() {
    const { auth } = useAuth() as any;
    const toast = useToast();
    const headers = useMemo(() => ({ Authorization: auth.data.token }), [auth]);
    const host = auth.data.host;
    const [data, setData] = useState<Overview | null>(null);
    const [fresh, setFresh] = useState<Overview | null>(null);
    const [ask, setAsk] = useState<Ask | null>(null);
    const [address, setAddress] = useState("");
    const [activity, setActivity] = useState<Activity | null>(null);
    const [filter, setFilter] = useState("");
    const [editing, setEditing] = useState("");
    const [serves, setServes] = useState("");
    const [existing, setExisting] = useState("");

    const api: Api = useCallback(async (method, path, body) =>
        (await axios({ method, url: `${host}/s3proxy${path}?scaleguard=true`, data: body, headers })).data, [host, headers]);
    const fail = (e: any, fb: string) => toast({ title: errText(e, fb), status: "error", duration: 9000, isClosable: true });
    const load = useCallback(() => api("get", "").then(setData).catch(() => {}), [api]);
    const loadActivity = useCallback(() => axios.get(`${host}/s3proxy/activity?scaleguard=true${filter ? "&key=" + filter : ""}`, { headers })
        .then(r => setActivity(r.data)).catch(() => setActivity({ columns: [], rows: [] })), [host, headers, filter]);
    useEffect(() => { load(); }, [load]);
    useEffect(() => { loadActivity(); }, [loadActivity]);

    if (!data) return null;
    data.connections ||= []; data.shares ||= []; data.keys ||= []; data.endpoints ||= []; data.rights ||= ["read", "write", "list", "delete"];
    const endpoint = data.endpoints[0]?.url || "https://files.example.com";
    const connection = (id: string) => data.connections.find(c => c.id === id);
    const remove = (what: string, path: string, body: React.ReactNode) => setAsk({
        title: `Delete ${what}?`, action: "Delete", danger: true, icon: FiTrash2, busyLabel: "Deleting…", body,
        run: async () => { try { setData(await api("delete", path)); setAsk(null); } catch (e) { fail(e, "Couldn't delete it"); } },
    });
    const addAddress = async () => {
        const url = /^https?:\/\//.test(address.trim()) ? address.trim() : "https://" + address.trim();
        try {
            await axios.post(`${host}/config/quickmapping?scaleguard=true`, { name: `storage-${serves || "all"}-${new URL(url).host}`, sourceURL: url, s3proxy: true, ...(serves ? { share: serves } : {}) }, { headers });
            setAddress(""); await load(); toast({ title: "Address added", status: "success" });
        } catch (e) { fail(e, "Couldn't add the address"); }
    };
    const attach = () => setAsk({
        title: "Use this route for the storage?", action: "Use route", danger: false, icon: FiLink,
        body: <>The route <b>{data.routes?.find(r => r.sourceId === existing)?.host}</b> stops sending requests to {data.routes?.find(r => r.sourceId === existing)?.target || "its current target"} and serves {serves ? <>the share <b>{serves}</b></> : "all shares"} instead. Its certificate, rate limit, firewall, IP lists and sign-in settings stay as they are.</>,
        run: async () => { try { setData(await api("post", "/attach", { sourceId: existing, share: serves })); setExisting(""); setAsk(null); } catch (e) { fail(e, "Couldn't use the route"); } },
    });
    const test = async (name: string) => {
        try { await api("post", `/shares/${name}/test`); toast({ title: `${name}: the real bucket answers`, status: "success" }); }
        catch (e) { fail(e, "The test failed"); }
    };
    const switchKey = async (k: PartnerKey) => { try { setData(await api("post", `/keys/${k.id}`, { enabled: !k.enabled })); } catch (e) { fail(e, "Couldn't change the key"); } };
    const col = (name: string) => activity ? activity.columns.indexOf(name) : -1;

    return (
        <div>
            <PageHeader icon={FiShare2} eyebrow="Platform" title="Storage Manager"
                description="One way to reach files wherever they are: S3 buckets, SFTP and FTP servers, behind routes of this gateway. Their logins never leave this server." />
            <div className="space-y-4">
                <Card title="Routes" icon={FiLink} description="A route of this gateway whose target is the storage. Everything a route offers applies: certificate, rate limit, firewall, IP lists, sign-in, analytics. A route serves all shares (as /share/…, also for S3 tools) or one share at its root.">
                    {data.endpoints.map(e => (
                        <div key={e.sourceId} className={row}>
                            <div className="min-w-0">
                                <span className={mono}>{e.url}</span>
                                <div className={empty}>{e.share ? <>serves the share <b>{e.share}</b> at /</> : "serves all shares at /{share}/"}{e.app ? " · asks for OAuth tokens (keys work too)" : ""}</div>
                            </div>
                            <Link className={small} to={`/managehost/sourcesystems/${e.sourceId}`}>Open route</Link>
                        </div>
                    ))}
                    <div className="mt-3 flex flex-wrap items-end gap-3">
                        <Field label="Serves" htmlFor="ds-serves">
                            <select id="ds-serves" className={`${inputCls} w-48`} value={serves} onChange={e => setServes(e.target.value)}>
                                <option value="">All shares</option>
                                {data.shares.map(x => <option key={x.name} value={x.name}>{x.name}</option>)}
                            </select>
                        </Field>
                        <Field label="New address" htmlFor="ds-address"><input id="ds-address" className={`${inputCls} w-64`} value={address} onChange={e => setAddress(e.target.value)} placeholder="files.yourcompany.com" /></Field>
                        <button className={primary} disabled={!address.trim()} onClick={addAddress}><FiPlus /> Create route</button>
                        {!!data.routes?.length && <>
                            <Field label="or an existing route" htmlFor="ds-existing">
                                <select id="ds-existing" className={`${inputCls} w-64`} value={existing} onChange={e => setExisting(e.target.value)}>
                                    <option value="">Choose a route</option>
                                    {data.routes.map(r => <option key={r.sourceId} value={r.sourceId}>{r.host} ({r.name})</option>)}
                                </select>
                            </Field>
                            <button className={small + " h-10"} disabled={!existing} onClick={attach}><FiLink /> Use this route</button>
                        </>}
                    </div>
                </Card>

                {/* a server older than this page doesn't know SFTP or sign-in options: leave them out rather than fail */}
                {data.sftp && <SftpCard api={api} sftp={data.sftp} saved={setData} />}

                <Card title="Storages" icon={FiDatabase} description="Where the files really are: S3 buckets, SFTP servers and FTP servers, with the login ScaleGuard uses for each. Give that login only the rights partners should ever have.">
                    {data.connections.length === 0 && <p className={empty}>No storage yet.</p>}
                    {data.connections.map(c => (
                        <div key={c.id} className={row}>
                            <div className="min-w-0">
                                <div className="text-sm font-medium text-slate-900 dark:text-white">{c.name}</div>
                                <div className={mono}>{where(c)}</div>
                                {c.type === "sftp" && c.hostKey && <div className={empty}>Host key {c.hostKey}</div>}
                            </div>
                            <button className={small} onClick={() => remove(c.name, `/connections/${c.id}`, <>Its saved credentials are deleted too.</>)}><FiTrash2 /> Delete</button>
                        </div>
                    ))}
                    <ConnectionForm api={api} done={setData} />
                </Card>

                {data.connections.length > 0 && (
                    <Card title="Shares" icon={FiFolder} description="A share is the name partners see, backed by one folder of a storage. The same calls work on every kind: list, download, upload, delete.">
                        {data.shares.length === 0 && <p className={empty}>No share yet.</p>}
                        {data.shares.map(s => (
                            <div key={s.name} className={row}>
                                <div className="min-w-0">
                                    <div className={`${mono} font-semibold`}>{s.name}</div>
                                    <div className={empty}>{connection(s.connection)?.name || "missing storage"} / {s.prefix || "(everything)"}</div>
                                </div>
                                <div className="flex gap-4">
                                    <button className={small} onClick={() => test(s.name)}><FiCheckCircle /> Test</button>
                                    <button className={small} onClick={() => remove(s.name, `/shares/${s.name}`, <>Every partner key loses access to it. The files in the real bucket stay.</>)}><FiTrash2 /> Delete</button>
                                </div>
                            </div>
                        ))}
                        <ShareForm api={api} connections={data.connections} done={load} />
                    </Card>
                )}

                {data.shares.length > 0 && (
                    <Card title="Partner keys" icon={FiKey} description="One key per partner. Switch a key off or delete it to end that partner's access at once.">
                        {fresh?.key && <NewKey o={fresh} endpoint={endpoint} onClose={() => setFresh(null)} />}
                        {data.oauth && <NewOAuth o={data.oauth} endpoint={endpoint} share={data.endpoints[0]?.share ? "" : (data.shares[0]?.name || "share") + "/"} onClose={() => setData({ ...data, oauth: undefined })} />}
                        {data.keys.length === 0 && <p className={empty}>No key yet.</p>}
                        {data.keys.map(k => {
                            const expired = k.expires > 0 && k.expires < Date.now();
                            return (
                                <div key={k.id} className={row}>
                                    <div className="min-w-0">
                                        <div className="flex flex-wrap items-center gap-2 text-sm font-medium text-slate-900 dark:text-white">{k.label}
                                            {expired ? <Pill tone="bad">Expired</Pill> : !k.enabled ? <Pill tone="muted">Off</Pill> : k.expires > 0 ? <Pill tone="info">Until {new Date(k.expires).toLocaleDateString()}</Pill> : null}
                                        </div>
                                        <div className={mono}>{k.id}</div>
                                        <div className={empty}>{Object.entries(k.grants || {}).map(([s, r]) => `${s}: ${r.join(", ")}`).join(" · ") || "no access"}</div>
                                        <div className={empty}>Signs in with: S3 key{k.sftp ? ` · SFTP/SCP${k.sshKeys?.length ? ` (${k.sshKeys.length} SSH key${k.sshKeys.length > 1 ? "s" : ""})` : ""}` : ""}{k.oauthClient ? ` · OAuth client ${k.oauthClient}` : ""}</div>
                                    </div>
                                    <div className="flex items-center gap-4">
                                        {data.sftp && <button className={small} onClick={() => setEditing(editing === k.id ? "" : k.id)}><FiSliders /> Sign-in options</button>}
                                        <Switch aria-label={`${k.label} on`} checked={k.enabled} onChange={() => switchKey(k)} />
                                        <button className={small} onClick={() => remove(`the key of ${k.label}`, `/keys/${k.id}`, <>{k.label} can no longer sign in with it. This can't be undone.</>)}><FiTrash2 /> Delete</button>
                                    </div>
                                    {editing === k.id && data.sftp && <KeyAccess api={api} k={k} clients={data.oauthClients || []} sftpOn={data.sftp.running} saved={setData} />}
                                </div>
                            );
                        })}
                        <KeyForm api={api} shares={data.shares} rights={data.rights} created={o => { setData(o); setFresh(o); }} />
                    </Card>
                )}

                {data.keys.length > 0 && (
                    <Card title="Activity" icon={FiActivity} description="The latest 200 requests of partners, from the access log."
                        right={<div className="flex items-center gap-3">
                            <select aria-label="Partner" className={`${inputCls} h-8 w-44 px-2 text-xs`} value={filter} onChange={e => setFilter(e.target.value)}>
                                <option value="">All partners</option>
                                {data.keys.map(k => <option key={k.id} value={k.id}>{k.label}</option>)}
                            </select>
                            <button className={small} onClick={loadActivity}><FiRefreshCw /> Refresh</button>
                        </div>}>
                        {!activity?.rows.length ? <p className={empty}>Nothing yet.</p> : (
                            <div className="overflow-x-auto">
                                <table className="w-full text-left text-xs">
                                    <thead className="text-slate-500 dark:text-slate-400"><tr><th className="py-1 pr-4 font-medium">When</th><th className="pr-4 font-medium">Partner</th><th className="pr-4 font-medium">Request</th><th className="pr-4 font-medium">Result</th><th className="pr-4 font-medium">Size</th><th className="font-medium">From</th></tr></thead>
                                    <tbody>
                                        {activity.rows.map((r, i) => {
                                            const keyId = String(r[col("backend")]).split(" ")[1], status = r[col("status")] as number;
                                            return (
                                                <tr key={i} className="border-t border-slate-200/70 dark:border-white/5">
                                                    <td className="whitespace-nowrap py-1.5 pr-4 text-slate-500">{ago(r[col("ts_ms")])}</td>
                                                    <td className="whitespace-nowrap pr-4">{data.keys.find(k => k.id === keyId)?.label || keyId}</td>
                                                    <td className={`${mono} max-w-md truncate pr-4`}>{r[col("method")]} {readable(r[col("path")])}</td>
                                                    <td className="pr-4"><Pill tone={status < 400 ? "good" : status < 500 ? "warn" : "bad"}>{status}</Pill></td>
                                                    <td className="whitespace-nowrap pr-4 text-slate-500">{size(Math.max(r[col("bytes_in")], r[col("bytes_out")]))}</td>
                                                    <td className={mono}>{r[col("client_ip")]}</td>
                                                </tr>
                                            );
                                        })}
                                    </tbody>
                                </table>
                            </div>
                        )}
                    </Card>
                )}
            </div>
            {ask && <Confirm ask={ask} onClose={() => setAsk(null)} />}
        </div>
    );
}
