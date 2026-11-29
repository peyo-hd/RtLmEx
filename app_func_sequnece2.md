# AppFunction Testing Agent ↔ Gemma 4 E2B (QNN NPU) UML Sequence Diagrams

Captured from live `adb logcat -s QnnProvider AgentOrchestrator` during UI testing of `com.peyo.agent` (restarted via [`./startAppFunctionTestingAgent`](startAppFunctionTestingAgent) with [`ShellIdentityInstrumentation.kt`](src/com/peyo/agent/ShellIdentityInstrumentation.kt), PID `9874`, local model `/data/local/tmp/gemma-4-E2B-it_qualcomm_sm8750.litertlm` on Qualcomm QNN NPU via Google LiteRT-LM).

---

## 1. General Architecture & Protocol Sequence Diagram (`App` ↔ `LiteRT-LM / QNN NPU`)

This diagram models the on-device inference architecture implemented in [`QnnProviderImpl.kt`](src/com/peyo/agent/data/QnnProviderImpl.kt) and [`AgentOrchestrator.kt`](src/com/peyo/agent/domain/AgentOrchestrator.kt), including lazy NPU `Engine` initialization, OpenAPI tool schema adaptation, native `Conversation` KV-cache reuse vs. `interactionHistory` replay, constrained decoding / malformed `<|tool_call|>` recovery, and `AppFunction` execution.

```mermaid
sequenceDiagram
    autonumber
    actor User
    participant UI as AgentDemoScreen / ViewModel
    participant Orch as AgentOrchestrator
    participant Tools as AgentInternalTools / AppFunctionManager
    participant QNN as QnnProviderImpl (Tag: QnnProvider)
    participant LiteRT as LiteRT-LM JNI Engine (Backend.NPU / Gemma 4 E2B)

    rect rgb(240, 246, 255)
        Note over UI,QNN: 1. App Startup — Local Model File Check
        UI->>QNN: getAvailableModels()
        QNN->>QNN: Check File("/data/local/tmp/gemma-4-E2B-it_qualcomm_sm8750.litertlm").exists()
        QNN-->>UI: [LlmModel(QNN, "gemma-4-E2B-it_qualcomm_sm8750.litertlm")]
    end

    rect rgb(245, 252, 245)
        Note over User,LiteRT: 2. Multi-Turn On-Device Inference Loop (inferenceMutex + Dispatchers.IO)
        User->>UI: Enter prompt (e.g. "@ChatApp call alice")
        UI->>Orch: Persist PENDING user message & trigger processMessage()
        Orch->>Tools: Load tools (includeImageGeneration = false)
        Tools-->>Orch: App-scoped tools (if @App matched) OR progressive discovery tools

        loop While HandleResult == Continue
            Orch->>QNN: generateResponse(previousInteractionId, input, activeTools, modelName, serviceTier)

            opt Engine not yet initialized (First turn only)
                Note right of QNN: Log.i("QnnProvider", "Initializing LiteRT-LM Engine with NPU backend...")
                QNN->>LiteRT: Engine(EngineConfig(modelPath, Backend.NPU(nativeLibraryDir), maxNumTokens=8192, cacheDir)).initialize()
                LiteRT-->>QNN: Engine Ready (~1.08s)
                Note right of QNN: Log.i("QnnProvider", "LiteRT-LM Engine successfully initialized...")
            end

            QNN->>QNN: Filter out generateImage & convert schemas via toStandardJsonSchema() (enums -> enum)
            QNN->>QNN: Lookup priorMessages in interactionHistory[previousInteractionId]

            alt canReuseConversation == true (same model, lastInteractionId, and toolNames)
                QNN->>QNN: Reuse live ActiveConversation (preserves NPU KV-cache)
            else canReuseConversation == false (first turn or toolNames changed)
                QNN->>LiteRT: closeActiveConversation() & createConversation(systemInstruction, priorMessages, OpenApiTool[], automaticToolCalling=false)
                Note left of LiteRT: ExperimentalFlags.enableConversationConstrainedDecoding = true (fallback to false if unsupported)
                LiteRT-->>QNN: New native Conversation
            end

            Note right of QNN: Log.d("QnnProvider", "QNN Request <len> <json with reused_conversation, messages, tools>")
            QNN->>LiteRT: conversation.sendMessage(Message.user(text) OR Message.tool(ToolResponse[]))

            alt Native decoding & FC parsing succeeds
                LiteRT-->>QNN: Message(role=MODEL, channels[thought], contents, toolCalls)
            else LiteRtLmJniException (Constrained decoding unsupported)
                QNN->>LiteRT: Disable constrained decoding, recreate Conversation, retry sendMessage()
                LiteRT-->>QNN: Message
            else LiteRtLmJniException ("Failed to parse tool calls" on malformed call syntax)
                QNN->>QNN: recoverFromToolCallParseException() parses <|thought|> and <|tool_call|> blocks & marks conversationInvalidated=true
            end

            Note right of QNN: Log.d("QnnProvider", "QNN Response <len> <json>")
            QNN->>QNN: parseLiteRtLmMessage() -> matchDeclaredTool() & save interactionHistory[newUuid]
            QNN-->>Orch: LlmResponse.Success(interactionId = newUuid, parts)
            Orch->>Orch: Save latestInteractionId = newUuid on thread

            alt Response contains ToolCall(s)
                Orch->>QNN: (Log.i "Matched native ToolCall: <id> args=<map>")
                Orch->>Tools: ConvertInputToAppFunctionDataUseCase -> ExecuteAppFunctionUseCase
                alt Argument conversion fails (e.g. missing required parameter)
                    Tools-->>Orch: Result.failure(IllegalArgumentException)
                    Orch->>UI: completeMessageWithError() & HandleResult.Stop
                else AppFunction throws AppFunctionException (recoverable domain error)
                    Tools-->>Orch: Formatted error string via AppFunctionExceptionFormatter
                    Note over Orch: Loop continues -> sends Message.tool(ToolResponse) back to QnnProvider
                else AppFunction returns Data / ToolsDiscovered
                    Tools-->>Orch: JSON result (+ discovered tools added to activeTools)
                    Note over Orch: Loop continues -> sends Message.tool(ToolResponse) back to QnnProvider
                else AppFunction returns PendingIntentAction
                    Tools-->>Orch: PendingIntent
                    Orch->>UI: Save PendingIntent, post action message & HandleResult.Stop
                end
            else Response contains Text only
                Orch->>UI: Post Assistant reply & HandleResult.Stop
                UI-->>User: Render model response
            end
        end
    end
```

