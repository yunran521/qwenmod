package me.rerere.rikkahub.data.ai.transformers

import io.pebbletemplates.pebble.PebbleEngine
import io.pebbletemplates.pebble.loader.Loader
import io.pebbletemplates.pebble.template.PebbleTemplate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.utils.toLocalDate
import me.rerere.rikkahub.utils.toLocalTime
import java.io.Reader
import java.io.StringReader
import java.io.StringWriter
import kotlin.time.toJavaInstant

class TemplateTransformer(
    private val engine: PebbleEngine,
    private val settingsStore: SettingsStore
) : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val template = engine.getTemplate(ctx.assistant.id.toString())
        val timeZone = TimeZone.currentSystemDefault()
        return messages.map { message ->
            if (message.isSynthetic) return@map message

            // 使用消息本身的发送时间而不是当前时间, 保证多次请求时渲染结果稳定, 不破坏 prompt 缓存
            val createdAt = message.createdAt.toInstant(timeZone).toJavaInstant()
            message.copy(
                parts = message.parts.map { part ->
                    when (part) {
                        is UIMessagePart.Text -> {
                            part.copy(text = evaluateTemplate(
                                template = template,
                                text = part.text,
                                role = message.role.name.lowercase(),
                                createdAt = createdAt,
                            ))
                        }

                        // A steer is represented as a Notice until the request is
                        // expanded into a user message. Transform its text here so
                        // quoted steers follow the same template path as normal
                        // user messages. Other notices remain system-generated
                        // content and retain their existing behavior.
                        is UIMessagePart.Notice if part.metadata?.get(
                            "steer"
                        )?.jsonPrimitive?.contentOrNull == "true" -> {
                            part.copy(text = evaluateTemplate(
                                template = template,
                                text = part.text,
                                role = "user",
                                createdAt = createdAt,
                            ))
                        }

                        else -> part
                    }
                }
            )
        }
    }

    private fun evaluateTemplate(
        template: PebbleTemplate,
        text: String,
        role: String,
        createdAt: java.time.Instant,
    ): String {
        val result = StringWriter()
        template.evaluate(
            result,
            mapOf(
                "message" to text,
                "role" to role,
                "time" to createdAt.toLocalTime(),
                "date" to createdAt.toLocalDate(),
            )
        )
        return result.toString()
    }
}

class AssistantTemplateLoader(private val settingsStore: SettingsStore) : Loader<String> {
    override fun getReader(cacheKey: String?): Reader? {
        val content = settingsStore.settingsFlow.value.assistants
            .find { it.id.toString() == cacheKey }?.messageTemplate
            ?: return null
        return StringReader(content)
    }

    override fun setCharset(charset: String?) {}

    override fun setPrefix(prefix: String?) {}

    override fun setSuffix(suffix: String?) {}

    override fun resolveRelativePath(
        relativePath: String?,
        anchorPath: String?
    ): String? {
        return relativePath
    }

    override fun createCacheKey(templateName: String?): String? {
        return templateName
    }

    override fun resourceExists(templateName: String?): Boolean {
        return settingsStore.settingsFlow.value.assistants.any { it.id.toString() == templateName }
    }
}
