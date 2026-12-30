# Keep WebSocket & ZXing classes used via reflection in release builds
-keep class org.java_websocket.** { *; }
-dontwarn org.java_websocket.**
-keep class com.journeyapps.barcodescanner.** { *; }
-keep class com.google.zxing.** { *; }
-dontwarn com.google.zxing.**
-keep class com.multidock.app.PortraitCaptureActivity { *; }
-keep class com.multidock.app.modules.ScreenPowerHelper { *; }
