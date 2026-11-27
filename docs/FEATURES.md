# PhairPlay — feature list

Fire TV receiver for AirPlay 2, DLNA and Miracast. What it does, as of 1.1.0.

## Receiving

| Protocol | Port | State |
|---|---|---|
| AirPlay 2 audio (RAOP) | 7000 | Working — ALAC and AAC |
| AirPlay screen mirroring | — | Working, iPhone and macOS; asks the sender for a keyframe on a cold start or a broken reference, so the first frame is not black |
| AirPlay video (YouTube, Safari …) | 7000 | Working — full quality, not a mirror |
| DLNA / UPnP MediaRenderer | 8200 | Working, including GENA eventing |
| Miracast (Wi-Fi Direct + WFD) | 7236 | Advertising; needs location granted on API < 33 |

Not currently implemented: Google Cast. Port 8009 is held by `com.amazon.cast.sink`, and a
receiver answers `DeviceAuthMessage` with a Google-CA-signed certificate chain.

Known hard limit: **macOS Music.app audio** (FairPlay v2 key derivation). Mirroring and Safari
audio from the same Mac are fine.

## Multiple senders

Off by default (**Multi-screen** in Settings). With it on, more than one sender can mirror at once,
each on its own tile, up to what the hardware H.264 decoder can carry — five instances / 248M px/s
on this Fire TV, which is two 1080p60 streams. While multi-screen is on every sender is advertised
**1080p** rather than the panel's full size, because one 1440p stream (221M px/s) plus anything else
does not fit, and whether a second screen worked would otherwise come down to which device connected
first. A tile is also re-costed from the real size its decoder reports, so a portrait phone booked at
the worst case hands the slack back.

Audio stays single-owner even across several mirrors: only one sender is heard at a time. Touching
the volume on a device hands it the output immediately — the clearest signal of which one you want —
and when the current owner goes quiet or disconnects, the output moves to whoever is still playing.
Audio and a competing audio-only session never mix; mirroring may be shared, audio may not.

`docs/MULTI_SCREEN.md` has the capacity model and the session policy.

## Remote control

The TV remote controls the **sender**, over DACP.

- Play / pause / next / previous
- D-pad left and right scrub — hold to seek, release to resume
- Requires both mDNS services to advertise `srcvers 350.0`; modern iOS withholds `DACP-ID`
  otherwise. See `CLAUDE.md`.

## Now Playing card

- Artwork, title, artist, album, composer/year, progress with elapsed and remaining
- Optional Shazam fingerprinting to name tracks a sender streams without metadata
- Source pill — "Audio from <device>"
- **MENU** cycles six layouts: full, small centred, and each of the four corners.
  Resets to full at the end of every session.
- **Hold MENU** for the extended credits panel
- **Back** ends the session and drops the sender's route
- Marquee for long titles; artwork held briefly across track changes so it does not flash
- Idle screensaver: dims, fades the backdrop, pixel-shifts for burn-in protection
- Picture-in-picture, with a layout built for the window rather than a scaled-down copy

## Audio-reactive backdrop

Three signals extracted from the decoded PCM before it reaches the speakers:

| Signal | Method |
|---|---|
| Bass | One-pole low-pass at 160 Hz |
| Vocals | Mid/side — band-passed `(L+R)/2` minus band-passed `(L−R)/2`, isolating centre-panned content |
| Treble | Above 4 kHz |

Each band is measured as a **rise above its own recent average**, not as a fraction of its peak —
a steadily-loud band sits at its own peak permanently, which pins the visual bright and motionless.
That rise is divided by a fixed per-band ceiling (`BAND_EXCESS_MAX`, 0.45/0.40/0.35 for
bass/vocal/treble): every band normalises against *itself* only. An earlier build tried an adaptive
ceiling that tracked the music, and it was removed — a ceiling that follows the loud parts divides
the music by itself, so the picture went lively for a minute and then flat. Every band now carries a
small absolute presence term as well (`BAND_PRESENCE_WEIGHT`), so a held note still lights its orb
instead of going dark exactly while something is sustained.

