# Changelog

## 0.2.5-opensky

- TEST BUILD. Fix WhatsApp-open crash: harden accessibility tree walks, screen-capture bitmap lifetime, overlay add/remove, and add a process-wide crash guard so a single failure cannot show "Open Sky has stopped".
- Normal WhatsApp chat lists and chat threads are not treated as sensitive. Pause silently only on real password / OTP / PIN / payment screens detected from field content.
- After opening an app, Sky verifies the foreground package and continues the task. App Library fallback scrolls until the named app is found or the end of the list is proven.
- Tighten VAD hangover and Gemini end-of-speech timing, log speech-end to first-action timings, keep Gemini Live reconnecting silently.
- Roman-only typing guard, exact chat-title verification before send, Fast Mode default with no on-screen banners.

## 0.1.25

- Switch ChatGPT accounts or workspaces from the **•••** menu. Joyride now sends
  the selected workspace ID when starting a Skydive session, if available.

- Show an English Galaxy walkthrough only in the existing help video area after returning
  from Accessibility with the service off. Keep Joy and the app icons on the introduction
  and retry screens. Allow a direct return to Accessibility if no restriction warning appeared.
- Label debug builds **Joyride Dev** and their accessibility service **Joyride Controls (Dev)**.
- Match the Galaxy menu icons, adjacent rows and spacing to Android 13–17 examples.
  Scroll to Installed apps and center the animated highlight on each target.
