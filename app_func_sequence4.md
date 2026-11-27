# AppFunction Testing Agent ↔ Gemini (`tool_search` + A2UI) UML Sequence Diagrams

Captured from live `adb logcat` and Room database inspection during UI testing of `com.peyo.agent` on Google TV device `MAU4800D` (`172.30.1.91:5555`, Android API 37, launched via [`./startAppFunctionTestingAgent`](startAppFunctionTestingAgent) with [`ShellIdentityInstrumentation.kt`](src/com/peyo/agent/ShellIdentityInstrumentation.kt)):
- **Agent Process**: `com.peyo.agent` (PID `3190`, UID `10097`, holding `android.permission.EXECUTE_APP_FUNCTIONS` via `UiAutomation.adoptShellPermissionIdentity`).
- **Target AppFunction Service**: `com.example.chatapp` (`ChatAppFunctionService`, cold-started as PID `4621`, UID `10092`).
- **LLM Provider & Model**: `GeminiProvider` (`gemini-4-helium`, served as `gemini-helium`, `service_tier=standard`, `Api-Revision: 2026-05-20`).
- **Use Case Prompt**: `"@chatapp show me list of all contacts"` (`2026-12-26 12:58:39.115` – `12:58:53.444` KST, **`14.33s` total wall-clock time** across **3 API turns** using client-side `tool_search` + Material 3 **A2UI** contact surface rendering).

---

## 1. End-to-End Component Architecture Sequence Diagram (`tool_search` + `AppFunction` + `A2UI`)

This diagram models the component-level interaction across [`AgentDemoScreen.kt`](src/com/peyo/agent/ui/screens/agentdemo/AgentDemoScreen.kt), [`AgentDemoViewModel.kt`](src/com/peyo/agent/ui/screens/agentdemo/AgentDemoViewModel.kt), [`AgentOrchestrator.kt`](src/com/peyo/agent/domain/AgentOrchestrator.kt), [`ToolDiscoveryTools.kt`](src/com/peyo/agent/data/ToolDiscoveryTools.kt), [`ExecuteAppFunctionUseCase.kt`](src/com/peyo/agent/domain/appfunction/ExecuteAppFunctionUseCase.kt), [`ExtractA2uiResourcesUseCase.kt`](src/com/peyo/agent/domain/appfunction/ExtractA2uiResourcesUseCase.kt), [`GeminiProviderImpl.kt`](src/com/peyo/agent/data/GeminiProviderImpl.kt), [`A2uiSurfacesStateHolder.kt`](src/com/peyo/agent/ui/a2ui/A2uiSurfacesStateHolder.kt), and `com.example.chatapp`.

