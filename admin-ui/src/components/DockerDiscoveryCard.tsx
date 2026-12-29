import React, { useEffect, useState } from 'react';
import axios from 'axios';
import { FiBox, FiInfo, FiAlertTriangle } from 'react-icons/fi';
import { useAuth } from '../contexts/AuthContext';

type DockerRoute = { host: string; path: string; containers: string[]; servers: string[] };
type DockerStatus = { enabled: boolean; checkedAt?: number; routes?: DockerRoute[]; skipped?: string[]; error?: string };

// What Docker label discovery found (GET /docker, docs/DOCKER.md): the routes it made, and the containers it skipped and why
function DockerDiscoveryCard() {
    const { auth } = useAuth() as any;
    // primitives, so a new auth object with the same host and token does not restart the timer
    const host: string | undefined = auth?.data?.host;
    const token: string | undefined = auth?.data?.token;
    const [status, setStatus] = useState<DockerStatus | null>(null);
    const [failed, setFailed] = useState(false);

    useEffect(() => {
        if (!host || !token) return;
        let cancelled = false;
        const load = () => {
            axios.get(`${host}/docker?scaleguard=true`, { headers: { Authorization: token } })
                .then(r => { if (!cancelled) { setStatus(r.data); setFailed(false); } })
                .catch(() => { if (!cancelled) setFailed(true); });
        };
        load();
        const timer = window.setInterval(load, 10000);
        return () => { cancelled = true; window.clearInterval(timer); };
    }, [host, token]);

    const routes: DockerRoute[] = Array.isArray(status?.routes) ? status!.routes! : [];
    const skipped: string[] = Array.isArray(status?.skipped) ? status!.skipped! : [];
    const lists = (r: DockerRoute) => ({
        containers: Array.isArray(r.containers) ? r.containers : [],
        servers: Array.isArray(r.servers) ? r.servers : [],
    });

    return (
        <section className="sg-card p-4 sm:p-4 min-w-0">
            <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex min-w-0 items-center gap-2">
                    <FiBox className="shrink-0 text-cyan-500 dark:text-cyan-300" />
                    <h2 className="text-sm font-semibold text-slate-900 dark:text-white">Docker discovery</h2>
                </div>
                {status?.enabled && status.checkedAt ? (
                    <span className="text-2xs text-slate-500 dark:text-slate-400">checked {new Date(status.checkedAt).toLocaleTimeString()}</span>
                ) : null}
            </div>

            {!status && !failed && <div className="mt-3 h-12 animate-pulse rounded bg-slate-200 dark:bg-white/[0.06]" />}
            {failed && !status && <p className="mt-3 text-xs text-slate-500 dark:text-slate-400">Could not read Docker discovery status.</p>}
            {failed && status && (
                <p className="mt-3 flex items-start gap-2 text-xs text-amber-700 dark:text-amber-300">
                    <FiAlertTriangle className="mt-0.5 shrink-0" />
                    <span className="min-w-0 break-words">Could not refresh. Showing the data from {status.checkedAt ? new Date(status.checkedAt).toLocaleTimeString() : 'an earlier check'}.</span>
                </p>
            )}

            {status && !status.enabled && (
                <p className="mt-3 flex items-start gap-2 text-xs text-slate-500 dark:text-slate-400">
                    <FiInfo className="mt-0.5 shrink-0" />
                    <span className="min-w-0 break-words">Discovery is off. Start ScaleGuard with <code className="break-all">-Dscaleguard.docker=true</code> to route containers labelled <code className="break-all">scaleguard.host</code>.</span>
                </p>
            )}

            {status?.enabled && status.error && (
                <p className="mt-3 flex items-start gap-2 text-xs text-amber-700 dark:text-amber-300">
                    <FiAlertTriangle className="mt-0.5 shrink-0" />
                    <span className="min-w-0 break-words">{status.error}</span>
                </p>
            )}

            {status?.enabled && (
                <div className="mt-3 space-y-3">
                    <div>
                        <p className="sg-eyebrow mb-1">Routes ({routes.length})</p>
                        {routes.length === 0
                            ? <p className="text-xs text-slate-500 dark:text-slate-400">No labelled containers are running.</p>
                            : <ul className="space-y-2">
                                {routes.map((r, i) => {
                                    const { containers, servers } = lists(r);
                                    return (
                                    <li key={`${r.host}${r.path}#${i}`} className="min-w-0 rounded-lg border border-slate-200/80 px-3 py-2 dark:border-white/[0.06]">
                                        <p className="break-all text-xs font-semibold text-slate-900 dark:text-white">{r.host}{r.path}</p>
                                        <p className="break-all text-2xs text-slate-500 dark:text-slate-400">
                                            {containers.length} {containers.length === 1 ? 'container' : 'containers'} → {servers.join(', ') || 'no servers'}
                                        </p>
                                    </li>
                                    );
                                })}
                            </ul>}
                    </div>
                    {skipped.length > 0 && (
                        <div>
                            <p className="sg-eyebrow mb-1">Skipped ({skipped.length})</p>
                            <ul className="space-y-1">
                                {skipped.map((s, i) => (
                                    <li key={i} className="break-words text-xs text-slate-600 dark:text-slate-300">{s}</li>
                                ))}
                            </ul>
                        </div>
                    )}
                </div>
            )}
        </section>
    );
}

export default DockerDiscoveryCard;
