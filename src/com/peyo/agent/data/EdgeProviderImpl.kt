/*
 * Copyright 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.peyo.agent.data

import android.content.Context
import android.util.Log
import androidx.appfunctions.metadata.AppFunctionMetadata
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.LiteRtLmJniException
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.OpenApiTool
import com.google.ai.edge.litertlm.ToolCall
import com.google.ai.edge.litertlm.ToolProvider
import com.google.ai.edge.litertlm.tool
import com.peyo.agent.domain.LlmInput
import com.peyo.agent.domain.LlmProvider
import com.peyo.agent.domain.LlmResponse
import com.peyo.agent.domain.LlmResponsePart
import com.peyo.agent.domain.ToolOutput
import com.peyo.agent.domain.ToolSearch
import com.peyo.agent.domain.appfunction.findToolByName
import com.peyo.agent.domain.appfunction.resolveToolName
import com.peyo.agent.domain.appfunction.selectDistinctTools
import com.peyo.agent.domain.toArgumentsMap
import com.peyo.agent.domain.toShortFunctionName
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.time.LocalDate
import java.util.Collections
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [LlmProvider] for on-device Gemma 4 (`gemma-4-E4B-it.litertlm`,
 * `gemma-4-E2B-it.litertlm`) execution backed by Google LiteRT-LM.
 */
