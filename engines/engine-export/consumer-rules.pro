# Preserve generic signatures, inner classes, enclosing methods & annotations for Gson/R8
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*

# Preserve all @JsonModel Gson DTOs across R8 releases
-keep @com.example.wiprober.JsonModel class * { *; }

# Ekahau / ESX archive DTOs
-keep class com.example.wiprober.EsxProjectWrapper { *; }
-keep class com.example.wiprober.EsxProject { *; }
-keep class com.example.wiprober.EsxThumbnail { *; }
-keep class com.example.wiprober.EsxHistory { *; }
-keep class com.example.wiprober.EsxProjectHistorysWrapper { *; }
-keep class com.example.wiprober.EsxProjectHistoryEntry { *; }
-keep class com.example.wiprober.EsxFloorPlansWrapper { *; }
-keep class com.example.wiprober.EsxFloorPlan { *; }
-keep class com.example.wiprober.EsxAccessPointMeasurementsWrapper { *; }
-keep class com.example.wiprober.EsxAccessPointMeasurement { *; }
-keep class com.example.wiprober.EsxSurveyLookupsWrapper { *; }
-keep class com.example.wiprober.EsxSurveyLookup { *; }
-keep class com.example.wiprober.EsxSurveysWrapper { *; }
-keep class com.example.wiprober.EsxSurvey { *; }
-keep class com.example.wiprober.EsxSurveyHistory { *; }
-keep class com.example.wiprober.RoutePoint { *; }
-keep class com.example.wiprober.Location { *; }
-keep class com.example.wiprober.WifiTrack { *; }
-keep class com.example.wiprober.Scanning { *; }
-keep class com.example.wiprober.PingSession { *; }
-keep class com.example.wiprober.EsxImagesWrapper { *; }
-keep class com.example.wiprober.EsxImage { *; }
-keep class com.example.wiprober.EsxAccessPointsWrapper { *; }
-keep class com.example.wiprober.EsxAccessPoint { *; }
-keep class com.example.wiprober.EsxMeasuredRadiosWrapper { *; }
-keep class com.example.wiprober.EsxMeasuredRadio { *; }
-keep class com.example.wiprober.EsxNotesWrapper { *; }
-keep class com.example.wiprober.EsxNote { *; }
-keep class com.example.wiprober.EsxWifiAdapterInformationsWrapper { *; }
-keep class com.example.wiprober.EsxWifiAdapterInformation { *; }
-keep class com.example.wiprober.EsxPictureNotesWrapper { *; }
-keep class com.example.wiprober.EsxPictureNote { *; }
-keep class com.example.wiprober.EsxNoteLocation { *; }
-keep class com.example.wiprober.PreservedEsxEntityKind { *; }
-keep class com.example.wiprober.PreservedEsxEntity { *; }
-keep class com.example.wiprober.EsxSourceCompatibility { *; }

# Local workspace manifest & survey DTOs
-keep class com.example.wiprober.ProjectSourceType { *; }
-keep class com.example.wiprober.ProjectSummary { *; }
-keep class com.example.wiprober.ProjectCatalog { *; }
-keep class com.example.wiprober.ImageInfo { *; }
-keep class com.example.wiprober.ProjectManifest { *; }
-keep class com.example.wiprober.FloorManifest { *; }
-keep class com.example.wiprober.SchemaTwoProjectManifest { *; }
-keep class com.example.wiprober.SchemaTwoFloorManifest { *; }
-keep class com.example.wiprober.LegacyProjectManifest { *; }
-keep class com.example.wiprober.StoredSurvey { *; }
-keep class com.example.wiprober.StoredNote { *; }

# Scan & photo pin DTOs
-keep class com.example.wiprober.ScanPoint { *; }
-keep class com.example.wiprober.WifiNetworkInfo { *; }
-keep class com.example.wiprober.ContinuousScanSession { *; }
-keep class com.example.wiprober.RoutePointWrapper { *; }
-keep class com.example.wiprober.ScanResultWrapper { *; }
-keep class com.example.wiprober.engine.mapper.SitePhotoPin { *; }