Three backdrops, selectable in Settings:

- **Dynamic** — four drifting, album-coloured blobs, each bounded to its own quadrant and each
  riding its own band, so the field changes shape rather than merely growing and shrinking
- **Projector** — three orbs on true black, one per band (left bass, middle vocals, right treble),
  orbiting on slow ellipses and fusing where they overlap. Built so nothing ever meets a frame edge.
- **Black** — nothing at all behind the card. The redraw loop stops entirely rather than painting
  a black rectangle sixty times a second.

Visuals are delayed by the measured output latency so they land with the sound, not ahead of it,
minus the spring's own rise time so the orb *peaks* on the beat rather than beginning to move on it.

Beat Pulse (Calm / Normal / Strong / Insane) is **per backdrop** — Dynamic and Projector keep
separate values, because the same multiplier is not the same strength across two different
geometries, and a single dial could only ever suit whichever was tuned last. Settings shows one
Beat Pulse row that edits whichever backdrop is selected; Orb speed appears only for Projector.
Intensity drives orb *size*, not alpha: raising it keeps adding movement, where raising alpha just
washed four screen-sized blobs toward white and read as a flash. A soft ceiling at the top lets
Insane keep growing instead of clipping flat.

In Dynamic each non-bass blob is pulled most of the way (`FIELD_BASS_LEAD`) toward the bass level,
so the field reads as one beat while its four colours still drift independently — per-band motion
suited the three separated Projector orbs but read as busy spread across one screen.

Palette comes from the artwork, with greyscale covers detected and kept grey rather than having a
hue invented for them. When a cover does not contain three separable colours, the shortfall is
filled with lighter and darker shades of the accents it *does* have — never with a rotated hue,
which is how an all-orange sleeve used to end up with blue and green orbs.

## A/V sync

**Audio delay** is the one dial, and it is the user's: it holds the audio back to meet the sender's
timeline, and the beat visuals follow it automatically.

Underneath it, `AudioRouteMonitor` watches which output is actually playing — HDMI, the TV's
speakers, wired, or a named Bluetooth sink — and when it is Bluetooth the *visuals* are held back a
further **350ms**, automatically. That figure is not shown and not settable. It is a property of the
transport rather than a preference: a Bluetooth speaker is late by about this much whether or not
anyone has an opinion, and it goes away the moment the speaker does. Audio delay still reads 0,
because 0 extra is what the user chose. The row says which speaker is being compensated, so the
adjustment is visible without being something to fiddle with.

The visuals move rather than the audio because the audio is the side that is already late — delaying
it further would only make it later.

350ms was measured by ear on this hardware against an SBC speaker, which is the codec this Fire TV
negotiates. Android exposes no API for the real figure: `AudioTrack.getTimestamp()`, which
`AudioStreamServer.outputLatencyMs()` already consults, stops at the HAL — the point where audio
leaves the box — and the encoder, the radio link and the speaker's own jitter buffer are all past it.

The compensation applies to a stream already playing, so connecting a speaker mid-track works. The
user's audio delay does not: it is pre-buffered as silence at stream start, so it lands on the next
connect.

## Cover art

AirPlay senders supply artwork. DLNA control points often do not, so:

1. `upnp:albumArtURI` from the DIDL-Lite document, when present
2. MusicBrainz → Cover Art Archive lookup by album and artist, falling back to album alone

Optional, off by default — a receiver reaching out to a third party should be the user's choice.
No API key required.

## Settings

PIN pairing (off / remember senders / every time) · which receivers run · device name ·
screensaver timeout · backdrop (Dynamic / Projector / Black) · Beat Pulse (per backdrop) · orb speed (Projector) · multi-screen · audio delay · volume mode ·
Back behaviour (stop stream / go home / exit) · stream-end behaviour · start on boot ·
Picture-in-picture · online cover art · playback quality

## Diagnostics

`http://<tv>:8001/` full dump, `:8002` streaming tail. Ring buffer holds events since app start —
reproduce first, then curl.
