# Keep WebView JavaScript interface methods
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Keep Room entities
-keep class com.chaya.app.database.** { *; }

# Called from Python (Chaquopy looks it up by name): yt-dlp's YouTube challenge solver runs through it.
-keep class com.chaya.app.platform.JsSolver { *; }
# Likewise: the engine hands search plugins to it (chaya_engine/plugins.py).
-keep class com.chaya.app.platform.BoxForEngine { *; }

# transcribe.cpp's bridge (src/main/cpp/chaya_transcribe.c) is found by its class's and methods' names; it calls nothing
# back.
-keepclasseswithmembernames class com.chaya.app.speech.Transcriber {
    native <methods>;
}

# TinyASR's bridge (src/main/cpp/chaya_tinyasr.c) is found by its class's and methods' names; it calls nothing back.
-keepclasseswithmembernames class com.chaya.app.speech.TinyAsr {
    native <methods>;
}

# libtorrent's library calls back into this class by name, and into the swig classes that extend its own.
-keep class org.libtorrent4j.swig.** { *; }
