import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import axios from "axios";
import { FiClock, FiDownload, FiFileText, FiRotateCcw, FiShield, FiUploadCloud } from "react-icons/fi";
import { useAuth } from "../../contexts/AuthContext";
import { Card, PageHeader, Pill, ToggleRow, ago } from "../../components/ui/controls";
import { Button, Modal, useToast } from "../../components/ui/kit";

const KINDS: Record<string, string> = {
    source_systems: "Route", target_systems: "Target", host_groups: "Server", system_properties: "Setting", dns_entries: "DNS record",
    cloud_functions: "Cloud function", applications: "App", clientinfos: "Client", asyncengines: "Async engine",
};
interface Item { table: string; key: string; name: string; action: "create" | "update" | "delete"; fields: { field: string; before: string | null; after: string | null }[] }
interface Change { to: number; before: number; ts: number; node: string; items: Item[] }
interface Undone { ts: number; route: string; reason: string; changes: Item[] }
interface Guard { enabled: boolean; unavailable: string | null; undone: Undone[] }
interface Preview { title: string; body: any; plan: string; changes: Item[] }
const ACTION = { create: { tone: "good", text: "Added" }, update: { tone: "info", text: "Changed" }, delete: { tone: "bad", text: "Removed" } } as const;
const msg = (e: any, d: string) => e?.response?.data?.message || d;