```mermaid
sequenceDiagram
    autonumber
    actor User
    participant UI as AgentDemoScreen / ViewModel
    participant A2UI as A2uiSurfacesStateHolder / A2uiSurfaces
    participant DB as RoomChatRepository (app_database)
    participant Orch as AgentOrchestrator
    participant Disc as GetAppFunctions / ToolDiscoveryTools
    participant Exec as ExecuteAppFunction / ExtractA2uiResources
    participant AFM as Android AppFunctionManager
    participant ChatApp as com.example.chatapp (ChatAppFunctionService)
    participant GP as GeminiProviderImpl (Tag: GeminiProvider)
    participant Gemini as Gemini Interactions API (v1beta)

    rect rgb(240, 246, 255)
        Note over User,Disc: 1. Prompt Submission & ToolDisclosure.TOOL_SEARCH Resolution
        User->>UI: Type "@chatapp show me list of all contacts" & press Enter
        Note right of UI: Lowercase @chatapp visually bolded by InlineAppScopingVisualTransformation,<br/>but autocomplete chip not clicked -> targetPackageName = null
        UI->>DB: Insert PENDING USER MessageEntity (targetPackageName = null)
        DB-->>Orch: observePendingMessagesUseCase emits MessageEntity
        Orch->>Orch: _status = Thinking -> check supportsToolSearch("gemini-4-helium") == true
        Orch->>Disc: GetAppFunctionsUseCase(toolSearch = true, progressiveToolDisclosure = false)
        Disc->>Disc: buildExpandAppTool(apps) -> expand_app with 3-app catalog
        Disc-->>Orch: Partition into agentTools (3) + ToolSearch(expand_app, loadableTools)
        Orch->>Orch: _status = CheckingCapabilities
    end

    rect rgb(245, 252, 245)
        Note over Orch,Gemini: 2. Turn 1 — Client-Side tool_search Discovery (expand_app)
        Orch->>GP: generateResponse(prevId=null, UserMessage, activeTools=[3 internal], toolSearch)
        Note right of GP: declareToolSearch=true -> omit tool_choice="validated"<br/>Declare expand_app as {type: "tool_search", execution: "client"}
        GP->>Gemini: POST /v1beta/interactions (x-goog-api-key, Api-Revision: 2026-05-20)
        Gemini-->>GP: 200 OK status="requires_action" [thought, function_call: expand_app("com.example.chatapp")]
        GP-->>Orch: LlmResponse.Success(id_1, ToolCall(expand_app, {package_name: "com.example.chatapp"}))
        Orch->>DB: UpdateThread(id_1) & UpdateMessage(PROCESSED)
        Orch->>Exec: executeAppFunctionUseCase(expand_app)
        Exec->>Disc: ToolDiscoveryTools.expandApp("com.example.chatapp")
        Disc-->>Exec: ToolsDiscovered(instructionsJson, tools = 10 ChatApp AppFunctionMetadata[])
        Exec-->>Orch: ToolsDiscovered -> ToolOutput(result = instructionsJson, loadedTools = 10 schemas)
        Orch->>Orch: _status = PlanningWithFunctions(["com.example.chatapp"], [10 functions])
    end

    rect rgb(255, 248, 236)
        Note over Orch,Gemini: 3. Turn 2 — Inline Schema Delivery & External AppFunction Execution
        Orch->>GP: generateResponse(prevId=id_1, ToolResponse(expand_app + 10 loadedTools), activeTools=[3 internal], toolSearch)
        Note right of GP: functionResult() packs [{type:"text", text: instructionsJson}, ...10 function declarations]
        GP->>Gemini: POST /v1beta/interactions (prev_id=id_1, function_result with 10 ChatApp schemas)
        Gemini-->>GP: 200 OK status="requires_action" [thought, function_call: ..._listContacts({})]
        GP-->>Orch: LlmResponse.Success(id_2, ToolCall(BaseChatAppFunctionService#listContacts, {}))
        Orch->>DB: UpdateThread(id_2)
        Orch->>Orch: _status = InvokingTool("...#listContacts", "com.example.chatapp")
        Orch->>Exec: executeAppFunctionUseCase(listContacts, AppFunctionData.EMPTY)
        Exec->>AFM: executeAppFunction(ExecuteAppFunctionRequest("com.example.chatapp", "...#listContacts"))
        AFM->>ChatApp: ActivityManager cold-starts PID 4621 & binds ChatAppFunctionService
        ChatApp-->>AFM: ExecuteAppFunctionResponse.Success(ContactList: 9 contacts + application/a2ui+json resource)
        AFM-->>Exec: Return AppFunctionData -> ConvertAppFunctionDataToJsonUseCase
        Exec->>Exec: ExtractA2uiResourcesUseCase(Data)
        Note right of Exec: Verify catalogId in renderableCatalogIds (Basic Catalog v0.9)<br/>Extract 8,088B A2UI JSON -> MessageAttachment(application/a2ui+json)<br/>Replace resource.content with SHOWN_TO_USER placeholder
        Exec-->>Orch: A2uiResources(resultForModel, attachments=[MessageAttachment(a2ui)])
    end

    rect rgb(246, 242, 255)
        Note over User,Gemini: 4. Turn 3 — UI-Aware Final Reply & Material 3 A2UI Surface Rendering
        Orch->>GP: generateResponse(prevId=id_2, ToolResponse(listContacts -> resultForModel), activeTools=[3 internal], toolSearch)
        GP->>Gemini: POST /v1beta/interactions (prev_id=id_2, redacted A2UI placeholder + 9 contacts JSON)
        Gemini-->>GP: 200 OK status="completed" [thought, model_output: "Here is the list of your ChatApp contacts..."]
        GP-->>Orch: LlmResponse.Success(id_3, Text("Here is the list of your ChatApp contacts..."))
        Orch->>DB: UpdateThread(id_3) & Insert ASSISTANT MessageEntity (text + A2UI attachment)
        Orch->>Orch: _status = Idle & HandleResult.Stop
        DB-->>UI: Emit messages list with ASSISTANT MessageEntity
        UI->>A2UI: setMessages(messages) -> A2uiMessageProcessor.processInput(createSurface, updateComponents)
        A2UI-->>UI: Emit MessageA2ui(surfaceId="contacts_ce5cecac...", 74 Material 3 components)
        UI-->>User: Render A2uiSurface (9 contact/group cards with "Open chat" buttons) + concise reply
    end
```

