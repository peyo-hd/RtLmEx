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
package com.peyo.agent.ui.screens.agentdemo

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer as AndroidSpeechRecognizer
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.Locale

class AgentSpeechRecognizer(
    private val context: Context,
    private val onResultsCallback: (String) -> Unit,
) {
    private var speechRecognizer: AndroidSpeechRecognizer? = null

    var isListening by mutableStateOf(value = false)
        private set

    private fun getOrCreateRecognizer(): AndroidSpeechRecognizer {
        return speechRecognizer
            ?: AndroidSpeechRecognizer.createSpeechRecognizer(context).also {
                speechRecognizer = it
            }
    }

    @SuppressLint("MissingPermission")
    fun startListening() {
        val hasPermission =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        if (!hasPermission) {
            Log.w(TAG, "RECORD_AUDIO permission not granted")
            return
        }

        Log.i(TAG, "startListening()")

        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val recognizer = getOrCreateRecognizer()
        recognizer.cancel()
        recognizer.setRecognitionListener(
            object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    Log.i(TAG, "onReadyForSpeech")
                    isListening = true
                }

                override fun onBeginningOfSpeech() {
                    Log.i(TAG, "onBeginningOfSpeech")
                }

                override fun onRmsChanged(rmsdB: Float) {}

                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    Log.i(TAG, "onEndOfSpeech")
                    isListening = false
                }

                override fun onError(error: Int) {
                    Log.e(TAG, "onError: $error")
                    isListening = false
                }

                override fun onResults(results: Bundle?) {
                    Log.i(TAG, "onResults")
                    isListening = false
                    val matches =
                        results?.getStringArrayList(AndroidSpeechRecognizer.RESULTS_RECOGNITION)
                    if (matches != null) {
                        for (match in matches) {
                            Log.i(TAG, "recognized: $match")
                        }
                        if (matches.isNotEmpty()) {
                            onResultsCallback(matches[0])
                        }
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    //Log.v(TAG, "onPartialResults")
                }

                override fun onEvent(eventType: Int, params: Bundle?) {
                    Log.i(TAG, "onEvent: $eventType")
                }
            },
        )

        val language = Locale.getDefault().toLanguageTag()
        val intent =
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, language)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
        Log.i(TAG, "startListening with language: $language")
        isListening = true
        recognizer.startListening(intent)
    }
    fun cancel() {
        isListening = false
        speechRecognizer?.cancel()
    }

    fun destroy() {
        isListening = false
        speechRecognizer?.destroy()
        speechRecognizer = null
    }

    companion object {
        private const val TAG = "AgentSpeechRecognizer"
    }
}

@Composable
fun speechRecognizer(onResults: (String) -> Unit): AgentSpeechRecognizer {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnResults by rememberUpdatedState(onResults)

    val recognizer =
        remember(context) {
            AgentSpeechRecognizer(context = context) { text ->
                currentOnResults(text)
            }
        }

    DisposableEffect(lifecycleOwner, recognizer) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                recognizer.cancel()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            recognizer.destroy()
        }
    }

    return recognizer
}
