# Live companion protocol, v1 (draft)

Between the console bridge (Peanuts Native, the runtime drawing as for a second display) and the phone
viewer. Generic for every companion package. Stream first; pieces the phone draws itself only where measurements show they pay.

## Principles

- One fixed command set, versioned. Nothing companion-specific in v1: the console streams the page the
  runtime draws and the phone sends input back.
- New needs become new core commands, negotiated in `hello` / `welcome` (capabilities), never private
  channels. Stage 3 (selective mirror) adds commands this way.
- Debuggable: control messages are JSON text frames; pixels are binary frames with a small header. Both sides
  can log every message; sessions can be recorded and replayed.

## Transport

Phase 1: WebSocket, `ws://<console>:<port>/v1`, LAN, not encrypted; a `hello` must carry the console's pairing code
(below, "Connecting"). Port 8765. The console listens while Peanuts Native's Settings › Screens › **Companion on
another device** is on (console-wide; it replaced the per-title Serve to a phone setting on 2026-12-07). It takes up to 4 viewers
at once (a phone and the CLI inspector, for example).
Later: the same over TLS, the console's certificate pinned by the fingerprint in its QR code (below). No stored pairings.

Status (2026-12-07): the console side (`dm/peanuts/peanuts_bridge.c` in Peanuts Native) and the CLI inspector
(`tools/companion-inspect.py`) run against Wonder 1.2.1 on the RP6. The phone app (Duo Companion, this repository) shows Wonder and
Metroid Dread live on a phone. The QR code, the code check and the lobby below are built on both sides.

## Connecting (decided 2026-12-07)

The owner's model, replacing pairing lists and discovery: **scan a code once and that phone becomes the console's
second screen.** There is no list of paired devices and no discovery protocol (mDNS was considered and dropped).

- One token for the whole console, not per title or per game launch: a phone that scanned it is the second screen for
  every game. It stays valid until the user shows a new code (re-pairs), which refuses the old phone from then on.
- Where the console shows the code: Settings › Screens gets an **other device** entry beside the TV one; turning it
  on pops up the QR code to scan. The in-game quick menu has a simple way to show the code again (same pairing).
- QR content: `pncompanion://<console ip>:<port>/v1?k=<token>`; later `&fp=<sha256 of the console's certificate>`
  once TLS lands. `k` is random, at least 128 bits, base64url or hex. The address is the console's current one, put in
  when the code is shown.
- The viewer sends it in `hello` as `k`. The console takes only a `hello` with its current token; any other gets
  `error` `{code: "token"}` and is closed. A viewer treats `token` as final (it stops reconnecting and asks for a new
  scan); any other drop it retries on its own with the same token.
- Viewers without a camera or Play services, and tests, use the viewer's Advanced screen: typed address and token.
  The CLI inspector will need `--token`.
- Decided (2026-12-07): the console-wide switch **replaces** the per-title Serve to a phone setting. With it on, every
  game listens and loads its companion for the phone, even with that title's Second screen Off.
- The code is made the first time the switch goes on and kept; turning the switch off and on again shows the same code.
  **New code** on the QR sheet (after a confirmation) makes another. A game running at that moment takes the new code
  at once: every viewer the old code let in gets `error` `{code: "token"}` and is closed, and only the new code is
  taken from then on.
- **Lobby** (decided 2026-12-07): while the switch is on and no game runs, the launcher's own process answers on the same
  port (`dev.peanuts.PhoneLobby`), so a scan connects at once and the QR sheet closes. Same code check. Its `welcome`
  has `game` `{state: "none"}` (no title_id, build_id or package) and a 0×0 canvas; it answers `ping` and `bye`, and
  ignores `view`, `panel` and `touch`. A viewer shows "waiting for a game on the console" there. When a game starts,
  the lobby sends `game` `{state: "starting"}` and closes. The viewer reconnects on its own with the same code, and the
  game's bridge answers (it retries its bind for up to 5 s while the lobby lets go). When the game ends, its connection
  closes with the process, and the lobby is back within about 2 s. Not there when Android has ended the launcher's
  process in the background.
