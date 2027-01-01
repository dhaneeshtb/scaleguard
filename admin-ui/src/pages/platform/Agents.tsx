import { useCallback, useEffect, useMemo, useState } from "react";
import axios from "axios";
import { FiActivity, FiCheckCircle, FiCopy, FiCpu, FiEdit2, FiLayers, FiMinus, FiPlay, FiPlus, FiRefreshCw, FiSquare, FiTrash2 } from "react-icons/fi";
import { useAuth } from "../../contexts/AuthContext";
import { Card, Field, PageHeader, Pill, Segmented, ago, inputCls } from "../../components/ui/controls";
import { Ask, Confirm } from "../protection/blocking";
import { Modal, ModalCloseButton, Switch, useToast } from "../../components/ui/kit";

interface App { name: string; actions: string[]; status: string; running: boolean | null; address?: string; tunnel?: boolean; cpu?: number; mem?: number; of?: string }
interface Member { agentId: string; app?: string; address: string; online: boolean; running: boolean; leaving: boolean; backend: string; tunnel?: boolean; tunnelUp?: boolean }
interface Group { heal?: number; auto?: { min: number; max: number; target: number; load: number; cpu?: number; memory?: number }; app: string; count: number; hostGroup: string; paused: boolean; note: string; rolling: number; running: number; members: Member[] }
interface Agent { id: string; name: string; hostname: string; os: string; version: string; created: number; enabled: boolean; approved?: boolean; zone?: string; keyChanged?: number; rotating?: boolean; online: boolean; seen: number; apps: App[]; metrics?: { cpu?: number; cores?: number; memUsed?: number; memTotal?: number; diskUsed?: number; diskTotal?: number } }
interface Instruction { id: string; agentId: string; app: string; action: string; by: string; ip: string; state: string; output: string; issued: number; done: number; exitCode: number; cancel?: boolean }
interface Overview { approval?: boolean; agents?: Agent[]; activity?: Instruction[]; token?: string; fingerprint?: string; groups?: Group[]; hostGroups?: string[] }

const errText = (e: any, fb: string) => e?.response?.data?.message || fb;
const primary = "inline-flex h-10 items-center gap-2 rounded-xl bg-gradient-to-r from-teal-400 to-cyan-400 px-4 text-sm font-semibold text-slate-950 hover:brightness-110 disabled:opacity-50";
const small = "inline-flex items-center gap-1.5 text-xs font-semibold text-slate-500 hover:text-teal-600 disabled:cursor-not-allowed disabled:opacity-40 dark:hover:text-teal-300";
const th = "py-2 pr-4 text-left";
const td = "py-2.5 pr-4 align-top";
const RELEASE = "https://github.com/dhaneeshtb/scaleguard/releases/latest/download";
const size = (n: number) => n >= 2 ** 30 ? `${(n / 2 ** 30).toFixed(1)} GB` : `${Math.round(n / 2 ** 20)} MB`;
/** "3.2% CPU · 120 MB", from whichever of the two is known. */
const uses = (cpu?: number, mem?: number) => [cpu !== undefined && `${cpu}% CPU`, mem !== undefined && size(mem)].filter(Boolean).join(" · ");
const ICON: Record<string, React.ElementType> = { start: FiPlay, stop: FiSquare, restart: FiRefreshCw };

function Copyable({ text }: { text: string }) {
    const toast = useToast();
    return (
        <div className="relative">
            <pre className="overflow-x-auto rounded-lg bg-slate-950/90 p-3 pr-16 font-mono text-xs leading-relaxed text-slate-100">{text}</pre>
            <button className="absolute right-2 top-2 inline-flex items-center gap-1 rounded-md bg-white/10 px-2 py-1 text-2xs font-semibold text-slate-100 hover:bg-white/20"
                onClick={() => navigator.clipboard.writeText(text).then(() => toast({ title: "Copied", status: "success" }))}><FiCopy /> Copy</button>
        </div>
    );
}

