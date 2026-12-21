<!-- SPDX-License-Identifier: GPL-2.0-or-later -->
# Releasing

One key signs the app for GitHub, F-Droid and Google Play, so an installed app can be updated
from any of the three. Whoever has the key can publish updates as this app, and without it no
update can be installed over an existing app. Never put the key or its password into this
repository, an issue or a chat.

## 1. Once: create and back up the key

The commands are for macOS. `keytool` belongs to the JDK and asks for a password; choose a long
new one. The name in the certificate is public.

```
mkdir -p -m 700 ~/Keys
```

```
keytool -genkeypair -keystore ~/Keys/rtl-tcp-server-release.p12 -storetype PKCS12 -alias rtltcp -keyalg RSA -keysize 4096 -sigalg SHA256withRSA -validity 10950 -dname "CN=RTL-TCP Server"
```

Put the password into the login keychain, so that it is in no file (it asks for it):

```
security add-generic-password -a rtltcp -s rtl-tcp-server-release -w
```

Back up:

1. Copy `rtl-tcp-server-release.p12` to two places outside this computer, for example two USB
   sticks kept apart.
2. Keep the password in a password manager, not next to the copies.
3. Check every copy. This must ask for the password and show the same SHA-256 each time:

```
keytool -list -v -keystore /Volumes/BACKUP/rtl-tcp-server-release.p12 -alias rtltcp | grep SHA256:
```

Note that SHA-256 fingerprint. It is public and is needed for F-Droid and for checking Play.

For Google Play, create a second key in the same way with the file name
`rtl-tcp-server-upload.p12`, the alias `upload` and the keychain name `rtl-tcp-server-upload`.
It only signs uploads, and Google can replace it if it is lost.

## 2. Every release: prepare

1. Set `versionCode` (+1 each time) and `versionName` in `app/build.gradle.kts`, and the version
   in `docs/fdroid/live.blackwings.rtltcpserver.yml`.
2. Write `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt` (at most 500 characters).
3. Update the store texts and "Still open" in the README: claim nothing that is not tested.
4. Commit and push. Wait until CI passes. Its last step prints the hashes of the unsigned APK
   built on Linux.
5. Tag the commit and push the tag (0.1.0 as the example):

```
git tag -a v0.1.0 -m "RTL-TCP Server 0.1.0" && git push origin v0.1.0
```

## 3. Every release: build and check

Build from a fresh clone of the tag, so that no local change gets in. The APK contains the hash
of its commit. JDK 17, the NDK and CMake versions as in the README.

```
git clone --branch v0.1.0 https://github.com/ravench/rtl-tcp-android ~/rtl-tcp-release && cd ~/rtl-tcp-release
```

First without the key, to compare with CI's hashes for the same commit (the run for the tag):

```
./gradlew assembleRelease && python3 tools/apk_hashes.py app/build/outputs/apk/release/app-release-unsigned.apk
```

If the first line equals CI's, the build is the same on macOS and Linux, and F-Droid's build
should match too. If it differs, the other lines show which file does. Then do not publish this
APK for F-Droid: find the cause, or build on Linux with the same versions and sign that APK.

Now the signed APK. The four values may also be in a file `keystore.properties` in the repository
root (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`; git ignores it), but then the
password is in a file.

```
RTLTCP_STORE_FILE=~/Keys/rtl-tcp-server-release.p12 RTLTCP_KEY_ALIAS=rtltcp RTLTCP_STORE_PASSWORD="$(security find-generic-password -s rtl-tcp-server-release -w)" RTLTCP_KEY_PASSWORD="$(security find-generic-password -s rtl-tcp-server-release -w)" ./gradlew --no-daemon assembleRelease
```

```
cp app/build/outputs/apk/release/app-release.apk rtl-tcp-server-0.1.0.apk
```

Check the signature (the SHA-256 must be the one noted in step 1) and compare with the unsigned
APK (expected: only the signature differs):

```
$ANDROID_HOME/build-tools/34.0.0/apksigner verify --print-certs rtl-tcp-server-0.1.0.apk
```

```
python3 tools/apk_hashes.py app/build/outputs/apk/release/app-release-unsigned.apk rtl-tcp-server-0.1.0.apk
```

Install the signed APK on a phone and stream with a real stick before publishing: the release
build is minified, the debug build is not. A phone with a debug build must uninstall that first,
because it has another signature.

## 4. GitHub

Create a release for the tag, marked as a pre-release while the app is a beta. Attach
`rtl-tcp-server-0.1.0.apk` under exactly this name (F-Droid's recipe expects it) and use the
changelog as the text.

## 5. Google Play

Do the first upload in this order, because the signing key can be changed only until the first
release in open testing or production.

1. Create the app and fill in the forms with [docs/play-console.md](docs/play-console.md). The
   privacy policy address must work, so push first.
2. Build the bundle with the **upload** key:

```
RTLTCP_STORE_FILE=~/Keys/rtl-tcp-server-upload.p12 RTLTCP_KEY_ALIAS=upload RTLTCP_STORE_PASSWORD="$(security find-generic-password -s rtl-tcp-server-upload -w)" RTLTCP_KEY_PASSWORD="$(security find-generic-password -s rtl-tcp-server-upload -w)" ./gradlew --no-daemon bundleRelease
```

3. Upload `app/build/outputs/bundle/release/app-release.aab` to **internal testing** only.
4. On the Play app signing page choose "Change key" and provide a copy of your own key. The page
   gives you the tool and the command; it encrypts `rtl-tcp-server-release.p12` for Google.
5. Check that the page now shows the SHA-256 noted in step 1 as the app signing key. If it does
   not, stop: apps from Play could then not be updated from GitHub or F-Droid. For new apps
   Google now also offers "quantum-ready" signing, which adds keys of its own; keep to your own
   key.
6. Install the app from the internal test on a phone that has the GitHub APK of a lower or equal
   version. It must update without uninstalling.
7. Only then go on to closed or open testing or production. Personal developer accounts created
   after 13 November 2023 first need a closed test with 12 testers for 14 days.

## 6. F-Droid

1. The GitHub release with the signed APK must exist.
2. In `docs/fdroid/live.blackwings.rtltcpserver.yml` fill in the commit hash of the tag and the
   certificate's SHA-256 (lower case, no colons), and remove the comments.
3. Fork [fdroiddata](https://gitlab.com/fdroid/fdroiddata), add the file as
   `metadata/live.blackwings.rtltcpserver.yml` and open a merge request. Its CI builds the app
   and compares it with the APK from GitHub.

Texts and pictures come from `fastlane/` in this repository. Later releases are picked up from
the tags by themselves.

## 7. Android developer verification

Certified Android phones are starting to install only apps whose package name and key are
registered by a verified developer: since 30 September 2026 for apps from participating stores
in Brazil, Indonesia, Singapore and Thailand, and worldwide from 2027. An app published on Google Play
is normally registered there automatically. If the GitHub or F-Droid release comes first,
register the package name `live.blackwings.rtltcpserver` with the key in Play Console
([Google's guide](https://developer.android.com/developer-verification)).
