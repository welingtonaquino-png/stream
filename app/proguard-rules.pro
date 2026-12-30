-keep class com.streamx.lite.model.** { *; }
-keep class com.streamx.lite.work.** { *; }
-keep class com.streamx.lite.epg.** { *; }
-keep class com.streamx.lite.ui.main.MainCatalogViewModel { *; }
-keep class org.videolan.libvlc.** { *; }
-dontwarn org.videolan.libvlc.**
-dontwarn okhttp3.**
-dontwarn okio.**

# ZXing QR Code Pairing
-keep class com.google.zxing.** { *; }
-keep class com.journeyapps.barcodescanner.** { *; }
-dontwarn com.google.zxing.**
-dontwarn com.journeyapps.**
