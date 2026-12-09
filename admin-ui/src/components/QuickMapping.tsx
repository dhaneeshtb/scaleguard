import { Button, IconButton, Modal, ModalBody, ModalCloseButton, ModalContent, ModalFooter, ModalHeader, ModalOverlay, Text, useDisclosure, useToast } from "@chakra-ui/react";
import axios from "axios";
import { useEffect, useState } from "react";
import { useAuth } from "../contexts/AuthContext";
import { FaLink, FaPlusCircle, FaRocket } from "react-icons/fa";
import {
    Box,
    Input,
    VStack,
    HStack,
} from "@chakra-ui/react";
import { DeleteIcon } from "@chakra-ui/icons";

export default function QuickMapping({ onMappingComplete }) {
    const { isOpen, onOpen, onClose } = useDisclosure()
    const [saving, setSaving] = useState<boolean>(false);
    const { auth } = useAuth() as any;
    const [systemName, setSystemName] = useState("");
    const [source, setSource] = useState("");
    const [targets, setTargets] = useState([""]);
    const toast = useToast();
    const [kind, setKind] = useState<"url" | "function">("url");
    const [functionId, setFunctionId] = useState("");
    const [functions, setFunctions] = useState<{ id: string; name: string }[]>([]);
    // the new mapping's certificate, followed live until it is issued or fails
    const [cert, setCert] = useState<{ host: string; state: string; message: string; certificateId?: string } | null>(null);
    const headers = { Authorization: auth.data.token };
    // the caller may reload the page on completion: only once the certificate steps are closed
    const close = () => { const created = cert; setCert(null); onClose(); if (created) onMappingComplete(); };
    useEffect(() => {
        if (!cert || ["issued", "failed", "none"].includes(cert.state)) return;
        const t = setTimeout(() => {
            axios.get(auth.data.host + "/certificates/" + encodeURIComponent(cert.host) + "/progress?scaleguard=true", { headers })
                .then(r => setCert(r.data))
                .catch(e => setCert({ ...cert, state: "failed", message: "Couldn't read the certificate status: " + (e?.response?.data?.message || e.message) }));
        }, 2000);
        return () => clearTimeout(t);
    }, [cert]);
    const retry = () => {
        if (!cert) return;
        setCert({ ...cert, state: "checking", message: "Checking that " + cert.host + " points to this server" });
        axios.post(auth.data.host + "/certificates/" + encodeURIComponent(cert.host) + "/issue?scaleguard=true", {}, { headers })
            .then(r => setCert(r.data))
            .catch(e => setCert({ ...cert, state: "failed", message: e?.response?.data?.message || e.message }));
    };
    useEffect(() => {
        if (!isOpen) return;
        axios.get(auth.data.host + "/functions?scaleguard=true", { headers: { Authorization: auth.data.token } })
            .then(r => setFunctions(r.data.functions || [])).catch(() => setFunctions([]));
    }, [isOpen]);

    const handleAddTarget = () => { setTargets([...targets, ""]); };
    const handleRemoveTarget = (index) => { setTargets(targets.filter((_, i) => i !== index)); };
    const handleTargetChange = (index, value) => {
        const newTargets = [...targets];
        newTargets[index] = value;
        setTargets(newTargets);
    };

    const onSave = async () => {
        setSaving(true)
        try {
            const resp = await axios.post(auth.data.host + "/config/quickmapping?scaleguard=true", {
                "name": systemName,
                "sourceURL": source,
                ...(kind === "function" ? { "functionId": functionId } : { "targets": targets })
            }, {
                headers: { Authorization: auth.data.token }
            })
            toast({ title: "Mapping created successfully!", status: "success", duration: 2000, isClosable: true });
            setSaving(false);
            const ss = resp.data?.sourceSystem;
            if (ss?.autoProcure && ss?.host) setCert({ host: ss.host, state: "checking", message: "Checking that " + ss.host + " points to this server" });
            else { onClose(); onMappingComplete(); }
        } catch (e: any) {
            toast({ title: "Failed to create mapping", description: e?.response?.data?.message || "An error occurred", status: "error", duration: 3000, isClosable: true });
            setSaving(false);
        }
    }

    return (
        <>
            <Button isLoading={saving} onClick={onOpen} colorScheme='green' leftIcon={<FaPlusCircle />} variant={"solid"} size={"md"} rounded={"full"}>Quick Mapping</Button>

            <Modal isOpen={isOpen} onClose={close} isCentered motionPreset="slideInBottom" size="md">
                <ModalOverlay bg="blackAlpha.600" backdropFilter="blur(8px)" />
                <ModalContent
                    borderRadius="2xl"
                    shadow="2xl"
                    mx={4}
                    overflow="hidden"
                    className="!bg-white dark:!bg-slate-900 !border !border-slate-200 dark:!border-slate-700"
                >
                    {/* Header */}
                    <div className="relative overflow-hidden">
                        <div className="absolute inset-0 bg-gradient-to-br from-teal-600 to-cyan-700"></div>
                        <div className="absolute inset-0 opacity-[0.05]" style={{
                            backgroundImage: 'linear-gradient(rgba(255,255,255,.1) 1px, transparent 1px), linear-gradient(90deg, rgba(255,255,255,.1) 1px, transparent 1px)',
                            backgroundSize: '20px 20px'
                        }}></div>
                        <div className="relative px-8 py-5">
                            <div className="flex items-center gap-3">
                                <div className="p-2 bg-white/15 rounded-xl">
                                    <FaLink className="text-white text-sm" />
                                </div>
                                <div>
                                    <h3 className="text-lg font-bold text-white">Quick Mapping</h3>
                                    <p className="text-xs text-white/60">Create source-to-target routing in one step</p>
                                </div>
                            </div>
                        </div>
                    </div>
                    <ModalCloseButton color="white" rounded="full" top={4} right={4} />

                    <ModalBody py={6} px={8}>
                        {cert ? <CertificateSteps cert={cert} /> :
                        <VStack spacing={5} align="stretch">
                            {/* System Name */}
                            <div className="space-y-1.5">
                                <label className="text-sm font-medium text-slate-700 dark:text-slate-300">
                                    System Name <span className="text-red-400 text-xs">*</span>
                                </label>
                                <Input
                                    placeholder="e.g. my-api-gateway"
                                    value={systemName}
                                    onChange={(e) => setSystemName(e.target.value)}
                                    borderRadius="xl"
                                    className="!bg-slate-50 dark:!bg-slate-800"
                                    _focus={{ borderColor: "teal.500", boxShadow: "0 0 0 1px var(--chakra-colors-teal-500)" }}
                                />
                                <p className="text-[11px] text-slate-400 pl-1">A unique identifier for this mapping</p>
                            </div>

                            {/* Source URL */}
                            <div className="space-y-1.5">
                                <label className="text-sm font-medium text-slate-700 dark:text-slate-300">
                                    Source URL <span className="text-red-400 text-xs">*</span>
                                </label>
                                <Input
                                    placeholder="https://api.example.com"
                                    value={source}
                                    onChange={(e) => setSource(e.target.value)}
                                    borderRadius="xl"
                                    className="!bg-slate-50 dark:!bg-slate-800"
                                    _focus={{ borderColor: "teal.500", boxShadow: "0 0 0 1px var(--chakra-colors-teal-500)" }}
                                />
                                <p className="text-[11px] text-slate-400 pl-1">The incoming source system URL</p>
                            </div>

                            <div className="flex gap-2" role="radiogroup" aria-label="Target type">
                                <Button size="sm" rounded="full" variant={kind === "url" ? "solid" : "outline"} colorScheme="teal" onClick={() => setKind("url")}>Backend URLs</Button>
                                <Button size="sm" rounded="full" variant={kind === "function" ? "solid" : "outline"} colorScheme="teal" onClick={() => setKind("function")}>Cloud function</Button>
                            </div>

                            {kind === "function" && (
                                <div className="space-y-1">
                                    <label htmlFor="qm-fn" className="text-sm font-medium text-slate-700 dark:text-slate-300">Function <span className="text-red-400 text-xs">*</span></label>
                                    <select id="qm-fn" value={functionId} onChange={e => setFunctionId(e.target.value)} className="w-full h-10 rounded-xl border border-slate-200 bg-slate-50 px-3 text-sm dark:border-slate-700 dark:bg-slate-800">
                                        <option value="">Choose a function…</option>
                                        {functions.map(f => <option key={f.id} value={f.id}>{f.name}</option>)}
                                    </select>
                                    <p className="text-[11px] text-slate-400 pl-1">Define functions under Platform → Cloud functions. No backend is needed.</p>
                                </div>
                            )}

                            {/* Targets */}
                            {kind === "url" && <div className="space-y-2">
                                <div className="flex items-center justify-between">
                                    <label className="text-sm font-medium text-slate-700 dark:text-slate-300">
                                        Target URLs <span className="text-red-400 text-xs">*</span>
                                    </label>
                                    <Button
                                        size="xs"
                                        leftIcon={<FaPlusCircle />}
                                        onClick={handleAddTarget}
                                        colorScheme="teal"
                                        variant="ghost"
                                        rounded="full"
                                    >
                                        Add Target
                                    </Button>
                                </div>
                                {targets.map((target, index) => (
                                    <HStack key={index}>
                                        <div className="w-6 h-6 rounded-full bg-teal-500/10 flex items-center justify-center flex-shrink-0">
                                            <span className="text-[10px] font-bold text-teal-600 dark:text-teal-400">{index + 1}</span>
                                        </div>
                                        <Input
                                            placeholder="http://192.168.1.10:8080"
                                            value={target}
                                            onChange={(e) => handleTargetChange(index, e.target.value)}
                                            borderRadius="xl"
                                            className="!bg-slate-50 dark:!bg-slate-800"
                                            _focus={{ borderColor: "teal.500", boxShadow: "0 0 0 1px var(--chakra-colors-teal-500)" }}
                                        />
                                        <IconButton
                                            icon={<DeleteIcon />}
                                            onClick={() => handleRemoveTarget(index)}
                                            aria-label="Remove Target"
                                            isDisabled={targets.length === 1}
                                            size="sm"
                                            variant="ghost"
                                            colorScheme="red"
                                            rounded="full"
                                        />
                                    </HStack>
                                ))}
                            </div>}
                        </VStack>}
                    </ModalBody>

                    <ModalFooter
                        px={8} pb={6}
                        gap={3}
                        className="!border-t !border-slate-100 dark:!border-slate-700"
                    >
                        {cert ? <>
                            {cert.state === "failed" && <Button onClick={retry} variant="outline" colorScheme="teal" rounded="xl" size="sm" px={5}>Retry</Button>}
                            <Button onClick={close} colorScheme="teal" rounded="xl" size="sm" px={5}>
                                {["issued", "failed", "none"].includes(cert.state) ? "Done" : "Close, keep going in background"}
                            </Button>
                        </> : <>
                        <Button onClick={close} variant="ghost" rounded="xl" size="sm" px={5}>
                            Cancel
                        </Button>
                        <Button
                            isLoading={saving}
                            colorScheme='teal'
                            onClick={onSave}
                            isDisabled={kind === "function" && !functionId}
                            rounded="xl"
                            size="sm"
                            px={5}
                            leftIcon={<FaRocket />}
                            _hover={{ transform: "translateY(-1px)", shadow: "lg" }}
                            transition="all 0.2s"
                        >
                            Create Mapping
                        </Button>
                        </>}
                    </ModalFooter>
                </ModalContent>
            </Modal>
        </>
    )
}

