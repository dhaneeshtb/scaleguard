import { useMemo, useRef, useState } from "react";
import axios from "axios";
import { useToast } from "@chakra-ui/react";
import { FiAlertTriangle, FiArchive, FiCheckCircle, FiDownload, FiUploadCloud } from "react-icons/fi";
import { useAuth } from "../../contexts/AuthContext";
import { Card, PageHeader, Pill, fmt } from "../../components/ui/controls";
import { Ask, Confirm } from "../protection/blocking";

/** What each configuration table is, in the console's words. */
const TABLES: Record<string, string> = {
    source_systems: "Routes", target_systems: "Targets", host_groups: "Servers in host groups", system_properties: "Settings",
    certificate_orders: "Certificates", cert_files: "Certificate files (database)", dns_entries: "DNS records",
    cloud_functions: "Cloud functions", sites: "Sites", applications: "Apps", clientinfos: "Clients", asyncengines: "Async engines",
};
const label = (t: string) => TABLES[t] || t;
interface Summary {
    created: number; from: string; tables: Record<string, number>; certificateFiles: number; accountKeys: string[];
    skippedTables: string[]; safetyCopy?: string;
}
const MAX_UPLOAD = 7 * 1024 * 1024;   // the admin API takes 10 MB bodies; base64 adds a third
const btn = "inline-flex h-10 items-center gap-2 rounded-xl px-4 text-[13px] font-semibold disabled:opacity-60";
const msg = (e: any, d: string) => e?.response?.data?.message || d;

