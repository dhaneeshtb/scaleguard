import { useCallback, useEffect, useMemo, useState } from "react";
import axios from "axios";
import { Link } from "react-router-dom";
import { FiActivity, FiArrowLeft, FiCheck, FiCheckCircle, FiChevronRight, FiCopy, FiDatabase, FiKey, FiLink, FiPlus, FiRefreshCw, FiShare2, FiSliders, FiTerminal, FiTrash2, FiX } from "react-icons/fi";
import { useAuth } from "../../contexts/AuthContext";
import { Card, Field, PageHeader, Pill, ago, inputCls } from "../../components/ui/controls";
import { Ask, Confirm } from "../protection/blocking";
import { Modal, ModalCloseButton, Switch, useToast } from "../../components/ui/kit";

interface Connection { id: string; name: string; type: "s3" | "sftp" | "ftp" | "local"; endpoint: string; region: string; bucket: string; accessKey: string; host: string; port: number; user: string; path: string; hostKey: string; tls: string; tlsVerify: boolean }
const where = (c: Connection) => c.type === "local" ? `Folder ${c.path} on this server` : c.type === "sftp" ? `SFTP ${c.user}@${c.host}:${c.port}${c.path ? " " + c.path : ""}` : c.type === "ftp" ? `${c.tls === "none" ? "FTP (unencrypted)" : "FTPS"} ${c.user}@${c.host}:${c.port}${c.path ? " " + c.path : ""}` : `${c.bucket} · ${c.endpoint || "AWS " + c.region} · key ${c.accessKey}`;
interface Share { name: string; connection: string; prefix: string }
interface PartnerKey { id: string; label: string; grants: Record<string, string[]>; expires: number; enabled: boolean; created: number; oauthClient: string; sftp: boolean; sshKeys: string[] }
interface Endpoint { sourceId: string; name: string; url: string; share?: string; app?: string; certificate?: string; certificateMessage?: string; autoCertificate?: string; previous?: string }
interface Overview { connections: Connection[]; shares: Share[]; keys: PartnerKey[]; rights: string[]; endpoints: Endpoint[]; key?: PartnerKey; secret?: string;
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

type Conn = typeof EMPTY_CONN;
const connReady = (d: Conn) => d.type === "local" ? d.path.startsWith("/") || /^[A-Za-z]:/.test(d.path) : d.type === "s3" ? !!(d.bucket && d.accessKey && d.secretKey) : !!(d.host && d.user && (d.secretKey || (d.type === "sftp" && d.privateKey)) && (d.type !== "ftp" || d.tls !== "none" || d.allowPlain));

/** The fields that say where files are and how ScaleGuard signs in there, per kind of storage. */
function ConnectionFields({ d, setD }: { d: Conn; setD: (d: Conn) => void }) {
    const set = (k: keyof Conn) => (e: React.ChangeEvent<HTMLInputElement | HTMLSelectElement | HTMLTextAreaElement>) => setD({ ...d, [k]: e.target.value });
    const s3 = d.type === "s3", sftp = d.type === "sftp", ftp = d.type === "ftp";
    return (
        <div className="grid gap-3 sm:grid-cols-3">
            <Field label="Kind" htmlFor="ds-type">
                <select id="ds-type" className={inputCls} value={d.type} onChange={set("type")}>
                    <option value="s3">S3 bucket (AWS, R2, MinIO…)</option>
                    <option value="sftp">SFTP server (also for scp)</option>
                    <option value="ftp">FTP server</option>
                    <option value="local">Folder on this server (local or mounted disk)</option>
                </select>
            </Field>
            {d.type === "local" ? <div className="sm:col-span-2">
                <Field label="Folder" htmlFor="ds-local" hint="The full path on the ScaleGuard server, for example a mounted disk or network share. System folders and ScaleGuard's own data folder are refused. In a cluster, every node needs the same folder at this path.">
                    <input id="ds-local" className={inputCls} value={d.path} onChange={set("path")} placeholder="/mnt/shared" /></Field>
            </div> : s3 ? <>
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
            <button className={primary} disabled={busy || !label.trim()} onClick={save}><FiKey /> Create access key</button>
            {!any && <span className={`${empty} ml-3`}>{shares.length ? "Nothing ticked: the key is created without a storage system. Associate it later." : "No storage system yet: the key is created now and associated later."}</span>}
        </div>
    );
}

/** The other ways a partner may sign in besides the S3 key: SFTP/SCP and a ScaleGuard OAuth client. */
function KeyAccess({ api, k, clients, sftpOn, saved, shares, rights, signIn }: { api: Api; k: PartnerKey; clients: Clients; sftpOn: boolean; saved: (o: Overview) => void; shares: Share[]; rights: string[]; signIn: boolean }) {
    const [grants, setGrants] = useState<Record<string, string[]>>(k.grants || {});
    const [sftp, setSftp] = useState(k.sftp);
    const [sshKeys, setSshKeys] = useState((k.sshKeys || []).join("\n"));
    const [oauthClient, setOauthClient] = useState(k.oauthClient || "");
    const [busy, setBusy] = useState(false);
    const toast = useToast();
    const save = async () => {
        setBusy(true);
        try { saved(await api("post", `/keys/${k.id}`, signIn ? { grants, sftp, sshKeys: sshKeys.split("\n").map(l => l.trim()).filter(Boolean), oauthClient } : { grants })); toast({ title: "Saved", status: "success" }); }
        catch (e) { toast({ title: errText(e, "Couldn't save"), status: "error", duration: 9000, isClosable: true }); } finally { setBusy(false); }
    };
    return (
        <div className="mb-3 w-full space-y-3 rounded-xl border border-slate-200 p-4 dark:border-white/10">
            <div>
                <div className="mb-2 text-xs font-medium text-slate-700 dark:text-slate-300">Associate with storage systems</div>
                {shares.length === 0 && <p className={empty}>No storage system yet. Add one with the button at the top; this key can be chosen in its last step.</p>}
                <div className="space-y-1.5">
                    {shares.map(s => (
                        <div key={s.name} className="flex flex-wrap items-center gap-x-4 gap-y-1">
                            <span className={`${mono} w-40 truncate`}>{s.name}</span>
                            <Rights id={`${k.label} ${s.name}`} all={rights} value={grants[s.name] || []} onChange={r => setGrants({ ...grants, [s.name]: r })} />
                        </div>
                    ))}
                </div>
            </div>
            {signIn && <>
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
            </>}
            <div className="flex flex-wrap items-center gap-4">
                <button className={primary} disabled={busy} onClick={save}>Save</button>
                {signIn && <>
                <button className={small} disabled={busy} onClick={async () => {
                    setBusy(true);
                    try { const o: Overview = await api("post", `/keys/${k.id}/oauth`); setOauthClient(o.oauth?.client_id || ""); saved(o); }
                    catch (e) { toast({ title: errText(e, "Couldn't create the credentials"), status: "error", duration: 9000, isClosable: true }); } finally { setBusy(false); }
                }}><FiKey /> {k.oauthClient ? "New OAuth secret" : "Create OAuth credentials"}</button>
                <span className={empty}>One step: makes the OAuth client, links it here and sets the addresses to accept its tokens.</span>
                </>}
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

const secondary = "inline-flex h-10 items-center gap-2 rounded-xl border border-slate-200 px-4 text-sm font-semibold text-slate-700 hover:bg-slate-100 disabled:opacity-50 dark:border-white/10 dark:text-slate-200 dark:hover:bg-white/5";
const KIND: Record<string, string> = { s3: "S3 bucket", sftp: "SFTP server", ftp: "FTP server", local: "Local folder" };
const th = "py-2 pr-4 text-left text-[11px] font-semibold uppercase tracking-wide text-slate-500 dark:text-slate-400";
const td = "py-3 pr-4 align-top text-sm";
const choice = (on: boolean) => `flex cursor-pointer items-start gap-3 rounded-xl border p-3 text-sm transition ${on ? "border-teal-400 bg-teal-500/10" : "border-slate-200 hover:border-slate-300 dark:border-white/10 dark:hover:border-white/20"}`;
const fullUrl = (a: string) => /^https?:\/\//.test(a.trim()) ? a.trim() : "https://" + a.trim();

function Copyable({ text }: { text: string }) {
    const toast = useToast();
    return (
        <div className="relative">
            <pre className="overflow-x-auto rounded-lg bg-slate-950/90 p-3 pr-16 font-mono text-xs leading-relaxed text-slate-100">{text}</pre>
            <button className="absolute right-2 top-2 inline-flex items-center gap-1 rounded-md bg-white/10 px-2 py-1 text-[11px] font-semibold text-slate-100 hover:bg-white/20"
                onClick={() => navigator.clipboard.writeText(text).then(() => toast({ title: "Copied", status: "success" }))}><FiCopy /> Copy</button>
        </div>
    );
}

/** Where an https route's certificate stands, with the reason when there is none, and a way to ask for it. */
function Certificate({ e, api, onChange }: { e: Endpoint; api: Api; onChange: (o: Overview) => void }) {
    const toast = useToast();
    if (!e.certificate) return null;       // http, or a server that doesn't report it
    const busy = e.certificate === "checking" || e.certificate === "ordering" || e.certificate === "verifying";
    const request = async () => {
        try { onChange(await api("post", `/routes/${e.sourceId}/certificate`)); toast({ title: "Certificate requested. This takes up to a minute.", status: "success" }); }
        catch (x) { toast({ title: errText(x, "Couldn't request the certificate"), status: "error", duration: 9000, isClosable: true }); }
    };
    return (
        <div className={`${empty} mt-1 flex flex-wrap items-center gap-2`}>
            {e.certificate === "issued" ? <Pill tone="good">Certificate active</Pill> : busy ? <Pill tone="info">Requesting certificate</Pill> : <Pill tone="warn">No certificate</Pill>}
            {e.certificate !== "issued" && <span>{e.certificateMessage}</span>}
            {e.certificate === "issued" && e.autoCertificate === "false" && <span>Automatic renewal is off for this route.</span>}
            {!busy && (e.certificate !== "issued" || e.autoCertificate === "false") && <button className={small} onClick={request}><FiRefreshCw /> {e.certificate === "issued" ? "Switch renewal on" : "Request certificate"}</button>}
        </div>
    );
}

/** What was just created, with the secrets that are shown only this once. */
interface Made { share: string; route?: string; perShare?: boolean; key?: PartnerKey; secret?: string; oauth?: Overview["oauth"] }

function Credentials({ m, sftpPort }: { m: Made; sftpPort: number }) {
    const base = m.route || "https://your-address", at = m.perShare ? base + "/" : `${base}/${m.share}/`;
    let text = "";
    if (m.key && m.secret) text += `Access key:  ${m.key.id}\nSecret:      ${m.secret}\n\n# list, upload, download\ncurl -u ${m.key.id}:${m.secret} ${at}\ncurl -u ${m.key.id}:${m.secret} -T file.csv ${at}file.csv\n`;
    if (m.key && m.secret && sftpPort > 0 && m.key.sftp) text += `\n# SFTP\nsftp -P ${sftpPort} ${m.key.id}@${new URL(base).hostname}\n`;
    if (m.oauth) text += `${text ? "\n" : ""}OAuth client id:     ${m.oauth.client_id}\nOAuth client secret: ${m.oauth.client_secret}\n\ncurl -u ${m.oauth.client_id}:${m.oauth.client_secret} -d grant_type=client_credentials ${base}${m.oauth.token_path}\ncurl -H "Authorization: Bearer TOKEN" ${at}\n`;
    if (!text) return null;
    return (
        <div className="rounded-xl border border-teal-500/40 bg-teal-500/10 p-4">
            <div className="mb-2 flex items-center gap-2 text-sm font-semibold text-slate-900 dark:text-white"><FiCheckCircle className="text-teal-500" /> Copy these now and send them to the partner. The secrets are not shown again.</div>
            <Copyable text={text.trimEnd()} />
        </div>
    );
}

/** Rights as tick boxes. */
function Rights({ all, value, onChange, id }: { all: string[]; value: string[]; onChange: (v: string[]) => void; id: string }) {
    const label: Record<string, string> = { read: "Download", write: "Upload", list: "List", delete: "Delete" };
    return (
        <div className="flex flex-wrap gap-x-4 gap-y-1">
            {all.map(r => (
                <label key={r} className="inline-flex items-center gap-1.5 text-xs text-slate-700 dark:text-slate-200">
                    <input type="checkbox" aria-label={`${id} ${r}`} checked={value.includes(r)} onChange={() => onChange(value.includes(r) ? value.filter(x => x !== r) : [...value, r])} /> {label[r] || r}
                </label>
            ))}
        </div>
    );
}

/** The guide behind "Add storage system": where the files are, the address, who gets in. Each step is saved when you press Next. */
function AddStorage({ api, data, onChange, onClose }: { api: Api; data: Overview; onChange: (o: Overview) => void; onClose: () => void }) {
    const toast = useToast();
    const [step, setStep] = useState(0);
    const [busy, setBusy] = useState(false);
    const [from, setFrom] = useState(data.connections.length ? "new" : "new");
    const [d, setD] = useState<Conn>(EMPTY_CONN);
    const [name, setName] = useState("");
    const [folder, setFolder] = useState("");
    const [routeMode, setRouteMode] = useState<"new" | "existing" | "skip">("new");
    const [address, setAddress] = useState("");
    const [existingRoute, setExistingRoute] = useState("");
    const [accessMode, setAccessMode] = useState<"new" | "existing" | "skip">("new");
    const [label, setLabel] = useState("");
    const [rights, setRights] = useState<string[]>(["read", "list"]);
    const [withOAuth, setWithOAuth] = useState(false);
    const [existingKey, setExistingKey] = useState("");
    const [made, setMade] = useState<Made>({ share: "" });
    const fail = (e: any, fb: string) => toast({ title: errText(e, fb), status: "error", duration: 9000, isClosable: true });
    const run = async (work: () => Promise<void>) => { setBusy(true); try { await work(); } finally { setBusy(false); } };

    const saveStorage = () => run(async () => {
        try {
            let connection = from;
            if (from === "new") {
                const before = new Set(data.connections.map(c => c.id));
                const o: Overview = await api("post", "/connections", { ...d, port: Number(d.port) || 0 });
                connection = o.connections.find(c => !before.has(c.id))?.id || "";
            }
            onChange(await api("post", "/shares", { name, connection, prefix: folder }));
            setMade({ share: name });
            setStep(1);
        } catch (e) { fail(e, "Couldn't save the storage system"); }
    });
    const saveRoute = () => run(async () => {
        try {
            if (routeMode === "new") {
                const url = fullUrl(address);
                onChange(await api("post", "/routes", { url, share: name }));
                setMade({ ...made, route: url.replace(/\/+$/, ""), perShare: true });
            } else if (routeMode === "existing") {
                const o: Overview = await api("post", "/attach", { sourceId: existingRoute, share: name });
                onChange(o);
                setMade({ ...made, route: o.endpoints.find(e => e.sourceId === existingRoute)?.url, perShare: true });
            } else {
                const all = data.endpoints.find(e => !e.share);
                setMade({ ...made, route: all?.url, perShare: false });
            }
            setStep(2);
        } catch (e) { fail(e, "Couldn't set up the route"); }
    });
    const saveAccess = () => run(async () => {
        try {
            let m = { ...made };
            if (accessMode === "new") {
                const o: Overview = await api("post", "/keys", { label, grants: { [name]: rights } });
                m = { ...m, key: o.key, secret: o.secret };
                onChange(o);
                if (withOAuth && o.key) { const x: Overview = await api("post", `/keys/${o.key.id}/oauth`); m.oauth = x.oauth; onChange({ ...x, oauth: undefined }); }
            } else if (accessMode === "existing") {
                const k = data.keys.find(x => x.id === existingKey)!;
                onChange(await api("post", `/keys/${k.id}`, { grants: { ...k.grants, [name]: rights } }));
            }
            setMade(m);
            setStep(3);
        } catch (e) { fail(e, "Couldn't set up access"); }
    });

    const steps = ["Where the files are", "Address", "Who gets in"];
    const storageOk = /^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$/.test(name) && (from !== "new" || connReady(d));
    return (
        <Modal isOpen onClose={onClose} size="xl" dismissable={false}>
            <ModalCloseButton onClick={onClose} />
            <div className="p-6">
                <h2 className="text-lg font-bold text-slate-900 dark:text-white">{step < 3 ? "Add storage system" : `${made.share} is ready`}</h2>
                {step < 3 && (
                    <ol className="mt-3 flex flex-wrap items-center gap-2 text-xs font-semibold">
                        {steps.map((t, i) => (
                            <li key={t} className={`flex items-center gap-2 ${i === step ? "text-teal-600 dark:text-teal-300" : i < step ? "text-slate-500" : "text-slate-400"}`}>
                                <span className={`flex h-6 w-6 items-center justify-center rounded-full border ${i === step ? "border-teal-400 bg-teal-500/15" : "border-slate-300 dark:border-white/15"}`}>{i < step ? <FiCheck /> : i + 1}</span>
                                {t}{i < 2 && <FiChevronRight className="text-slate-400" />}
                            </li>
                        ))}
                    </ol>
                )}

                {step === 0 && (
                    <div className="mt-5 space-y-4">
                        <p className={empty}>Tell ScaleGuard where the files are and, for a bucket or server, how to sign in there. That login stays on this server, encrypted; the people you give access to never see it.</p>
                        {data.connections.length > 0 && (
                            <Field label="Storage" htmlFor="as-from">
                                <select id="as-from" className={`${inputCls} max-w-md`} value={from} onChange={e => setFrom(e.target.value)}>
                                    <option value="new">A new bucket or server</option>
                                    {data.connections.map(c => <option key={c.id} value={c.id}>Another folder of {c.name}</option>)}
                                </select>
                            </Field>
                        )}
                        {from === "new" && <ConnectionFields d={d} setD={setD} />}
                        <div className="grid gap-3 sm:grid-cols-2">
                            <Field label="Name" htmlFor="as-name" hint="How this storage system is called here and in addresses. Lower-case letters, digits and dashes."><input id="as-name" className={inputCls} value={name} onChange={e => setName(e.target.value.toLowerCase())} placeholder="partner-exchange" /></Field>
                            <Field label="Folder to expose" htmlFor="as-folder" hint="Only what is inside this folder can be reached. Empty = everything the login can see."><input id="as-folder" className={inputCls} value={folder} onChange={e => setFolder(e.target.value)} placeholder="outgoing/acme" /></Field>
                        </div>
                    </div>
                )}

                {step === 1 && (
                    <div className="mt-5 space-y-3">
                        <p className={empty}>Choose the web address people use to reach <b>{name}</b>. It is a normal route, so its certificate, rate limit, firewall and IP rules are managed like any other route.</p>
                        <label className={choice(routeMode === "new")}><input type="radio" className="mt-1" checked={routeMode === "new"} onChange={() => setRouteMode("new")} />
                            <span className="flex-1"><b>Create a new address</b><span className={`${empty} block`}>The host name must point at this server (DNS).</span>
                                {routeMode === "new" && <input aria-label="Address" className={`${inputCls} mt-2 max-w-md`} value={address} onChange={e => setAddress(e.target.value)} placeholder="files.yourcompany.com" />}</span></label>
                        {!!data.routes?.length && <label className={choice(routeMode === "existing")}><input type="radio" className="mt-1" checked={routeMode === "existing"} onChange={() => setRouteMode("existing")} />
                            <span className="flex-1"><b>Associate an existing route</b><span className={`${empty} block`}>The route stops going to its current target and serves this storage instead. Its other settings stay.</span>
                                {routeMode === "existing" && <select aria-label="Existing route" className={`${inputCls} mt-2 max-w-md`} value={existingRoute} onChange={e => setExistingRoute(e.target.value)}>
                                    <option value="">Choose a route</option>{data.routes.map(r => <option key={r.sourceId} value={r.sourceId}>{r.host} ({r.name})</option>)}</select>}</span></label>}
                        <label className={choice(routeMode === "skip")}><input type="radio" className="mt-1" checked={routeMode === "skip"} onChange={() => setRouteMode("skip")} />
                            <span><b>Not now</b><span className={`${empty} block`}>{data.endpoints.some(e => !e.share) ? "It is already reachable through the address that serves all storage systems." : "You can add an address later from the storage system's page."}</span></span></label>
                    </div>
                )}

                {step === 2 && (
                    <div className="mt-5 space-y-3">
                        <p className={empty}>Decide who may use <b>{name}</b> and what they may do. Create a new access key, or share a key you already have with this storage system too. A key can be switched off at any time without touching the storage itself.</p>
                        <label className={choice(accessMode === "new")}><input type="radio" className="mt-1" checked={accessMode === "new"} onChange={() => setAccessMode("new")} />
                            <span className="flex-1"><b>Create an access key</b>
                                {accessMode === "new" && <span className="mt-2 block space-y-3">
                                    <input aria-label="Who is it for" className={`${inputCls} max-w-md`} value={label} onChange={e => setLabel(e.target.value)} placeholder="Who is it for? e.g. Acme Ltd" />
                                    <Rights id="new key" all={data.rights} value={rights} onChange={setRights} />
                                    <label className="flex items-center gap-2 text-xs text-slate-700 dark:text-slate-200"><input type="checkbox" checked={withOAuth} onChange={e => setWithOAuth(e.target.checked)} /> Also create OAuth credentials (for apps that sign in with tokens)</label>
                                </span>}</span></label>
                        {data.keys.length > 0 && <label className={choice(accessMode === "existing")}><input type="radio" className="mt-1" checked={accessMode === "existing"} onChange={() => setAccessMode("existing")} />
                            <span className="flex-1"><b>Share an existing access key with this storage system</b>
                                {accessMode === "existing" && <span className="mt-2 block space-y-3">
                                    <select aria-label="Existing key" className={`${inputCls} max-w-md`} value={existingKey} onChange={e => setExistingKey(e.target.value)}>
                                        <option value="">Choose</option>{data.keys.map(k => <option key={k.id} value={k.id}>{k.label} ({k.id})</option>)}</select>
                                    <Rights id="existing key" all={data.rights} value={rights} onChange={setRights} />
                                </span>}</span></label>}
                        <label className={choice(accessMode === "skip")}><input type="radio" className="mt-1" checked={accessMode === "skip"} onChange={() => setAccessMode("skip")} />
                            <span><b>Not now</b><span className={`${empty} block`}>Nobody can reach it until you give access.</span></span></label>
                    </div>
                )}

                {step === 3 && (
                    <div className="mt-5 space-y-4">
                        <ul className="space-y-1 text-sm text-slate-700 dark:text-slate-200">
                            <li className="flex items-center gap-2"><FiCheck className="text-teal-500" /> Storage system <b>{made.share}</b> saved</li>
                            <li className="flex items-start gap-2"><FiCheck className={`mt-1 ${made.route ? "text-teal-500" : "text-slate-400"}`} /> <div>{made.route ? <>Address <span className={mono}>{made.route}{made.perShare ? "" : `/${made.share}`}</span></> : "No address yet"}
                                {data.endpoints.filter(e => made.perShare && e.share === made.share && e.url === made.route).map(e => <Certificate key={e.sourceId} e={e} api={api} onChange={onChange} />)}</div></li>
                            <li className="flex items-center gap-2"><FiCheck className={made.key || accessMode === "existing" ? "text-teal-500" : "text-slate-400"} /> {made.key ? <>Access key for {made.key.label}</> : accessMode === "existing" ? "Access given" : "No access given yet"}</li>
                        </ul>
                        <Credentials m={made} sftpPort={data.sftp?.running ? data.sftp.port : 0} />
                    </div>
                )}

                <div className="mt-6 flex justify-end gap-3">
                    {step < 3 && <button className={secondary} onClick={onClose}>{step === 0 ? "Cancel" : "Finish later"}</button>}
                    {step === 0 && <button className={primary} disabled={busy || !storageOk} onClick={saveStorage}>{busy ? "Checking…" : "Save and continue"}</button>}
                    {step === 1 && <button className={primary} disabled={busy || (routeMode === "new" && !address.trim()) || (routeMode === "existing" && !existingRoute)} onClick={saveRoute}>Continue</button>}
                    {step === 2 && <button className={primary} disabled={busy || (accessMode === "new" && (!label.trim() || !rights.length)) || (accessMode === "existing" && (!existingKey || !rights.length))} onClick={saveAccess}>Finish</button>}
                    {step === 3 && <button className={primary} onClick={onClose}>Done</button>}
                </div>
            </div>
        </Modal>
    );
}

/** One storage system: where it is, its addresses, who has access, and how to connect. */
function StorageDetail({ api, data, share, onChange, back, ask, go }: { api: Api; data: Overview; share: Share; onChange: (o: Overview) => void; back: () => void; ask: (a: Ask) => void; go: (tab: "access" | "settings" | "activity", key?: string) => void }) {
    const toast = useToast();
    const [address, setAddress] = useState("");
    const [existing, setExisting] = useState("");
    const [label, setLabel] = useState("");
    const [rights, setRights] = useState<string[]>(["read", "list"]);
    const [grantTo, setGrantTo] = useState("");
    const [made, setMade] = useState<Made | null>(null);
    const c = data.connections.find(x => x.id === share.connection);
    const own = data.endpoints.filter(e => e.share === share.name), all = data.endpoints.filter(e => !e.share);
    const users = data.keys.filter(k => (k.grants?.[share.name] || []).length), others = data.keys.filter(k => !(k.grants?.[share.name] || []).length);
    const fail = (e: any, fb: string) => toast({ title: errText(e, fb), status: "error", duration: 9000, isClosable: true });
    const act = async (work: () => Promise<any>, fb: string) => { try { const o = await work(); if (o?.connections) onChange(o); return o; } catch (e) { fail(e, fb); } };
    const base = own[0]?.url || (all[0] ? `${all[0].url}/${share.name}` : "");
    const setRightsOf = (k: PartnerKey, r: string[]) => act(() => api("post", `/keys/${k.id}`, { grants: { ...k.grants, [share.name]: r } }), "Couldn't change the access");
    const detach = (e: Endpoint) => ask({
        title: "Disassociate this route?", action: "Disassociate", danger: true, icon: FiX, busyLabel: "Disassociating…",
        body: <><span className={mono}>{e.url}</span> stops serving <b>{share.name}</b>. {e.previous ? <>It goes back to its earlier target, <b>{e.previous}</b>.</> : <>The route itself stays, without a target: requests to it get this server's default answer until you associate it again, give it another target or delete it under Routes.</>} Access keys and the files are not affected.</>,
        run: async () => { await act(() => api("post", "/detach", { sourceId: e.sourceId }), "Couldn't disassociate the route"); },
    });
    const dropKey = (k: PartnerKey) => ask({
        title: `Disassociate ${k.label}?`, action: "Disassociate", danger: true, icon: FiX, busyLabel: "Disassociating…",
        body: <>The access key of <b>{k.label}</b> can no longer reach <b>{share.name}</b>. The key itself stays{Object.keys(k.grants).filter(x => x !== share.name && k.grants[x].length).length ? " and keeps its other storage systems" : ", with no storage system, until you associate it again or delete it"}.</>,
        run: async () => { const { [share.name]: _gone, ...rest } = k.grants; await act(() => api("post", `/keys/${k.id}`, { grants: rest }), "Couldn't disassociate the key"); },
    });
    const remove = () => ask({
        title: `Delete ${share.name}?`, action: "Delete storage system", danger: true, icon: FiTrash2, busyLabel: "Deleting…",
        body: <>Everyone loses access to it here. The files themselves stay where they are.{own.length > 0 && <> Delete its {own.length === 1 ? "route" : "routes"} first.</>}</>,
        run: async () => {
            try {
                let o: Overview = await api("delete", `/shares/${share.name}`);
                if (c && !o.shares.some(x => x.connection === c.id)) o = await api("delete", `/connections/${c.id}`);     // its saved login goes with the last folder
                onChange(o); back();
            } catch (e) { fail(e, "Couldn't delete it"); }
        },
    });
    return (
        <div className="space-y-4">
            <div className="flex flex-wrap items-center justify-between gap-3">
                <div className="flex items-center gap-3">
                    <button className={small} onClick={back}><FiArrowLeft /> Storage systems</button>
                    <h2 className="text-base font-bold text-slate-900 dark:text-white">{share.name}</h2>
                    <Pill tone="info">{KIND[c?.type || "s3"]}</Pill>
                </div>
                <div className="flex gap-4">
                    <button className={small} onClick={async () => { try { await api("post", `/shares/${share.name}/test`); toast({ title: "The storage answers", status: "success" }); } catch (e) { fail(e, "The test failed"); } }}><FiCheckCircle /> Test connection</button>
                    <button className={small} onClick={() => go("activity")}><FiActivity /> Activity</button>
                    <button className={small} onClick={remove}><FiTrash2 /> Delete</button>
                </div>
            </div>

            <Card title="Where the files are" icon={FiDatabase}>
                <div className={mono}>{c ? where(c) : "the saved login is missing"}</div>
                <div className={empty}>Folder: {share.prefix || "(everything the login can see)"}{c?.type === "sftp" && c.hostKey ? ` · host key ${c.hostKey}` : ""}</div>
            </Card>

            <Card title="Address" icon={FiLink} description="The route people use to reach this storage system. Open a route to set its certificate, rate limit, firewall, IP rules and sign-in.">
                {own.map(e => <div key={e.sourceId} className={row}><div className="min-w-0"><span className={mono}>{e.url}</span><Certificate e={e} api={api} onChange={onChange} /></div>
                    <div className="flex gap-4"><Link className={small} to={`/managehost/sourcesystems/${e.sourceId}`}>Open route</Link><button className={small} onClick={() => detach(e)}><FiX /> Disassociate</button></div></div>)}
                {all.map(e => <div key={e.sourceId} className={row}><span className={mono}>{e.url}/{share.name}</span><span className={empty}>the address for all storage systems (also for S3 tools)</span></div>)}
                {own.length + all.length === 0 && <p className={empty}>No route yet, so nobody can reach it over the web. Associate one below.</p>}
                <div className="mt-4 border-t border-slate-200/70 pt-4 dark:border-white/5">
                    <div className="mb-2 text-xs font-medium text-slate-700 dark:text-slate-300">Associate a route with this storage system</div>
                    <div className="flex flex-wrap items-end gap-3">
                        <Field label="An existing route" htmlFor="sd-existing">
                            <select id="sd-existing" className={`${inputCls} w-72`} value={existing} onChange={e => setExisting(e.target.value)} disabled={!data.routes?.length}>
                                <option value="">{data.routes?.length ? "Choose a route" : "No other routes yet"}</option>{(data.routes || []).map(r => <option key={r.sourceId} value={r.sourceId}>{r.host} ({r.name})</option>)}
                            </select>
                        </Field>
                        <button className={secondary} disabled={!existing} onClick={() => ask({
                            title: "Associate this route with the storage system?", action: "Associate route", danger: false, icon: FiLink,
                            body: <>The route <b>{data.routes?.find(r => r.sourceId === existing)?.host}</b> stops sending requests to {data.routes?.find(r => r.sourceId === existing)?.target || "its current target"} and serves <b>{share.name}</b> instead. Its certificate, rate limit, firewall, IP rules and sign-in settings stay as they are.</>,
                            run: async () => { await act(() => api("post", "/attach", { sourceId: existing, share: share.name }), "Couldn't associate the route"); setExisting(""); },
                        })}><FiLink /> Associate route</button>
                        <span className={`${empty} pb-3`}>or</span>
                        <Field label="A new address" htmlFor="sd-address"><input id="sd-address" className={`${inputCls} w-64`} value={address} onChange={e => setAddress(e.target.value)} placeholder="files.yourcompany.com" /></Field>
                        <button className={primary} disabled={!address.trim()} onClick={async () => { if (await act(() => api("post", "/routes", { url: fullUrl(address), share: share.name }), "Couldn't create the route")) setAddress(""); }}><FiPlus /> Create and associate</button>
                    </div>
                    <p className={`${empty} mt-2`}>Routes are managed under <Link className="underline" to="/managehost">Routes</Link>. A route serves one target, so associating it here replaces what it pointed at before.</p>
                </div>
            </Card>

            <Card title="Who has access" icon={FiKey} description="The keys that can reach this storage system. A key can be shared with other storage systems too. Disassociate takes this one away from a key; the key stays."
                right={<button className={small} onClick={() => go("access")}>All access keys <FiChevronRight /></button>}>
                {made && <div className="mb-4"><Credentials m={made} sftpPort={data.sftp?.running ? data.sftp.port : 0} /></div>}
                {users.length === 0 ? <p className={empty}>Nobody yet.</p> : (
                    <table className="w-full"><thead><tr><th className={th}>Who</th><th className={th}>Access key</th><th className={th}>May</th><th className={th}>Status</th><th className={th} /></tr></thead>
                        <tbody>{users.map(k => (
                            <tr key={k.id} className="border-t border-slate-200/70 dark:border-white/5">
                                <td className={td}>{k.label}</td><td className={`${td} ${mono}`}>{k.id}</td>
                                <td className={td}><Rights id={k.label} all={data.rights} value={k.grants[share.name]} onChange={r => setRightsOf(k, r)} /></td>
                                <td className={td}>{k.expires > 0 && k.expires < Date.now() ? <Pill tone="bad">Expired</Pill> : k.enabled ? <Pill tone="good">On</Pill> : <Pill tone="muted">Off</Pill>}</td>
                                <td className={`${td} whitespace-nowrap text-right`}><button className={small} onClick={() => go("access", k.id)}>Edit access, sign-in, OAuth <FiChevronRight /></button>
                                    <button className={`${small} ml-4`} onClick={() => dropKey(k)}><FiX /> Disassociate</button></td>
                            </tr>))}</tbody></table>
                )}
                <div className="mt-4 grid gap-3 border-t border-slate-200/70 pt-4 dark:border-white/5 sm:grid-cols-[1fr_auto]">
                    <div className="space-y-2">
                        <div className="text-xs font-medium text-slate-700 dark:text-slate-300">Associate an access key with this storage system</div>
                        <div className="flex flex-wrap gap-3">
                            <select aria-label="Give access to" className={`${inputCls} w-56`} value={grantTo} onChange={e => setGrantTo(e.target.value)}>
                                <option value="">Create a new access key</option>{others.map(k => <option key={k.id} value={k.id}>Associate existing key: {k.label}</option>)}
                            </select>
                            {!grantTo && <input aria-label="Who is it for" className={`${inputCls} w-56`} value={label} onChange={e => setLabel(e.target.value)} placeholder="Who is it for? e.g. Acme Ltd" />}
                        </div>
                        <Rights id="give" all={data.rights} value={rights} onChange={setRights} />
                    </div>
                    <button className={`${primary} self-start`} disabled={!rights.length || (!grantTo && !label.trim())} onClick={async () => {
                        if (grantTo) { const k = data.keys.find(x => x.id === grantTo)!; await setRightsOf(k, rights); setGrantTo(""); return; }
                        const o: Overview | undefined = await act(() => api("post", "/keys", { label, grants: { [share.name]: rights } }), "Couldn't create the key");
                        if (o?.key) { setMade({ share: share.name, route: own[0]?.url || all[0]?.url, perShare: !!own[0], key: o.key, secret: o.secret }); setLabel(""); }
                    }}><FiPlus /> {grantTo ? "Associate key" : "Create and associate"}</button>
                </div>
            </Card>

            <Card title="How to connect" icon={FiTerminal} description="The same calls work for every kind of storage. Replace KEY and SECRET with an access key and its secret.">
                {base ? <Copyable text={`# list a folder\ncurl -u KEY:SECRET ${base}/\n\n# upload and download a file\ncurl -u KEY:SECRET -T report.csv ${base}/report.csv\ncurl -u KEY:SECRET ${base}/report.csv -o report.csv\n\n# save JSON as a new file\ncurl -u KEY:SECRET -H 'Content-Type: application/json' -d '{"order":42}' ${base}/events/\n\n# delete\ncurl -u KEY:SECRET -X DELETE ${base}/report.csv`
                    + (c?.type === "s3" && all[0] ? `\n\n# S3 tools\naws s3 ls s3://${share.name}/ --endpoint-url ${all[0].url}` : "")
                    + (data.sftp?.running ? `\n\n# SFTP (for keys with SFTP switched on)\nsftp -P ${data.sftp.port} KEY@${new URL(base).hostname}` : "")} />
                    : <p className={empty}>Add an address first.</p>}
                {!data.sftp?.running && data.sftp && <p className={`${empty} mt-3`}>Want SFTP or SCP as well? <button className={small} onClick={() => go("settings")}>Switch it on in Settings <FiChevronRight /></button></p>}
            </Card>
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
    const [activity, setActivity] = useState<Activity | null>(null);
    const [filter, setFilter] = useState("");
    const [editing, setEditing] = useState("");
    const [tab, setTab] = useState<"storage" | "access" | "settings" | "activity">("storage");
    const [open, setOpen] = useState("");
    const [adding, setAdding] = useState(false);
    const [allAddress, setAllAddress] = useState("");

    const api: Api = useCallback(async (method, path, body) =>
        (await axios({ method, url: `${host}/s3proxy${path}?scaleguard=true`, data: body, headers })).data, [host, headers]);
    const fail = (e: any, fb: string) => toast({ title: errText(e, fb), status: "error", duration: 9000, isClosable: true });
    const load = useCallback(() => api("get", "").then(setData).catch(() => {}), [api]);
    const loadActivity = useCallback(() => axios.get(`${host}/s3proxy/activity?scaleguard=true${filter ? "&key=" + filter : ""}`, { headers })
        .then(r => setActivity(r.data)).catch(() => setActivity({ columns: [], rows: [] })), [host, headers, filter]);
    useEffect(() => { load(); }, [load]);
    useEffect(() => { if (tab === "activity") loadActivity(); }, [loadActivity, tab]);
    const requesting = !!data?.endpoints?.some(e => e.certificate === "checking" || e.certificate === "ordering" || e.certificate === "verifying");
    useEffect(() => {
        if (!requesting) return;
        const t = setInterval(load, 5000);
        return () => clearInterval(t);
    }, [requesting, load]);

    if (!data) return null;
    data.connections ||= []; data.shares ||= []; data.keys ||= []; data.endpoints ||= []; data.rights ||= ["read", "write", "list", "delete"];
    const endpoint = data.endpoints[0]?.url || "https://files.example.com";
    const connection = (id: string) => data.connections.find(c => c.id === id);
    const remove = (what: string, path: string, body: React.ReactNode) => setAsk({
        title: `Delete ${what}?`, action: "Delete", danger: true, icon: FiTrash2, busyLabel: "Deleting…", body,
        run: async () => { try { setData(await api("delete", path)); setAsk(null); } catch (e) { fail(e, "Couldn't delete it"); } },
    });
    const confirm = (a: Ask) => setAsk({ ...a, run: async () => { await a.run(); setAsk(null); } });
    const switchKey = async (k: PartnerKey) => { try { setData(await api("post", `/keys/${k.id}`, { enabled: !k.enabled })); } catch (e) { fail(e, "Couldn't change the key"); } };
    const col = (name: string) => activity ? activity.columns.indexOf(name) : -1;
    const shown = data.shares.find(s => s.name === open);
    const unused = data.connections.filter(c => !data.shares.some(s => s.connection === c.id));
    const tabs: [typeof tab, string][] = [["storage", `Storage systems (${data.shares.length})`], ["access", `Access keys (${data.keys.length})`], ["settings", "Settings"], ["activity", "Activity"]];

    return (
        <div>
            <PageHeader icon={FiShare2} eyebrow="Platform" title="Storage Manager"
                description="Reach files in S3 buckets, on SFTP and FTP servers and in folders of this server through this gateway, one way for all. A storage's own login never leaves this server."
                actions={<button className={primary} onClick={() => setAdding(true)}><FiPlus /> Add storage system</button>} />
            <div className="mb-4 flex flex-wrap gap-1 border-b border-slate-200 dark:border-white/10" role="tablist">
                {tabs.map(([id, label]) => (
                    <button key={id} role="tab" aria-selected={tab === id} onClick={() => { setTab(id); setOpen(""); }}
                        className={`-mb-px border-b-2 px-4 py-2 text-sm font-semibold ${tab === id ? "border-teal-400 text-slate-900 dark:text-white" : "border-transparent text-slate-500 hover:text-slate-800 dark:hover:text-slate-200"}`}>{label}</button>
                ))}
            </div>

            {tab === "storage" && shown && <StorageDetail api={api} data={data} share={shown} onChange={setData} back={() => setOpen("")} ask={confirm}
                go={(t, key) => { setTab(t); setOpen(""); if (key) setEditing(key); }} />}

            {tab === "storage" && !shown && (data.shares.length === 0 ? (
                <Card>
                    <div className="mx-auto max-w-xl py-8 text-center">
                        <FiDatabase className="mx-auto text-3xl text-teal-500" />
                        <h2 className="mt-3 text-base font-bold text-slate-900 dark:text-white">No storage systems yet</h2>
                        <p className={`${empty} mt-1`}>A storage system is a bucket or a folder on a file server that you make reachable through this gateway.</p>
                        <ol className="mx-auto mt-4 max-w-sm space-y-2 text-left text-sm text-slate-700 dark:text-slate-200">
                            <li><b>1. Where the files are.</b> An S3 bucket, an SFTP or FTP server, or a folder on this server.</li>
                            <li><b>2. The address.</b> A web address of yours that leads to it.</li>
                            <li><b>3. Who gets in.</b> An access key or OAuth credentials: a new one, or one you already use elsewhere.</li>
                        </ol>
                        <button className={`${primary} mt-5`} onClick={() => setAdding(true)}><FiPlus /> Add storage system</button>
                    </div>
                </Card>
            ) : (
                <Card>
                    <div className="overflow-x-auto">
                        <table className="w-full">
                            <thead><tr><th className={th}>Name</th><th className={th}>Kind</th><th className={th}>Where the files are</th><th className={th}>Address</th><th className={th}>Access</th><th className={th} /></tr></thead>
                            <tbody>
                                {data.shares.map(s => {
                                    const c = connection(s.connection), own = data.endpoints.filter(e => e.share === s.name), all = data.endpoints.filter(e => !e.share);
                                    const n = data.keys.filter(k => (k.grants?.[s.name] || []).length).length;
                                    return (
                                        <tr key={s.name} className="cursor-pointer border-t border-slate-200/70 hover:bg-slate-50 dark:border-white/5 dark:hover:bg-white/[0.03]" onClick={() => setOpen(s.name)}>
                                            <td className={`${td} font-semibold text-teal-700 dark:text-teal-300`}>{s.name}</td>
                                            <td className={td}>{KIND[c?.type || "s3"]}</td>
                                            <td className={td}><div className={mono}>{c ? (c.type === "local" ? c.path : c.type && c.type !== "s3" ? c.host : c.bucket) : "login missing"}</div><div className={empty}>{[c?.type && c.type !== "s3" && c.type !== "local" ? c?.path : "", s.prefix].filter(Boolean).join("/") || "everything"}</div></td>
                                            <td className={td}>{own.length ? <><Link className={`${mono} hover:underline`} title="Open the route" to={`/managehost/sourcesystems/${own[0].sourceId}`} onClick={e => e.stopPropagation()}>{own[0].url}{own.length > 1 ? ` +${own.length - 1}` : ""}</Link>{own.some(e => e.certificate && e.certificate !== "issued") && <div><Pill tone="warn">No certificate</Pill></div>}</> : all.length ? <span className={mono}>{all[0].url}/{s.name}</span> : <Pill tone="warn">No address</Pill>}</td>
                                            <td className={td}>{n ? `${n} key${n > 1 ? "s" : ""}` : <Pill tone="warn">Nobody yet</Pill>}</td>
                                            <td className={`${td} text-right`}><span className={small}>Manage <FiChevronRight /></span></td>
                                        </tr>
                                    );
                                })}
                            </tbody>
                        </table>
                    </div>
                    {unused.length > 0 && <div className="mt-4 border-t border-slate-200/70 pt-3 dark:border-white/5">
                        <p className={empty}>Saved logins no storage system uses:</p>
                        {unused.map(c => <div key={c.id} className={row}><span className={mono}>{where(c)}</span><button className={small} onClick={() => remove(c.name, `/connections/${c.id}`, <>Its saved login is deleted.</>)}><FiTrash2 /> Delete</button></div>)}
                    </div>}
                </Card>
            ))}

            {tab === "access" && (
                <Card title="Access keys" icon={FiKey} description="Keys can be shared: one key can reach several storage systems, each with its own rights, and a storage system can have several keys. Switch a key off or delete it to end its access everywhere at once.">
                    {fresh?.key && <NewKey o={fresh} endpoint={endpoint} onClose={() => setFresh(null)} />}
                    {data.oauth && <NewOAuth o={data.oauth} endpoint={endpoint} share={data.endpoints[0]?.share ? "" : (data.shares[0]?.name || "share") + "/"} onClose={() => setData({ ...data, oauth: undefined })} />}
                    {data.keys.length === 0 && <p className={empty}>No key yet. Create one below; it can be associated with storage systems now or later.</p>}
                    {data.keys.map(k => {
                        const expired = k.expires > 0 && k.expires < Date.now();
                        return (
                            <div key={k.id} className={row}>
                                <div className="min-w-0">
                                    <div className="flex flex-wrap items-center gap-2 text-sm font-medium text-slate-900 dark:text-white">{k.label}
                                        {expired ? <Pill tone="bad">Expired</Pill> : !k.enabled ? <Pill tone="muted">Off</Pill> : k.expires > 0 ? <Pill tone="info">Until {new Date(k.expires).toLocaleDateString()}</Pill> : null}
                                    </div>
                                    <div className={mono}>{k.id}</div>
                                    <div className={`${empty} flex flex-wrap gap-x-3`}>{Object.entries(k.grants || {}).length === 0 ? "no storage system" : Object.entries(k.grants).map(([s, r]) => (
                                        <span key={s}><button className="font-semibold text-teal-700 hover:underline dark:text-teal-300" onClick={() => { setTab("storage"); setOpen(s); }}>{s}</button>: {r.join(", ")}</span>))}</div>
                                    <div className={empty}>Signs in with: key and secret{k.sftp ? ` · SFTP/SCP${k.sshKeys?.length ? ` (${k.sshKeys.length} SSH key${k.sshKeys.length > 1 ? "s" : ""})` : ""}` : ""}{k.oauthClient ? <> · OAuth client <Link className="underline" to="/security">{k.oauthClient}</Link></> : ""}</div>
                                </div>
                                <div className="flex items-center gap-4">
                                    <button className={small} onClick={() => setEditing(editing === k.id ? "" : k.id)}><FiSliders /> {Object.keys(k.grants || {}).length ? "Edit access" : "Associate with a storage system"}</button>
                                    <Switch aria-label={`${k.label} on`} checked={k.enabled} onChange={() => switchKey(k)} />
                                    <button className={small} onClick={() => remove(`the key of ${k.label}`, `/keys/${k.id}`, <>{k.label} can no longer sign in with it. This can't be undone.</>)}><FiTrash2 /> Delete</button>
                                </div>
                                {editing === k.id && <KeyAccess api={api} k={k} clients={data.oauthClients || []} sftpOn={!!data.sftp?.running} saved={setData} shares={data.shares} rights={data.rights} signIn={!!data.sftp} />}
                            </div>
                        );
                    })}
                    <KeyForm api={api} shares={data.shares} rights={data.rights} created={o => { setData(o); setFresh(o); }} />
                </Card>
            )}

            {tab === "settings" && (
                <div className="space-y-4">
                    <Card title="One address for all storage systems" icon={FiLink} description="Optional. Each storage system is reached as /name/ under it. S3 tools (AWS CLI, SDKs) need this form, because they put the name in the address.">
                        {data.endpoints.filter(e => !e.share).map(e => <div key={e.sourceId} className={row}><div className="min-w-0"><span className={mono}>{e.url}</span><Certificate e={e} api={api} onChange={setData} /></div>
                            <div className="flex gap-4"><Link className={small} to={`/managehost/sourcesystems/${e.sourceId}`}>Open route</Link>
                                <button className={small} onClick={() => confirm({ title: "Disassociate this route?", action: "Disassociate", danger: true, icon: FiX, busyLabel: "Disassociating…",
                                    body: <><span className={mono}>{e.url}</span> stops serving the storage systems. {e.previous ? <>It goes back to its earlier target, <b>{e.previous}</b>.</> : "The route itself stays, without a target: requests to it get this server's default answer until you associate it again, give it another target or delete it under Routes."} S3 tools that use this address stop working.</>,
                                    run: async () => { try { setData(await api("post", "/detach", { sourceId: e.sourceId })); } catch (x) { fail(x, "Couldn't disassociate the route"); } } })}><FiX /> Disassociate</button></div></div>)}
                        <div className="mt-3 flex flex-wrap gap-3">
                            <input aria-label="Address for all storage systems" className={`${inputCls} max-w-sm`} value={allAddress} onChange={e => setAllAddress(e.target.value)} placeholder="storage.yourcompany.com" />
                            <button className={primary} disabled={!allAddress.trim()} onClick={async () => { try { setData(await api("post", "/routes", { url: fullUrl(allAddress) })); setAllAddress(""); } catch (e) { fail(e, "Couldn't create the route"); } }}><FiPlus /> Create route</button>
                        </div>
                    </Card>
                    {/* a server older than this page doesn't know SFTP: leave it out rather than fail */}
                    {data.sftp && <SftpCard api={api} sftp={data.sftp} saved={setData} />}
                </div>
            )}

            {tab === "activity" && (
                <Card title="Activity" icon={FiActivity} description="The latest 200 requests to storage systems, from the access log."
                    right={<div className="flex items-center gap-3">
                        <select aria-label="Access key" className={`${inputCls} h-8 w-44 px-2 text-xs`} value={filter} onChange={e => setFilter(e.target.value)}>
                            <option value="">All keys</option>
                            {data.keys.map(k => <option key={k.id} value={k.id}>{k.label}</option>)}
                        </select>
                        <button className={small} onClick={loadActivity}><FiRefreshCw /> Refresh</button>
                    </div>}>
                    {!activity?.rows.length ? <p className={empty}>Nothing yet.</p> : (
                        <div className="overflow-x-auto">
                            <table className="w-full text-left text-xs">
                                <thead className="text-slate-500 dark:text-slate-400"><tr><th className="py-1 pr-4 font-medium">When</th><th className="pr-4 font-medium">Who</th><th className="pr-4 font-medium">Request</th><th className="pr-4 font-medium">Result</th><th className="pr-4 font-medium">Size</th><th className="font-medium">From</th></tr></thead>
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

            {adding && <AddStorage api={api} data={data} onChange={setData} onClose={() => { setAdding(false); load(); }} />}
            {ask && <Confirm ask={ask} onClose={() => setAsk(null)} />}
        </div>
    );
}
