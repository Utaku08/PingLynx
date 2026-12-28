package com.example.wiprober.engine.ai

enum class LlmBackend(val isCloud: Boolean, val requiresApiKey: Boolean) {
    LOCAL_EXPERT_ONLY(isCloud = false, requiresApiKey = false),
    OLLAMA_LOCAL(isCloud = false, requiresApiKey = false),
    GEMINI_BYOK(isCloud = true, requiresApiKey = true),
    OPENAI_COMPATIBLE_BYOK(isCloud = true, requiresApiKey = true)
}

enum class AnonymizationMode { NONE, MASK_MAC_AND_IP, STRICT_CLOUD }