const STEPS = [
    { key: "checking", label: "DNS points to this server" },
    { key: "ordering", label: "Certificate requested" },
    { key: "verifying", label: "Let's Encrypt validation" },
    { key: "issued", label: "HTTPS live" },
];

/** Where the new mapping's certificate is, and in plain words why it stopped if it did. */
function CertificateSteps({ cert }: { cert: { host: string; state: string; message: string; certificateId?: string } }) {
    const failed = cert.state === "failed";
    // a failure before anything was ordered is the DNS step; after, it is the validation
    const at = failed ? (cert.certificateId ? 2 : 0) : Math.max(0, STEPS.findIndex(s => s.key === cert.state));
    return (
        <div className="space-y-4">
            <p className="text-sm text-slate-600 dark:text-slate-300">
                Mapping saved. Getting a certificate for <span className="font-semibold">{cert.host}</span>.
            </p>
            <ol className="space-y-2">
                {STEPS.map((s, i) => {
                    const done = cert.state === "issued" || i < at;
                    const current = i === at && !done;
                    return (
                        <li key={s.key} className="flex items-center gap-3 text-sm">
                            <span className={"flex h-6 w-6 items-center justify-center rounded-full text-xs font-bold " +
                                (done ? "bg-emerald-500 text-white" : current && failed ? "bg-red-500 text-white" : current ? "bg-teal-500 text-white animate-pulse" : "bg-slate-200 text-slate-500 dark:bg-slate-700")}>
                                {done ? "✓" : current && failed ? "!" : i + 1}
                            </span>
                            <span className={done || current ? "text-slate-800 dark:text-slate-100" : "text-slate-400"}>{s.label}</span>
                        </li>
                    );
                })}
            </ol>
            <div role="status" className={"rounded-xl p-3 text-sm " + (failed ? "bg-red-50 text-red-700 dark:bg-red-950 dark:text-red-300"
                : cert.state === "issued" ? "bg-emerald-50 text-emerald-700 dark:bg-emerald-950 dark:text-emerald-300"
                : "bg-slate-50 text-slate-600 dark:bg-slate-800 dark:text-slate-300")}>
                {cert.message}
                {failed && <p className="mt-1 text-xs opacity-80">Fix this, then press Retry. The mapping itself is saved and works over HTTP.</p>}
            </div>
        </div>
    );
}
