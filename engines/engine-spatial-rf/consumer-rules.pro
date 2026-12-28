# R8 consumer rules for :engines:engine-spatial-rf (pure-JVM RF math & predictive modeling).
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
-keep @com.example.wiprober.JsonModel class * { *; }

# Serialized spatial, AP catalog, and predictive DTOs
-keep class com.example.wiprober.mapper.engine.HeatmapSample { *; }
-keep class com.example.wiprober.mapper.engine.HeatmapBounds { *; }
-keep class com.example.wiprober.mapper.engine.IdwConfig { *; }
-keep class com.example.wiprober.mapper.engine.ApLocatorConfig { *; }
-keep class com.example.wiprober.mapper.engine.ApSpacingPair { *; }
-keep class com.example.wiprober.mapper.engine.ApSpacingSummary { *; }
-keep class com.example.wiprober.engine.mapper.ApOnStickSurvey { *; }
-keep class com.example.wiprober.engine.mapper.ApCoverageMetrics { *; }
-keep class com.example.wiprober.engine.predictive.WallMaterial { *; }
-keep class com.example.wiprober.engine.predictive.WallSegment { *; }
-keep class com.example.wiprober.engine.predictive.PredictiveConfig { *; }
-keep class com.example.wiprober.engine.predictive.PoeBomEntry { *; }
-keep class com.example.wiprober.engine.predictive.PoeBomSummary { *; }
-keep class com.example.wiprober.engine.predictive.BandRadioSpec { *; }
-keep class com.example.wiprober.engine.predictive.ApProfile { *; }
-keep class com.example.wiprober.engine.predictive.PlacedAp { *; }
