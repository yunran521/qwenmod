package me.rerere.rikkahub.data.workspace

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.bettertext.markdown.MarkdownBlock
import me.rerere.bettertext.markdown.MarkdownInline
import me.rerere.bettertext.markdown.parseMarkdown
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.workspace.WorkspaceLayout
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/** A file reference that is safe to hand to the workspace backend. */
data class WorkspaceFileReference(
    val path: String,
    val source: Source,
    val lastWriteId: String? = null,
) {
    enum class Source { MARKDOWN, TOOL, SHELL }
}

/** Pure path and message extraction helpers shared by rendering and file cards. */
object WorkspaceFileReferences {
    internal const val MAX_SHELL_FILES = 12
    internal const val MAX_SHELL_CHARS = 64 * 1024
    private val pathToken = Regex("""(?<![\p{L}\p{N}_./])/(?!/)[^\s"'<>\x60\\]+""")

    /**
     * Resolves a Markdown destination only when it belongs to the bound workspace.
     * Ordinary web links and website-relative links intentionally return null.
     */
    fun resolve(raw: String, layout: WorkspaceLayout?): String? {
        val value = raw.trim().removeSurrounding("<", ">")
        if (value.isEmpty() || value.startsWith("//")) return null
        val path = when {
            value.startsWith("sandbox:/", ignoreCase = true) -> value.substringAfter(':')
            value.startsWith('/') -> value
            else -> return null
        }.substringBefore('?').substringBefore('#')
        // URLDecoder uses form encoding. A literal plus is part of a URL path, not a space.
        val decoded = runCatching {
            URLDecoder.decode(path.replace("+", "%2B"), StandardCharsets.UTF_8.name())
        }.getOrNull() ?: return null
        return layout?.resolveDeliveryPath(decoded)
    }

    /** Only for unavailable-link feedback. Authorization always goes through resolveDeliveryPath. */
    fun isWorkspaceLike(raw: String, layout: WorkspaceLayout? = null): Boolean {
        val value = raw.trim()
        if (value.startsWith("sandbox:/", ignoreCase = true)) return true
        val path = value.substringBefore('?').substringBefore('#')
        if (layout != null && (path == layout.workspaceDir || path.startsWith("${layout.workspaceDir}/"))) return true
        return path == "/workspace" || path.startsWith("/workspace/") ||
            path == "/upload" || path.startsWith("/upload/") ||
            path == "/skills" || path.startsWith("/skills/") ||
            path == "/builtin_skills" || path.startsWith("/builtin_skills/") ||
            path == "/tool_outputs" || path.startsWith("/tool_outputs/")
    }

    /** Use the renderer's parser so balanced parentheses, titles and escapes follow Markdown rules. */
    fun extractMarkdownLinks(text: String, layout: WorkspaceLayout?): List<String> {
        if (layout == null || ']' !in text) return emptyList()
        val paths = mutableListOf<String>()
        fun inlines(nodes: List<MarkdownInline>) {
            for (node in nodes) {
                when (node) {
                    is MarkdownInline.Link -> {
                        resolve(node.destination, layout)?.let(paths::add)
                        inlines(node.children)
                    }
                    is MarkdownInline.Image -> resolve(node.url, layout)?.let(paths::add)
                    is MarkdownInline.Styled -> inlines(node.children)
                    else -> Unit
                }
            }
        }
        fun blocks(nodes: List<MarkdownBlock>) {
            for (node in nodes) {
                when (node) {
                    is MarkdownBlock.Paragraph -> inlines(node.content)
                    is MarkdownBlock.Heading -> inlines(node.content)
                    is MarkdownBlock.Quote -> blocks(node.children)
                    is MarkdownBlock.ListBlock -> node.items.forEach { blocks(it.children) }
                    is MarkdownBlock.Table -> (listOf(node.header) + node.rows).forEach { row ->
                        row.forEach { inlines(it.content) }
                    }
                    is MarkdownBlock.Details -> {
                        inlines(node.summary)
                        blocks(node.children)
                    }
                    is MarkdownBlock.Container -> blocks(node.children)
                    else -> Unit
                }
            }
        }
        blocks(parseMarkdown(text).blocks)
        return paths
    }

    private fun UIMessagePart.Tool.successfulWrite(): Boolean {
        if (!isExecuted) return false
        if (approvalState is ToolApprovalState.Denied || approvalState is ToolApprovalState.Pending) return false
        // AgentLoop also gives denied, skipped and failed tools a nonempty output.
        return output.none { part ->
            if (part !is UIMessagePart.Text || !part.text.trimStart().startsWith('{')) return@none false
            val result = runCatching { JsonInstant.parseToJsonElement(part.text) as? JsonObject }.getOrNull()
            val error = result?.get("error")
            (error != null && error !is JsonNull) || (result?.get("status") as? JsonPrimitive)?.content == "cancelled"
        }
    }

