# VEXOR auto pilot (in progress)

Status: built and validated on real screenshots; not yet installed on the phone.

## What is new
- `BoardReader.kt` + `app/src/main/assets/pieces.bin`: pixel board reader for the chess.com
  app. For each square it samples a 64x64 patch, estimates the square background from the
  patch border, subtracts it, normalises, and picks the best of 24 templates
  (12 pieces x 2 square parities, generated with the same integer sampling).
  Validated 100% correct on two real 1080x2400 screenshots of a live bot game
  (start-ish position and after 1.d3 f6 2.Nf3 Na6).
- `AutoPilotService.kt`: unattended loop. Screenshot -> read board -> if it is our turn ask
  Stockfish -> tap from-square then to-square with accessibility gestures -> wait for the
  board to confirm -> detect the opponent's reply by matching one legal move -> repeat.
  Also: board rectangle auto-detection with a fallback, desync resync, turn-flip recovery,
  promotion tap, all logged under tag `VEXOR`.
- Manifest: AutoPilotService registered, exported (adb cannot start a non-exported
  service, and adb is how it is started on the phone), foreground service type specialUse.
  It runs only when the start intent carries `com.vexor.chessoverlay.START_PILOT`; any other
  start is refused and logged, and it never restarts itself.

## Start it

From the app: open the overlay and press **Auto**. It starts the same pilot the service runs -
the model reads the board, so there is nothing to calibrate. **Stop** stops it.
    adb shell am start-foreground-service -a com.vexor.chessoverlay.START_PILOT \
        -n com.vexor.chessoverlay/.AutoPilotService --es side white --ei movetime 1200
    adb logcat -s VEXOR

Add `--ez dumpcapture true` to that start command if you want the pilot to save its own
full-screen capture to files/pilot-shot.png whenever the model finds no board. It is off by
default because it writes whatever is on the display into app storage.

## Known gaps
- No opening book or Syzygy tablebases yet (Stockfish only).
- Promotion taps the guessed square above the destination; unverified.
- Game-over is only detected by a 30s silence log line, no auto rematch.
- Board rect fallback assumes 1080x2400 with the board at y=715, 135px squares.
