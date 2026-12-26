import json, re, subprocess, urllib.parse

def _darling_line(m):
    s = (m or "").strip()
    if not s:
        return s
    if "darling" not in s.lower() and "डार्लिंग" not in s.lower():
        if s.endswith(("।", ".", "!", "?")):
            return s[:-1] + ", डार्लिंग" + s[-1]
        return s + ", डार्लिंग।"
    return s

def _play_wav(wav_path):
    for cmd in (
        ["mpv", "--no-video", wav_path],
        ["play", wav_path],
        ["termux-open", wav_path],
    ):
        if subprocess.run(["which", cmd[0]], capture_output=True).returncode == 0:
            subprocess.run(cmd, check=False)
            return True
    return False

def _speak_aoede_once(text):
    import asyncio, os, wave
    api_key = os.environ.get("GEMINI_API_KEY", "").strip()
    if not api_key:
        return False
    try:
        from google import genai
        from google.genai import types
    except Exception as e:
        print("[AOEDE_FALLBACK]", type(e).__name__, e)
        return False

    wav_path = "/data/data/com.termux/files/home/maya/maya_aoede_line.wav"
    modality = getattr(types, "Modality", None)
    audio_mod = getattr(modality, "AUDIO", "AUDIO") if modality else "AUDIO"
    cfg = types.LiveConnectConfig(
        response_modalities=[audio_mod],
        system_instruction=types.Content(role="user", parts=[types.Part.from_text(text="तुम माया हो—एक युवा, मीठी लड़की। आवाज़ सॉफ्ट और फ्रेंडली रखो, यूज़र को डार्लिंग कहो।")]),
        speech_config=types.SpeechConfig(
            voice_config=types.VoiceConfig(
                prebuilt_voice_config=types.PrebuiltVoiceConfig(voice_name="Aoede")
            )
        ),
    )

    async def _run():
        client = genai.Client(api_key=api_key, http_options={"api_version": "v1alpha"})
        pcm = bytearray()
        async with asyncio.timeout(12):
            async with client.aio.live.connect(model="gemini-2.5-flash-native-audio-preview-12-2025", config=cfg) as session:
                await session.send_client_content(
                    turns={"role": "user", "parts": [{"text": f"यह लाइन बिल्कुल ऐसे ही बोलो: {text}"}]},
                    turn_complete=True,
                )
                async for resp in session.receive():
                    sc = resp.server_content
                    if sc and sc.model_turn:
                        for part in sc.model_turn.parts:
                            if part.inline_data and part.inline_data.data:
                                pcm.extend(part.inline_data.data)
                    if sc and sc.turn_complete:
                        break
        if not pcm:
            return False
        with wave.open(wav_path, "wb") as w:
            w.setnchannels(1)
            w.setsampwidth(2)
            w.setframerate(24000)
            w.writeframes(bytes(pcm))
        return _play_wav(wav_path)

    try:
        return bool(asyncio.run(_run()))
    except Exception:
        return False

def speak(m):
    m = _darling_line(m)
    print("माया:", m)
    subprocess.run(["termux-tts-speak", m], check=False)

def listen():
    print("सुन रही हूँ...")
    r = subprocess.run(["termux-speech-to-text"], capture_output=True, text=True, check=False)
    t = r.stdout.strip()
    if t: print("आप:", t)
    return t

def ask_yes_no(q):
    speak(q)
    a = (listen() or input("y/n > ")).lower()
    return any(w in a for w in ["हाँ", "हा", "han", "haan", "yes", "ok", "kar do", "भेज दो"])

def find_contact_number(name):
    r = subprocess.run(["termux-contact-list"], capture_output=True, text=True, check=False)
    try: contacts = json.loads(r.stdout or "[]")
    except Exception: return ""
    target = name.strip().lower()
    for c in contacts:
        cname = (c.get("name") or "").lower()
        if target and target in cname:
            return re.sub(r"[^\d+]", "", c.get("number") or "")
    return ""