    private val shellField = Regex("""[,{]\s*"(?:stdout|stderr|output)"\s*:\s*"""")

    // WorkspaceTools wraps logs in a flat JSON object. Close a clipped string at the
    // last complete escape so a long output never needs parsing beyond the scan budget.
    private fun closeShellPrefix(prefix: String): String {
        val start = shellField.findAll(prefix).lastOrNull()?.range?.last ?: return ""
        var end = start + 1
        while (end < prefix.length && prefix[end] != '"') {
            val width = when {
                prefix[end] != '\\' -> 1
                prefix.getOrNull(end + 1) == 'u' -> 6
                else -> 2
            }
            if (end + width > prefix.length) break
            end += width
        }
        // A field closed before the cutoff has a complete last filename.
        val suffix = if (prefix.getOrNull(end) == '"') " \"}" else "\"}"
        return prefix.take(end) + suffix
    }

    private fun shellText(raw: String, clipped: Boolean): String {
        if (!raw.trimStart().startsWith('{')) return raw // Legacy plain text
        val json = if (clipped) closeShellPrefix(raw).ifEmpty { return "" } else raw
        val result = runCatching { JsonInstant.parseToJsonElement(json) as? JsonObject }.getOrNull() ?: return ""
        if (result["error"]?.let { it !is JsonNull } == true) return ""
        return listOf("stdout", "stderr", "output").mapNotNull { name ->
            (result[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
        }.joinToString("\n")
    }

    /** Collects assistant delivery paths from text, tool records, and detectable shell output. */
    fun collect(parts: List<UIMessagePart>, layout: WorkspaceLayout?): List<WorkspaceFileReference> {
        if (layout == null) return emptyList()
        val result = LinkedHashMap<String, WorkspaceFileReference>()
        fun add(path: String, source: WorkspaceFileReference.Source, writeId: String? = null) {
            // Tool paths are file names and Markdown destinations have already been decoded.
            layout.resolveDeliveryPath(path)?.let { normalized ->
                val previous = result[normalized]
                if (previous == null || writeId != null) {
                    result[normalized] = WorkspaceFileReference(normalized, previous?.source ?: source, writeId)
                }
            }
        }
        // Explicit references share the original message order and never spend the shell budget.
        parts.forEach { part ->
            when (part) {
                is UIMessagePart.Text -> extractMarkdownLinks(part.text, layout).forEach {
                    add(it, WorkspaceFileReference.Source.MARKDOWN)
                }
                is UIMessagePart.Tool -> {
                    if (part.toolName == "workspace_write_file" || part.toolName == "workspace_edit_file") {
                        if (!part.successfulWrite()) return@forEach
                        val path = runCatching {
                            part.inputAsJson().jsonObject["path"]?.jsonPrimitive?.content
                        }.getOrNull()
                        val file = if (path?.startsWith("sandbox:/", ignoreCase = true) == true) {
                            resolve(path, layout)
                        } else {
                            path
                        }
                        file?.let { add(it, WorkspaceFileReference.Source.TOOL, part.toolCallId) }
                    }
                }
                else -> Unit
            }
        }
        // Bound both the work on duplicate-heavy logs and the number of speculative SFTP reads.
        val limit = result.size + MAX_SHELL_FILES
        var remaining = MAX_SHELL_CHARS
        shell@ for (part in parts) {
            if (part !is UIMessagePart.Tool || !part.isExecuted) continue
            if (part.approvalState is ToolApprovalState.Denied) continue
            if (part.toolName != "workspace_shell" && part.toolName != "workspace_shell_output") continue
            for (output in part.output) {
                if (output !is UIMessagePart.Text) continue
                val raw = output.text.take(remaining)
                remaining -= raw.length
                val clipped = raw.length < output.text.length
                val text = shellText(raw, clipped)
                for (token in pathToken.findAll(text)) {
                    // Never turn a filename cut at the scan boundary into a different path.
                    if (clipped && token.range.last == text.lastIndex) break@shell
                    add(token.value.trimEnd('.', ',', ';', ':', ')', ']', '}'), WorkspaceFileReference.Source.SHELL)
                    if (result.size == limit) break@shell
                }
                if (remaining == 0) break@shell
            }
        }
        return result.values.toList()
    }
}
