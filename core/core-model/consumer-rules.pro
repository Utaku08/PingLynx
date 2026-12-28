# Keep persisted/wire Gson DTOs annotated with @JsonModel, including fields,
# constructors, generic type signatures, nested classes, and referenced enums.
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
-keep @com.example.wiprober.JsonModel class * {
    <fields>;
    <init>(...);
    <methods>;
}
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
