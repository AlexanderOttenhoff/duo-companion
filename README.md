# Duo Companion

Android app that shows a live Eden Duo / Peanuts Native companion page on a phone while the game runs on a
single-screen handheld. It speaks the live companion protocol v1 ([docs/PROTOCOL.md](docs/PROTOCOL.md)) to the phone bridge in
Peanuts Native (`dm/peanuts/peanuts_bridge.c`, Settings › Screens › **Companion on another device**, which shows the QR code). Generic: no per-game code.

Proof of concept, to be offered to the Peanuts Native developers. It started in a private repository of the author's
(as "Companion Viewer") and moved here on 2026-12-07. Package `net.ottenhoff.duocompanion`. Also here: the protocol text
(`docs/PROTOCOL.md`) and a CLI inspector that speaks it (`tools/companion-inspect.py`, Python standard library only),
for testing a console without a phone.

## What it does

- Connect screen: **Scan the console's code** (QR `pncompanion://<ip>:<port>/v1?k=<token>`, scanned with Google's code
  scanner through Play services: no camera permission), **Reconnect** to the last console, and under **Advanced** a
  typed address (`host`, `host:port`, port 8765 by default) and token.
- Viewer: full screen, the page letterboxed over black, rotation follows the phone. Boxes arrive as QOI (raw RGBA as
  the fallback) and are acknowledged once drawn. Touches go back in page pixels, up to 32 fingers, only while
  connected (never queued). Haptic pulses play on the vibrator (`respect_system` honours the phone's touch-feedback
  setting). A paused game is shown as such. Optional statistics line (frames/s, kB/s, ping, page size).
- The link exists only while the viewer is on screen; it reconnects by itself (0.5 → 4 s) and asks a game for the whole
  page after a reconnect.