---

## 2. Live UI Test Trace Sequence Diagram (Captured from `QnnProvider` Logcat)

Below is the exact chronological execution captured from `QnnProvider` and `AgentOrchestrator` (PID `9874`) across your three UI prompts:
1. **Test A (`@ChatApp call alice`, `15:44:31`–`15:44:37`)**: NPU Engine cold-start (`1.08s`) + app-scoped `@ChatApp` bypasses progressive disclosure (`6` ChatApp tools + `2` internal tools). Gemma 4 E2B calls `searchContacts(query="alicia", contactType="INDIVIDUAL")` in `1.50s` → `ChatApp` returns `AppFunctionInvalidArgumentException` → `QnnProvider` **reuses the live NPU conversation** (`reused_conversation=true`) and generates a natural clarification reply in `0.95s`.
2. **Test B (`@chatapp call bob2`, `15:44:54`–`15:44:55`)**: Lowercase `@chatapp` leaves `targetPackageName = null`, switching `tools` to progressive discovery (`reused_conversation=false`, recreating `Conversation` from `interactionHistory`). Gemma 4 E2B skips `expand_tool_description`, hallucinates `package_name="com.example.chpp"`, and omits required `function_ids` on `expand_function_declarations` → `ConvertInputToAppFunctionDataUseCase` fails with `IllegalArgumentException`.
3. **Test C (`@chatapp call alice`, `15:45:50`–`15:45:51`)**: Reuses the native `Conversation` (`reused_conversation=true`), which still contains the unanswered `expand_function_declarations(package_name="com.example.chpp")` model turn from Test B, causing Gemma 4 E2B to repeat the same incomplete tool call in `0.76s`.