export default function History() {
    const { auth } = useAuth() as any;
    const headers = useMemo(() => ({ Authorization: auth.data.token }), [auth]);
    const host = auth.data.host;
    const toast = useToast();
    const [changes, setChanges] = useState<Change[] | null>(null);
    const [available, setAvailable] = useState(true);
    const [next, setNext] = useState<number | null>(null);
    const [guard, setGuard] = useState<Guard | null>(null);
    const [preview, setPreview] = useState<Preview | null>(null);
    const [error, setError] = useState<string | null>(null);
    const [busy, setBusy] = useState(false);
    const input = useRef<HTMLInputElement>(null);
    const severalNodes = new Set(changes?.map(c => c.node)).size > 1;

    const load = useCallback(async (before?: number) => {
        try {
            const r = await axios.get(`${host}/history?scaleguard=true${before ? `&before=${before}` : ""}`, { headers });
            setAvailable(r.data.available);
            setNext(r.data.next ?? null);
            setChanges(old => before && old ? [...old, ...r.data.changes] : r.data.changes);
        } catch (e: any) { setError(msg(e, "Couldn't load the history.")); }
    }, [host, headers]);
    const loadGuard = useCallback(() => axios.get(`${host}/history/guard?scaleguard=true`, { headers }).then(r => setGuard(r.data)).catch(() => setGuard(null)), [host, headers]);
    useEffect(() => { load(); loadGuard(); }, [load, loadGuard]);

    const plan = async (title: string, body: any) => {
        setError(null); setBusy(true);
        try {
            const r = await axios.post(`${host}/history/plan?scaleguard=true`, body, { headers });
            setPreview({ title, body, plan: r.data.plan, changes: r.data.changes });
        } catch (e: any) { setError(msg(e, "Couldn't work out what would change.")); } finally { setBusy(false); }
    };
    const apply = async () => {
        setBusy(true);
        try {
            await axios.post(`${host}/history/apply?scaleguard=true`, { ...preview!.body, plan: preview!.plan }, { headers });
            toast({ title: "Configuration changed", status: "success", duration: 3000, position: "top-right" });
            load();
        } catch (e: any) { setError(msg(e, "The change failed.")); } finally { setBusy(false); setPreview(null); }
    };
    const toggle = async (enabled: boolean) => {
        try { setGuard((await axios.post(`${host}/history/guard?scaleguard=true`, { enabled }, { headers })).data); }
        catch (e: any) { toast({ title: "Couldn't save", description: msg(e, "The control plane didn't answer."), status: "error", duration: 5000, position: "top-right" }); }
    };
    const download = async () => {
        try {
            const r = await axios.get(`${host}/history/file?scaleguard=true`, { headers });
            const url = URL.createObjectURL(new Blob([JSON.stringify(r.data, null, 2)], { type: "application/json" }));
            const a = document.createElement("a");
            a.href = url; a.download = "scaleguard-configuration.json"; a.click();
            setTimeout(() => URL.revokeObjectURL(url), 10_000);
        } catch (e: any) { setError(msg(e, "Couldn't download the configuration.")); }
    };
    const pick = async (f: File | undefined) => {
        if (input.current) input.current.value = "";
        if (!f) return;
        let file: any;
        try { file = JSON.parse(await f.text()); } catch { setError(`${f.name} isn't valid JSON.`); return; }
        plan(`Apply ${f.name}`, { file });
    };

    return (
        <div>
            <PageHeader icon={FiClock} eyebrow="Platform" title="Configuration history"
                description="Every change to routes, targets, servers and settings. See what a change would do before you make it, and go back at any time." />
            {error && <p role="alert" className="mb-4 rounded-xl border border-rose-500/25 bg-rose-500/10 px-4 py-3 text-sm text-rose-700 dark:text-rose-200">{error}</p>}
            <div className="grid gap-4 lg:grid-cols-3">
                <div className="min-w-0 lg:col-span-2">
                    <Card title="Changes" icon={FiClock} description="Newest first. Going back is saved as a new change, so you can undo that too.">
                        {!available && <p className="text-sm text-slate-600 dark:text-slate-300">History isn't kept when ScaleGuard uses a shared PostgreSQL database. Changing the configuration with a file still works.</p>}
                        {available && changes?.length === 0 && <p className="text-sm text-slate-600 dark:text-slate-300">Nothing has changed since the history began.</p>}
                        <ul className="divide-y divide-slate-200 dark:divide-white/[0.06]">
                            {changes?.map(c => (
                                <li key={`${c.node}${c.to}`} className="py-3 first:pt-0">
                                    <div className="flex flex-wrap items-center justify-between gap-2">
                                        <p className="text-xs text-slate-500 dark:text-slate-400" title={new Date(c.ts).toLocaleString()}>{new Date(c.ts).toLocaleString()} · {ago(c.ts)}{severalNodes && <> · <span className="font-mono">{c.node}</span></>}</p>
                                        <div className="flex gap-2">
                                            <Button size="sm" variant="outline" isDisabled={busy}
                                                onClick={() => plan("Undo this change", { to: c.before, rows: c.items.map(({ table, key }) => ({ table, key })) })}>Undo this</Button>
                                            <Button size="sm" variant="outline" isDisabled={busy} leftIcon={<FiRotateCcw />}
                                                onClick={() => plan(`Go back to before ${new Date(c.ts).toLocaleString()}`, { to: c.before })}>Go back to before</Button>
                                        </div>
                                    </div>
                                    <Items items={c.items} />
                                </li>
                            ))}
                        </ul>
                        {next && <Button size="sm" variant="outline" className="mt-3" onClick={() => load(next)}>Older changes</Button>}
                    </Card>
                </div>
                <div className="grid min-w-0 content-start gap-4">
                    <Card title="Automatic undo" icon={FiShield} description="Takes back a change by itself when requests get clearly worse right after it.">
                        <ToggleRow id="guard" label="Undo changes that break a route" checked={!!guard?.enabled} disabled={!guard || (!!guard.unavailable && !guard.enabled)} onChange={toggle}
                            description="Watches a route for 10 minutes after its route, target or servers change. It needs at least 50 requests before and after, and undoes when failures rise by 5 points and double, or answers get three times slower." />
                        {guard?.unavailable && <p className="mt-3 text-xs text-amber-700 dark:text-amber-300">{guard.unavailable}</p>}
                        {!!guard?.undone.length && (
                            <ul className="mt-4 space-y-3 border-t border-slate-200 pt-3 dark:border-white/[0.06]">
                                {guard.undone.map(u => (
                                    <li key={u.ts} className="text-xs text-slate-600 dark:text-slate-300">
                                        <p className="font-semibold text-slate-900 dark:text-white">{u.route} · {ago(u.ts)}</p>
                                        <p className="mt-0.5">{u.reason}</p>
                                        <Items items={u.changes} />
                                    </li>
                                ))}
                            </ul>
                        )}
                    </Card>
                    <Card title="Configuration as a file" icon={FiFileText} description="Download routes, targets and servers, edit them, and load the file back. You see what would change first.">
                        <div className="flex flex-wrap gap-2">
                            <Button size="sm" variant="outline" leftIcon={<FiDownload />} onClick={download}>Download</Button>
                            <Button size="sm" variant="outline" leftIcon={<FiUploadCloud />} isDisabled={busy} onClick={() => input.current?.click()}>Preview a file…</Button>
                        </div>
                        <input ref={input} type="file" accept=".json,application/json" className="sr-only" aria-label="Configuration file" tabIndex={-1} onChange={e => pick(e.target.files?.[0])} />
                        <p className="mt-3 text-xs text-slate-500 dark:text-slate-400">Anything the file leaves out of a section is removed. The file can hold header values such as API keys.</p>
                    </Card>
                </div>
            </div>
            {preview && (
                <Modal isOpen onClose={() => !busy && setPreview(null)} size="lg">
                    <div className="p-5">
                        <h2 className="text-base font-semibold text-slate-900 dark:text-white">{preview.title}</h2>
                        <p className="mt-1 text-sm text-slate-600 dark:text-slate-300">
                            {preview.changes.length === 0 ? "Nothing would change: the configuration is already like that." : `${preview.changes.length} change${preview.changes.length > 1 ? "s" : ""} would be made, on every node at once. Nothing has changed yet.`}
                        </p>
                        <div className="max-h-[55vh] overflow-y-auto"><Items items={preview.changes} /></div>
                        <div className="mt-5 flex justify-end gap-2">
                            <Button size="sm" variant="outline" isDisabled={busy} onClick={() => setPreview(null)}>{preview.changes.length ? "Cancel" : "Close"}</Button>
                            {preview.changes.length > 0 && <Button size="sm" tone="teal" isLoading={busy} onClick={apply}>Apply</Button>}
                        </div>
                    </div>
                </Modal>
            )}
        </div>
    );
}

function Items({ items }: { items: Item[] }) {
    return (
        <ul className="mt-2 space-y-2">
            {items.map(i => (
                <li key={i.table + i.key} className="text-xs">
                    <p className="flex flex-wrap items-center gap-2 text-slate-900 dark:text-white">
                        <Pill tone={ACTION[i.action].tone}>{ACTION[i.action].text}</Pill>
                        <span className="text-slate-500 dark:text-slate-400">{KINDS[i.table] || i.table}</span> <span className="break-all font-semibold">{i.name}</span>
                    </p>
                    {i.fields.map(f => (
                        <p key={f.field} className="mt-1 break-all pl-1 text-slate-600 dark:text-slate-300">
                            <span className="font-mono">{f.field}</span>: <span className="text-rose-700 dark:text-rose-300">{f.before ?? "not set"}</span> → <span className="text-emerald-700 dark:text-emerald-300">{f.after ?? "not set"}</span>
                        </p>
                    ))}
                </li>
            ))}
        </ul>
    );
}
