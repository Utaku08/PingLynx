# Gson reflects over project-storage and ESX DTOs. Preserve their fields,
# enum constants, constructors and generic element types across R8 releases.
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
-keep @com.example.wiprober.JsonModel class * { *; }

# Keep kotlinx.serialization annotations and generated serializers if used.
-keepattributes *Annotation*,InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.example.wiprober.**$$serializer { *; }
-keepclassmembers class com.example.wiprober.** {
    *** Companion;
}
-keepclasseswithmembers class com.example.wiprober.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-dontwarn kotlinx.serialization.**

# Room (if adopted in additive migrations / future modules)
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }
-dontwarn androidx.room.**

# NetMonster Core (cellular telephony reflection helpers)
-keep class app.netmonster.core.** { *; }
-keep class cz.mroczis.netmonster.core.** { *; }
-dontwarn app.netmonster.core.**
-dontwarn cz.mroczis.netmonster.core.**

# JSch (SSH/Telnet dynamic cipher, MAC, and KEX class loading)
-keep class com.jcraft.jsch.** { *; }
-keepclassmembers class com.jcraft.jsch.** { *; }
-dontwarn org.ietf.jgss.**
-dontwarn com.jcraft.jzlib.**
-dontwarn org.bouncycastle.**
-dontwarn com.sun.jna.**
-dontwarn org.apache.logging.log4j.**
-dontwarn org.newsclub.net.unix.**
-dontwarn org.slf4j.**

# SNMP4J (optional reflection compatibility)
-keep class org.snmp4j.** { *; }
-dontwarn org.snmp4j.**

# Optional ARCore SDK accessed via reflection (Play-Store-Free fallback chain)
-keep class com.google.ar.core.** { *; }
-dontwarn com.google.ar.core.**
