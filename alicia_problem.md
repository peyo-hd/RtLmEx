# Root-Cause Analysis: Why `"call alice"` Searches `"alicia"` on `QnnProvider` (`Gemma 4 E2B`)

## Summary

When entering `"@ChatApp call alice"` with the on-device Qualcomm QNN NPU model (`gemma-4-E2B-it_qualcomm_sm8750.litertlm`), the `"alice"` → `"alicia"` substitution does **not** happen in the Android UI, `@ChatApp` inline app scoping, `AgentOrchestrator`, or `ChatApp`'s `AppFunction` metadata. It occurs **during token decoding inside the LiteRT-LM NPU engine** due to four compounding factors:

1. **SentencePiece token-boundary shift (`▁alice` → `<|"|>alice`) and subword continuation trap (`alic` + `ia`)**
2. **Missing `SamplerConfig` in `ConversationConfig` (stochastic default sampling instead of greedy `temperature = 0.0`)**
3. **Coarse NPU output-logit quantization (`scale = 0.233377`, `zero_point = -1`) on a 2B model**
4. **Gemma 4 thinking mode (`<|think|>`) left disabled (`0` thought tokens generated)**

---

## 1. Evidence from Logcat & Device Inspection

### 1.1 Exact User Text Reaches `QnnProviderImpl` Unmodified
In [`QnnProviderImpl.kt`](src/com/peyo/agent/data/QnnProviderImpl.kt), `QNN Request` at `15:44:34.492` confirms the prompt passed into `conversation.sendMessage(Message.user(input.text))` contained `"@ChatApp call alice"` verbatim:

```json
{
  "model": "gemma-4-E2B-it_qualcomm_sm8750.litertlm",
  "reused_conversation": false,
  "messages": [
    {
      "role": "system",
      "content": "You are an AI assistant running on Android. Today's date is 2026-11-29..."
    },
    {
      "role": "user",
      "content": "@ChatApp call alice"
    }
  ]
}
```

Scanning `com.example.chatapp`'s installed APK on the device also confirms `"alicia"` does not appear anywhere in `ChatApp` strings or `AppFunction` descriptions.

### 1.2 LiteRT-LM Returns `"alicia"` (and `"com.example.chpp"` on the Next Turn)
`1.50s` later (`15:44:35.994`), `QNN Response` logged the decoded tool call from LiteRT-LM:

```json
{
  "message": {
    "role": "model",
    "tool_calls": [
      {
        "function": {
          "name": "com_example_chatapp_appfunctions_BaseChatAppFunctionService_searchContacts",
          "arguments": {
            "query": "alicia",
            "contactType": "INDIVIDUAL"
          }
        }
      }
    ]
  }
}
```

On the very next turn (`15:44:55.920`), the **same class of subword corruption** occurred on another string literal: `"com.example.chatapp"` in the prompt was decoded as `"com.example.chpp"`.

---

## 2. Detailed Technical Root Causes

### Cause A — SentencePiece Token-Boundary Shift (`▁alice` ≠ `alice`) & Subword Trap (`alic` + `ia`)

1. **Prompt token has a leading space (`▁alice`)**: In `"@ChatApp call alice"`, `" alice"` is tokenized by SentencePiece as a single token with a leading space marker: **`▁alice`** (`\xe2\x96\x81alice`).
2. **Tool-call string literal has no leading space (`alice`)**: Extracting the embedded Jinja template from `/data/local/tmp/gemma-4-E2B-it_qualcomm_sm8750.litertlm` (`LlmMetadataProto`, section 10) shows Gemma 4 formats string arguments immediately after `<|"|>` with **no leading space**:
   ```text
   <|tool_call>call:com_example_chatapp_appfunctions_BaseChatAppFunctionService_searchContacts{contactType:<|"|>INDIVIDUAL<|"|>,query:<|"|>alice<|"|>}<tool_call|>
   ```
   Because `▁alice` and `alice` are distinct token IDs, the model cannot copy the prompt token ID directly—it must map `▁alice` to the spaceless token `alice` right after `<|"|>`.