- Built in Peanuts Native (2026-12-07): `dev.peanuts.PhoneLink` (the code: 128 bits, base64url without padding, 22
  characters; the QR sheet in Settings and from the in-game menu's Phone viewer row, which closes itself once a phone
  shows the page; QR encoder: Project Nayuki's qrcodegen, vendored). The launcher passes `PN_BRIDGE_TOKEN` beside
  `PN_BRIDGE_PORT`; the bridge takes codes of at most 64 characters of `[A-Za-z0-9_-]`.

## Commands

### Session

| Command | Dir | Body |
|---|---|---|
| `hello` | P→C | `proto` (1), `client` {name, app}, `caps` {`encodings`: e.g. ["qoi", "raw"], `ack`: true when it sends `frame.ack`}, `k` (the QR code's token, when it has one), `panel` {w, h} (optional: the drawing area, taken as a `panel` message would be, so the console has it before the first frame; an older console ignores it) |
| `welcome` | C→P | `proto`, `runtime` (25), `game` {title_id, build_id, state: resumed / suspended, as the last `game` message would say}, `package` {id}, `canvas` {w, h} (the page now; 0×0 before the first draw), `caps` {`encoding` chosen, `ack`, `max_inflight` (2), `shown_ms` (1500)}. Game version and package version/sha256 are not sent yet |
| `game` | C→P | `state`: suspended / resumed (sent today); starting (from the lobby, right before it closes for a game); none (the lobby's `welcome` only); started / stopped reserved (the game's end closes the connection with its process) |
| `ping` / `pong`, `error`, `bye`, `log` | ⇄ | keep-alive, `{code, message}` (codes so far: `no_hello`, `unknown`, `token`), close, console log lines |

### Frames

| Command | Dir | Body |
|---|---|---|
| `frame` | C→P | binary: 20-byte header, then the box's pixels (below) |
| `frame.clear` | C→P | the runtime cleared the page (`clear_ui`): blank it |
| `frame.full` | P→C | after a gap or a reconnect: the console sends the whole page next (unacknowledged frames are given up) |
| `frame.ack` | P→C | `seq`: the newest frame drawn |

Binary frame header, little-endian:

| Offset | Size | Field |
|---|---|---|
| 0 | u8 | type: 1 = frame |
| 1 | u8 | encoding: 0 raw, 1 QOI |
| 2 | u16 | reserved (0) |
| 4 | u32 | `seq` (1, 2, … per connection) |
| 8 | u16 ×2 | page `w`, `h` |
| 12 | u16 ×4 | box `x`, `y`, `bw`, `bh` |
| 20 | … | pixels: raw = `bw`·`bh`·4 bytes R, G, B, A (Android `ARGB_8888` memory order); QOI = one QOI image (qoiformat.org) of `bw`×`bh`, 4 channels |

- The first frame after `welcome`, after `frame.full` and after the page changes size is the whole page.
- A box is the union of everything the runtime published (`publish_ui` / `publish_ui_partial`) since that viewer's
  last frame. The console keeps one dirty rectangle per viewer and makes a frame from it only when the viewer's socket
  took the previous frame whole and fewer than `max_inflight` frames are unacknowledged (for viewers that send `ack`). A viewer
  that falls behind gets fewer, larger boxes, never a backlog. Nothing is dropped: every box reaches the viewer's picture.
- Alpha is kept as the runtime gives it; a viewer draws the page over black.

### Input and view

| Command | Dir | Body |
|---|---|---|
| `touch` | P→C | `fingers`: [{`id` 0..31, `x`, `y`, `down`}] in page pixels (the page as the frames give it) → `pn_rt_touch` once per finger, mapped into the runtime's panel through the rect it reads touches by (`pn_rt_page_to_panel`: the page letterboxed in the panel under Fit), not stretched to it |
| `panel` | P→C | `w`, `h`: the phone's drawing area → `pn_rt_set_panel` while that viewer shows the page (it can pick a package's alternate canvas) |
| `view` | P→C | `shown`: whether the phone shows the page |
| `haptic` | C→P | `amplitude` (0..1), `ms`, `respect_system`, `kind` (`PnRtHaptics::pulse`) |

Taps made while the link is down are dropped, never queued and replayed: a stale button action reaching the
game is unwanted input.

Tap and hold need nothing extra on the wire: the viewer sends a finger's down, its moves and its up as they happen, and the
runtime tells them apart itself (`mod_input.cpp`). A widget's `on_hold` fires once a single finger has stayed down for its
`hold_ms` without moving more than 12 panel pixels; a shorter press is a tap. Network jitter shifts a press's length by about
a round trip at most. A link that drops mid-press has the console lift the finger, which the runtime reads as a release:
a tap if it was still short of `hold_ms` (open question whether a dropped viewer's fingers should be cancelled instead).

Presence: a viewer that sent `view` `shown: true` counts as showing the page until `shown_ms` (1.5 s) after the last
message it sent, so a showing viewer sends `ping` at least every 500 ms. The console's page is shown while its own
window shows it **or** a viewer does; hidden, the runtime skips sampling and drawing. A viewer that hides, goes quiet
or disconnects has its fingers that are still down lifted. The runtime's panel is that of the showing viewer that told its size last; with none, it is
the console's own page view's.

### What the phone app does (pinned by `app/`)

- `hello` with `encodings` ["qoi", "raw"] and `ack` true; `frame.full` right after every `welcome` but the first.
- Each frame's box is copied into the page bitmap as ARGB_8888 memory (the bytes as they come, like the console's own
  page view), drawn, then acknowledged with `frame.ack`. A binary message with another type byte is skipped.
- The link exists only while the viewer's screen is started: `hello` carries `panel` once the view has a size, and
  after `welcome` it sends `panel` (the screen in pixels, again on every rotation) and `view shown`, then `ping` every 500 ms; on stop `view shown:false`, `bye` and close.
  Nothing heard for 3 s counts as a dead link. Reconnects back off 0.5 → 4 s.
- Landscape by default, from the sensor even when the phone's rotation is locked to portrait; a Rotate button switches
  to portrait (remembered). Companion canvases are fixed by their package (near-square, `canvas_alt` for portrait), so
  the page is letterboxed: scaled to fit with its aspect kept, at least 12 dp from the screen's edges (more where the
  display's rounded corners or cutout reach in). The bar at the start (left in landscape, top in portrait) is kept at
  least 72 dp wide and holds the Rotate button; the navigation bar stays shown, for system Back, and the page keeps
  clear of it. Touch coordinates are mapped back
  to page pixels and rounded; a finger that goes down in the bars is not sent, one that slides out is held at the edge.
  Fingers whose down went out on an earlier connection are never continued on a new one.

### Open

- `welcome` doesn't say whether the game is suspended, so a viewer connecting during a pause shows it as running until
  the next `game` message. Proposal: `game` {`state`} in `welcome`.
- **Resolution negotiation** (roadmap, before or after TLS depending on size): today the console draws its own canvas
  (or a package's alternate canvas picked from `panel`) and the phone letterboxes it. Rotation on the phone wants the
  canvas chosen for the phone's orientation, agreed when rendering starts and again on rotation.

### Reserved for stage 3 (selective mirror)

Defined only when a piece is built, from the runtime's own findings:

- `values.full` / `values.delta` / `resync`: console-sourced snapshot keys only, with the console tick.
- `file.size` / `file.read` / `file.data`: by asset prefix (`romfs`, `base`, `aoc`, `user`, `sysfont`).
- `image.get` / `data.get` / `font.get`: the module's `load_image`, `load_data` and `decode_font`, as pulls.
- `map.publish`: a module map publication (`publish_map` frame or `__map_state`), raw.
- `viewstate`: phone-side state the console's module reads (flags, page, `@view_*`, `@map_view_*`).
- `action` / `action.result`: by the package's action name, with payload and the values its gates and
  `$refs` resolved to on the phone.

## Tooling

- CLI inspector (`tools/companion-inspect.py`, Python standard library only): `watch` (frames/s, whole pages, box
  sizes, kB/s, ping round trip, haptic and game messages), `png <file>` (asks for the whole page and saves it),
  `touch <x> <y>` (a tap, and the time to the first frame after the down and after the up). Options `--panel WxH`, `--raw`,
  `--no-ack`, `--no-view`, `--verbose`. To test without a game, Peanuts Native's `dm/host/tests` builds
  `t_peanuts_bridge serve [port]`, a moving test page served by the real bridge.
- Recorder / replayer: record a console session (frames, haptics, input); replay it into the viewer with no
  game running.
- Recordings and saved PNGs hold the user's own game art: they live with the other test files outside the
  repo and are never committed.
