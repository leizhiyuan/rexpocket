package me.leaver.rexpocket.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Control API revision that supports `client.keymap`, `client.action`, and `rex.ui` prompts
 * (`client_prompt_requested` / `client_prompt_ended` / `client.reply`). The handshake still
 * advertises `api_min_revision = 0`, so older Rex servers negotiate down seamlessly.
 */
const val SERVER_ACTIONS_API_REVISION = 17

/** One required argument declared by a configuration-file action's JSON Schema. */
data class ServerActionArg(
    val name: String,
    val description: String?,
)

enum class ServerActionKind { Lua, Block }

/**
 * An action the Rex server offers in the command palette: either a Lua `rex.action` from
 * `init.lua` (such as Leaf's commands) or a titled block action (such as Reset Terminal).
 */
data class ServerAction(
    val name: String,
    val kind: ServerActionKind,
    val title: String,
    val description: String?,
    val category: String,
    val keywords: String,
    val requiredArgs: List<ServerActionArg> = emptyList(),
)

/** Parsed result of `client.keymap`: the palette-visible actions and the config identity they came from. */
data class KeymapSnapshot(
    val actions: List<ServerAction>,
    val hash: String,
    val instanceId: String,
)

enum class PromptKind { Input, Pick }

data class PromptItem(
    val id: String,
    val title: String,
    val subtitle: String?,
    val icon: String?,
    val detail: String?,
    val selected: Boolean = false,
)

/**
 * A question a server action asked through `rex.ui.input` or `rex.ui.pick`, received as a
 * `client_prompt_requested` event and answered with `client.reply`.
 */
data class ServerPrompt(
    val callId: String,
    val action: String?,
    val kind: PromptKind,
    val title: String,
    val placeholder: String?,
    val value: String,
    val confirm: String?,
    val multiple: Boolean = false,
    val allowOther: Boolean = false,
    val items: List<PromptItem> = emptyList(),
    val timeoutMs: Long = DEFAULT_PROMPT_TIMEOUT_MS,
)

/** The user's answer to a [ServerPrompt], formatted for `client.reply`'s `result` field. */
sealed interface PromptReply {
    data class Text(val text: String) : PromptReply
    data class Items(val ids: List<String>) : PromptReply
    data object Cancelled : PromptReply

    fun toJson(): JSONObject = when (this) {
        is Text -> JSONObject().put("text", text)
        is Items -> JSONObject().put("ids", JSONArray(ids))
        Cancelled -> JSONObject().put("cancelled", true)
    }
}

sealed interface ParsedPrompt {
    data class Supported(val prompt: ServerPrompt) : ParsedPrompt
    data class Unsupported(val callId: String, val kind: String) : ParsedPrompt
    data object Invalid : ParsedPrompt
}

fun parseKeymapSnapshot(obj: JSONObject): KeymapSnapshot {
    val config = obj.optJSONObject("config")
    val hash = config?.optNullableString("hash").orEmpty()
    val instanceId = config?.optNullableString("instance_id").orEmpty()
    val arr = obj.optJSONArray("actions") ?: JSONArray()
    val actions = buildList {
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val name = item.optNullableString("name")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            // Block methods have no title and are meant for key bindings, not the command palette.
            val title = item.optNullableString("title")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val rawKind = item.optNullableString("kind")?.trim()?.ifEmpty { null }
                ?: if ('.' in name) "block" else "lua"
            val kind = when (rawKind) {
                "lua" -> ServerActionKind.Lua
                "block" -> ServerActionKind.Block
                else -> continue
            }
            val description = item.optNullableString("description")?.trim()?.takeIf { it.isNotEmpty() }
            val category = item.optNullableString("category")?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_ACTION_CATEGORY
            val keywords = item.optNullableString("keywords")?.trim().orEmpty()
            val requiredArgs = if (kind == ServerActionKind.Lua) parseRequiredArgs(item.optJSONObject("args")) else emptyList()
            add(
                ServerAction(
                    name = name,
                    kind = kind,
                    title = title,
                    description = description,
                    category = category,
                    keywords = keywords,
                    requiredArgs = requiredArgs,
                ),
            )
        }
    }
    return KeymapSnapshot(actions = actions, hash = hash, instanceId = instanceId)
}