---

## 2. Live Logcat Trace Sequence Diagram (`GeminiProvider` & `ActivityManager` — PID `3190` / `4621`)

Below is the exact chronological execution captured from `adb logcat` (`2026-12-26 12:58:38.771` – `12:58:59.079` KST) for thread `363d808e-548c-4253-9e77-1c8c8075ca27`:

1. **Turn 1 — `tool_search` App Selection (`12:58:39.115` – `12:58:44.183`)**: `GeminiProviderImpl` sends `expand_app` (`type="tool_search", execution="client"`) containing the 3-app catalog (`com.example.chatapp`, `com.android.systemui`, `com.google.android.tungsten.setupwraith`) plus 3 internal tools (`getCurrentLocation`, `geocodeAddress`, `generateImage`). `gemini-4-helium` uses `39` thought tokens and calls `expand_app(package_name="com.example.chatapp")` in `4.38s`.
2. **Turn 2 — Full App Schema Load & `listContacts` Invocation (`12:58:44.183` – `12:58:49.096`)**: `AgentOrchestrator` returns ChatApp's operational instructions and all **10** `BaseChatAppFunctionService` function declarations inside `expand_app`'s `function_result` (`7,949B` request). Seeing that `searchContacts` forbids blank queries while `listContacts` lists all contacts and groups, `gemini-4-helium` uses `32` thought tokens and invokes `com_example_chatapp_appfunctions_BaseChatAppFunctionService_listContacts({})` in `4.11s`. `ActivityManager` cold-starts `com.example.chatapp` (`PID 4621`) at `12:58:48.470`, which returns 9 contacts/groups + an `8,088B` A2UI v0.9 payload (`0.80s` total IPC + cold start + A2UI extraction).
3. **Turn 3 — A2UI Redaction & Concise Confirmation (`12:58:49.096` – `12:58:53.444`)**: `ExtractA2uiResourcesUseCase` strips the `8,088B` A2UI component tree out to the UI attachment and replaces `resources[0].content` with `SHOWN_TO_USER`, shrinking the Turn 3 request to `4,291B`. `gemini-4-helium` uses `76` thought tokens and replies in `4.35s`: *"Here is the list of your ChatApp contacts and groups shown above. Let me know if you'd like to message or call someone!"* without redundantly listing the 9 contacts in text.