```mermaid
sequenceDiagram
    autonumber
    actor User
    participant Orch as AgentOrchestrator
    participant QNN as QnnProviderImpl (Tag: QnnProvider)
    participant NPU as LiteRT-LM NPU (gemma-4-E2B-it_qualcomm_sm8750)
    participant ChatApp as com.example.chatapp (AppFunctionManager)

    rect rgb(238, 247, 255)
        Note over User,ChatApp: Test A — "@ChatApp call alice" (App-Scoped, 15:44:31.853 - 15:44:37.047)
        User->>Orch: "@ChatApp call alice" (targetPackageName = "com.example.chatapp")
        Orch->>QNN: generateResponse(prevId=null, UserMessage("@ChatApp call alice"), 8 tools)
        QNN->>NPU: Engine(Backend.NPU, maxNumTokens=8192).initialize() [15:44:31.853]
        NPU-->>QNN: Initialized in 1.08s [15:44:32.931]
        QNN->>NPU: createConversation(systemInstruction, prior=[], 8 OpenApiTools, constrained=true)
        Note right of QNN: QNN Request 4200B (reused_conversation=false) [15:44:34.492]
        QNN->>NPU: sendMessage(Message.user("@ChatApp call alice"))
        NPU-->>QNN: Message.model(tool_calls=[searchContacts(query="alicia", contactType="INDIVIDUAL")]) [15:44:35.994, 1.50s]
        Note right of QNN: QNN Response 200B + Matched native ToolCall
        QNN-->>Orch: LlmResponse.Success(id=uuid1, ToolCall(searchContacts, {query: "alicia", contactType: "INDIVIDUAL"}))

        Orch->>ChatApp: executeAppFunction(searchContacts, {query: "alicia", contactType: "INDIVIDUAL"})
        ChatApp-->>Orch: AppFunctionInvalidArgumentException ("INDIVIDUAL with name alicia not found. Ask the user to clarify the name")
        Orch->>QNN: generateResponse(prevId=uuid1, ToolResponse(errorText), 8 tools)
        Note right of QNN: QNN Request 4741B (reused_conversation=true) [15:44:36.092]
        QNN->>NPU: sendMessage(Message.tool(ToolResponse("...INDIVIDUAL with name alicia not found...")))
        NPU-->>QNN: Message.model("I couldn't find a contact named 'alicia.' Could you please double-check the spelling...?") [15:44:37.047, 0.95s]
        Note right of QNN: QNN Response 170B
        QNN-->>Orch: LlmResponse.Success(id=uuid2, Text("I couldn't find a contact named 'alicia.'..."))
        Orch-->>User: Display clarification reply
    end

    rect rgb(255, 244, 240)
        Note over User,ChatApp: Test B — "@chatapp call bob2" (Unscoped -> Progressive Disclosure, 15:44:54.825 - 15:44:55.925)
        User->>Orch: "@chatapp call bob2" (lowercase @chatapp -> targetPackageName=null, 4 discovery/internal tools)
        Orch->>QNN: generateResponse(prevId=uuid2, UserMessage("@chatapp call bob2"), 4 tools)
        Note right of QNN: toolNames changed (8 -> 4) -> closeActiveConversation() & recreate with priorMessages[1..4]
        Note right of QNN: QNN Request 5021B (reused_conversation=false) [15:44:54.825]
        QNN->>NPU: createConversation(priorMessages[1..4], 4 OpenApiTools) + sendMessage(Message.user("@chatapp call bob2"))
        NPU-->>QNN: Message.model(tool_calls=[expand_function_declarations(package_name="com.example.chpp")]) [15:44:55.920, 1.10s]
        Note right of QNN: QNN Response 144B (saved to interactionHistory[uuid3] before arg validation)
        QNN-->>Orch: LlmResponse.Success(id=uuid3, ToolCall(expand_function_declarations, {package_name: "com.example.chpp"}))
        Orch->>Orch: updateThreadUseCase(interactionId=uuid3)
        Orch->>Orch: ConvertInputToAppFunctionDataUseCase -> IllegalArgumentException: Missing required property 'function_ids'
        Orch-->>User: Mark message FAILED ("Failed to convert arguments for expand_function_declarations...")
    end

    rect rgb(255, 248, 236)
        Note over User,ChatApp: Test C — "@chatapp call alice" (Dangling ToolCall in Reused Conversation, 15:45:50.911 - 15:45:51.679)
        User->>Orch: "@chatapp call alice" (prevId=uuid3, same 4 tools)
        Orch->>QNN: generateResponse(prevId=uuid3, UserMessage("@chatapp call alice"), 4 tools)
        Note right of QNN: QNN Request 5201B (reused_conversation=true, msg[6] has unanswered tool_call) [15:45:50.911]
        QNN->>NPU: sendMessage(Message.user("@chatapp call alice"))
        NPU-->>QNN: Message.model(tool_calls=[expand_function_declarations(package_name="com.example.chpp")]) [15:45:51.673, 0.76s]
        QNN-->>Orch: LlmResponse.Success(id=uuid4, ToolCall(expand_function_declarations, {package_name: "com.example.chpp"}))
        Orch->>Orch: ConvertInputToAppFunctionDataUseCase -> IllegalArgumentException: Missing required property 'function_ids'
        Orch-->>User: Mark message FAILED
    end
```

