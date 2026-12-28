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

# Preserve @JsonModel Gson DTOs across R8 releases
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
-keep @com.example.wiprober.JsonModel class * { *; }