```mermaid
sequenceDiagram
    autonumber
    actor User
    participant Orch as AgentOrchestrator (PID 3190)
    participant GP as GeminiProviderImpl (PID 3190)
    participant Gemini as Gemini Interactions API (gemini-4-helium)
    participant AM as Android ActivityManager / AppFunctionManager
    participant ChatApp as ChatAppFunctionService (PID 4621)

    rect rgb(238, 247, 255)
        Note over User,Gemini: Turn 1 — Client-Side tool_search Discovery (12:58:38.771 - 12:58:44.183)
        User->>Orch: "@chatapp show me list of all contacts " [12:58:38.602, IME hides 12:58:38.771]
        Orch->>GP: generateResponse(prevId=null, UserMessage, tools=[3 internal], toolSearch=expand_app)
        GP->>Gemini: POST /v1beta/interactions (2561B) [12:58:39.115]
        Note left of Gemini: tools: [tool_search: expand_app (ChatApp, SystemUI, SetupWraith),<br/>getCurrentLocation, geocodeAddress, generateImage]
        Gemini-->>GP: 200 OK (1203B) id=...bUg4QXc status="requires_action" [12:58:43.499, 4.38s]
        Note right of GP: in=615, cached=0, thought=39, out=22 | call_6156942912555851203
        GP-->>Orch: ToolCall(expand_app, {package_name: "com.example.chatapp"})
        Orch->>Orch: ToolDiscoveryTools.expandApp() loads ChatApp instructions + 10 function schemas (0.68s)
    end

    rect rgb(255, 248, 236)
        Note over Orch,ChatApp: Turn 2 — Schema Injection & ChatApp Cold-Start Execution (12:58:44.183 - 12:58:49.096)
        Orch->>GP: generateResponse(prevId=...bUg4QXc, ToolResponse(call_6156942912555851203, loadedTools=10))
        GP->>Gemini: POST /v1beta/interactions (7949B) prev_id=...bUg4QXc [12:58:44.183]
        Note left of Gemini: function_result array: [text(ChatApp instructions),<br/>sendMessage, makeCall, fetchSendMessageDetails, searchContacts,<br/>createGroup, clearChatHistory, listContacts, updateChatWallpaper,<br/>deleteMessage, searchMessages]
        Gemini-->>GP: 200 OK (1194B) id=...UHRmeXM0UWs status="requires_action" [12:58:48.295, 4.11s]
        Note right of GP: in=1962, cached=0, thought=32, out=24 | call_10910599957349252820
        GP-->>Orch: ToolCall(..._BaseChatAppFunctionService_listContacts, {})
        Orch->>AM: AppFunctionManager.executeAppFunction("com.example.chatapp", "...#listContacts") [12:58:48.352]
        AM->>ChatApp: Start proc 4621:com.example.chatapp/u0a92 for ChatAppFunctionService [12:58:48.470]
        ChatApp-->>AM: Return ContactList (7 INDIVIDUAL + 2 GROUP contacts + 8088B application/a2ui+json)
        AM-->>Orch: ExecuteAppFunctionResult.Data
        Orch->>Orch: ExtractA2uiResourcesUseCase -> save 8088B A2UI attachment & redact content to SHOWN_TO_USER
    end

    rect rgb(242, 252, 244)
        Note over User,ChatApp: Turn 3 — UI-Aware Reply, A2UI Rendering & Process Freeze (12:58:49.096 - 12:58:59.079)
        Orch->>GP: generateResponse(prevId=...UHRmeXM0UWs, ToolResponse(call_10910599957349252820))
        GP->>Gemini: POST /v1beta/interactions (4291B) prev_id=...UHRmeXM0UWs [12:58:49.096]
        Note left of Gemini: result: {resources: [{mimeType: "application/a2ui+json",<br/>content: "[Rendered to the user as UI...]"}], contacts: [9 entries]}
        Gemini-->>GP: 200 OK (1506B) id=...UHJ0WGJ1UWc status="completed" [12:58:53.442, 4.35s]
        Note right of GP: in=2363, cached=0, thought=76, out=29
        GP-->>Orch: Text("Here is the list of your ChatApp contacts and groups shown above...")
        Orch-->>User: Persist ASSISTANT message [12:58:53.454] -> Render 9 A2UI Material 3 Contact Cards + reply
        AM->>ChatApp: freezing 4621 com.example.chatapp [12:58:59.079]
    end
```

---

## 3. Detailed A2UI Extraction, State Processing & Material 3 Rendering

### 3.1 A2UI Pipeline Sequence Diagram (`AppFunctionData` → `A2uiMessageProcessor` → Compose `A2uiSurface`)

This diagram details the complete A2UI rendering lifecycle implemented across [`A2uiModule.kt`](src/com/peyo/agent/di/A2uiModule.kt), [`ChatA2uiCatalog.kt`](src/com/peyo/agent/ui/a2ui/ChatA2uiCatalog.kt), [`ExtractA2uiResourcesUseCase.kt`](src/com/peyo/agent/domain/appfunction/ExtractA2uiResourcesUseCase.kt), [`AgentOrchestrator.kt`](src/com/peyo/agent/domain/AgentOrchestrator.kt), [`MessageEntity.kt`](src/com/peyo/agent/data/db/entities/MessageEntity.kt), [`AgentDemoViewModel.kt`](src/com/peyo/agent/ui/screens/agentdemo/AgentDemoViewModel.kt), [`A2uiSurfacesStateHolder.kt`](src/com/peyo/agent/ui/a2ui/A2uiSurfacesStateHolder.kt), [`A2uiSurfaces.kt`](src/com/peyo/agent/ui/a2ui/A2uiSurfaces.kt), and [`AgentDemoScreen.kt`](src/com/peyo/agent/ui/screens/agentdemo/AgentDemoScreen.kt) (backed by `androidx.compose.material3:material3-a2ui:1.0.0-alpha02`).

