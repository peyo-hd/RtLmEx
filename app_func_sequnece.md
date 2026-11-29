# AppFunction Testing Agent ↔ Gemini UML Sequence Diagrams

Captured from live `adb logcat -s GeminiProvider` during UI testing of `com.peyo.agent` (restarted via [`./startAppFunctionTestingAgent`](startAppFunctionTestingAgent) with [`ShellIdentityInstrumentation.kt`](src/com/peyo/agent/ShellIdentityInstrumentation.kt), PID `5234`, model `gemini-4-hydrogen`, `service_tier=standard`).

---

## 1. General Protocol Sequence Diagram (App ↔ Gemini API)

This diagram models the complete interaction contract implemented in [`GeminiProviderImpl.kt`](src/com/peyo/agent/data/GeminiProviderImpl.kt) and [`AgentOrchestrator.kt`](src/com/peyo/agent/domain/AgentOrchestrator.kt), including model discovery, stateful `previous_interaction_id` chaining, progressive tool disclosure, `UnknownToolCall` recovery across turns, external `AppFunction` execution, and `PendingIntentAction` termination.

```mermaid
sequenceDiagram
    autonumber
    actor User
    participant UI as AgentDemoScreen / ViewModel
    participant Orch as AgentOrchestrator
    participant Tools as AgentInternalTools / AppFunctionManager
    participant GP as GeminiProviderImpl (Tag: GeminiProvider)
    participant Gemini as Google Gemini API (v1beta)

    rect rgb(240, 246, 255)
        Note over UI,Gemini: 1. App Startup — Model Discovery
        UI->>GP: getAvailableModels()
        GP->>Gemini: GET /v1beta/models?pageSize=100 (x-goog-api-key)
        Gemini-->>GP: 200 OK { models: [...] }
        GP-->>UI: Filter ALLOWED_MODELS + supports "generateContent"
    end

    rect rgb(245, 252, 245)
        Note over User,Gemini: 2. Multi-Turn Stateful Interaction Loop (/v1beta/interactions)
        User->>UI: Enter prompt (e.g. "@chatapp call bob")
        UI->>Orch: Persist PENDING user message & trigger processMessage()
        Orch->>Tools: Load base internal tools + progressive discovery tools
        Tools-->>Orch: activeTools = [getCurrentLocation, geocodeAddress, generateImage, expand_tool_description, expand_function_declarations]

        loop While HandleResult == Continue
            Orch->>GP: generateResponse(previousInteractionId, input, activeTools, modelName, serviceTier)
            Note right of GP: Log.d("GeminiProvider", "Gemini Request <len> <redactedJson>")
            GP->>Gemini: POST /v1beta/interactions (x-goog-api-key, Api-Revision: 2026-05-20)
            Note left of Gemini: Body: { model, system_instruction, input, tools, service_tier?, previous_interaction_id? }
            Gemini-->>GP: 200 OK { id, status, service_tier, usage, steps: [thought, function_call | model_output] }
            Note right of GP: Log.d("GeminiProvider", "Gemini Response <len> <json>")
            Note right of GP: Log.d("GeminiProvider", "Requested service_tier=..., served=...")
            Note right of GP: Log.d("GeminiProvider", "Unsupported step type: thought")
            GP-->>Orch: LlmResponse.Success(interactionId, parts)
            Orch->>Orch: Save latestInteractionId on thread

            alt Response contains function_call step(s) (status = "requires_action")
                alt Tool not in activeTools (LlmResponsePart.UnknownToolCall)
                    Orch->>Orch: Build recoverable error hint to call expand_tool_description + expand_function_declarations
                else Tool is expand_tool_description (L1 Discovery)
                    Orch->>Tools: ToolDiscoveryTools.execute(expand_tool_description)
                    Tools-->>Orch: App instructions + one-line function summaries
                else Tool is expand_function_declarations (L2 Discovery)
                    Orch->>Tools: ToolDiscoveryTools.execute(expand_function_declarations)
                    Tools-->>Orch: Loaded AppFunctionMetadata appended to activeTools (for current turn only)
                else Tool is External AppFunction (e.g. ChatApp)
                    Orch->>Tools: ExecuteAppFunctionUseCase -> AppFunctionManager (EXECUTE_APP_FUNCTIONS)
                    alt Returns ExecuteAppFunctionResult.Data
                        Tools-->>Orch: Formatted JSON (+ optional result images)
                        Note over Orch: Next iteration sends input = [{ type: "function_result", name, call_id, result }]
                    else Returns ExecuteAppFunctionResult.PendingIntentAction (e.g. makeCall)
                        Tools-->>Orch: PendingIntent
                        Orch->>UI: Save PendingIntent & post Assistant action message (HandleResult.Stop)
                        Note over Orch,Gemini: Loop stops immediately — no trailing function_result sent to Gemini
                        UI-->>User: Render actionable Call button
                        User->>UI: Tap action button -> PendingIntent launches target app
                    end
                end
            else Response contains model_output only (status = "completed")
                Orch->>UI: Persist Assistant text reply (+ attachments) & stop loop (HandleResult.Stop)
                UI-->>User: Display natural language response
            end
        end
    end
```

