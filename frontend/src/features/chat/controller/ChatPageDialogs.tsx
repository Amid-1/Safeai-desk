// frontend/src/features/chat/controller/ChatPageDialogs.tsx
// ============================================================
// frontend/src/features/chat/controller/ChatPageDialogs.tsx
// ============================================================
import {useNavigate} from 'react-router-dom'
import type {ChatPageController} from './useChatPageController'
import ChatTitleEditor from '../ui/ChatTitleEditor'
import Modal from '../../../shared/ui/Modal'
import ConfirmDialog from '../../../shared/ui/ConfirmDialog'

type ChatPageDialogsProps = {
    controller: Pick<ChatPageController,
        | 'chatToRename'
        | 'renamingChatId'
        | 'setChatToRename'
        | 'handleRenameFromHistory'
        | 'archiveHasDraft'
        | 'chatToArchive'
        | 'archivingChatId'
        | 'setChatToArchive'
        | 'handleArchiveChat'
        | 'selectedTrustItem'
        | 'setSelectedTrustItem'
    >
}

export default function ChatPageDialogs({controller}: ChatPageDialogsProps) {
    const navigate = useNavigate()
    const {
        chatToRename,
        renamingChatId,
        setChatToRename,
        handleRenameFromHistory,
        chatToArchive,
        archivingChatId,
        setChatToArchive,
        handleArchiveChat,
        selectedTrustItem,
        setSelectedTrustItem,
    } = controller

    return (
        <>
            {chatToRename && (
                <Modal
                    title="Переименовать чат"
                    size="sm"
                    onClose={() => setChatToRename(null)}
                    closeDisabled={renamingChatId === chatToRename.id}
                    closeOnBackdrop={renamingChatId !== chatToRename.id}
                >
                    <p className="chat-rename-description">
                        Изменится только название чата. Сообщения и история
                        запросов сохранятся.
                    </p>
                    <ChatTitleEditor
                        key={chatToRename.id}
                        title={chatToRename.title}
                        onSave={handleRenameFromHistory}
                        initiallyEditing
                        onSaved={() => setChatToRename(null)}
                        onCancelEditing={() => setChatToRename(null)}
                    />
                </Modal>
            )}

            {chatToArchive && (
                <ConfirmDialog
                    title="Архивировать чат?" className="archive-confirm"
                    message={<>Чат «{chatToArchive.title.trim()}» переместится в архив. Вы сможете восстановить его со всеми сообщениями.
                        {controller.archiveHasDraft && <span className="archive-warning">Несохранённый черновик этого чата будет удалён.</span>}</>}
                    confirmText="Архивировать чат"
                    loading={archivingChatId === chatToArchive.id}
                    onCancel={() => setChatToArchive(null)}
                    onConfirm={async () => {
                        if (!await handleArchiveChat(chatToArchive)) {
                            throw new Error('Дождитесь завершения запроса.')
                        }
                        await navigate('/chat/archive', {state: {archivedChatId: chatToArchive.id}})
                    }}
                />
            )}

            {selectedTrustItem && (
                <Modal
                    title={selectedTrustItem.title}
                    size="sm"
                    descriptionId="chat-trust-description"
                    onClose={() => setSelectedTrustItem(null)}
                >
                    <div className="chat-trust-dialog">
                        <div className="chat-trust-dialog__icon" aria-hidden="true">
                            {selectedTrustItem.icon}
                        </div>
                        <p id="chat-trust-description">
                            {selectedTrustItem.description}
                        </p>
                        <ul>
                            {selectedTrustItem.checks.map((check) => (
                                <li key={check}>{check}</li>
                            ))}
                        </ul>
                        <button
                            type="button"
                            onClick={() => setSelectedTrustItem(null)}
                        >
                            Понятно
                        </button>
                    </div>
                </Modal>
            )}
        </>
    )
}
