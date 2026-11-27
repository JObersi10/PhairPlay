# Google Cast — reverse-engineering notes

**Status: screen-receiving is not implementable in a sideloaded app. Confirmed
first-hand against a real receiver, not assumed.** DIAL app-launch is open and is
the only non-walled door. This file is the write-up for whoever picks it up.

The short version: being a Cast **receiver** (so a phone can cast *to* PhairPlay)
requires a **Google-signed device certificate** that only Google-certified
hardware ships with. We cannot obtain or forge one, and a live capture off a real
device — including an `adb logcat` of the receiver's own Cast runtime during a real
mirror + a real Apple Music cast — shows the wall sits at the application layer
where nothing on this side of the socket can move it. The full trace is in
"Live protocol trace" below.

## What was tested

A Cast session was observed live on a real receiver on the LAN — a TCL "UnionTV"
Android/Google TV box (`md=UnionTV`, firmware `cast_build_revision 3.72.446070`),
advertising at `192.168.0.8`. The capture was **passive and read-only**: mDNS
browse, SSDP discovery, and GETs to the device's own public HTTP endpoints. The
device itself was never modified, paired with, or written to.

While a phone was actively casting **screen mirroring** to it.

## What a Cast receiver exposes

mDNS `_googlecast._tcp`, TXT record (idle, then mid-mirror):

```
id=f32746c2...        # device id
cd=83C4A28D...        # per-boot token
ve=05                 # protocol version
md=UnionTV            # model
fn=Living Room TV     # friendly name
ca=264709             # capability bitmask
st=0   -> st=1        # 0 idle, 1 session active   <-- flipped when the cast started
rs=    -> rs=Screen Mirroring   # receiver status text  <-- named the session type
```

`st`/`rs` are the only session facts that leak, and they leak because mDNS is
multicast. Everything else about the session is inside the TLS channel.

DIAL, over SSDP (`urn:dial-multiscreen-org:service:dial:1`):

```
LOCATION: http://192.168.0.8:8008/ssdp/device-desc.xml
SERVER:   Linux/4.4.3+, UPnP/1.0, Chromecast/1.6.18
Application-URL: http://192.168.0.8:8008/apps/
```

The device description advertises `manufacturer=TCL`, `modelName=UnionTV`, and the
DIAL REST base at `:8008/apps/`.

`GET http://192.168.0.8:8008/setup/eureka_info?options=detail` returns device
detail with no auth, including the device's **RSA public key** (`public_key`,
2048-bit) — the identity half of the keypair. The private half, and the
Google-signed cert over it, never leave the device.

## The wall, with evidence

Two things that look like they should help, and don't:

1. **The TLS server cert on :8009 is a throwaway.** Captured live:

   ```
   subject = CN=f32746c2-22b7-2678-95e4-a66ef5995240
   issuer  = CN=f32746c2-22b7-2678-95e4-a66ef5995240   # self-signed
   notBefore Nov 27 08:24:03 2026   notAfter Nov 29 08:24:03 2026   # ~2 days
   ```

   Self-signed, device-UUID CN, two-day validity. This is **not** the Google
   device cert — it is a disposable key for the transport. MITMing :8009 gets you
   this and nothing more.

2. **The real auth is application-layer, after the TLS handshake.** Over the
   `urn:x-cast:com.google.cast.tp.deviceauth` namespace the sender issues a
   `DeviceAuthMessage` challenge; the receiver must answer with an `AuthResponse`:

   ```
   AuthResponse {
     signature                 # over the sender nonce + the TLS peer cert
     client_auth_certificate   # the receiver's device cert — Google-signed
     client_ca[]               # intermediate CA certs up to Google's Cast root
   }
   ```

   The signature must verify against `client_auth_certificate`, and that cert
   must chain to **Google's built-in Cast root CA** (a CRL is also checked).
   Official senders (Chrome, the YouTube/Netflix apps, Android screen cast)
   **refuse the session** if the chain is absent or not Google-signed. A
   sideloaded receiver has no such cert and cannot mint one.

