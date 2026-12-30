# Rivara Wear OS release shrinking rules.

-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# NewPipeExtractor (YouTube) uses reflection and runs JavaScript through Rhino.
-keep class org.schabi.newpipe.extractor.** { *; }
-keep class org.mozilla.javascript.** { *; }
-keep class org.mozilla.classfile.ClassFileWriter
-dontwarn org.mozilla.javascript.**
-dontwarn org.mozilla.classfile.**
-dontwarn javax.script.**
-dontwarn java.beans.**
-dontwarn jdk.dynalink.**

# jsoup / JSON libraries pulled in by NewPipe.
-keep class org.jsoup.** { *; }
-dontwarn org.jsoup.**
-keep class com.grack.nanojson.** { *; }

# kotlinx.serialization: keep generated serializers for core & wear models.
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class com.example.musicapp.** {
    *** Companion;
}
-keepclasseswithmembers class com.example.musicapp.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.example.musicapp.**$$serializer { *; }

# OkHttp optional platform integrations.
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
