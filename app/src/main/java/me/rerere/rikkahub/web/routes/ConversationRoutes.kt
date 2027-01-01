package me.rerere.rikkahub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import me.rerere.ai.provider.ModelType
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.InputAdmissionDecision
import me.rerere.rikkahub.service.NO_REGENERATION_INPUT
import me.rerere.rikkahub.service.canRegenerate
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.web.dto.ConversationDto
import me.rerere.rikkahub.web.dto.ConversationNodeUpdateEvent
import me.rerere.rikkahub.web.dto.ConversationSnapshotEvent
import me.rerere.rikkahub.web.dto.EditMessageRequest
import me.rerere.rikkahub.web.dto.ErrorEvent
import me.rerere.rikkahub.web.dto.ForkConversationRequest
import me.rerere.rikkahub.web.dto.ForkConversationResponse
import me.rerere.rikkahub.web.dto.MessageSearchResultDto
import me.rerere.rikkahub.web.dto.MoveConversationRequest
import me.rerere.rikkahub.web.dto.MoveConversationToFolderRequest
import me.rerere.rikkahub.web.dto.PagedResult
import me.rerere.rikkahub.web.dto.RegenerateRequest
import me.rerere.rikkahub.web.dto.SelectMessageNodeRequest
import me.rerere.rikkahub.web.dto.SendMessageRequest
import me.rerere.rikkahub.web.dto.SendMessageResponse
import me.rerere.rikkahub.web.dto.ToolApprovalRequest
import me.rerere.rikkahub.web.dto.UpdateConversationConfigRequest
import me.rerere.rikkahub.web.dto.UpdateConversationInjectionsRequest
import me.rerere.rikkahub.web.dto.UpdateConversationTitleRequest
import me.rerere.rikkahub.web.dto.toDto
import me.rerere.rikkahub.web.dto.toListDto
import me.rerere.rikkahub.web.dto.toQueueDto
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