---

## 2. Live UI Test Trace Sequence Diagram (Captured from `GeminiProvider` Logcat)

Below is the exact chronological interaction captured from `GeminiProvider` (PID `5234`) across live UI tests:
1. **Direct Call Flow (`@chatapp call alice`, `15:29:22`–`15:29:49`)**: Progressive L1 → L2 discovery → `searchContacts("alice")` → `makeCall("1")` (`PendingIntentAction`).
2. **Ambiguous Contact Flow (`@chatapp call bob`, `15:30:23`–`15:30:50`)**: Progressive L1 → L2 discovery → `searchContacts("bob")` returns two `Bob Johnson` entries → Gemini returns `model_output` asking which one to call.
3. **Follow-up Selection (`"bob2"`, `15:31:12`–`15:31:37`)**: Demonstrates cross-turn state retention via `previous_interaction_id` combined with per-turn `activeTools` reset (`UnknownToolCall` self-recovery → loads only `makeCall` → `makeCall("7")`).

```mermaid
sequenceDiagram
    autonumber
    actor User
    participant App as com.peyo.agent (AgentOrchestrator + GeminiProvider)
    participant ChatApp as com.example.chatapp (AppFunctionService)
    participant Gemini as Gemini Interactions API (gemini-4-hydrogen)

    rect rgb(238, 247, 255)
        Note over User,Gemini: Test A — "@chatapp call alice" (15:29:22 - 15:29:49)
        User->>App: "@chatapp call alice"
        App->>Gemini: POST /v1beta/interactions (4949B) input="@chatapp call alice", 5 base/discovery tools
        Gemini-->>App: 200 OK id=...PbkFrUWc (in=3277, cached=832) -> function_call: expand_tool_description("com.example.chatapp")
        App->>App: Read ChatApp instructions & 6 function summaries
        App->>Gemini: POST /v1beta/interactions (7184B) prev_id=...PbkFrUWc, function_result(expand_tool_description)
        Gemini-->>App: 200 OK id=...pMlk0UW8 (in=3926, cached=1228) -> function_call: expand_function_declarations([searchContacts, makeCall])
        App->>App: Append searchContacts & makeCall schemas to activeTools
        App->>Gemini: POST /v1beta/interactions (6483B) prev_id=...pMlk0UW8, function_result + 7 tools
        Gemini-->>App: 200 OK id=...PLVNxQTQ (in=4364, cached=1403) -> function_call: searchContacts(query="alice", contactType="ANY")
        App->>ChatApp: executeAppFunction(searchContacts, {query: "alice", contactType: "ANY"})
        ChatApp-->>App: Data: [{contactDisplayName: "Alice Smith", endpointValue: "1", endpointDisplayName: "alice@example.com"}]
        App->>Gemini: POST /v1beta/interactions (6415B) prev_id=...PLVNxQTQ, function_result(Alice Smith, endpointValue="1")
        Gemini-->>App: 200 OK id=...dofnlrQVE (in=4519, cached=2315) -> function_call: makeCall(endpointValue="1")
        App->>ChatApp: executeAppFunction(makeCall, {endpointValue: "1"})
        ChatApp-->>App: PendingIntentAction (Intent -> ChatApp MainActivity)
        App-->>User: Stop loop & show PendingIntent action button (tapped to launch ChatApp)
    end

    rect rgb(255, 248, 236)
        Note over User,Gemini: Test B — "@chatapp call bob" -> Disambiguation (15:30:23 - 15:30:50)
        User->>App: "@chatapp call bob" (activeTools reset to 5 base/discovery tools)
        App->>Gemini: POST /v1beta/interactions (4947B) prev_id=...dofnlrQVE, input="@chatapp call bob"
        Gemini-->>App: 200 OK id=...vdkpUVk (in=4325, cached=1877) -> function_call: expand_tool_description("com.example.chatapp")
        App->>Gemini: POST /v1beta/interactions (7184B) prev_id=...vdkpUVk, function_result(expand_tool_description)
        Gemini-->>App: 200 OK id=...vSGlpUTA (in=4863, cached=2276) -> function_call: expand_function_declarations([searchContacts, makeCall])
        App->>Gemini: POST /v1beta/interactions (6482B) prev_id=...vSGlpUTA, function_result + 7 tools
        Gemini-->>App: 200 OK id=...s0Q2JzQU0 (in=5309, cached=2470) -> function_call: searchContacts(query="bob", contactType="ANY")
        App->>ChatApp: executeAppFunction(searchContacts, {query: "bob", contactType: "ANY"})
        ChatApp-->>App: Data: [{endpointValue: "2", "bob@example.com"}, {endpointValue: "7", "bob2@example.com"}]
        App->>Gemini: POST /v1beta/interactions (6590B) prev_id=...s0Q2JzQU0, function_result(2 Bob Johnson entries)
        Gemini-->>App: 200 OK id=...1ZUNtQUU status="completed" (in=5500, cached=3260) -> model_output: "I found two entries for Bob Johnson... Which one would you like to call?"
        App-->>User: Display disambiguation question
    end

    rect rgb(242, 252, 244)
        Note over User,Gemini: Test C — "bob2" -> UnknownToolCall Self-Recovery & Call (15:31:12 - 15:31:37)
        User->>App: "bob2" (activeTools reset to 5 base/discovery tools)
        App->>Gemini: POST /v1beta/interactions (4934B) prev_id=...1ZUNtQUU, input="bob2", 5 base/discovery tools
        Gemini-->>App: 200 OK id=...xdVd3UW8 (in=5419, cached=2814) -> function_call: makeCall(endpointValue="7") [from conversation memory]
        Note over App: makeCall not in activeTools -> LlmResponsePart.UnknownToolCall
        App->>Gemini: POST /v1beta/interactions (5318B) prev_id=...xdVd3UW8, function_result(error: "Function '..._makeCall' is not loaded...")
        Gemini-->>App: 200 OK id=...MeS15UTA (in=5818, cached=3370) -> function_call: expand_tool_description("com.example.chatapp")
        App->>Gemini: POST /v1beta/interactions (7185B) prev_id=...MeS15UTA, function_result(expand_tool_description)
        Gemini-->>App: 200 OK id=...JclZ3UTA (in=6356, cached=3769) -> function_call: expand_function_declarations([makeCall])
        App->>App: Append makeCall schema to activeTools (6 tools total)
        App->>Gemini: POST /v1beta/interactions (5718B) prev_id=...JclZ3UTA, function_result + 6 tools
        Gemini-->>App: 200 OK id=...hKQ0p1QWc (in=6591, cached=0) -> function_call: makeCall(endpointValue="7")
        App->>ChatApp: executeAppFunction(makeCall, {endpointValue: "7"})
        ChatApp-->>App: PendingIntentAction
        App-->>User: Stop loop & present Call action button for bob2@example.com
    end
```

