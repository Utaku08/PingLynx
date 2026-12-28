# Preserve generic signatures, inner classes, enclosing methods & annotations for Gson/R8
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*

# Preserve all @JsonModel Gson DTOs across R8 releases
-keep @com.example.wiprober.JsonModel class * { *; }

# Vault DTOs (Wi-Fi password vault Keystore AES-256-GCM)
-keep class com.example.wiprober.engine.tools.VaultWifiEntry { *; }
-keep class com.example.wiprober.engine.tools.VaultRedactedSummary { *; }
-keep class com.example.wiprober.engine.tools.VaultPinMeta { *; }

# Network Guard DTOs & WorkManager Worker reflection entry point
-keep class com.example.wiprober.engine.guard.GuardScanConfig { *; }
-keep class com.example.wiprober.engine.guard.GuardScheduleMode { *; }
-keep class com.example.wiprober.engine.guard.GuardScheduleMode$** { *; }
-keep class com.example.wiprober.engine.guard.GuardHostObservation { *; }
-keep class com.example.wiprober.engine.guard.NetworkGuardWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