/** The guide behind "Add agent": a name, then the three things to do on the other machine. The token is shown once. */
function AddAgent({ create, server, fingerprint, onClose }: { create: (name: string) => Promise<string | undefined>; server: string; fingerprint: string; onClose: () => void }) {
    const [name, setName] = useState("");
    const [token, setToken] = useState("");
    const [busy, setBusy] = useState(false);
    const [platform, setPlatform] = useState("linux-amd64");
    const mac = platform.startsWith("darwin");
    return (
        <Modal isOpen onClose={onClose} size="2xl" dismissable={false}>
            <ModalCloseButton onClick={onClose} />
            <div className="space-y-4 p-6">
                <h2 className="sg-title">Add an agent</h2>
                {!token ? <>
                    <p className="sg-caption">An agent is a small program you start on another machine. It connects out to this server, so nothing has to be opened on that machine, and it only ever runs the start, stop and restart commands written in its own configuration file there.</p>
                    <Field label="Name for the machine" htmlFor="ag-name"><input id="ag-name" className={`${inputCls} max-w-md`} value={name} onChange={e => setName(e.target.value)} placeholder="billing server 1" /></Field>
                    <div className="flex justify-end gap-3">
                        <button className={small} onClick={onClose}>Cancel</button>
                        <button className={primary} disabled={busy || !name.trim()} onClick={async () => { setBusy(true); const t = await create(name.trim()); setBusy(false); if (t) setToken(t); }}>Create enrolment key</button>
                    </div>
                </> : <>
                    <p className="sg-caption flex items-center gap-2"><FiCheckCircle className="text-teal-500" /> Do these three things on <b>{name}</b>. The key works once and for 15 minutes; it is not shown again.</p>
                    <div><div className="sg-label mb-1.5">That machine runs</div>
                        <Segmented id="ag-platform" size="sm" value={platform} onChange={setPlatform} options={[
                            { value: "linux-amd64", label: "Linux (Intel/AMD)" }, { value: "linux-arm64", label: "Linux (ARM)" },
                            { value: "darwin-arm64", label: "macOS (Apple silicon)" }, { value: "darwin-amd64", label: "macOS (Intel)" }]} /></div>
                    <div><div className="sg-label mb-1.5">1. Download the agent</div>
                        <Copyable text={`curl -fLo scaleguard-control-agent ${RELEASE}/scaleguard-control-agent-${platform}\nchmod +x scaleguard-control-agent`} /></div>
                    <div><div className="sg-label mb-1.5">2. Say which applications it may manage, in ~/.scaleguard-agent/apps.json</div>
                        <Copyable text={`mkdir -p ~/.scaleguard-agent && cat > ~/.scaleguard-agent/apps.json <<'EOF'\n{"apps": [\n${mac ? "" : `  {"name": "billing", "systemd": "billing.service"},\n`}  {"name": "shop",    "docker": "shop-web"},\n  {"name": "report",  "start": ["/opt/report/start.sh"], "stop": ["/opt/report/stop.sh"],\n                      "status": ["/opt/report/status.sh"],\n                      "address": "127.0.0.1:9000", "tunnel": true}\n]}\nEOF`} />
                        <p className="sg-caption mt-1.5">"address" and "tunnel" are optional: with them, a route can reach the application through the agent even when this server can't connect to that machine.</p></div>
                    <div><div className="sg-label mb-1.5">3. Start it</div>
                        <Copyable text={`./scaleguard-control-agent -server ${server} \\\n    -token ${token} \\\n    -fingerprint ${fingerprint}`} /></div>
                    <p className="sg-caption">The fingerprint makes the agent refuse any server but this one. It appears below as soon as it connects. Start it again later with no options; to keep it running after a restart, run it as a service.</p>
                    <div className="flex justify-end"><button className={primary} onClick={onClose}>Done</button></div>
                </>}
            </div>
        </Modal>
    );
}

