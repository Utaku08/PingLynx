# R8 consumer rules for :core:core-storage (SQLite/Gson persistence entities).
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
-keep @com.example.wiprober.JsonModel class * {
    <fields>;
    <init>(...);
    <methods>;
}
-keep class com.example.wiprober.data.db.** { *; }
-keepclassmembers enum com.example.wiprober.data.db.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
