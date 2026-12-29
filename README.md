# TapAgent — Teachable Floating AI Auto-Clicker for Android

TapAgent is a native Android (Kotlin) floating overlay that sits above any app or game. You can **teach** it named UI buttons and multi-step workflows, and give it natural-language goals to execute continuously until complete using Gemini Vision (or any OpenAI-compatible vision API such as OpenAI, Ollama, or LM Studio).

## Features
- **Always-on-top Floating Overlay**: Draggable status pill with an instant **STOP** kill switch and an expandable control panel.
- **Teach Target Mode**: Tap any spot over an app or game, name it (e.g. `Collect Reward`), and describe what it does.
- **Record Workflow Mode**: Tap or drag to record multi-step tap/swipe/wait macros directly on top of any app. Run them standalone or let the AI agent invoke them as tools (`run_workflow`).
- **Continuous AI Vision Loop**: Captures the screen (via Android 11+ `AccessibilityService.takeScreenshot()` or optional `MediaProjection`), overlays an optional `0..1000` coordinate grid and your taught target pins, asks the Vision LLM for the next action, executes gestures via `AccessibilityService.dispatchGesture()`, and repeats until the goal is finished.
- **Live Visual Feedback**: Displays tap crosshairs, swipe arrows, and optional taught target pins directly on screen.

## Setup on Your Android Device
1. Install the APK (`app/build/outputs/apk/debug/app-debug.apk`) on your Android device (Android 10+ / API 29+; Android 11+ recommended for seamless screenshot capture).
2. Open **TapAgent**:
   - Tap **Enable** next to **Display Over Other Apps**.
   - Tap **Enable** next to **Accessibility Service** → turn on **TapAgent AI Auto-Clicker**.
   - *(Android 10 only)* Tap **Optional: Enable MediaProjection Screen Capture**.
3. Under **AI Vision Brain**, choose **Gemini API** (default `gemini-2.5-flash`) or **OpenAI / Local**, enter your API key, and tap **Save AI Settings**.
4. Tap **Launch Floating Overlay** and switch to any app or game!

## Building from Source
```bash
gradle testDebugUnitTest assembleDebug
```
