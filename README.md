<!-- SPDX-License-Identifier: GPL-2.0-or-later -->
# RTL-TCP Server

An Android app that turns a phone (or tablet, or TV box) with an RTL-SDR USB stick into an
`rtl_tcp` server: SDR programs on other computers on the same network connect to it and
receive the raw I/Q samples, exactly as from `rtl_tcp` on a PC.

The main goal is reliability: the server should keep working for hours with the screen off,
survive clients that come and go, and recover from USB trouble without anyone touching the
phone.

## What it does to stay up

- **Keeps listening.** The listening socket stays open as long as the server runs. When a
  client leaves (closes, resets or vanishes), the server is ready for the next one at once; no
  restart needed. If the port cannot be bound, it retries with backoff and shows why.
- **One client at a time.** While one client streams, a further connection gets nothing at
  all, as with a busy `rtl_tcp` (where it would wait in the listen backlog): it is held for
  1 s without data and then closed (at most 8 such connections at a time; more are closed at
  once). Clients take a header as "connected", so a busy server sends none. The streaming
  client is never disturbed. A discovery sweep that connects, reads the header and disconnects
  while the server is free does not even start the stick.
- **A vanished client does not block the server.** A new connection replaces the current
  client if that one has not started streaming yet, or if nothing could be sent to it for 5 s
  (for example because it vanished while the stick was unplugged). A client that disconnects
  is noticed at once, also while it is still waiting for the stick.
- **A slow client cannot block anything.** USB reading, sending to the client and applying the
  client's commands run on separate threads. Between USB and the network is a 16 MiB buffer
  (about 3.5 s at 2.4 MS/s); when the client reads too slowly, the oldest samples are dropped
  (whole I/Q pairs) and counted, together with any samples the USB driver layer had to drop.
  A client that stops reading entirely is disconnected once a single write to it has been
  stuck for 15 s. A new client never gets samples captured before it connected.
