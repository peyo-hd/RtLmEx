package com.peyo.rtlmex

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.peyo.rtlmex.ui.theme.RtLmExTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class Message(
    val sender: String, // "User:" or "Model:"
    val content: String
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            RtLmExTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    ChatScreen()
                }
            }
        }
    }
}

@Composable
fun ChatScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // Use messages from the manager to keep UI in sync with backend
    val messages = LiteRTLmManager.messages
    var textInput by remember { mutableStateOf("") }
    var isGenerating by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    // Helper to copy asset to file (required by LiteRT engine)
    suspend fun copyAssetToFile(assetName: String): java.io.File = withContext(Dispatchers.IO) {
        val file = java.io.File(context.filesDir, assetName)
        if (!file.exists()) {
            context.assets.open(assetName).use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
        }
        file
    }

    // Trigger initialization on launch
    LaunchedEffect(Unit) {
        if (!LiteRTLmManager.isInitialized) {
            try {
                val modelFile = copyAssetToFile("Gemma3-1B-IT_q4_ekv1280_sm8750.litertlm")
                withContext(Dispatchers.IO) {
                    LiteRTLmManager.initialize(context, modelFile)
                }
            } catch (e: Exception) {
                Log.e("Chat", "Initialization Error", e)
            }
        }
    }

    // Automatically scroll to the last item
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.size - 1)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding()
            .imePadding()
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            items(messages) { message ->
                MessageItem(message)
            }
        }

        // Bottom text input bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextField(
                value = textInput,
                onValueChange = { textInput = it },
                placeholder = { 
                    Text(
                        text = "Message",
                        fontSize = 16.sp
                    ) 
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = {
                    if (textInput.isNotBlank()) {
                        LiteRTLmManager.addMessage(Message("User:", textInput.trim()))
                        textInput = ""
                    }
                }),
                singleLine = true
            )

            IconButton(
                onClick = {
                    if (textInput.isNotBlank()) {
                        val prompt = textInput
                        textInput = ""
                        sendMessage(prompt, scope, { isGenerating = it })
                    }
                }
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Send,
                    contentDescription = "Send Message",
                    modifier = Modifier.size(28.dp)
                )
            }
        }
    }
}

private fun sendMessage(
    prompt: String,
    scope: CoroutineScope,
    onGeneratingChange: (Boolean) -> Unit
) {
    if (prompt.isBlank()) return

    onGeneratingChange(true)
    LiteRTLmManager.addMessage(Message("User:", prompt.trim()))
    LiteRTLmManager.addMessage(Message("Model:", "...")) // Placeholder for response

    scope.launch {
        try {
            val conversation = LiteRTLmManager.getConversation()
            val response = withContext(Dispatchers.IO) {
                conversation?.sendMessage(prompt.trim())
            }
            val responseText = response?.contents?.toString() ?: "No response"
            LiteRTLmManager.updateLastMessage(Message("Model:", responseText))
        } catch (e: Exception) {
            Log.e("Chat", "Model Error", e)
            LiteRTLmManager.updateLastMessage(Message("Model:", "Error: ${e.message}"))
        } finally {
            onGeneratingChange(false)
        }
    }
}

@Composable
fun MessageItem(message: Message) {
    val isUser = message.sender == "User:"
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        Text(text = message.sender)
        Text(text = message.content)
    }
}