```mermaid
sequenceDiagram
    autonumber
    actor User
    participant ChatApp as ChatAppFunctionService (PID 4621)
    participant Exec as ExecuteAppFunctionUseCase
    participant Extract as ExtractA2uiResourcesUseCase
    participant Orch as AgentOrchestrator
    participant DB as Room (MessageAttachmentConverter)
    participant VM as AgentDemoViewModel
    participant Holder as A2uiSurfacesStateHolder
    participant Proc as A2uiMessageProcessor + A2uiMessageParser
    participant Catalog as chatA2uiCatalog (MaterialA2uiBasicCatalogV1)
    participant Compose as AgentDemoScreen / MessageBubble / A2uiSurfaces

    rect rgb(240, 246, 255)
        Note over Extract,Catalog: 0. Singleton DI Wiring (A2uiModule)
        Catalog->>Catalog: materialA2uiBasicCatalogV1(image=Coil AsyncImage, video/audio=UnsupportedMedia, functions=Functions(context))
        Catalog-->>Extract: @RenderableA2uiCatalogIds = {"https://a2ui.org/specification/v0_9/catalogs/basic/catalog.json"}
        Catalog-->>Holder: Inject singleton A2uiCatalog into A2uiSurfacesStateHolder
    end

    rect rgb(255, 248, 236)
        Note over ChatApp,DB: 1. Payload Extraction, Model Redaction & Room Persistence
        ChatApp-->>Exec: ExecuteAppFunctionResponse.Success(returnValue = ContactList AppFunctionData)
        Exec->>Exec: ConvertAppFunctionDataToJsonUseCase -> ExecuteAppFunctionResult.Data(formattedJson)
        Orch->>Extract: invoke(executionResult)
        Extract->>Extract: Parse formattedJson["resources"] & filter mimeType == "application/a2ui+json"
        Extract->>Extract: Parse resource["content"] JSON array -> inspect each message["createSurface"]["catalogId"]

        alt catalogIds.isNotEmpty() && all catalogIds in renderableCatalogIds
            Extract->>Extract: Build MessageAttachment(uri="", mimeType="application/a2ui+json", content=8088B JSON)
            Extract->>Extract: Replace resource["content"] with SHOWN_TO_USER placeholder string
            Extract-->>Orch: A2uiResources(resultForModel = redactedJson, attachments = [a2uiAttachment])
        else Non-A2UI resource or unsupported catalogId
            Extract-->>Orch: A2uiResources(resultForModel = originalJson, attachments = emptyList)
        end

        Note over Orch: Turn 3 sends resultForModel to Gemini (saves ~2,000+ tokens & prevents duplicate list)<br/>capturedAttachments retains all A2UI attachments across multi-tool turns
        Orch->>DB: sendMessageUseCase(role=ASSISTANT, textContent="Here is the list...", attachments=capturedAttachments)
        DB->>DB: MessageAttachmentConverter serializes List<MessageAttachment> to SQLite JSON column
    end

    rect rgb(242, 252, 244)
        Note over DB,Catalog: 2. Reactive State Diffing & Per-Attachment A2UI Protocol Processing
        DB-->>VM: getChatHistoryUseCase(threadId) emits List<MessageEntity> (msgId = 5aec9170-...)
        VM->>Holder: setMessages(messages)
        Holder->>Holder: Extract payloadsByMessageId (mimeType == "application/a2ui+json")

        opt Any previous messageIds no longer present (thread switch / delete)
            Holder->>Holder: Cancel processingJobs[goneId], remove AttachmentA2ui & prune _a2uiByMessageId
        end

        loop For each new messageId & attachment index (0)
            Holder->>Holder: Allocate AttachmentA2ui(surfaces=[], errors=[])
            Holder->>Proc: newProcessor() -> A2uiMessageProcessor(catalogs = [chatA2uiCatalog])
            Note right of Holder: Isolated processor per attachment prevents surfaceId collisions<br/>and preserves widget state across LazyColumn scroll & config changes
            Holder->>Proc: launch(Dispatchers.Default) { processor.collectMessages() }
            Holder->>Proc: launch(CoroutineStart.UNDISPATCHED) { processor.outboundEvents.collect(...) }
            Holder->>Holder: splitMessages(payload) -> split JSON array into [msg0_str, msg1_str]

            Holder->>Proc: processInput(A2uiMessageParser, msg0_str: createSurface)
            Proc->>Catalog: Bind surfaceId="contacts_ce5cecac..." to Basic Catalog v0.9
            Holder->>Proc: processInput(A2uiMessageParser, msg1_str: updateComponents [74 components])
            Proc->>Proc: Build reactive A2uiSurfaceModel component tree rooted at Column("root")

            alt Valid A2UI messages
                Proc-->>Holder: activeSurfaces emits [A2uiSurfaceModel("contacts_ce5cecac...")]
                Holder->>Holder: updateAttachment(msgId, 0) -> _a2uiByMessageId[msgId] = MessageA2ui(surfaces)
            else Malformed payload / unknown catalog or component
                Proc-->>Holder: outboundEvents emits A2uiClientErrorMessage(code, surfaceId, message)
                Holder->>Holder: updateAttachment(msgId, 0) -> append error to MessageA2ui.errors
            end
        end

        Holder-->>VM: a2uiByMessageId StateFlow emits Map<messageId, MessageA2ui>
        VM->>VM: Update AgentUiState.Loaded(a2uiByMessageId = ...)
    end

    rect rgb(246, 242, 255)
        Note over User,Compose: 3. Material 3 Compose Rendering & Interactive Action Dispatch
        VM-->>Compose: Recompose AgentDemoLoadedScreen -> LazyColumn(reverseLayout = true)
        Compose->>Compose: MessageBubble renders Markdown(textContent) inside Surface bubble
        Compose->>Compose: Check !a2ui.isEmpty() -> invoke A2uiSurfaces(a2ui, Modifier.fillMaxWidth(0.85f))

        loop For each (attachmentIndex, surfaceModel) in a2ui.attachmentSurfaces
            Compose->>Catalog: key(attachmentIndex, surface.id) { A2uiSurface(surfaceModel, Modifier.heightIn(max = 4000.dp)) }
            Note left of Catalog: Bounded 4000.dp max height prevents infinite height crash inside chat LazyColumn
            Catalog-->>User: Render Material 3 Column("root") -> Text("Contacts") + 9 Contact/Group Cards
        end

        opt a2ui.errors.isNotEmpty()
            Compose-->>User: Render A2uiErrors warning card (up to 3 errors + hidden count)
        end

        alt User taps "Open chat" Button (Local Catalog Function Action)
            User->>Catalog: Tap Button("contact_1_open") -> action.functionCall: openUrl("app://com.example.chatapp/chat/1")
            Catalog->>Catalog: A2uiBasicCatalogV1.Functions(context) dispatches ACTION_VIEW Intent for deep link
        else User triggers A2UI Server Event Action (A2uiClientEventMessage)
            User->>Proc: Trigger event-bound component
            Proc-->>Holder: outboundEvents emits A2uiClientEventMessage
            Holder-->>VM: events SharedFlow emits event -> AgentUiState.Loaded(unsupportedA2uiEvent = event.type)
            VM-->>Compose: LaunchedEffect shows Toast("...event not supported") & fires OnUnsupportedA2uiEventShown
        end
    end
```

