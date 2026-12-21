<!-- SPDX-License-Identifier: GPL-2.0-or-later -->
# Google Play console answers

Prepared answers for the forms in Play Console. Checked against Google's pages on
21 December 2026 (links at the end); the forms change, so compare before submitting.

## Store listing

Texts and graphics are in `fastlane/metadata/android/en-US`. Privacy policy address:
`https://github.com/ravench/rtl-tcp-android/blob/main/PRIVACY.md` (also linked in the app under
"About"; Play requires both).

Google requires a feature graphic and 2 to 8 phone screenshots. The two screenshots come from an
emulator without a stick. Still missing: one of a running stream, taken on a phone with a stick
and without private addresses or notifications in the picture.

## App content

| Form | Answer |
|---|---|
| Privacy policy | the address above |
| Ads | no ads |
| App access | all functions are available without a login. Add the note below for the reviewers. |
| Data safety | see below |
| Foreground service permissions | see below |
| Government, financial, health, news app | no |
| Content rating | questionnaire, category for utilities; every question about content: no. The app shows no content and has no chat or sharing between users. |
| Target audience | 18 and over (a technical tool, not designed for children) |

Note for the reviewers:

> The app needs an RTL-SDR USB radio receiver (RTL2832U) connected to the phone. Without one,
> the server can still be switched on: the screen then shows "No stick" and the address it
> listens on. The video in the foreground service declaration shows the app with a receiver.

## Data safety

- Does the app collect or share any of the required user data types? **No.**
- With "no", the form asks nothing further about encryption or deletion.

Why: the developer receives nothing, and there are no SDKs that send data. Google defines
"collect" as transmitting *user data* off the device. What leaves the phone is:

- radio samples from the USB receiver, sent to a program that the user connects to the server.
  They are not one of the listed data types, and the transfer is the function the user starts.
  By default the app accepts connections from the local network only;
- the DNS-SD announcement in the local network with the phone's model name, address and port. It
  contains no name, account or persistent identifier.

Settings and the log stay on the phone.

## Foreground service: connectedDevice

Use case in the form: **Continuous Data Transfer to an External Device**.

Description:

> The app is a network server for an RTL-SDR radio receiver connected by USB. The user switches
> the server on in the app. The foreground service then reads the receiver's samples over USB
> without a break and passes them to a program the user has connected over the network. A
> notification shows the state and has a Stop button; the service ends when the user switches the
> server off.

If the task is deferred by the system:

> The server is not reachable and the receiver is not opened, so the program on the other device
> cannot connect, although the user has just switched the server on.

If the task is interrupted by the system:

> The radio stream stops at once and the connected program loses its signal. Samples cannot be
> fetched later: they are a live signal.

### Video

Google asks for a link to a video that shows the user setting up and connecting to the external
device *inside the app*, and the interaction with it, not system settings. About 40 seconds, one
take, a real phone, screen recording or filmed so that the stick is visible:

1. App open, server off, stick not connected: "Server stopped".
2. Switch the server on: "No stick".
3. Plug in the stick. Android asks for access; allow it (the app's own "Grant permission" button
   does the same). The Stick card shows its name and tuner and "Ready, waiting for a client".
4. Start a client program on a computer. The app shows "Streaming", the client and the rate.
5. Go to the home screen and open the notification shade: "Streaming to ...".
6. Screen off for a few seconds, on again: still streaming, the time has gone on.
7. Tap "Stop" in the notification, then show the app: "Server stopped".

No private addresses, station names or other apps' notifications in the picture: use a network
made for the recording and "Do not disturb". On the test phone, stopping a read has twice upset
the USB driver, so record step 7 last. An unlisted YouTube video is enough.

## REQUEST_IGNORE_BATTERY_OPTIMIZATIONS

Google Play allows asking for this exemption directly only if Doze or App Standby breaks the
app's core function. Play has no separate form for it at the time of writing; use this text if a
reviewer asks:

> The app's core function is to keep a USB radio receiver and a network client connected without
> a break, usually with the screen off for hours. In Doze, Android restricts network
> access and ignores wake locks, so the stream stops: on our test phone a forced Doze cut Wi-Fi
> and disconnected the client. Push messages (FCM) cannot replace this, because the data
> is a continuous live stream of several megabytes per second between two devices in the local
> network. The app asks only when the user taps "Allow" on a card that explains the reason. The
> server also works without the exemption, as long as Android does not enter Doze.

This is a judgement by Google's reviewers. The closest use case in Google's table is the
"peripheral device companion app" with a persistent connection, but its wording is about giving
the peripheral internet access, which is not the case here. If the exemption is refused: remove
the permission and open the list in the system settings instead
(`ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`, which needs no permission).

## Sources

- [Foreground service requirements](https://support.google.com/googleplay/android-developer/answer/13392821)
- [Data safety form](https://support.google.com/googleplay/android-developer/answer/10787469)
- [User data policy](https://support.google.com/googleplay/android-developer/answer/10144311)
- [Preview assets](https://support.google.com/googleplay/android-developer/answer/9866151)
- [Doze: acceptable use cases for the exemption](https://developer.android.com/training/monitoring-device-state/doze-standby)
- [Play App Signing](https://support.google.com/googleplay/android-developer/answer/9842756)
- [Testing requirements for new personal accounts](https://support.google.com/googleplay/android-developer/answer/14151465)