- The console's lobby (no game running): "Waiting for a game on the console"; `game` "starting": "A game is starting…".
  The drops between lobby and game are expected and reconnect quietly with the same code. Joining during a pause shows
  "paused" (the welcome's game state). Every state without a live page offers **Scan a new code** and **Advanced**.
- Nothing game-derived is stored: frames are transient pixels. Preferences hold the last address and token only.

## Code

| File | What |
|---|---|
| `MainActivity.kt` | Connect screen: QR scan, reconnect, Advanced address |
| `ViewerActivity.kt` | The page screen; owns the `Link` while started |
| `Link.kt` | OkHttp WebSocket: hello/welcome, frames → acks, panel, view, ping, touch, reconnect, statistics |
| `Box.kt`, `Qoi.kt` | Binary frame header (20 bytes, little-endian) and the QOI decoder |
| `PageView.kt` | Page bitmap, box copy, letterbox drawing, touch mapping |
| `Haptics.kt` | `haptic` messages on the vibrator |
| `ConsoleAddress.kt` | QR / typed address parsing |

Build: `gradle assembleRelease` (Gradle 8.14.3, JDK 17, Android SDK 35). CI builds on every push to `master` that
touches the app and publishes a release tagged `v0.1.N`, which Obtainium can follow. Release signing comes from
repository secrets: `tools/make-release-key.sh` makes the key (keytool asks for the password), writes a git-ignored
`keystore.properties` for local release builds, and sets the secrets with the GitHub CLI. With neither, the release
APK is debug-signed. No key is ever committed.

## Test plan (RP6, Peanuts Dev, Super Mario Bros. Wonder 1.2.1)

Checked so far (2026-12-07, a local release build on a Pixel 8 Pro, Android 17, over USB with `adb reverse tcp:8765
tcp:8765`, against Peanuts Native's `t_peanuts_bridge serve`, a 320×240 moving test page served by the real bridge):
the bridge logged `says hello (Pixel 8 Pro): QOI frames, acks on` and `shows the page`; the page drew letterboxed with the
right colours at 30–31 frames/s, ping 10–23 ms; taps arrived at page pixels (160,120), (10,10) and (317,238), matching
where they were made, and a tap in the bar sent nothing; Home logged `hides the page` and closed the link, and returning
reconnected; stopping the server showed "Lost the console … Trying again" and the viewer reconnected by itself
when the server came back, drawing the new page whole. No crash in the phone's crash log. Not covered by this:
rotation, two fingers, haptics (the test page sends one every 10 s; not felt), Wi-Fi, and a real game.

First run with the game (2026-12-07): the same build on the Pixel 8 Pro, the RP6 running Peanuts Dev with Super
Mario Bros. Wonder 1.2.1 (build `FF773E90…`, package `SuperMarioWonderDS`, canvas 1240×1080), the phone's hotspot as
the network, connected through Advanced. The title page drew whole and letterboxed; the CLI inspector watched at the
same time as a second viewer (one whole page of about 1 MB, ping mostly 17–20 ms with spikes of 120–500 ms). The owner
then played on the world map and in a course with the page on the phone and judged the updates fast enough for this
pass. Frame rate, kB/s and tap-to-action on the phone were not written down; the RP6's log wasn't read (it wasn't on
adb), and rotation, the courses-button tap, pause, link loss over Wi-Fi and endurance aren't confirmed yet.

The full steps (for the next pass). The console
doesn't show a QR code yet, so connect through Advanced with the address the in-game menu's **Phone viewer** row
shows. Record for each run: phone model and Android version, the RP6's GPU driver, the title's build ID from the log,
and the Peanuts Native commit.

1. **Connect.** Wonder 1.2.1 with Companion on another device on (Second screen Off, so only the phone shows the page). Scan the
   console's QR code (or Advanced → address and code → Connect). Expect the page within about a second; the console log shows `viewer N says hello (<phone
   model>): QOI frames, acks on` and `viewer N shows the page`.
2. **Picture.** Compare with the console's own page (in-game menu → Companion): whole page, colours and translucent
   parts the same, black bars on the long sides, no torn or stale boxes after the intro's page changes.
3. **Rate and cost.** Statistics on, 60 s in the first level: expect about 11 frames/s and about 240 kB/s (the
   inspector measured 11/s and 243 kB/s); the console's 30 s lines should match the first run (tick 0.6–0.7 ms, game
   59.9 fps).
4. **Touch.** Tap the world map's courses button: the log shows `tap (1000,198) -> action 'open_courses'` (±a few
   pixels). Tap near each corner of the page and check the logged coordinates sit near the page's corners in both
   orientations. A tap in a black bar must log nothing. Two fingers at once must not confuse the page.
5. **Rotation.** Rotate the phone with the page up: the letterbox recomputes, the picture stays right, taps still land
   where touched.
6. **Presence.** Home on the phone: the log shows `hides the page` and the viewer going (`bye`); the next 30 s line shows
   no frames. Back to the app: it reconnects, the whole page comes first, `shows the page` again.
7. **Link loss.** Wi-Fi off on the phone for 10 s while holding a finger down: the viewer says it lost the console; the
   console drops the viewer within about 1.5 s and lifts its fingers. Wi-Fi on: reconnect and a whole page; taps made
   while it was down never reach the game.
8. **Pause.** Suspend the game on the RP6: the phone shows "The game is paused on the console"; resuming clears it.
9. **Haptics.** Wonder's page raises none (first run), so this waits for a title whose page does; note it as untested.
10. **Two viewers.** Phone and `tools/companion-inspect.py watch` at once: both get frames; the console keeps up.
11. **Endurance.** 10 minutes in a level: no crash on either side, game still 59.9 fps, phone memory steady.
12. **QR parsing** (until the console draws codes): show `pncompanion://<console ip>:8765/v1?k=test` as a QR on a PC
    (`qrencode -t ansiutf8 '…'`) and scan it. It must connect (today's console ignores `k`). A QR with another scheme
    or path must be refused with a message.
13. **Bad cases.** A wrong address, the game not running, Companion on another device off, an old code (error `token`: asks for a new scan): a clear status, retries, no crash.

## License

MIT, see [LICENSE](LICENSE). Rewrite, fold into another project or start over from it as you like.