---

## 3. Key Observations from `QnnProvider` Logcat

| Aspect | Observed Behavior in `QnnProvider` Logs | Source Reference |
| :--- | :--- | :--- |
| **NPU Cold-Start & Latency** | `Backend.NPU` loaded `gemma-4-E2B-it_qualcomm_sm8750.litertlm` in **1.08s** (`15:44:31.853` → `15:44:32.931`). Per-turn NPU inference took **0.76s – 1.50s** (vs. ~6s over network on cloud Gemini). | [`QnnProviderImpl.kt`](src/com/peyo/agent/data/QnnProviderImpl.kt) |
| **Native `Conversation` KV-Cache Reuse** | When `modelName`, `previousInteractionId`, and `toolNames` match (`Test A` Turn 1 → Turn 2), `reused_conversation: true` keeps the live JNI `Conversation` open and feeds `Message.tool(ToolResponse)` directly without re-prefilling history (`0.95s`). | [`QnnProviderImpl.kt`](src/com/peyo/agent/data/QnnProviderImpl.kt) |
| **Case-Sensitive `@ChatApp` vs `@chatapp` Scoping** | `@ChatApp` matched the app label (`ChatApp`), disabling progressive disclosure and giving Gemma 4 E2B all 6 `ChatApp` schemas up front (where native tool calling succeeded). Lowercase `@chatapp` fell back to progressive disclosure (`expand_tool_description` / `expand_function_declarations`), forcing a `Conversation` rebuild (`reused_conversation: false`). | [`AgentOrchestrator.kt`](src/com/peyo/agent/domain/AgentOrchestrator.kt) |
| **2B Model Progressive Disclosure Weakness** | Under progressive disclosure, `gemma-4-E2B` skipped `expand_tool_description`, misspelled `com.example.chatapp` as `"com.example.chpp"`, and omitted the required `function_ids` parameter on `expand_function_declarations`. | [`QnnProviderImpl.kt`](src/com/peyo/agent/data/QnnProviderImpl.kt) |
| **Unanswered `tool_call` History Poisoning** | When `ConvertInputToAppFunctionDataUseCase` fails (`Missing required property: 'function_ids'`), `AgentOrchestrator` had already saved `uuid3` (which contains the model's `tool_call` without a corresponding `tool` response) as `thread.latestInteractionId`. On the next user message (`Test C`), reusing `uuid3` left a dangling `tool_call` in context, causing the model to repeat the identical broken call. | [`AgentOrchestrator.kt`](src/com/peyo/agent/domain/AgentOrchestrator.kt), [`QnnProviderImpl.kt`](src/com/peyo/agent/data/QnnProviderImpl.kt) |
