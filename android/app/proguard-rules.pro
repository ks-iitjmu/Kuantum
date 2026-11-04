# JNA + UniFFI bindings are called reflectively from native code.
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class app.kuantum.crypto.** { *; }
-dontwarn java.awt.**
-dontwarn com.sun.jna.**
