import React, { cloneElement, forwardRef, useCallback, useEffect, useId, useLayoutEffect, useRef, useState, useSyncExternalStore } from "react";
import { createPortal } from "react-dom";
import { AnimatePresence, motion } from "framer-motion";
import { FiAlertCircle, FiCheckCircle, FiInfo, FiX } from "react-icons/fi";

/** The console's own buttons, dialogs, menus, tooltips and messages. Their colours and sizes are the `sg-*` rules in index.css. */

export type Tone = "gray" | "teal" | "green" | "red" | "blue" | "orange" | "purple" | "yellow";

type ButtonProps = Omit<React.ButtonHTMLAttributes<HTMLButtonElement>, "disabled"> & {
    tone?: Tone; variant?: "solid" | "outline" | "ghost"; size?: "xs" | "sm" | "md"; isLoading?: boolean; isDisabled?: boolean;
};

// written out, because Tailwind drops a layer class it cannot find in the source
const SIZE = { xs: "sg-btn-xs", sm: "sg-btn-sm", md: "sg-btn-md" };

const Spinner = () => <span aria-hidden="true" className="inline-block h-[1em] w-[1em] animate-spin rounded-full border-2 border-current border-b-transparent border-l-transparent" />;

export const Button = forwardRef<HTMLButtonElement, ButtonProps & { leftIcon?: React.ReactNode }>(function Button(
    { tone = "gray", variant = "solid", size = "md", isLoading, isDisabled, leftIcon, className = "", children, ...rest }, ref) {
    return (
        <button ref={ref} type="button" {...rest} disabled={isDisabled || isLoading} aria-busy={isLoading || undefined}
            className={`sg-btn ${SIZE[size]} sg-${variant} sg-tone-${tone} ${className}`}>
            {/* while loading the content keeps its place, so the button does not change width */}
            {isLoading && <span className="absolute inline-flex"><Spinner /></span>}
            <span className={`inline-flex items-center ${isLoading ? "opacity-0" : ""}`}>
                {leftIcon && <span aria-hidden="true" className="mr-2 inline-flex shrink-0">{leftIcon}</span>}
                {children}
            </span>
        </button>
    );
});

export const IconButton = forwardRef<HTMLButtonElement, ButtonProps & { "aria-label": string; icon: React.ReactNode }>(function IconButton(
    { tone = "gray", variant = "solid", size = "md", isLoading, isDisabled, icon, className = "", ...rest }, ref) {
    return (
        <button ref={ref} type="button" {...rest} disabled={isDisabled || isLoading} aria-busy={isLoading || undefined}
            className={`sg-btn ${SIZE[size]} sg-btn-icon sg-${variant} sg-tone-${tone} ${className}`}>
            {isLoading ? <Spinner /> : icon}
        </button>
    );
});

export const Badge = forwardRef<HTMLSpanElement, React.HTMLAttributes<HTMLSpanElement> & { tone?: Tone }>(function Badge({ tone = "gray", className = "", ...rest }, ref) {
    return <span ref={ref} {...rest} className={`sg-badge sg-tone-${tone} ${className}`} />;
});

export function Switch({ size = "md", className = "", ...rest }: Omit<React.InputHTMLAttributes<HTMLInputElement>, "size" | "type"> & { size?: "sm" | "md" }) {
    return <input type="checkbox" {...rest} className={`sg-switch ${size === "sm" ? "sg-switch-sm" : ""} ${className}`} />;
}

export function useDisclosure() {
    const [isOpen, setOpen] = useState(false);
    return { isOpen, onOpen: useCallback(() => setOpen(true), []), onClose: useCallback(() => setOpen(false), []) };
}

// ---- dialog

const FOCUSABLE = "a[href],button:not([disabled]),input:not([disabled]),select:not([disabled]),textarea:not([disabled]),[tabindex]:not([tabindex='-1'])";
let openDialogs = 0;

