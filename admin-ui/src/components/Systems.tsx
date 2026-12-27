import { Link as RouterLink } from 'react-router-dom';
import axios from 'axios';
import React, { useEffect, useState } from 'react';
import { FaCheckCircle, FaCogs, FaEdit, FaExternalLinkAlt, FaLock, FaMinusCircle, FaPiedPiper, FaPlusCircle, FaProjectDiagram, FaShieldAlt, FaUnlock } from "react-icons/fa";
import { renewCertificate, updateSource } from './sourceupdate';
import { useAuth } from '../contexts/AuthContext';
import DeleteSystem from './DeleteSystem';
import InlineTopology from './Topology';
import { Badge, Button, IconButton, Modal, ModalCloseButton, Tooltip, useDisclosure } from "./ui/kit";
import { inputCls } from "./ui/controls";

export default function Systems({ initialData, targets: initialTargets, hostGroups: initialHostGroups }: { initialData?: any[]; targets?: any[]; hostGroups?: any[] }) {
    const [systems, setSystems] = useState<any>(initialData || []);
    const [expandedFlow, setExpandedFlow] = useState<string | null>(null);
    const { auth } = useAuth() as any;

    const onLoad = () => {
        axios.get(auth.data.host + "/config/sourcesystems?scaleguard=true", {
            headers: { Authorization: auth.data.token }
        }).then(r => setSystems(r.data.sourcesystems))
            .catch(err => console.error("Failed to load source systems:", err));
    };

    useEffect(() => {
        if (auth.data && !initialData) onLoad();
    }, [auth.data]);

    function AttachCertificate({ source, id, onUpdate = () => { } }) {
        const { isOpen, onOpen, onClose } = useDisclosure();
        const [certificates, setCertificates] = useState<any[]>([]);
        const [saving, setSaving] = useState<boolean>(false);
        const [selectedId, setSelectedId] = useState<string>(id);
        const [selectedCert, setSelectedCert] = useState<any>(null);
        const [currentMessage, setCurrentMessage] = useState<string>("");

        const onLoad = async () => {
            const r = await axios.get(auth.data.host + "/certificates?scaleguard=true", {
                headers: { Authorization: auth.data.token }
            });
            r.data.forEach(d => {
                d.json = JSON.parse(d.json);
                d.name = d.json.identifiers.map(s => s.value)[0];
                if (d.id === selectedId) setSelectedCert(d);
            });
            setCertificates(r.data);
        };

        const onSelectId = (selectedId) => {
            certificates.forEach(d => {
                if (d.id === selectedId) setSelectedCert(d);
            });
            setSelectedId(selectedId);
        };

        const onSave = async () => {
            setSaving(true);
            await updateSource({ ...source, certificateId: selectedId }, "sourcesystems", auth);
            await onUpdate();
            setSaving(false);
            onClose();
        };

        const procureCertificate = async () => {
            setSaving(true);
            setCurrentMessage("");
            try {
                await renewCertificate(source.id, auth);
                await onUpdate();
                onClose();
            } catch (e) {
                setCurrentMessage("Failed to procure the certificate");
            }
            setSaving(false);
        };

        useEffect(() => { if (isOpen) onLoad(); }, [isOpen]);

        return (
            <>
                <Tooltip label="Configure Certificate">
                    <IconButton size="xs" aria-label='Configure Certificate' onClick={onOpen} icon={<FaCogs />} variant="ghost" tone="teal" className="rounded-full" />
                </Tooltip>
                <Modal isOpen={isOpen} onClose={onClose}>
                    {/* Gradient Header */}
                    <div className="relative overflow-hidden">
                        <div className="absolute inset-0 bg-gradient-to-br from-emerald-600 to-teal-700"></div>
                        <div className="absolute inset-0 opacity-[0.05]" style={{
                            backgroundImage: 'linear-gradient(rgba(255,255,255,.1) 1px, transparent 1px), linear-gradient(90deg, rgba(255,255,255,.1) 1px, transparent 1px)',
                            backgroundSize: '20px 20px'
                        }}></div>
                        <div className="relative px-5 py-2">
                            <div className="flex items-center gap-4">
                                <div className="p-2 bg-white/15 rounded-xl">
                                    <FaLock className="text-white text-sm" />
                                </div>
                                <div>
                                    <h3 className="text-base font-bold text-white">Configure Certificate</h3>
                                    <p className="text-xs text-white/60">Attach or generate an SSL certificate</p>
                                </div>
                            </div>
                        </div>
                    </div>
                    <ModalCloseButton onClick={onClose} className="text-white" />

                    <div className="py-4 px-5">
                        {currentMessage && (
                            <div className="mb-4 p-4 rounded-xl bg-red-50 dark:bg-red-900/20 border border-red-200 dark:border-red-800/40">
                                <p className="text-sm text-red-600 dark:text-red-400 text-center">{currentMessage}</p>
                            </div>
                        )}

                        {/* Auto-generate option */}
                        <div className="mb-4">
                            <Button isLoading={saving} tone="teal" variant="outline" onClick={procureCertificate} size="sm" leftIcon={<FaShieldAlt />} className="w-full rounded-2xl py-4">
                                Auto-Generate Certificate
                            </Button>
                        </div>

                        {/* Divider */}
                        <div className="flex items-center gap-4 mb-4">
                            <div className="flex-1 h-px bg-slate-200 dark:bg-slate-700"></div>
                            <span className="text-2xs font-medium text-slate-400 uppercase tracking-wider">or select existing</span>
                            <div className="flex-1 h-px bg-slate-200 dark:bg-slate-700"></div>
                        </div>

                        {/* Certificate selector */}
                        <div className="space-y-2 mb-4">
                            <label className="text-sm font-medium text-slate-700 dark:text-slate-300">
                                Choose Certificate
                            </label>
                            <select
                                value={selectedId || ""}
                                onChange={(e) => onSelectId(e.target.value)}
                                className={inputCls}
                            >
                                <option value="">Select a certificate</option>
                                {certificates.map(c => (
                                    <option key={c.id} value={c.id}>{c.json.identifiers.map(s => s.value).join(", ")}</option>
                                ))}
                            </select>
                        </div>

                        {/* Selected cert info card */}
                        {selectedCert && (
                            <div className="p-4 rounded-xl bg-emerald-50/50 dark:bg-emerald-900/10 border border-emerald-200/60 dark:border-emerald-800/30">
                                <div className="flex items-center gap-2 mb-2">
                                    <FaCheckCircle className="text-emerald-500 text-xs" />
                                    <span className="text-xs font-semibold text-slate-700 dark:text-slate-300">Associated Domains</span>
                                </div>
                                <div className="flex flex-wrap gap-2">
                                    {selectedCert.json.identifiers.map((s, i) => (
                                        <span key={i} className="text-2xs font-mono bg-white dark:bg-slate-800 px-2 py-0.5 rounded-lg border border-slate-200 dark:border-slate-700 text-slate-600 dark:text-slate-400">
                                            {s.value}
                                        </span>
                                    ))}
                                </div>
                            </div>
                        )}
                    </div>

                    <div className="flex items-center justify-end gap-3 px-5 pb-4 border-t border-slate-100 pt-4 dark:border-slate-700">
                        <Button onClick={onClose} variant="ghost" size="sm" className="rounded-2xl px-4">
                            Cancel
                        </Button>
                        <Button isLoading={saving} tone="teal" onClick={onSave} size="sm" leftIcon={<FaCheckCircle />} className="rounded-2xl px-4 hover:-translate-y-px hover:shadow-lg !transition-all">
                            Save Certificate
                        </Button>
                    </div>
                </Modal>
            </>
        );
    }

    return (
        <div className="space-y-4">
            {/* Header */}
            <div className='flex items-center justify-between'>
                <p className="text-xs text-slate-500 dark:text-slate-400">
                    {systems.length} source {systems.length === 1 ? 'system' : 'systems'} configured
                </p>
                <RouterLink to='/managehost/sourcesystems/new'>
                    <Button leftIcon={<FaPlusCircle />} tone="teal" size="xs" className="rounded-full">
                        Add Source
                    </Button>
                </RouterLink>
            </div>

            {/* Table */}
            <div className="overflow-x-auto rounded-xl border border-slate-200/40 dark:border-slate-700/40">
                <table className="min-w-full text-left text-sm">
                    <thead>
                        <tr className="bg-slate-50/80 dark:bg-slate-800/80 text-xs uppercase tracking-wider text-slate-500 dark:text-slate-400">
                            <th className="px-4 py-2 font-medium">Service</th>
                            <th className="px-4 py-2 font-medium">Protocol</th>
                            <th className="px-4 py-2 font-medium">Host</th>
                            <th className="px-4 py-2 font-medium text-center">Port</th>
                            <th className="px-4 py-2 font-medium">Target</th>
                            <th className="px-4 py-2 font-medium">Path</th>
                            <th className="px-4 py-2 font-medium text-center">SSL</th>
                            <th className="px-4 py-2 font-medium text-right">Actions</th>
                        </tr>
                    </thead>
                    <tbody className="divide-y divide-slate-100 dark:divide-slate-700/40">
                        {systems && systems.map((system: any) => (
                            <React.Fragment key={system.id}>
                            <tr className="text-slate-700 dark:text-slate-300 hover:bg-slate-50/50 dark:hover:bg-slate-700/20 transition-colors group">
                                {/* Service Name */}
                                <td className="px-4 py-2">
                                    <div className="flex items-center gap-2">
                                        <div className="w-8 h-8 rounded-lg bg-gradient-to-br from-teal-500/20 to-cyan-500/20 flex items-center justify-center flex-shrink-0">
                                            <span className="text-teal-500 text-2xs font-bold uppercase">
                                                {system.name?.substring(0, 2)}
                                            </span>
                                        </div>
                                        <div>
                                            <p className="font-semibold text-xs text-slate-800 dark:text-white">{system.name}</p>
                                            <p className="text-2xs text-slate-400 font-mono">{system.groupId}</p>
                                        </div>
                                    </div>
                                </td>

                                {/* Protocol */}
                                <td className="px-4 py-2">
                                    <Badge tone={system.scheme === 'https' ? 'green' : system.scheme === 'tcp' ? 'purple' : 'gray'} className="px-2 py-0.5 rounded-full uppercase">
                                        {system.scheme === 'https' ? <FaLock className="inline mr-1" style={{ fontSize: '8px' }} /> : <FaUnlock className="inline mr-1" style={{ fontSize: '8px' }} />}
                                        {system.scheme}
                                    </Badge>
                                </td>

                                {/* Host */}
                                <td className="px-4 py-2">
                                    <a href={system.scheme + "://" + system.host} target='_blank' className="inline-flex items-center gap-1 text-xs font-mono text-blue-500 hover:underline dark:text-blue-400 hover:text-blue-600 dark:hover:text-blue-300 transition-colors">
                                        {system.tunnel && <FaPiedPiper className='text-red-500' />}
                                        {system.host}
                                        <FaExternalLinkAlt className="text-2xs opacity-0 group-hover:opacity-100 transition-opacity" />
                                    </a>
                                </td>

                                {/* Port */}
                                <td className="px-4 py-2 text-center">
                                    <span className="font-mono text-xs text-slate-600 dark:text-slate-400 bg-slate-100 dark:bg-slate-700/50 px-2 py-0.5 rounded">
                                        {system.port}
                                    </span>
                                </td>

                                {/* Target */}
                                <td className="px-4 py-2">
                                    <span className="text-xs font-mono text-slate-600 dark:text-slate-400">{system.target}</span>
                                </td>

                                {/* Base Path */}
                                <td className="px-4 py-2">
                                    <code className="text-xs text-slate-500 dark:text-slate-400">{system.basePath || "/"}</code>
                                </td>

                                {/* SSL Certificate */}
                                <td className="px-4 py-2 text-center">
                                    {system.scheme === "https" ? (
                                        <div className='flex items-center gap-2 justify-center'>
                                            {system.certificateId ? (
                                                <Tooltip label={system.certificateId}>
                                                    <span><FaCheckCircle className='text-emerald-500' /></span>
                                                </Tooltip>
                                            ) : (
                                                <Tooltip label="No certificate configured">
                                                    <span><FaMinusCircle className='text-red-400' /></span>
                                                </Tooltip>
                                            )}
                                            <AttachCertificate source={system} id={system.certificateId} onUpdate={onLoad} />
                                        </div>
                                    ) : (
                                        <span className="text-2xs text-slate-400">—</span>
                                    )}
                                </td>

                                {/* Actions */}
                                <td className="px-4 py-2">
                                    <div className='flex gap-1 justify-end'>
                                        <Tooltip label="Route Flow">
                                            <IconButton aria-label='Route flow' icon={<FaProjectDiagram />} variant={expandedFlow === system.id ? 'solid' : 'ghost'} size="xs" tone="teal" onClick={() => setExpandedFlow(expandedFlow === system.id ? null : system.id)} />
                                        </Tooltip>
                                        <RouterLink to={`/managehost/sourcesystems/${system.id}`}>
                                            <Tooltip label="Edit">
                                                <IconButton aria-label='Edit' icon={<FaEdit />} variant="ghost" size="xs" tone="blue" />
                                            </Tooltip>
                                        </RouterLink>
                                        <DeleteSystem source={"sourcesystems"} id={system.id} onUpdate={onLoad} />
                                    </div>
                                </td>
                            </tr>
                            {expandedFlow === system.id && (
                                <tr>
                                    <td colSpan={8} className="px-3 py-2">
                                        <InlineTopology
                                            context={{ type: 'source', source: system }}
                                            sources={systems}
                                            targets={initialTargets || []}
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
                        <FaShieldAlt className="mx-auto text-xl text-slate-300 dark:text-slate-600 mb-4" />
                        <p className="text-sm text-slate-400">No source systems configured</p>
                        <RouterLink to='/managehost/sourcesystems/new'>
                            <Button size="sm" tone="teal" leftIcon={<FaPlusCircle />} className="mt-3 rounded-full">
                                Create First Source
                            </Button>
                        </RouterLink>
                    </div>
                )}
            </div>
        </div>
    );
}