# Keep persisted/wire Gson DTOs and Settings feature public contract under R8 shrinking.
-keep @com.example.wiprober.JsonModel class * { *; }
-keep class io.pinglynx.feature.settings.** { *; }
