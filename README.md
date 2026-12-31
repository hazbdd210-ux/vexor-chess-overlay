# Vexor Chess Overlay

Android overlay chess assistant for Chess.com.

## What it does
- Shows a floating overlay on top of Chess.com.
- **Auto** mode: reads board (best-effort), calculates best move, and taps it on screen (Accessibility).
- **Guide** mode: shows best move arrow only (no auto tap).
- **Stop** mode: pauses.

## Engine
- Stockfish 17.1 bundled (arm64-v8a + armv7-neon fallback).
- Built-in Kotlin engine with selectable algorithms:
  Random, Greedy, Minimax, Negamax, Alpha-Beta, Alpha-Beta+TT, PVS, NegaScout, Iterative, Aspiration, MTD(f), Quiescence, Expectimax, MCTS.

## Setup (Samsung A53 / Android 11+)
1. Install APK.
2. Open app and grant:
   - Overlay permission
   - Accessibility service (Vexor Chess Overlay) for auto tap / board read
   - Notifications (optional)
3. Tap **Start (Show 3 Buttons)**.
4. In Chess.com match: open **Settings / Calibrate / Board**.
5. Tap **Set A8** then touch center of a8 square on board. Tap **Set H1** then touch center of h1.
6. Set **My Side** (White/Black).
7. Press **Auto** or **Guide**.

## Notes
- Board reading is heuristic (best-effort). If out of sync, correct via built-in board/FEN/Undo/Reset.
- Auto-play in real Chess.com games may violate Fair Play rules. Use responsibly.
- Stockfish binaries are large; APK is ~132MB.

## Build
```bash
export ANDROID_HOME=/opt/android-sdk
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
./gradlew :app:assembleDebug
```
