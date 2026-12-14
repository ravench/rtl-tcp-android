# SPDX-License-Identifier: GPL-2.0-or-later

# JNI: librtltcpserver.so binds the native methods by class and method name
-keep class app.rtltcpserver.usb.RtlSdrNative {
    native <methods>;
    *;
}

# JNI calls back into SampleSink.onSamples(byte[], int) by name (GetMethodID)
-keep interface app.rtltcpserver.usb.SampleSink { *; }
-keep class * implements app.rtltcpserver.usb.SampleSink {
    void onSamples(byte[], int);
}
