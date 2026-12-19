# <img src="docs/icon.svg" width="40" height="40" align="absmiddle" alt=""> Joyride (Gemini Edition)

Fork of [fundotinc/joyride](https://github.com/fundotinc/joyride) adapted to run on the **Google Gemini Live API** using your own Google AI Studio API key — no ChatGPT Pro subscription required.

You’ll need an ARM64 phone running **Android 13 or later**.

## Modes

Switch directly from the top toggle on the Home screen or in **Settings**:

- **Fast Mode (default):** Silent execution. No voice replies, no questions, no waiting — speak a command and Joy executes immediately with a short on-screen status line.
- **Talk Mode:** Normal voice conversation — replies in natural Hindi / Urdu voice while executing commands on your phone.

## How to use

1. Install the signed APK from GitHub Actions / Releases.
2. Open **Settings** (or tap **Set Gemini API Key** during setup) and paste your free Gemini API key from [Google AI Studio](https://aistudio.google.com/apikey).
3. Tap **Verify & Save Key** — Joyride tests your key against the Gemini Live API before saving it encrypted on your device.
4. Tap **Enable app access**, then turn on **Joyride Controls** in Android’s Accessibility settings.
5. Choose **Fast** or **Talk** mode and tap **Start**.

## Develop

Use JDK 21 and Android SDK 37 (`compileSdk = 37`, Build Tools `36.0.0` or `37.0.0`).

```sh
./gradlew testDebugUnitTest lintRelease assembleRelease
```

---

[MIT License](LICENSE). Original Joyride by [fun.inc](https://fun.inc/) ([fundotinc/joyride](https://github.com/fundotinc/joyride)).
