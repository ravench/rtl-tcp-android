<!-- SPDX-License-Identifier: GPL-2.0-or-later -->
# Third-party code

The native library `librtltcpserver.so` is built from `app/src/main/cpp/` and
the vendored sources below (see `app/src/main/cpp/CMakeLists.txt`). Both are
linked statically.

| Component | Upstream | Version | Licence | Vendored in | Changes |
|---|---|---|---|---|---|
| libusb | https://github.com/libusb/libusb | tag `v1.0.30`, commit `87a55632db62c9bdc58cd31d3ccfa673f1bb017f` | `LGPL-2.1-or-later` | `third_party/libusb/` | none |
| rtl-sdr-blog (librtlsdr) | https://github.com/rtlsdrblog/rtl-sdr-blog | tag `V1.4.1`, commit `67d4a4ed54e964be128a69c05bf95625a16c52d2` | `GPL-2.0-or-later` | `third_party/rtl-sdr-blog/` | `third_party/patches/rtl-sdr-blog-android-fd.patch` |

The app also contains AndroidX (Jetpack Compose and others), the Kotlin standard library and
kotlinx.coroutines, unmodified from Google's Maven repository and Maven Central, all under
`Apache-2.0`. The licence texts are in the APK (`app/src/main/assets/licences`) and are shown in
the app under "About".

## libusb

Vendored: `libusb/` core (`core.c`, `descriptor.c`, `hotplug.c`, `io.c`,
`sync.c`, `strerror.c` and their headers), the Linux/POSIX backend from
`libusb/os/` (`linux_usbfs.*`, `linux_netlink.c`, `events_posix.*`,
`threads_posix.*`), `android/config.h`, `COPYING`, `AUTHORS`, `README`.
Left out: docs, tests, examples, Xcode/msvc projects, build system files and
all other OS backends.

Used through `libusb_wrap_sys_device()` with `LIBUSB_OPTION_NO_DEVICE_DISCOVERY`,
so the file descriptor from Android's `UsbDeviceConnection` is used directly.
libusb does not close a wrapped fd.

## rtl-sdr-blog

The RTL-SDR Blog fork of osmocom rtl-sdr; chosen because it is a superset of
upstream that also supports the RTL-SDR Blog V4 (R828D) stick.

Vendored: `src/librtlsdr.c`, `src/tuner_*.c`, `include/*.h`, `COPYING`,
`AUTHORS`, `README`. The command set of the app's rtl_tcp server follows the
`src/rtl_tcp.c` of the same commit (not vendored).

Pinned to the release tag `V1.4.1`. At the time of vendoring, master
(`81c394da3c97542734d16899d8b34c2fb62d76ba`) was only ahead by a new
`rtlsdr_get_pll_locked()` getter and documentation changes, nothing the
rtl_tcp command set uses.

Changes (`third_party/patches/rtl-sdr-blog-android-fd.patch`):

- `rtlsdr_open_fd(rtlsdr_dev_t **dev, int fd)`: opens the stick from a usbfs
  file descriptor (`libusb_wrap_sys_device`, no device discovery).
- `rtlsdr_open()` and `rtlsdr_open_fd()` share everything after the USB open
  (kernel driver check, claiming the interface, dummy write/reset, baseband
  init, tuner probing, Blog V4 detection, bias tee from EEPROM, tuner init)
  in a new static `rtlsdr_open_common()`. When detaching the kernel driver
  fails, open now returns -1 instead of 0.
- `rtlsdr_mark_lost(rtlsdr_dev_t *dev)`: sets `dev_lost`, so that
  `rtlsdr_close()` skips the wait for the async state and the register writes
  of `rtlsdr_deinit_baseband()`, and `rtlsdr_read_async()` returns
  `LIBUSB_ERROR_NO_DEVICE`.
- Async teardown (fixes a use-after-free in upstream's stop path, which could
  free transfers whose URBs were still in the kernel, and always did so when
  `dev_lost` was set):
  - every transfer has an atomic in-flight flag. It is set before submitting
    and cleared as the last step of the transfer callback when the transfer is
    not resubmitted. Transfers are only resubmitted while the state is
    `RUNNING`;
  - after a stop, `rtlsdr_read_async()` cancels whatever is still in flight
    and handles events (100 ms steps) until no transfer is in flight, for at
    most 2 s, also when the device is lost. Once it returns, no callback runs
    any more. Transfers that did not come back are leaked on purpose (not
    freed), the device is marked lost and `LIBUSB_ERROR_TIMEOUT` is returned.
    Any further `rtlsdr_read_async()` call is refused, and the device must be
    closed (`libusb_close` drops the leaked transfers from its list);
  - if every transfer has failed while running, it stops with
    `LIBUSB_ERROR_IO` instead of spinning forever;
  - it always leaves the async state `INACTIVE`. `rtlsdr_close()` waits at
    most 1 s for it;
  - `rtlsdr_cancel_async()` also calls `libusb_interrupt_event_handler()`, so
    a blocked event loop wakes at once instead of after its 1 s poll timeout.
  - The flags use C11 `<stdatomic.h>`.
- `rtlsdr_usb_recover(dev, step)`, only while no read is running:
  - step 1: `libusb_clear_halt(0x81)` (resets the data toggle on host and
    device), then the `rtlsdr_reset_buffer()` writes;
  - step 2: `libusb_set_interface_alt_setting(0, 0)` first (the host
    controller drops and re-adds the endpoint), then as step 1;
  - step 3: `libusb_reset_device()` (USB port reset; libusb re-claims the
    interface). The chip loses its configuration and the device is marked
    lost, so it must be closed and opened again.
  - Returns 0 or the first negative libusb code. Each sub-result goes to
    stderr.
- `rtlsdr_reset_buffer()` returns the error of its register writes instead
  of always 0. It still does both writes.
- Diagnostics:
  - per-read transfer counters (completed, zero length, bytes, and one count
    per non-completed status), updated atomically in the transfer callback
    and readable from any thread with `rtlsdr_get_async_stats()`;
  - a stderr line 1 s after the start of a read that has no data yet;
  - a summary line on stderr when `rtlsdr_read_async()` returns.

In the app, the JNI layer (`app/src/main/cpp/rtl_jni.c`) sets things up in
`JNI_OnLoad`:
- it redirects the process's stderr (fd 2) through a pipe to logcat (tag
  `rtltcpserver`), so the messages of librtlsdr show up there;
- it sets libusb's default log level to warning. With
  `USE_SYSTEM_LOGGING_FACILITY` (in `android/config.h`), libusb writes its
  own messages to logcat under the tag `libusb`.

Build options (as in the fork's own CMake): `rtlsdr_STATIC` for the static
library and `DETACH_KERNEL_DRIVER=1` (its `-DDETACH_KERNEL_DRIVER=ON`).

## Updating

1. `git clone` both repositories and check out the new release tag
   (`git ls-remote --tags <url>` lists them).
2. Replace the vendored files listed above with the new versions (same file
   set; for libusb check `android/jni/libusb.mk` for new source files and add
   them to `CMakeLists.txt`).
3. Apply the patch to the fresh rtl-sdr-blog tree:
   `patch -p1 -d third_party/rtl-sdr-blog < third_party/patches/rtl-sdr-blog-android-fd.patch`,
   resolve any rejects, then regenerate the patch with `diff -u` of
   `include/rtl-sdr.h` and `src/librtlsdr.c` against the unpatched upstream
   files.
4. Compare the new `src/rtl_tcp.c` command switch with
   `app/src/main/cpp/rtl_jni.c` (`command`) and update both the code and the
   command list comment there.
5. Update the versions and commit hashes in this file.