### 3.2 Captured A2UI v0.9 Surface Component Hierarchy (`8,088 B`, `74` Components)

Below is the component graph inside `surfaceId = "contacts_ce5cecac-9c2e-4067-9eea-e7a07e14dd3d"` (Message 0 `createSurface` + Message 1 `updateComponents`, `1` root `Column` + `1` heading `Text` + `9 × 8 = 72` per-contact/group nodes = **`74` components total**):

```mermaid
flowchart TD
    Surface["A2uiSurfaceModel (contacts_ce5cecac-9c2e-4067-9eea-e7a07e14dd3d) — Basic Catalog v0.9"]
    Root["Column (id: root) — children: [title, contact_1..contact_7, contact_g1, contact_g2]"]
    Title["Text (id: title, variant: h4) — 'Contacts'"]

    Card1["Card (id: contact_1) — Individual Contact 1 of 7"]
    Row1["Row (id: contact_1_row, align: center)"]
    Icon1["Icon (id: contact_1_icon, name: accountCircle)"]
    Col1["Column (id: contact_1_details, weight: 1)"]
    Name1["Text (id: contact_1_name, variant: h5) — 'Alice Smith'"]
    Sub1["Text (id: contact_1_subtitle, variant: caption) — 'alice@example.com'"]
    Btn1["Button (id: contact_1_open) — functionCall: openUrl('app://com.example.chatapp/chat/1')"]
    Lbl1["Text (id: contact_1_openLabel) — 'Open chat'"]

    Dots["... Cards contact_2 .. contact_7 (6 more INDIVIDUAL contacts, 8 nodes each) ..."]

    CardG["Card (id: contact_g1 / contact_g2) — Group Contacts (Work Friends, Family)"]
    RowG["Row (id: contact_g1_row, align: center)"]
    IconG["Icon (id: contact_g1_icon, name: accountCircle)"]
    ColG["Column (id: contact_g1_details, weight: 1) — 'Work Friends' / 'Group: Alice Smith, Bob Johnson, Charlie Brown'"]
    BtnG["Button (id: contact_g1_open) — functionCall: openUrl('app://com.example.chatapp/chat/g1') -> Text('Open chat')"]

    Surface --> Root
    Root --> Title
    Root --> Card1
    Root --> Dots
    Root --> CardG

    Card1 --> Row1
    Row1 --> Icon1
    Row1 --> Col1
    Row1 --> Btn1
    Col1 --> Name1
    Col1 --> Sub1
    Btn1 --> Lbl1

    CardG --> RowG
    RowG --> IconG
    RowG --> ColG
    RowG --> BtnG
```

