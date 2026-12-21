<!-- SPDX-License-Identifier: GPL-2.0-or-later -->
# Privacy policy of RTL-TCP Server

This is the privacy policy of the Android app RTL-TCP Server
(`live.blackwings.rtltcpserver`), published by the owner of the GitHub project
[ravench/rtl-tcp-android](https://github.com/ravench/rtl-tcp-android).
Last changed on 21 December 2026.

## In short

The app collects no data about you. It has no accounts, no ads, no analytics and no crash
reporting. It makes no connections to the internet, and its developer receives nothing from it.

## What the app sends in your local network

The app is a server: it waits for a program that you connect to it. While the server is
switched on:

- It sends the radio samples of your RTL-SDR stick to the program that connects to it, and
  accepts settings such as the frequency from that program.
- It announces itself with mDNS/DNS-SD so that programs can find it. The announcement contains
  the name "rtl_tcp on" followed by the model name of your phone, its local address and the
  port.

As with `rtl_tcp` itself, there is no password and no encryption. Anyone who can
connect receives the samples and can change the stick's settings. By default the app serves only
the local network (Wi-Fi, Ethernet, the phone's hotspot, USB tethering) and closes connections
that arrive over mobile data or a VPN or come from a public internet address. If you choose "All
networks" or a fixed address in the settings, everyone who can reach the phone there can
connect. Use the app only in networks you trust.

Radio samples can contain whatever is transmitted on the frequency that is set. The app does
not decode, record or store them.

## What stays on the phone

- **Settings** (port, address, start frequency, sample rate, gain, switches) are stored in the
  app's private storage. They are not included in Android backups. Uninstalling the app or
  clearing its data deletes them.
- **The log** on the screen shows events of the running app, including the local network
  address of a connected program and the commands it sends. The app keeps it in memory only.
  The same lines go to Android's system log, which Android itself manages and overwrites.

## Permissions

The app asks for access to the USB stick, for notifications (to show that the server runs) and
for an exemption from battery optimisation (so that the stream does not stop when the screen is
off). It needs the network permission to be reachable in the local network. The
[README](README.md#permissions) lists every permission with its reason.

## Links

"Source code" and "Privacy policy" in the app open GitHub in your browser. GitHub's own privacy
statement applies there.

## Stores

If you install the app from a store such as Google Play or F-Droid, that store handles data
under its own policy.

## Changes and contact

Changes to this policy appear in this file, with their history. Questions and requests:
[open an issue](https://github.com/ravench/rtl-tcp-android/issues). Issues are public, so please
do not post private information there.
