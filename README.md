# Arohi Agent

Arohi is an Android-based personal AI agent built with Kotlin and Jetpack Compose. It combines a conversational assistant with background workers, a persistent task and memory pipeline, browser and device tools, and an optional isolated Linux sandbox on Termux-capable devices.

## Highlights

- Conversational agent with configurable OpenAI-compatible model endpoints.
- Background task workers with resumable runs, schedules, notifications, and a user-visible activity timeline.
- Permission-aware tools for browser, files, terminal, display, and supported device actions.
- Persistent task ledger, profile-aware memory extraction, and scheduled memory consolidation.
- Plugin and skill management, including built-in browser, file, coding, and sandbox capabilities.
- Android Keystore-backed secret storage; API credentials are configured on the device, not in the repository.
- Unit tests for worker rules, permissions, recovery, memory, schedules, and UI state.

## Build and test

Requirements: Android Studio or JDK 17 with Android SDK and the Android Gradle Plugin versions declared in this repository.

```sh
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```

The GitHub Actions workflow runs unit tests and builds a debug APK. It uses an optional signing key supplied through repository secrets; no signing key is included here.

## Setup

1. Open the project in Android Studio or build it with the commands above.
2. Install the debug APK on a supported Android device (minimum Android API 30).
3. Configure model endpoints and credentials in the app settings.
4. Grant only the Android permissions needed for the tools you choose to use.
5. Optional Termux/Linux sandbox features require Termux and their in-app setup flow.

## Security and privacy

Credentials, account data, chat history, and task state belong on the device and are not part of this source repository. The application requests sensitive Android permissions because some optional device tools need them; review the permission screen and grant access deliberately. Tool actions and background work are designed to use the app's permission and confirmation controls.

Third-party libraries and bundled assets retain their upstream notices under `app/src/main/assets/canvas/lib/licenses/`.

## Project status

This is an actively developed personal project. Android builds and unit tests run in CI; behavior involving device permissions, Termux, and background execution should be verified on a physical device.