3. **Vocabulary inspection (`SP_Tokenizer`, section 11) explains why `alic` completes to `"alicia"`**:
   | Piece in `SP_Tokenizer` | Present as Single Token? |
   | :--- | :--- |
   | `▁alice` | Yes |
   | `alice` | Yes |
   | `alic` | Yes |
   | `ia` | Yes |
   | `alicia` (lowercase, no leading space) | **No** |

   In SentencePiece training corpora, `"alice"` is always encoded as the single whole token `alice`, never split into `alic` + `e`. Consequently, **if the prefix subword `alic` is chosen instead of `alice` after `<|"|>`, the conditional next-token distribution overwhelmingly favors `ia` over `e`**, producing `alic` + `ia` = `"alicia"`.

---

### Cause B — Missing `SamplerConfig` in `ConversationConfig` (Non-Greedy Sampling)

In [`QnnProviderImpl.kt`](src/com/peyo/agent/data/QnnProviderImpl.kt) (and [`EdgeProviderImpl.kt`](src/com/peyo/agent/data/EdgeProviderImpl.kt)), `createConversationWithTools()` constructs `ConversationConfig` without a `SamplerConfig`:

```kotlin
val config =
    ConversationConfig(
        systemInstruction = Contents.of(systemInstruction),
        initialMessages = priorMessages,
        tools = toolProviders,
        automaticToolCalling = false,
        // samplerConfig defaults to null -> stochastic sampling (temperature > 0, topK, topP)
    )
```

Inspecting `com.google.ai.edge.litertlm.ConversationConfig` (`litertlm-android:0.13.1`) confirms `samplerConfig` defaults to `null`, leaving the runtime on stochastic sampling rather than deterministic greedy decoding (`temperature = 0.0`, `topK = 1`). Furthermore, the NPU backend enables `enable_neon_for_npu_greedy_sampling: true` specifically for greedy (`topK = 1`) execution, which is bypassed under stochastic sampling. When generating exact identifiers (`query`, `package_name`, `endpointValue`), non-zero temperature allows slightly lower-logit subword prefixes like `alic` to be sampled over `alice`.

---

### Cause C — Coarse NPU Logit Quantization (`scale = 0.233377`)

Native LiteRT-LM logs (`I native`) captured during engine initialization show:

```text
llm_litert_npu_compiled_model_executor.cc:3012] Logits quantization params from 'decode' signature: scale=0.233377 zero_point=-1
```

The Qualcomm `sm8750` NPU compiled decode signature outputs quantized integer logits with a quantization step of **`0.233377` logit units**. Candidate tokens whose true floating-point logits differ by less than ~`0.23` collapse into identical or adjacent integer steps, amplifying copy/spelling drift (`alice` → `alic` + `ia`, `chatapp` → `ch` + `pp`) on an effective-2B (`E2B`) quantized model.

---

### Cause D — Gemma 4 Thinking Mode (`<|think|>`) Disabled

The Jinja prompt template embedded in `gemma-4-E2B-it_qualcomm_sm8750.litertlm` only injects the `<|think|>` token when `enable_thinking` is supplied in `ConversationConfig.extraContext`:

```jinja
{#- Inject Thinking token at the very top of the FIRST system turn -#}
{%- if enable_thinking is defined and enable_thinking -%}
    {{- '<|think|>' -}}
{%- endif -%}
```

Because `extraContext` defaults to `emptyMap()` (and `ExperimentalFlags.enableConversationConstrainedDecoding = true` constrains decoding from the start of the turn), `QNN Response` produced **`0` thought tokens** prior to emitting the tool call—giving the 2B model no reasoning scratchpad before predicting tool arguments.

---

## 3. Recommended Mitigations

1. **Enforce Greedy Decoding (`temperature = 0.0`, `topK = 1`) for On-Device Tool Calling** in [`QnnProviderImpl.kt`](src/com/peyo/agent/data/QnnProviderImpl.kt) and [`EdgeProviderImpl.kt`](src/com/peyo/agent/data/EdgeProviderImpl.kt):
   ```kotlin
   import com.google.ai.edge.litertlm.SamplerConfig

   val config =
       ConversationConfig(
           systemInstruction = Contents.of(systemInstruction),
           initialMessages = priorMessages,
           tools = toolProviders,
           samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0),
           automaticToolCalling = false,
       )
   ```
   This eliminates random subword sampling (`alic` over `alice`) and activates the NPU's fast `enable_neon_for_npu_greedy_sampling` path.

2. **Add Explicit Exact-Copy Instruction to System Prompt** in `QnnProviderImpl.getSystemInstruction()`:
   Remind the 2B model to copy entity names, contact queries, and package names character-for-character from the user's message and tool descriptions without altering spelling.
