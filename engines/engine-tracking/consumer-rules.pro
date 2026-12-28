# Optional ARCore SDK — preserve all classes and members in Release APKs
-keep class com.google.ar.core.** { *; }
-dontwarn com.google.ar.core.**

# Preserve @JsonModel Gson DTOs across R8 releases
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
-keep @com.example.wiprober.JsonModel class * { *; }