Because the mirror media (and any `com.google.cast.media` remoting) rides a
separate RTP channel whose keys are exchanged *inside* this authenticated
control channel, there is nothing to receive until auth passes. The live capture
bears this out: a full screen-mirror session was running and the only things
observable from another host on the LAN were `st=1`, `rs=Screen Mirroring`, and
encrypted bytes.

## PhairPlay-specific blockers (on top of the cert wall)

- **Port 8009 is already held by `com.amazon.cast.sink`** on the Fire TV — Amazon
  ships its own Cast receiver, and a sideloaded app cannot bind the port even if
  it could pass auth.
- Even granting both, the screen-mirror decode path would still need the Cast
  Streaming (mirroring) RTP implementation — a second, independent body of work.

## What *is* open

- **DIAL app-launch.** No device-auth. Confirmed live: `GET :8008/apps/Netflix`
  returned `200 <state>stopped</state>` (registered, not running), while
  `YouTube`, `Spotify`, `DefaultMediaReceiver` returned `404` (not installed on
  this box). DIAL lets a sender *launch and stop a registered native app* on the
  receiver; it is a control signal, **not** a media stream and **not** mirroring.
  For PhairPlay this is low value — the Fire TV's own stack already answers DIAL,
  and it only wakes apps that are installed and DIAL-registered.
- **Cast *sender* role.** Being a sender needs no Google cert (every open-source
  `castv2` library is a sender). PhairPlay could cast *to* Cast devices. This is
  off PhairPlay's receiver mission and is noted only for completeness.

## Recommendation

Do not attempt a Cast screen-receiver. It cannot work sideloaded, for a reason
that is structural (Google's PKI) rather than an unsolved engineering problem, and
the live capture confirms there is no observable seam to exploit. AirPlay and
Miracast already cover "mirror a phone/laptop screen to the TV"; Cast mirroring
would only add Android-native senders, and those are exactly the senders that
enforce the cert check hardest.

If a Cast entry point is ever wanted purely for discoverability, DIAL is the only
buildable piece — and even then, weigh it against the Fire TV already answering
DIAL on its own.

## Related

For the `googletv` edition specifically: Google TV / Chromecast hardware cannot
*send* Miracast (Google removed Wi-Fi Display source support), but nothing stops a
Google TV device from acting as a Miracast **sink**. `MiracastReceiver` already
exists in the tree; re-enabling it for the `googletv` flavor is a separate,
unrelated task tracked outside this file.

## Live protocol trace (adb logcat off the receiver)

The receiver box (TCL UnionTV) has adb enabled, so its own Cast runtime was logged
(`adb logcat`, read-only) through a real screen-mirror session and a real Apple
Music cast. The receiver stack is Google's own **`cast_shell`** (Chromium Cast
runtime) + `GCastSink` + `cast_V2mirroringAndroid` — not Amazon's sink. This is
exactly the role PhairPlay would have to fill.

**1. Device auth fired and passed — this is the only gate.**

```
cast_shell  CastV2.Authenticate.Challenge.In = 11
cast_shell  CastV2.Authenticate.Response.Out = 11
```

The receiver answered the sender's challenge with its signed `AuthResponse`. Every
challenge was answered because this box has the Google-signed device cert. A
receiver that cannot answer gets no further — nothing below happens.

**2. Mirroring is the Cast Streaming OFFER/ANSWER, and the media keys ride the
control channel.** The sender's OFFER, logged verbatim by `cast_channel_receiver.cc`
(key bytes masked by cast_shell, but present on the wire):

```json
{"offer":{"castMode":"mirroring","supportedStreams":[
  {"type":"audio_source","codecName":"aac","sampleRate":48000,"channels":2,
   "bitRate":128000,"ssrc":1,"rtpPayloadType":127,"rtpProfile":"cast",
   "timeBase":"1/48000","aesKey":"<16 bytes>","aesIvMask":"<16 bytes>","index":0},
  {"type":"video_source","codecName":"h264","profile":"main","level":"4",
   "resolutions":[{"width":1920,"height":1080}],"maxBitRate":6000000,
   "maxFrameRate":"30000/1001","ssrc":11,"rtpPayloadType":96,"rtpProfile":"cast",
   "timeBase":"1/90000","aesKey":"<16 bytes>","aesIvMask":"<16 bytes>","index":1}],
  "udpPort":2346},"seqNum":1,"type":"OFFER"}
```

