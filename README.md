# AI Voice Caller — Android App (CSV 1-by-1 Dialer + Gemini API)

Lightweight **Kotlin Android App** built to compile into an `.apk` using **free GitHub Actions** (zero Android Studio / RAM needed on your 4 GB laptop!).

## Features
- **Live Hands-Free AI Voice Talk (`Start AI Talk` / `Stop AI` / `Clear Chat`):** Continuous Hindi voice conversation inside the app — Android `SpeechRecognizer` (`hi-IN`) → **Gemini multi-turn rolling memory** (`gemini-3.5-flash-lite` / `3.1-flash-lite`) → Android `TextToSpeech` (`hi-IN`) → auto re-listen!
- **CSV 1-by-1 Dialer (Additional Feature):** Import `name,phone,notes` (sample: `sample_contacts.csv`), dial `PENDING` contacts sequentially with cooldown delay (`3–120s`), auto-detect call end (`OFFHOOK -> IDLE`), **Pause / Skip / DND / Reset**, and export updated results CSV.
- **Per-Contact Gemini Script Preview:** Tap **AI Script** on any contact to generate & hear a personalized Hindi opening with clear AI disclosure.

> **Important (No VPS Needed Here):**
> - **No VPS required** for this Android CSV dialer + Gemini API app — the phone calls Gemini directly over HTTPS.
> - **Android SIM Audio Limit:** Unrooted Android 10–16 blocks injecting AI audio directly into cellular call uplink. For **true digital 2-way automated AI voice calls** (without Bluetooth dongle/laptop), use a cloud SIP provider (**Exotel / Plivo / Twilio**) + a small VPS bridge.

---

## Build APK for Free Using GitHub Actions (No Android Studio Needed!)
1. Go to [GitHub](https://github.com/) → create a **new private repository** (e.g., `ai-voice-caller-android`).
2. Upload **everything inside** `d:\phone dialler auto and\ai-voice-caller-android\` (make sure the hidden `.github\workflows\build-apk.yml` folder is included!).
   - Or via Git CLI:
     ```powershell
     cd "d:\phone dialler auto and\ai-voice-caller-android"
     git init
     git add .
     git commit -m "Initial Android CSV dialer"
     git branch -M main
     git remote add origin https://github.com/<your-username>/ai-voice-caller-android.git
     git push -u origin main
     ```
3. Open your GitHub repo → **Actions** tab → click **`Build Android APK`** → wait ~2–3 minutes for the green checkmark.
4. Open the completed run → **Artifacts** → download **`ai-voice-caller-debug-apk`**.
5. Extract **`app-debug.apk`**, copy it to your **`moto g85 5G`**, install it (allow "Install unknown apps"), and grant **Phone** permissions when prompted.

## Using the App
1. Paste your **Gemini API Key** (never hardcode keys in GitHub!) and tap **Save**.
2. Tap **Import CSV** and pick a file formatted like `sample_contacts.csv`:
   ```csv
   name,phone,notes
   Ramesh ji,+919876543210,First-time inquiry
   Sunita ji,9876543211,Follow-up visit timing
   ```
3. Tap **AI Script** on any contact to generate & preview the Hindi greeting with Gemini, or tap **Start 1-by-1** to dial the queue sequentially with cooldown delay.
4. Tap **Export CSV** anytime to save call progress.

## Compliance & Privacy
- Always keep your **private GitHub repo private** and never commit API keys or customer CSV lists.
- Keep **AI disclosure** on calls, honor **DND / opt-out** requests immediately, never request OTPs/bank PINs, and follow applicable Indian TRAI/DLT/consent guidelines for outbound calls.
