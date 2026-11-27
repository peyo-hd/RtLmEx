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

import android.util.Log
import androidx.appfunctions.metadata.AppFunctionMetadata
import com.peyo.agent.BuildConfig
import com.peyo.agent.domain.LlmInput
import com.peyo.agent.domain.LlmProvider
import com.peyo.agent.domain.LlmResponse
import com.peyo.agent.domain.LlmResponsePart
import com.peyo.agent.domain.ToolOutput
import com.peyo.agent.domain.appfunction.findToolByName
import com.peyo.agent.domain.appfunction.resolveToolName
import com.peyo.agent.domain.appfunction.selectDistinctTools
import com.peyo.agent.domain.toArgumentsMap
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.LocalDate
import java.util.Base64
import java.util.Collections
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [LlmProvider] connecting to a local Ollama server at [BASE_URL].
 */
@Singleton
class LocalProviderImpl
    @Inject
    constructor(
        private val httpClient: HttpClient,
        private val toolConverter: GeminiToolConverter,
    ) : LlmProvider {
        override val defaultModelName: String = MODEL_GEMMA4_12B
        override val supportsImageGeneration: Boolean = false

        private val interactionHistory: MutableMap<String, List<JsonObject>> =
            Collections.synchronizedMap(
                object : LinkedHashMap<String, List<JsonObject>>(64, 0.75f, true) {
                    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<JsonObject>>?): Boolean =
                        size > MAX_STORED_INTERACTIONS
                },
            )

        override fun clearInteraction(interactionId: String) {
            interactionHistory.remove(interactionId)
        }

        override fun clearAllInteractions() {
            interactionHistory.clear()
        }

        override suspend fun getAvailableModels(): List<LlmModel> {
            val response: HttpResponse =
                try {
                    httpClient.get(LOCAL_TAGS_URL) {
                        timeout {
                            connectTimeoutMillis = TAGS_CONNECT_TIMEOUT_MS
                            socketTimeoutMillis = TAGS_SOCKET_TIMEOUT_MS
                            requestTimeoutMillis = TAGS_SOCKET_TIMEOUT_MS
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to fetch local models from $LOCAL_TAGS_URL: ${e.message}")
                    return MODEL_LIST
                }

            val responseBodyText = response.bodyAsText()
            if (response.status.value !in 200..299) {
                Log.w(TAG, "Local models API error: ${response.status} - $responseBodyText")
                return MODEL_LIST
            }

            return try {
                val jsonResponse = Json.parseToJsonElement(responseBodyText).jsonObject
                val modelsArray = jsonResponse[KEY_MODELS]?.jsonArray
                val discovered =
                    modelsArray
                        ?.mapNotNull { element ->
                            val modelObj = element.jsonObject
                            val name =
                                modelObj[KEY_NAME]?.jsonPrimitive?.contentOrNull
                                    ?: return@mapNotNull null
                            val capabilities =
                                modelObj[KEY_CAPABILITIES]
                                    ?.jsonArray
                                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                            val supportsTools =
                                capabilities == null || VALUE_TOOLS in capabilities
                            if (name in ALLOWED_MODELS && supportsTools) {
                                LlmModel(LlmProviderName.LOCAL, name)
                            } else {
                                null
                            }
                        }
                        ?.distinct()
                        ?.sortedBy { MODEL_DISPLAY_ORDER[it.modelName] ?: Int.MAX_VALUE }
                        .orEmpty()

                discovered.ifEmpty { MODEL_LIST }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to parse local models response", e)
                MODEL_LIST
            }
        }

        override suspend fun generateResponse(
            previousInteractionId: String?,
            input: LlmInput,
            tools: List<AppFunctionMetadata>,
            modelName: String,
            serviceTier: ServiceTier,
        ): LlmResponse {
            val allowedTools = tools.filterNot(AgentInternalTools::isImageGenerationTool)
            val convertedTools =
                toolConverter
                    .selectDistinctTools(allowedTools)
                    .mapNotNull { tool ->
                        try {
                            buildJsonObject {
                                put(KEY_TYPE, JsonPrimitive(VALUE_FUNCTION))
                                put(KEY_FUNCTION, toolConverter.convert(tool).toStandardJsonSchema())
                            }
                        } catch (e: IllegalArgumentException) {
                            Log.e(TAG, "Failed to convert tool ${tool.id}: ${e.message}", e)
                            null
                        }
                    }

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

            val newTurnMessages =
                when (input) {
                    is LlmInput.UserMessage ->
                        listOf(
                            buildJsonObject {
                                put(KEY_ROLE, ROLE_USER)
                                put(KEY_CONTENT, input.text)
                            },
                        )

                    is LlmInput.ToolResponse ->
                        input.outputs.map { output ->
                            val mappedName = toolConverter.resolveToolName(output.functionId, allowedTools)
                            val supportedImages =
                                output.images.filter { it.mimeType in SUPPORTED_IMAGE_MIME_TYPES }
                            buildJsonObject {
                                put(KEY_ROLE, ROLE_TOOL)
                                if (output.callId.isNotEmpty()) {
                                    put(KEY_TOOL_CALL_ID, output.callId)
                                }
                                put(KEY_TOOL_NAME, mappedName)
                                put(KEY_CONTENT, buildToolResultText(output))
                                if (supportedImages.isNotEmpty()) {
                                    put(
                                        KEY_IMAGES,
                                        buildJsonArray {
                                            supportedImages.forEach { image ->
                                                add(
                                                    JsonPrimitive(
                                                        Base64.getEncoder().encodeToString(image.data),
                                                    ),
                                                )
                                            }
                                        },
                                    )
                                }
                            }
                        }
                }

            val conversationMessages = priorMessages + newTurnMessages

            val requestBody =
                buildJsonObject {
                    put(KEY_MODEL, JsonPrimitive(modelName.ifBlank { MODEL_GEMMA4_12B }))
                    put(KEY_STREAM, JsonPrimitive(false))
                    put(
                        KEY_OPTIONS,
                        buildJsonObject {
                            put(KEY_NUM_CTX, JsonPrimitive(DEFAULT_NUM_CTX))
                        },
                    )
                    put(
                        KEY_MESSAGES,
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put(KEY_ROLE, ROLE_SYSTEM)
                                    put(KEY_CONTENT, getSystemInstruction())
                                },
                            )
                            conversationMessages.forEach { add(it) }
                        },
                    )
                    if (convertedTools.isNotEmpty()) {
                        put(KEY_TOOLS, JsonArray(convertedTools))
                    }
                }

            val redactedRequestBody = requestBody.redactImageData().toString()
            Log.d(TAG, "Local Request ${redactedRequestBody.length} $redactedRequestBody")

            val response: HttpResponse =
                try {
                    httpClient.post(LOCAL_CHAT_URL) {
                        contentType(ContentType.Application.Json)
                        timeout {
                            connectTimeoutMillis = CHAT_CONNECT_TIMEOUT_MS
                            socketTimeoutMillis = CHAT_SOCKET_TIMEOUT_MS
                            requestTimeoutMillis = CHAT_SOCKET_TIMEOUT_MS
                        }
                        setBody(requestBody)
                    }
                } catch (e: Exception) {
                    return LlmResponse.Error("Network error connecting to local server: ${e.message}")
                }

            val responseBodyText = response.bodyAsText()
            Log.d(TAG, "Local Response ${responseBodyText.length} $responseBodyText")

            if (response.status.value !in 200..299) {
                return LlmResponse.Error("Local API error: ${response.status} - $responseBodyText")
            }

            val jsonResponse =
                try {
                    Json.parseToJsonElement(responseBodyText).jsonObject
                } catch (e: Exception) {
                    return LlmResponse.Error("Failed to parse local response: ${e.message}")
                }

            jsonResponse[KEY_ERROR]?.jsonPrimitive?.contentOrNull?.let { errorMsg ->
                return LlmResponse.Error("Local server error: $errorMsg")
            }

            val messageObj =
                jsonResponse[KEY_MESSAGE]?.jsonObject
                    ?: return LlmResponse.Error("Missing message in local response")

            val parts = mutableListOf<LlmResponsePart>()

            val thinkingText = messageObj[KEY_THINKING]?.jsonPrimitive?.contentOrNull
            if (!thinkingText.isNullOrEmpty()) {
                parts.add(LlmResponsePart.Thought(thinkingText))
            }

            val contentText = messageObj[KEY_CONTENT]?.jsonPrimitive?.contentOrNull
            if (!contentText.isNullOrEmpty()) {
                parts.add(LlmResponsePart.Text(contentText))
            }

            val rawToolCalls = messageObj[KEY_TOOL_CALLS]?.jsonArray
            val normalizedToolCallsForHistory = mutableListOf<JsonObject>()

            if (rawToolCalls != null) {
                for ((index, toolCallElement) in rawToolCalls.withIndex()) {
                    val toolCallObj = toolCallElement.jsonObject
                    val functionObj =
                        toolCallObj[KEY_FUNCTION]?.jsonObject
                            ?: return LlmResponse.Error("Tool call missing function object in response")
                    val name =
                        functionObj[KEY_NAME]?.jsonPrimitive?.contentOrNull
                            ?: return LlmResponse.Error("Called function without a name")
                    val callId =
                        toolCallObj[KEY_ID]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
                            ?: "call_${UUID.randomUUID()}"

                    val rawArguments = functionObj[KEY_ARGUMENTS]
                    val argumentsJsonObj =
                        when (rawArguments) {
                            is JsonObject -> rawArguments
                            is JsonPrimitive ->
                                if (rawArguments.isString && rawArguments.content.isNotBlank()) {
                                    runCatching {
                                        Json.parseToJsonElement(rawArguments.content).jsonObject
                                    }.getOrNull()
                                } else {
                                    null
                                }
                            else -> null
                        }

                    normalizedToolCallsForHistory.add(
                        buildJsonObject {
                            put(KEY_ID, callId)
                            put(
                                KEY_FUNCTION,
                                buildJsonObject {
                                    put(KEY_INDEX, functionObj[KEY_INDEX] ?: JsonPrimitive(index))
                                    put(KEY_NAME, name)
                                    put(KEY_ARGUMENTS, argumentsJsonObj ?: buildJsonObject {})
                                },
                            )
                        },
                    )

                    val matchingTool = toolConverter.findToolByName(name, allowedTools)
                    if (matchingTool == null) {
                        parts.add(LlmResponsePart.UnknownToolCall(name = name, callId = callId))
                        continue
                    }

                    parts.add(
                        LlmResponsePart.ToolCall(
                            packageName = matchingTool.packageName,
                            functionId = matchingTool.id,
                            arguments = argumentsJsonObj.toArgumentsMap(),
                            callId = callId,
                        ),
                    )
                }
            }

            val assistantHistoryEntry =
                buildJsonObject {
                    put(KEY_ROLE, ROLE_ASSISTANT)
                    put(KEY_CONTENT, contentText.orEmpty())
                    if (!thinkingText.isNullOrEmpty()) {
                        put(KEY_THINKING, thinkingText)
                    }
                    if (normalizedToolCallsForHistory.isNotEmpty()) {
                        put(KEY_TOOL_CALLS, JsonArray(normalizedToolCallsForHistory))
                    }
                }

            val newInteractionId = UUID.randomUUID().toString()
            interactionHistory[newInteractionId] = conversationMessages + assistantHistoryEntry

            return LlmResponse.Success(
                interactionId = newInteractionId,
                parts = parts,
            )
        }

        private fun buildToolResultText(output: ToolOutput): String {
            val unsupportedNotes =
                output.images
                    .filter { it.mimeType !in SUPPORTED_IMAGE_MIME_TYPES }
                    .joinToString(separator = "") { image ->
                        "\nAn image of type ${image.mimeType} was not attached because the model doesn't support it."
                    }
            return output.result + unsupportedNotes
        }

        /**
         * Converts Gemini-specific schema keys (`enums`, `format: file_reference`) into standard
         * JSON Schema expected by Ollama's tool calling API.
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

        private fun JsonElement.redactImageData(): JsonElement =
            when (this) {
                is JsonArray -> JsonArray(map { it.redactImageData() })
                is JsonObject -> {
                    val images = this[KEY_IMAGES]
                    if (images is JsonArray) {
                        val redactedImages =
                            JsonArray(
                                images.map { element ->
                                    if (element is JsonPrimitive) {
                                        JsonPrimitive("<${element.content.length} base64 characters>")
                                    } else {
                                        element
                                    }
                                },
                            )
                        JsonObject(this + (KEY_IMAGES to redactedImages))
                    } else {
                        JsonObject(mapValues { (_, value) -> value.redactImageData() })
                    }
                }
                else -> this
            }

        private fun getSystemInstruction(): String {
            val currentDate = LocalDate.now().toString()
            return """
                You are an AI assistant running on Android. Today's date is $currentDate.
                Always reply to the user using concise, friendly, natural human language. Never respond to the user with raw JSON or structured code blocks unless explicitly asked to write code.
                When expand_tool_description is declared, call expand_tool_description with parameter package_name set to ONLY the exact package name in parentheses (for example, "com.example.chatapp"), then call expand_function_declarations(package_name, function_ids) to load the functions you need before calling them. Never call expand_tool_description with empty arguments.
                """.trimIndent()
        }

        companion object {
            val BASE_URL = "http://${BuildConfig.LOCAL_HOST_IP}:11434"
            private val LOCAL_TAGS_URL = "$BASE_URL/api/tags"
            private val LOCAL_CHAT_URL = "$BASE_URL/api/chat"
            private const val MODEL_GEMMA4_12B = "gemma4:12b"
            private const val MODEL_GEMMA4_E4B = "gemma4:e4b"
            private const val MODEL_GEMMA4_E2B = "gemma4:e2b"
            private const val MODEL_QWEN35_9B = "qwen3.5:9b"
            private const val MODEL_QWEN35_4B = "qwen3.5:4b"
            private const val MODEL_QWEN35_2B = "qwen3.5:2b"
            private val MODEL_LIST =
                listOf(
                    LlmModel(LlmProviderName.LOCAL, MODEL_GEMMA4_12B),
                    LlmModel(LlmProviderName.LOCAL, MODEL_GEMMA4_E4B),
                    LlmModel(LlmProviderName.LOCAL, MODEL_GEMMA4_E2B),
                    LlmModel(LlmProviderName.LOCAL, MODEL_QWEN35_9B),
                    LlmModel(LlmProviderName.LOCAL, MODEL_QWEN35_4B),
                    LlmModel(LlmProviderName.LOCAL, MODEL_QWEN35_2B),
                )
            private val ALLOWED_MODELS = MODEL_LIST.map { it.modelName }.toSet()
            private val MODEL_DISPLAY_ORDER =
                MODEL_LIST.mapIndexed { index, model -> model.modelName to index }.toMap()
            private const val TAG = "LocalProvider"

            private const val MAX_STORED_INTERACTIONS = 200
            private const val DEFAULT_NUM_CTX = 32_768
            private const val TAGS_CONNECT_TIMEOUT_MS = 5_000L
            private const val TAGS_SOCKET_TIMEOUT_MS = 10_000L
            private const val CHAT_CONNECT_TIMEOUT_MS = 15_000L
            private const val CHAT_SOCKET_TIMEOUT_MS = 300_000L

            private const val KEY_MODELS = "models"
            private const val KEY_CAPABILITIES = "capabilities"
            private const val VALUE_TOOLS = "tools"
            private const val KEY_MODEL = "model"
            private const val KEY_STREAM = "stream"
            private const val KEY_OPTIONS = "options"
            private const val KEY_NUM_CTX = "num_ctx"
            private const val KEY_MESSAGES = "messages"
            private const val KEY_MESSAGE = "message"
            private const val KEY_ERROR = "error"
            private const val KEY_ROLE = "role"
            private const val KEY_CONTENT = "content"
            private const val KEY_THINKING = "thinking"
            private const val KEY_TOOLS = "tools"
            private const val KEY_TOOL_CALLS = "tool_calls"
            private const val KEY_TOOL_CALL_ID = "tool_call_id"
            private const val KEY_TOOL_NAME = "tool_name"
            private const val KEY_IMAGES = "images"
            private const val KEY_TYPE = "type"
            private const val VALUE_FUNCTION = "function"
            private const val KEY_FUNCTION = "function"
            private const val KEY_ID = "id"
            private const val KEY_INDEX = "index"
            private const val KEY_NAME = "name"
            private const val KEY_ARGUMENTS = "arguments"

            private const val ROLE_SYSTEM = "system"
            private const val ROLE_USER = "user"
            private const val ROLE_ASSISTANT = "assistant"
            private const val ROLE_TOOL = "tool"

            private val SUPPORTED_IMAGE_MIME_TYPES = setOf("image/png", "image/jpeg", "image/webp")
        }
    }