---

## 4. Per-Turn Logcat Metrics & A2UI Payload Breakdown

### 4.1 Interactions API Turn Summary (`GeminiProvider`, PID `3190`)

| Turn | Timestamp Window (KST) | API Latency | Req / Resp Size | Interaction ID (`v1_ChdienN2YTZQVEdyNjUwLWtQOC1tSDhBdx...`) | Tokens (`in` / `cached` / `thought` / `out` / `total`) | Action / Step Summary |
| :---: | :--- | :---: | :---: | :--- | :---: | :--- |
| **1** | `12:58:39.115` → `12:58:43.499` | `4.38s` | `2,561 B` / `1,203 B` | `...IXYnpzdmE2UFRHcjY1MC1rUDgtbUg4QXc` | `615` / `0` / `39` / `22` / **`676`** | `thought` + `function_call`: `expand_app({"package_name": "com.example.chatapp"})` (`call_6156942912555851203`) |
| **2** | `12:58:44.183` → `12:58:48.295` | `4.11s` | `7,949 B` / `1,194 B` | `...IXZERzdmE0WGdNWVNzMWU4UHRmeXM0UWs` | `1,962` / `0` / `32` / `24` / **`2,018`** | `thought` + `function_call`: `..._BaseChatAppFunctionService_listContacts({})` (`call_10910599957349252820`) |
| **3** | `12:58:49.096` → `12:58:53.442` | `4.35s` | `4,291 B` / `1,506 B` | `...IXZVRzdmE2TDVLb2ExMWU4UHJ0WGJ1UWc` | `2,363` / `0` / `76` / `29` / **`2,468`** | `thought` + `model_output`: *"Here is the list of your ChatApp contacts and groups shown above. Let me know if you'd like to message or call someone!"* |

- **Total End-to-End Wall Time**: **`14.33s`** (`12.84s` across 3 Gemini HTTP calls + `0.68s` local `expand_app` metadata resolution + `0.80s` `com.example.chatapp` process cold-start, Binder IPC, and A2UI extraction).

### 4.2 `listContacts` Dual Return Payload (`ContactList` Data + A2UI v0.9 Surface)

`com.example.chatapp.appfunctions.BaseChatAppFunctionService#listContacts` returned an `AppFunctionResourceContainer` (`ContactList`) containing:
1. **Structured `contacts` Array** (forwarded to Gemini in Turn 3 so follow-up turns know every `endpointValue`):
   - **7 `INDIVIDUAL` contacts**: `Alice Smith` (`1`, `alice@example.com`), `Bob Johnson` (`2`, `bob@example.com`), `Charlie Brown` (`3`, `charlie@example.com`), `David Wilson` (`4`, `david@example.com`), `Eve Davis` (`5`, `eve@example.com`), `Frank Miller` (`6`, `frank@example.com`), `Bob Johnson` (`7`, `bob2@example.com`).
   - **2 `GROUP` contacts**: `Work Friends` (`g1`), `Family` (`g2`).
2. **Renderable `application/a2ui+json` Resource** (`8,088` bytes, extracted into `MessageEntity.attachments` and redacted from Turn 3 LLM input):
   - **Message 0 (`createSurface`)**: `version: "v0.9"`, `surfaceId: "contacts_ce5cecac-9c2e-4067-9eea-e7a07e14dd3d"`, `catalogId: "https://a2ui.org/specification/v0_9/catalogs/basic/catalog.json"`.
   - **Message 1 (`updateComponents`)**: **74 components** rooted at `Column("root")` with `Text("Contacts", variant="h4")` and 9 Material 3 `Card` rows (`contact_1`..`contact_7`, `contact_g1`, `contact_g2`), each containing an `accountCircle` `Icon`, display name + email/member-list `Column`, and an `"Open chat"` `Button` bound to `openUrl("app://com.example.chatapp/chat/<endpointValue>")`.