Receiver ANSWER:

```json
{"answer":{"castMode":"mirroring","sendIndexes":[0,1],"ssrcs":[2,12],
  "udpPort":55696,"receiverRtcpEventLog":[0,1],"result":"ok"},"seqNum":1,"type":"ANSWER"}
```

Then media flowed (`cast_receiver.cc: Key frame, size=12362` …) on UDP 2346→55696.

The decisive detail: **`aesKey`/`aesIvMask` are delivered inside the OFFER**, i.e.
inside the authenticated control channel. The RTP media is plain AES-128; the only
thing protecting it is that you cannot read the OFFER until you have passed auth.
H.264 main@L4.0 1080p + AAC is a decode path PhairPlay already has. So the entire
difficulty is step 1; steps 2–3 are easy and now fully documented.

**3. Media-app casts (Apple Music, YouTube, Netflix) are a different mechanism
entirely — a web receiver, not a stream from the phone.** Apple Music launched a
**CAF web-receiver app** inside cast_shell's Chromium:

```
Cast App (8A86881D): caf_receiver/v3/cast_receiver_framework.js loaded
CONSOLE: apps.mzstatic.com/content/chromecast-music-app/build/p-e3671601.js
media_drm_bridge: key_system = com.widevine.alpha  (audio/mp4 mp4a.40.2, video/mp4 avc1)
media_drm_bridge: SetServerCertificate(705 bytes)  ->  OnSessionKeysChange
```

The phone sent only a "launch app 8A86881D + load these tracks" command; the TV
then fetched the **Widevine-DRM'd** audio from Apple's servers itself. Hosting
these apps requires the full CAF/Chromium Cast runtime (cast_shell) AND the
content provider's app registered against your (certified) device — strictly
harder than mirroring, not easier.

**4. The cert/key is not reachable on the device.** With the user's permission,
the box was probed over adb (read-only):

```
adb root           -> "adbd cannot run as root in production builds"
adb shell id       -> uid=2000(shell)  (no root)
ls /data/data/com.google.android.gms  -> Permission denied
```

The Cast identity lives in GMS, unreadable as `shell` on a locked production build.
Rooting could in principle reach it, but (a) it risks bricking and is not cleanly
reversible, and (b) the key is this one device's singular, Google-signed identity —
embedding it in PhairPlay would be impersonating specific certified hardware and
redistributing its licensed identity, which is out of scope on purpose. So there is
no path from "we have a real receiver on the LAN" to "PhairPlay can receive casts".

**Net:** every layer was observed first-hand, and every layer is open *except* the
device-auth cert — which is closed by construction (Google's offline-verified PKI)
and unreachable on the hardware. Verdict unchanged, now proven rather than argued.

## References (public)

- oakbits, "Google Cast Protocol: Receiver Authentication" —
  https://oakbits.com/google-cast-protocol-receiver-authentication.html
- Tristan Penman, "Chromecast Device Authentication" (2025) —
  https://tristanpenman.com/blog/posts/2025/03/22/chromecast-device-authentication/
- "shanocast — Making a Chromecast receiver" (reaches the same cert conclusion) —
  https://xakcop.com/post/shanocast/
- rleroi/cast-dial-notes (DIAL-without-Google, YouTube cast flow) —
  https://github.com/rleroi/cast-dial-notes
- thibauts/node-castv2 (CASTV2 over TLS, sender side) —
  https://github.com/thibauts/node-castv2
- Open Screen `libcast` (the one open receiver-side effort; Chromium tree) —
  https://chromium.googlesource.com/openscreen/+/refs/heads/main/cast
- Yingtong Li, "Disabling device authentication on Android with Xposed" (shows the
  check lives in Play services on the *sender*) —
  https://yingtongli.me/blog/2019/12/20/gcast-auth.html