private fun parseRequiredArgs(schema: JSONObject?): List<ServerActionArg> {
    if (schema == null) return emptyList()
    val required = schema.optJSONArray("required") ?: return emptyList()
    if (required.length() == 0) return emptyList()
    val properties = schema.optJSONObject("properties")
    return buildList {
        for (i in 0 until required.length()) {
            if (required.isNull(i)) continue
            val name = required.optString(i).trim().takeIf { it.isNotEmpty() } ?: continue
            val prop = properties?.optJSONObject(name)
            add(
                ServerActionArg(
                    name = name,
                    description = prop?.optNullableString("description")?.trim()?.takeIf { it.isNotEmpty() },
                ),
            )
        }
    }
}

fun parseServerPrompt(payload: JSONObject): ParsedPrompt {
    val callId = payload.optNullableString("call_id")?.trim()?.takeIf { it.isNotEmpty() }
        ?: return ParsedPrompt.Invalid
    val prompt = payload.optJSONObject("prompt") ?: return ParsedPrompt.Invalid
    val rawKind = prompt.optNullableString("kind")?.trim()?.takeIf { it.isNotEmpty() }
        ?: return ParsedPrompt.Invalid
    val kind = when (rawKind) {
        "input" -> PromptKind.Input
        "pick" -> PromptKind.Pick
        else -> return ParsedPrompt.Unsupported(callId, rawKind)
    }
    val title = prompt.optNullableString("title")?.trim()?.takeIf { it.isNotEmpty() } ?: ""
    val action = payload.optNullableString("action")?.trim()?.takeIf { it.isNotEmpty() }
    val placeholder = prompt.optNullableString("placeholder")?.takeIf { it.isNotEmpty() }
    val value = prompt.optNullableString("value").orEmpty()
    val confirm = prompt.optNullableString("confirm")?.trim()?.takeIf { it.isNotEmpty() }
    val multiple = kind == PromptKind.Pick && prompt.optBoolean("multiple", false)
    val allowOther = kind == PromptKind.Pick && !multiple && prompt.optBoolean("allow_other", false)
    val items = if (kind == PromptKind.Pick) parsePromptItems(prompt.optJSONArray("items"), multiple) else emptyList()
    val timeoutMs = payload.optLong("timeout_ms", DEFAULT_PROMPT_TIMEOUT_MS).coerceAtLeast(MIN_PROMPT_TIMEOUT_MS)
    return ParsedPrompt.Supported(
        ServerPrompt(
            callId = callId,
            action = action,
            kind = kind,
            title = title,
            placeholder = placeholder,
            value = value,
            confirm = confirm,
            multiple = multiple,
            allowOther = allowOther,
            items = items,
            timeoutMs = timeoutMs,
        ),
    )
}

private fun parsePromptItems(array: JSONArray?, multiple: Boolean): List<PromptItem> {
    if (array == null) return emptyList()
    return buildList {
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val id = item.optNullableString("id") ?: continue
            val title = item.optNullableString("title")?.takeIf { it.isNotEmpty() } ?: id
            add(
                PromptItem(
                    id = id,
                    title = title,
                    subtitle = item.optNullableString("subtitle")?.takeIf { it.isNotEmpty() },
                    icon = item.optNullableString("icon")?.trim()?.takeIf { it.isNotEmpty() },
                    detail = item.optNullableString("detail")?.takeIf { it.isNotEmpty() },
                    selected = multiple && item.optBoolean("selected", false),
                ),
            )
        }
    }
}

private const val DEFAULT_ACTION_CATEGORY = "Actions"
private const val DEFAULT_PROMPT_TIMEOUT_MS = 300_000L
private const val MIN_PROMPT_TIMEOUT_MS = 1_000L
