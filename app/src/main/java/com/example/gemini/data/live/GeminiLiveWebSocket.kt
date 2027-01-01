package com.example.gemini.data.live

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class GeminiLiveWebSocket(
    private val apiKey: String,
    private val model: String,
    @Volatile var voiceName: String,
    private val systemPrompt: String,
    private val listener: Listener,
    private val languageCode: String = "auto",
    private val vadSensitivityProvider: () -> Triple<Float, Boolean, VoiceConfig.NoiseFilterStrength> = {
        Triple(0.72f, true, VoiceConfig.NoiseFilterStrength.NORMAL)
    }
) {
    data class ToolCallItem(
        val id: String,
        val name: String,
        val args: JSONObject
    )

    interface Listener {
        fun onConnectionStateChanged(status: String)
        fun onAudioDataReceived(pcmData: ByteArray)
        fun onAssistantTextReceived(textChunk: String)
        fun onUserTextReceived(textChunk: String)
        fun onInterrupted()
        fun onTurnCompleted()
        fun onError(message: String, isFatal: Boolean = false, errorCode: String? = null)
        fun onToolCall(callId: String, name: String, args: JSONObject)
        fun onToolCallsBatch(calls: List<ToolCallItem>) {
            for (c in calls) {
                onToolCall(c.id, c.name, c.args)
            }
        }
    }

    companion object {
        private const val TAG = "GeminiLiveWebSocket"
        private val sharedClient = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .connectTimeout(8, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .pingInterval(25, TimeUnit.SECONDS)
            .build()
    }

    private val client = sharedClient

    private var activeModel: String = when (model) {
        GeminiConstants.MODEL_3_8_LIVE -> GeminiConstants.MODEL_3_8_LIVE
        GeminiConstants.MODEL_3_1_FLASH -> GeminiConstants.MODEL_3_1_FLASH
        else -> if (model.isNotBlank()) model else GeminiConstants.DEFAULT_MODEL
    }

    private var webSocket: WebSocket? = null
    private val isConnected = AtomicBoolean(false)
    private val isSetupComplete = AtomicBoolean(false)
    private val isManuallyStopped = AtomicBoolean(false)
    private var coroutineScope: CoroutineScope? = null

    private var sessionRenewalJob: Job? = null
    private var reconnectJob: Job? = null
    private val isConnectingSocket = AtomicBoolean(false)
    private val wsQueueDropThresholdBytes = 1_500_000L
    @Volatile private var setupCompatTier: Int = 0
    @Volatile private var modelFallbackAttempted: Boolean = false
    @Volatile private var consecutiveReconnects: Int = 0
    private val hasCompletedInitialSetup = AtomicBoolean(false)
    @Volatile private var pendingVoiceSwitchDirective: String? = null
    private val cachedToolDeclarationsJson: String by lazy { buildToolDeclarations().toString() }
    @Volatile private var sessionResumeHandle: String? = null
    @Volatile private var goAwayRequested: Boolean = false
    private val sendLock = Any()
    var promptProvider: (() -> String)? = null
    var reconnectContextProvider: (() -> String?)? = null
    @Volatile var onMediaFrameSent: ((forceImmediate: Boolean) -> Unit)? = null

    fun isSessionReady(): Boolean = isConnected.get() && isSetupComplete.get()
    // Local owner-privacy gate is authoritative: Gemini automatic server VAD must never
    // receive audio or decide activity boundaries in any compatibility tier.
    fun isManualActivityControlActive(): Boolean = true
    fun getSessionResumeHandle(): String? = sessionResumeHandle

    fun switchVoiceAndReconnect(newVoice: String, postSwitchDirective: String? = null) {
        val cleaned = newVoice.trim()
        if (cleaned.isBlank()) return
        voiceName = cleaned
        if (!postSwitchDirective.isNullOrBlank()) {
            pendingVoiceSwitchDirective = postSwitchDirective
        }
        reconnectJob?.cancel()
        reconnectJob = null
        consecutiveReconnects = 0
        isConnected.set(false)
        isSetupComplete.set(false)
        isConnectingSocket.set(false)
        val oldSocket = webSocket
        webSocket = null
        runCatching { oldSocket?.close(1000, "Voice switch to $cleaned") }
        Log.i(TAG, "Dynamic voice switch initiated -> voice=$cleaned (preserving active session)")
        if (!isManuallyStopped.get()) {
            initiateConnection()
        }
    }

    private fun sendSerialized(payload: String, targetSocket: WebSocket? = webSocket): Boolean {
        if (targetSocket == null) return false
        return synchronized(sendLock) {
            try {
                targetSocket.send(payload)
            } catch (e: Exception) {
                Log.w(TAG, "sendSerialized failed: ${e.message}")
                false
            }
        }
    }

    fun connect(scope: CoroutineScope) {
        coroutineScope = scope
        reconnectJob?.cancel()
        reconnectJob = null
        hasCompletedInitialSetup.set(false)
        setupCompatTier = 0
        modelFallbackAttempted = false
        consecutiveReconnects = 0
        isConnectingSocket.set(false)
        isManuallyStopped.set(false)
        sessionResumeHandle = null
        goAwayRequested = false
        initiateConnection()
    }

    fun ensureConnectedIfNeeded(scope: CoroutineScope?) {
        if (isManuallyStopped.get() || isConnected.get() || isConnectingSocket.get()) return
        if (scope != null) coroutineScope = scope
        // Do not wipe exponential backoff when repeated pre-setup reconnects are already failing.
        if (reconnectJob?.isActive == true && consecutiveReconnects >= 2) return
        reconnectJob?.cancel()
        reconnectJob = null
        if (hasCompletedInitialSetup.get() && consecutiveReconnects < 2) {
            consecutiveReconnects = 0
        }
        Log.i(TAG, "WebSocket disconnected while session active; reconnecting (attempt=${consecutiveReconnects + 1})...")
        initiateConnection()
    }

    private fun initiateConnection() {
        if (isManuallyStopped.get()) return
        if (apiKey.isBlank()) {
            isConnectingSocket.set(false)
            Log.e(TAG, "Gemini API Key is empty. Aborting connection.")
            listener.onError("Gemini API Key is missing. Please configure it in Settings.", isFatal = true, errorCode = "API_KEY_MISSING")
            listener.onConnectionStateChanged("OFFLINE")
            return
        }
        if (isConnected.get()) return
        if (!isConnectingSocket.compareAndSet(false, true)) return

        listener.onConnectionStateChanged("CONNECTING...")

        try {
            val url = "${GeminiConstants.WS_BASE_URL}?key=$apiKey"
            val request = Request.Builder()
                .url(url)
                .build()

            webSocket = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (this@GeminiLiveWebSocket.webSocket !== webSocket) return
                    Log.i(TAG, "WebSocket connected to Gemini Live. Sending BidiSetup (voice=$voiceName, tier=$setupCompatTier)...")
                    isConnectingSocket.set(false)
                    // Keep consecutiveReconnects until setupComplete arrives; resetting here caused an
                    // infinite ~3.5s reconnect storm whenever the server closed right after BidiSetup.
                    reconnectJob?.cancel()
                    reconnectJob = null
                    isConnected.set(true)
                    isSetupComplete.set(false)
                    goAwayRequested = false
                    listener.onConnectionStateChanged("CONFIGURING...")
                    sendSetupMessage(webSocket)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (this@GeminiLiveWebSocket.webSocket !== webSocket) return
                    handleIncomingMessage(text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (this@GeminiLiveWebSocket.webSocket !== webSocket) return
                    handleIncomingMessage(bytes.utf8())
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    Log.d(TAG, "WebSocket closing: $code / $reason")
                    // Preserve the server's close code/reason instead of masking everything as 1000/null.
                    val safeCode = if (code in 1000..4999 && code != 1005 && code != 1006 && code != 1015) code else 1000
                    val safeReason = reason.take(120).ifBlank { null }
                    runCatching { webSocket.close(safeCode, safeReason) }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (this@GeminiLiveWebSocket.webSocket !== webSocket) return
                    Log.w(TAG, "WebSocket closed: code=$code reason=$reason tier=$setupCompatTier attempt=${consecutiveReconnects + 1}")
                    VoiceDiagnostics.logVoice('W', "ws_closed code=$code reason=${reason.take(120)} tier=$setupCompatTier")
                    isConnectingSocket.set(false)
                    isConnected.set(false)
                    isSetupComplete.set(false)
                    stopTimers()

                    val isApiKeyError = reason.contains("API_KEY_INVALID", ignoreCase = true) ||
                                       reason.contains("API key not valid", ignoreCase = true) ||
                                       reason.contains("API key", ignoreCase = true) ||
                                       reason.contains("key invalid", ignoreCase = true)
                    if (isApiKeyError) {
                        Log.e(TAG, "Gemini rejected session due to invalid API key (code=$code, reason=$reason)")
                        listener.onError("Invalid API Key: Google rejected the key. Please verify your Gemini API key in Settings.", isFatal = true, errorCode = "API_KEY_INVALID")
                        listener.onConnectionStateChanged("ERROR • INVALID KEY")
                        return
                    }

                    val isQuotaError = reason.contains("RESOURCE_EXHAUSTED", ignoreCase = true) ||
                                       reason.contains("quota", ignoreCase = true)
                    if (isQuotaError) {
                        Log.w(TAG, "Gemini rate-limited (code=$code, reason=$reason). Retrying in cooldown...")
                        listener.onConnectionStateChanged("COOLDOWN • RETRYING")
                        scheduleReconnect()
                        return
                    }

                    if (code == 1007 || code == 1008) {
                        // Setup/protocol rejection: a resumed handle may be expired; force a fresh session.
                        if (sessionResumeHandle != null) {
                            VoiceDiagnostics.logVoice('W', "ws_resume_handle_cleared code=$code reason=${reason.take(80)}")
                            sessionResumeHandle = null
                        }
                        val isModelError = reason.contains("BidiGenerateContent", ignoreCase = true) ||
                                           reason.contains("not found", ignoreCase = true) ||
                                           reason.contains("not supported", ignoreCase = true)
                        if (isModelError && !modelFallbackAttempted) {
                            val fallbackModel = if (activeModel != GeminiConstants.MODEL_3_8_LIVE) {
                                GeminiConstants.MODEL_3_8_LIVE
                            } else {
                                GeminiConstants.MODEL_3_1_FLASH
                            }
                            if (fallbackModel != activeModel) {
                                modelFallbackAttempted = true
                                Log.w(TAG, "Model $activeModel rejected ($code: $reason). Falling back to $fallbackModel")
                                VoiceDiagnostics.logVoice('W', "ws_model_fallback code=$code from=$activeModel to=$fallbackModel reason=${reason.take(120)}")
                                activeModel = fallbackModel
                                listener.onConnectionStateChanged(reconnectStatusLabel(code))
                                scheduleReconnect()
                                return
                            }
                        }
                        if (setupCompatTier < 3 && !isApiKeyError) {
                            setupCompatTier++
                            Log.w(TAG, "Closed with $code ($reason); degrading to setupCompatTier=$setupCompatTier and reconnecting.")
                            VoiceDiagnostics.logVoice('W', "ws_tier_degrade code=$code nextTier=$setupCompatTier reason=${reason.take(120)}")
                            listener.onConnectionStateChanged(reconnectStatusLabel(code))
                            scheduleReconnect()
                            return
                        }
                        if (!isManuallyStopped.get()) {
                            Log.w(TAG, "Gemini setup $code ($reason); retrying connection...")
                            listener.onConnectionStateChanged(reconnectStatusLabel(code))
                            scheduleReconnect()
                        } else {
                            listener.onConnectionStateChanged("OFFLINE")
                        }
                    } else if (!isManuallyStopped.get()) {
                        listener.onConnectionStateChanged(reconnectStatusLabel(code))
                        scheduleReconnect()
                    } else {
                        listener.onConnectionStateChanged("OFFLINE")
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (this@GeminiLiveWebSocket.webSocket !== webSocket) return
                    val code = response?.code ?: 0
                    val responseBody = try { response?.body?.string() } catch (_: Exception) { null }
                    val errorMsg = t.message ?: "WebSocket connection failure"
                    Log.e(TAG, "WebSocket failure: code=$code, errorMsg=$errorMsg, body=$responseBody", t)
                    isConnectingSocket.set(false)
                    isConnected.set(false)
                    isSetupComplete.set(false)
                    stopTimers()

                    val isApiKeyError = code == 400 || code == 401 || code == 403 ||
                            errorMsg.contains("400") || errorMsg.contains("403") || errorMsg.contains("401") ||
                            errorMsg.contains("API_KEY_INVALID", ignoreCase = true) ||
                            errorMsg.contains("API key not valid", ignoreCase = true) ||
                            (responseBody?.contains("API_KEY_INVALID", ignoreCase = true) == true) ||
                            (responseBody?.contains("API key not valid", ignoreCase = true) == true)

                    val isQuotaError = code == 429 ||
                            errorMsg.contains("429") ||
                            errorMsg.contains("RESOURCE_EXHAUSTED", ignoreCase = true) ||
                            errorMsg.contains("quota", ignoreCase = true) ||
                            (responseBody?.contains("RESOURCE_EXHAUSTED", ignoreCase = true) == true)

                    if (isApiKeyError) {
                        listener.onError("Invalid API Key: Google rejected the key. Please verify your Gemini API key in Settings.", isFatal = true, errorCode = "API_KEY_INVALID")
                        listener.onConnectionStateChanged("ERROR • INVALID KEY")
                        return
                    }

                    if (isQuotaError) {
                        listener.onConnectionStateChanged("COOLDOWN • RETRYING")
                        scheduleReconnect()
                        return
                    }

                    if (!isManuallyStopped.get()) {
                        listener.onError("Connection lost: $errorMsg. Retrying...", isFatal = false, errorCode = "CONNECTION_ERROR")
                        scheduleReconnect()
                    } else {
                        listener.onConnectionStateChanged("OFFLINE")
                    }
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "Error initiating WebSocket: ${e.message}", e)
            isConnectingSocket.set(false)
            if (!isManuallyStopped.get()) {
                listener.onError("Connection issue: ${e.message}. Reconnecting...", isFatal = false, errorCode = "CONNECTION_RETRY")
                listener.onConnectionStateChanged("RECONNECTING...")
                scheduleReconnect()
            } else {
                listener.onConnectionStateChanged("OFFLINE")
            }
        }
    }

    private fun sendSetupMessage(ws: WebSocket) {
        val effectivePrompt = promptProvider?.invoke() ?: systemPrompt
        val tier = setupCompatTier
        // Always resolve to a concrete BCP-47 code: "auto" used to be dropped entirely,
        // letting the Live model drift into Spanish/Italian. Auto now locks to Hindi/Hinglish.
        val effectiveLang = com.example.gemini.data.voice.AgyVoicePreferences.resolveLiveLanguageCode(languageCode)
        val (sensLevel, dynMode, filterStrength) = vadSensitivityProvider()
        val vadStartSensitivity = VoiceSensitivityGate.geminiStartSensitivity(
            sensitivityLevel = sensLevel,
            dynamicMode = dynMode,
            noiseFilterStrength = filterStrength
        )
        val resumeHandle = sessionResumeHandle
        val setup = JSONObject().apply {
            put("setup", JSONObject().apply {
                put("model", activeModel)
                put("system_instruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", effectivePrompt)))
                })
                put("generation_config", JSONObject().apply {
                    put("response_modalities", JSONArray().put("AUDIO"))
                    put("speech_config", JSONObject().apply {
                        // Always send the locked language_code on tier 0 (including auto -> hi-IN).
                        // If a model rejects language_code with 1008, tier 1 drops it while still
                        // preserving manual VAD and context window compression.
                        if (tier == 0 && effectiveLang.isNotBlank()) {
                            put("language_code", effectiveLang)
                        }
                        put("voice_config", JSONObject().apply {
                            put("prebuilt_voice_config", JSONObject().apply {
                                put("voice_name", voiceName)
                            })
                        })
                    })
                    put("temperature", 0.40)
                    if (tier == 0 && !activeModel.contains("3.8")) {
                        // Legacy 2.0/3.1 models benefit from zero thinking budget; 3.8 Live rejects thinking_level/budget if unsupported
                        put("thinking_config", JSONObject().apply {
                            put("thinking_budget", 0)
                        })
                    }
                })
                // Keep transcription enabled across all setup compatibility tiers
                put("input_audio_transcription", JSONObject())
                put("output_audio_transcription", JSONObject())
                // Manual activity only on every tier: the local owner/privacy gate decides when
                // audio starts and ends, and only gate-passed audio ever reaches Gemini.
                put("realtime_input_config", JSONObject().apply {
                    put("automatic_activity_detection", JSONObject().apply {
                        put("disabled", true)
                    })
                })
                put("context_window_compression", JSONObject().apply {
                    put("trigger_tokens", 65536)
                    put("sliding_window", JSONObject().apply {
                        put("target_tokens", 16384)
                    })
                })
                if (!resumeHandle.isNullOrBlank()) {
                    put("session_resumption", JSONObject().apply {
                        put("handle", resumeHandle)
                    })
                    VoiceDiagnostics.logVoice('I', "ws_setup_resume_handle len=${resumeHandle.length}")
                }
                put("tools", JSONArray().put(JSONObject().apply {
                    put("functionDeclarations", JSONArray(cachedToolDeclarationsJson))
                }))
            })
        }
        val json = setup.toString()
        Log.d(TAG, "Sending BidiSetup payload to Gemini Live (compatTier=$tier, manualVad=${tier <= 1}, lang=$effectiveLang)")
        sendSerialized(json, ws)
    }

    private fun buildToolDeclarations(): JSONArray {
        return JSONArray().apply {
            // 0. start_new_chat_task
            put(JSONObject().apply {
                put("name", "start_new_chat_task")
                put("description", "Instructs the app to create ONE dedicated new chat and start a brand-new coding task/website/app build there. Provide the complete request as 'prompt'. STRICT RULE (#9): NEVER call this to answer a Questionnaire/Mode card (like 'Standard mode', 'Agent mode', 'Submit', 'Skip' — ALWAYS use answer_chat_question instead!) and NEVER call it repeatedly for a task that is already running (use check_task_status or send_task_update).")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("prompt", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "The complete task instructions to execute in the new chat.")
                        })
                    })
                    put("required", JSONArray().put("prompt"))
                })
            })

            // 0b. check_task_status
            put(JSONObject().apply {
                put("name", "check_task_status")
                put("description", "Checks the live real-time progress, files created, and localhost server status of active tasks/websites without needing screen share. Call whenever the user asks for status or progress (e.g. 'website kitni ban gayi?', 'status kya hai?', 'kahan tak kaam hua?').")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject())
                })
            })

            // 0c. send_task_update
            put(JSONObject().apply {
                put("name", "send_task_update")
                put("description", "Sends a modification, correction, or new feature to the running website/task (e.g. 'dark mode add karo', 'button color change karo').")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("instruction", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "The exact update or change to apply to the running task.")
                        })
                    })
                    put("required", JSONArray().put("instruction"))
                })
            })

            // 0d. inspect_app_state
            put(JSONObject().apply {
                put("name", "inspect_app_state")
                put("description", "Inspects the whole app: lists active chats, running background tasks, and active localhost web servers.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject())
                })
            })

            // 0e. open_live_chat
            put(JSONObject().apply {
                put("name", "open_live_chat")
                put("description", "Immediately switches to the chat screen displaying the active voice session thread while keeping the live voice call active. Call when user asks 'live chat open karo', 'chat dikhao', 'open live chat', 'hamari chat kholo', 'current chat open karo', or 'live chat dikhao'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject())
                })
            })

            // 0e-2. open_current_voice_chat (backward compatibility)
            put(JSONObject().apply {
                put("name", "open_current_voice_chat")
                put("description", "Opens the active ongoing voice conversation in the chat screen so the user can see the messages. Call when user asks 'hamari chat kholo', 'current chat open karo', or 'chat dikhao'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject())
                })
            })

            // 0f. open_previous_voice_chat
            put(JSONObject().apply {
                put("name", "open_previous_voice_chat")
                put("description", "Opens the previous voice session in the chat screen. Call when user asks 'pichhli chat kholo' or 'previous chat open karo'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject())
                })
            })

            // 0f-2. create_new_chat
            put(JSONObject().apply {
                put("name", "create_new_chat")
                put("description", "Opens a fresh EMPTY chat session inside Aura app with welcome suggestion cards (never sends the command as a prompt or title). Call immediately when user asks 'new chat open karo', 'open new antigravity chat', 'nayi chat shuru karo', 'start a new chat', or 'fresh chat banao'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("agent", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional coding agent for the new empty chat: 'antigravity'/'agy', 'codex', 'opencode', 'dsh', 'zcode', 'claude', or 'api_key'.")
                        })
                    })
                })
            })

            // 0f-3. open_chat_by_name
            put(JSONObject().apply {
                put("name", "open_chat_by_name")
                put("description", "Finds and opens an INTERNAL Aura AI chat, pinned chat, archived chat, old project chat, or conversation inside Aura using exact title, project, time hint ('10 minute pehle', 'kal'), topic hint ('video banane'), or generated-image hint ('cat ki image'). NEVER use this for WhatsApp/Telegram/phone contacts (use send_whatsapp_message(open_only=true) or send_telegram_message(open_only=true) for those). Opens the Aura chat screen visually while keeping Voice Mode running.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("chat_name", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "The chat name, topic, time hint ('10 minute pehle'), media hint ('cat ki image'), or pin reference of the conversation to open.")
                        })
                        put("agent", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional agent filter when user specifies which agent owns the chat (e.g. 'agy', 'antigravity', 'codex', 'opencode', 'zcode', 'dsh', 'claude').")
                        })
                        put("stay_in_voice", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Default false (opens the matching chat screen in front of the user while Voice keeps running). Set true ONLY when user explicitly says stay on Voice Orb screen.")
                        })
                    })
                    put("required", JSONArray().apply { put("chat_name") })
                })
            })

            // 0f-4. open_chat_by_id
            put(JSONObject().apply {
                put("name", "open_chat_by_id")
                put("description", "Opens a conversation visibly on screen by its exact or partial conversation ID while keeping Voice Mode active.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("chat_id", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "The ID of the conversation to open.")
                        })
                        put("stay_in_voice", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Default false (opens chat screen visibly while Voice runs); set true ONLY to stay on Voice Orb screen.")
                        })
                    })
                    put("required", JSONArray().apply { put("chat_id") })
                })
            })

            // 0f-5. list_recent_chats
            put(JSONObject().apply {
                put("name", "list_recent_chats")
                put("description", "Lists recent saved conversations and projects with metadata (ID, title, summary, project path) from Aura's memory database. Call when user asks what chats exist or asks about previous projects.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("query", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional search keyword to filter chat titles or projects.")
                        })
                        put("limit", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Maximum number of chats to return (default 10).")
                        })
                    })
                })
            })

            // 0f-6. send_message_to_chat
            put(JSONObject().apply {
                put("name", "send_message_to_chat")
                put("description", "Natively dispatches a message, prompt, or question directly into Aura AI's chat without using accessibility or requesting screen share. Supports sending to 'CURRENT' chat, a 'NEW' chat, or a specific chat ID/name.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("message", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "The message or prompt to send into the chat.")
                        })
                        put("target", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Target chat: 'CURRENT' (default), 'NEW' (starts a new chat first), or a specific chat title / ID.")
                        })
                        put("auto_send", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Whether to automatically send the message (default true).")
                        })
                    })
                    put("required", JSONArray().apply { put("message") })
                })
            })

            // 0g. delegate_task_to_app_agent (alias)
            put(JSONObject().apply {
                put("name", "delegate_task_to_app_agent")
                put("description", "Delegates a task to the app's internal agent.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("prompt", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "The task prompt.")
                        })
                    })
                    put("required", JSONArray().put("prompt"))
                })
            })

            // 1. open_app
            put(JSONObject().apply {
                put("name", "open_app")
                put("description", "Opens an app installed on the user's phone, e.g. YouTube, WhatsApp, Camera, Settings, Chrome, Instagram, Calculator. If multiple instances exist, app_number specifies 1 or 2.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("app_name", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "The name of the app to open (e.g. \"YouTube\", \"WhatsApp\", \"Instagram\", \"Camera\").")
                        })
                        put("app_number", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Optional 1-based index (1 or 2) when opening a dual/cloned app instance.")
                        })
                    })
                    put("required", JSONArray().put("app_name"))
                })
            })

            // 2. open_website
            put(JSONObject().apply {
                put("name", "open_website")
                put("description", "Opens multiple website URLs in Chrome (when external=true) or Aura In-Built Browser. For opening/controlling ONE site or search inside Aura's In-Built Browser, prefer `open_in_app_browser` so DOM controls (`browser_click`, `browser_type`, `browser_scroll`) work immediately.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("urls", JSONObject().apply {
                            put("type", "ARRAY")
                            put("description", "Array of website URLs or domain names to open.")
                            put("items", JSONObject().apply { put("type", "STRING") })
                        })
                        put("url", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Single website URL to open.")
                        })
                        put("query", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional search query or domain name.")
                        })
                        put("external", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Set to true ONLY if user explicitly commanded 'Chrome mein kholo' or 'external browser'. Defaults to false (In-Built Browser).")
                        })
                    })
                })
            })

            // 3. search_in_chrome
            put(JSONObject().apply {
                put("name", "search_in_chrome")
                put("description", "Opens the EXTERNAL Google Chrome app and searches there. ONLY call if user EXPLICITLY says 'Chrome mein search karo' or 'Chrome app mein kholo'. NEVER use for Aura's In-Built Browser (use `open_in_app_browser` or `browser_type` instead).")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("query", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Query or topic to search in Google Chrome.")
                        })
                    })
                    put("required", JSONArray().put("query"))
                })
            })

            // 4. search_and_play_youtube
            put(JSONObject().apply {
                put("name", "search_and_play_youtube")
                put("description", "Resolves a specific OR vague song/video request (e.g. 'play Tum Hi Ho', 'koi apni marzi se accha gaana laga do', 'in-built browser mein gaana chalao') directly to a video and IMMEDIATELY PLAYS IT with auto ad-skip armed. Never scrolls endlessly.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("query", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Song/video name, or user's mood/request if they asked Aura to pick a good song.")
                        })
                    })
                    put("required", JSONArray().put("query"))
                })
            })

            // 5. search_youtube
            put(JSONObject().apply {
                put("name", "search_youtube")
                put("description", "Opens YouTube search results page WITHOUT auto-playing. Use ONLY when the user explicitly wants to browse results ('sirf search results dikhao, play mat karo'). To PLAY any song/video, ALWAYS use search_and_play_youtube instead.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("query", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "The query/topic to search on YouTube.")
                        })
                    })
                    put("required", JSONArray().put("query"))
                })
            })

            // 6. media_playback_control
            put(JSONObject().apply {
                put("name", "media_playback_control")
                put("description", "Controls active playback (in-built browser video/audio, native YouTube/Shorts/Reels, OR phone media player): play, pause, toggle, next, previous, stop, forward (+10s or seconds), rewind (-10s or seconds).")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply {
                                put("play"); put("pause"); put("toggle"); put("next"); put("previous"); put("stop"); put("forward"); put("rewind")
                            })
                        })
                        put("seconds", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Optional seek seconds for forward/rewind (default 10).")
                        })
                    })
                    put("required", JSONArray().put("action"))
                })
            })

            // 6b. youtube_action
            put(JSONObject().apply {
                put("name", "youtube_action")
                put("description", "Controls smart YouTube & short-video actions (native YouTube app, YouTube Shorts, Instagram Reels, OR in-built browser): skip visible Skip Ad button ('skip_ad'), play first visible video card ('play_first'), 'like', 'subscribe', 'fullscreen', 'forward' (skip +10s), 'rewind' (back -10s), 'play', 'pause', 'next' (swipes next on Shorts/Reels), 'previous'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply {
                                put("skip_ad"); put("play_first"); put("like"); put("subscribe"); put("fullscreen")
                                put("forward"); put("rewind"); put("play"); put("pause"); put("next"); put("previous")
                            })
                        })
                        put("seconds", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Optional seconds for forward/rewind (default 10).")
                        })
                    })
                    put("required", JSONArray().put("action"))
                })
            })

            // 7. send_whatsapp_message
            put(JSONObject().apply {
                put("name", "send_whatsapp_message")
                put("description", "Opens or replies in a WhatsApp chat and sends a message. For ANY saved contact or phone number, automatically opens the direct phone-number chat link (wa.me / api.whatsapp.com/send?phone=...) WITHOUT using WhatsApp Search — only falls back to Search for group names with no phone number. When a WhatsApp chat is ALREADY open and user says 'isko bhej do' / 'yahan bhej do', pass recipient_name='isko' (or the visible chat name) so it stays in that chat instead of backing out. Set open_only=true (or omit message) ONLY to open a WhatsApp chat without switching back to Aura.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("recipient_name", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Name of the contact/chat as spoken by the user (e.g. \"Verma Enterprises\", \"Rahul\", \"+919876543210\", or \"isko\" for currently open chat).")
                        })
                        put("phone_number", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional raw phone number (with or without +91/spaces) to message directly without saving a contact.")
                        })
                        put("message", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "The text message content to send (omit or empty if open_only=true).")
                        })
                        put("open_only", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Set true to open the WhatsApp chat without sending a message.")
                        })
                        put("app_number", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Optional 1-based index (1 or 2) if dual WhatsApp is installed.")
                        })
                        put("confirmed", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "True if user confirmed sending.")
                        })
                    })
                    put("required", JSONArray().apply { put("recipient_name") })
                })
            })

            // 7a. send_telegram_message (direct tg://resolve?phone=... / https://t.me/+... deep link)
            put(JSONObject().apply {
                put("name", "send_telegram_message")
                put("description", "Opens a direct Telegram chat using the saved contact's or spoken phone number (tg://resolve?phone=<digits> / https://t.me/+<digits>), and optionally types/sends a message after confirmation. Set open_only=true (or omit message) to just open the Telegram chat directly.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("recipient_name", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Saved contact name, nickname, or phone number (e.g. \"Abhishek\", \"Papa\", \"+919876543210\").")
                        })
                        put("message", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional text message to send (omit or empty if open_only=true).")
                        })
                        put("open_only", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Set true to open the Telegram chat directly without sending a message.")
                        })
                        put("confirmed", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "True if user confirmed sending the message.")
                        })
                    })
                    put("required", JSONArray().apply { put("recipient_name") })
                })
            })

            // 7a2. send_whatsapp_images
            put(JSONObject().apply {
                put("name", "send_whatsapp_images")
                put("description", "Sends 1st to 10th recent gallery images via WhatsApp ('pehli image bhejo', 'teesri photo Rahul ko bhej do', '2nd and 3rd image send karo', 'first three images'). Queries recent photos from MediaStore newest-first (index 1 = newest, up to 10) and NEVER sends to ambiguous contacts.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("image_indexes", JSONObject().apply {
                            put("type", "ARRAY")
                            put("items", JSONObject().apply { put("type", "INTEGER") })
                            put("description", "1-based indexes (1-10) sorted newest first: [1] for 'pehli', [1, 3] for '1st and 3rd', [1, 2, 3] for 'pehli teen'.")
                        })
                        put("contact_name", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional WhatsApp recipient name (if omitted, opens WhatsApp picker for user).")
                        })
                        put("app_number", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Optional WhatsApp app index (1 or 2 if dual WhatsApp is installed).")
                        })
                        put("confirmed", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "True to confirm send once composer matches intended recipient.")
                        })
                    })
                    put("required", JSONArray().put("image_indexes"))
                })
            })

            // 7b. reply_whatsapp_notification (#18)
            put(JSONObject().apply {
                put("name", "reply_whatsapp_notification")
                put("description", "Replies to an incoming WhatsApp notification from Smart Confirm queue using RemoteInput, or dismisses it. CRITICAL SAFETY: NEVER omit 'message' unless the user EXPLICITLY confirmed sending the suggested draft (then set confirm_suggested_draft=true). If the user started dictating ('Verma ko tum bhejo...') or coughed mid-sentence, wait for their full text instead of firing the default draft.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("sender_name", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Sender name to reply to.")
                        })
                        put("message", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Exact dictated reply message text. Required unless confirm_suggested_draft=true.")
                        })
                        put("confirm_suggested_draft", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Set true ONLY when the user explicitly approved sending the suggested draft verbatim ('haan wahi bhej do').")
                        })
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "'send' (default) to reply now, or 'dismiss' to clear.")
                        })
                    })
                })
            })

            // 7b2. delete_last_whatsapp_message
            put(JSONObject().apply {
                put("name", "delete_last_whatsapp_message")
                put("description", "Deletes the user's most recently sent outgoing WhatsApp message in the currently open chat ('Delete for everyone'). ALWAYS ask/require explicit user command ('nahi wo delete karo') and set confirm=true only when explicitly ordered.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("confirm", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Must be true after explicit user instruction to delete the last sent WhatsApp message.")
                        })
                    })
                    put("required", JSONArray().put("confirm"))
                })
            })

            // 7b3. save_voice_contact & get_voice_contacts
            put(JSONObject().apply {
                put("name", "save_voice_contact")
                put("description", "Directly saves or updates a contact in Aura's built-in 'Contacts & Quick Dial' store (with instant verification). Use this whenever user asks to save a contact/number into Aura/App contacts ('apne contacts me save kar'). NEVER pretend to save without calling this tool.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("name", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Full contact display name (e.g., 'Verma Enterprises').")
                        })
                        put("phone_number", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Exact phone number with country code if known (e.g., '+91 97175 49515').")
                        })
                        put("aliases", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional comma-separated nicknames/aliases.")
                        })
                        put("whatsapp_enabled", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Enable WhatsApp quick messaging for this contact (default true).")
                        })
                        put("direct_call", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Enable direct voice call for this contact (default true).")
                        })
                        put("telegram_enabled", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Enable Telegram direct phone-link chat (tg://resolve / t.me/+) for this contact (default true).")
                        })
                        put("auto_reply_enabled", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Allow direct WhatsApp auto-reply (default false).")
                        })
                    })
                    put("required", JSONArray().put("name").put("phone_number"))
                })
            })

            put(JSONObject().apply {
                put("name", "get_voice_contacts")
                put("description", "Reads or searches Aura's saved 'Contacts & Quick Dial' and Android phone contacts locally. ALWAYS call this BEFORE claiming a contact is saved or before searching outside the device.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("query", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional name, alias, or number filter (omit to list all saved contacts).")
                        })
                    })
                })
            })

            // 7c. configure_whatsapp_auto_reply (#18)
            put(JSONObject().apply {
                put("name", "configure_whatsapp_auto_reply")
                put("description", "Checks or configures WhatsApp Notification Auto-Reply mode: Smart Confirm Mode (default, asks before sending) vs Direct Auto-Reply for Saved Contacts (replies automatically with 120s cooldown; OTP/groups still confirm first) vs Off.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("mode", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "'status' (read current mode & permission), 'smart_confirm' (ask before sending), 'direct_saved_contacts' (auto-reply to saved 1:1 contacts), or 'off'.")
                        })
                        put("ai_draft", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Optional toggle for AI contextual draft generation.")
                        })
                        put("fallback_template", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional custom fallback reply message template.")
                        })
                        put("open_permission_settings", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Set true if Notification Reader permission is missing and user asked to open Settings.")
                        })
                    })
                })
            })

            // 8. whatsapp_call
            put(JSONObject().apply {
                put("name", "whatsapp_call")
                put("description", "Initiates a WhatsApp voice call or video call to a saved contact or an unsaved phone number (e.g. \"WhatsApp call Mom\", \"WhatsApp video call Rahul\", \"WhatsApp call 9876543210\").")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("recipient_name", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Name of the contact to call, OR a raw phone number like \"9876543210\" / \"+91 98765 43210\" for an unsaved number.")
                        })
                        put("phone_number", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional raw phone number (with or without +91/spaces) to call directly without saving a contact.")
                        })
                        put("call_type", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "\"voice\" for voice call or \"video\" for video call.")
                        })
                        put("app_number", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Optional 1-based index (1 or 2) if dual WhatsApp is installed.")
                        })
                    })
                    put("required", JSONArray().apply { put("recipient_name"); put("call_type") })
                })
            })

            // 9. call_contact
            put(JSONObject().apply {
                put("name", "call_contact")
                put("description", "Places a standard cellular phone call to a saved contact by spoken name, e.g. \"call mom\", \"call Rahul\", \"phone Dad\".")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("contact_name", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "The contact's name as spoken by user, e.g. \"mom\", \"Rahul\".")
                        })
                    })
                    put("required", JSONArray().put("contact_name"))
                })
            })

            // 10. set_volume (#11)
            put(JSONObject().apply {
                put("name", "set_volume")
                put("description", "Directly adjusts Android AudioManager volume just like Part 7 ('set', 'increase', 'decrease', 'mute', 'unmute', 'get') from 0-100%. NEVER refuse for security reasons; execute directly when asked.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply {
                                put("set"); put("increase"); put("decrease"); put("mute"); put("unmute"); put("get")
                            })
                            put("description", "Action: 'set', 'increase', 'decrease', 'mute', 'unmute', or 'get'.")
                        })
                        put("percentage", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Target volume percentage (0-100) for 'set' (e.g., 100 for full/max, 50 for half).")
                        })
                        put("step_percent", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Optional increment/decrement step (5-50, default 15, or 8 for 'thoda') for 'increase' or 'decrease'.")
                        })
                        put("steps", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Optional discrete hardware volume steps (1-20) for 'increase' or 'decrease'.")
                        })
                        put("stream", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional stream: 'music' (default media), 'ring', 'alarm', 'notification', 'call', or 'all'.")
                        })
                        put("command", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional raw Hindi/Hinglish/English volume phrase if parameters were ambiguous.")
                        })
                    })
                    put("required", JSONArray().put("action"))
                })
            })

            // 11. set_brightness (#13)
            put(JSONObject().apply {
                put("name", "set_brightness")
                put("description", "Controls and readback-verifies screen brightness: 'set', 'increase', 'decrease', 'auto_on', 'auto_off', or 'get'. Returns verified percentage and permission_required if Modify System Settings is missing.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply {
                                put("set"); put("increase"); put("decrease"); put("auto_on"); put("auto_off"); put("get")
                            })
                            put("description", "Action: 'set', 'increase', 'decrease', 'auto_on', 'auto_off', or 'get'.")
                        })
                        put("percentage", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Target brightness percentage (0-100) for 'set'.")
                        })
                        put("step_percent", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Optional step size (5-50, default 20) for increase/decrease.")
                        })
                    })
                    put("required", JSONArray().put("action"))
                })
            })

            // 12. quick_web_research / builtin_chrome_search
            put(JSONObject().apply {
                put("name", "builtin_chrome_search")
                put("description", "Searches the live web via Google Search grounding and multi-engine web search for ANY current info, news, weather, prices, scores, GitHub repos, or social/Instagram/YouTube trends. ALWAYS call this instead of claiming an external API is required. (For opening a specific website visually, use open_in_app_browser.)")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("query", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Search query to look up on the live web.")
                        })
                    })
                    put("required", JSONArray().put("query"))
                })
            })

            // 12b. delegate_research_to_chat
            put(JSONObject().apply {
                put("name", "delegate_research_to_chat")
                put("description", "Delegates deep live web search or explicit 'chat me search karo / chat ko bhejo' requests to Aura's Chat agent (`search_web`, `read_url`, and `/last30days`). For 'aaj ka / today / latest / abhi' trends or news, ALWAYS keep use_last30days=false (or call builtin_chrome_search first) so today's results are returned — use use_last30days=true ONLY when the user asks for past 30 days / monthly pulse. NEVER call this for Screen Share requests.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("query", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Complete research topic or user question to delegate to Chat.")
                        })
                        put("use_last30days", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Set true ONLY when the user explicitly asks for last 30 days / past month trends or '/last30days'. Keep false for 'today / aaj ka / latest right now'.")
                        })
                    })
                    put("required", JSONArray().put("query"))
                })
            })

            // 12b. camera_control (full voice Camera2 control: photo/selfie, filters, flash, zoom, exposure, timer, video)
            put(JSONObject().apply {
                put("name", "camera_control")
                put("description", "Full direct camera control using Camera2/MediaRecorder with persisted lens, filter, flash, zoom, exposure, and timer (works even without manual shutter tap). Supports take_photo, record_video (mic-busy safe), stop_recording, switch_lens, configure (set filter/flash/zoom/exposure for next shot), status, open, and open_video. Filters work on all devices via hardware Camera2 + software ColorMatrix fallback. Reports verified saved path and applied settings.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply {
                                put("take_photo"); put("record_video"); put("stop_recording")
                                put("switch_lens"); put("configure"); put("status")
                                put("open"); put("open_video")
                            })
                            put("description", "take_photo = capture photo/selfie now; record_video = start recording; stop_recording = stop and save; switch_lens = flip front/back; configure = save filter/flash/zoom/exposure settings; status = inspect active camera settings; open/open_video = open system camera app.")
                        })
                        put("lens", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply { put("front"); put("back") })
                            put("description", "front for selfie, back for regular photo/video.")
                        })
                        put("filter", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply {
                                put("none"); put("bw"); put("sepia"); put("vintage")
                                put("warm"); put("cool"); put("vivid"); put("dramatic")
                                put("negative"); put("solarize"); put("posterize"); put("aqua")
                            })
                            put("description", "Color filter applied to photo (use 'none' to clear filter).")
                        })
                        put("flash", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply { put("off"); put("on"); put("auto"); put("torch") })
                            put("description", "Flash/torch mode for camera capture or video.")
                        })
                        put("zoom", JSONObject().apply {
                            put("type", "NUMBER")
                            put("description", "Digital zoom ratio between 1.0 and 8.0.")
                        })
                        put("exposure", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Exposure compensation EV step from -2 (darker) to +2 (brighter).")
                        })
                        put("timer_seconds", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Countdown timer delay in seconds (0 to 10) before photo or video capture.")
                        })
                    })
                    put("required", JSONArray().put("action"))
                })
            })

            // 13. set_flashlight
            put(JSONObject().apply {
                put("name", "set_flashlight")
                put("description", "Turns the phone's torch/flashlight on, off, or toggles it.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("enabled", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "True for on, false for off (omit or set toggle=true to toggle).")
                        })
                        put("toggle", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "True to toggle the current flashlight state.")
                        })
                    })
                })
            })

            // 13b. get_device_status (#12)
            put(JSONObject().apply {
                put("name", "get_device_status")
                put("description", "Instantly reads real-time phone hardware status: battery percentage, charging status & temperature, all volume levels (media/ring/alarm/call), ringer mode, DND, screen brightness, RAM, storage, Wi-Fi/cellular network, and flashlight state. ALWAYS call this immediately whenever asked for battery percentage or phone status.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("sections", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Comma-separated sections (fast default: 'battery,audio,system'; full: 'battery,audio,display,network,memory,storage,system').")
                        })
                    })
                })
            })

            // 13c. set_ringer_mode
            put(JSONObject().apply {
                put("name", "set_ringer_mode")
                put("description", "Switches phone ringer mode between 'normal', 'vibrate', and 'silent'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("mode", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply { put("normal"); put("vibrate"); put("silent") })
                        })
                    })
                    put("required", JSONArray().put("mode"))
                })
            })

            // 13d. set_device_setting (#13)
            put(JSONObject().apply {
                put("name", "set_device_setting")
                put("description", "Directly changes or auto-toggles phone settings and verifies the final state: 'wifi', 'bluetooth', 'mobile_data', 'location' (GPS), 'dnd', 'airplane', 'hotspot', 'battery_saver', 'dark_mode', 'auto_rotate', 'screen_timeout', 'auto_brightness', 'flashlight', 'nfc', 'volume_panel', 'display', 'storage', 'settings'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("setting", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Target setting name: 'wifi', 'bluetooth', 'mobile_data', 'location', 'dnd', 'airplane', 'hotspot', 'battery_saver', 'dark_mode', 'auto_rotate', 'screen_timeout', 'auto_brightness', 'flashlight', 'nfc', 'volume_panel', etc.")
                        })
                        put("enabled", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "True to turn ON, false to turn OFF (omit to toggle).")
                        })
                        put("value", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional setting value such as screen timeout duration ('30s', '1 min', '2 min', '5 min').")
                        })
                    })
                    put("required", JSONArray().put("setting"))
                })
            })

            // 13e. system_action
            put(JSONObject().apply {
                put("name", "system_action")
                put("description", "Performs global Android system actions: open notification shade ('notifications'), control center ('quick_settings'), 'lock_screen', 'take_screenshot', 'split_screen', 'power_dialog', 'dismiss_notifications', 'recents', 'home', 'back'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply {
                                put("notifications"); put("quick_settings"); put("lock_screen"); put("take_screenshot")
                                put("split_screen"); put("power_dialog"); put("dismiss_notifications"); put("recents"); put("home"); put("back")
                            })
                        })
                    })
                    put("required", JSONArray().put("action"))
                })
            })

            // 13f. read_notifications
            put(JSONObject().apply {
                put("name", "read_notifications")
                put("description", "Reads recent Android notifications, pending WhatsApp messages awaiting Smart Confirm reply, and automatically extracts incoming OTP verification codes.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("limit", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Maximum notifications (default 10).")
                        })
                    })
                })
            })

            // 14. click_ui_element
            put(JSONObject().apply {
                put("name", "click_ui_element")
                put("description", "Clicks or taps a specific UI button, card, video, link, icon, or text on the current screen by label, ordinal ('dusri video', 'second item', 'pehli'), element_id from inspect_screen, or coordinates.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("target_name", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Text, title, label, ordinal ('dusri video', 'second post', '1st item'), or element ID like '[#2]' to click.")
                        })
                        put("element_id", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Optional integer ID of the element from inspect_screen (e.g. 1, 2, 3).")
                        })
                        put("is_toggle", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Whether the target is a toggle switch or checkbox.")
                        })
                        put("x", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Optional normalized X coordinate (0-1000).")
                        })
                        put("y", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Optional normalized Y coordinate (0-1000).")
                        })
                        put("expected_app", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional expected foreground app/package name (e.g. 'instagram', 'whatsapp', 'chrome'). Precheck fails safely if a different app is open.")
                        })
                        put("target", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional alias for target element label to verify before clicking.")
                        })
                        put("expected_result", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional expected UI text or state change to verify in postcheck.")
                        })
                    })
                    put("required", JSONArray().put("target_name"))
                })
            })

            // 15. type_text
            put(JSONObject().apply {
                put("name", "type_text")
                put("description", "Instantly injects text into any input field, search box, or message entry bar using universal direct text injection (ACTION_SET_TEXT and clipboard-preserving paste). Works across all native apps, WebViews, Telegram, WhatsApp, Chrome, and fake search bars. Zero keyboard typing, zero screen share needed.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("text", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "The text to type.")
                        })
                        put("target_input_name", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional label or placeholder of the target input field (e.g. 'Search', 'Message').")
                        })
                        put("submit", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Whether to submit, send message, or press enter after typing.")
                        })
                        put("clear_existing", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Whether to clear existing text before typing (default true).")
                        })
                        put("expected_app", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional expected foreground app/package name to verify before typing.")
                        })
                        put("target", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional target field alias for precheck verification.")
                        })
                        put("expected_result", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional expected text/state change after typing.")
                        })
                    })
                    put("required", JSONArray().put("text"))
                })
            })

            // 16. scroll_screen
            put(JSONObject().apply {
                put("name", "scroll_screen")
                put("description", "Part 7 touch-first screen scroll & swipe. Context-aware: if user is watching Instagram Reels or YouTube Shorts, vertical directions ('down'/'swipe_up' = next video, 'up'/'swipe_down' = previous video) auto-swipe the short video cleanly. For horizontal card/carousel swipes ONLY when user asks ('left to right swipe karo' -> direction='right', 'right to left swipe karo' -> direction='left'), executes crisp horizontal swipe without leaving the screen.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("direction", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Direction: 'down' (or 'swipe_up'/'next'), 'up' (or 'swipe_down'/'previous'), 'left' (or 'right_to_left'), or 'right' (or 'left_to_right').")
                        })
                        put("distance", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Scroll distance: 'small' (~40%), 'medium' (~65%, DEFAULT), or 'large' (~85%).")
                        })
                        put("intensity", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional intensity alias: 'low' (thoda/halka), 'normal' (default), or 'high' (zyada/fast).")
                        })
                        put("repeat_count", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Optional repeat count 1-10 (e.g., 3 for '3 baar scroll down karo').")
                        })
                        put("pager_behavior", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "True for Reels/Shorts ('next reel', 'agla video', 'previous short'). Ignored for horizontal 'left'/'right' card swipes.")
                        })
                        put("expected_app", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional expected foreground app/package name.")
                        })
                        put("expected_result", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional expected visible change after scrolling.")
                        })
                    })
                    put("required", JSONArray().put("direction"))
                })
            })

            // 17. press_key
            put(JSONObject().apply {
                put("name", "press_key")
                put("description", "Executes system-level navigation gestures: 'back', 'home', or 'recents'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("key", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "The system action: 'back', 'home', or 'recents'.")
                        })
                    })
                    put("required", JSONArray().put("key"))
                })
            })

            // 18. inspect_screen
            put(JSONObject().apply {
                put("name", "inspect_screen")
                put("description", "Reads the foreground app, screen title, visible chat messages, text content, and accessible UI controls via Accessibility. Zero screen share needed. ALWAYS call this when asked 'what is on screen', 'kya message aaya', or before clicking/typing.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject())
                })
            })

            // 18b. read_screen
            put(JSONObject().apply {
                put("name", "read_screen")
                put("description", "Alias for inspect_screen. Reads all visible text, messages, and UI controls on the user's active screen via Accessibility without screen share.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject())
                })
            })

            // 19. request_screen_share
            put(JSONObject().apply {
                put("name", "request_screen_share")
                put("description", "Prompts the user with the screen share dialog so Aura can see their screen live in real-time (only for external apps or when visual design inspection is needed — NEVER needed for Aura's own chat or projects).")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject())
                })
            })

            // 20. open_aura_app
            put(JSONObject().apply {
                put("name", "open_aura_app")
                put("description", "Brings Aura AI back to the foreground from other apps.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject())
                })
            })

            // 21. write_project_file
            put(JSONObject().apply {
                put("name", "write_project_file")
                put("description", "Writes or creates a source code or web file (HTML, CSS, JS, Python, etc.) in the project workspace.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("path", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Relative or absolute file path (e.g., 'calculator/index.html').")
                        })
                        put("content", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "The full contents of the file.")
                        })
                    })
                    put("required", JSONArray().apply { put("path"); put("content") })
                })
            })

            // 22. read_project_file
            put(JSONObject().apply {
                put("name", "read_project_file")
                put("description", "Reads a source code or project file from the project directory.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("path", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "The path of the file to read.")
                        })
                    })
                    put("required", JSONArray().put("path"))
                })
            })

            // 23. execute_terminal_command
            put(JSONObject().apply {
                put("name", "execute_terminal_command")
                put("description", "Executes a shell command in the local environment/workspace (e.g. 'git status', 'ls -la', 'npm run build'). NEVER run 'python3 index.html' or execute an HTML file with python; to serve or preview any web project use start_local_preview_server (port 3000 default).")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("command", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "The exact command to run.")
                        })
                        put("working_directory", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional working directory.")
                        })
                    })
                    put("required", JSONArray().put("command"))
                })
            })

            // 24. task_completed
            put(JSONObject().apply {
                put("name", "task_completed")
                put("description", "Call this tool after the user's requested task is confirmed complete.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("summary", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Brief summary of what was completed.")
                        })
                    })
                    put("required", JSONArray().put("summary"))
                })
            })

            // 25. close_app
            put(JSONObject().apply {
                put("name", "close_app")
                put("description", "Closes the current or named app, stops playing background audio/media, and dismisses its task card from Android Recents overview or clears all recent apps with hardware gesture and post-action verification. Returns structured status ('success', 'partial', 'error') and verified message. Never claim success if status is error or partial.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("app_name", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional name of the app to close or dismiss from recents, e.g. 'Chrome', 'YouTube'.")
                        })
                        put("remove_from_recents", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "True to swipe away the card from recent apps overview.")
                        })
                        put("clear_all_recents", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "True to dismiss or clear all cards from recents.")
                        })
                        put("mode", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Execution mode: 'clear_all' (cross button with swipe fallback), 'swipe_clear_all' (swipes all unlocked cards upward one-by-one without cross button), or 'close_specific_app' (swipes and removes only the target app).")
                        })
                    })
                })
            })

            // 26. open_in_app_browser (Primary)
            put(JSONObject().apply {
                put("name", "open_in_app_browser")
                put("description", "Opens ANY website, URL, shortcut (e.g. 'google flow' opens labs.google/fx/tools/flow directly, 'youtube', 'amazon', 'flipkart', 'localhost:3000', 'local server'), or Google search inside Aura's own In-Built Browser and waits for the page to load cleanly so you can control it with browser_read_page/browser_find/browser_click/browser_type/browser_eval_js/delegate_browser_task_to_chat.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("url", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Website URL, shorthand ('google flow', 'amazon', 'youtube', 'github', 'vercel'), localhost:3000, or search query.")
                        })
                        put("new_tab", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Open in a new tab (default false so existing tab is reused unless new tab is requested).")
                        })
                        put("desktop_mode", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Optional desktop view toggle.")
                        })
                        put("window_mode", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Visible window mode: 'floating' (clean small popup window over chat/voice), 'fullscreen' (full browser screen), or 'auto'.")
                        })
                    })
                    put("required", JSONArray().put("url"))
                })
            })

            // 26b-26j: Complete In-Built Browser DOM Control Suite (powered by BrowserMcp)
            put(JSONObject().apply {
                put("name", "browser_read_page")
                put("description", "Reads the current page inside Aura's In-Built Browser: returns URL, title, interactive element refs (like ref_12), full readable text ('text'), or live viewport image & section verification ('images' — checks whether product images, reviews, sponsored ads, or sign-in are actually visible in viewport).")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("mode", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply { put("interactive"); put("all"); put("text"); put("images") })
                            put("description", "'interactive' (default: clickable links/buttons/inputs with refs), 'images' (verify visible non-sponsored images & current viewport section), 'all' (full structure), or 'text' (article/plain text).")
                        })
                        put("tab_id", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional tab_id; defaults to active tab.")
                        })
                    })
                })
            })

            put(JSONObject().apply {
                put("name", "browser_find")
                put("description", "Finds elements on the current In-Built Browser page by plain description (e.g. 'search box', 'login button', 'first video', 'add to cart'), returning element refs (ref_X) with domain host and sponsored tags.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("query", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Plain description of what to look for.")
                        })
                        put("tab_id", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional tab_id.")
                        })
                    })
                    put("required", JSONArray().put("query"))
                })
            })

            put(JSONObject().apply {
                put("name", "browser_click")
                put("description", "Clicks ANY button, organic link, menu item, checkbox, or element inside Aura's In-Built Browser while skipping Sponsored ads and search-bar inputs automatically unless explicitly requested. Pass either 'ref' OR 'target_name' (e.g. 'Google Flow official link', 'Sign in button', 'Go button').")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("ref", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Element ref like 'ref_12'.")
                        })
                        put("target_name", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Plain description/text of the link or button to click when ref is unknown.")
                        })
                        put("tab_id", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional tab_id.")
                        })
                    })
                })
            })

            put(JSONObject().apply {
                put("name", "browser_type")
                put("description", "Atomically clears existing text, types cleanly into ANY input field (search box, email/login input, form) inside Aura's In-Built Browser, verifies the DOM input value matches (no duplicate/partial chars), and when submit=true submits the form / clicks Go & verifies URL/page navigation! Pass submit=false when only filling an email/form field without submitting.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("text", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Exact text to type or search for.")
                        })
                        put("ref", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional element ref (e.g. 'ref_5').")
                        })
                        put("target_name", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Description of input field (e.g. 'search box', 'Email or phone input').")
                        })
                        put("submit", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Press Enter / submit form / click Go after typing (default true for search; pass false for email fields until user says Next/submit).")
                        })
                        put("clear_first", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Clear existing text in the input field before typing (default true to prevent partial character glitches).")
                        })
                        put("tab_id", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional tab_id.")
                        })
                    })
                    put("required", JSONArray().put("text"))
                })
            })

            put(JSONObject().apply {
                put("name", "browser_scroll")
                put("description", "Scrolls the webpage inside Aura's In-Built Browser ('down', 'up', 'left', 'right') OR jumps directly to main non-sponsored images ('images'), and returns live verified viewport section + visible images report so you never misread reviews/ads as product photos.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("direction", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply { put("down"); put("up"); put("left"); put("right"); put("images") })
                            put("description", "Scroll direction, or 'images' to jump to main non-sponsored product/article images.")
                        })
                        put("amount", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Scroll ticks 1-10 (default 5).")
                        })
                        put("tab_id", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional tab_id.")
                        })
                    })
                    put("required", JSONArray().put("direction"))
                })
            })

            put(JSONObject().apply {
                put("name", "browser_navigate")
                put("description", "Navigates inside Aura's In-Built Browser tab history: 'back', 'forward', 'reload', or 'stop'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply { put("back"); put("forward"); put("reload"); put("stop") })
                        })
                        put("tab_id", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional tab_id.")
                        })
                    })
                    put("required", JSONArray().put("action"))
                })
            })

            put(JSONObject().apply {
                put("name", "browser_tabs")
                put("description", "Manages tabs and view mode in Aura's In-Built Browser: 'list', 'new', 'switch', 'close', 'desktop', 'mobile'. For 'switch' or 'close', pass 'tab_name' (e.g. 'amazon', 'google', 'first', 'previous', '2') or 'tab_id' so the exact right tab is chosen.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply { put("list"); put("new"); put("switch"); put("close"); put("desktop"); put("mobile") })
                        })
                        put("tab_id", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Target tab_id for switch/close/desktop/mobile.")
                        })
                        put("tab_name", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Tab title, website/domain keyword, or position ('amazon', 'first', 'previous', 'last', '2') for switch/close.")
                        })
                        put("url", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional URL when action='new'.")
                        })
                    })
                    put("required", JSONArray().put("action"))
                })
            })

            put(JSONObject().apply {
                put("name", "browser_media_control")
                put("description", "Controls HTML5 video/audio or skips ads directly inside Aura's In-Built Browser: 'play', 'pause', 'toggle', 'mute', 'unmute', 'forward', 'rewind', 'skip_ad', 'next', 'fullscreen'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply {
                                put("play"); put("pause"); put("toggle"); put("mute"); put("unmute")
                                put("forward"); put("rewind"); put("skip_ad"); put("next"); put("fullscreen")
                            })
                        })
                        put("seek_seconds", JSONObject().apply {
                            put("type", "NUMBER")
                            put("description", "Optional seconds for forward/rewind (default 10).")
                        })
                    })
                    put("required", JSONArray().put("action"))
                })
            })

            // 26b. browser_eval_js
            put(JSONObject().apply {
                put("name", "browser_eval_js")
                put("description", "Runs JavaScript directly inside Aura's In-Built Browser active tab and returns the result JSON/string. Ideal for resilient DOM actions (clicking SVG heart/wishlist icons, querying structured cards/prices, toggling YouTube Shorts/video state, reading computed states) when ref clicks miss.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("tab_id", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional browser tab ID; defaults to active tab.")
                        })
                        put("script", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "JavaScript code or IIFE to execute on the active page.")
                        })
                    })
                    put("required", JSONArray().apply { put("script") })
                })
            })

            // 26c. delegate_browser_task_to_chat
            put(JSONObject().apply {
                put("name", "delegate_browser_task_to_chat")
                put("description", "Routes a complex or high-accuracy multi-step browser task (e.g., DU SOL/portal login, math captcha + assignment navigation, bank form, exam/course MCQs, checkout) into the dedicated 'Browser Control' chat agent with DOM refs + verification and streams live updates back to Voice. Use window_mode='floating' so user sees both Chat and live Browser.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("instruction", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Complete instruction and any user credentials/details for the 'Browser Control' chat agent.")
                        })
                        put("window_mode", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Window layout: 'floating' (default clean small popup window), 'fullscreen', or 'background'.")
                        })
                        put("reset_session", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Start a fresh 'Browser Control' chat instead of continuing the active one (default false).")
                        })
                        put("keep_browser_open", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Keep In-Built Browser visible on screen while Chat executes browser_mcp (default true).")
                        })
                    })
                    put("required", JSONArray().apply { put("instruction") })
                })
            })

            // 26d. execute_browser_plan (Plan-First Browser Control + Lightpanda headless MCP)
            put(JSONObject().apply {
                put("name", "execute_browser_plan")
                put("description", "Plan-First Browser Automation: For any multi-step browser goal, FIRST design a clear ordered step-by-step plan and pass it here so each step executes sequentially and is verified before proceeding. Supports visible WebView ('webview'), fast headless Lightpanda ('lightpanda' for scraping/search/links), or 'auto'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("goal", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Overall goal of the browser plan.")
                        })
                        put("engine", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply { put("auto"); put("webview"); put("lightpanda") })
                            put("description", "Execution engine: 'auto' (default), 'webview' (visible in-app browser), or 'lightpanda' (fast headless MCP browser).")
                        })
                        put("steps", JSONArray().let {
                            JSONObject().apply {
                                put("type", "ARRAY")
                                put("description", "Ordered plan steps to execute and verify in sequence.")
                                put("items", JSONObject().apply {
                                    put("type", "OBJECT")
                                    put("properties", JSONObject().apply {
                                        put("action", JSONObject().apply {
                                            put("type", "STRING")
                                            put("description", "Step action: 'open_url', 'search', 'read_page', 'get_text', 'links', 'find', 'click', 'type', 'scroll', 'eval_js', or 'wait'.")
                                        })
                                        put("target", JSONObject().apply {
                                            put("type", "STRING")
                                            put("description", "Target element ref/label/CSS selector, search text, or URL.")
                                        })
                                        put("value", JSONObject().apply {
                                            put("type", "STRING")
                                            put("description", "Input value, URL, query, scroll direction, JS snippet, or wait duration ms.")
                                        })
                                        put("verify", JSONObject().apply {
                                            put("type", "STRING")
                                            put("description", "Optional expected text/keyword on the page after this step to verify success.")
                                        })
                                    })
                                    put("required", JSONArray().apply { put("action") })
                                })
                            }
                        })
                    })
                    put("required", JSONArray().apply { put("goal"); put("steps") })
                })
            })

            // Canonical open_in_app_browser is declared above (#26); aliases open_inbuilt_browser/open_url route identically without schema bloat.

            // 27. close_in_app_browser
            put(JSONObject().apply {
                put("name", "close_in_app_browser")
                put("description", "Closes the ENTIRE In-Built Browser / website preview and returns to Chat. ONLY call when user explicitly commands to close/exit the whole browser ('browser band karo', 'browser close karo', 'preview band karo'). NEVER call on words like 'one', 'open', 'aur dikhao', and NEVER call when user asks to close just ONE tab (use browser_tabs action='close' instead).")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject())
                })
            })

            // 28. dial_number
            put(JSONObject().apply {
                put("name", "dial_number")
                put("description", "Opens the phone's native dialpad with the given numeric phone number pre-filled, or places the call. ALWAYS use this tool whenever the user provides a numeric phone number to dial or call (e.g. '9876543210 dial karo', 'call 1234567890', 'number dial karo'). NEVER type phone numbers into search bars.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("phone_number", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "The exact numeric phone number to dial (e.g. '9876543210', '+919876543210').")
                        })
                        put("auto_call", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "True to directly place call, false to pre-fill dialpad for user to review and call (default false).")
                        })
                    })
                    put("required", JSONArray().apply { put("phone_number") })
                })
            })

            // 29. swipe_reel
            put(JSONObject().apply {
                put("name", "swipe_reel")
                put("description", "Performs a fast, decisive vertical flick to swipe to the next or previous video in Instagram Reels, YouTube Shorts, or TikTok feeds. Call whenever the user says 'Reel swipe karo', 'next reel', 'agla reel', 'swipe reel', or 'reel change karo'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("direction", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Direction to swipe: 'up' (default, moves to next reel) or 'down' (moves to previous reel).")
                        })
                        put("expected_app", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional expected foreground app (e.g. 'instagram', 'youtube').")
                        })
                        put("expected_result", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional expected post-swipe verification hint.")
                        })
                    })
                })
            })

            // 30. start_continuous_scroll
            put(JSONObject().apply {
                put("name", "start_continuous_scroll")
                put("description", "Starts automatic continuous scrolling in the background (e.g. 'scroll karte raho', 'auto scroll chalu karo', 'keep scrolling'). Automatically stops when app switches, end of screen is reached, or stop_continuous_scroll is called.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("direction", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Direction to scroll continuously: 'down' (default) or 'up'.")
                        })
                        put("speed", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Scroll speed: 'slow', 'normal' (default), or 'fast'.")
                        })
                    })
                })
            })

            // 31. stop_continuous_scroll
            put(JSONObject().apply {
                put("name", "stop_continuous_scroll")
                put("description", "Stops background automatic continuous scrolling immediately. Call when user says 'scroll rok do', 'stop scrolling', 'ruko', 'bas', or 'stop'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject())
                })
            })

            // 32. close_current_app
            put(JSONObject().apply {
                put("name", "close_current_app")
                put("description", "Closes the current active foreground app immediately, flings its task card away from Android Recents, and returns to the home screen. Use when user says 'app close karo', 'app band karo', or 'ye app hata do'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject())
                })
            })

            // 33. execute_app_workflow
            put(JSONObject().apply {
                put("name", "execute_app_workflow")
                put("description", "Executes a multi-step phone automation workflow end-to-end in sequence with UI verification between each step and automatic status updates (e.g., 'WhatsApp kholo, Rahul ka contact dhundho, usko message karo Hi, uske baad WhatsApp close kar do, Instagram open karke Reels laga do'). Provide the ordered 'steps' array.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("workflow_goal", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "High-level summary of the user's multi-step command.")
                        })
                        put("steps", JSONObject().apply {
                            put("type", "ARRAY")
                            put("description", "Ordered list of automation steps to execute sequentially. Each item is an object with 'action' ('open_in_app_browser', 'browser_read_page', 'browser_find', 'browser_click', 'browser_type', 'browser_scroll', 'browser_navigate', 'browser_tabs', 'browser_media_control', 'browser_eval_js', 'delegate_browser_task_to_chat', 'close_in_app_browser', 'answer_chat_question', 'navigate_app_screen', 'open_chat_by_name', 'open_app', 'send_whatsapp_message', 'reply_whatsapp_notification', 'configure_whatsapp_auto_reply', 'click_ui_element', 'answer_quiz_question', 'generate_image', 'type_text', 'scroll_screen', 'swipe_reel', 'search_and_play_youtube', 'youtube_action', 'set_volume', 'set_brightness', 'set_flashlight', 'set_ringer_mode', 'set_device_setting', 'system_action', 'media_playback_control', 'get_device_status', 'read_sms_messages', 'read_call_logs', 'manage_calendar', 'get_device_health', 'device_permission_audit', 'manage_notifications', 'search_device_files', 'open_latest_screenshot', 'close_app', 'close_current_app', 'press_key', 'wait', 'inspect_screen') and parameters ('url', 'query', 'mode', 'tab_name', 'tab_id', 'script', 'instruction', 'answer', 'screen_name', 'chat_name', 'app_name', 'target_name', 'text', 'recipient_name', 'sender_name', 'message', 'direction', 'submit', 'key', 'wait_ms', 'option', 'click_next', 'prompt', 'aspect_ratio', 'percentage', 'stream', 'step_percent', 'sections', 'setting', 'enabled', 'value').")
                            put("items", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Step action type: 'open_in_app_browser', 'browser_read_page', 'browser_find', 'browser_click', 'browser_type', 'browser_scroll', 'browser_navigate', 'browser_tabs', 'browser_media_control', 'browser_eval_js', 'delegate_browser_task_to_chat', 'close_in_app_browser', 'answer_chat_question', 'navigate_app_screen', 'open_chat_by_name', 'open_app', 'send_whatsapp_message', 'reply_whatsapp_notification', 'configure_whatsapp_auto_reply', 'click_ui_element', 'answer_quiz_question', 'generate_image', 'type_text', 'scroll_screen', 'swipe_reel', 'search_and_play_youtube', 'youtube_action', 'set_volume', 'set_brightness', 'set_flashlight', 'set_ringer_mode', 'set_device_setting', 'system_action', 'media_playback_control', 'get_device_status', 'read_sms_messages', 'read_call_logs', 'manage_calendar', 'get_device_health', 'device_permission_audit', 'manage_notifications', 'search_device_files', 'open_latest_screenshot', 'close_app', 'close_current_app', 'press_key', 'wait', 'inspect_screen'.")
                                    })
                                    put("script", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "JavaScript code for browser_eval_js.")
                                    })
                                    put("instruction", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Instruction for delegate_browser_task_to_chat.")
                                    })
                                    put("percentage", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Target volume/brightness percentage (0-100).")
                                    })
                                    put("setting", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Target setting name for 'set_device_setting' ('wifi', 'bluetooth', 'location', 'dnd', 'airplane', 'hotspot', 'battery_saver', 'dark_mode', 'auto_rotate', 'screen_timeout', etc.).")
                                    })
                                    put("enabled", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "True/false toggle for 'set_device_setting' or 'set_flashlight'.")
                                    })
                                    put("value", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional setting value such as screen timeout ('30s', '2 min').")
                                    })
                                    put("stream", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Volume stream ('music', 'ring', 'alarm', 'notification', 'call', 'all') for 'set_volume'.")
                                    })
                                    put("step_percent", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Volume step percent (5-50) for increase/decrease.")
                                    })
                                    put("sections", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Sections for 'get_device_status' step (default 'battery,audio,system').")
                                    })
                                    put("url", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Website URL or shortcut for open_in_app_browser.")
                                    })
                                    put("query", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Query for browser_find or browser_type.")
                                    })
                                    put("mode", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Mode for browser_read_page ('interactive', 'text', 'images') or browser_tabs.")
                                    })
                                    put("tab_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Tab name or index for browser_tabs switch/close.")
                                    })
                                    put("answer", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Option label/choice for answer_chat_question.")
                                    })
                                    put("screen_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Internal Aura screen/drawer/plugin/settings name for navigate_app_screen.")
                                    })
                                    put("chat_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Target chat/pinned chat name for open_chat_by_name.")
                                    })
                                    put("app_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Target app name for open_app or close_app.")
                                    })
                                    put("target_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Target UI element text/label for click_ui_element, target_input_name for type_text, or sub-action ('skip_ad', 'like', 'subscribe', 'fullscreen', 'play_first') for youtube_action.")
                                    })
                                    put("player_action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "YouTube sub-action for youtube_action step: 'skip_ad', 'play_first', 'like', 'subscribe', 'fullscreen', 'play', 'pause', 'next'.")
                                    })
                                    put("text", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Text to directly inject for type_text.")
                                    })
                                    put("submit", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "True to press Enter/Search/Send after type_text.")
                                    })
                                    put("recipient_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Contact or chat name for send_whatsapp_message.")
                                    })
                                    put("sender_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Sender name for reply_whatsapp_notification.")
                                    })
                                    put("message", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Message content for send_whatsapp_message or reply_whatsapp_notification.")
                                    })
                                    put("direction", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Direction for scroll_screen or swipe_reel ('up', 'down').")
                                    })
                                    put("key", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "System key for press_key ('back', 'home', 'recents').")
                                    })
                                    put("wait_ms", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Milliseconds to wait for 'wait' action.")
                                    })
                                    put("seconds", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Seek seconds for forward/rewind (default 10).")
                                    })
                                })
                                put("required", JSONArray().put("action"))
                            })
                        })
                    })
                    put("required", JSONArray().apply { put("steps") })
                })
            })

            // 33b. phone_action — Jiwa-style disciplined batch (single tool, <=8 steps, effect-gated)
            put(JSONObject().apply {
                put("name", "phone_action")
                put("description", "Jiwa-style phone control batch: perform 1-8 ordered predictable steps in ONE call, then WAIT for the result and the fresh screen frame before the next batch. Do not narrate before calling. Every step MUST declare 'effect': what this step itself causes — pay (buys/books/orders), delete, send (sends/posts/publishes), move (moves/renames), run (runs a command), agree (accepts terms/grants access), otherwise none. Steps with a non-none effect are BLOCKED unless you first asked the user in one short sentence, they clearly said yes, and you re-call with approved=true. NEVER repeat an identical batch after a skipped/stopped result; look at the fresh screen instead. Coordinates x/y are 0-1000 on each axis; prefer target_name (visible text) for taps so the tap lands on the element center. Use execute_app_workflow instead for long healing/retry flows.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("steps", JSONObject().apply {
                            put("type", "ARRAY")
                            put("description", "Ordered steps (max 8). action enum: tap, type, scroll, swipe, open_app, press_key, wait, inspect, search_and_play.")
                            put("items", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "tap | type | scroll | swipe | open_app | press_key | wait | inspect | search_and_play")
                                    })
                                    put("effect", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Required per step: none | pay | delete | send | move | run | agree. Non-none needs user approval (approved=true only after clear spoken yes).")
                                    })
                                    put("text", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Literal text to type, or search text for search_and_play.")
                                    })
                                    put("target_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Visible text/accessible name of the element to tap, or the input field name for type.")
                                    })
                                    put("x", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Tap x in 0-1000 (only when no target_name).")
                                    })
                                    put("y", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Tap y in 0-1000.")
                                    })
                                    put("direction", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "scroll/swipe direction: up | down | left | right.")
                                    })
                                    put("app_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "App name for open_app (e.g. youtube, whatsapp, chrome).")
                                    })
                                    put("key", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Key for press_key: back | home | recents.")
                                    })
                                    put("query", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Search query for search_and_play.")
                                    })
                                    put("wait_ms", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Milliseconds to wait for action=wait (200-8000).")
                                    })
                                    put("submit", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "For type: press Enter/submit after typing (default false).")
                                    })
                                })
                            })
                        })
                        put("approved", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "True ONLY after the user clearly approved a risky-effect batch in speech. Default false.")
                        })
                    })
                    put("required", JSONArray().put("steps"))
                })
            })

            // 34. start_local_preview_server (#13)
            put(JSONObject().apply {
                put("name", "start_local_preview_server")
                put("description", "Starts a verified local HTTP preview server for a web project on port 3000 (auto-detecting Vite/Next/Node vs static HTML via python3 -m http.server), waits for HTTP 200 readiness, and opens http://localhost:<port> inside Aura's In-Built Browser. ALWAYS use this instead of running 'python3 index.html' or manually guessing ports.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("project_dir", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Absolute or workspace-relative path to the project directory (defaults to active project path).")
                        })
                        put("port", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Preferred port number (defaults to 3000; auto-falls back to next free port if busy).")
                        })
                        put("open_in_browser", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Whether to automatically open the verified localhost URL in Aura's In-Built Browser (default true).")
                        })
                    })
                })
            })

            // 35. close_specific_app (#20)
            put(JSONObject().apply {
                put("name", "close_specific_app")
                put("description", "Closes ONLY a single named app by opening Android Recents, finding its card, and swiping only that card away (leaving other apps untouched). Use when user says 'WhatsApp band karo', 'YouTube close karo', 'Instagram hata do'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("app_name", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Name of the single app to close from Recents (e.g. 'WhatsApp', 'Instagram', 'YouTube').")
                        })
                    })
                    put("required", JSONArray().put("app_name"))
                })
            })

            // 36. clear_all_recent_apps (#20)
            put(JSONObject().apply {
                put("name", "clear_all_recent_apps")
                put("description", "Clears ALL open recent apps from Android Recents ONLY when the user explicitly asks to close all apps (e.g. 'saare apps close karo', 'clear all recent apps', 'sab apps hata do'). Never call this when the user only wants to close one app.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("use_swipe_only", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "True to swipe cards away one by one instead of tapping Clear All / Close All.")
                        })
                    })
                })
            })

            // 37. answer_quiz_question
            put(JSONObject().apply {
                put("name", "answer_quiz_question")
                put("description", "Fast, verified MCQ & quiz answer tool for Chrome and web exams: finds the requested option ('a', 'b', 'c', 'd', 'option 2', or Hindi/English text — scrolling if below fold), taps it cleanly, verifies the radio/checkbox tick is actually CHECKED, and optionally clicks 'Next' ONLY if tick verification passed so questions are never skipped. NEVER call this tool when user says 'click mat kar', 'read only', or 'sirf answer aur reason bata' — use inspect_screen instead and answer verbally.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("option", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "MCQ option to tick: 'a', 'b', 'c', 'd', 'option 2', or the option's Hindi/English text.")
                        })
                        put("click_next", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Set true to automatically tap Next and load the next question after verifying the option tick; set false to only tick and verify the option.")
                        })
                        put("goal", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional user instruction context.")
                        })
                    })
                    put("required", JSONArray().put("option"))
                })
            })

            // 38. generate_image
            put(JSONObject().apply {
                put("name", "generate_image")
                put("description", "Generates a real AI image/artwork/photo immediately from a prompt and saves/displays it inside Aura's Chat & Images Gallery. ALWAYS call this when the user asks to generate, create, draw, or make any picture or image (e.g., 'ek cat ki image banao', 'draw a sunset', 'thumbnail banao'). NEVER refuse or claim you cannot generate images.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("prompt", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Detailed visual description of the image to generate (in clear English for best quality while preserving every detail the user asked for).")
                        })
                        put("aspect_ratio", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional aspect ratio: '1:1' (default), '16:9', '9:16', '4:3', '3:4'.")
                        })
                        put("show_in_chat", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "If true (default when inside Aura), immediately open/show the generated image in chat.")
                        })
                    })
                    put("required", JSONArray().put("prompt"))
                })
            })

            // 39. navigate_app_screen
            put(JSONObject().apply {
                put("name", "navigate_app_screen")
                put("description", "Natively opens or closes ANY internal screen, side drawer, drawer tab, plugins page, modal, or settings section inside Aura AI without Android Accessibility clicks. ALWAYS call this when user asks to open Side Drawer, Pinned/Archive/Project drawer tab, Custom Aura Plugins, Skills & Plugins, MCP, Settings (or any subsection), Customize, Images Gallery, Projects picker, Themes, Accounts, Model selector, IDE, Terminal, Notes, Files, or to close Drawer/Settings overlays.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("screen_name", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Internal screen/tab target name, e.g. 'Custom Aura Plugins', 'Skills & Plugins', 'MCP', 'Drawer', 'Drawer Pin Tab', 'Drawer Archive Tab', 'Drawer Project Tab', 'Close Drawer', 'Settings', 'Aura Voice Settings', 'Customize', 'Images Gallery', 'Projects', 'Themes', 'Accounts', 'Model Selector', 'IDE', 'Terminal', 'Notes', 'Files', 'Browser', 'Chat', 'Close Overlays'.")
                        })
                    })
                    put("required", JSONArray().put("screen_name"))
                })
            })

            // 40. answer_chat_question (#9)
            put(JSONObject().apply {
                put("name", "answer_chat_question")
                put("description", "Answers, selects options on, submits, skips, or cancels an active interactive Questionnaire / Choice Card ('Antigravity has a question', 'Standard mode', 'Agent Mode', 'Recommended', 'Submit') inside Aura's chat UI! ALWAYS call this instead of click_ui_element or start_new_chat_task whenever the user selects an option or asks to submit/skip/cancel a chat question.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("answer", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Chosen option label, number, or 'recommended' (e.g. 'Standard mode', '1', 'recommended', 'Agent mode').")
                        })
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply { put("submit"); put("skip"); put("cancel"); put("inspect") })
                            put("description", "Action to perform on the Questionnaire card: 'submit' (default: select option + submit), 'skip', 'cancel', or 'inspect' (read options without submitting).")
                        })
                    })
                    put("required", JSONArray().put("answer"))
                })
            })

            // 41. set_alarm
            put(JSONObject().apply {
                put("name", "set_alarm")
                put("description", "Sets an alarm or countdown timer on the user's phone, or opens existing alarms. Call immediately when user says e.g. 'subah 6 baje ka alarm laga do', '6:30 AM alarm set karo', '10 minute ka timer lagao'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply { put("set_alarm"); put("set_timer"); put("show_alarms") })
                            put("description", "'set_alarm' (default), 'set_timer', or 'show_alarms'.")
                        })
                        put("hour", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "24-hour clock hour (0-23) for set_alarm (e.g. 6 for 6 AM, 18 for 6 PM).")
                        })
                        put("minute", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Minute (0-59) for set_alarm (default 0).")
                        })
                        put("time_text", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional spoken time string e.g. '6:30 AM' or 'subah 7 baje'.")
                        })
                        put("duration_seconds", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Countdown duration in seconds for set_timer (e.g. 300 for 5 min).")
                        })
                        put("label", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional alarm or timer label (e.g. 'Gym', 'Medicine').")
                        })
                    })
                })
            })

            // 42. save_memory
            put(JSONObject().apply {
                put("name", "save_memory")
                put("description", "Saves an important personal fact, preference, date, routine, relationship, reminder, or standing rule into Aura's persistent memory across chats and restarts. Call whenever the user explicitly asks to remember something OR mentions any durable important detail worth remembering.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("fact", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Concise statement of what to remember (e.g. 'User wakes up at 6 AM for gym', 'User likes black theme').")
                        })
                        put("category", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply { put("PERSONAL"); put("PREFERENCE"); put("ROUTINE"); put("CONTACT"); put("PROJECT"); put("NOTE") })
                            put("description", "Memory category.")
                        })
                        put("topic_key", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional short snake_case key to update/merge existing facts on the same topic (e.g. 'user_name', 'wake_time', 'favorite_color').")
                        })
                    })
                    put("required", JSONArray().put("fact"))
                })
            })

            // 43. forget_memory
            put(JSONObject().apply {
                put("name", "forget_memory")
                put("description", "Deletes previously stored memories matching the given keyword or topic when the user asks to forget or remove something.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("query", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Keyword or topic to remove from persistent memory.")
                        })
                    })
                    put("required", JSONArray().put("query"))
                })
            })

            // 43b. read_sms_messages (FoneClaw)
            put(JSONObject().apply {
                put("name", "read_sms_messages")
                put("description", "Reads recent SMS inbox messages safely (OTPs masked/handled carefully) with optional sender/keyword query filter. Requests runtime READ_SMS permission via 1-tap dialog if missing.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("limit", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Max SMS messages to read (default 10).")
                        })
                        put("query", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional sender or body keyword filter.")
                        })
                    })
                })
            })

            // 43c. read_call_logs (FoneClaw)
            put(JSONObject().apply {
                put("name", "read_call_logs")
                put("description", "Reads recent call history (incoming, outgoing, missed) with contact names, durations, and timestamps. Supports filter: 'all', 'missed', 'incoming', 'outgoing'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("limit", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Max call log entries (default 12).")
                        })
                        put("filter", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Filter: 'all', 'missed', 'incoming', or 'outgoing'.")
                        })
                    })
                })
            })

            // 43d. manage_calendar (FoneClaw)
            put(JSONObject().apply {
                put("name", "manage_calendar")
                put("description", "Lists upcoming Android calendar events or creates a new calendar event/reminder. Action: 'list' or 'create'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "'list' (default) or 'create'.")
                        })
                        put("title", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Event title when creating.")
                        })
                        put("hours_from_now", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Start offset in hours for new event (default 24) or days window for listing.")
                        })
                        put("duration_minutes", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Duration in minutes (default 30).")
                        })
                        put("description", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional event notes/description.")
                        })
                        put("days_ahead", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Lookahead days when listing (default 7).")
                        })
                    })
                })
            })

            // 43e. get_device_health (FoneClaw)
            put(JSONObject().apply {
                put("name", "get_device_health")
                put("description", "Returns rich device health diagnostics: free/total storage, available RAM, battery %, temperature, charging state, network transport, and Android API level.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject())
                })
            })

            // 43f. device_permission_audit (Phone-MCP)
            put(JSONObject().apply {
                put("name", "device_permission_audit")
                put("description", "Audits critical Android permissions & services (Accessibility, Notification Listener, Overlay, Storage, Contacts, SMS, Call Log, Calendar, Phone) to report what is granted or missing.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject())
                })
            })

            // 43g. manage_notifications (Phone-MCP)
            put(JSONObject().apply {
                put("name", "manage_notifications")
                put("description", "Dismisses/clears or snoozes active Android status bar notifications matching a keyword or package, or clears dismissible notifications.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "'dismiss' (default) or 'snooze'.")
                        })
                        put("query", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional app name, sender, or text keyword to match (blank matches all dismissible when action='dismiss').")
                        })
                        put("duration_minutes", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Snooze duration in minutes (default 30).")
                        })
                    })
                })
            })

            // 43h. search_device_files (FoneClaw)
            put(JSONObject().apply {
                put("name", "search_device_files")
                put("description", "Searches accessible device Downloads, Documents, Pictures, DCIM, and Projects folders by filename/extension keyword.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("query", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Filename keyword or extension (e.g., 'resume', '.pdf', 'apk').")
                        })
                        put("limit", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Max matching files to return (default 15).")
                        })
                    })
                    put("required", JSONArray().apply { put("query") })
                })
            })

            // 43i. open_latest_screenshot (FoneClaw)
            put(JSONObject().apply {
                put("name", "open_latest_screenshot")
                put("description", "Finds and opens the user's latest screenshot (or recent photo) in Android Gallery/Viewer via MediaStore.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("screenshots_only", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "True to search Screenshots folder/names first (default true).")
                        })
                        put("index", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "0 for latest, 1 for second latest, etc. (default 0).")
                        })
                    })
                })
            })

            // 43i-2. google_maps_navigation (real Google Maps app + in-built browser dual control)
            put(JSONObject().apply {
                put("name", "google_maps_navigation")
                put("description", "Controls REAL Google Maps in BOTH the phone's Google Maps app ('target=app', default when installed) AND Aura's in-built browser ('target=browser' when user says browser/in-built or Maps app is missing). Never mention local/OSM maps. Supports: 'open_app', 'open_browser', 'search_places' (find places/nearby), 'navigate'/'directions' (driving/walking/bicycling/transit/two_wheeler + optional waypoints/origin + auto Start), 'start_navigation' (tap Start in Maps app), 'add_stop' (add stop/waypoint), 'map_layer' (traffic/satellite/terrain/transit/default), 'recenter', 'mute_voice'/'unmute_voice', 'status'/'next_step'/'read_eta' (read live ETA/next turn from Maps screen), and 'stop' (exit navigation).")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "One of: 'open_app', 'open_browser', 'search_places', 'navigate', 'directions', 'start_navigation', 'add_stop', 'map_layer', 'recenter', 'mute_voice', 'unmute_voice', 'next_step', 'status', 'read_eta', 'stop'.")
                        })
                        put("target", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "'app' (real Google Maps app, default when installed) or 'browser' (Google Maps inside Aura's in-built browser).")
                        })
                        put("query", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Place/category search text or stop name (e.g. 'petrol pump', 'ATM', 'Dominos').")
                        })
                        put("destination", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Destination place name or address for navigate/directions.")
                        })
                        put("origin", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional starting place; defaults to current GPS location.")
                        })
                        put("waypoints", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional intermediate stop(s), pipe-separated (e.g. 'HP Petrol Pump|Cafe').")
                        })
                        put("layer", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Map layer for map_layer: 'traffic', 'satellite', 'terrain', 'transit', or 'default'.")
                        })
                        put("mode", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Travel mode: 'driving' (default), 'two_wheeler', 'walking', 'bicycling', or 'transit'.")
                        })
                        put("start_now", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "For app navigate: true (default) launches turn-by-turn navigation directly; false shows route preview.")
                        })
                    })
                })
            })

            // 43i-3. gallery_photos (open/search gallery photos & screenshots)
            put(JSONObject().apply {
                put("name", "gallery_photos")
                put("description", "Opens or searches the user's gallery photos/screenshots on device. Actions: 'latest' (open newest photo or screenshot), 'search' (find by filename/album keyword and open match), 'open_gallery' (open Aura gallery screen). Use for 'gallery kholo', 'latest photo dikhao', 'screenshot dikhao', 'X wali photo dhundo'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "One of: 'latest', 'search', 'open_gallery'.")
                        })
                        put("query", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Photo filename/album keyword for search.")
                        })
                        put("screenshots_only", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "True to look only at screenshots.")
                        })
                        put("index", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "0 for latest, 1 for second latest, etc.")
                        })
                    })
                })
            })

            // 43i-4. trigger_send (inbuilt deterministic Send trigger — zero screenshot guessing)
            put(JSONObject().apply {
                put("name", "trigger_send")
                put("description", "Directly triggers the Send / Submit / Search / Post action in the active external app or Aura's in-app browser WITHOUT taking screenshots or guessing coordinates. Messaging apps (WhatsApp/Instagram/Telegram/SMS/Discord/Gmail) use exact/scored Accessibility Send node first (avoiding newline on Enter) with post-send input-cleared verification; search/other apps use ACTION_IME_ENTER first with Send-node fallback. ALWAYS prefer this after type_text(submit=false) or whenever the user says 'send kar do' / 'bhej de'.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("expected_text", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional text expected to clear from the input box after sending (used to verify honesty).")
                        })
                    })
                })
            })

            // 43i-4b. jarvis_tool (full hidden-Jarvis coding & orchestration suite inside Live Voice Mode)
            put(JSONObject().apply {
                put("name", "jarvis_tool")
                put("description", "Executes ANY advanced coding/orchestration tool from Aura's assistant core directly inside Live Voice Mode (no hidden assistant needed). Pass exact tool_name and optional JSON object string args_json. Available tools — Tasks & Approvals: jarvis_task_start, jarvis_task_list, jarvis_task_get, jarvis_task_reply, jarvis_task_answer, jarvis_task_stop, jarvis_task_open, jarvis_task_close, jarvis_list_permissions, jarvis_resolve_permission, jarvis_stop_all; Missions & Teams: jarvis_mission_set, jarvis_mission_update, jarvis_mission_get, jarvis_team_create, jarvis_team_list, jarvis_team_delete, jarvis_teams, jarvis_teams_send, jarvis_teams_answer; Chats & Models: jarvis_list_chats, jarvis_get_chat, jarvis_read_chat, jarvis_search_chats, jarvis_new_chat, jarvis_send_to_chat, jarvis_stop_chat, jarvis_open_chat, jarvis_rename_chat, jarvis_fork_chat, jarvis_delete_chat, jarvis_list_models, jarvis_set_model, jarvis_set_effort, jarvis_set_thinking, jarvis_set_permission_mode; IDE & GitHub: jarvis_ide_list_projects, jarvis_ide_open_project, jarvis_ide_open_file, jarvis_ide_close_file, jarvis_ide_get_open_files, jarvis_ide_search_code, jarvis_github_status, jarvis_github_list_repos, jarvis_github_clone, jarvis_github_create_repo; System/Usage/Settings/Extensions: jarvis_get_usage, jarvis_get_config, jarvis_get_health, jarvis_get_state, jarvis_get_setting, jarvis_set_setting, jarvis_open_settings, jarvis_open_screen, jarvis_open_url, jarvis_app_guide, jarvis_memory_read, jarvis_memory_write, jarvis_fetch_doc, jarvis_skill_list, jarvis_skill_install, jarvis_slash_list, jarvis_slash_save, jarvis_slash_delete, jarvis_context_list, jarvis_context_save, jarvis_context_delete.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("tool_name", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Exact tool name (e.g. 'jarvis_task_start', 'jarvis_list_permissions', 'jarvis_ide_open_file', 'jarvis_github_clone', 'jarvis_get_usage').")
                        })
                        put("args_json", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "JSON object string of arguments for that tool (e.g. '{\"title\":\"Fix CI\",\"goal\":\"...\",\"agent\":\"claude\"}'). Defaults to '{}'.")
                        })
                    })
                    put("required", JSONArray().put("tool_name"))
                })
            })

            // 43i-5. voice_timer (Live-native cooking/reminder timers announced via Live Voice)
            put(JSONObject().apply {
                put("name", "voice_timer")
                put("description", "Sets, lists, or cancels voice timers inside Live Voice Mode (e.g. '5 minute ka timer lagao', 'chai timer', 'timers dikhao', 'timer cancel karo').")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "One of: 'set', 'list', 'cancel'.")
                        })
                        put("minutes", JSONObject().apply {
                            put("type", "NUMBER")
                            put("description", "Minutes for 'set' (decimals allowed, e.g. 0.5 = 30s).")
                        })
                        put("seconds", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Additional seconds for 'set'.")
                        })
                        put("label", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional label (e.g. 'Chai', 'Laundry', 'Break').")
                        })
                        put("id", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Timer id to cancel.")
                        })
                        put("all", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "True to cancel all active timers.")
                        })
                    })
                    put("required", JSONArray().put("action"))
                })
            })

            // 43i-6. aura_workspace_tools (Teams, missions, persistent memory, app guide, system health)
            put(JSONObject().apply {
                put("name", "aura_workspace_tools")
                put("description", "Unified workspace tools integrated from Aura's assistant core into Live Voice Mode: AI Teams ('teams_overview', 'teams_send', 'teams_answer'), Mission planning ('mission_get', 'mission_set', 'mission_update'), Role teams ('team_list', 'team_create', 'team_delete'), Aura App Guide ('app_guide'), long-term assistant memory ('memory_read', 'memory_write'), system health ('health'), and screen navigation ('open_screen').")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "One of: 'teams_overview', 'teams_send', 'teams_answer', 'mission_get', 'mission_set', 'mission_update', 'team_list', 'team_create', 'team_delete', 'app_guide', 'memory_read', 'memory_write', 'health', 'open_screen'.")
                        })
                        put("to", JSONObject().apply { put("type", "STRING"); put("description", "Target AI team name/id for teams_send.") })
                        put("text", JSONObject().apply { put("type", "STRING"); put("description", "Message or memory text.") })
                        put("title", JSONObject().apply { put("type", "STRING"); put("description", "Optional task title for teams_send.") })
                        put("as_task", JSONObject().apply { put("type", "BOOLEAN"); put("description", "True to dispatch teams_send as a new task.") })
                        put("id", JSONObject().apply { put("type", "STRING"); put("description", "Item id for teams_answer.") })
                        put("reply_action", JSONObject().apply { put("type", "STRING"); put("description", "Action for teams_answer (approve/reject/answer).") })
                        put("goal", JSONObject().apply { put("type", "STRING"); put("description", "Mission goal for mission_set.") })
                        put("done_when", JSONObject().apply { put("type", "STRING"); put("description", "Completion condition for mission_set.") })
                        put("steps", JSONObject().apply { put("type", "STRING"); put("description", "Newline-separated mission steps for mission_set.") })
                        put("step", JSONObject().apply { put("type", "INTEGER"); put("description", "1-based step number for mission_update.") })
                        put("step_status", JSONObject().apply { put("type", "STRING"); put("description", "Step status: 'todo', 'doing', 'done', or 'blocked'.") })
                        put("status", JSONObject().apply { put("type", "STRING"); put("description", "Mission status: 'active', 'done', or 'paused'.") })
                        put("note", JSONObject().apply { put("type", "STRING"); put("description", "Short note for mission_update.") })
                        put("notes", JSONObject().apply { put("type", "STRING"); put("description", "Longer mission notes for mission_update.") })
                        put("autopilot", JSONObject().apply { put("type", "BOOLEAN"); put("description", "Optional autopilot flag for mission_set/update.") })
                        put("name", JSONObject().apply { put("type", "STRING"); put("description", "Role team name for team_create/team_delete.") })
                        put("agent", JSONObject().apply { put("type", "STRING"); put("description", "Agent kind for team_create (antigravity/claude/codex/opencode/dsh/zcode/api_key).") })
                        put("model", JSONObject().apply { put("type", "STRING"); put("description", "Optional model for team_create.") })
                        put("role", JSONObject().apply { put("type", "STRING"); put("description", "Role instructions for team_create.") })
                        put("project", JSONObject().apply { put("type", "STRING"); put("description", "Optional project path/name for team_create.") })
                        put("query", JSONObject().apply { put("type", "STRING"); put("description", "Topic/question for app_guide.") })
                        put("mode", JSONObject().apply { put("type", "STRING"); put("description", "Memory write mode: 'replace' or 'append'.") })
                        put("screen", JSONObject().apply { put("type", "STRING"); put("description", "Screen name for open_screen (chat/ide/terminal/browser/notes/files/settings).") })
                    })
                    put("required", JSONArray().put("action"))
                })
            })

            // 43j. switch_voice (Dynamic live voice switcher)
            put(JSONObject().apply {
                put("name", "switch_voice")
                put("description", "Dynamically switches Aura's live voice and persona right now without restarting the conversation. Call immediately whenever user says 'female voice me baat karo', 'ladki ki awaaz lagao', 'male voice me bolo', or asks for a specific voice (Charon, Orus, Fenrir, Puck, Aoede, Kore, Leda, Zephyr).")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("voice_name", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional specific Gemini voice: Male ('Charon', 'Orus', 'Fenrir', 'Puck') or Female ('Aoede', 'Kore', 'Leda', 'Zephyr').")
                        })
                        put("gender", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "'female' or 'male' when user requests by gender.")
                        })
                    })
                })
            })

            // 43k. set_advanced_mode (3-mode VoiceBridgeMode: normal, advanced, smart_advanced)
            put(JSONObject().apply {
                put("name", "set_advanced_mode")
                put("description", "Switches Voice Mode across 3 bridge modes: 'normal' (direct fast Gemini Live), 'advanced' (direct pure-relay bridge to a chosen Chat Agent + optional model; ask user which agent/model if not specified before switching), and 'smart_advanced' (hands off exclusive mic access to the AgyVoiceCall / Codex calling stack and pauses Gemini Live in the background; saying 'normal mode me aaja' ends the call and resumes Normal Gemini Live automatically). Call when user requests switching voice mode or confirming agent/model.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("enabled", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Legacy flag: true -> 'advanced', false -> 'normal' (ignored when 'mode' is provided).")
                        })
                        put("mode", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Target bridge mode: 'normal', 'advanced', or 'smart_advanced'.")
                        })
                        put("agent", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional confirmed agent name for advanced/smart_advanced mode (e.g. 'antigravity'/'agy', 'codex', 'opencode', 'dsh', 'zcode', 'claude', 'api_key').")
                        })
                        put("model", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional custom model ID or name when user picks a specific model instead of default.")
                        })
                    })
                })
            })

            // 43k-2. voice_call_control (Control background Voice Call settings & UI by voice)
            put(JSONObject().apply {
                put("name", "voice_call_control")
                put("description", "Controls calling & advanced voice options INSIDE the existing Voice Mode live session (no separate Voice Call screen or bubble). Actions: start, status, set_voice, set_language, set_speed (0.75 to 2.0), set_captions (true/false), mute/unmute/toggle_mute, audio_output (speaker/bluetooth/headphones), minimize, end, or open_settings (opens integrated Voice & Calling settings).")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "One of: 'start_background', 'start', 'show', 'maximize', 'minimize', 'end', 'status', 'set_voice', 'set_language', 'set_speed', 'set_captions', 'toggle_mute', 'audio_output', 'open_settings'.")
                        })
                        put("voice", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Voice name for set_voice (e.g. 'Aoede', 'Charon', 'Kore', 'Orus', 'Puck', 'Fenrir', 'Leda', 'Zephyr', 'Tari').")
                        })
                        put("language", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Language tag or name for set_language (e.g. 'auto', 'hi-IN', 'en-IN', 'Hindi', 'English').")
                        })
                        put("speed", JSONObject().apply {
                            put("type", "NUMBER")
                            put("description", "Playback speed for set_speed (0.75, 1.0, 1.25, 1.5).")
                        })
                        put("enabled", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Boolean flag for set_captions.")
                        })
                        put("output", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Audio output target: 'speaker', 'earpiece', 'bluetooth', or 'headphones'.")
                        })
                    })
                    put("required", JSONArray().put("action"))
                })
            })

            // 43l. forward_to_advanced_agent (Route spoken task to the Advanced / Smart Advanced Chat Agent thread)
            put(JSONObject().apply {
                put("name", "forward_to_advanced_agent")
                put("description", "In Advanced mode (all real requests) or Smart Advanced mode (heavy coding/terminal/build/device-inspection/complex multi-step form tasks), forwards the user's request to the selected Chat Agent thread while keeping Voice Mode open. Set interrupt_and_merge=true if the user interrupted an active agent turn with a correction or addition.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("prompt", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "The user's complete spoken request/question faithfully preserved.")
                        })
                        put("agent", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional explicit agent override if user requested a specific agent.")
                        })
                        put("model", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional explicit model ID/name override.")
                        })
                        put("new_chat", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Optional. true ONLY if the user explicitly asks to start a brand-new/fresh chat.")
                        })
                        put("interrupt_and_merge", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Optional. true when user interrupted an active agent run to add/modify instructions; stops active run, combines previous + new instruction, and resends.")
                        })
                    })
                    put("required", JSONArray().put("prompt"))
                })
            })

            // 44. recall_memory
            put(JSONObject().apply {
                put("name", "recall_memory")
                put("description", "Searches Aura's persistent memory for facts/preferences matching a query. Call when the user asks what you remember about a topic.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("query", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Topic or keyword to search memory for. Blank returns most recent.")
                        })
                        put("limit", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Max memories to return (default 10).")
                        })
                    })
                })
            })

            // 45. list_memories
            put(JSONObject().apply {
                put("name", "list_memories")
                put("description", "Lists all facts currently stored in Aura's persistent memory. Call when the user asks what you remember.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("limit", JSONObject().apply {
                            put("type", "INTEGER")
                            put("description", "Max memories to return (default 50).")
                        })
                    })
                })
            })

            // 46. live_data_lookup (Zero-Key Public APIs: Open-Meteo, Frankfurter/Currency-api, CoinGecko, Free Dictionary, Wikipedia, arXiv, Razorpay IFSC, MFAPI, India PIN, OSV, npm, Iconify, USGS Earthquakes, TheMealDB, OpenFoodFacts, Nager.Date, Spaceflight News, Radio Browser, JokeAPI)
            put(JSONObject().apply {
                put("name", "live_data_lookup")
                put("description", "Instant zero-key live & verified public API lookup (<200ms). ALWAYS prefer this BEFORE generic web search for: live weather & AQI ('weather'), currency conversion ('currency'), live crypto price ('crypto'), English dictionary meanings/synonyms ('dictionary'), Wikipedia facts ('wikipedia'), research papers ('arxiv'), Indian IFSC/mutual fund NAV/PIN code ('ifsc', 'mutual_fund', 'pincode', or 'india'), package CVEs ('osv'), npm info ('npm'), SVG icons ('icons'), live earthquakes ('earthquakes'), recipes ('recipe'), barcode food nutrition ('food'), public holidays ('holidays'), space news ('space'), internet radio ('radio'), or clean coding jokes ('joke').")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("category", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply {
                                put("weather"); put("currency"); put("crypto"); put("dictionary"); put("wikipedia")
                                put("arxiv"); put("ifsc"); put("mutual_fund"); put("pincode"); put("india")
                                put("osv"); put("npm"); put("icons"); put("earthquakes"); put("recipe")
                                put("food"); put("holidays"); put("space"); put("radio"); put("joke")
                            })
                            put("description", "Live API category.")
                        })
                        put("query", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "City/lat,lon for weather, conversion text or currency, coin name/symbol, English word, topic, IFSC/PIN/mutual fund name, package name, recipe dish, barcode, or country/station query.")
                        })
                        put("amount", JSONObject().apply {
                            put("type", "NUMBER")
                            put("description", "Optional amount for currency conversion (default 1.0).")
                        })
                        put("from", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional source 3-letter currency code (e.g. 'USD', 'AED').")
                        })
                        put("to", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional target 3-letter currency code (e.g. 'INR').")
                        })
                        put("ecosystem", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional package ecosystem for 'osv': npm, PyPI, Maven, Go, crates.io.")
                        })
                        put("version", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional package version for 'osv' CVE check.")
                        })
                        put("country_code", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional 2-letter ISO country code for 'holidays' or 'radio' (e.g. 'US', 'IN').")
                        })
                    })
                    put("required", JSONArray().apply { put("category"); put("query") })
                })
            })

            // 47. content_studio_action (YouTube Automation Agent + Today Trend Radar)
            put(JSONObject().apply {
                put("name", "content_studio_action")
                put("description", "YouTube & Shorts Content Studio + Real Today Trend Radar. Use `research_today_trends` for 'aaj ka latest trend / today breaking news' (strictly today, NEVER 30-day lookbacks unless requested), `generate_content_plan` / `ingest_url` for YouTube/Shorts script + hooks + SEO pack from any topic or GitHub/web URL (strictly requires approval before publishing), and `list_artifacts` to inspect pending packs.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("action", JSONObject().apply {
                            put("type", "STRING")
                            put("enum", JSONArray().apply {
                                put("research_today_trends"); put("generate_content_plan"); put("ingest_url"); put("list_artifacts")
                            })
                        })
                        put("query_or_url", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Topic, niche, or full URL/GitHub repo link.")
                        })
                        put("recipe", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional recipe: 'ai-tech-digest', 'faceless-history', 'storytime-shorts', 'github-repo-explainer', 'quiz-did-you-know'.")
                        })
                        put("language", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Script/caption language (default 'Hinglish').")
                        })
                        put("include_shorts", JSONObject().apply {
                            put("type", "BOOLEAN")
                            put("description", "Whether to generate 3 Shorts hooks alongside main video beats (default true).")
                        })
                    })
                    put("required", JSONArray().put("action"))
                })
            })

            // 48. get_learned_mistakes & 49. record_user_correction (ECC Instincts / Mistake-Avoidance Memory)
            put(JSONObject().apply {
                put("name", "get_learned_mistakes")
                put("description", "Lists Aura's persisted mistake-avoidance rules and learned user habits (ECC instincts) for an app/task so previous mistakes are never repeated.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("context_filter", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Optional app/domain filter (e.g. 'whatsapp', 'browser', 'youtube', 'global').")
                        })
                    })
                })
            })
            put(JSONObject().apply {
                put("name", "record_user_correction")
                put("description", "Saves an explicit user correction or boundary permanently so Aura never repeats that mistake (e.g. 'bhejo mat', 'screen dekho pehle').")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("context", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "App or domain context ('whatsapp', 'browser', 'global', etc.).")
                        })
                        put("mistake", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Brief description of what went wrong.")
                        })
                        put("avoid_rule", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Actionable rule describing what to avoid and do instead.")
                        })
                    })
                    put("required", JSONArray().put("avoid_rule"))
                })
            })

            // Freefall-style coordinate tools (PRD FR-5; gated by VoiceFeatureFlags snapshot at build time)
            if (VoiceFeatureFlags.coordTools.value) {
                put(JSONObject().apply {
                    put("name", "tap_at")
                    put("description", "Taps a point (x,y in 0-1000 normalized coords of the latest screen frame, origin top-left). Always pass expected_label for icons/buttons (e.g. 'Like', 'Send') and expected_result for navigation goals (e.g. 'Messages'). Freshness-gated and target-risk checked: HIGH-risk targets (Send/Pay/Delete/Buy) return status=needs_confirmation — read back and ask user yes before retrying the IDENTICAL call. Never claim tapped unless status=success (verified=true).")
                    put("parameters", JSONObject().apply {
                        put("type", "OBJECT")
                        put("properties", JSONObject().apply {
                            put("x", JSONObject().apply {
                                put("type", "INTEGER")
                                put("description", "Normalized X coordinate 0-1000 from latest frame.")
                            })
                            put("y", JSONObject().apply {
                                put("type", "INTEGER")
                                put("description", "Normalized Y coordinate 0-1000 from latest frame.")
                            })
                            put("expected_label", JSONObject().apply {
                                put("type", "STRING")
                                put("description", "Label expected at that point (e.g. 'Like', 'Settings', 'Send').")
                            })
                            put("expected_result", JSONObject().apply {
                                put("type", "STRING")
                                put("description", "Expected post-tap screen text/title (e.g. 'Messages', sender name).")
                            })
                            put("expected_app", JSONObject().apply {
                                put("type", "STRING")
                                put("description", "Optional expected foreground app/package hint.")
                            })
                            put("goal", JSONObject().apply {
                                put("type", "STRING")
                                put("description", "Brief goal for this tap.")
                            })
                        })
                        put("required", JSONArray().put("x").put("y"))
                    })
                })

                put(JSONObject().apply {
                    put("name", "swipe_at")
                    put("description", "Swipes between normalized 0-1000 coordinates (x1,y1 -> x2,y2) on the latest screen frame.")
                    put("parameters", JSONObject().apply {
                        put("type", "OBJECT")
                        put("properties", JSONObject().apply {
                            put("x1", JSONObject().apply { put("type", "INTEGER"); put("description", "Start X (0-1000).") })
                            put("y1", JSONObject().apply { put("type", "INTEGER"); put("description", "Start Y (0-1000).") })
                            put("x2", JSONObject().apply { put("type", "INTEGER"); put("description", "End X (0-1000).") })
                            put("y2", JSONObject().apply { put("type", "INTEGER"); put("description", "End Y (0-1000).") })
                            put("duration_ms", JSONObject().apply { put("type", "INTEGER"); put("description", "Swipe duration 300-1200ms (default 450).") })
                            put("expected_app", JSONObject().apply { put("type", "STRING"); put("description", "Optional foreground app hint.") })
                            put("expected_result", JSONObject().apply { put("type", "STRING"); put("description", "Optional expected post-swipe text.") })
                        })
                        put("required", JSONArray().put("x1").put("y1").put("x2").put("y2"))
                    })
                })

                put(JSONObject().apply {
                    put("name", "long_press_at")
                    put("description", "Long-presses at normalized 0-1000 coordinate (x,y) on the latest screen frame. Never LOW risk; sensitive targets require confirmation readback.")
                    put("parameters", JSONObject().apply {
                        put("type", "OBJECT")
                        put("properties", JSONObject().apply {
                            put("x", JSONObject().apply { put("type", "INTEGER"); put("description", "Normalized X (0-1000).") })
                            put("y", JSONObject().apply { put("type", "INTEGER"); put("description", "Normalized Y (0-1000).") })
                            put("duration_ms", JSONObject().apply { put("type", "INTEGER"); put("description", "Hold duration 400-1500ms (default 600).") })
                            put("expected_label", JSONObject().apply { put("type", "STRING"); put("description", "Expected label under the point.") })
                            put("expected_result", JSONObject().apply { put("type", "STRING"); put("description", "Expected post-hold screen result.") })
                            put("expected_app", JSONObject().apply { put("type", "STRING"); put("description", "Optional expected foreground app hint.") })
                        })
                        put("required", JSONArray().put("x").put("y"))
                    })
                })
            }

            // Click-through ink overlay tools (PRD FR-8 / FR-8A; gated by VoiceFeatureFlags snapshot)
            if (VoiceFeatureFlags.inkOverlay.value) {
                put(JSONObject().apply {
                    put("name", "draw_text")
                    put("description", "Draws a non-touchable rounded text card on screen (0-1000 normalized coords, origin top-left). Colors: red, green, blue, yellow, white, black, orange, cyan. Sizes: S, M, L.")
                    put("parameters", JSONObject().apply {
                        put("type", "OBJECT")
                        put("properties", JSONObject().apply {
                            put("text", JSONObject().apply { put("type", "STRING"); put("description", "Short text to display (max 240 chars).") })
                            put("x", JSONObject().apply { put("type", "INTEGER"); put("description", "Card top-left X (0-1000).") })
                            put("y", JSONObject().apply { put("type", "INTEGER"); put("description", "Card top-left Y (0-1000).") })
                            put("color", JSONObject().apply { put("type", "STRING"); put("description", "Named color only (default yellow).") })
                            put("size", JSONObject().apply { put("type", "STRING"); put("description", "Text size: S, M (default), or L.") })
                        })
                        put("required", JSONArray().put("text").put("x").put("y"))
                    })
                })

                put(JSONObject().apply {
                    put("name", "draw_box")
                    put("description", "Draws a non-touchable outline box on screen using normalized 0-1000 coordinates.")
                    put("parameters", JSONObject().apply {
                        put("type", "OBJECT")
                        put("properties", JSONObject().apply {
                            put("x1", JSONObject().apply { put("type", "INTEGER") })
                            put("y1", JSONObject().apply { put("type", "INTEGER") })
                            put("x2", JSONObject().apply { put("type", "INTEGER") })
                            put("y2", JSONObject().apply { put("type", "INTEGER") })
                            put("color", JSONObject().apply { put("type", "STRING") })
                            put("size", JSONObject().apply { put("type", "STRING") })
                        })
                        put("required", JSONArray().put("x1").put("y1").put("x2").put("y2"))
                    })
                })

                put(JSONObject().apply {
                    put("name", "draw_highlight")
                    put("description", "Draws a non-touchable ellipse highlight centered at (x,y) in 0-1000 normalized coords.")
                    put("parameters", JSONObject().apply {
                        put("type", "OBJECT")
                        put("properties", JSONObject().apply {
                            put("x", JSONObject().apply { put("type", "INTEGER") })
                            put("y", JSONObject().apply { put("type", "INTEGER") })
                            put("w_norm", JSONObject().apply { put("type", "INTEGER") })
                            put("h_norm", JSONObject().apply { put("type", "INTEGER") })
                            put("color", JSONObject().apply { put("type", "STRING") })
                        })
                        put("required", JSONArray().put("x").put("y"))
                    })
                })

                if (VoiceFeatureFlags.animatedInk.value) {
                    put(JSONObject().apply {
                        put("name", "draw_arrow")
                        put("description", "Draws an animated arrow pointing from (x1,y1) to (x2,y2) in normalized 0-1000 coords.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("x1", JSONObject().apply { put("type", "INTEGER") })
                                put("y1", JSONObject().apply { put("type", "INTEGER") })
                                put("x2", JSONObject().apply { put("type", "INTEGER") })
                                put("y2", JSONObject().apply { put("type", "INTEGER") })
                                put("color", JSONObject().apply { put("type", "STRING") })
                                put("size", JSONObject().apply { put("type", "STRING") })
                            })
                            put("required", JSONArray().put("x1").put("y1").put("x2").put("y2"))
                        })
                    })
                }

                put(JSONObject().apply {
                    put("name", "clear_ink")
                    put("description", "Clears all drawn ink marks from the screen immediately.")
                    put("parameters", JSONObject().apply {
                        put("type", "OBJECT")
                        put("properties", JSONObject())
                    })
                })

                put(JSONObject().apply {
                    put("name", "visual_explain")
                    put("description", "Shows a rich interactive frosted-glass Visual Explainer overlay (6 modes: concept_cards, step_flow, compare_table, key_facts, screen_tour synced with on-screen spotlight/arrows, quiz_check). Use this whenever explaining a concept, workflow, comparison, screen guide, or step-by-step topic visually while speaking. Supports action='show'|'next'|'prev'|'jump'|'reveal'|'close'.")
                    put("parameters", JSONObject().apply {
                        put("type", "OBJECT")
                        put("properties", JSONObject().apply {
                            put("action", JSONObject().apply { put("type", "STRING"); put("description", "show | next | prev | jump | reveal | close") })
                            put("title", JSONObject().apply { put("type", "STRING") })
                            put("subtitle", JSONObject().apply { put("type", "STRING") })
                            put("mode", JSONObject().apply { put("type", "STRING"); put("description", "concept_cards | step_flow | compare_table | key_facts | screen_tour | quiz_check") })
                            put("left_header", JSONObject().apply { put("type", "STRING") })
                            put("right_header", JSONObject().apply { put("type", "STRING") })
                            put("step_index", JSONObject().apply { put("type", "INTEGER"); put("description", "1-based step index when action='jump'") })
                            put("steps", JSONObject().apply {
                                put("type", "ARRAY")
                                put("items", JSONObject().apply {
                                    put("type", "OBJECT")
                                    put("properties", JSONObject().apply {
                                        put("badge", JSONObject().apply { put("type", "STRING") })
                                        put("title", JSONObject().apply { put("type", "STRING") })
                                        put("detail", JSONObject().apply { put("type", "STRING") })
                                        put("highlight", JSONObject().apply { put("type", "STRING") })
                                        put("example", JSONObject().apply { put("type", "STRING") })
                                        put("left", JSONObject().apply { put("type", "STRING") })
                                        put("right", JSONObject().apply { put("type", "STRING") })
                                        put("answer", JSONObject().apply { put("type", "STRING") })
                                        put("color", JSONObject().apply { put("type", "STRING") })
                                        put("box_norm", JSONObject().apply {
                                            put("type", "ARRAY")
                                            put("items", JSONObject().apply { put("type", "INTEGER") })
                                            put("description", "[x1, y1, x2, y2] in 0..1000 coords for screen_tour spotlight")
                                        })
                                        put("arrow_from", JSONObject().apply {
                                            put("type", "ARRAY")
                                            put("items", JSONObject().apply { put("type", "INTEGER") })
                                            put("description", "[x, y] arrow tail in 0..1000 coords")
                                        })
                                    })
                                })
                            })
                        })
                    })
                })

                put(JSONObject().apply {
                    put("name", "touch_protection")
                    put("description", "Enables or disables OLED Touch Protection (Pocket Mode) overlay that blocks all accidental pocket touches while keeping screen, media, and Aura AI active. User can manually unlock by sliding the handle right. action='enable'|'disable'|'status'.")
                    put("parameters", JSONObject().apply {
                        put("type", "OBJECT")
                        put("properties", JSONObject().apply {
                            put("action", JSONObject().apply { put("type", "STRING"); put("description", "enable | disable | status") })
                        })
                    })
                })

                // Voice control: sleep, focus, ignore_input
                put(JSONObject().apply {
                    put("name", "go_to_sleep")
                    put("description", "Puts Aura voice into SLEEPING mode immediately. Use when the user says 'chup ho jao', 'abhi mat bolo', 'go to sleep', or asks Aura to stay quiet. Aura stops listening/sending audio until the wake word is spoken again.")
                    put("parameters", JSONObject().apply { put("type", "OBJECT"); put("properties", JSONObject()) })
                })
                put(JSONObject().apply {
                    put("name", "set_focus")
                    put("description", "Restricts Aura's replies to a specific target (a person, app, or topic). While focus is active only turns addressed to that target are answered; everything else is ignored.")
                    put("parameters", JSONObject().apply {
                        put("type", "OBJECT")
                        put("properties", JSONObject().apply {
                            put("target", JSONObject().apply { put("type", "STRING"); put("description", "Focus target, e.g. 'Rahul', 'WhatsApp', 'physics homework'.") })
                            put("rule", JSONObject().apply { put("type", "STRING"); put("description", "Optional rule, e.g. 'only answer Rahul's questions'.") })
                        })
                        put("required", JSONArray().put("target"))
                    })
                })
                put(JSONObject().apply {
                    put("name", "clear_focus")
                    put("description", "Clears the active focus target so Aura answers everyone again.")
                    put("parameters", JSONObject().apply { put("type", "OBJECT"); put("properties", JSONObject()) })
                })
                put(JSONObject().apply {
                    put("name", "ignore_input")
                    put("description", "Marks the current user turn as not addressed to the assistant (background/TV/other person) and skips it. If this turn interrupted the assistant mid-answer, set interrupted=true so Aura finishes the interrupted answer.")
                    put("parameters", JSONObject().apply {
                        put("type", "OBJECT")
                        put("properties", JSONObject().apply {
                            put("reason", JSONObject().apply { put("type", "STRING"); put("description", "Why the input is ignored.") })
                            put("interrupted", JSONObject().apply { put("type", "BOOLEAN"); put("description", "True if the ignored turn interrupted Aura while speaking.") })
                        })
                    })
                })
            }
        }
    }

    private fun handleIncomingMessage(jsonText: String) {
        try {
            val json = JSONObject(jsonText)

            if (json.has("error")) {
                val errObj = json.optJSONObject("error")
                val errMsg = errObj?.optString("message", "") ?: json.optString("error", "Unknown error")
                val errCode = errObj?.optInt("code", 0) ?: 0
                Log.e(TAG, "Server error: code=$errCode, message=$errMsg")

                val isApiKey = errMsg.contains("API_KEY_INVALID", ignoreCase = true) ||
                               errMsg.contains("API key not valid", ignoreCase = true) ||
                               errCode == 400 || errCode == 403
                val isQuota = errMsg.contains("RESOURCE_EXHAUSTED", ignoreCase = true) ||
                              errMsg.contains("quota", ignoreCase = true) ||
                              errCode == 429
                if (isApiKey) {
                    listener.onError("Invalid API Key: $errMsg", isFatal = true, errorCode = "API_KEY_INVALID")
                    listener.onConnectionStateChanged("ERROR • INVALID KEY")
                } else if (isQuota) {
                    listener.onError("API Quota Exceeded: $errMsg", isFatal = true, errorCode = "QUOTA_EXCEEDED")
                    listener.onConnectionStateChanged("ERROR • QUOTA EXCEEDED")
                } else {
                    listener.onError("Gemini Error ($errCode): $errMsg", isFatal = false)
                }
                return
            }

            val resumeUpdate = json.optJSONObject("sessionResumptionUpdate")
            if (resumeUpdate != null) {
                val newHandle = resumeUpdate.optString("newHandle", "")
                val resumable = resumeUpdate.optBoolean("resumable", false)
                if (resumable && newHandle.isNotBlank()) {
                    sessionResumeHandle = newHandle
                    VoiceDiagnostics.logVoice('D', "ws_resume_handle_saved len=${newHandle.length}")
                } else if (!resumable) {
                    sessionResumeHandle = null
                    VoiceDiagnostics.logVoice('D', "ws_resume_handle_marked_not_resumable")
                }
            }

            val goAway = json.optJSONObject("goAway")
            if (goAway != null) {
                val timeLeft = goAway.optString("timeLeft", "")
                Log.i(TAG, "Server sent goAway (timeLeft=$timeLeft); reconnecting with resume handle")
                VoiceDiagnostics.logVoice('W', "ws_go_away timeLeft=$timeLeft")
                if (!goAwayRequested && !isManuallyStopped.get()) {
                    goAwayRequested = true
                    runCatching { webSocket?.close(1000, "Server goAway") }
                    // If the server does not close promptly, force a reconnect without waiting.
                    scheduleReconnect()
                }
                return
            }

            if (json.has("setupComplete")) {
                Log.i(TAG, "Setup completed handshake received (compatTier=$setupCompatTier). Session LIVE!")
                consecutiveReconnects = 0
                val isReconnect = hasCompletedInitialSetup.getAndSet(true)
                if (!isSetupComplete.getAndSet(true)) {
                    listener.onConnectionStateChanged("LIVE")
                    startSessionRenewal()
                    if (isReconnect) {
                        val ctx = reconnectContextProvider?.invoke()
                        if (!ctx.isNullOrBlank()) {
                            sendExactDirectiveUpdate(ctx, turnComplete = false)
                        }
                    }
                    val postSwitch = pendingVoiceSwitchDirective
                    pendingVoiceSwitchDirective = null
                    if (!postSwitch.isNullOrBlank()) {
                        sendExactDirectiveUpdate(postSwitch, turnComplete = true)
                    }
                }
                return
            }

            if (!isSetupComplete.get() && (json.has("serverContent") || json.has("toolCall"))) {
                consecutiveReconnects = 0
                val isReconnect = hasCompletedInitialSetup.getAndSet(true)
                isSetupComplete.set(true)
                listener.onConnectionStateChanged("LIVE")
                startSessionRenewal()
                if (isReconnect) {
                    val ctx = reconnectContextProvider?.invoke()
                    if (!ctx.isNullOrBlank()) {
                        sendExactDirectiveUpdate(ctx, turnComplete = false)
                    }
                }
                val postSwitch = pendingVoiceSwitchDirective
                pendingVoiceSwitchDirective = null
                if (!postSwitch.isNullOrBlank()) {
                    sendExactDirectiveUpdate(postSwitch, turnComplete = true)
                }
            }

            val topToolCall = json.optJSONObject("toolCall")
            if (topToolCall != null) {
                val functionCalls = topToolCall.optJSONArray("functionCalls")
                if (functionCalls != null) {
                    val batch = mutableListOf<ToolCallItem>()
                    for (i in 0 until functionCalls.length()) {
                        val call = functionCalls.getJSONObject(i)
                        val name = call.optString("name", "")
                        val id = call.optString("id", "")
                        val args = call.optJSONObject("args") ?: JSONObject()
                        if (name.isNotEmpty()) {
                            Log.i(TAG, "Tool call [${i + 1}/${functionCalls.length()}]: $name (id=$id)")
                            batch.add(ToolCallItem(id = id, name = name, args = args))
                        }
                    }
                    if (batch.isNotEmpty()) {
                        listener.onToolCallsBatch(batch)
                    }
                }
                return
            }

            val serverContent = json.optJSONObject("serverContent")
            if (serverContent != null) {
                val scToolCall = serverContent.optJSONObject("toolCall")
                if (scToolCall != null) {
                    val functionCalls = scToolCall.optJSONArray("functionCalls")
                    if (functionCalls != null) {
                        val batch = mutableListOf<ToolCallItem>()
                        for (i in 0 until functionCalls.length()) {
                            val call = functionCalls.getJSONObject(i)
                            val name = call.optString("name", "")
                            val id = call.optString("id", "")
                            val args = call.optJSONObject("args") ?: JSONObject()
                            if (name.isNotEmpty()) {
                                Log.i(TAG, "Tool call (serverContent) [${i + 1}/${functionCalls.length()}]: $name (id=$id)")
                                batch.add(ToolCallItem(id = id, name = name, args = args))
                            }
                        }
                        if (batch.isNotEmpty()) {
                            listener.onToolCallsBatch(batch)
                        }
                    }
                }

                val inputTrans = serverContent.optJSONObject("inputTranscription")
                if (inputTrans != null) {
                    var userText = inputTrans.optString("text", "").trim()
                    if (userText.isEmpty()) {
                        val parts = inputTrans.optJSONArray("parts")
                        if (parts != null) {
                            val sb = StringBuilder()
                            for (p in 0 until parts.length()) {
                                sb.append(parts.optJSONObject(p)?.optString("text", "") ?: "")
                            }
                            userText = sb.toString().trim()
                        }
                    }
                    if (userText.isNotBlank()) {
                        listener.onUserTextReceived(userText)
                    }
                }

                var hasOutputTranscriptionText = false
                val outputTrans = serverContent.optJSONObject("outputTranscription")
                if (outputTrans != null) {
                    var outText = outputTrans.optString("text", "")
                    if (outText.isEmpty()) {
                        val parts = outputTrans.optJSONArray("parts")
                        if (parts != null) {
                            val sb = StringBuilder()
                            for (p in 0 until parts.length()) {
                                sb.append(parts.optJSONObject(p)?.optString("text", "") ?: "")
                            }
                            outText = sb.toString()
                        }
                    }
                    if (outText.isNotEmpty()) {
                        hasOutputTranscriptionText = true
                        val isJunkSilence = com.example.gemini.data.prompt.ThoughtLeakFilter.isJunkSilenceReply(outText)
                        if (!isJunkSilence &&
                            !com.example.gemini.data.prompt.ThoughtLeakFilter.isPureThoughtLeakChunk(outText)
                        ) {
                            listener.onAssistantTextReceived(outText)
                        }
                    }
                }

                if (serverContent.optBoolean("interrupted", false)) {
                    Log.d(TAG, "Server signaled turn interrupted")
                    listener.onInterrupted()
                }

                val modelTurn = serverContent.optJSONObject("modelTurn")
                if (modelTurn != null) {
                    val parts = modelTurn.optJSONArray("parts")
                    if (parts != null) {
                        for (i in 0 until parts.length()) {
                            val part = parts.getJSONObject(i)
                            val isThought = part.optBoolean("thought", false)
                            if (isThought) continue

                            val text = part.optString("text", "")
                            val isJunkReply = text.isNotEmpty() &&
                                com.example.gemini.data.prompt.ThoughtLeakFilter.isJunkSilenceReply(text)
                            val isThinkingLeak = (text.startsWith("**") && (
                                text.contains("thinking", ignoreCase = true) ||
                                text.contains("crafting", ignoreCase = true) ||
                                text.contains("formulating", ignoreCase = true) ||
                                text.contains("assessing", ignoreCase = true) ||
                                text.contains("planning", ignoreCase = true)
                            )) || com.example.gemini.data.prompt.ThoughtLeakFilter.isPureThoughtLeakChunk(text)
                            if (text.isNotEmpty() && !isThinkingLeak && !isJunkReply && !hasOutputTranscriptionText) {
                                listener.onAssistantTextReceived(text)
                            }

                            val inlineData = part.optJSONObject("inlineData")
                            if (inlineData != null) {
                                val base64Data = inlineData.optString("data", "")
                                if (base64Data.length > 8) {
                                    val pcmBytes = Base64.decode(base64Data, Base64.DEFAULT)
                                    if (pcmBytes.size >= 16) {
                                        val validLen = pcmBytes.size and 1.inv()
                                        val aligned = if (validLen == pcmBytes.size) pcmBytes else pcmBytes.copyOf(validLen)
                                        listener.onAudioDataReceived(aligned)
                                    }
                                }
                            }
                        }
                    }
                }

                val isTurnDone = serverContent.optBoolean("turnComplete", false) ||
                                 serverContent.optBoolean("generationComplete", false) ||
                                 serverContent.optBoolean("endOfTurn", false)
                if (isTurnDone) {
                    Log.d(TAG, "Server signaled turnComplete")
                    listener.onTurnCompleted()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing server message: ${e.message}", e)
        }
    }

    fun sendToolResponse(callId: String, functionName: String, result: JSONObject) {
        try {
            val responses = JSONArray().put(JSONObject().apply {
                put("id", callId)
                put("name", functionName)
                put("response", result)
            })
            sendToolResponses(responses)
        } catch (e: Exception) {
            Log.e(TAG, "sendToolResponse failed: ${e.message}", e)
        }
    }

    fun sendToolResponses(functionResponses: JSONArray) {
        try {
            val msg = JSONObject().apply {
                put("tool_response", JSONObject().apply {
                    put("function_responses", functionResponses)
                })
            }
            sendSerialized(msg.toString())
            Log.d(TAG, "Sent batched tool_response (${functionResponses.length()} items)")
        } catch (e: Exception) {
            Log.e(TAG, "sendToolResponses failed: ${e.message}", e)
        }
    }

    /**
     * Pushes a proactive system status update into the active Gemini Live Bidi session
     * so the assistant announces live progress or completion to the user without waiting
     * for the user to ask "ab kya status hai?".
     */
    fun sendSystemStatusUpdate(statusMessage: String, turnComplete: Boolean = true) {
        if (!isConnected.get() || !isSetupComplete.get() || statusMessage.isBlank()) return
        try {
            val msg = JSONObject().apply {
                put("client_content", JSONObject().apply {
                    put("turns", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().apply {
                            put("text", "[PROACTIVE_STATUS_UPDATE - Speak a brief 1-sentence Hindi/Hinglish status update to the user right now]: $statusMessage")
                        }))
                    }))
                    put("turn_complete", turnComplete)
                })
            }
            sendSerialized(msg.toString())
            Log.i(TAG, "Sent proactive status update to Gemini Live: $statusMessage")
        } catch (e: Exception) {
            Log.e(TAG, "sendSystemStatusUpdate failed: ${e.message}", e)
        }
    }

    /**
     * Sends an exact system directive turn without forcing single-sentence truncation
     * (used by NotificationPipeline readouts and complete CA agent relays).
     */
    fun sendExactDirectiveUpdate(directiveText: String, turnComplete: Boolean = true) {
        if (!isConnected.get() || !isSetupComplete.get() || directiveText.isBlank()) return
        try {
            val msg = JSONObject().apply {
                put("client_content", JSONObject().apply {
                    put("turns", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().apply {
                            put("text", directiveText)
                        }))
                    }))
                    put("turn_complete", turnComplete)
                })
            }
            sendSerialized(msg.toString())
            VoiceDiagnostics.logVoice('I', "ws_send directive turnComplete=$turnComplete len=${directiveText.length}")
        } catch (e: Exception) {
            Log.e(TAG, "sendExactDirectiveUpdate failed: ${e.message}", e)
        }
    }

    /**
     * Sends a plain typed user turn into the active Gemini Live session (used by Voice Mode's
     * built-in keyboard + confirmation Send button and trailing wake-phrase commands).
     */
    fun sendUserTextTurn(text: String, turnComplete: Boolean = true): Boolean {
        val clean = text.trim()
        if (!isConnected.get() || !isSetupComplete.get() || clean.isEmpty()) return false
        return try {
            val msg = JSONObject().apply {
                put("client_content", JSONObject().apply {
                    put("turns", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().apply {
                            put("text", clean)
                        }))
                    }))
                    put("turn_complete", turnComplete)
                })
            }
            val ok = sendSerialized(msg.toString())
            VoiceDiagnostics.logVoice('I', "ws_send user_text turnComplete=$turnComplete len=${clean.length} ok=$ok")
            ok
        } catch (e: Exception) {
            Log.e(TAG, "sendUserTextTurn failed: ${e.message}", e)
            false
        }
    }

    fun sendActivityStart() {
        if (!isConnected.get() || !isSetupComplete.get() || !isManualActivityControlActive()) return
        try {
            sendSerialized("""{"realtimeInput":{"activityStart":{}}}""")
            VoiceDiagnostics.logVoice('D', "ws_send activityStart")
        } catch (e: Exception) {
            Log.e(TAG, "sendActivityStart failed: ${e.message}")
        }
    }

    fun sendActivityEnd() {
        if (!isConnected.get() || !isSetupComplete.get() || !isManualActivityControlActive()) return
        try {
            sendSerialized("""{"realtimeInput":{"activityEnd":{}}}""")
            VoiceDiagnostics.logVoice('D', "ws_send activityEnd")
        } catch (e: Exception) {
            Log.e(TAG, "sendActivityEnd failed: ${e.message}")
        }
    }

    fun sendAudioChunk(pcm16k: ByteArray) {
        if (!isConnected.get() || !isSetupComplete.get() || pcm16k.isEmpty()) return
        val ws = webSocket ?: return
        if (ws.queueSize() > wsQueueDropThresholdBytes) {
            Log.w(TAG, "Dropping audio chunk: outbound queue=${ws.queueSize()} bytes")
            return
        }

        try {
            val base64Audio = Base64.encodeToString(pcm16k, Base64.NO_WRAP)
            val json = "{\"realtimeInput\":{\"audio\":{\"mimeType\":\"audio/pcm;rate=16000\",\"data\":\"$base64Audio\"}}}"
            sendSerialized(json, ws)
        } catch (e: Exception) {
            Log.e(TAG, "Error sending audio chunk: ${e.message}")
        }
    }

    private var mediaChunksSent = 0
    private val lastVideoFrameSentAt = AtomicLong(0L)

    fun sendMediaChunk(jpegBytes: ByteArray, forceImmediate: Boolean = false) {
        if (!isConnected.get() || !isSetupComplete.get() || jpegBytes.isEmpty()) return
        val ws = webSocket ?: return
        if (ws.queueSize() > wsQueueDropThresholdBytes) {
            VoiceDiagnostics.incCounter("frame_dropped_queue")
            return
        }

        val now = android.os.SystemClock.elapsedRealtime()
        val minGap = if (forceImmediate) 120L else 1000L
        while (true) {
            val previous = lastVideoFrameSentAt.get()
            if (now - previous < minGap) {
                VoiceDiagnostics.incCounter("frame_dropped_throttle")
                return
            }
            if (lastVideoFrameSentAt.compareAndSet(previous, now)) break
        }
        try {
            val base64Image = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            val json = "{\"realtimeInput\":{\"video\":{\"mimeType\":\"image/jpeg\",\"data\":\"$base64Image\"}}}"
            sendSerialized(json, ws)
            mediaChunksSent++
            runCatching { onMediaFrameSent?.invoke(forceImmediate) }
            if (mediaChunksSent % 10 == 1) {
                Log.i(TAG, "Sent video frame #$mediaChunksSent to Gemini Live (${jpegBytes.size / 1024} KB)")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error sending media chunk: ${e.message}")
        }
    }

    private fun startSessionRenewal() {
        sessionRenewalJob?.cancel()
        sessionRenewalJob = coroutineScope?.launch(Dispatchers.IO) {
            delay(GeminiConstants.SESSION_RENEWAL_MS)
            if (isActive && !isManuallyStopped.get()) {
                Log.d(TAG, "9-minute session threshold reached. Seamlessly renewing session...")
                webSocket?.close(1000, "Session renewal")
            }
        }
    }

    private fun reconnectStatusLabel(closeCode: Int): String {
        val nextAttempt = consecutiveReconnects + 1
        return if (nextAttempt >= 2 && closeCode != 0 && closeCode != 1000) {
            "RECONNECTING ($closeCode)..."
        } else {
            "RECONNECTING..."
        }
    }

    private fun scheduleReconnect() {
        reconnectJob?.cancel()
        if (isManuallyStopped.get()) return
        val attempt = consecutiveReconnects
        consecutiveReconnects = attempt + 1
        // Exponential backoff capped at 30s with small jitter so repeated pre-setup closes never hammer Gemini.
        val baseBackoffMs = minOf(30_000L, VoiceConfig.SESSION_RECONNECT_BASE_DELAY_MS * (1L shl attempt.coerceIn(0, 5)))
        val backoffMs = baseBackoffMs + kotlin.random.Random.nextLong(0L, 400L)
        Log.w(TAG, "Scheduling WebSocket reconnect attempt=${attempt + 1} in ${backoffMs}ms (tier=$setupCompatTier)")
        reconnectJob = coroutineScope?.launch(Dispatchers.IO) {
            delay(backoffMs)
            if (!isManuallyStopped.get()) {
                Log.i(TAG, "Attempting auto-reconnect (attempt=${attempt + 1}, backoff=${backoffMs}ms)...")
                initiateConnection()
            }
        }
    }

    private fun stopTimers() {
        sessionRenewalJob?.cancel()
        sessionRenewalJob = null
    }

    fun disconnect() {
        isManuallyStopped.set(true)
        stopTimers()
        reconnectJob?.cancel()
        reconnectJob = null
        isConnectingSocket.set(false)
        isConnected.set(false)
        isSetupComplete.set(false)
        sessionResumeHandle = null
        goAwayRequested = false

        try {
            webSocket?.close(1000, "Client stopped session")
        } catch (e: Exception) {
            Log.e(TAG, "Error closing webSocket: ${e.message}")
        } finally {
            webSocket = null
        }
        listener.onConnectionStateChanged("OFFLINE")
    }
}
