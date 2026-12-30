import { Link, useLocation, useNavigate } from "react-router-dom";
import { useCallback, useEffect, useLayoutEffect, useMemo, useState } from "react";
import { AnimatePresence, motion } from "framer-motion";
import { Menu, Tooltip } from './components/ui/kit';
import axios from "axios";
import {
    FiActivity, FiBarChart2, FiHeart, FiChevronsLeft, FiChevronsRight, FiCommand, FiGlobe, FiLock, FiLogOut,
    FiMenu, FiMoon, FiSearch, FiShield, FiSun, FiX, FiZap, FiChevronDown, FiSliders, FiKey, FiServer, FiRepeat, FiCopy, FiTrendingUp, FiSlash, FiArchive, FiBell, FiClock, FiUserCheck, FiLayout, FiCpu, FiShare2,
} from "react-icons/fi";
import { HiSparkles } from "react-icons/hi2";
import type { IconType } from "react-icons";
import { useAuth } from "./contexts/AuthContext";
import useThemeContext from "./contexts/Themeprovider";
import useSystemContext from "./contexts/SystemContext";
import { ConfigureSystem } from "./components/ConfigureSystem";
import HostStatus from "./components/HostStatus";
import CommandPalette, { Command } from "./components/CommandPalette";

interface LayoutProps {
    children: React.ReactNode;
}

interface NavLink { to: string; label: string; icon: IconType; match?: string[] }

const navSections: { title: string; links: NavLink[] }[] = [
    {
        title: "Traffic",
        links: [
            { to: "/home", label: "Overview", icon: FiActivity, match: ["/home", "/managehost", "/hostgroups"] },
            { to: "/assistant", label: "Assistant", icon: FiCpu },
            { to: "/insights", label: "Platform Insights", icon: HiSparkles },
            { to: "/analytics", label: "Analytics", icon: FiBarChart2 },
            { to: "/seo", label: "SEO & AEO", icon: FiTrendingUp },
            { to: "/backends", label: "Backend health", icon: FiHeart },
            { to: "/replay", label: "Record & replay", icon: FiRepeat },
            { to: "/geo", label: "Visitor map", icon: FiGlobe },
            { to: "/mirrors", label: "Mirroring", icon: FiCopy },
            { to: "/asyncengines", label: "Async Engines", icon: FiZap },
        ],
    },
    {
        title: "Protect",
        links: [
            { to: "/firewall", label: "Firewall (WAF)", icon: FiShield },
            { to: "/ratelimit", label: "Rate limiting", icon: FiSliders },
            { to: "/blocked", label: "Blocked IPs", icon: FiSlash },
            { to: "/security", label: "App Security", icon: FiKey },
            { to: "/audit", label: "Admin sign-ins", icon: FiUserCheck },
        ],
    },
    {
        title: "Edge",
        links: [
            { to: "/certificates", label: "Certificates", icon: FiLock },
            { to: "/dns", label: "DNS", icon: FiGlobe },
        ],
    },
    {
        title: "Platform",
        links: [
            { to: "/alerts", label: "Alerts", icon: FiBell },
            { to: "/sites", label: "Sites", icon: FiLayout },
            { to: "/storage", label: "Storage Manager", icon: FiShare2 },
            { to: "/agents", label: "Agents", icon: FiCpu },
            { to: "/functions", label: "Cloud functions", icon: FiZap },
            { to: "/cluster", label: "Cluster", icon: FiServer },
            { to: "/history", label: "Configuration history", icon: FiClock },
            { to: "/backup", label: "Backup & restore", icon: FiArchive },
        ],
    },
];

const allLinks = navSections.flatMap(s => s.links);

type PlaneStatus = { state: "checking" | "online" | "offline"; latency?: number };

