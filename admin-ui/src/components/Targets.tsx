import { Link as RouterLink } from 'react-router-dom';
import { Button, IconButton, Link, Badge, Tooltip, Switch, useToast } from '@chakra-ui/react';
import axios from 'axios';
import React, { useEffect, useRef, useState } from 'react';
import { FaBolt, FaEdit, FaPlug, FaPlusCircle, FaProjectDiagram } from "react-icons/fa";
import { useAuth } from '../contexts/AuthContext';
import DeleteSystem from './DeleteSystem';
import InlineTopology from './Topology';
import { CacheRulesEditor } from './EntityEditor';
import { getBaseSchema, updateSource } from './sourceupdate';

export default function Targets({ initialData, sources: initialSources, hostGroups: initialHostGroups }: { initialData?: any[]; sources?: any[]; hostGroups?: any[] }) {
    const [systems, setSystems] = useState<any>(initialData || []);
    const [expandedFlow, setExpandedFlow] = useState<string | null>(null);
    const { auth } = useAuth() as any;

    const onLoad = () => {
        axios.get(auth.data.host + "/config/targetsystems?scaleguard=true", {
            headers: { Authorization: auth.data.token }
        }).then(r => setSystems(r.data.targetsystems))
            .catch(err => console.error("Failed to load target systems:", err));
    };

    useEffect(() => { if (!initialData) onLoad(); }, []);

    // Quick cache edit: only enableCache and cachedResources change; the rest of the record is re-read and sent back as is.
    const toast = useToast();
    const [cacheEdit, setCacheEdit] = useState<{ id: string; enableCache: boolean; rules: any[] } | null>(null);
    const [cacheSaving, setCacheSaving] = useState(false);
    const tableBox = useRef<HTMLDivElement>(null);   // the editor row is pinned to the table's visible width when it scrolls sideways
    const openCache = (s: any) => setCacheEdit(cacheEdit?.id === s.id ? null : { id: s.id, enableCache: !!s.enableCache, rules: Array.isArray(s.cachedResources) ? s.cachedResources : [] });
    const saveCache = async () => {
        if (!cacheEdit) return;
        setCacheSaving(true);
        try {
            const r = await axios.get(`${auth.data.host}/config/targetsystems/${cacheEdit.id}?scaleguard=true`, { headers: { Authorization: auth.data.token } });
            const rec = (r.data?.targetsystems || [])[0];
            if (!rec) throw new Error("This target no longer exists.");
            const rules = cacheEdit.rules.filter((x: any) => String(x?.pattern ?? "").trim());
            await updateSource({ ...getBaseSchema("targetsystems"), ...rec, enableCache: cacheEdit.enableCache, cachedResources: rules }, "targetsystems", auth);
            setSystems((all: any[]) => all.map(s => s.id === cacheEdit.id ? { ...s, enableCache: cacheEdit.enableCache, cachedResources: rules } : s));
            setCacheEdit(null);
            toast({ title: "Cache settings saved", status: "success", duration: 2200, position: "top-right" });
        } catch (e: any) {
            toast({ title: "Couldn't save", description: String(e?.response?.data?.message || e?.message || "The control plane rejected the request."), status: "error", duration: 6000, isClosable: true, position: "top-right" });
        } finally {
            setCacheSaving(false);
        }
    };

    return (
        <div className="space-y-4">
            {/* Header */}
            <div className='flex items-center justify-between'>
                <p className="text-xs text-slate-500 dark:text-slate-400">
                    {systems.length} target {systems.length === 1 ? 'upstream' : 'upstreams'} configured
                </p>
                <Link as={RouterLink} to='/managehost/targetsystems/new'>
                    <Button leftIcon={<FaPlusCircle />} colorScheme='teal' size={"xs"} rounded="full" variant="solid">
                        Add Target
                    </Button>
                </Link>
            </div>

            {/* Table */}
            <div ref={tableBox} className="overflow-x-auto rounded-xl border border-slate-200/40 dark:border-slate-700/40">
                <table className="min-w-full text-left text-sm">
                    <thead>
                        <tr className="bg-slate-50/80 dark:bg-slate-800/80 text-xs uppercase tracking-wider text-slate-500 dark:text-slate-400">
                            <th className="px-3.5 py-2 font-medium">Target ID</th>
                            <th className="px-3.5 py-2 font-medium">Group</th>
                            <th className="px-3.5 py-2 font-medium">Protocol</th>
                            <th className="px-3.5 py-2 font-medium">Base Path</th>
                            <th className="px-3.5 py-2 font-medium">Host Group</th>
                            <th className="px-3.5 py-2 font-medium text-center">Cache</th>
                            <th className="px-3.5 py-2 font-medium">Cache Pattern</th>
                            <th className="px-3.5 py-2 font-medium text-right">Actions</th>
                        </tr>
                    </thead>
                    <tbody className="divide-y divide-slate-100 dark:divide-slate-700/40">
                        {systems && systems.map((system: any) => (
                            <React.Fragment key={system.id}>
                            <tr className="text-slate-700 dark:text-slate-300 hover:bg-slate-50/50 dark:hover:bg-slate-700/20 transition-colors group">
                                {/* Target ID */}
                                <td className="px-3.5 py-2">
                                    <div className="flex items-center gap-2">
                                        <div className="w-8 h-8 rounded-lg bg-gradient-to-br from-violet-500/20 to-purple-500/20 flex items-center justify-center flex-shrink-0">
                                            <span className="text-violet-500 text-[10px] font-bold uppercase">
                                                {system.id?.substring(0, 2)}
                                            </span>
                                        </div>
                                        <span className="font-semibold text-xs text-slate-800 dark:text-white truncate max-w-[180px]">{system.id}</span>
                                    </div>
                                </td>

                                {/* Group */}
                                <td className="px-3.5 py-2">
                                    <span className="text-xs font-mono text-slate-500 dark:text-slate-400">{system.groupId}</span>
                                </td>

                                {/* Protocol */}
                                <td className="px-3.5 py-2">
                                    <Badge
                                        colorScheme={system.scheme === 'https' ? 'green' : system.scheme === 'http' ? 'blue' : 'purple'}
                                        fontSize="10px" px={2} py={0.5} borderRadius="full" textTransform="uppercase" fontWeight="bold"
                                    >
                                        {system.scheme}
                                    </Badge>
                                </td>

                                {/* Base Path */}
                                <td className="px-3.5 py-2">
                                    <code className="text-xs text-slate-500 dark:text-slate-400">{system.basePath || "/"}</code>
                                </td>

                                {/* Host Group */}
                                <td className="px-3.5 py-2">
                                    <span className="text-xs font-mono text-slate-600 dark:text-slate-400">{system.hostGroupId || "—"}</span>
                                </td>

                                {/* Cache */}
                                <td className="px-3.5 py-2 text-center">
                                    <Badge
                                        colorScheme={system.enableCache ? 'green' : 'gray'}
                                        fontSize="10px" px={2} py={0.5} borderRadius="full"
                                    >
                                        {system.enableCache ? "ON" : "OFF"}
                                    </Badge>
                                </td>

                                {/* Cache Pattern */}
                                <td className="px-3.5 py-2">
                                    <button type="button" onClick={() => openCache(system)} title="Edit cache rules"
                                        className="flex flex-wrap items-center gap-1 text-left rounded-md px-1 py-0.5 -mx-1 hover:bg-slate-100 dark:hover:bg-slate-700/50">
                                        {Array.isArray(system.cachedResources) && system.cachedResources.length > 0 ? system.cachedResources.map((c: any, i: number) => (
                                            <code key={i} className="text-[10px] whitespace-nowrap text-slate-500 dark:text-slate-400 bg-slate-100 dark:bg-slate-700/50 px-2 py-0.5 rounded">
                                                {(c.method && c.method !== "GET" ? (c.method === "*" ? "ANY " : c.method + " ") : "") + (c.pattern || "?") + (c.cached === false ? "" : ` · ${c.ttl ?? 300}s`)}
                                            </code>
                                        )) : <span className="text-[10px] text-slate-400">—</span>}
                                        <FaEdit className="text-[10px] text-slate-400 ml-1" />
                                    </button>
                                </td>

                                {/* Actions */}
                                <td className="px-3.5 py-2">
                                    <div className='flex gap-1 justify-end'>
                                        <Tooltip label="Cache rules" hasArrow>
                                            <IconButton aria-label='Cache rules' icon={<FaBolt />} size="xs" colorScheme='green'
                                                variant={cacheEdit?.id === system.id ? 'solid' : 'ghost'} onClick={() => openCache(system)} />
                                        </Tooltip>
                                        <Tooltip label="Route Flow" hasArrow>
                                            <IconButton
                                                aria-label='Route flow'
                                                icon={<FaProjectDiagram />}
                                                variant={expandedFlow === system.id ? 'solid' : 'ghost'}
                                                size="xs"
                                                colorScheme='teal'
                                                onClick={() => setExpandedFlow(expandedFlow === system.id ? null : system.id)}
                                            />
                                        </Tooltip>
                                        <Link as={RouterLink} to={`/managehost/targetsystems/${system.id}`}>
                                            <Tooltip label="Edit" hasArrow>
                                                <IconButton aria-label='Edit' icon={<FaEdit />} variant={"ghost"} size={"xs"} colorScheme='blue' />
                                            </Tooltip>
                                        </Link>
                                        <DeleteSystem source={"targetsystems"} id={system.id} onUpdate={onLoad} />
                                    </div>
                                </td>
                            </tr>
                            {cacheEdit?.id === system.id && (
                                <tr>
                                    <td colSpan={8} className="px-3.5 py-4 bg-slate-50/60 dark:bg-slate-800/40">
                                        <div className="sticky left-5 space-y-4" style={{ width: Math.min(768, (tableBox.current?.clientWidth || 808) - 40) }}>
                                            <label className="flex items-center justify-between gap-4">
                                                <span>
                                                    <span className="block text-sm font-medium text-slate-800 dark:text-white">Enable caching</span>
                                                    <span className="block text-xs text-slate-500 dark:text-slate-400">Only URLs that match a rule below are cached.</span>
                                                </span>
                                                <Switch colorScheme="teal" isChecked={!!cacheEdit?.enableCache}
                                                    onChange={e => setCacheEdit(c => c && { ...c, enableCache: e.target.checked })} />
                                            </label>
                                            <CacheRulesEditor id={`q-cache-${system.id}`} value={cacheEdit?.rules} onChange={v => setCacheEdit(c => c && { ...c, rules: v })} />
                                            <div className="flex justify-end gap-2">
                                                <Button size="sm" variant="ghost" onClick={() => setCacheEdit(null)}>Cancel</Button>
                                                <Button size="sm" colorScheme="teal" isLoading={cacheSaving} onClick={saveCache}>Save cache settings</Button>
                                            </div>
                                        </div>
                                    </td>
                                </tr>
                            )}
                            {expandedFlow === system.id && (
                                <tr>
                                    <td colSpan={8} className="px-3 py-2">
                                        <InlineTopology
                                            context={{ type: 'target', target: system }}
                                            sources={initialSources || []}
                                            targets={systems}
                                            hostGroups={initialHostGroups || []}
                                        />
                                    </td>
                                </tr>
                            )}
                            </React.Fragment>
                        ))}
                    </tbody>
                </table>

                {/* Empty State */}
                {(!systems || systems.length === 0) && (
                    <div className="text-center py-12">
                        <FaPlug className="mx-auto text-3xl text-slate-300 dark:text-slate-600 mb-3" />
                        <p className="text-sm text-slate-400">No target upstreams configured</p>
                        <Link as={RouterLink} to='/managehost/targetsystems/new'>
                            <Button mt={3} size="sm" colorScheme="teal" rounded="full" leftIcon={<FaPlusCircle />}>
                                Add Target
                            </Button>
                        </Link>
                    </div>
                )}
            </div>
        </div>
    );
}