/** Create or change an application group: which application, how many copies, on which machines, behind which backends. */
function GroupForm({ agents, hostGroups, taken, initial, save, onClose }: {
    agents: Agent[]; hostGroups: string[]; taken: string[]; initial?: Group; save: (body: any) => Promise<boolean>; onClose: () => void;
}) {
    const usable = (x: App) => ["start", "stop", "status"].every(k => x.actions.includes(k));
    const groupOf = (x: App) => x.of || x.name;          // copies made from "ports" in apps.json belong to the entry they came from
    const names = Array.from(new Set(agents.flatMap(a => a.apps.filter(usable).map(groupOf)))).filter(n => n === initial?.app || !taken.includes(n));
    type Row = { key: string; agent: Agent; offer?: App; name: string };
    const rowsFor = (name: string): Row[] => agents.flatMap(a => a.apps.filter(x => usable(x) && groupOf(x) === name).map(x => ({ key: `${a.id}|${x.name}`, agent: a, offer: x, name: x.name })));
    const [app, setApp] = useState(initial?.app || names[0] || "");
    const [count, setCount] = useState(String(initial?.count ?? 1));
    const [hostGroup, setHostGroup] = useState(initial?.hostGroup || "");
    const [newRoute, setNewRoute] = useState("");
    const all = (name: string) => Object.fromEntries(rowsFor(name).map(r => [r.key, r.offer!.address || ""]));
    const keyOf = (m: Member) => `${m.agentId}|${m.app || initial!.app}`;
    const [picked, setPicked] = useState<Record<string, string>>(initial ? Object.fromEntries(initial.members.map(m => [keyOf(m), m.address])) : all(names[0] || ""));
    // through the agent: offered where the machine's own apps.json allows it, and on by default there
    const [tunnels, setTunnels] = useState<Record<string, boolean>>(initial ? Object.fromEntries(initial.members.map(m => [keyOf(m), !!m.tunnel])) : {});
    const tunnelled = (r: Row) => tunnels[r.key] ?? !!r.offer?.tunnel;
    const [auto, setAuto] = useState(!!initial?.auto);
    const [min, setMin] = useState(String(initial?.auto?.min ?? 1));
    const [max, setMax] = useState(String(initial?.auto?.max ?? ""));
    const [target, setTarget] = useState(String(initial?.auto ? initial.auto.target || "" : 20));
    // restart a copy that stops answering: on for a new group that has a route, as it was left for an existing one
    const [heal, setHeal] = useState(initial ? !!initial.heal : true);
    const [healAfter, setHealAfter] = useState(String(initial?.heal || 30));
    const [cpu, setCpu] = useState(String(initial?.auto?.cpu || ""));
    const [memory, setMemory] = useState(String(initial?.auto?.memory || ""));
    const [busy, setBusy] = useState(false);
    const offered = rowsFor(app);
    // a chosen machine that is not connected lists no applications: it stays in the list all the same
    const rows = [...offered, ...Object.keys(picked).filter(k => !offered.some(r => r.key === k)).flatMap(k => {
        const [id, name] = k.split("|");
        const agent = agents.find(a => a.id === id);
        return agent ? [{ key: k, agent, name } as Row] : [];
    })];
    const several = rows.some(r => r.name !== app);
    const toggle = (r: Row) => {
        const next = { ...picked };
        if (next[r.key] !== undefined) delete next[r.key]; else next[r.key] = r.offer?.address || "";
        setPicked(next);
    };
    const digits = (set: (v: string) => void) => (e: React.ChangeEvent<HTMLInputElement>) => set(e.target.value.replace(/\D/g, ""));
    return (
        <Modal isOpen onClose={onClose} size="2xl" dismissable={false}>
            <ModalCloseButton onClick={onClose} />
            <div className="space-y-4 p-6">
                <h2 className="sg-title">{initial ? `Change ${initial.app}` : "Run an application on several machines"}</h2>
                <p className="sg-caption">ScaleGuard keeps the number of running copies you ask for: it starts a copy on another machine when one stops or its machine goes away, and takes a copy out of the load balancer before stopping it.</p>
                {names.length === 0 ? <p className="sg-body">No agent offers an application with start, stop and status yet. Add those three to an application in a machine's apps.json.</p> : <>
                    <div className="grid gap-3 sm:grid-cols-3">
                        <Field label="Application" htmlFor="gf-app">
                            <select id="gf-app" className={inputCls} value={app} disabled={!!initial} onChange={e => { setApp(e.target.value); setPicked(all(e.target.value)); }}>{names.map(n => <option key={n}>{n}</option>)}</select>
                        </Field>
                        <Field label="Copies to keep running" htmlFor="gf-count"><input id="gf-count" className={inputCls} inputMode="numeric" value={count} onChange={digits(setCount)} /></Field>
                        <Field label="Send requests through" htmlFor="gf-hg" hint="The backends of a route. Leave on None to only keep the copies running.">
                            <select id="gf-hg" className={inputCls} value={hostGroup} onChange={e => setHostGroup(e.target.value)}>
                                <option value="">None</option>{hostGroups.map(h => <option key={h}>{h}</option>)}<option value="+new">A new address…</option>
                            </select>
                        </Field>
                    </div>
                    {hostGroup === "+new" && <Field label="Address people will use" htmlFor="gf-route" hint={`A route named ${app} is made for it, with the copies as its backends. Change its other settings under Routes.`}>
                        <input id="gf-route" className={`${inputCls} max-w-md font-mono text-xs`} value={newRoute} onChange={e => setNewRoute(e.target.value.trim())} placeholder="https://shop.example.com" /></Field>}
                    <div>
                        <div className="sg-label mb-1.5">{several ? "Copies it may run (as apps.json on each machine lists them)" : "Machines it may run on (one copy each)"}</div>
                        {rows.length === 0 && <p className="sg-caption">No connected machine offers {app}.</p>}
                        {rows.map(r => (
                            <div key={r.key} className="flex flex-wrap items-center gap-3 border-t border-slate-200/70 py-2 first:border-t-0 dark:border-white/5">
                                <label className="flex w-56 items-center gap-2 text-sm"><input type="checkbox" checked={picked[r.key] !== undefined} onChange={() => toggle(r)} /> {r.agent.name}{r.name !== app && <span className="sg-caption font-mono">{r.name}</span>}{!r.agent.online && <Pill tone="muted">Not connected</Pill>}</label>
                                {picked[r.key] !== undefined && hostGroup && (r.offer?.tunnel || tunnels[r.key]) &&
                                    <label className="flex items-center gap-2 text-sm"><input type="checkbox" checked={tunnelled(r)} onChange={() => setTunnels({ ...tunnels, [r.key]: !tunnelled(r) })} /> Through the agent</label>}
                                {picked[r.key] !== undefined && hostGroup && tunnelled(r) && <span className="sg-caption">for a machine this server can't connect to: requests travel over the agent's own connection to {r.offer?.address || "the application"} there</span>}
                                {picked[r.key] !== undefined && hostGroup && !tunnelled(r) && <>
                                    <input aria-label={`Address of ${r.agent.name} ${r.name}`} className={`${inputCls} w-56 font-mono text-xs`} value={picked[r.key]} onChange={e => setPicked({ ...picked, [r.key]: e.target.value })} placeholder="10.0.0.5:8080" />
                                    <span className="sg-caption">{r.offer?.address ? `the machine says ${r.offer.address}` : "where this server reaches the copy"}</span>
                                </>}
                            </div>
                        ))}
                    </div>
                    {hostGroup && <div className="rounded-lg border border-slate-200 p-3 dark:border-white/10">
                        <label className="flex flex-wrap items-center gap-2 text-sm"><input type="checkbox" checked={heal} onChange={e => setHeal(e.target.checked)} /> Restart a copy that stops answering, after
                            <input aria-label="Seconds without an answer" className={`${inputCls} h-7 text-xs`} style={{ width: "4.5rem" }} inputMode="numeric" disabled={!heal} value={healAfter} onChange={digits(setHealAfter)} /> seconds</label>
                        <p className="sg-caption mt-1">A copy that is running but takes no connection (or fails the health check set on its backend) for that long is restarted, at most once every five minutes per copy. A copy that stops, or whose machine goes away, is always replaced.</p>
                    </div>}
                    <div className="rounded-lg border border-slate-200 p-3 dark:border-white/10">
                        <label className="flex items-center gap-2 text-sm"><input type="checkbox" checked={auto} onChange={e => setAuto(e.target.checked)} /> Change the number of copies with the load</label>
                        {auto && <>
                            <div className="mt-3 grid gap-3 sm:grid-cols-2">
                                <Field label="Fewest copies" htmlFor="gf-min" hint={hostGroup ? "0 lets it stop when idle: the next request starts it and waits for it." : undefined}><input id="gf-min" className={inputCls} inputMode="numeric" value={min} onChange={digits(setMin)} /></Field>
                                <Field label="Most copies" htmlFor="gf-max"><input id="gf-max" className={inputCls} inputMode="numeric" value={max} placeholder={String(Object.keys(picked).length)} onChange={digits(setMax)} /></Field>
                            </div>
                            <div className="sg-label mb-1.5 mt-3">Add a copy when any of these is passed (leave empty to not use one)</div>
                            <div className="grid gap-3 sm:grid-cols-3">
                                <Field label="Requests in progress per copy" htmlFor="gf-target" hint={hostGroup ? undefined : "Needs a route under Send requests through."}><input id="gf-target" className={inputCls} inputMode="numeric" disabled={!hostGroup} value={hostGroup ? target : ""} onChange={digits(setTarget)} /></Field>
                                <Field label="CPU of the machines, %" htmlFor="gf-cpu"><input id="gf-cpu" className={inputCls} inputMode="numeric" value={cpu} placeholder="e.g. 70" onChange={digits(setCpu)} /></Field>
                                <Field label="Memory of the machines, %" htmlFor="gf-mem"><input id="gf-mem" className={inputCls} inputMode="numeric" value={memory} placeholder="e.g. 80" onChange={digits(setMemory)} /></Field>
                            </div>
                            <p className="sg-caption mt-2">A copy is added as soon as one of them is passed. One is taken away only after three quiet minutes, one at a time. New copies go to the place with the fewest, then to the least busy machine.</p>
                        </>}
                    </div>
                    <div className="flex justify-end gap-3">
                        <button className={small} onClick={onClose}>Cancel</button>
                        <button className={primary} disabled={busy || !app || Object.keys(picked).length === 0 || (hostGroup === "+new" && !newRoute)} onClick={async () => {
                            setBusy(true);
                            const scale = { min: Number(min) || 0, max: Number(max) || Object.keys(picked).length, target: hostGroup ? Number(target) || 0 : 0, cpu: Number(cpu) || 0, memory: Number(memory) || 0 };
                            const ok = await save({
                                app, count: Number(count) || 0, ...(hostGroup === "+new" ? { newRoute } : { hostGroup }),
                                heal: hostGroup && heal ? Math.max(10, Number(healAfter) || 30) : 0,
                                auto: auto && (scale.target || scale.cpu || scale.memory) ? scale : { target: 0, cpu: 0, memory: 0 },
                                members: Object.entries(picked).map(([key, address]) => {
                                    const [agentId, name] = key.split("|"), row = rows.find(r => r.key === key);
                                    return { agentId, app: name, address: hostGroup ? address : "", tunnel: !!hostGroup && !!row && tunnelled(row) };
                                }),
                            });
                            setBusy(false);
                            if (ok) onClose();
                        }}>{initial ? "Save" : "Create"}</button>
                    </div>
                </>}
            </div>
        </Modal>
    );
}