export default function Backup() {
    const { auth } = useAuth() as any;
    const headers = useMemo(() => ({ Authorization: auth.data.token }), [auth]);
    const host = auth.data.host;
    const toast = useToast();
    const [downloading, setDownloading] = useState(false);
    const [file, setFile] = useState<{ name: string; data: string } | null>(null);
    const [preview, setPreview] = useState<Summary | null>(null);
    const [restored, setRestored] = useState<Summary | null>(null);
    const [error, setError] = useState<string | null>(null);
    const [checking, setChecking] = useState(false);
    const [ask, setAsk] = useState<Ask | null>(null);
    const input = useRef<HTMLInputElement>(null);

    const download = async () => {
        setDownloading(true);
        try {
            const r = await axios.get(`${host}/backup?scaleguard=true`, { headers });
            const bytes = Uint8Array.from(atob(r.data.data), c => c.charCodeAt(0));
            const url = URL.createObjectURL(new Blob([bytes], { type: "application/zip" }));
            const a = document.createElement("a");
            a.href = url; a.download = r.data.filename; a.click();
            setTimeout(() => URL.revokeObjectURL(url), 10_000);
            toast({ title: "Backup downloaded", description: `${r.data.filename} · ${(r.data.size / 1024).toFixed(0)} KB`, status: "success", duration: 3000, position: "top-right" });
        } catch (e: any) {
            toast({ title: "Couldn't make a backup", description: msg(e, "The control plane didn't answer."), status: "error", duration: 5000, position: "top-right" });
        } finally { setDownloading(false); }
    };

    const pick = (f: File | undefined) => {
        setPreview(null); setRestored(null); setError(null); setFile(null);
        if (!f) return;
        if (f.size > MAX_UPLOAD) { setError(`That file is ${(f.size / 1048576).toFixed(1)} MB; a backup over 7 MB can't be uploaded here.`); return; }
        const reader = new FileReader();
        reader.onload = async () => {
            const data = String(reader.result).split(",", 2)[1] || "";
            setFile({ name: f.name, data });
            setChecking(true);
            try {
                const r = await axios.post(`${host}/backup/inspect?scaleguard=true`, { data }, { headers });
                setPreview(r.data);
            } catch (e: any) { setError(msg(e, "Couldn't read that file.")); } finally { setChecking(false); }
        };
        reader.readAsDataURL(f);
    };

    const restore = () => setAsk({
        title: "Replace the current configuration?", action: "Restore", busyLabel: "Restoring…", danger: true, icon: FiAlertTriangle,
        body: <>Everything in this backup replaces what's configured now: {Object.keys(preview?.tables || {}).map(label).join(", ")}
            {preview?.certificateFiles ? <>, and {fmt(preview.certificateFiles)} certificate files</> : null}. It takes effect at once on every node, without a restart.
            The current configuration is saved on the server first, so you can go back.</>,
        run: async () => {
            try {
                const r = await axios.post(`${host}/backup/restore?scaleguard=true`, { data: file!.data }, { headers });
                setRestored(r.data); setPreview(null); setFile(null);
                if (input.current) input.current.value = "";
                toast({ title: "Configuration restored", status: "success", duration: 3500, position: "top-right" });
            } catch (e: any) { setError(msg(e, "The restore failed.")); }
        },
    });

    return (
        <div>
            <PageHeader icon={FiArchive} eyebrow="Platform" title="Backup & restore"
                description="Save the whole configuration, certificates included, as one zip, and load it back here or on another server." />
            {ask && <Confirm ask={ask} onClose={() => setAsk(null)} />}

            <div className="grid gap-5 lg:grid-cols-2">
                <Card title="Download a backup" icon={FiDownload}
                    description="Routes, targets, servers and health checks, settings (rate limits, blocked IPs, firewall, analytics), DNS, cloud functions, apps and clients, async engines, and certificates with their private keys and the ACME account.">
                    <ul className="mb-4 space-y-1.5 text-[12.5px] text-slate-600 dark:text-slate-300">
                        <li>Not included: analytics data, OAuth sessions, and this server's ports and admin login (scaleguard.env).</li>
                        <li className="flex gap-2 text-amber-700 dark:text-amber-300"><FiAlertTriangle className="mt-0.5 shrink-0" />
                            The zip holds private keys and secrets. Keep it somewhere only admins can read.</li>
                    </ul>
                    <button type="button" onClick={download} disabled={downloading}
                        className={`${btn} bg-gradient-to-r from-teal-400 to-cyan-400 text-slate-950 hover:brightness-110`}>
                        <FiDownload /> {downloading ? "Preparing…" : "Download backup"}
                    </button>
                </Card>

                <Card title="Restore from a backup" icon={FiUploadCloud}
                    description="Pick a backup zip. You'll see what's in it before anything changes.">
                    <label htmlFor="backup-file"
                        className="flex cursor-pointer flex-col items-center justify-center gap-1 rounded-xl border-2 border-dashed border-slate-300 px-4 py-6 text-center text-[13px] text-slate-600 hover:border-teal-400/60 dark:border-white/15 dark:text-slate-300"
                        onDragOver={e => e.preventDefault()} onDrop={e => { e.preventDefault(); pick(e.dataTransfer.files?.[0]); }}>
                        <FiUploadCloud className="text-[20px] text-teal-500" aria-hidden />
                        <span className="font-semibold">{file ? file.name : "Choose a backup zip"}</span>
                        <span className="text-[12px] text-slate-500">or drop it here</span>
                    </label>
                    <input id="backup-file" ref={input} type="file" accept=".zip,application/zip" className="sr-only" onChange={e => pick(e.target.files?.[0])} />
                    {checking && <p className="mt-3 text-[12.5px] text-slate-500">Checking the backup…</p>}
                    {error && <p role="alert" className="mt-3 text-[13px] text-rose-600 dark:text-rose-300">{error}</p>}
                    {preview && (
                        <div className="mt-4">
                            <Contents s={preview} />
                            <button type="button" onClick={restore} className={`${btn} mt-4 bg-rose-500 text-white hover:bg-rose-600`}>
                                <FiUploadCloud /> Restore this backup…
                            </button>
                        </div>
                    )}
                    {restored && (
                        <div className="mt-4 rounded-xl border border-emerald-500/25 bg-emerald-500/10 p-3 text-[12.5px] text-emerald-800 dark:text-emerald-200">
                            <p className="flex items-center gap-2 font-semibold"><FiCheckCircle /> Restored and live on every node.</p>
                            <p className="mt-1">The configuration from before is saved on the server at <span className="break-all font-mono">{restored.safetyCopy}</span>; restore that file to go back.</p>
                        </div>
                    )}
                </Card>
            </div>
        </div>
    );
}

function Contents({ s }: { s: Summary }) {
    return (
        <div className="rounded-xl border border-slate-200 p-3 dark:border-white/10">
            <p className="text-[12.5px] text-slate-600 dark:text-slate-300">
                Made {s.created ? new Date(s.created).toLocaleString() : "at an unknown time"}{s.from ? <> on <span className="font-mono">{s.from}</span></> : null}
            </p>
            <ul className="mt-2 grid grid-cols-2 gap-x-4 gap-y-1 text-[12.5px]">
                {Object.entries(s.tables).map(([t, n]) => (
                    <li key={t} className="flex justify-between gap-2"><span className="text-slate-600 dark:text-slate-300">{label(t)}</span><span className="tabular-nums text-slate-900 dark:text-white">{fmt(n)}</span></li>
                ))}
                <li className="flex justify-between gap-2"><span className="text-slate-600 dark:text-slate-300">Certificate files</span><span className="tabular-nums text-slate-900 dark:text-white">{fmt(s.certificateFiles)}</span></li>
            </ul>
            <div className="mt-2 flex flex-wrap gap-2">
                {s.accountKeys.length > 0 && <Pill tone="info">ACME account keys</Pill>}
                {s.skippedTables.length > 0 && <Pill tone="warn">Skipped (unknown here): {s.skippedTables.join(", ")}</Pill>}
            </div>
        </div>
    );
}
