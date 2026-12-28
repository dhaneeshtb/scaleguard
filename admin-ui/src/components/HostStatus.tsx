import axios from "axios";
import { useCallback, useEffect, useState } from "react";
import { FiAlertTriangle, FiRefreshCw } from "react-icons/fi";
import { useAuth } from "../contexts/AuthContext";
import { ago } from "./ui/controls";

/**
 * A banner while the system hostname isn't working yet (no DNS record, pointing elsewhere, no certificate), with
 * "Check now". The server also rechecks every 30 minutes and requests the certificate once DNS is right.
 */
export default function HostStatus() {
    const { auth } = useAuth() as any;
    const [s, setS] = useState<any>(null);
    const [busy, setBusy] = useState(false);
    const [err, setErr] = useState<string | null>(null);
    const headers = { Authorization: auth?.data?.token };

    const load = useCallback(() => {
        if (!auth?.data) return;
        axios.get(`${auth.data.host}/systems/hoststatus?scaleguard=true`, { headers })
            .then(r => setS(r.data?.checkedAt ? r.data : null)).catch(() => setS(null));     // older servers answer {"properties":""}: show nothing
    }, [auth?.data?.host, auth?.data?.token]);

    useEffect(() => {
        load();
        const t = setInterval(load, 5 * 60_000);
        window.addEventListener("sg-hostname-saved", load);
        return () => { clearInterval(t); window.removeEventListener("sg-hostname-saved", load); };
    }, [load]);

    const recheck = async () => {
        setBusy(true); setErr(null);
        try { setS((await axios.post(`${auth.data.host}/systems/recheck?scaleguard=true`, {}, { headers })).data); }
        catch (e: any) { setErr(e?.response?.data?.message || "The check failed."); }
        finally { setBusy(false); }
    };

    if (!s || s.ok) return null;
    return (
        <div role="status" className="mx-auto mt-4 flex max-w-[1920px] flex-wrap items-start gap-4 px-4 sm:px-5">
            <div className="flex w-full flex-wrap items-center gap-4 rounded-xl border border-amber-500/30 bg-amber-500/[0.07] px-3 py-2 text-xs text-slate-700 dark:text-slate-200">
                <FiAlertTriangle className="shrink-0 text-amber-500" />
                <span className="min-w-0 flex-1 [overflow-wrap:anywhere]">
                    <b>System hostname not ready.</b> {s.message}
                    <span className="text-slate-500"> Checked {ago(s.checkedAt)}; rechecked every 30 minutes{s.autoCertificates === false ? "" : ", and the certificate is requested once it points here"}.</span>
                    {err && <span className="block text-rose-600 dark:text-rose-300">{err}</span>}
                </span>
                <button onClick={recheck} disabled={busy}
                    className="flex h-8 shrink-0 items-center gap-2 whitespace-nowrap rounded-lg border border-amber-500/40 px-3 text-xs font-medium text-amber-800 hover:bg-amber-500/10 disabled:opacity-50 dark:text-amber-200">
                    <FiRefreshCw className={busy ? "animate-spin" : ""} />{busy ? "Checking…" : "Check now"}
                </button>
            </div>
        </div>
    );
}
