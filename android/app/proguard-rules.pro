# WebRTC uses JNI and reflection on its own classes.
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**
-dontwarn org.chromium.build.BuildHooksAndroid