/** Measures round-trip time to the control plane so the shell always shows real connectivity. */
function useControlPlane(auth: any): PlaneStatus {
    const [status, setStatus] = useState<PlaneStatus>({ state: "checking" });
    useEffect(() => {
        if (!auth?.data) return;
        let cancelled = false;
        const ping = async () => {
            const t0 = performance.now();
            try {
                await axios.get(auth.data.host + "/systems", { headers: { Authorization: auth.data.token }, timeout: 8000 });
                if (!cancelled) setStatus({ state: "online", latency: Math.round(performance.now() - t0) });
            } catch {
                if (!cancelled) setStatus({ state: "offline" });
            }
        };
        ping();
        const id = setInterval(ping, 30000);
        return () => { cancelled = true; clearInterval(id); };
    }, [auth?.data]);
    return status;
}

const Layout: React.FC<LayoutProps> = ({ children }) => {
    const [mobileOpen, setMobileOpen] = useState(false);
    const [paletteOpen, setPaletteOpen] = useState(false);
    const [collapsed, setCollapsed] = useState<boolean>(() => {
        try { return localStorage.getItem("sg.sidebar") === "collapsed"; } catch { return false; }
    });
    const { auth, setAuthData } = useAuth() as any;
    const { theme, setTheme } = useThemeContext();
    const { properties } = useSystemContext() as any;
    const location = useLocation();
    const navigate = useNavigate();
    const plane = useControlPlane(auth);

    useEffect(() => {
        try { localStorage.setItem("sg.sidebar", collapsed ? "collapsed" : "expanded"); } catch { /* ignore */ }
    }, [collapsed]);

    // The console runs on a smaller rem (see .sg-compact in index.css); the landing and sign-in pages keep the normal one.
    useLayoutEffect(() => {
        document.documentElement.classList.add("sg-compact");
        return () => document.documentElement.classList.remove("sg-compact");
    }, []);

    useEffect(() => { setMobileOpen(false); }, [location.pathname]);

    useEffect(() => {
        const onKey = (e: KeyboardEvent) => {
            if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") {
                e.preventDefault();
                setPaletteOpen(o => !o);
            }
        };
        window.addEventListener("keydown", onKey);
        return () => window.removeEventListener("keydown", onKey);
    }, []);

    const logout = useCallback(() => {
        localStorage.removeItem("authData");
        setAuthData({ data: null });
    }, [setAuthData]);

    const toggleTheme = useCallback(() => setTheme(theme === "dark" ? "light" : "dark"), [theme, setTheme]);

    const isActive = (link: NavLink) =>
        (link.match || [link.to]).some(p => location.pathname.startsWith(p));

    const current = allLinks.find(isActive);
    const hostname = properties?.hostName?.value || "ScaleGuard";
    const username: string = auth?.data?.username || "admin";

    const commands: Command[] = useMemo(() => [
        ...allLinks.map(l => ({ id: l.to, label: l.label, group: "Navigate", icon: l.icon, hint: l.to, run: () => navigate(l.to) })),
        { id: "theme", label: theme === "dark" ? "Switch to light theme" : "Switch to dark theme", group: "Actions", icon: theme === "dark" ? FiSun : FiMoon, run: toggleTheme },
        { id: "collapse", label: collapsed ? "Expand sidebar" : "Collapse sidebar", group: "Actions", icon: collapsed ? FiChevronsRight : FiChevronsLeft, run: () => setCollapsed(c => !c) },
        { id: "logout", label: "Sign out", group: "Account", icon: FiLogOut, run: logout },
    ], [navigate, theme, toggleTheme, collapsed, logout]);

    const sidebarWidth = collapsed ? "md:w-[56px]" : "md:w-[200px]";
    const contentPad = collapsed ? "md:pl-[56px]" : "md:pl-[200px]";

    const renderSidebar = (compact: boolean) => (
        <div className="flex h-full flex-col">
            {/* Brand */}
            <div className={`flex h-14 items-center ${compact ? "justify-center" : "gap-2.5 px-3.5"}`}>
                <Link to="/home" className="group flex items-center gap-2.5">
                    <span className="relative flex h-8 w-8 items-center justify-center rounded-lg bg-gradient-to-br from-teal-400/20 to-violet-500/20 ring-1 ring-inset ring-white/10">
                        <img src={`${process.env.PUBLIC_URL}/lb.svg`} alt="" className="h-6 w-6 transition-transform duration-500 group-hover:rotate-[20deg]" />
                    </span>
                    {!compact && (
                        <span className="leading-none">
                            <span className="block text-base font-bold tracking-tight text-slate-900 dark:text-white">ScaleGuard</span>
                            <span className="mt-0.5 block text-2xs font-medium uppercase tracking-[0.18em] text-teal-600 dark:text-teal-300/80">Control plane</span>
                        </span>
                    )}
                </Link>
            </div>

            {/* Search trigger */}
            <div className={compact ? "px-2" : "px-3"}>
                <button
                    onClick={() => setPaletteOpen(true)}
                    className={`group flex w-full items-center gap-2.5 rounded-xl border border-slate-200 bg-white/60 text-slate-500 transition-colors hover:border-teal-400/40 hover:text-slate-700 dark:border-white/[0.07] dark:bg-white/[0.03] dark:text-slate-400 dark:hover:text-slate-200 ${compact ? "h-10 justify-center" : "h-10 px-3"}`}
                    aria-label="Open command palette"
                >
                    <FiSearch className="text-base" />
                    {!compact && <>
                        <span className="flex-1 text-left text-xs">Search…</span>
                        <span className="flex items-center gap-0.5"><span className="sg-kbd"><FiCommand className="text-2xs" /></span><span className="sg-kbd">K</span></span>
                    </>}
                </button>
            </div>

            {/* Nav */}
            <nav className="mt-3 flex-1 space-y-4 overflow-y-auto px-2 pb-2">
                {navSections.map(section => (
                    <div key={section.title}>
                        {!compact
                            ? <p className="mb-1.5 px-2.5 text-[10.5px] font-medium uppercase leading-4 tracking-[0.14em] text-slate-400 dark:text-slate-500">{section.title}</p>
                            : <div className="mx-auto mb-1 h-px w-6 bg-slate-200 dark:bg-white/10" />}
                        <div>
                            {section.links.map(link => {
                                const active = isActive(link);
                                const Icon = link.icon;
                                const item = (
                                    <Link
                                        key={link.to}
                                        to={link.to}
                                        className={`group relative flex items-center rounded-lg text-xs leading-none transition-colors ${compact ? "h-8 justify-center" : "h-[26px] gap-2.5 whitespace-nowrap px-2.5"} ${active
                                            ? "font-medium text-slate-900 dark:text-white"
                                            : "font-normal text-slate-600 hover:bg-slate-100 hover:text-slate-900 dark:text-slate-300/90 dark:hover:bg-white/[0.05] dark:hover:text-white"}`}
                                    >
                                        {active && (
                                            <motion.span
                                                layoutId="sg-nav-active"
                                                className="absolute inset-0 rounded-lg bg-slate-900/[0.06] dark:bg-white/[0.08]"
                                                transition={{ type: "spring", stiffness: 420, damping: 34 }}
                                            />
                                        )}
                                        {active && <span className="absolute -left-2 top-[5px] h-4 w-[2px] rounded-r-full bg-teal-500 dark:bg-teal-300" />}
                                        <Icon className={`relative shrink-0 text-[15px] ${active ? "text-teal-600 dark:text-teal-300" : "text-slate-400 group-hover:text-slate-600 dark:text-slate-500 dark:group-hover:text-slate-300"}`} />
                                        {!compact && <span className="relative min-w-0 truncate">{link.label}</span>}
                                    </Link>
                                );
                                return compact
                                    ? <Tooltip key={link.to} label={link.label} placement="right">{item}</Tooltip>
                                    : item;
                            })}
                        </div>
                    </div>
                ))}
            </nav>

            {/* Control plane status */}
            <div className={compact ? "px-2 pb-1.5" : "px-2 pb-1.5"}>
                {compact ? (
                    <Tooltip label={plane.state === "online" ? `Control plane · ${plane.latency} ms` : plane.state === "offline" ? "Control plane unreachable" : "Checking control plane…"} placement="right">
                        <div className="flex h-8 items-center justify-center"><StatusDot state={plane.state} /></div>
                    </Tooltip>
                ) : (
                    <div className="sg-card overflow-hidden px-2.5 py-2">
                        <div className="flex items-center justify-between">
                            <span className="sg-eyebrow">Control plane</span>
                            <StatusDot state={plane.state} />
                        </div>
                        <p className="mt-1 truncate text-xs font-semibold text-slate-800 dark:text-slate-100" title={hostname}>{hostname}</p>
                        <div className="flex items-center justify-between text-2xs text-slate-500 dark:text-slate-400">
                            <span className="truncate font-mono" title={auth?.data?.host}>{(auth?.data?.host || "").replace(/^https?:\/\//, "")}</span>
                            <span className="ml-2 shrink-0 font-mono">
                                {plane.state === "online" ? `${plane.latency} ms` : plane.state === "offline" ? "offline" : "…"}
                            </span>
                        </div>
                    </div>
                )}
                <button
                    onClick={() => setCollapsed(c => !c)}
                    className={`mt-1 hidden h-7 w-full items-center rounded-xl text-xs font-medium text-slate-400 transition-colors hover:bg-slate-100 hover:text-slate-700 dark:hover:bg-white/[0.04] dark:hover:text-slate-200 md:flex ${compact ? "justify-center" : "gap-2 px-3"}`}
                    aria-label={compact ? "Expand sidebar" : "Collapse sidebar"}
                >
                    {compact ? <FiChevronsRight /> : <><FiChevronsLeft /> Collapse</>}
                </button>
            </div>
        </div>
    );

    return (
        <div className="relative min-h-screen" style={{ ["--sg-sidebar" as any]: collapsed ? "56px" : "200px" }}>
            <div className="sg-backdrop" aria-hidden />

            {/* Desktop sidebar */}
            <aside className={`fixed inset-y-0 left-0 z-40 hidden border-r border-slate-200/80 bg-white/70 backdrop-blur-2xl transition-[width] duration-300 ease-out dark:border-white/[0.06] dark:bg-[#0f0f0f]/95 md:block ${sidebarWidth}`}>
                {renderSidebar(collapsed)}
            </aside>

            {/* Mobile drawer */}
            <AnimatePresence>
                {mobileOpen && (
                    <>
                        <motion.div className="fixed inset-0 z-40 bg-slate-950/60 backdrop-blur-sm md:hidden"
                            initial={{ opacity: 0 }} animate={{ opacity: 1 }} exit={{ opacity: 0 }} onClick={() => setMobileOpen(false)} />
                        <motion.aside className="fixed inset-y-0 left-0 z-50 w-[272px] border-r border-white/[0.06] bg-white dark:bg-[#111111] md:hidden"
                            initial={{ x: -280 }} animate={{ x: 0 }} exit={{ x: -280 }} transition={{ type: "spring", stiffness: 380, damping: 36 }}>
                            <button onClick={() => setMobileOpen(false)} className="absolute right-3 top-4 rounded-lg p-2 text-slate-400 hover:bg-white/5" aria-label="Close menu"><FiX /></button>
                            {renderSidebar(false)}
                        </motion.aside>
                    </>
                )}
            </AnimatePresence>

            <div className={`relative z-10 transition-[padding] duration-300 ease-out ${contentPad}`}>
                {/* Top bar */}
                <header className="sticky top-0 z-30 border-b border-slate-200/70 bg-white/60 dark:bg-[#0f0f0f]/80 backdrop-blur-xl dark:border-white/[0.05]">
                    <div className="mx-auto flex h-14 max-w-[1920px] items-center gap-3 px-4 sm:px-5">
                        <button className="-ml-1 rounded-lg p-2 text-slate-500 hover:bg-slate-100 dark:hover:bg-white/5 md:hidden" onClick={() => setMobileOpen(true)} aria-label="Open menu">
                            <FiMenu className="text-base" />
                        </button>

                        <div className="flex min-w-0 items-center gap-2 text-sm">
                            <span className="hidden text-slate-400 sm:inline">{hostname}</span>
                            <span className="hidden text-slate-300 dark:text-slate-600 sm:inline">/</span>
                            <span className="truncate font-semibold text-slate-900 dark:text-white">{current?.label || "Overview"}</span>
                        </div>

                        <div className="ml-auto flex items-center gap-1.5 sm:gap-2">
                            <button onClick={() => setPaletteOpen(true)} className="rounded-lg p-2 text-slate-500 hover:bg-slate-100 dark:text-slate-400 dark:hover:bg-white/5 md:hidden" aria-label="Search">
                                <FiSearch />
                            </button>

                            <div className="hidden sm:block">
                                <ConfigureSystem onUpdate={() => { }} auth={auth} load={false} />
                            </div>

                            <Tooltip label={theme === "dark" ? "Light theme" : "Dark theme"}>
                                <button
                                    onClick={toggleTheme}
                                    className="relative flex h-8 w-8 items-center justify-center overflow-hidden rounded-xl border border-slate-200 bg-white/60 text-slate-500 transition-colors hover:text-slate-900 dark:border-white/[0.07] dark:bg-white/[0.03] dark:text-slate-400 dark:hover:text-white"
                                    aria-label="Toggle theme"
                                >
                                    <AnimatePresence mode="wait" initial={false}>
                                        <motion.span key={theme} initial={{ y: 14, opacity: 0, rotate: -45 }} animate={{ y: 0, opacity: 1, rotate: 0 }} exit={{ y: -14, opacity: 0, rotate: 45 }} transition={{ duration: 0.2 }}>
                                            {theme === "dark" ? <FiMoon /> : <FiSun />}
                                        </motion.span>
                                    </AnimatePresence>
                                </button>
                            </Tooltip>

                            <Menu
                                buttonClass="rounded-xl border border-transparent py-1 pl-1 pr-2 transition-colors hover:border-slate-200 hover:bg-white/60 dark:hover:border-white/[0.07] dark:hover:bg-white/[0.03]"
                                button={
                                    <span className="flex items-center gap-2">
                                        <span className="flex h-7 w-7 items-center justify-center rounded-lg bg-gradient-to-br from-teal-400 to-violet-500 text-2xs font-bold uppercase text-white shadow-glow">
                                            {username.charAt(0)}
                                        </span>
                                        <span className="hidden text-sm font-medium text-slate-700 dark:text-slate-200 sm:inline">{username}</span>
                                        <FiChevronDown className="hidden text-xs text-slate-400 sm:inline" />
                                    </span>
                                }
                                header={
                                    <div className="mb-1 border-b border-slate-200 px-3 pb-2.5 pt-1.5 dark:border-white/[0.07]">
                                        <p className="sg-subheading">{username}</p>
                                        <p className="text-2xs text-slate-500">Administrator</p>
                                    </div>
                                }
                                items={[
                                    { label: "Command palette", icon: <FiSearch />, hint: "⌘K", onClick: () => setPaletteOpen(true) },
                                    { label: "Sign out", icon: <FiLogOut />, danger: true, onClick: logout },
                                ]}
                            />
                        </div>
                    </div>
                </header>
                <HostStatus />

                <motion.main
                    key={location.pathname}
                    initial={{ opacity: 0, y: 12 }}
                    animate={{ opacity: 1, y: 0 }}
                    transition={{ duration: 0.45, ease: [0.165, 0.84, 0.44, 1] }}
                    className="mx-auto max-w-[1920px] px-4 pb-10 pt-4 sm:px-5"
                >
                    {children}
                </motion.main>
            </div>

            <CommandPalette open={paletteOpen} onClose={() => setPaletteOpen(false)} commands={commands} />
        </div>
    );
};

function StatusDot({ state }: { state: PlaneStatus["state"] }) {
    const color = state === "online" ? "bg-emerald-400" : state === "offline" ? "bg-rose-500" : "bg-amber-400";
    return (
        <span className="relative flex h-2.5 w-2.5">
            {state === "online" && <span className={`absolute inline-flex h-full w-full rounded-full ${color} animate-pulse-ring`} />}
            <span className={`relative inline-flex h-2.5 w-2.5 rounded-full ${color}`} />
        </span>
    );
}

export default Layout;
