package com.peyo.rtlmex

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import java.io.File

object LiteRTLmManager {
    private var engine: Engine? = null
    private var conversation: Conversation? = null

    private val messagesState = androidx.compose.runtime.mutableStateOf<List<Message>>(emptyList())
    val messages: List<Message>
        get() = messagesState.value

    fun addMessage(message: Message) {
        messagesState.value = messagesState.value + message
    }

    fun updateLastMessage(updated: Message) {
        val list = messagesState.value.toMutableList()
        if (list.isNotEmpty()) {
            list[list.lastIndex] = updated
            messagesState.value = list
        }
    }

    fun clearMessages() {
        messagesState.value = emptyList()
    }

    var isInitialized = false
        private set
    var activeBackend = "None"
        private set

    fun getEngine(): Engine? = engine
    fun getConversation(): Conversation? = conversation

    fun initialize(context: Context, modelFile: File) {
        if (engine != null) return // Already initialized

        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        Log.i("LiteRTLmManager", "Initializing engine with model at ${modelFile.absolutePath},nativeLibDir=$nativeLibDir")

            try {
                val config = EngineConfig(
                    modelPath = modelFile.absolutePath,
                    backend = Backend.NPU(nativeLibraryDir = nativeLibDir)
                )
                val newEngine = Engine(config)
                newEngine.initialize()
                engine = newEngine
                conversation = newEngine.createConversation()
                activeBackend = "Qualcomm NPU"
                isInitialized = true
                Log.i("LiteRTLmManager", "Engine successfully initialized with Qualcomm NPU backend.")
                return
            } catch (e: Exception) {
                Log.w("LiteRTLmManager", "Failed to initialize NPU backend: ${e.message}. Falling back to CPU.", e)
            }
    }

    fun resetConversation() {
        val oldConv = conversation
        conversation = engine?.createConversation()
        if (oldConv != null) {
            Thread {
                try {
                    Thread.sleep(3000)
                    oldConv.close()
                    Log.i("LiteRTLmManager", "Old conversation closed safely after delay.")
                } catch (e: Exception) {
                    Log.w("LiteRTLmManager", "Failed to close old conversation: ${e.message}")
                }
            }.start()
        }
    }

    fun close() {
        conversation?.close()
        conversation = null
        engine?.close()
        engine = null
        isInitialized = false
        activeBackend = "None"
    }
}
