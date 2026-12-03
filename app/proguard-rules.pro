# Keep MediaPipe JNI classes and protobuf/framework callbacks used natively.
-keep class com.google.mediapipe.** { *; }
-dontwarn com.google.mediapipe.**

# Keep CameraX camera2 config providers instantiated via reflection.
-keep class androidx.camera.** { *; }
-dontwarn androidx.camera.**

# Keep protobuf lite / auto-value internals referenced by MediaPipe tasks.
-dontwarn com.google.protobuf.**
-dontwarn sun.misc.Unsafe
-dontwarn javax.annotation.**
-dontwarn org.checkerframework.**
-dontwarn com.google.errorprone.annotations.**
