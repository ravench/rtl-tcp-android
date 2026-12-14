# SPDX-License-Identifier: GPL-2.0-or-later

# JNI: librtltcpserver.so binds the native methods by class and method name
-keep class live.blackwings.rtltcpserver.usb.RtlSdrNative {
    native <methods>;
    *;
}

# JNI calls back into SampleSink.onSamples(byte[], int) by name (GetMethodID)
-keep interface live.blackwings.rtltcpserver.usb.SampleSink { *; }
-keep class * implements live.blackwings.rtltcpserver.usb.SampleSink {
    void onSamples(byte[], int);
}