function Panel({ onClose, size, dismissable, children }: { onClose: () => void; size: "md" | "lg" | "xl" | "2xl"; dismissable: boolean; children: React.ReactNode }) {
    const box = useRef<HTMLDivElement>(null);
    const pressed = useRef<EventTarget | null>(null);

    // opening moves the focus in and stops the page behind from scrolling; closing puts both back
    useEffect(() => {
        const before = document.activeElement as HTMLElement | null;
        (box.current?.querySelector<HTMLElement>(FOCUSABLE) || box.current)?.focus();
        const { style, clientWidth } = document.documentElement;
        if (openDialogs++ === 0) {
            style.paddingRight = `${window.innerWidth - clientWidth}px`;
            style.overflow = "hidden";
        }
        return () => {
            if (--openDialogs === 0) { style.overflow = ""; style.paddingRight = ""; }
            before?.focus?.();
        };
    }, []);

    const onKeyDown = (e: React.KeyboardEvent) => {
        if (e.key === "Escape") {
            e.stopPropagation();
            if (dismissable) onClose();
        } else if (e.key === "Tab") {
            const all = Array.from(box.current!.querySelectorAll<HTMLElement>(FOCUSABLE)).filter(el => el.offsetParent !== null);
            const first = all[0], last = all[all.length - 1], at = document.activeElement;
            if (!first) e.preventDefault();
            else if (e.shiftKey && (at === first || at === box.current)) { e.preventDefault(); last.focus(); }
            else if (!e.shiftKey && at === last) { e.preventDefault(); first.focus(); }
        }
    };

    return (
        <motion.div initial={{ opacity: 0 }} animate={{ opacity: 1 }} exit={{ opacity: 0 }} transition={{ duration: 0.15 }} onKeyDown={onKeyDown}
            onMouseDown={e => { pressed.current = e.target; }}
            // a click that began inside the dialog (selecting text, say) and ended outside does not close it
            onClick={e => { if (dismissable && e.target === e.currentTarget && pressed.current === e.target) onClose(); }}
            className="fixed inset-0 z-[1400] flex overflow-auto bg-black/50 p-4 backdrop-blur">
            <motion.div ref={box} role="dialog" aria-modal="true" tabIndex={-1}
                initial={{ y: 16 }} animate={{ y: 0 }} exit={{ y: 16 }} transition={{ duration: 0.2, ease: "easeOut" }}
                className={`relative m-auto flex w-full flex-col overflow-hidden rounded-2xl border border-slate-200 bg-white shadow-2xl outline-none dark:border-slate-700 dark:bg-slate-900 ${size === "2xl" ? "max-w-[48rem]" : size === "xl" ? "max-w-[36rem]" : size === "lg" ? "max-w-[32rem]" : "max-w-[28rem]"}`}>
                {children}
            </motion.div>
        </motion.div>
    );
}

/** `dismissable={false}`: neither Escape nor a click outside closes it. */
export function Modal({ isOpen, onClose, size = "md", dismissable = true, children }: {
    isOpen: boolean; onClose: () => void; size?: "md" | "lg" | "xl" | "2xl"; dismissable?: boolean; children: React.ReactNode;
}) {
    return createPortal(
        <AnimatePresence>{isOpen && <Panel onClose={onClose} size={size} dismissable={dismissable}>{children}</Panel>}</AnimatePresence>,
        document.body);
}

export function ModalCloseButton({ onClick, className = "" }: { onClick: () => void; className?: string }) {
    return (
        <button type="button" aria-label="Close" onClick={onClick}
            className={`absolute right-4 top-4 z-10 flex h-8 w-8 items-center justify-center rounded-full text-lg transition-colors hover:bg-black/5 focus-visible:outline-none focus-visible:ring-[3px] focus-visible:ring-[#4299e1]/60 dark:hover:bg-white/10 ${className}`}>
            <FiX />
        </button>
    );
}

// ---- tooltip

