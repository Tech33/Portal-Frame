# Keep AirPlay JNI entry points and listener callback methods from being stripped by R8.
-keep class com.portalhacks.frame.airplay.AirPlayNative { *; }
-keep interface com.portalhacks.frame.airplay.AirPlayListener { *; }
-keep class * implements com.portalhacks.frame.airplay.AirPlayListener { *; }
