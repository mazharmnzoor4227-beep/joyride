# Open Sky

Open Sky is an Android voice and screen assistant (**Sky**) powered by the **Google Gemini Live API** using your own Google AI Studio API key.

Requires an ARM64 phone running **Android 13 or later**.

## Modes

Switch directly from the top toggle on the Home screen or in **Settings**:

- **Fast Mode (default):** Completely silent execution. No voice replies, no questions, and no on-screen status text. Only the arrow moves.
- **Talk Mode:** Natural Hindi / Urdu voice conversation while Sky executes commands on your phone.

## Features

- **Far-field microphone pipeline:** `VOICE_RECOGNITION` (Fast Mode) / `VOICE_COMMUNICATION` + AEC (Talk Mode), 400 ms pre-roll ring buffer, software gain normalization, and live input transcript.
- **Task memory & MediaStore tracking:** Remembers recent apps, chats, sliders, steps, and newly taken photos/selfies across multi-step tasks.
- **Two-pass zoom grounding & full gestures:** Accessibility node-tree targeting (`tap_element`), zoomed crop grounding (`zoom_region` + `tap_zoomed`) for tiny toolbar/canvas icons, smooth slider drags (`drag_slider`), `double_tap`, `pinch`, and on-screen confirmation for risky actions.

## Develop

Use JDK 21 and Android SDK 37 (`compileSdk = 37`, Build Tools `36.0.0` or `37.0.0`).

```sh
./gradlew testDebugUnitTest lintRelease assembleRelease
```

[MIT License](LICENSE).
