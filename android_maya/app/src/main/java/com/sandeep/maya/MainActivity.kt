package com.sandeep.maya

import android.content.Intent
import android.net.Uri
import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private var tts: TextToSpeech? = null
    private val reqAudioCode = 1001

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ensureAudioPermission()
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("hi", "IN")
            }
        }

        val contactsJson = assets.open("contacts.json").bufferedReader().use { it.readText() }
        val webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            webChromeClient = WebChromeClient()
            webViewClient = WebViewClient()
            addJavascriptInterface(Bridge(contactsJson), "MayaBridge")
        }
                WaInbox.onAskCallback = { promptText ->
            runOnUiThread { speakAoede(promptText) }
        }
        setContentView(webView)
        webView.loadDataWithBaseURL(null, buildHtml(contactsJson), "text/html", "UTF-8", null)
    }

    inner class Bridge(private val contacts: String) {
        @JavascriptInterface
        fun contactsJson(): String = contacts

        @JavascriptInterface
        fun speakLocal(text: String) {
            runOnUiThread {
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "maya_tts")
            }
        }

        @JavascriptInterface
        fun dialNumber(number: String) {
            runOnUiThread {
                val clean = number.replace(Regex("[^\\d+]"), "")
                if (clean.isNotEmpty()) {
                    val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$clean"))
                    startActivity(intent)
                }
            }
        }
    }


    private fun ensureAudioPermission() {
        val ok = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!ok) ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), reqAudioCode)
    }

    private fun buildHtml(contacts: String): String = """
        <!doctype html>
        <html>
        <head>
          <meta name="viewport" content="width=device-width, initial-scale=1">
          <style>
            body{font-family:sans-serif;background:#111318;color:#f3f4f6;padding:18px}
            .card{background:#1b1f2a;padding:14px;border-radius:12px;margin-bottom:12px}
            input,button{padding:10px;border-radius:8px;border:0;font-size:15px}
            input{width:70%;background:#262c3b;color:#fff}
            button{background:#e11d48;color:#fff;margin-left:6px}
            pre{white-space:pre-wrap;color:#cbd5e1;font-size:13px}
          </style>
        </head>
        <body>
          <h2>Maya (Darling • Aoede)</h2>
          <div class="card">
            <input id="cmd" placeholder="Shivam ko call karo..." />
            <button onclick="sendCmd()">बोलो/भेजो</button>
            <p id="reply">हाय डार्लिंग, माया तैयार है।</p>
          </div>
          <div class="card">
            <b>contacts.json</b>
            <pre id="contacts"></pre>
          </div>
          <script>
            const contacts = JSON.parse(window.MayaBridge.contactsJson());
            document.getElementById('contacts').textContent = JSON.stringify(contacts, null, 2);
            function speak(msg){
              document.getElementById('reply').textContent = msg;
              window.MayaBridge.speakLocal(msg);
            }
            function sendCmd(){
              const q = document.getElementById('cmd').value.trim();
              if(!q) return;
              const ql = q.toLowerCase();
              if(ql.includes('call') || ql.includes('कॉल')){
                const hit = contacts.find(c => ql.includes((c.name||'').toLowerCase()));
                if(hit){
                  speak(hit.name + ' को कॉल लगा रही हूँ, डार्लिंग।');
                  window.MayaBridge.dialNumber(hit.number);
                  return;
                }
              }
              speak('समझ गई डार्लिंग: ' + q);
            }
          </script>
        </body>
        </html>
    """.trimIndent()

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    @JavascriptInterface
    fun setNotificationAlerts(enabled: Boolean) {
        WaInbox.alertsEnabled = enabled
        WaInbox.pendingAsk = false
        runOnUiThread {
            if (enabled) speakAoede("ठीक है डार्लिंग, नोटिफ़िकेशन अलर्ट चालू कर दिया।")
            else speakAoede("ठीक है डार्लिंग, नोटिफ़िकेशन अलर्ट बंद कर दिया।")
        }
    }

    @JavascriptInterface
    fun handleVoiceReply(heard: String) {
        val clean = heard.trim().lowercase()
        if (clean.contains("नोटिफ़िकेशन ऑफ") || clean.contains("notification off") || clean.contains("अलर्ट बंद") || clean.contains("नोटिफिकेशन बंद")) {
            setNotificationAlerts(false)
            return
        }
        if (clean.contains("नोटिफ़िकेशन ऑन") || clean.contains("notification on") || clean.contains("अलर्ट चालू") || clean.contains("नोटिफिकेशन चालू")) {
            setNotificationAlerts(true)
            return
        }
        val last = WaInbox.lastMsg
        if (WaInbox.pendingAsk && last != null) {
            if (clean.contains("बता दो") || clean.contains("bata do") || clean.contains("हाँ") || clean.contains("haan") || clean.contains("yes")) {
                WaInbox.pendingAsk = false
                runOnUiThread { speakAoede("${last.appName} पर ${last.sender} ने लिखा है: ${last.text}") }
                return
            }
            if (clean.contains("नहीं") || clean.contains("nahi") || clean.contains("mat") || clean.contains("no")) {
                WaInbox.pendingAsk = false
                runOnUiThread { speakAoede("ठीक है डार्लिंग, नहीं बताती।") }
                return
            }
        }
    }

    private fun hasMicPermission(): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun isNotificationListenerEnabled(): Boolean {
        val enabled = android.provider.Settings.Secure.getString(
            contentResolver, "enabled_notification_listeners"
        ).orEmpty()
        val full = android.content.ComponentName(this, MayaWaListener::class.java).flattenToString()
        val short = android.content.ComponentName(this, MayaWaListener::class.java).flattenToShortString()
        return enabled.split(":").any { it.equals(full, true) || it.equals(short, true) }
    }

    private fun openNotificationAccessSettings() {
        startActivity(android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }
}
