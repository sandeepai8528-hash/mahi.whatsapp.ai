package com.sandeep.maya

import android.Manifest
import android.app.Notification
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

class MayaWaListener : NotificationListenerService(), TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speechRecognizer: SpeechRecognizer? = null
    private var isListening = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private val pendingMessages = ArrayDeque<PendingWaMessage>()
    private var awaitingConfirmation = false
    private var lastSpokenKey: String? = null
    private var lastSpokenAt = 0L
    private var mutedContacts: Set<String> = emptySet()

    data class PendingWaMessage(
        val sender: String,
        val body: String,
        val packageName: String
    )

    companion object {
        private val ALLOWED_PACKAGES = setOf(
            "com.whatsapp",
            "com.whatsapp.w4b"
        )
        const val ACTION_VOICE_DECISION = "com.sandeep.maya.ACTION_VOICE_DECISION"
        const val EXTRA_DECISION = "decision"
        private const val DEDUP_WINDOW_MS = 10_000L
        private const val PROMPT_UTTERANCE_ID = "maya_ask_confirmation"

        private const val SILENT_HOURS_ENABLED = true
        private const val SILENT_START_HOUR = 23
        private const val SILENT_END_HOUR = 7
    }

    override fun onCreate() {
        super.onCreate()
        mutedContacts = loadMutedContacts()
        tts = TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val hindi = Locale("hi", "IN")
            tts?.language = if (tts?.isLanguageAvailable(hindi) == TextToSpeech.LANG_AVAILABLE) {
                hindi
            } else {
                Locale.US
            }
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) {
                    if (utteranceId == PROMPT_UTTERANCE_ID && awaitingConfirmation) {
                        mainHandler.postDelayed({ startVoiceDecisionListener() }, 250L)
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) = Unit
            })
            ttsReady = true
        }
    }

    private fun loadMutedContacts(): Set<String> {
        val result = mutableSetOf<String>()
        try {
            val raw = assets.open("contacts.json").bufferedReader().use { it.readText() }.trim()
            if (raw.isEmpty()) return emptySet()

            fun collectFromArray(arr: JSONArray?) {
                if (arr == null) return
                for (i in 0 until arr.length()) {
                    val item = arr.opt(i)
                    when (item) {
                        is String -> item.trim().lowercase(Locale.ROOT).takeIf { it.isNotEmpty() }?.let(result::add)
                        is JSONObject -> {
                            val isMuted = item.optBoolean("muted", false) || item.optBoolean("mute", false)
                            val name = (item.optString("name", "").ifBlank { item.optString("contact", "") })
                                .trim().lowercase(Locale.ROOT)
                            if (isMuted && name.isNotEmpty()) result.add(name)
                        }
                    }
                }
            }

            if (raw.startsWith("[")) {
                collectFromArray(JSONArray(raw))
            } else if (raw.startsWith("{")) {
                val obj = JSONObject(raw)
                collectFromArray(obj.optJSONArray("muted"))
                collectFromArray(obj.optJSONArray("muted_contacts"))
                collectFromArray(obj.optJSONArray("contacts"))
            }
        } catch (_: Exception) {
            return emptySet()
        }
        return result
    }

    private fun isMutedContact(sender: String): Boolean {
        val normalized = sender.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty() || mutedContacts.isEmpty()) return false
        return mutedContacts.any { normalized == it || normalized.contains(it) }
    }

    private fun isGroupNotification(extras: Bundle, sender: String, rawText: String): Boolean {
        val conversationTitle = extras.getString(Notification.EXTRA_CONVERSATION_TITLE)?.trim().orEmpty()
        if (conversationTitle.isNotEmpty() && conversationTitle != sender) return true
        val lowerSender = sender.lowercase(Locale.ROOT)
        if (listOf("group", "ग्रुप", "broadcast", "community").any { it in lowerSender }) return true
        if (rawText.contains(": ") && !rawText.startsWith("http", ignoreCase = true)) {
            val prefix = rawText.substringBefore(": ").trim()
            if (prefix.length in 2..35 && !prefix.contains(" ")) return true
        }
        return false
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (isInSilentHours()) return
        val pkg = sbn.packageName ?: return
        if (pkg !in ALLOWED_PACKAGES) return

        val extras: Bundle = sbn.notification.extras ?: return
        if (extras.getBoolean(Notification.EXTRA_IS_GROUP_SUMMARY, false)) return

        val sender = extras.getString(Notification.EXTRA_TITLE)?.trim().orEmpty()
        val rawText = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()

        if (sender.isEmpty() || rawText.isEmpty()) return
        if (isGroupNotification(extras, sender, rawText) || isMutedContact(sender)) return

        val dedupKey = "$pkg|$sender|$rawText"
        val now = System.currentTimeMillis()
        if (dedupKey == lastSpokenKey && (now - lastSpokenAt) < DEDUP_WINDOW_MS) return
        lastSpokenKey = dedupKey
        lastSpokenAt = now

        pendingMessages.addLast(PendingWaMessage(sender, rawText, pkg))
        if (!awaitingConfirmation) askConfirmation(sender)
    }

    private fun isInSilentHours(): Boolean {
        if (!SILENT_HOURS_ENABLED) return false
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return if (SILENT_START_HOUR == SILENT_END_HOUR) false
        else if (SILENT_START_HOUR < SILENT_END_HOUR) hour in SILENT_START_HOUR until SILENT_END_HOUR
        else hour >= SILENT_START_HOUR || hour < SILENT_END_HOUR
    }

    private fun askConfirmation(sender: String) {
        if (isInSilentHours()) return
        awaitingConfirmation = true
        speak("डार्लिंग, $sender का मैसेज आया है, बता दूं या नहीं?", PROMPT_UTTERANCE_ID)
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun startVoiceDecisionListener() {
        if (isInSilentHours() || !awaitingConfirmation || isListening) return
        if (!hasMicPermission() || !SpeechRecognizer.isRecognitionAvailable(this)) return

        mainHandler.post {
            try {
                if (speechRecognizer == null) {
                    speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                        setRecognitionListener(voiceRecognitionListener)
                    }
                }
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                }
                isListening = true
                speechRecognizer?.startListening(intent)
            } catch (_: Exception) {
                isListening = false
            }
        }
    }

    private fun stopVoiceDecisionListener() {
        mainHandler.post {
            isListening = false
            try {
                speechRecognizer?.stopListening()
                speechRecognizer?.destroy()
            } catch (_: Exception) {
            } finally {
                speechRecognizer = null
            }
        }
    }

    private val voiceRecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() { isListening = false }
        override fun onError(error: Int) {
            isListening = false
            awaitingConfirmation = false
        }
        override fun onResults(results: Bundle?) {
            isListening = false
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val mapped = mapSpokenDecision(matches)
            if (mapped != null) handleDecision(mapped) else awaitingConfirmation = false
        }
        override fun onPartialResults(partialResults: Bundle?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun mapSpokenDecision(matches: List<String>): String? {
        val combined = matches.joinToString(" ").lowercase(Locale.ROOT)
        return when {
            listOf("हाँ", "हां", "बता दो", "बोलो", "yes", "haan", "han", "bata do").any { it in combined } -> "YES"
            listOf("नहीं", "रहने दो", "मत बताओ", "no", "nahi", "rahne do").any { it in combined } -> "NO"
            else -> null
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_VOICE_DECISION) {
            handleDecision(intent.getStringExtra(EXTRA_DECISION).orEmpty())
        }
        return START_STICKY
    }

    fun handleDecision(decision: String) {
        stopVoiceDecisionListener()
        val current = if (pendingMessages.isNotEmpty()) pendingMessages.removeFirst() else null
        awaitingConfirmation = false

        if (isInSilentHours()) {
            pendingMessages.clear()
            return
        }

        when (decision.uppercase(Locale.ROOT)) {
            "YES", "HAAN", "HAN", "BATA DO" -> {
                if (current != null) {
                    val topicSummary = extractTopicSummary(current.body)
                    speak("${current.sender} के मैसेज का टॉपिक है: $topicSummary")
                }
            }
            "NO", "NAHI", "RAHNE DO" -> Unit
        }

        if (pendingMessages.isNotEmpty() && !awaitingConfirmation) {
            askConfirmation(pendingMessages.first().sender)
        }
    }

    private fun extractTopicSummary(body: String): String {
        val cleaned = body.replace(Regex("https?://\\S+"), "लिंक").replace(Regex("\\s+"), " ").trim()
        val lower = cleaned.lowercase(Locale.ROOT)
        return when {
            listOf("otp", "code", "verify", "verification").any { it in lower } -> "ओटीपी या वेरिफिकेशन कोड"
            listOf("call", "meet", "meeting", "zoom", "video").any { it in lower } -> "कॉल या मीटिंग की बात"
            listOf("payment", "upi", "rs", "₹", "rupees", "bill", "invoice", "bank").any { it in lower } -> "पेमेंट या पैसे का अपडेट"
            listOf("urgent", "asap", "jaldi", "turant", "emergency").any { it in lower } -> "ज़रूरी काम"
            listOf("photo", "image", "video", "document", "pdf", "file").any { it in lower } -> "फ़ाइल या मीडिया भेजा है"
            else -> cleaned.split(" ").take(7).joinToString(" ").ifBlank { "सामान्य मैसेज" }
        }
    }

    private fun speak(text: String, utteranceId: String = "maya_wa_${System.currentTimeMillis()}") {
        if (!ttsReady || isInSilentHours()) return
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    override fun onDestroy() {
        stopVoiceDecisionListener()
        mainHandler.removeCallbacksAndMessages(null)
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}
