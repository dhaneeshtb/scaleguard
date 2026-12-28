import axios from "axios";
import { useEffect, useState } from "react";
import { useAuth } from "../contexts/AuthContext";
import { FaExclamationTriangle, FaTrash, FaTrashAlt } from "react-icons/fa";
import { deleteSource } from "./sourceupdate";
import { Button, IconButton, Modal, ModalCloseButton, useDisclosure } from "./ui/kit";

export default function DeleteSystem({ source, id, onUpdate = () => { }, buttonType = "small", onAction = null }: { source: string, id: string, onUpdate?: any, buttonType?: string, onAction?: any }) {
    const { isOpen, onOpen, onClose } = useDisclosure()
    const [saving, setSaving] = useState<boolean>(false);
    const { auth } = useAuth() as any

    const onSave = async () => {
        setSaving(true)
        if (onAction) {
            (onAction as any)();
        } else {
            await deleteSource(source, id, auth);
            await onUpdate()
        }
        setSaving(false);
        onClose();
    }

    useEffect(() => { }, [id, source])

    return (
        <>
            {buttonType == "small" ?
                <IconButton tone="red" aria-label='Delete' onClick={onOpen} icon={<FaTrashAlt />} variant="outline" size="xs" className="rounded-xl" />
                :
                <Button isLoading={saving} onClick={onOpen} tone="red" leftIcon={<FaTrash />} variant="outline" size="xs" className="rounded-full">Delete</Button>
            }

            <Modal isOpen={isOpen} onClose={onClose}>
                <ModalCloseButton onClick={onClose} />
                <div className="pt-5 pb-4 px-5">
                    <div className="flex flex-col items-center text-center">
                        <div className="w-14 h-14 rounded-full bg-red-500/10 flex items-center justify-center mb-4">
                            <FaExclamationTriangle className="text-red-500 text-xl" />
                        </div>
                        <h3 className="text-base font-bold text-slate-800 dark:text-white mb-1">
                            Confirm Deletion
                        </h3>
                        <p className="text-sm text-slate-500 dark:text-slate-400">
                            Are you sure you want to delete this <span className="font-semibold text-slate-700 dark:text-slate-300">{source}</span>?
                        </p>
                        <p className="text-2xs text-slate-400 dark:text-slate-500 font-mono mt-2 break-all max-w-xs">
                            {id}
                        </p>
                    </div>
                </div>

                <div className="flex items-center justify-center gap-3 px-5 pb-4 pt-2">
                    <Button onClick={onClose} variant="ghost" size="sm" className="rounded-2xl px-4 !text-slate-600 dark:!text-slate-400">
                        Cancel
                    </Button>
                    <Button isLoading={saving} tone="red" onClick={onSave} size="sm" leftIcon={<FaTrash />} className="rounded-2xl px-4 hover:-translate-y-px hover:shadow-lg !transition-all">
                        Delete
                    </Button>
                </div>
            </Modal>
        </>
    )
}