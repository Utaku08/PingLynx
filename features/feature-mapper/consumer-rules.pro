# Keep persisted/wire Gson DTOs and Mapper UI state models under R8 shrinking.
-keep @com.example.wiprober.JsonModel class * { *; }
-keep class com.example.wiprober.ui.features.mapper.** { *; }
