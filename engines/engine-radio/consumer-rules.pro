# NetMonster Core (cellular telephony reflection helpers)
-keep class app.netmonster.core.** { *; }
-keep class cz.mroczis.netmonster.core.** { *; }
-dontwarn app.netmonster.core.**
-dontwarn cz.mroczis.netmonster.core.**

# Preserve @JsonModel Gson DTOs across R8 releases
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
-keep @com.example.wiprober.JsonModel class * { *; }