---

## 3. Key Observations from `GeminiProvider` Logcat

| Aspect | Observed Behavior in `GeminiProvider` Logs | Source Reference |
| :--- | :--- | :--- |
| **Endpoint & Headers** | Every turn posts to `https://generativelanguage.googleapis.com/v1beta/interactions` with `x-goog-api-key` and `Api-Revision: 2026-05-20`. | [`GeminiProviderImpl.kt`](src/com/peyo/agent/data/GeminiProviderImpl.kt) |
| **Stateful Chaining & Implicit Caching** | Each response returns a new `id` (`v1_Chd6TVVM...`) passed as `previous_interaction_id` on the next request. `total_cached_tokens` grew automatically from `0` up to `5,464` tokens across turns in the same thread. | [`GeminiProviderImpl.kt`](src/com/peyo/agent/data/GeminiProviderImpl.kt) |
| **`thought` Steps Logged as Unsupported** | Every `gemini-4-hydrogen` response included a signed `{"type": "thought", "signature": "..."}` step before `function_call` or `model_output`, producing `D GeminiProvider: Unsupported step type: thought` (safely ignored). | [`GeminiProviderImpl.kt`](src/com/peyo/agent/data/GeminiProviderImpl.kt) |
| **Ephemeral Tool Reset & `UnknownToolCall` Recovery** | Discovered tools (`searchContacts`, `makeCall`) are only kept in `activeTools` for a single user message. On follow-up messages (`"bob2"`), `gemini-4-hydrogen` remembered `makeCall` from `previous_interaction_id` and called it immediately, triggering a 2-step progressive re-load via `UnknownToolCall` error hint (`+2` extra round-trips). | [`GeminiProviderImpl.kt`](src/com/peyo/agent/data/GeminiProviderImpl.kt), [`AgentOrchestrator.kt`](src/com/peyo/agent/domain/AgentOrchestrator.kt) |
| **Inline `@chatapp` Scoping Nuance** | Typing `@chatapp` lowercase (when app label is `ChatApp`) left `targetPackageName == null`, so progressive tool disclosure remained active instead of pre-loading `com.example.chatapp` tools directly. | [`AgentOrchestrator.kt`](src/com/peyo/agent/domain/AgentOrchestrator.kt) |
| **`PendingIntentAction` Loop Exit** | When `makeCall` returned a `PendingIntent`, `AgentOrchestrator` stopped the loop (`HandleResult.Stop`) without sending a `function_result` for that `call_id`; subsequent user messages still chained cleanly onto the `requires_action` interaction ID. | [`AgentOrchestrator.kt`](src/com/peyo/agent/domain/AgentOrchestrator.kt) |