export default function Agents() {
    const { auth } = useAuth() as any;
    const toast = useToast();
    const headers = useMemo(() => ({ Authorization: auth.data.token }), [auth]);
    const host = auth.data.host;
    const [data, setData] = useState<Overview | null>(null);
    const [adding, setAdding] = useState(false);
    const [ask, setAsk] = useState<Ask | null>(null);
    const [grouping, setGrouping] = useState<Group | "new" | null>(null);

    const api = useCallback(async (method: "get" | "post" | "delete", path: string, body?: any) =>
        (await axios({ method, url: `${host}/agents${path}?scaleguard=true`, data: body, headers })).data as Overview, [host, headers]);
    const fail = (e: any, fb: string) => toast({ title: errText(e, fb), status: "error", duration: 9000, isClosable: true });
    const load = useCallback(() => api("get", "").then(setData).catch(() => {}), [api]);
    useEffect(() => { load(); const t = setInterval(load, 4000); return () => clearInterval(t); }, [load]);

    if (!data) return null;
    const agents = data.agents || [], activity = data.activity || [];
    const nameOf = (id: string) => agents.find(a => a.id === id)?.name || id;
    const busy = (agentId: string, app: string) => activity.some(i => i.agentId === agentId && i.app === app && (i.state === "pending" || i.state === "sent" || i.state === "running"));
    const instruct = (a: Agent, app: App, action: string) => setAsk({
        title: `${action[0].toUpperCase() + action.slice(1)} ${app.name}?`, action: action[0].toUpperCase() + action.slice(1), danger: action !== "start", icon: ICON[action] || FiPlay, busyLabel: "Sending…",
        body: <>The agent on <b>{a.name}</b> runs the <b>{action}</b> command that machine has configured for <b>{app.name}</b>. The result appears under Activity.</>,
        run: async () => { try { setData(await api("post", `/${a.id}/instruct`, { app: app.name, action })); setAsk(null); } catch (e) { fail(e, "Couldn't send it"); } },
    });
    const groups = data.groups || [];
    const group = async (body: any) => { try { setData(await api("post", "/groups", body)); return true; } catch (e) { fail(e, "Couldn't save it"); return false; } };
    const remove = (a: Agent) => setAsk({
        title: `Remove ${a.name}?`, action: "Remove agent", danger: true, icon: FiTrash2, busyLabel: "Removing…",
        body: <>Its key stops working at once and it can no longer connect. The applications on that machine keep running; to connect it again, enrol it with a new key.</>,
        run: async () => { try { setData(await api("delete", `/${a.id}`)); setAsk(null); } catch (e) { fail(e, "Couldn't remove it"); } },
    });

    return (
        <div>
            <PageHeader icon={FiCpu} eyebrow="Platform" title="Agents"
                description="Start, stop and restart applications on other machines. Each machine runs an agent that connects out to this server and only carries out the commands its own configuration allows."
                actions={<div className="flex items-center gap-4">
                    <label className="flex items-center gap-2 text-xs text-slate-500" title="A newly enrolled agent can be seen here, but nothing is sent to it and it gets no tunnel until you approve it.">
                        <Switch aria-label="New agents need approval" checked={!!data.approval} onChange={async () => { try { setData(await api("post", "/settings", { approval: !data.approval })); } catch (e) { fail(e, "Couldn't change it"); } }} /> New agents need approval</label>
                    <button className={primary} onClick={() => setAdding(true)}><FiPlus /> Add agent</button></div>} />
            <div className="space-y-4">
                {agents.length === 0 && (
                    <Card>
                        <div className="mx-auto max-w-xl py-8 text-center">
                            <FiCpu className="mx-auto text-3xl text-teal-500" />
                            <h2 className="sg-heading mt-3">No agents yet</h2>
                            <p className="sg-caption mt-1">Add one for each machine whose applications you want to manage from here. The machine can be in a private network: the agent calls out, nothing calls in.</p>
                            <button className={`${primary} mt-5`} onClick={() => setAdding(true)}><FiPlus /> Add agent</button>
                        </div>
                    </Card>
                )}
                {agents.length > 0 && (
                    <Card title="Applications on several machines" icon={FiLayers} description="Keep a set number of copies of an application running across machines, with the load balancer following."
                        right={<button className={small} onClick={() => setGrouping("new")}><FiPlus /> New</button>}>
                        {groups.length === 0 && <p className="sg-caption">None yet. An application that several agents offer can be kept at a set number of copies.</p>}
                        {groups.map(g => (
                            <div key={g.app} className="border-t border-slate-200/70 py-3 first:border-t-0 first:pt-0 dark:border-white/5">
                                <div className="flex flex-wrap items-center justify-between gap-3">
                                    <div className="min-w-0">
                                        <div className="flex flex-wrap items-center gap-2"><span className="sg-subheading">{g.app}</span>
                                            {g.paused ? <Pill tone="muted">Paused</Pill> : g.running === g.count ? <Pill tone="good">{g.running} of {g.count} running</Pill> : <Pill tone="warn">{g.running} of {g.count} running</Pill>}
                                            {g.rolling > 0 && <Pill tone="info">Rolling restart</Pill>}</div>
                                        <div className="sg-caption">{g.note}{g.hostGroup ? ` Requests go through ${g.hostGroup}.` : ""}{g.heal ? ` A copy that stops answering for ${g.heal} s is restarted.` : ""}{g.auto ? ` Scales by load, ${g.auto.min} to ${g.auto.max} copies${g.auto.target ? `: ${g.auto.load} requests in progress now, ${g.auto.target} wanted per copy` : ""}${g.auto.cpu ? `; CPU kept under ${g.auto.cpu}%` : ""}${g.auto.memory ? `; memory under ${g.auto.memory}%` : ""}.` : ""}</div>
                                    </div>
                                    <div className="flex items-center gap-3">
                                        <span className="sg-caption">{g.auto ? "Copies (by load)" : "Copies"}</span>
                                        <button aria-label={`Fewer copies of ${g.app}`} className={small} disabled={!!g.auto || g.count <= 0} onClick={() => group({ app: g.app, count: g.count - 1 })}><FiMinus /></button>
                                        <span className="sg-subheading w-4 text-center tabular-nums">{g.count}</span>
                                        <button aria-label={`More copies of ${g.app}`} className={small} disabled={!!g.auto || g.count >= g.members.length} onClick={() => group({ app: g.app, count: g.count + 1 })}><FiPlus /></button>
                                        <button className={small} disabled={g.rolling > 0 || g.running === 0} onClick={() => setAsk({
                                            title: `Restart ${g.app} everywhere?`, action: "Rolling restart", danger: false, icon: FiRefreshCw, busyLabel: "Starting…",
                                            body: <>The running copies are restarted one machine after another. Each is taken out of the load balancer first and put back when it runs again, so the others keep answering.</>,
                                            run: async () => { try { setData(await api("post", `/groups/${g.app}/restart`)); setAsk(null); } catch (e) { fail(e, "Couldn't start it"); } },
                                        })}><FiRefreshCw /> Rolling restart</button>
                                        <button className={small} onClick={() => setGrouping(g)}><FiEdit2 /> Change</button>
                                        <Switch aria-label={`${g.app} kept running`} checked={!g.paused} onChange={() => group({ app: g.app, paused: !g.paused })} />
                                        <button className={small} onClick={() => setAsk({
                                            title: `Stop managing ${g.app}?`, action: "Remove group", danger: true, icon: FiTrash2, busyLabel: "Removing…",
                                            body: <>ScaleGuard no longer starts or stops copies of it, and the backends it added are removed. Copies that run now keep running.</>,
                                            run: async () => { try { setData(await api("delete", `/groups/${g.app}`)); setAsk(null); } catch (e) { fail(e, "Couldn't remove it"); } },
                                        })}><FiTrash2 /> Remove</button>
                                    </div>
                                </div>
                                <div className="mt-2 flex flex-wrap gap-2">
                                    {g.members.map(m => (
                                        <span key={`${m.agentId}|${m.app}`} className="inline-flex items-center gap-2 rounded-lg border border-slate-200 px-2.5 py-1 text-xs dark:border-white/10">
                                            {nameOf(m.agentId)}{m.app && m.app !== g.app && <span className="sg-caption font-mono">{m.app}</span>}
                                            {!m.online ? <Pill tone="bad">Not connected</Pill> : m.leaving ? <Pill tone="info">Finishing requests</Pill> : m.running ? <Pill tone="good">Running</Pill> : <Pill tone="muted">Stopped</Pill>}
                                            {(m.address || m.tunnel) && <span className="sg-caption font-mono">{m.tunnel ? (m.tunnelUp ? "through the agent" : "through the agent (not connected)") : m.address}{m.backend ? ` · ${m.backend === "healthy" ? "getting requests" : m.backend === "off" ? "out of rotation" : "failing its health check"}` : ""}</span>}
                                        </span>
                                    ))}
                                </div>
                            </div>
                        ))}
                    </Card>
                )}
                {agents.map(a => (
                    <Card key={a.id} title={a.name} description={`${a.hostname || "unknown machine"} · ${a.os}${a.online ? "" : a.seen ? ` · last seen ${ago(a.seen)}` : " · never connected"}`}
                        right={<div className="flex items-center gap-4">
                            {!a.enabled ? <Pill tone="muted">Switched off</Pill> : a.approved === false ? <Pill tone="warn">Waiting for approval</Pill> : a.online ? <Pill tone="good">Connected</Pill> : <Pill tone="bad">Not connected</Pill>}
                            {a.approved === false && a.enabled && <button className={small} onClick={async () => { try { setData(await api("post", `/${a.id}`, { approved: true })); } catch (e) { fail(e, "Couldn't approve it"); } }}><FiCheckCircle /> Approve</button>}
                            <Switch aria-label={`${a.name} on`} checked={a.enabled} onChange={async () => { try { setData(await api("post", `/${a.id}`, { enabled: !a.enabled })); } catch (e) { fail(e, "Couldn't change it"); } }} />
                            <button className={small} disabled={!a.enabled || a.rotating} title={a.rotating ? "Waiting for the agent to answer (needs agent 1.6 or newer)" : a.keyChanged ? `Key changed ${ago(a.keyChanged)}` : "The key it enrolled with"}
                                onClick={() => setAsk({
                                    title: `Give ${a.name} a new key?`, action: "New key", danger: false, icon: FiRefreshCw, busyLabel: "Asking…",
                                    body: <>The agent makes a new key on its machine with its next call and starts using it; from then on its old key is refused. Nothing has to be done on the machine, and running applications are not touched. Needs agent 1.6 or newer.</>,
                                    run: async () => { try { setData(await api("post", `/${a.id}/rotate`)); setAsk(null); } catch (e) { fail(e, "Couldn't ask for it"); } },
                                })}><FiRefreshCw /> {a.rotating ? "Changing key…" : "New key"}</button>
                            <button className={small} onClick={() => remove(a)}><FiTrash2 /> Remove</button>
                        </div>}>
                        <label className="sg-caption mb-2 flex items-center gap-2">Place
                            <input aria-label={`Place of ${a.name}`} className={`${inputCls} h-7 max-w-[12rem] text-xs`} defaultValue={a.zone || ""} placeholder="e.g. office, aws-mumbai"
                                onBlur={async e => { if (e.target.value.trim() !== (a.zone || "")) try { setData(await api("post", `/${a.id}`, { zone: e.target.value.trim() })); } catch (err) { fail(err, "Couldn't save it"); } }} />
                            <span>copies of an application are spread over places</span></label>
                        {a.online && a.metrics?.memTotal !== undefined && <p className="sg-caption mb-2">
                            {[a.metrics.cpu !== undefined && `CPU ${a.metrics.cpu}%${a.metrics.cores ? ` of ${a.metrics.cores} cores` : ""}`,
                                `Memory ${size(a.metrics.memUsed || 0)} of ${size(a.metrics.memTotal)}`,
                                a.metrics.diskTotal !== undefined && `Disk ${size(a.metrics.diskUsed || 0)} of ${size(a.metrics.diskTotal)}`].filter(Boolean).join(" · ")}</p>}
                        {a.apps.length === 0 ? <p className="sg-caption">{a.online ? "This agent offers no applications." : "The applications appear when the agent connects."}</p> : (
                            <table className="w-full">
                                <thead><tr><th className={th}>Application</th><th className={th}>State</th><th className={th}>Says</th><th className={th}>Uses</th><th className={th}>Requests reach it</th><th className={th} /></tr></thead>
                                <tbody>{a.apps.map(app => (
                                    <tr key={app.name} className="border-t border-slate-200/70 dark:border-white/5">
                                        <td className={`${td} sg-subheading`}>{app.name}</td>
                                        <td className={td}>{busy(a.id, app.name) ? <Pill tone="info">Working…</Pill> : app.running === null ? <Pill tone="muted">Unknown</Pill> : app.running ? <Pill tone="good">Running</Pill> : <Pill tone="warn">Stopped</Pill>}</td>
                                        <td className={`${td} sg-caption font-mono`}>{app.status}</td>
                                        <td className={`${td} sg-caption whitespace-nowrap`}>{uses(app.cpu, app.mem)}</td>
                                        <td className={`${td} whitespace-nowrap`}>{(() => {
                                            // how a route reaches this application, if a group put it behind one
                                            const g = groups.find(x => x.hostGroup && x.members.some(m => m.agentId === a.id && (m.app || x.app) === app.name));
                                            const m = g?.members.find(m => m.agentId === a.id && (m.app || g.app) === app.name);
                                            if (m?.tunnel) return <span className="inline-flex items-center gap-2"><Pill tone={m.tunnelUp ? "good" : "warn"}>{m.tunnelUp ? "Tunnelled" : "Tunnel not connected"}</Pill><span className="sg-caption">through this agent, via {g!.hostGroup}</span></span>;
                                            if (m) return <span className="inline-flex items-center gap-2"><Pill tone="info">Direct</Pill><span className="sg-caption font-mono">{m.address}</span></span>;
                                            return <span className="sg-caption">{app.tunnel ? "Not behind a route (tunnel allowed)" : app.address ? "Not behind a route" : ""}</span>;
                                        })()}</td>
                                        <td className={`${td} whitespace-nowrap text-right`}>
                                            {["start", "stop", "restart"].filter(x => app.actions.includes(x)).map(x => {
                                                const Icon = ICON[x];
                                                return <button key={x} className={`${small} ml-4 capitalize`} disabled={!a.online || !a.enabled || busy(a.id, app.name)} onClick={() => instruct(a, app, x)}><Icon /> {x}</button>;
                                            })}
                                        </td>
                                    </tr>))}</tbody>
                            </table>
                        )}
                    </Card>
                ))}
                {activity.length > 0 && (
                    <Card title="Activity" icon={FiActivity} description="Every instruction sent to an agent, who sent it, and what the machine answered.">
                        <div className="overflow-x-auto">
                            <table className="w-full">
                                <thead><tr><th className={th}>When</th><th className={th}>Agent</th><th className={th}>Action</th><th className={th}>By</th><th className={th}>Result</th><th className={th}>Output</th></tr></thead>
                                <tbody>{activity.map(i => (
                                    <tr key={i.id} className="border-t border-slate-200/70 dark:border-white/5">
                                        <td className={`${td} sg-caption whitespace-nowrap`}>{ago(i.issued)}</td>
                                        <td className={td}>{nameOf(i.agentId)}</td>
                                        <td className={`${td} whitespace-nowrap`}><span className="capitalize">{i.action}</span> {i.app}</td>
                                        <td className={`${td} sg-caption`}>{i.by || "admin"}{i.ip ? ` · ${i.ip}` : ""}</td>
                                        <td className={td}>{i.state === "done" ? (i.exitCode === 0 ? <Pill tone="good">Done</Pill> : <Pill tone="bad">Failed ({i.exitCode})</Pill>)
                                            : i.state === "expired" ? <span title="The agent did not collect it within a minute, so it was withdrawn."><Pill tone="warn">Not collected</Pill></span>
                                            : i.state === "lost" ? <span title="The agent collected it but never said it started."><Pill tone="bad">Not started</Pill></span>
                                            : i.state === "timeout" ? <span title="The agent started it and did not answer within the action's time limit."><Pill tone="bad">No answer</Pill></span>
                                            : i.state === "cancelled" ? <span title="An admin stopped it."><Pill tone="muted">Cancelled</Pill></span>
                                            : <span className="inline-flex items-center gap-3">{i.state === "running" ? <Pill tone="info">{i.cancel ? "Stopping…" : "Running…"}</Pill> : <Pill tone="info">{i.cancel ? "Stopping…" : "Waiting for the agent…"}</Pill>}
                                                {!i.cancel && <button className={small} onClick={async () => { try { setData(await api("post", `/instructions/${i.id}/cancel`)); } catch (e) { fail(e, "Couldn't cancel it"); } }}>Cancel</button>}</span>}</td>
                                        <td className={`${td} sg-caption max-w-md truncate font-mono`} title={i.output}>{i.output}</td>
                                    </tr>))}</tbody>
                            </table>
                        </div>
                    </Card>
                )}
            </div>
            {adding && <AddAgent server={host} fingerprint={data.fingerprint || ""} onClose={() => { setAdding(false); load(); }}
                create={async name => { try { const o = await api("post", "/tokens", { name }); return o.token; } catch (e) { fail(e, "Couldn't create the key"); } }} />}
            {grouping && <GroupForm agents={agents} hostGroups={data.hostGroups || []} taken={groups.map(g => g.app)} initial={grouping === "new" ? undefined : grouping} save={group} onClose={() => setGrouping(null)} />}
            {ask && <Confirm ask={ask} onClose={() => setAsk(null)} wide />}
        </div>
    );
}
