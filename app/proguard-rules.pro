# JSch uses reflection for some crypto providers; keep it intact in release.
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**