/** Shows `label` beside its child on hover and on keyboard focus. Other props (an onClick from CopyToClipboard, say) go to the child. */
export function Tooltip({ label, placement = "bottom", children, ...rest }: { label: React.ReactNode; placement?: "bottom" | "right"; children: React.ReactElement; [prop: string]: any }) {
    const id = useId();
    const [at, setAt] = useState<DOMRect | null>(null);
    const tip = useRef<HTMLDivElement>(null);
    const hide = useCallback(() => setAt(null), []);
    const child = children.props as any;
    const on = (name: string, fn: (e: any) => void) => (e: any) => { child[name]?.(e); rest[name]?.(e); fn(e); };
    const show = (e: any) => setAt(e.currentTarget.getBoundingClientRect());

    useLayoutEffect(() => {
        const el = tip.current;
        if (!at || !el) return;
        const { offsetWidth: w, offsetHeight: h } = el, gap = 8;
        const flip = placement === "bottom" && at.bottom + gap + h > window.innerHeight;
        const left = placement === "right" ? at.right + gap : at.left + at.width / 2 - w / 2;
        const top = placement === "right" ? at.top + at.height / 2 - h / 2 : flip ? at.top - gap - h : at.bottom + gap;
        const x = Math.max(4, Math.min(left, window.innerWidth - w - 4));
        el.style.left = `${x}px`;
        el.style.top = `${top}px`;
        const arrow = el.lastElementChild as HTMLElement;
        arrow.style.left = placement === "right" ? "-4px" : `${at.left + at.width / 2 - x - 4}px`;
        arrow.style.top = placement === "right" ? `${h / 2 - 4}px` : flip ? `${h - 4}px` : "-4px";
    }, [at, placement, label]);

    useEffect(() => {
        if (!at) return;
        const key = (e: KeyboardEvent) => { if (e.key === "Escape") hide(); };
        window.addEventListener("scroll", hide, true);
        window.addEventListener("keydown", key);
        return () => { window.removeEventListener("scroll", hide, true); window.removeEventListener("keydown", key); };
    }, [at, hide]);

    return (
        <>
            {cloneElement(children, {
                ...rest,
                "aria-describedby": at ? id : child["aria-describedby"],
                onPointerEnter: on("onPointerEnter", e => { if (e.pointerType !== "touch") show(e); }),
                onPointerLeave: on("onPointerLeave", hide),
                onFocus: on("onFocus", e => { if (e.target.matches(":focus-visible")) show(e); }),
                onBlur: on("onBlur", hide),
                onClick: on("onClick", hide),
            } as any)}
            {at && label && createPortal(
                <div ref={tip} id={id} role="tooltip" className="pointer-events-none fixed z-[1800] max-w-xs rounded-lg bg-[#161616] px-2 py-1 text-xs font-medium text-slate-100 shadow-md">
                    {label}
                    <span className="absolute h-2 w-2 rotate-45 bg-[#161616]" />
                </div>, document.body)}
        </>
    );
}

// ---- menu

export function Menu({ button, buttonClass, header, items }: {
    button: React.ReactNode; buttonClass: string; header?: React.ReactNode;
    items: { label: string; icon: React.ReactNode; hint?: string; danger?: boolean; onClick: () => void }[];
}) {
    const [open, setOpen] = useState(false);
    const root = useRef<HTMLDivElement>(null);
    const id = useId();
    const options = () => Array.from(root.current!.querySelectorAll<HTMLElement>("[role=menuitem]"));
    const close = () => { setOpen(false); root.current?.querySelector("button")?.focus(); };

    useEffect(() => {
        if (!open) return;
        options()[0]?.focus();
        const outside = (e: PointerEvent) => { if (!root.current?.contains(e.target as Node)) setOpen(false); };
        document.addEventListener("pointerdown", outside);
        return () => document.removeEventListener("pointerdown", outside);
    }, [open]);

    const onKeyDown = (e: React.KeyboardEvent) => {
        if (!open) {
            if (e.key === "ArrowDown" || e.key === "ArrowUp") { e.preventDefault(); setOpen(true); }
            return;
        }
        const all = options(), i = all.indexOf(document.activeElement as HTMLElement);
        const to = { ArrowDown: (i + 1) % all.length, ArrowUp: (i - 1 + all.length) % all.length, Home: 0, End: all.length - 1 }[e.key];
        if (to !== undefined) { e.preventDefault(); all[to].focus(); }
        else if (e.key === "Escape") { e.stopPropagation(); close(); }
        else if (e.key === "Tab") setOpen(false);
    };

    return (
        <div ref={root} className="relative" onKeyDown={onKeyDown}>
            <button type="button" aria-haspopup="menu" aria-expanded={open} aria-controls={open ? id : undefined} onClick={() => setOpen(o => !o)} className={buttonClass}>{button}</button>
            {open && (
                <motion.div id={id} role="menu" initial={{ opacity: 0, scale: 0.96 }} animate={{ opacity: 1, scale: 1 }} transition={{ duration: 0.12 }}
                    className="absolute right-0 top-full z-[60] mt-2 min-w-[220px] origin-top-right rounded-2xl border border-slate-200 bg-white p-1.5 shadow-[0_24px_48px_-16px_rgba(0,0,0,.7)] dark:border-white/[0.06] dark:bg-[#161616]">
                    {header}
                    {items.map(it => (
                        <button key={it.label} type="button" role="menuitem" tabIndex={-1} onPointerEnter={e => e.currentTarget.focus()} onClick={() => { close(); it.onClick(); }}
                            className={`flex w-full items-center rounded-xl px-3 py-1.5 text-left text-[13px] outline-none focus:bg-slate-100 dark:focus:bg-white/[0.06] ${it.danger ? "text-[#F56565]" : ""}`}>
                            <span aria-hidden="true" className="mr-3 inline-flex text-[0.8em]">{it.icon}</span>
                            <span className="flex-1">{it.label}</span>
                            {it.hint && <span className="ml-3 opacity-60">{it.hint}</span>}
                        </button>
                    ))}
                </motion.div>
            )}
        </div>
    );
}