- **The stick keeps streaming between clients** (setting "Keep the stick streaming between
  clients", on by default). Reading starts as soon as the stick is opened and goes on when a
  client leaves; while no client streams, the samples are simply discarded. The app cancels a
  USB read only when the server stops, for a recovery step, or when the stick is gone. Why:
  stopping a read cancels the USB transfers in flight, and the USB host driver of the test
  phone (Android 10, MediaTek MT6761, kernel 4.9, MUSB host controller) mishandles that. On
  2026-12-15 a read stop left the stick's endpoint silent through every recovery step, an
  app restart and a re-plug until the phone was restarted; on 2026-12-17 a read stop crashed
  the kernel and the phone restarted by itself. Before this mode every client disconnect
  stopped a read. Side effects: the timeouts and the recovery ladder below also work while
  no client is connected, so a silent stick is found and repaired before a client arrives
  (the Stick card shows the sample rate actually arriving from USB); it costs more power
  while idle. Switched off, the app reads only while a client is connected, as before.
  For unattended use, also turn on "start on boot": a kernel crash restarts the phone.
- **USB errors are repaired while the client stays connected.** If reading fails, the stick
  is closed, opened again (backoff 0.5 s, 1 s, 2 s, then every 5 s, at once when a stick is
  plugged in), the client's settings (frequency, rate, gains, ...) are restored, and the same TCP
  connection continues. This also covers pulling the stick out and plugging it back in, as long
  as the client itself tolerates the silence: PocketSpectra, for example, gives up after 5 s
  without data and reconnects, which the server handles as a new client. A client that connects
  before a stick was ever found waits up to 2 s for it and is then closed without a header.
- **A stick that delivers no samples is walked through a recovery ladder.** Every time reading
  starts, the app first selects the stick's USB interface again, clears a halt on its bulk
  endpoint and resets its FIFO (harmless when nothing is wrong; nothing else ever clears such
  a halt, and closing and reopening the stick does not). If the first samples of a read do not
  arrive within 0.8 s, or later no samples arrive for 3 s (the log line then lists what the
  USB layer saw: transfers completed, empty, stalled, ...), or the endpoint cannot be prepared
  at all, the read is stopped and:
  1. the USB interface is selected again and reading restarts at once, without closing the
     stick;
  2. if it stays silent, the USB device is reset, the stick is closed (normally, not
     abandoned) and opened again with a fresh USB connection, and the settings are restored.

  Once samples flow again for about a second, the ladder starts from the beginning next time.
  When both steps failed, the screen and the notification say "re-plug it", and the device
  reset is retried after 10 s, 30 s and then every 60 s; plugging a USB device in or out or a
  new client connecting tries again at once. A client that stays connected gets samples as
  soon as an attempt works. A device reset can make Android report the stick as detached and
  attached again, sometimes with a new permission request. The native library writes a
  summary per read and its own messages to logcat (tags `rtltcpserver` and `libusb`).

  On the first test phone (Android 10, R820T stick behind a powered USB-C hub) a read sometimes
  started silent: about one in ten immediate reconnects and once after a rate change. Selecting
  the USB interface again (step 1) brought the samples back every time; the device reset has
  never been needed so far. Since then every read starts with that step, and a silent start
  is caught by the 0.8 s start timeout, so the connected client keeps its connection (most
  clients wait 5 s for data). With that version on the phone (2026-12-15) no silent start
  occurred any more: 0 of 20 immediate reconnects and 0 of 5 rate changes followed by garbage
  bytes, so the 0.8 s repair itself has not been exercised on a device yet.
- **Settings survive.** As with `rtl_tcp`, the tuner settings a client sets are kept while the
  server runs and applied to the stick whenever it is (re)opened. The bias tee is always
  switched explicitly (off unless asked for) after opening, so a stick left powered by another
  app does not keep DC on the antenna.
- **Android does not put it to sleep.** A foreground service with a notification runs the
  server; it holds a partial wake lock and a Wi-Fi lock while running. The app offers the
  exemption from battery optimisation; besides keeping the network up with the screen off, the
  exemption is what allows Android to restart the server by itself after it had to kill the
  app (Android 12+ refuses such a background restart otherwise; the app then posts a
  notification "tap to start"). "Start on boot" starts the server after a reboot, once the
  phone has been unlocked for the first time (the app is not direct-boot aware). An app update
  resumes a running server.
- **Doze.** On a charger or a powered dock Android does not enter Doze. On battery with the
  screen off it does after a while, and then only the exemption from battery optimisation
  keeps the network up for the app. The log records Doze and battery saver changes, and the
  screen and the notification say when the phone has no network address ("Wi-Fi is off or
  Android suspended it"). On the test phone a forced deep Doze cut Wi-Fi; the client dropped,
  and the server carried on by itself once the network was back.
- **Clients find it.** The server announces itself with DNS-SD (mDNS) as `_rtl_tcp._tcp`, as
  long as it has an address on the local network that it serves.

## Who can connect

`rtl_tcp` has no password, so by default the server serves the **local network only**:

- Clients on Wi-Fi, Ethernet, the phone's own hotspot and USB tethering are served, and so are
  programs on the phone itself (also through `adb forward`).
- Connections that arrive over mobile data or a VPN are closed at once, without a header.
- So are clients with a public address outside the phone's own subnet. A global IPv6 address on
  Wi-Fi is therefore not open to the internet, and neither is a port that the router forwards
  (unless the router replaces the sender's address with its own).

A refused connection does not count as a client, never replaces one and takes no waiting place;
the log says why it was refused. The check is made for every new connection with the networks as
they are at that moment, so it follows network changes and never touches a client that is
already streaming. The hotspot and USB tethering are no networks to Android's
`ConnectivityManager`; interfaces it does not know are judged by their name (`rmnet`, `ccmni`,
`tun` and so on are refused). The port is still visible as open from outside, because Android
accepts a connection before the app can look at it.

The settings also offer one fixed address, which serves everyone who can reach it (choose the
VPN address to serve a VPN), and "All networks", which serves everyone, also over mobile data.
With a fixed address the server is announced only if that is an IPv4 address on the local network.

## Supported sticks

All sticks librtlsdr knows (the RTL2832U id list of librtlsdr: generic RTL2832U/RTL2838
sticks, many DVB-T dongles), with the tuners E4000, FC0012, FC0013, FC2580, R820T/R820T2 and
R828D. The library is the RTL-SDR Blog fork of librtlsdr, so the RTL-SDR Blog V4 is supported
as well.

## Requirements

- Android 7.0 (API 24) or newer with USB host support (USB OTG).
- A USB OTG adapter or cable, or a USB-C stick/adapter. A powered USB hub is recommended: many
  phones supply little current, and the stick draws more with the bias tee on.
- Wi-Fi (or Ethernet) on the same network as the clients.

## Building

- JDK 17
- Android SDK with platform 36 and build tools, NDK 27.0.12077973, CMake 3.22.1
  (`sdkmanager "platforms;android-36" "ndk;27.0.12077973" "cmake;3.22.1"`)
- Point `ANDROID_HOME` (or `local.properties` with `sdk.dir=...`) at the SDK.

```
./gradlew assembleDebug
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`. Tests and lint:
`./gradlew testDebugUnitTest lintDebug`. `./gradlew assembleRelease` builds a minified release
APK; it is unsigned unless signing values are set (see [RELEASING.md](RELEASING.md)). Two clean
release builds of the same commit in different directories were identical byte for byte on macOS
(2026-12-21), and so were the unsigned release APKs of commit `eb55d1a` from GitHub's Linux CI and
from a Mac (2026-12-22).

The native part (libusb, librtlsdr and a small JNI layer) is built from source by Gradle; see
[THIRD_PARTY.md](THIRD_PARTY.md).

## Using it

1. Plug in the stick. Android asks whether to open RTL-TCP Server for it; tick "always" so the
   permission is remembered (also after re-plugging and rebooting).
2. Switch the server on. The screen shows the address to connect to, e.g. `192.168.1.20:1234`.
3. Allow the app to run without battery restrictions when it asks.

### PocketSpectra

PocketSpectra finds the server by itself in its server search, either through the DNS-SD
announcement (`_rtl_tcp._tcp`) or through its address sweep on port 1234. Both only look inside
the same private /24 network as the phone running PocketSpectra. Otherwise enter
`address:port` by hand. While another client is streaming, the server answers no header, so it
does not show up as free.

### Other clients

Any `rtl_tcp` client works. Use the address and port shown in the app:

- SDR++: source "RTL-TCP", host and port.
- GQRX / gr-osmosdr: device string `rtl_tcp=192.168.1.20:1234`.
- SDR#: source "RTL-SDR (TCP)", host and port.
- `rtl_power`-like tools and scripts that speak the `rtl_tcp` protocol.

## USB transfer size

Each USB transfer holds about 30 ms of samples: twice the sample rate times 0.03 s, rounded
down to a multiple of 512 bytes and kept between 16 KiB and 64 KiB. At 240 kS/s that is
16 KiB (34 ms), at 1.92 MS/s and above 64 KiB. Larger transfers at low rates made the stream
arrive in bursts (one 64 KiB block every 137 ms at 240 kS/s). The size is chosen each time
reading starts.

## Protocol

As librtlsdr's `rtl_tcp`: on connect the server sends 12 bytes, `RTL0`, the tuner type and the
number of gain steps (both uint32 big endian), then unsigned 8 bit I/Q samples. Commands from
the client are 5 bytes (1 byte code, uint32 big endian value):

| Code | Command |
|---|---|
| 0x01 | centre frequency (Hz) |
| 0x02 | sample rate (Hz) |
| 0x03 | gain mode (0 auto, 1 manual) |
| 0x04 | tuner gain (tenths of dB) |
| 0x05 | frequency correction (ppm) |
| 0x06 | IF gain (stage in the high 16 bits, tenths of dB in the low 16) |
| 0x07 | test mode |
| 0x08 | RTL AGC |
| 0x09 | direct sampling (0 off, 1 I, 2 Q) |
| 0x0a | offset tuning |
| 0x0b | RTL crystal frequency |
| 0x0c | tuner crystal frequency |
| 0x0d | tuner gain by index |
| 0x0e | bias tee |

Unknown codes are logged and ignored. Every command and its result appears in the app's log.

## Permissions

| Permission | Why |
|---|---|
| `INTERNET` | Needed for any socket, also on the local network. The app makes no outgoing connections. |
| `ACCESS_NETWORK_STATE` | Notice network changes to update the addresses and the announcement. |
| `CHANGE_WIFI_MULTICAST_STATE` | Android 14+ requires one of a short list of permissions for a "connected device" foreground service before a USB permission exists (e.g. at boot); this is the one that fits mDNS. |
| `WAKE_LOCK` | Keep the CPU and Wi-Fi awake while the server runs. |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE` | Run the server as a foreground service for a USB device. |
| `POST_NOTIFICATIONS` | Show the ongoing notification (Android 13+). The server also runs without it. |
| `RECEIVE_BOOT_COMPLETED` | "Start on boot" (after the first unlock) and resuming after an app update. |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Ask for the exemption from battery optimisation; without it Android may cut the network while the screen is off. |

USB access is granted per stick through Android's own dialog.

## Privacy

No analytics, no tracking, no ads, no accounts. The app makes no connections to the internet.
It only listens on its TCP port and announces that port on the local network with mDNS. The full
text is in [PRIVACY.md](PRIVACY.md), which the app links to under "About".

## Not tested yet

Each item stays open until someone has tried it on a real phone and noted the result here.
Measured on 2026-12-14 (Android 10, R820T stick, powered USB-C hub):

- [x] Client disconnect and reconnect (next client streaming 50–152 ms after a hard kill of the previous one)
- [x] Sample rate change right after connecting (30 of 30 connections)
- [x] 1.92 MS/s and 2.4 MS/s without dropped samples on good Wi-Fi (10 min and 2 × 3 min, 0 dropped)
- [x] Screen off for 10 minutes while streaming
- [x] Stick on a USB hub (powered USB-C hub)
- [x] Busy behaviour (second client gets 0 bytes and is closed after about 1 s, first undisturbed)
- [x] Recovery by selecting the USB interface again (brought a silent stick back every time)
- [x] Selecting the USB interface at every read start (2026-12-15): no silent start in 20 immediate reconnects, 44 reads; adds up to about 110 ms to a start
- [x] 5 min at 2.4 MS/s and 5 min at 1.92 MS/s with that build: 0 dropped, no gap over 100 ms
- [x] Garbage bytes and invalid command values (refused, stream undisturbed)
- [x] Keeping the stick streaming between clients (2026-12-17): with no client the stick delivered 1.923 MS/s; three clients (1.92, 2.4, 1.92 MS/s, 10 s each, full rate, largest gap 30 ms) came and went without a single USB read being stopped
- [x] Continuous reading for 29 hours (2026-12-17 12:47 to 2026-12-18 17:30): no restart, no recovery step, no read stopped
- [x] Streaming with the screen off for 30 minutes (2026-12-18, continuous reading): 1.920 MS/s on average, largest gap 89 ms at the start and 14 to 30 ms after that, no drops
- [x] Quick reconnects with continuous reading (2026-12-18): 8 clients with 0.3 s pauses, each at full rate at once, no read stopped
- [x] Local network only (2026-12-21, Android 16 emulator, release build, no stick): loopback and Wi-Fi are served; a client from outside over the mobile interface is closed within 10 ms; address and announcement follow Wi-Fi off and on
- [x] The minified release build with a stick (2026-12-22): 60 s at 1.920 MS/s without an interruption, one gap of 0.8 s 3 s after connecting; installed over the debug build it kept the settings, and the running server came back by itself
- [x] Battery saver (2026-12-22, release build, with the battery exemption): 11 minutes at 1.920 MS/s, 10 of them with the screen off and battery saver on, power reported as unplugged; Android went into deep Doze, largest gap 64 ms, no interruption
- [x] Start on boot (2026-12-22, release build): after a kernel crash restarted the phone, Android's boot broadcast started the server 61 s after the kernel booted; a client then got 1.919 MS/s for 30 s without an interruption
- [x] The phone's own hotspot (2026-12-23, release build): 30 s at 1.919 MS/s, no interruption, 0 dropped; the address changed to the hotspot's 20 s after Wi-Fi went off
- [x] Unplugging and re-plugging the stick while a client is connected (2026-12-23, release build): 3 of 3 times the connection was kept, the settings were restored and samples came about 1 s after plugging in (gaps of 5 to 9 s in all); full rate afterwards, no permission question, no phone restart

Still open:

- [ ] Local network only with USB tethering, a VPN and mobile data on a real phone (only unit tests and the emulator so far)
- [ ] RTL-SDR Blog V4 stick
- [ ] Restart after Android killed the app, with and without the battery exemption (on the test phone killing the app while it was reading crashed the kernel, 2026-12-22, see Known limits)
- [ ] Battery saver without the battery exemption
- [ ] Wi-Fi lock behaviour on Android 14 and newer (see below)
- [ ] The device-reset step of the recovery and the long retry delays (the reset ran once, 2026-12-23, while the stick's plug was bouncing, and failed because the stick was gone)
- [ ] Silent read starts caught by the 0.8 s start timeout without the client reconnecting (no silent start has occurred since)
- [ ] Busy behaviour as seen by PocketSpectra's server search
- [ ] Idle power use of continuous reading, and a silent stick repaired before a client connects
- [ ] Smoother stream at 240 kS/s with the smaller transfers (only when the start sample rate is set to 240 kS/s; see Known limits)

## Known limits

- With the stick streaming between clients, the USB transfer size is chosen for the start sample
  rate when the stick is opened and kept when a client changes the rate, because changing it means
  stopping the read. A client that switches from 1.92 MS/s to 240 kS/s gets its samples in bursts
  of up to about 160 ms (measured 2026-12-18); no samples are lost. Set the start sample rate to the
  rate your client uses to get smaller transfers.
- Some phones' USB host drivers break when in-flight USB transfers are cancelled. On the test
  phone (Android 10, MediaTek MT6761, kernel 4.9, MUSB host) a read stop left the host stuck
  until a phone restart (2026-12-15) and twice crashed the kernel, which restarted the phone
  (2026-12-17, and 2026-12-22 when the app was killed while reading: the kernel log shows the MUSB
  driver's own bug check in `musb_urb_dequeue`). The app avoids stopping reads (see "keeps streaming between clients"), but the
  server stop, recovery steps, a removed stick and the end of the app's process still cancel a read. A stuck host needs a
  phone restart; after a kernel crash the phone restarts by itself, so turn on "start on boot"
  for unattended use.

- A stuck USB host controller in the phone cannot be repaired by an app. Seen once on the test
  phone (2026-12-15, Android 10, MediaTek, stick behind a powered USB-C hub): after 43 s
  without a client, every read completed 0 transfers with no error. Selecting the interface,
  a USB device reset, restarting the app and re-plugging the stick did not help, and another
  rtl_tcp app got no samples from the stick either; restarting the phone did. The app shows
  "Stick does not deliver samples; re-plug it, or restart the phone if that does not help" and
  keeps retrying. The stick was re-opened by itself after the re-plug.
- One streaming client at a time, as with `rtl_tcp`.
- No authentication and no encryption, as in `rtl_tcp` itself: anyone who can reach the port
  can receive the samples and retune the stick. Use it on trusted networks only. By default
  only the local network is served; see [Who can connect](#who-can-connect).
- Wi-Fi power save: from Android 14 the high-performance Wi-Fi lock is mapped to the
  low-latency lock, which only acts while the screen is on. With the screen off, Wi-Fi may
  enter power save and the throughput may drop.
- Phones that kill background apps aggressively may need further vendor-specific settings
  ("autostart", "app launch") besides the battery exemption.

## Licence

GPL-2.0-or-later, see [LICENSE](LICENSE). Third-party code (libusb, LGPL-2.1-or-later;
librtlsdr from the rtl-sdr-blog fork, GPL-2.0-or-later) is listed in
[THIRD_PARTY.md](THIRD_PARTY.md).