---

## 5. Key Architectural Observations from Logcat

| Aspect | Observed Behavior in Logcat & Database | Source Reference |
| :--- | :--- | :--- |
| **Inline `@chatapp` vs. Autocomplete Chip Scoping** | Typing `@chatapp` lowercase was styled bold in the text field via case-insensitive `InlineAppScopingVisualTransformation`, but because the `@ChatApp` popup item was not tapped, `selectedAppPackageName` remained `null` (`targetPackageName = null` in Room). | [`AgentDemoScreen.kt`](src/com/peyo/agent/ui/screens/agentdemo/AgentDemoScreen.kt), [`AgentOrchestrator.kt`](src/com/peyo/agent/domain/AgentOrchestrator.kt) |
| **1-Step Client-Side `tool_search` (`expand_app`)** | Instead of legacy 2-step progressive disclosure (`expand_tool_description` → `expand_function_declarations`, 4 turns total), `gemini-4-helium` used Gemini's client-side `tool_search` (`expand_app`) to load instructions + all 10 `ChatApp` function schemas in **one** discovery turn, completing the entire flow in **3 API turns (`14.33s`)**. | [`AgentOrchestrator.kt`](src/com/peyo/agent/domain/AgentOrchestrator.kt), [`ToolDiscoveryTools.kt`](src/com/peyo/agent/data/ToolDiscoveryTools.kt), [`GeminiProviderImpl.kt`](src/com/peyo/agent/data/GeminiProviderImpl.kt) |
| **Omission of `tool_choice: "validated"` with `tool_search`** | All 3 `Gemini Request` payloads omitted `generation_config.tool_choice = "validated"`. As documented in `GeminiProviderImpl`, validated mode only permits calling upfront-declared `tools`, whereas `listContacts` was dynamically injected inside Turn 2's `function_result` array and remained server-retained in Turn 3 without expanding the top-level `tools` array (`4` tools). | [`GeminiProviderImpl.kt`](src/com/peyo/agent/data/GeminiProviderImpl.kt) |
| **Instruction-Guided `listContacts` vs. `searchContacts`** | `expand_app` delivered ChatApp's operational rule (*"Query string passed to 'searchContacts' must not be empty or blank"*) alongside `listContacts` (*"List all contacts and chat groups"*), enabling `gemini-4-helium` to call `listContacts({})` directly with zero argument errors. | [`ToolDiscoveryTools.kt`](src/com/peyo/agent/data/ToolDiscoveryTools.kt) |
| **Target Process Cold-Start & Freeze Lifecycle** | `AppFunctionManager.executeAppFunction` triggered `ActivityManager` to cold-start `PID 4621` (`com.example.chatapp/u0a92`) at `12:58:48.470` (`target_sdk_version=37` with `com.android.extensions.appfunctions.jar`). Cold-start + execution completed in `~626ms` (`12:58:48.470` → `12:58:49.096`), and `ActivityManager` froze idle `PID 4621` 10 seconds later at `12:58:59.079`. | [`ExecuteAppFunctionUseCase.kt`](src/com/peyo/agent/domain/appfunction/ExecuteAppFunctionUseCase.kt) |
| **A2UI Extraction & `SHOWN_TO_USER` Token Savings** | `ExtractA2uiResourcesUseCase` intercepted the `8,088B` `application/a2ui+json` resource, saved it to `MessageEntity.attachments` for `A2uiSurfacesStateHolder` to render as interactive Material 3 cards, and replaced `content` in `resultForModel` with `SHOWN_TO_USER`—saving ~2,000+ input tokens on Turn 3 (`2,363` input tokens total) and preventing duplicate text enumeration while preserving `contacts` (`endpointValue`s `1`..`7`, `g1`, `g2`) in model context for follow-up calls/messages. | [`ExtractA2uiResourcesUseCase.kt`](src/com/peyo/agent/domain/appfunction/ExtractA2uiResourcesUseCase.kt), [`A2uiSurfacesStateHolder.kt`](src/com/peyo/agent/ui/a2ui/A2uiSurfacesStateHolder.kt), [`A2uiSurfaces.kt`](src/com/peyo/agent/ui/a2ui/A2uiSurfaces.kt) |