def last_wa():
    r = subprocess.run(["termux-notification-list"], capture_output=True, text=True, check=False)
    try: items = json.loads(r.stdout or "[]")
    except Exception: return None
    for n in items:
        if "whatsapp" in (n.get("packageName") or "").lower():
            return n.get("title") or "किसी", n.get("content") or ""
    return None

def draft(msg):
    m = msg.lower()
    if any(w in m for w in ["kahan", "कहाँ", "where"]): return "मैं अभी घर पर हूँ, थोड़ी देर में बात करता हूँ।"
    if any(w in m for w in ["hi", "hello", "नमस्ते"]): return "नमस्ते! बताओ क्या बात है?"
    if any(w in m for w in ["call", "कॉल", "फोन"]): return "अभी व्यस्त हूँ, थोड़ी देर में कॉल करता हूँ।"
    return "आपका मैसेज मिल गया है, थोड़ी देर में रिप्लाई करता हूँ।"


def load_contacts():
    import os
    data = []
    fp = os.path.expanduser("~/maya/contacts.json")
    if os.path.exists(fp):
        try:
            extra = json.load(open(fp, encoding="utf-8"))
            if isinstance(extra, list):
                data.extend(extra)
        except Exception:
            pass
    if data:
        return data
    r = subprocess.run(["termux-contact-list"], capture_output=True, text=True, check=False)
    try:
        parsed = json.loads(r.stdout or "[]")
        if isinstance(parsed, list):
            return parsed
    except Exception:
        pass
    return []

def search_contacts(query):
    q = (query or "").strip().lower()
    if not q:
        return []
    matches = []
    for c in load_contacts():
        name = (c.get("name") or "").strip()
        num = _extract_digits_from_contact(c)
        if q in name.lower() or (q.isdigit() and q in num):
            matches.append((name or "Unknown", num))
    return matches

def place_call_with_confirm(target_text):
    raw = (target_text or "").strip()
    digits = re.sub(r"[^\d+]", "", raw) if re.fullmatch(r"[+\d\s-]{6,}", raw) else ""
    label = raw
    if not digits:
        matches = search_contacts(raw)
        if not matches:
            speak("कॉन्टैक्ट लिस्ट में नाम या नंबर नहीं मिला।")
            return
        label, digits = matches[0]
        if len(matches) > 1:
            names = ", ".join(m[0] for m in matches[:3])
            speak(f"कई मैच मिले: {names}। पहले {label} का नंबर ले रही हूँ।")
    if not digits:
        speak("नंबर नहीं मिला।")
        return
    if ask_yes_no(f"क्या {label} ({digits}) पर कॉल लगा दूँ?"):
        res = subprocess.run(["termux-telephony-call", digits], capture_output=True, text=True, check=False)
        if res.returncode != 0:
            speak("कॉल परमिशन नहीं मिली। Termux:API को फ़ोन परमिशन दें।")
        else:
            speak("कॉल लगा दी है डार्लिंग, अंदर की बात आपको खुद करनी होगी।")
    else:
        speak("कोई बात नहीं डार्लिंग, कॉल नहीं लगाई।")


def reply_whatsapp_smart():
    info = last_wa()
    if not info:
        speak("अभी WhatsApp नोटिफ़िकेशन नहीं मिला। Termux:API की Notification Access चेक करें।")
        return
    sender, body = info
    rep = draft(body)
    speak(f"{sender} का मैसेज आया है: {body}")
    if ask_yes_no(f"क्या यह रिप्लाई तैयार कर दूँ: {rep} ?"):
        subprocess.run(["termux-clipboard-set", rep], input=rep, text=True, check=False)
        subprocess.run(["termux-open-url", "https://wa.me/?text=" + urllib.parse.quote(rep)], check=False)
        speak("रिप्लाई क्लिपबोर्ड और WhatsApp में तैयार है, सेंड आप दबा दें।")
    else:
        speak("ठीक है, रिप्लाई नहीं किया।")