// ---- messages

type Toast = {
    title?: React.ReactNode; description?: React.ReactNode; status?: "success" | "error" | "warning" | "info";
    /** milliseconds; 5000 when left out */
    duration?: number; isClosable?: boolean; position?: "bottom" | "top" | "top-right";
};
let toasts: (Toast & { id: number })[] = [];
let lastId = 0;
const listeners = new Set<() => void>();
const publish = (next: typeof toasts) => { toasts = next; listeners.forEach(f => f()); };
const dismiss = (id: number) => publish(toasts.filter(t => t.id !== id));
const toast = (t: Toast) => publish([...toasts, { ...t, id: ++lastId }]);
/** `toast({ title, description, status })`; needs one `<Toaster />` in the app. */
export const useToast = () => toast;

const TOAST_TONE = { success: "green", error: "red", warning: "orange", info: "blue" };

function ToastCard({ t }: { t: (typeof toasts)[number] }) {
    const [held, setHeld] = useState(false);
    const status = t.status || "info";
    const Icon = status === "success" ? FiCheckCircle : status === "info" ? FiInfo : FiAlertCircle;
    // it stays while the pointer is on it
    useEffect(() => {
        if (held) return;
        const timer = setTimeout(() => dismiss(t.id), t.duration ?? 5000);
        return () => clearTimeout(timer);
    }, [held, t]);
    return (
        <motion.div layout role={status === "error" ? "alert" : "status"} onPointerEnter={() => setHeld(true)} onPointerLeave={() => setHeld(false)}
            initial={{ opacity: 0, y: t.position?.startsWith("top") ? -24 : 24 }} animate={{ opacity: 1, y: 0 }} exit={{ opacity: 0, scale: 0.85 }} transition={{ duration: 0.2 }}
            className={`sg-toast sg-tone-${TOAST_TONE[status]} pointer-events-auto relative m-2 flex w-[calc(100%-1rem)] min-w-0 items-start rounded-lg py-3 pl-4 pr-8 text-left text-base shadow-lg sm:w-auto sm:min-w-[300px] sm:max-w-[560px]`}>
            <Icon aria-hidden="true" className="mr-3 mt-0.5 shrink-0 text-xl" />
            <div className="min-w-0 flex-1 [overflow-wrap:anywhere]">
                {t.title && <div className="font-bold">{t.title}</div>}
                {t.description && <div>{t.description}</div>}
            </div>
            {t.isClosable && <button type="button" aria-label="Close" onClick={() => dismiss(t.id)} className="absolute right-1 top-1 rounded-md p-1 text-sm hover:bg-black/10"><FiX /></button>}
        </motion.div>
    );
}

export function Toaster() {
    const all = useSyncExternalStore(f => { listeners.add(f); return () => listeners.delete(f); }, () => toasts);
    const places = { bottom: "inset-x-0 bottom-0 flex-col items-center", top: "inset-x-0 top-0 flex-col-reverse items-center", "top-right": "right-0 top-0 flex-col-reverse items-end max-sm:left-0" };
    return createPortal(
        <>{Object.entries(places).map(([place, cls]) => (
            <div key={place} className={`pointer-events-none fixed z-[1700] flex ${cls}`}>
                <AnimatePresence>{all.filter(t => (t.position || "bottom") === place).map(t => <ToastCard key={t.id} t={t} />)}</AnimatePresence>
            </div>
        ))}</>, document.body);
}
