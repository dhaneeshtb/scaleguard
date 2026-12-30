import { useCallback, useEffect, useMemo, useState } from "react";
import axios from "axios";
import { FiActivity, FiCheckCircle, FiCopy, FiCpu, FiPlay, FiPlus, FiRefreshCw, FiSquare, FiTrash2 } from "react-icons/fi";
import { useAuth } from "../../contexts/AuthContext";
import { Card, Field, PageHeader, Pill, ago, inputCls } from "../../components/ui/controls";
import { Ask, Confirm } from "../protection/blocking";
import { Modal, ModalCloseButton, Switch, useToast } from "../../components/ui/kit";

interface App { name: string; actions: string[]; status: string; running: boolean | null }
interface Agent { id: string; name: string; hostname: string; os: string; version: string; created: number; enabled: boolean; online: boolean; seen: number; apps: App[] }
interface Instruction { id: string; agentId: string; app: string; action: string; by: string; ip: string; state: string; output: string; issued: number; done: number; exitCode: number }
interface Overview { agents?: Agent[]; activity?: Instruction[]; token?: string; fingerprint?: string }

const errText = (e: any, fb: string) => e?.response?.data?.message || fb;
const primary = "inline-flex h-10 items-center gap-2 rounded-xl bg-gradient-to-r from-teal-400 to-cyan-400 px-4 text-sm font-semibold text-slate-950 hover:brightness-110 disabled:opacity-50";
const small = "inline-flex items-center gap-1.5 text-xs font-semibold text-slate-500 hover:text-teal-600 disabled:cursor-not-allowed disabled:opacity-40 dark:hover:text-teal-300";
const th = "py-2 pr-4 text-left";
const td = "py-2.5 pr-4 align-top";
const RELEASE = "https://github.com/dhaneeshtb/scaleguard/releases/latest/download";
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
    return (
        <Modal isOpen onClose={onClose} size="xl" dismissable={false}>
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
                    <div><div className="sg-label mb-1.5">1. Download the agent</div>
                        <Copyable text={`curl -fLo scaleguard-control-agent ${RELEASE}/scaleguard-control-agent-linux-amd64\nchmod +x scaleguard-control-agent     # arm64 machines: …-linux-arm64`} /></div>
                    <div><div className="sg-label mb-1.5">2. Say which applications it may manage, in ~/.scaleguard-agent/apps.json</div>
                        <Copyable text={`mkdir -p ~/.scaleguard-agent && cat > ~/.scaleguard-agent/apps.json <<'EOF'\n{"apps": [\n  {"name": "billing", "systemd": "billing.service"},\n  {"name": "shop",    "docker": "shop-web"},\n  {"name": "report",  "start": ["/opt/report/start.sh"], "stop": ["/opt/report/stop.sh"],\n                      "status": ["/opt/report/status.sh"]}\n]}\nEOF`} /></div>
                    <div><div className="sg-label mb-1.5">3. Start it</div>
                        <Copyable text={`./scaleguard-control-agent -server ${server} \\\n    -token ${token} \\\n    -fingerprint ${fingerprint}`} /></div>
                    <p className="sg-caption">The fingerprint makes the agent refuse any server but this one. It appears below as soon as it connects. Start it again later with no options; to keep it running after a restart, run it as a service.</p>
                    <div className="flex justify-end"><button className={primary} onClick={onClose}>Done</button></div>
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
    const remove = (a: Agent) => setAsk({
        title: `Remove ${a.name}?`, action: "Remove agent", danger: true, icon: FiTrash2, busyLabel: "Removing…",
        body: <>Its key stops working at once and it can no longer connect. The applications on that machine keep running; to connect it again, enrol it with a new key.</>,
        run: async () => { try { setData(await api("delete", `/${a.id}`)); setAsk(null); } catch (e) { fail(e, "Couldn't remove it"); } },
    });

    return (
        <div>
            <PageHeader icon={FiCpu} eyebrow="Platform" title="Agents"
                description="Start, stop and restart applications on other machines. Each machine runs an agent that connects out to this server and only carries out the commands its own configuration allows."
                actions={<button className={primary} onClick={() => setAdding(true)}><FiPlus /> Add agent</button>} />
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
                {agents.map(a => (
                    <Card key={a.id} title={a.name} description={`${a.hostname || "unknown machine"} · ${a.os}${a.online ? "" : a.seen ? ` · last seen ${ago(a.seen)}` : " · never connected"}`}
                        right={<div className="flex items-center gap-4">
                            {!a.enabled ? <Pill tone="muted">Switched off</Pill> : a.online ? <Pill tone="good">Connected</Pill> : <Pill tone="bad">Not connected</Pill>}
                            <Switch aria-label={`${a.name} on`} checked={a.enabled} onChange={async () => { try { setData(await api("post", `/${a.id}`, { enabled: !a.enabled })); } catch (e) { fail(e, "Couldn't change it"); } }} />
                            <button className={small} onClick={() => remove(a)}><FiTrash2 /> Remove</button>
                        </div>}>
                        {a.apps.length === 0 ? <p className="sg-caption">{a.online ? "This agent offers no applications." : "The applications appear when the agent connects."}</p> : (
                            <table className="w-full">
                                <thead><tr><th className={th}>Application</th><th className={th}>State</th><th className={th}>Says</th><th className={th} /></tr></thead>
                                <tbody>{a.apps.map(app => (
                                    <tr key={app.name} className="border-t border-slate-200/70 dark:border-white/5">
                                        <td className={`${td} sg-subheading`}>{app.name}</td>
                                        <td className={td}>{busy(a.id, app.name) ? <Pill tone="info">Working…</Pill> : app.running === null ? <Pill tone="muted">Unknown</Pill> : app.running ? <Pill tone="good">Running</Pill> : <Pill tone="warn">Stopped</Pill>}</td>
                                        <td className={`${td} sg-caption font-mono`}>{app.status}</td>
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
                                            : i.state === "running" ? <Pill tone="info">Running…</Pill> : <Pill tone="info">Waiting for the agent…</Pill>}</td>
                                        <td className={`${td} sg-caption max-w-md truncate font-mono`} title={i.output}>{i.output}</td>
                                    </tr>))}</tbody>
                            </table>
                        </div>
                    </Card>
                )}
            </div>
            {adding && <AddAgent server={host} fingerprint={data.fingerprint || ""} onClose={() => { setAdding(false); load(); }}
                create={async name => { try { const o = await api("post", "/tokens", { name }); return o.token; } catch (e) { fail(e, "Couldn't create the key"); } }} />}
            {ask && <Confirm ask={ask} onClose={() => setAsk(null)} />}
        </div>
    );
}
