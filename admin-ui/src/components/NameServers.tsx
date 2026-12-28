import React, { useState } from "react";
import { FaExclamationTriangle, FaGlobe, FaPlusCircle, FaTrash, FaTrashAlt } from "react-icons/fa";
import { Button, IconButton, Modal, ModalCloseButton, useDisclosure } from "./ui/kit";
import { inputCls } from "./ui/controls";

const NameServers = ({ nameServers, onSave, onDelete }: { nameServers: any[], onSave: (name, ip) => Promise<void>, onDelete: (id) => Promise<void> }) => {
    const [newNameServer, setNewNameServer] = useState("");
    const { isOpen, onOpen, onClose } = useDisclosure();
    const [deleteIndex, setDeleteIndex] = useState<string | null>(null);

    const addNameServer = async () => {
        if (newNameServer.trim() !== "") {
            await onSave(newNameServer.trim(), "")
            setNewNameServer("");
        }
    };

    const confirmDelete = (serverid) => {
        setDeleteIndex(serverid);
        onOpen();
    };

    const deleteNameServer = async () => {
        if (deleteIndex !== null) {
            await onDelete(deleteIndex)
            onClose();
        }
    };

    return (
        <div className="w-full max-w-md">
            {/* Header */}
            <div className="flex items-center justify-between mb-4">
                <div className="flex items-center gap-2">
                    <div className="p-2 bg-gradient-to-br from-blue-500/10 to-indigo-500/10 rounded-xl">
                        <FaGlobe className="text-blue-500 text-sm" />
                    </div>
                    <div>
                        <h3 className="text-sm font-bold text-slate-800 dark:text-white">Name Servers</h3>
                        <p className="text-2xs text-slate-400">{nameServers.length} configured</p>
                    </div>
                </div>
            </div>

            {/* Server List */}
            <div className="space-y-2 mb-4">
                {nameServers.map((server, index) => (
                    <div key={index} className="flex items-center gap-4 p-4 rounded-xl border border-slate-200 dark:border-slate-700 bg-slate-50/50 dark:bg-slate-800/30 hover:border-blue-300 dark:hover:border-blue-600 transition-all group">
                        <div className="w-8 h-8 rounded-full bg-gradient-to-br from-blue-500 to-indigo-500 flex items-center justify-center flex-shrink-0">
                            <span className="text-2xs font-bold text-white">{index + 1}</span>
                        </div>
                        <span className="text-sm font-mono text-slate-700 dark:text-slate-300 flex-1 truncate">{server.name}</span>
                        <IconButton aria-label="Delete Name Server" icon={<FaTrashAlt />} onClick={() => confirmDelete(server.id)} tone="red" variant="ghost" size="sm" className="rounded-full opacity-50 group-hover:opacity-100" />
                    </div>
                ))}
            </div>

            {/* Add Input */}
            <div className="flex gap-2">
                <input
                    placeholder="Enter name server"
                    value={newNameServer}
                    onChange={(e) => setNewNameServer(e.target.value)}
                    className={inputCls}
                />
                <IconButton icon={<FaPlusCircle />} aria-label="Add" size="sm" tone="blue" onClick={addNameServer} isDisabled={!newNameServer.trim()} className="rounded-full" />
            </div>

            {/* Delete Confirmation Modal */}
            <Modal isOpen={isOpen} onClose={onClose}>
                <ModalCloseButton onClick={onClose} />
                <div className="pt-5 pb-4 px-5">
                    <div className="flex flex-col items-center text-center">
                        <div className="w-14 h-14 rounded-full bg-red-500/10 flex items-center justify-center mb-4">
                            <FaExclamationTriangle className="text-red-500 text-xl" />
                        </div>
                        <h3 className="text-base font-bold text-slate-800 dark:text-white mb-1">
                            Delete Name Server
                        </h3>
                        <p className="text-sm text-slate-500 dark:text-slate-400">
                            Are you sure you want to remove this name server?
                        </p>
                    </div>
                </div>
                <div className="flex items-center justify-center gap-3 px-5 pb-4 pt-2">
                    <Button onClick={onClose} variant="ghost" size="sm" className="rounded-2xl px-4">
                        Cancel
                    </Button>
                    <Button tone="red" onClick={deleteNameServer} size="sm" leftIcon={<FaTrash />} className="rounded-2xl px-4 hover:-translate-y-px hover:shadow-lg !transition-all">
                        Delete
                    </Button>
                </div>
            </Modal>
        </div>
    );
};

export default NameServers;