def run_cmd(t):
    s = t.strip().lower()

    # WhatsApp मैसेज पढ़ना + ड्राफ्ट तैयार करना
    if any(k in s for k in ["whatsapp", "मैसेज", "message", "रिप्लाई", "reply", "किसका"]):
        info = last_wa()
        if not info:
            speak("अभी WhatsApp पर कोई नया मैसेज नहीं है।")
            return True
        sender, body = info
        rep = draft(body)
        speak(f"{sender} का मैसेज आया है।")
        if ask_yes_no(f"क्या यह रिप्लाई तैयार कर दूँ: {rep} ?"):
            subprocess.run(["termux-open-url", "https://wa.me/?text=" + urllib.parse.quote(rep)], check=False)
            speak("WhatsApp में मैसेज तैयार कर दिया है, सेंड आप दबा दें।")
        else:
            speak("ठीक है, रिप्लाई नहीं किया।")
        return True

    # कॉल (नंबर या कॉन्टैक्ट नाम)
    m_call = re.search(r"(?:call|कॉल)\s+(.+)", s)
    if m_call:
        raw = m_call.group(1).strip()
        digits = re.sub(r"[^\d+]", "", raw)
        if len(digits) < 6:
            digits = find_contact_number(raw)
        if not digits:
            speak("डार्लिंग, यह नाम या नंबर लिस्ट में नहीं मिला।")
            return True
        if ask_yes_no(f"क्या {digits} पर कॉल लगा दूँ?"):
            res = subprocess.run(["termux-telephony-call", digits], capture_output=True, text=True, check=False)
            if res.returncode != 0:
                speak("कॉल परमिशन नहीं मिली। Termux:API को फ़ोन परमिशन दें।")
            else:
                speak("कॉल लगा रही हूँ।")
        else:
            speak("कोई बात नहीं डार्लिंग, कॉल नहीं लगाई।")
        return True

    # YouTube सर्च + कमेंट टेक्स्ट क्लिपबोर्ड में
    if "youtube" in s or "यूट्यूब" in s:
        q = re.sub(r".*(?:youtube|यूट्यूब)\s*(?:पर|per)?\s*", "", s).strip()
        m_c = re.search(r"(?:comment|कमेंट)\s+(.+)$", q)
        comment_txt = m_c.group(1).strip() if m_c else ""
        if m_c:
            q = q[:m_c.start()].strip()
        q = re.sub(r"\s*(?:search|सर्च)\s*(?:करके|kar\s*ke|karo)?\s*$", "", q).strip()
        if q in ("kholo", "खोलो", "open", ""):
            q = ""
        if comment_txt:
            subprocess.run(["termux-clipboard-set", comment_txt], input=comment_txt, text=True, check=False)
        u = f"https://www.youtube.com/results?search_query={urllib.parse.quote(q)}" if q else "https://m.youtube.com"
        subprocess.run(["termux-open-url", u], check=False)
        if comment_txt:
            speak(f"YouTube पर {q} खोल दिया है। कमेंट क्लिपबोर्ड में है, लाइक और कमेंट हाथ से करें।")
        else:
            speak(f"YouTube पर {q} खोल रही हूँ।" if q else "YouTube खोल रही हूँ।")
        return True

    return False

if __name__ == "__main__":
    speak("हाय डार्लिंग, ऑफ़लाइन माया तैयार है।")
    while True:
        cmd = listen() or input("लिखें > ").strip()
        if not cmd: continue
        if cmd.lower() in ["exit", "quit", "बंद"]: break
        if not run_cmd(cmd): speak("डार्लिंग, मैसेज बताओ, कॉल करो या यूट्यूब खोलो बोलो।")

if __name__ == "__main__":
    speak("हाय डार्लिंग, ऑफ़लाइन माया तैयार है।")
    while True:
        cmd = listen() or input("लिखें > ").strip()
        if not cmd: continue
        if cmd.lower() in ["exit", "quit", "बंद"]: break
        if not run_cmd(cmd): speak("डार्लिंग, मैसेज बताओ, कॉल करो या यूट्यूब खोलो बोलो।")
