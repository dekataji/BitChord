# Remote control (desktop host)

The desktop app can host the same **web remote** as the BitChord phone
fork: a small web server inside the app that serves a player page any
browser can open — now playing, queue, transport, volume, and YouTube
Music search — driving this computer's player. The wire contract is
identical, so the same page and the Notch companion work against
either host.

Not to be confused with **Listen Together**, which syncs playback
between BitChord installs through a hosted relay. Here the desktop is
the server and a browser is just a remote; the music keeps playing on
this computer.

## Using it

1. In BitChord: **Settings → Remote control** → switch it on.
2. The row now shows the address and PIN, e.g.
   `Open http://192.168.1.20:8899 · PIN 4821`.
3. Open the address in any browser on the same network, enter the PIN
   and your name once (they are traded for a session token; the PIN
   itself is never kept by the page), and control playback.

The PIN is shared, not personal: everyone who can reach the address
can join with the same PIN, each under their own name. Every
connection gets its own session, and songs queued from the web player
are labelled with the name that queued them. The queue is editable
from the page (move up/down, remove, undo), search covers songs,
artists, albums and playlists, and the lyrics viewer follows the
current track — all as on the phone.

By default the PIN is regenerated every time the server starts. Two
settings change that, both on the same page and both applied with
**Apply**:

- **Remote PIN** — set your own PIN (4–8 digits). A custom PIN is
  always the PIN, so it never changes.
- **Persistent PIN** — with no custom PIN set, keep the generated PIN
  across restarts instead of minting a fresh one each time.

The server starts automatically on app launch if the switch was left
on, and keeps answering while the window is hidden in the tray.

### Relay mode (when the LAN path cannot work)

Relay mode routes around a network the browser cannot reach this
computer on: the desktop dials **out** to a small relay service on a
VPS and holds two persistent WebSocket channels there; browsers open
the relay's hostname instead of this computer's, and the relay
carries each request over a channel to the desktop's own server.

The channels are **multiplexed**: every binary message wears a
five-byte header (request id, type) and many requests share one
channel. Both legs ride one hostname (default `remote.gaspol.men`):
browsers over HTTPS, host channels over WSS to `/channel` with the
relay token in a header. Connected channels ping every 30 seconds so
a tunnel never reaps them as idle.

1. Run the relay service (a single-file Python service on localhost
   port 8890 behind a tunnel; it generates its token on first start).
2. In BitChord: **Settings → Remote control** → **Relay token** →
   paste the token, **Relay address** → the relay's tunnel hostname
   if it isn't the default, then **Relay via VPS** on, **Apply**,
   with Remote control on.
3. In any browser: `https://remote.gaspol.men/r/<token>/` — the first
   visit plants a cookie, after which the page's own addresses work
   as usual. The remote's PIN gate applies exactly as on the LAN:
   the relay is a dumb pipe and the desktop's server still enforces
   the PIN, its lockout and its body cap on everything that arrives
   through it.

**One host at a time per relay token.** The relay pools channels
from every host that dials in with the same token and hands each
request to one of them. If the phone is also connected to the same
relay, requests land on the phone or the desktop at random — turn
the relay off on one of them.

The relay address is editable because the relay is a personal
service whose tunnel hostname belongs to whoever deployed it; the
client parses the field forgivingly (the path of a pasted URL is
dropped, an optional `:port` is honoured, blank restores the
default). The scheme also chooses the transport: a bare hostname or
`wss://` is TLS via the tunnel, while `ws://` dials a relay directly
in plaintext.

## How it works

- `DesktopRemoteControl.kt` — a plain socket HTTP server (no new
  dependencies) on port **8899**, plus the settings and lifecycle.
  Serves the page and a small JSON API.
- `DesktopRemoteBridge.kt` — state, commands, search, browse and
  lyrics over `DesktopPlaybackService` (the same door the media keys
  and MPRIS use), `DesktopSearchClient` and `DesktopLyricsClient`.
- `DesktopRemoteRelay.kt` — the relay client: two persistent,
  multiplexed WebSocket channels to the relay (hand-rolled WSS
  client, 30 s ping keepalives, peer-name check), each carrying many
  requests to the local server. Runs only while the server runs.
- `resources/remote_player.html` — the whole player page in one
  file, shared with the phone fork. It polls `/api/state` once a
  second.
- The pure decisions — PIN choice, name sanitizing, attribution,
  browse-kind resolution, relay address parsing, mux framing — are
  unit-tested in `DesktopRemoteControlTest.kt`.

### API

| Route | Auth | What |
| --- | --- | --- |
| `GET /` | – | the player page |
| `POST /api/unlock` `{pin, name}` | – | → `{token, name}`; send the token as `X-Remote-Token` afterwards (header only). Wrong PINs are throttled: 5 failures from one address within 10 minutes lock that address out for 10 minutes, 30 across all addresses lock everyone out for 5 (HTTP 429), and every failure is delayed |
| `GET /api/state` | token | playing, position/duration, current track, queue (≤200 shown, each item labelled `queuedBy` when a web user queued it), shuffle/repeat, volume, `users`, `you` |
| `POST /api/command` | token | `{action}`: `play` `pause` `toggle` `next` `prev` `seek{ms}` `playIndex{index}` `playSong{song}` `addSong{song}` `addSongNext{song}` `addSongAt{index, song, beforeVideoId?}` `move{from, to, fromId?}` `remove{index, videoId?}` `volume{level 0..1}` `shuffle` `repeat`. The optional ids name the song the page means; on a mismatch the edit is refused. Removing the playing row is refused |
| `GET /api/search?q=` | token | YouTube Music search → `{songs: [song], artists: [card], albums: [card], playlists: [card]}` |
| `GET /api/browse?id=&kind=` | token | The page behind a card → `{kind, browseId, title?, subtitle?, songs: [song], sections: [{title, items: [card]}]}` (sections only on artist pages) |
| `GET /api/lyrics` | token | Lyrics for the current track → `{found, videoId, synced?, source?, lines: [{at, text}]}`; `pending: true` while the track's duration is still unknown |

A `song` is `{videoId, title, artist, thumbnailUrl, durationText}`.
A `card` is `{kind, browseId, title, subtitle, thumbnailUrl}`.

## Notes and limits

- Treat the PIN as a lock against strangers on a shared network,
  not as real security: LAN traffic is plain HTTP. The lock is at
  least a real one — wrong PINs are throttled and lock out, and
  request bodies are capped at 64 KB and refused before any auth
  check.
- Relay mode encrypts the path (both legs TLS) but the relay is a
  pipe, not end-to-end encryption: the tunnel and the VPS relay can
  see the traffic pass.
- State updates are polled (1 s), not pushed; good enough for a
  remote, and it keeps the server trivially simple.