@Singleton
class EdgeProviderImpl
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val toolConverter: GeminiToolConverter,
    ) : LlmProvider {
        override val defaultModelName: String = MODEL_GEMMA4_E4B
        override val supportsImageGeneration: Boolean = false

        private val inferenceMutex = Mutex()
        private var engine: Engine? = null
        private var loadedModelName: String? = null
        private var activeConversation: ActiveConversation? = null
        private var constrainedDecodingSupported: Boolean = true

        @Volatile
        private var pendingResetConversation: Boolean = false

        private val interactionHistory: MutableMap<String, List<Message>> =
            Collections.synchronizedMap(
                object : LinkedHashMap<String, List<Message>>(64, 0.75f, true) {
                    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Message>>?): Boolean =
                        size > MAX_STORED_INTERACTIONS
                },
            )

        private class ActiveConversation(
            val modelName: String,
            val lastInteractionId: String,
            val toolNames: List<String>,
            val conversation: Conversation,
        )

        override fun clearInteraction(interactionId: String) {
            interactionHistory.remove(interactionId)
            if (activeConversation?.lastInteractionId == interactionId) {
                pendingResetConversation = true
            }
        }

        override fun clearAllInteractions() {
            interactionHistory.clear()
            pendingResetConversation = true
        }

        override suspend fun getAvailableModels(): List<LlmModel> =
            withContext(Dispatchers.IO) {
                MODEL_LIST.filter { File("$MODEL_DIR/${it.modelName}").exists() }.ifEmpty { MODEL_LIST }
            }

        override suspend fun generateResponse(
            previousInteractionId: String?,
            input: LlmInput,
            tools: List<AppFunctionMetadata>,
            modelName: String,
            serviceTier: ServiceTier,
            toolSearch: ToolSearch?,
        ): LlmResponse =
            inferenceMutex.withLock {
                withContext(Dispatchers.IO) {
                    if (pendingResetConversation) {
                        closeActiveConversation()
                        pendingResetConversation = false
                    }

                    val resolvedModelName = resolveModelName(modelName)
                    val activeEngine =
                        when (val initResult = getOrInitEngine(resolvedModelName)) {
                            is EngineInitResult.Ready -> initResult.engine
                            is EngineInitResult.Failure -> return@withContext LlmResponse.Error(initResult.reason)
                        }

                    try {
                        executeLiteRtLmInference(
                            engine = activeEngine,
                            resolvedModelName = resolvedModelName,
                            previousInteractionId = previousInteractionId,
                            input = input,
                            tools = tools + toolSearch?.loadableTools.orEmpty(),
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Log.e(TAG, "LiteRT-LM inference failed: ${e.message}", e)
                        closeActiveConversation()
                        LlmResponse.Error("On-device inference error: ${e.message}")
                    }
                }
            }

        private sealed class EngineInitResult {
            data class Ready(val engine: Engine) : EngineInitResult()

            data class Failure(val reason: String) : EngineInitResult()
        }

        private fun resolveModelName(modelName: String): String =
            when (modelName) {
                MODEL_GEMMA4_E2B, "gemma4:e2b" -> MODEL_GEMMA4_E2B
                MODEL_GEMMA4_E4B, "gemma4:e4b" -> MODEL_GEMMA4_E4B
                else -> MODEL_GEMMA4_E4B
            }

        private fun getOrInitEngine(resolvedModelName: String): EngineInitResult {
            engine?.let { existing ->
                if (existing.isInitialized() && loadedModelName == resolvedModelName) {
                    return EngineInitResult.Ready(existing)
                }
                Log.i(TAG, "Switching LiteRT-LM model from $loadedModelName to $resolvedModelName...")
                closeActiveConversation()
                runCatching { existing.close() }
                engine = null
                loadedModelName = null
            }

            val modelPath = "$MODEL_DIR/$resolvedModelName"
            val modelFile = File(modelPath)
            if (!modelFile.exists()) {
                val msg = "On-device Gemma model not found at $modelPath"
                Log.w(TAG, msg)
                return EngineInitResult.Failure(msg)
            }

            val cacheDir =
                context.getExternalFilesDir(null)?.absolutePath ?: context.cacheDir.absolutePath

            var candidateEngine: Engine? = null
            return try {
                Log.i(TAG, "Initializing LiteRT-LM Engine with CPU backend at $modelPath...")
                val config =
                    EngineConfig(
                        modelPath = modelPath,
                        backend = Backend.CPU(),
                        maxNumTokens = MAX_NUM_TOKENS,
                        cacheDir = cacheDir,
                    )
                val newEngine = Engine(config)
                candidateEngine = newEngine
                newEngine.initialize()
                Log.i(TAG, "LiteRT-LM Engine successfully initialized for $resolvedModelName with CPU backend.")
                engine = newEngine
                loadedModelName = resolvedModelName
                constrainedDecodingSupported = true
                EngineInitResult.Ready(newEngine)
            } catch (e: Throwable) {
                runCatching { candidateEngine?.close() }
                val msg = "Failed to initialize LiteRT-LM Engine for $resolvedModelName: ${e.message}"
                Log.e(TAG, msg, e)
                EngineInitResult.Failure(msg)
            }
        }

        private fun executeLiteRtLmInference(
            engine: Engine,
            resolvedModelName: String,
            previousInteractionId: String?,
            input: LlmInput,
            tools: List<AppFunctionMetadata>,
        ): LlmResponse {
            val allowedTools = tools.filterNot(AgentInternalTools::isImageGenerationTool)
            val distinctTools = toolConverter.selectDistinctTools(allowedTools)
            val convertedTools =
                distinctTools.mapNotNull { toolMetadata ->
                    try {
                        toolMetadata to toolConverter.convert(toolMetadata).toStandardJsonSchema()
                    } catch (e: Exception) {
                        Log.w(
                            TAG,
                            "Failed to convert tool ${toolMetadata.id}: ${e.message}",
                            e,
                        )
                        null
                    }
                }
            val currentToolNames =
                convertedTools.map { (toolMetadata, _) -> toolConverter.getToolName(toolMetadata) }
            val systemInstruction = getSystemInstruction()

            val priorMessages =
                if (previousInteractionId != null) {
                    interactionHistory[previousInteractionId] ?: run {
                        Log.w(
                            TAG,
                            "Previous interaction $previousInteractionId not found in memory; starting fresh context.",
                        )
                        emptyList()
                    }
                } else {
                    emptyList()
                }

            val toolProviders =
                convertedTools.mapNotNull { (toolMetadata, toolJson) ->
                    try {
                        val openApiTool =
                            object : OpenApiTool {
                                override fun getToolDescriptionJsonString(): String = toolJson.toString()

                                override fun execute(paramsJsonString: String): String = ""
                            }
                        tool(openApiTool)
                    } catch (e: Exception) {
                        Log.w(
                            TAG,
                            "Failed to create OpenApiTool for ${toolMetadata.id}: ${e.message}",
                            e,
                        )
                        null
                    }
                }

            val currentActive = activeConversation
            val canReuseConversation =
                previousInteractionId != null &&
                    currentActive != null &&
                    currentActive.modelName == resolvedModelName &&
                    currentActive.lastInteractionId == previousInteractionId &&
                    currentActive.toolNames == currentToolNames &&
                    currentActive.conversation.isAlive &&
                    interactionHistory.containsKey(previousInteractionId)

            var conversation =
                if (canReuseConversation) {
                    currentActive.conversation
                } else {
                    closeActiveConversation()
                    createConversationWithTools(
                        engine = engine,
                        systemInstruction = systemInstruction,
                        priorMessages = priorMessages,
                        toolProviders = toolProviders,
                    )
                }

            val outgoingMessage: Message =
                when (input) {
                    is LlmInput.UserMessage -> Message.user(input.text)

                    is LlmInput.ToolResponse -> {
                        val toolContents =
                            input.outputs.map { output ->
                                val rawToolName = toolConverter.resolveToolName(output.functionId, allowedTools)
                                val safeToolName = rawToolName.sanitizeToolName()
                                Content.ToolResponse(safeToolName, buildToolResultText(output))
                            }
                        Message.tool(Contents.of(toolContents))
                    }
                }

            val requestBodyText =
                buildJsonObject {
                    put("model", resolvedModelName)
                    put("reused_conversation", canReuseConversation)
                    put(
                        "messages",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("role", "system")
                                    put("content", systemInstruction)
                                },
                            )
                            priorMessages.forEach { add(it.toLogJson()) }
                            add(outgoingMessage.toLogJson())
                        },
                    )
                    if (convertedTools.isNotEmpty()) {
                        put("tools", JsonArray(convertedTools.map { (_, schema) -> schema }))
                    }
                }.toString()
            Log.d(TAG, "Edge Request ${requestBodyText.length} $requestBodyText")

            var conversationInvalidated = false
            val (responseMessage, historyModelMessage) =
                try {
                    val msg = conversation.sendMessage(outgoingMessage)
                    msg to msg
                } catch (e: LiteRtLmJniException) {
                    val errMsg = e.message.orEmpty()
                    if (constrainedDecodingSupported && errMsg.isConstrainedDecodingError()) {
                        Log.w(
                            TAG,
                            "Constrained decoding unsupported during sendMessage, retrying without it: $errMsg",
                        )
                        constrainedDecodingSupported = false
                        runCatching { conversation.close() }
                        activeConversation = null
                        conversation =
                            createConversationWithTools(
                                engine = engine,
                                systemInstruction = systemInstruction,
                                priorMessages = priorMessages,
                                toolProviders = toolProviders,
                            )
                        val msg = conversation.sendMessage(outgoingMessage)
                        msg to msg
                    } else {
                        val recovered =
                            recoverFromToolCallParseException(errMsg)
                                ?: throw e
                        Log.w(
                            TAG,
                            "Recovered malformed native tool call from LiteRT-LM response: ${recovered.rawMessage.toolCalls.map { it.name }}",
                        )
                        // Native conversation failed after decoding, so recreate from history on next turn.
                        conversationInvalidated = true
                        recovered.rawMessage to recovered.sanitizedHistoryMessage
                    }
                }

            val responseBodyText =
                buildJsonObject {
                    put("message", responseMessage.toLogJson())
                }.toString()
            Log.d(TAG, "Edge Response ${responseBodyText.length} $responseBodyText")

            val parts = parseLiteRtLmMessage(responseMessage, allowedTools)

            val newInteractionId = UUID.randomUUID().toString()
            interactionHistory[newInteractionId] = priorMessages + outgoingMessage + historyModelMessage
            if (conversationInvalidated) {
                runCatching { conversation.close() }
                activeConversation = null
            } else {
                activeConversation =
                    ActiveConversation(
                        modelName = resolvedModelName,
                        lastInteractionId = newInteractionId,
                        toolNames = currentToolNames,
                        conversation = conversation,
                    )
            }

            return LlmResponse.Success(
                interactionId = newInteractionId,
                parts = parts,
            )
        }

        @OptIn(ExperimentalApi::class)
        private fun createConversationWithTools(
            engine: Engine,
            systemInstruction: String,
            priorMessages: List<Message>,
            toolProviders: List<ToolProvider>,
        ): Conversation {
            val config =
                ConversationConfig(
                    systemInstruction = Contents.of(systemInstruction),
                    initialMessages = priorMessages,
                    tools = toolProviders,
                    automaticToolCalling = false,
                )
            val wantConstrained = constrainedDecodingSupported && toolProviders.isNotEmpty()
            ExperimentalFlags.enableConversationConstrainedDecoding = wantConstrained
            return try {
                engine.createConversation(config)
            } catch (e: Throwable) {
                if (wantConstrained) {
                    Log.w(
                        TAG,
                        "Constrained decoding unsupported during createConversation, disabling: ${e.message}",
                    )
                    constrainedDecodingSupported = false
                    ExperimentalFlags.enableConversationConstrainedDecoding = false
                    engine.createConversation(config)
                } else {
                    throw e
                }
            }
        }

        private data class RecoveredMessages(
            val rawMessage: Message,
            val sanitizedHistoryMessage: Message,
        )

        /**
         * Recovers a [Message] when LiteRT-LM's native FC parser rejects a malformed tool name
         * (e.g. `call:com.example.chatapp:sendMessage{...}` containing `:`).
         */
        private fun recoverFromToolCallParseException(errorMessage: String): RecoveredMessages? {
            if (!errorMessage.contains(PARSE_TOOL_CALL_ERROR_MARKER)) return null
            val fullResponseIndex = errorMessage.indexOf(FULL_RESPONSE_MARKER)
            if (fullResponseIndex < 0) return null

            val afterFullResponse =
                errorMessage.substring(fullResponseIndex + FULL_RESPONSE_MARKER.length)
            val errorTailIndex = afterFullResponse.indexOf("\nerror:")
            val rawFullResponse =
                if (errorTailIndex >= 0) {
                    afterFullResponse.substring(0, errorTailIndex)
                } else {
                    afterFullResponse
                }

            var remainingText = rawFullResponse
            val channels = mutableMapOf<String, String>()
            THOUGHT_BLOCK_REGEX.find(remainingText)?.let { match ->
                val thought = match.groupValues[1].trim()
                if (thought.isNotEmpty()) {
                    channels[CHANNEL_THOUGHT] = thought
                }
                remainingText = remainingText.removeRange(match.range)
            }

            val rawToolCalls = mutableListOf<ToolCall>()
            val sanitizedToolCalls = mutableListOf<ToolCall>()

            val toolMatches = TOOL_CALL_BLOCK_REGEX.findAll(remainingText).toList()
            if (toolMatches.isEmpty()) return null

            for (match in toolMatches) {
                val inner = match.groupValues[1].trim()
                val parsed = parseSingleFcCall(inner) ?: continue
                rawToolCalls.add(parsed)
                sanitizedToolCalls.add(
                    ToolCall(
                        parsed.name.sanitizeToolName(),
                        parsed.arguments,
                    ),
                )
            }
            if (rawToolCalls.isEmpty()) return null

            val visibleText = remainingText.replace(TOOL_CALL_BLOCK_REGEX, "").trim()
            val contents =
                if (visibleText.isNotEmpty()) {
                    Contents.of(visibleText)
                } else {
                    Contents.of(emptyList())
                }

            return RecoveredMessages(
                rawMessage = Message.model(contents, rawToolCalls, channels),
                sanitizedHistoryMessage = Message.model(contents, sanitizedToolCalls, channels),
            )
        }

        private fun parseSingleFcCall(callExpr: String): ToolCall? {
            val withoutPrefix = callExpr.removePrefix("call:").trim()
            val braceStart = withoutPrefix.indexOf('{')
            val braceEnd = withoutPrefix.lastIndexOf('}')
            if (braceStart <= 0 || braceEnd < braceStart) return null

            val rawName = withoutPrefix.substring(0, braceStart).trim()
            val rawArgsBody = withoutPrefix.substring(braceStart, braceEnd + 1)
            val parsedArgs = parseGemmaFcArgs(rawArgsBody)
            return ToolCall(rawName, parsedArgs)
        }

        /**
         * Converts Gemma 4 FC argument syntax `{key:<|"|>val<|"|>,num:1}` into a Kotlin [Map].
         */
        private fun parseGemmaFcArgs(fcObjectText: String): Map<String, Any?> {
            if (fcObjectText == "{}") return emptyMap()
            return runCatching {
                val stringLiterals = mutableListOf<String>()
                val withPlaceholders =
                    GEMMA_STRING_REGEX.replace(fcObjectText) { match ->
                        val index = stringLiterals.size
                        stringLiterals.add(JsonPrimitive(match.groupValues[1]).toString())
                        "__GEMMA_STR_${index}__"
                    }
                val quotedKeys =
                    UNQUOTED_KEY_REGEX.replace(withPlaceholders) { match ->
                        "${match.groupValues[1]}\"${match.groupValues[2]}\":"
                    }
                var validJson = quotedKeys
                for ((index, jsonStringLiteral) in stringLiterals.withIndex()) {
                    validJson = validJson.replace("__GEMMA_STR_${index}__", jsonStringLiteral)
                }
                Json.parseToJsonElement(validJson).jsonObject.toArgumentsMap()
            }.getOrElse { e ->
                Log.w(TAG, "Failed to parse recovered FC arguments '$fcObjectText': ${e.message}")
                emptyMap()
            }
        }

        private fun parseLiteRtLmMessage(
            message: Message,
            tools: List<AppFunctionMetadata>,
        ): List<LlmResponsePart> {
            val parts = mutableListOf<LlmResponsePart>()

            val thoughtText =
                message.channels[CHANNEL_THOUGHT] ?: message.channels[CHANNEL_THINKING]
            if (!thoughtText.isNullOrBlank()) {
                parts.add(LlmResponsePart.Thought(thoughtText.trim()))
            }

            val combinedText =
                message.contents.contents
                    .filterIsInstance<Content.Text>()
                    .joinToString("\n") { it.text }
                    .trim()
            if (combinedText.isNotEmpty()) {
                parts.add(LlmResponsePart.Text(combinedText))
            }

            for (toolCall in message.toolCalls) {
                val callId = "call_${UUID.randomUUID()}"
                val matchingTool = matchDeclaredTool(toolCall.name, tools)
                if (matchingTool == null) {
                    Log.w(TAG, "Unrecognized toolCall name: ${toolCall.name}")
                    parts.add(
                        LlmResponsePart.UnknownToolCall(
                            name = toolCall.name.sanitizeToolName(),
                            callId = callId,
                        ),
                    )
                    continue
                }

                val normalizedArgs = normalizeArgumentsMap(toolCall.arguments)
                Log.i(TAG, "Matched native ToolCall: ${matchingTool.id} args=$normalizedArgs")
                parts.add(
                    LlmResponsePart.ToolCall(
                        packageName = matchingTool.packageName,
                        functionId = matchingTool.id,
                        arguments = normalizedArgs,
                        callId = callId,
                    ),
                )
            }

            return parts
        }

        private fun matchDeclaredTool(
            rawName: String,
            tools: List<AppFunctionMetadata>,
        ): AppFunctionMetadata? {
            toolConverter.findToolByName(rawName, tools)?.let { return it }
            tools.find { it.id == rawName }?.let { return it }

            val sanitized = rawName.sanitizeToolName()
            toolConverter.findToolByName(sanitized, tools)?.let { return it }

            // Match `<package>:<shortFunction>` or `<package>#<shortFunction>` if already in `tools`.
            val separatorIndex = rawName.indexOfAny(charArrayOf(':', '#'))
            if (separatorIndex > 0) {
                val pkg = rawName.substring(0, separatorIndex)
                val fn = rawName.substring(separatorIndex + 1).toShortFunctionName()
                val candidates =
                    tools.filter { it.packageName == pkg && it.id.toShortFunctionName() == fn }
                if (candidates.size == 1) {
                    return candidates.first()
                }
            }
            return null
        }

        private fun String.sanitizeToolName(): String = replace(INVALID_TOOL_NAME_REGEX, "_")

        private fun String.isConstrainedDecodingError(): Boolean =
            contains("Constrained", ignoreCase = true) ||
                contains("constraint", ignoreCase = true) ||
                contains("ProcessLogits", ignoreCase = true)

        private fun normalizeArgumentsMap(arguments: Map<String, Any?>): Map<String, Any?> =
            arguments.mapValues { (_, value) -> normalizeArgumentValue(value) }

        private fun normalizeArgumentValue(value: Any?): Any? =
            when (value) {
                null -> null
                is Boolean, is String -> value
                is Int, is Long, is Double, is Float -> value
                is Number -> {
                    val str = value.toString()
                    str.toLongOrNull() ?: str.toDoubleOrNull() ?: value.toDouble()
                }
                is Map<*, *> ->
                    value.entries.associate { (k, v) -> k.toString() to normalizeArgumentValue(v) }
                is Iterable<*> -> value.map { normalizeArgumentValue(it) }
                else -> value.toString()
            }

        private fun Message.toLogJson(): JsonObject =
            buildJsonObject {
                put("role", role.name.lowercase())
                val thought = channels[CHANNEL_THOUGHT] ?: channels[CHANNEL_THINKING]
                if (!thought.isNullOrBlank()) {
                    put("thinking", thought)
                }
                val items = contents.contents
                val textItems = items.filterIsInstance<Content.Text>()
                val toolResponses = items.filterIsInstance<Content.ToolResponse>()
                if (textItems.isNotEmpty()) {
                    put("content", textItems.joinToString("\n") { it.text })
                } else if (toolResponses.isNotEmpty()) {
                    put(
                        "tool_responses",
                        buildJsonArray {
                            toolResponses.forEach { tr ->
                                add(
                                    buildJsonObject {
                                        put("name", tr.name)
                                        put("response", tr.response?.toString().orEmpty())
                                    },
                                )
                            }
                        },
                    )
                }
                if (toolCalls.isNotEmpty()) {
                    put(
                        "tool_calls",
                        buildJsonArray {
                            toolCalls.forEach { tc ->
                                add(
                                    buildJsonObject {
                                        put(
                                            "function",
                                            buildJsonObject {
                                                put("name", tc.name)
                                                put(
                                                    "arguments",
                                                    normalizeArgumentsMap(tc.arguments).toLogJsonElement(),
                                                )
                                            },
                                        )
                                    },
                                )
                            }
                        },
                    )
                }
            }

        private fun Any?.toLogJsonElement(): JsonElement =
            when (this) {
                null -> JsonNull
                is Boolean -> JsonPrimitive(this)
                is Number -> JsonPrimitive(this)
                is String -> JsonPrimitive(this)
                is Map<*, *> ->
                    buildJsonObject {
                        for ((k, v) in this@toLogJsonElement) {
                            put(k.toString(), v.toLogJsonElement())
                        }
                    }
                is Iterable<*> ->
                    buildJsonArray {
                        for (item in this@toLogJsonElement) {
                            add(item.toLogJsonElement())
                        }
                    }
                else -> JsonPrimitive(toString())
            }

        private fun buildToolResultText(output: ToolOutput): String {
            if (output.images.isEmpty()) return output.result
            val notes =
                output.images.joinToString(separator = "") { image ->
                    "\nAn image of type ${image.mimeType} was not attached because the on-device model runs in text mode."
                }
            return output.result + notes
        }

        /**
         * Converts Gemini-specific schema keys (`enums`, `format: file_reference`) into standard
         * OpenAPI / JSON Schema expected by LiteRT-LM's tool calling engine.
         */
        private fun JsonElement.toStandardJsonSchema(): JsonElement =
            when (this) {
                is JsonArray -> JsonArray(map { it.toStandardJsonSchema() })
                is JsonObject ->
                    buildJsonObject {
                        for ((key, value) in this@toStandardJsonSchema) {
                            when {
                                key == "enums" -> put("enum", value.toStandardJsonSchema())
                                key == "format" && value == JsonPrimitive("file_reference") -> Unit
                                else -> put(key, value.toStandardJsonSchema())
                            }
                        }
                    }
                else -> this
            }

        private fun closeActiveConversation() {
            activeConversation?.let { active ->
                runCatching { active.conversation.close() }
            }
            activeConversation = null
        }

        private fun getSystemInstruction(): String {
            val currentDate = LocalDate.now().toString()
            return """
                You are an AI assistant running on Android. Today's date is $currentDate.
                Always reply to the user using concise, friendly, natural human language. Never respond to the user with raw JSON or structured code blocks unless explicitly asked to write code.
                Only call tools using their exact declared tool name; never invent or guess tool names such as package:function. When expand_tool_description is declared, always call expand_tool_description and then expand_function_declarations to load an app's functions before calling them.
                """.trimIndent()
        }

        companion object {
            private const val MODEL_DIR = "/data/local/tmp"
            private const val MODEL_GEMMA4_E4B = "gemma-4-E4B-it.litertlm"
            private const val MODEL_GEMMA4_E2B = "gemma-4-E2B-it.litertlm"
            private val MODEL_LIST =
                listOf(
                    LlmModel(LlmProviderName.EDGE, MODEL_GEMMA4_E4B),
                    LlmModel(LlmProviderName.EDGE, MODEL_GEMMA4_E2B),
                )
            private const val TAG = "EdgeProvider"

            private const val MAX_NUM_TOKENS = 8_192
            private const val MAX_STORED_INTERACTIONS = 200
            private const val CHANNEL_THOUGHT = "thought"
            private const val CHANNEL_THINKING = "thinking"

            private const val PARSE_TOOL_CALL_ERROR_MARKER = "Failed to parse tool calls"
            private const val FULL_RESPONSE_MARKER = "full response: "
            private val INVALID_TOOL_NAME_REGEX = Regex("[^a-zA-Z0-9_]")
            private val THOUGHT_BLOCK_REGEX =
                Regex(
                    """<\|(?:channel>)?thought\|?>\s*(.*?)\s*<\|?(?:channel|thought)\|>""",
                    RegexOption.DOT_MATCHES_ALL,
                )
            private val TOOL_CALL_BLOCK_REGEX =
                Regex(
                    """<\|tool_call\|?>(.*?)<\|?tool_call\|>""",
                    RegexOption.DOT_MATCHES_ALL,
                )
            private val GEMMA_STRING_REGEX =
                Regex(
                    """<\|"\|>(.*?)<\|"\|>""",
                    RegexOption.DOT_MATCHES_ALL,
                )
            private val UNQUOTED_KEY_REGEX =
                Regex("""([\{,])\s*([a-zA-Z0-9_.-]+)\s*:""")
        }
    }
