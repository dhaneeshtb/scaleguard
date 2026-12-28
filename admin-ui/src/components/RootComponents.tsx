import Systems from './Systems'
import HostGroups from './HostGroups'
import Targets from './Targets'
import React, { useState } from 'react'
import { FaPlug, FaServer, FaNetworkWired } from 'react-icons/fa'

export default function RootComponents({ initialData }: { initialData?: { sourcesystems?: any[]; targetsystems?: any[]; hostgroups?: any[] } }) {

    const [tabIndex, setTabIndex] = useState(+(localStorage.getItem("tabIndex") || 0))

    const onChangeTabIndex = (index) => {
        localStorage.setItem("tabIndex", index + "");
        setTabIndex(index);
    }

    const onKeyDown = (e: React.KeyboardEvent<HTMLElement>) => {
        const to = { ArrowRight: (tabIndex + 1) % tabs.length, ArrowLeft: (tabIndex + tabs.length - 1) % tabs.length, Home: 0, End: tabs.length - 1 }[e.key];
        if (to === undefined) return;
        e.preventDefault();
        onChangeTabIndex(to);
        (e.currentTarget.children[to] as HTMLElement).focus();
    }

    const tabs = [
        { label: "Source Systems", icon: <FaServer className="text-xs" /> },
        { label: "Target Systems", icon: <FaPlug className="text-xs" /> },
        { label: "Host Groups", icon: <FaNetworkWired className="text-xs" /> },
    ];

    return (
        <div className="sg-card overflow-hidden">
            <div role="tablist" aria-label="Routing configuration" onKeyDown={onKeyDown} className="flex gap-1 overflow-x-auto border-b border-slate-200/70 px-3 py-2 dark:border-white/[0.06]">
                {tabs.map((tab, i) => (
                    <button
                        key={i}
                        type="button"
                        role="tab"
                        id={`routing-tab-${i}`}
                        aria-selected={i === tabIndex}
                        aria-controls="routing-panel"
                        tabIndex={i === tabIndex ? 0 : -1}
                        onClick={() => onChangeTabIndex(i)}
                        className={`flex shrink-0 items-center justify-center gap-2 rounded-lg px-3 py-2 text-sm font-medium transition-colors focus-visible:outline-none focus-visible:ring-[3px] focus-visible:ring-[#4299e1]/60 ${i === tabIndex
                            ? "bg-teal-400/[0.12] text-[color:var(--sg-text)] shadow-[inset_0_0_0_1px_rgba(45,212,191,0.28)]"
                            : "text-slate-500 hover:text-slate-900 dark:text-slate-400 dark:hover:text-white"}`}
                    >
                        {tab.icon}
                        {tab.label}
                    </button>
                ))}
            </div>
            <div role="tabpanel" id="routing-panel" aria-labelledby={`routing-tab-${tabIndex}`} className="p-4">
                {tabIndex === 0 && <Systems initialData={initialData?.sourcesystems} targets={initialData?.targetsystems} hostGroups={initialData?.hostgroups} />}
                {tabIndex === 1 && <Targets initialData={initialData?.targetsystems} sources={initialData?.sourcesystems} hostGroups={initialData?.hostgroups} />}
                {tabIndex === 2 && <HostGroups initialData={initialData?.hostgroups} targets={initialData?.targetsystems} sources={initialData?.sourcesystems} />}
            </div>
        </div>
    );
}