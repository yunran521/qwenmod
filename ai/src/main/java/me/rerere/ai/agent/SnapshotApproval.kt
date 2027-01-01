package me.rerere.ai.agent

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

private const val APPROVAL_SNAPSHOT = "agent.approvalSnapshot"

/**
 * Opt-in [Tool.needsApproval] for actions bound to a particular observation. Only an opaque,
 * session-specific ID goes on the pending call. A null result skips the prompt, never grants
 * approval. The tool must verify [isApproved] under its execution lock before any side effect.
 */
class SnapshotApproval(internal val snapshotFor: (JsonElement) -> String?) : (JsonElement) -> Boolean {
    override fun invoke(args: JsonElement): Boolean = snapshotFor(args) != null

    private class Execution(val policy: SnapshotApproval, val approvedId: String?) : AbstractCoroutineContextElement(
        Key
    ) {
        companion object Key : CoroutineContext.Key<Execution>
    }

    suspend fun isApproved(snapshotId: String): Boolean {
        val execution = currentCoroutineContext()[Execution] ?: return false
        return execution.policy === this && execution.approvedId == snapshotId
    }

    internal suspend fun execute(call: UIMessagePart.Tool, tool: Tool, args: JsonElement): List<UIMessagePart> {
        val approvedId = if (call.approvalState == ToolApprovalState.Approved) {
            (call.metadata?.get(APPROVAL_SNAPSHOT) as? JsonPrimitive)?.takeIf { it.isString }?.content
        } else {
            null
        }
        return withContext(Execution(this, approvedId)) { tool.execute(args) }
    }
}

internal fun UIMessagePart.Tool.requestApproval(tool: Tool, args: JsonElement): UIMessagePart.Tool {
    if (approvalState != ToolApprovalState.Auto) return this
    val policy = tool.needsApproval
    if (policy is SnapshotApproval) {
        val id = policy.snapshotFor(args) ?: return this
        return copy(
            approvalState = ToolApprovalState.Pending,
            metadata = JsonObject(metadata.orEmpty() + (APPROVAL_SNAPSHOT to JsonPrimitive(id))),
        )
    }
    return if (policy(args)) copy(approvalState = ToolApprovalState.Pending) else this
}
