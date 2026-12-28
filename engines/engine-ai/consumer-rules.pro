# Preserve generic signatures, inner classes, enclosing methods & annotations for Gson/R8
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*

# Preserve all @JsonModel Gson DTOs across R8 releases
-keep @com.example.wiprober.JsonModel class * { *; }

# Smart Diagnose models & probe payloads
-keep class com.example.wiprober.engine.ai.SmartDiagnoseReport { *; }
-keep class com.example.wiprober.engine.ai.NetworkStory { *; }
-keep class com.example.wiprober.engine.ai.WifiLinkStageReport { *; }
-keep class com.example.wiprober.engine.ai.GatewayStageReport { *; }
-keep class com.example.wiprober.engine.ai.WanDnsStageReport { *; }
-keep class com.example.wiprober.engine.ai.SurveySpatialStageReport { *; }
-keep class com.example.wiprober.engine.ai.SecurityHygieneStageReport { *; }
-keep class com.example.wiprober.engine.ai.UsageGradeAssessment { *; }
-keep class com.example.wiprober.engine.ai.RootCauseFinding { *; }
-keep class com.example.wiprober.engine.ai.PrioritizedFix { *; }
-keep class com.example.wiprober.engine.ai.AiPingMetrics { *; }
-keep class com.example.wiprober.engine.ai.AiDnsMetrics { *; }
-keep class com.example.wiprober.engine.ai.AiSurveySpatialSnapshot { *; }
-keep class com.example.wiprober.engine.ai.AiSecurityProbeSnapshot { *; }

# Tool & telemetry payloads
-keep class com.example.wiprober.engine.ai.TelemetryCardData { *; }
-keep class com.example.wiprober.engine.ai.AiToolResult { *; }
-keep class com.example.wiprober.engine.ai.AiDegradedInfo { *; }
-keep class com.example.wiprober.engine.ai.AiChannelRating { *; }
-keep class com.example.wiprober.engine.ai.AiBandChannelReport { *; }

# LLM provider config & wire request/response DTOs
-keep class com.example.wiprober.engine.ai.LlmProviderConfig { *; }
-keep class com.example.wiprober.engine.ai.LlmMessage { *; }
-keep class com.example.wiprober.engine.ai.LlmHttpResponse { *; }
-keep class com.example.wiprober.engine.ai.OllamaChatRequestDto { *; }
-keep class com.example.wiprober.engine.ai.OllamaChatResponseDto { *; }
-keep class com.example.wiprober.engine.ai.OllamaMessageDto { *; }
-keep class com.example.wiprober.engine.ai.OllamaOptionsDto { *; }
-keep class com.example.wiprober.engine.ai.GeminiGenerateRequestDto { *; }
-keep class com.example.wiprober.engine.ai.GeminiGenerateResponseDto { *; }
-keep class com.example.wiprober.engine.ai.GeminiContentDto { *; }
-keep class com.example.wiprober.engine.ai.GeminiPartDto { *; }
-keep class com.example.wiprober.engine.ai.GeminiGenerationConfigDto { *; }
-keep class com.example.wiprober.engine.ai.GeminiCandidateDto { *; }
-keep class com.example.wiprober.engine.ai.OpenAiChatRequestDto { *; }
-keep class com.example.wiprober.engine.ai.OpenAiChatResponseDto { *; }
-keep class com.example.wiprober.engine.ai.OpenAiChoiceDto { *; }

# Chat & engine state DTOs
-keep class com.example.wiprober.engine.ai.AiChatMessage { *; }
-keep class com.example.wiprober.engine.ai.AiEngineState { *; }
-keep class com.example.wiprober.engine.ai.AiGroundedResponse { *; }

# Enums serialized by Gson/SQLite
-keep class com.example.wiprober.engine.ai.AiToolName { *; }
-keep class com.example.wiprober.engine.ai.DiagnoseStage { *; }
-keep class com.example.wiprober.engine.ai.DiagnoseSeverity { *; }
-keep class com.example.wiprober.engine.ai.FixEffort { *; }
-keep class com.example.wiprober.engine.ai.UsageCategory { *; }
-keep class com.example.wiprober.engine.ai.UsageGrade { *; }
-keep class com.example.wiprober.engine.ai.LlmBackend { *; }
-keep class com.example.wiprober.engine.ai.AnonymizationMode { *; }
-keep class com.example.wiprober.engine.ai.AiChatRole { *; }
-keep class com.example.wiprober.engine.ai.AiOrchestratorPhase { *; }