fun Route.conversationRoutes(
    chatService: ChatService,
    conversationRepo: ConversationRepository,
    folderRepo: FolderRepository,
    settingsStore: SettingsStore,
    filesManager: FilesManager,
) {
    route("/conversations") {
        // GET /api/conversations - List conversations of current assistant
        get {
            val settings = settingsStore.awaitLoaded()
            val generationJobs = chatService.getConversationJobs().first()
            val conversations = conversationRepo
                .getConversationsOfAssistant(settings.assistantId)
                .first()
                .map { conversation ->
                    conversation.toListDto(isGenerating = generationJobs[conversation.id] != null)
                }
            call.respond(conversations)
        }

        // GET /api/conversations/paged?offset=0&limit=20&query=foo&folderId=none|<uuid>
        // folderId: absent = all conversations, "none" = unfiled only, <uuid> = that folder
        get("/paged") {
            val settings = settingsStore.awaitLoaded()
            val offset = call.request.queryParameters["offset"]?.toIntOrNull() ?: 0
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 20
            val query = call.request.queryParameters["query"]?.trim().orEmpty()
            val folderParam = call.request.queryParameters["folderId"]?.trim()

            if (offset < 0) {
                throw BadRequestException("offset must be >= 0")
            }
            if (limit !in 1..100) {
                throw BadRequestException("limit must be in 1..100")
            }

            val page = when {
                // Search ignores folder filter (searches across all conversations of the assistant)
                query.isNotBlank() -> conversationRepo.searchConversationsOfAssistantPage(
                    assistantId = settings.assistantId,
                    titleKeyword = query,
                    offset = offset,
                    limit = limit
                )

                folderParam == null -> conversationRepo.getConversationsOfAssistantPage(
                    assistantId = settings.assistantId,
                    offset = offset,
                    limit = limit
                )

                folderParam.isEmpty() || folderParam == "none" ->
                    conversationRepo.getUnfiledConversationsOfAssistantPage(
                        assistantId = settings.assistantId,
                        offset = offset,
                        limit = limit
                    )

                else -> conversationRepo.getConversationsOfFolderPage(
                    folderId = folderParam.toUuid("folderId"),
                    offset = offset,
                    limit = limit
                )
            }
            val generationJobs = chatService.getConversationJobs().first()

            call.respond(
                PagedResult(
                    items = page.items.map { conversation ->
                        conversation.toListDto(isGenerating = generationJobs[conversation.id] != null)
                    },
                    nextOffset = page.nextOffset
                )
            )
        }

        // GET /api/conversations/search?query=foo - Full-text search messages
        get("/search") {
            val query = call.request.queryParameters["query"]?.trim().orEmpty()
            if (query.isBlank()) {
                call.respond(emptyList<MessageSearchResultDto>())
                return@get
            }
            val results = conversationRepo.searchMessages(query)
            call.respond(results.map { result ->
                MessageSearchResultDto(
                    nodeId = result.nodeId,
                    messageId = result.messageId,
                    conversationId = result.conversationId,
                    title = result.title,
                    updateAt = result.updateAt.toEpochMilli(),
                    snippet = result.snippet,
                )
            })
        }

        // GET /api/conversations/{id} - Get single conversation
        get("/{id}") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val tailLimit = call.request.queryParameters["tail"]?.let { raw ->
                val value = raw.toIntOrNull() ?: throw BadRequestException("tail must be an integer")
                if (value !in 1..200) throw BadRequestException("tail must be between 1 and 200")
                value
            }
            val before = call.request.queryParameters["before"]?.let { raw ->
                val value = raw.toIntOrNull() ?: throw BadRequestException("before must be an integer")
                if (value < 0) throw BadRequestException("before must be >= 0")
                value
            }
            val conversation = chatService.getConversation(uuid)
                ?: throw NotFoundException("Conversation not found")

            val isGenerating = chatService.getGenerationJobStateFlow(uuid).first() != null
            val queue = chatService.getInboxFlow(uuid).first().toQueueDto()
            call.respond(conversation.toDto(isGenerating, queue, tailLimit = tailLimit, before = before))
        }

        // DELETE /api/conversations/{id} - Delete conversation
        delete("/{id}") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            conversationRepo.requireConversation(uuid)

            chatService.deleteConversation(uuid)
            call.respond(HttpStatusCode.NoContent)
        }

        // POST /api/conversations/{id}/pin - Toggle pinned status
        post("/{id}/pin") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            chatService.toggleConversationPinned(uuid)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/regenerate-title - Regenerate conversation title
        post("/{id}/regenerate-title") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            conversationRepo.requireConversation(uuid)

            chatService.generateTitle(uuid, force = true)
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/title - Update conversation title
        post("/{id}/title") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<UpdateConversationTitleRequest>()
            val title = request.title.trim()

            if (title.isEmpty()) {
                throw BadRequestException("Title must not be blank")
            }

            conversationRepo.requireConversation(uuid)

            chatService.updateTitle(uuid, title)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/injections - Update conversation-scoped prompt injections
        post("/{id}/injections") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<UpdateConversationInjectionsRequest>()
            conversationRepo.requireConversation(uuid)

            val (modeInjectionIds, lorebookIds) = validateConversationInjectionIds(
                settings = settingsStore.awaitLoaded(),
                modeInjectionIds = request.modeInjectionIds,
                lorebookIds = request.lorebookIds,
            )
            // 已开始的会话自己持有注入绑定
            chatService.updateChatAssistant(uuid) {
                it.copy(modeInjectionIds = modeInjectionIds, lorebookIds = lorebookIds)
            }

            val isGenerating = chatService.getGenerationJobStateFlow(uuid).first() != null
            val queue = chatService.getInboxFlow(uuid).first().toQueueDto()
            call.respond(HttpStatusCode.OK, chatService.getConversationFlow(uuid).first().toDto(isGenerating, queue))
        }

        // POST /api/conversations/{id}/config - Update the chat configuration held by the conversation
        post("/{id}/config") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<UpdateConversationConfigRequest>()
            conversationRepo.requireConversation(uuid)

            val settings = settingsStore.awaitLoaded()
            val chatModelId = request.chatModelId?.toUuid("chatModelId")?.also { modelId ->
                val model = settings.findModelById(modelId)
                    ?: throw NotFoundException("Model not found")
                if (model.type != ModelType.CHAT) {
                    throw BadRequestException("chatModelId must be a chat model")
                }
            }
            val mcpServers = request.mcpServerIds?.map { it.toUuid("mcpServerIds") }?.toSet()?.also { ids ->
                if (!settings.mcpServers.map { it.id }.containsAll(ids)) {
                    throw BadRequestException("mcpServerIds contains unknown server id")
                }
            }

            if (chatModelId != null || request.reasoningLevel != null || mcpServers != null) {
                chatService.updateChatAssistant(uuid) { assistant ->
                    assistant.copy(
                        chatModelId = chatModelId ?: assistant.chatModelId,
                        reasoningLevel = request.reasoningLevel ?: assistant.reasoningLevel,
                        mcpServers = mcpServers ?: assistant.mcpServers,
                    )
                }
            }
            if (request.enableWebSearch != null || request.builtInSearch != null) {
                chatService.updateChatSearch(uuid, request.enableWebSearch, request.builtInSearch)
            }

            val isGenerating = chatService.getGenerationJobStateFlow(uuid).first() != null
            val queue = chatService.getInboxFlow(uuid).first().toQueueDto()
            call.respond(HttpStatusCode.OK, chatService.getConversationFlow(uuid).first().toDto(isGenerating, queue))
        }

        // POST /api/conversations/{id}/move - Move conversation to another assistant
        post("/{id}/move") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<MoveConversationRequest>()
            val targetAssistantId = request.assistantId.toUuid("assistant id")

            val settings = settingsStore.awaitLoaded()
            if (settings.assistants.none { it.id == targetAssistantId }) {
                throw BadRequestException("Assistant not found")
            }

            chatService.moveConversationToAssistant(uuid, targetAssistantId)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/folder - Move conversation to a folder (null = unfiled)
        post("/{id}/folder") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<MoveConversationToFolderRequest>()

            val conversation = conversationRepo.getConversationById(uuid)
                ?: throw NotFoundException("Conversation not found")

            val targetFolderId = request.folderId?.takeIf { it.isNotBlank() }?.toUuid("folder id")
            if (targetFolderId != null) {
                val folder = folderRepo.getFolderById(targetFolderId)
                    ?: throw NotFoundException("Folder not found")
                if (folder.assistantId != conversation.assistantId) {
                    throw BadRequestException("Folder belongs to another assistant")
                }
            }

            chatService.moveConversationToFolder(uuid, targetFolderId)
            call.respond(HttpStatusCode.OK, mapOf("status" to "updated"))
        }

        // POST /api/conversations/{id}/messages - Send a message
        post("/{id}/messages") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<SendMessageRequest>()
            // MOD r25 (F-RDATA-20)：拒绝托管目录之外的 file:// 附件
            request.parts.requireManagedAttachments(filesManager)
            val folderId = request.folderId?.takeIf { it.isNotBlank() }?.toUuid("folder id")

            chatService.ensureConversationLoaded(uuid)
            if (folderId != null) chatService.updateDraftConversationFolder(uuid, folderId)
            val admission = chatService.sendMessageWithAdmission(
                conversationId = uuid,
                content = request.parts,
                answer = true,
                quote = request.quote,
            )
            val response = when (admission) {
                is InputAdmissionDecision.Steer -> SendMessageResponse(
                    admission = "steer",
                    steerTiming = admission.timing.name,
                )
                is InputAdmissionDecision.Queue -> SendMessageResponse(
                    admission = "queue",
                    queueHint = admission.hint.name,
                )
                is InputAdmissionDecision.Reject, null -> SendMessageResponse(admission = "rejected")
            }

            call.respond(HttpStatusCode.Accepted, response)
        }

        // DELETE /api/conversations/{id}/queue/{itemId} - Remove a queued message / steer
        delete("/{id}/queue/{itemId}") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val itemId = call.parameters["itemId"].toUuid("queue item id")
            chatService.ensureConversationLoaded(uuid)
            chatService.removeInboxItem(uuid, itemId)
            call.respond(HttpStatusCode.OK, mapOf("status" to "removed"))
        }

        // POST /api/conversations/{id}/queue/{itemId}/send-now - Move a queued message to head or turn it into a steer
        post("/{id}/queue/{itemId}/send-now") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val itemId = call.parameters["itemId"].toUuid("queue item id")
            chatService.ensureConversationLoaded(uuid)
            chatService.sendQueuedMessageNow(uuid, itemId)
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/queue/resume - Resume a paused inbox queue
        post("/{id}/queue/resume") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            chatService.ensureConversationLoaded(uuid)
            chatService.resumeInbox(uuid)
            call.respond(HttpStatusCode.OK, mapOf("status" to "resumed"))
        }

        // POST /api/conversations/{id}/messages/{messageId}/edit - Edit a message as a new branch version
        post("/{id}/messages/{messageId}/edit") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val messageId = call.parameters["messageId"].toUuid("message id")
            val request = call.receive<EditMessageRequest>()
            // MOD r25 (F-RDATA-20)：同样拒绝托管目录之外的 file:// 附件
            request.parts.requireManagedAttachments(filesManager)

            val edited = chatService.editMessage(
                conversationId = uuid,
                messageId = messageId,
                parts = request.parts,
                quote = request.quote,
                preserveQuote = request.preserveQuote,
            )
            if (!edited) throw BadRequestException("Message is missing or the edit has no content")
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/fork - Create a forked conversation up to message
        post("/{id}/fork") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<ForkConversationRequest>()
            val messageId = request.messageId.toUuid("message id")

            val fork = chatService.forkConversationAtMessage(uuid, messageId)

            call.respond(HttpStatusCode.Created, ForkConversationResponse(conversationId = fork.id.toString()))
        }

        // DELETE /api/conversations/{id}/messages/{messageId} - Delete a message
        delete("/{id}/messages/{messageId}") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val messageId = call.parameters["messageId"].toUuid("message id")

            chatService.deleteMessage(uuid, messageId)

            call.respond(HttpStatusCode.OK, mapOf("status" to "deleted"))
        }

        // POST /api/conversations/{id}/nodes/{nodeId}/select - Switch branch selection for a message node
        post("/{id}/nodes/{nodeId}/select") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val nodeId = call.parameters["nodeId"].toUuid("node id")
            val request = call.receive<SelectMessageNodeRequest>()

            chatService.selectMessageNode(uuid, nodeId, request.selectIndex)

            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/regenerate - Regenerate message
        post("/{id}/regenerate") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<RegenerateRequest>()
            val messageId = request.messageId.toUuid("message id")

            val conversation = chatService.getConversation(uuid)
                ?: throw NotFoundException("Conversation not found")
            if (conversation.getMessageNodeByMessageId(messageId) == null) {
                throw NotFoundException("Message not found")
            }
            if (!conversation.canRegenerate(messageId)) throw BadRequestException(NO_REGENERATION_INPUT)

            chatService.regenerateAtMessage(uuid, messageId)
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // POST /api/conversations/{id}/stop - Stop generation
        post("/{id}/stop") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            chatService.stopGeneration(uuid)
            call.respond(HttpStatusCode.OK, mapOf("status" to "stopped"))
        }

        // POST /api/conversations/{id}/tool-approval - Handle tool approval
        post("/{id}/tool-approval") {
            val uuid = call.parameters["id"].toUuid("conversation id")
            val request = call.receive<ToolApprovalRequest>()
            chatService.handleToolApproval(uuid, request.toolCallId, request.approved, request.reason, request.answer)
            call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
        }

        // SSE /api/conversations/{id}/stream - Stream conversation updates
        sse("/{id}/stream") {
            val id = call.parameters["id"] ?: return@sse
            val uuid = runCatching { Uuid.parse(id) }.getOrNull() ?: return@sse
            val tailLimit = call.request.queryParameters["tail"]?.toIntOrNull()?.coerceIn(1, 200)

            chatService.addConversationReference(uuid)
            try {
                // 网页端打开会话和聊天页一样切换当前助手；其余写操作只加载会话
                chatService.openConversation(uuid)
                heartbeat {
                    period = 1.seconds
                }

                var sequence = 0L
                var previousDto: ConversationDto? = null

                val knownErrorIds = chatService.errors.value.map { it.id }.toMutableSet()

                val conversationEvents = combine(
                    chatService.getConversationFlow(uuid),
                    chatService
                        .getGenerationJobStateFlow(uuid)
                        .map { it != null }
                        .distinctUntilChanged(),
                    chatService.getInboxFlow(uuid),
                ) { conversation, isGenerating, inbox ->
                    ConversationStreamPayload.Conversation(
                        conversation.toDto(isGenerating, inbox.toQueueDto(), tailLimit = tailLimit)
                    )
                }

                val errorEvents = chatService.errors.map { errors ->
                    errors
                        .asSequence()
                        .filter { it.conversationId == uuid && knownErrorIds.add(it.id) }
                        .map { chatError ->
                            chatError.error.message?.takeIf { it.isNotBlank() }
                                ?: chatError.error.toString()
                        }
                        .toList()
                }.map { events ->
                    ConversationStreamPayload.BatchErrors(events)
                }

                merge(conversationEvents, errorEvents).collect { payload ->
                    when (payload) {
                        is ConversationStreamPayload.Conversation -> {
                            sequence += 1
                            val currentDto = payload.value
                            val nodeDiff = previousDto?.singleNodeDiffOrNull(currentDto)
                            if (nodeDiff != null) {
                                val json = JsonInstant.encodeToString(
                                    ConversationNodeUpdateEvent(
                                        seq = sequence,
                                        conversationId = currentDto.id,
                                        nodeId = nodeDiff.node.id,
                                        nodeIndex = nodeDiff.nodeIndex + currentDto.messageOffset,
                                        node = nodeDiff.node,
                                        updateAt = currentDto.updateAt,
                                        isGenerating = currentDto.isGenerating
                                    )
                                )
                                send(data = json, event = "node_update")
                            } else {
                                val json = JsonInstant.encodeToString(
                                    ConversationSnapshotEvent(
                                        seq = sequence,
                                        conversation = currentDto
                                    )
                                )
                                send(data = json, event = "snapshot")
                            }
                            previousDto = currentDto
                        }

                        is ConversationStreamPayload.BatchErrors -> {
                            payload.messages.forEach { message ->
                                val json = JsonInstant.encodeToString(
                                    ErrorEvent(message = message)
                                )
                                send(data = json, event = "error")
                            }
                        }
                    }
                }
            } finally {
                chatService.removeConversationReference(uuid)
            }
        }
    }
}

