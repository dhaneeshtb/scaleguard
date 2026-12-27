import { useState } from "react";
import { FaCheck, FaGlobe, FaShieldAlt, FaExclamationCircle, FaTimes } from "react-icons/fa";
import { Button, Modal, ModalCloseButton, useDisclosure } from "./ui/kit";

export default function VerificationMethodModal({ id, onContinue }) {
    const { isOpen, onOpen, onClose } = useDisclosure();
    const [method, setMethod] = useState("http");
    const [errorMessage, setErrorMessage] = useState("");
    const [loading, setLoading] = useState(false);

    const handleConfirm = async () => {
        setErrorMessage("")
        setLoading(true)
        const resp = await onContinue(id, method)
        if (resp.status == 200) {
            onClose();
        } else {
            setErrorMessage(resp.data.message)
        }
        setLoading(false)
    };

    return (
        <>
            <Button isLoading={loading} onClick={onOpen} tone="green" leftIcon={<FaCheck />} variant="outline" size="xs" className="rounded-full">Verify</Button>

            <Modal isOpen={isOpen} onClose={onClose}>
                {/* Header */}
                <div className="relative overflow-hidden">
                    <div className="absolute inset-0 bg-gradient-to-br from-emerald-600 to-teal-700"></div>
                    <div className="absolute inset-0 opacity-[0.05]" style={{
                        backgroundImage: 'linear-gradient(rgba(255,255,255,.1) 1px, transparent 1px), linear-gradient(90deg, rgba(255,255,255,.1) 1px, transparent 1px)',
                        backgroundSize: '20px 20px'
                    }}></div>
                    <div className="relative px-5 py-2">
                        <div className="flex items-center gap-4">
                            <div className="p-2 bg-white/15 rounded-xl">
                                <FaShieldAlt className="text-white text-sm" />
                            </div>
                            <div>
                                <h3 className="text-base font-bold text-white">Certificate Verification</h3>
                                <p className="text-xs text-white/60">Choose a validation method</p>
                            </div>
                        </div>
                    </div>
                </div>
                <ModalCloseButton onClick={onClose} className="text-white" />

                <div className="py-4 px-5">
                    <p className="text-sm text-slate-600 dark:text-slate-400 mb-4">
                        Select how you want to verify domain ownership:
                    </p>
                    <div role="radiogroup" aria-label="Validation method" className="space-y-3">
                            <label className={`flex items-center gap-4 p-4 rounded-xl border cursor-pointer transition-all ${method === 'http'
                                ? 'border-teal-500 bg-teal-500/5 dark:bg-teal-500/10'
                                : 'border-slate-200 dark:border-slate-700 hover:border-teal-300 dark:hover:border-teal-600'
                                }`}>
                                <input type="radio" name="verify-method" value="http" checked={method === "http"} onChange={() => setMethod("http")} className="h-4 w-4 shrink-0 accent-teal-500" />
                                <div>
                                    <p className="text-sm font-medium text-slate-800 dark:text-white flex items-center gap-2">
                                        <FaGlobe className="text-blue-500 text-xs" /> HTTP Challenge
                                    </p>
                                    <p className="text-2xs text-slate-400 mt-0.5">Verify via HTTP file on your server</p>
                                </div>
                            </label>
                            <label className={`flex items-center gap-4 p-4 rounded-xl border cursor-pointer transition-all ${method === 'dns'
                                ? 'border-teal-500 bg-teal-500/5 dark:bg-teal-500/10'
                                : 'border-slate-200 dark:border-slate-700 hover:border-teal-300 dark:hover:border-teal-600'
                                }`}>
                                <input type="radio" name="verify-method" value="dns" checked={method === "dns"} onChange={() => setMethod("dns")} className="h-4 w-4 shrink-0 accent-teal-500" />
                                <div>
                                    <p className="text-sm font-medium text-slate-800 dark:text-white flex items-center gap-2">
                                        <FaGlobe className="text-violet-500 text-xs" /> DNS Challenge
                                    </p>
                                    <p className="text-2xs text-slate-400 mt-0.5">Verify via DNS TXT record</p>
                                </div>
                            </label>
                    </div>

                    {errorMessage && (
                        <div role="alert" className="relative mt-4 flex items-start gap-3 rounded-xl bg-red-50 p-4 pr-10 dark:bg-red-900/20">
                            <FaExclamationCircle className="mt-0.5 shrink-0 text-red-500" />
                            <div className="min-w-0 flex-1">
                                <p className="text-sm font-bold">Verification Failed</p>
                                <p className="break-all text-xs">{errorMessage}</p>
                            </div>
                            <button type="button" aria-label="Dismiss" onClick={() => setErrorMessage("")} className="absolute right-2 top-2 rounded-lg p-2 hover:bg-black/5 dark:hover:bg-white/10"><FaTimes /></button>
                        </div>
                    )}
                </div>

                <div className="flex items-center justify-end gap-3 px-5 pb-4 border-t border-slate-100 pt-4 dark:border-slate-700">
                    <Button onClick={onClose} variant="ghost" size="sm" className="rounded-2xl px-4">
                        Cancel
                    </Button>
                    <Button isLoading={loading} tone="teal" onClick={handleConfirm} size="sm" leftIcon={<FaCheck />} className="rounded-2xl px-4 hover:-translate-y-px hover:shadow-lg !transition-all">
                        Verify Certificate
                    </Button>
                </div>
            </Modal>
        </>
    );
}