private sealed interface ConversationStreamPayload {
    data class Conversation(val value: ConversationDto) : ConversationStreamPayload
    data class BatchErrors(val messages: List<String>) : ConversationStreamPayload
}

private data class ConversationInjectionIds(
    val modeInjectionIds: Set<Uuid>,
    val lorebookIds: Set<Uuid>,
)

private fun validateConversationInjectionIds(
    settings: me.rerere.rikkahub.data.datastore.Settings,
    modeInjectionIds: List<String>,
    lorebookIds: List<String>,
): ConversationInjectionIds {
    val validModeInjectionIds = settings.modeInjections.map { it.id }.toSet()
    val requestedModeInjectionIds = modeInjectionIds.map { it.toUuid("modeInjectionIds") }.toSet()
    if (!validModeInjectionIds.containsAll(requestedModeInjectionIds)) {
        throw BadRequestException("modeInjectionIds contains unknown injection id")
    }

    val validLorebookIds = settings.lorebooks.map { it.id }.toSet()
    val requestedLorebookIds = lorebookIds.map { it.toUuid("lorebookIds") }.toSet()
    if (!validLorebookIds.containsAll(requestedLorebookIds)) {
        throw BadRequestException("lorebookIds contains unknown lorebook id")
    }

    return ConversationInjectionIds(
        modeInjectionIds = requestedModeInjectionIds,
        lorebookIds = requestedLorebookIds,
    )
}

private suspend fun ConversationRepository.requireConversation(id: Uuid) {
    if (!existsConversationById(id)) throw NotFoundException("Conversation not found")
}

// MOD r25 (F-RDATA-20)：
// Web 发送/编辑接口只接受本应用托管目录（upload/images/tool_outputs/...）里的 file:// 附件。
// 老实现把 parts 原样交给 ChatService，攻击者可以塞一个指向 databases/rikka_hub.db 的 file:// URL，
// 既能在删会话时删掉数据库，也能在生成时把该文件读出来发给模型服务商。
private fun List<me.rerere.ai.ui.UIMessagePart>.requireManagedAttachments(filesManager: FilesManager) {
    forEach { part ->
        val url = when (part) {
            is me.rerere.ai.ui.UIMessagePart.Image -> part.url
            is me.rerere.ai.ui.UIMessagePart.Video -> part.url
            is me.rerere.ai.ui.UIMessagePart.Audio -> part.url
            is me.rerere.ai.ui.UIMessagePart.Document -> part.url
            else -> null
        }
        if (url != null && url.startsWith("file:") && !filesManager.isManagedChatFile(url)) {
            throw BadRequestException("Attachment path is not managed by the app: $url")
        }
    }
}
