package com.analysis.ai;

import java.util.List;

/**
 * LLM provider settings for the optional AI summary.
 *
 * <p>Safety gate: a configured API key alone never enables a live call. The failure-analysis
 * summary only calls the provider when {@code -Dfailure.llm.enabled=true} or
 * {@code FAILURE_LLM_ENABLED=true} is set explicitly; the onboarding helper uses
 * {@code onboarding.llm.enabled} / {@code ONBOARDING_LLM_ENABLED}. CI and the offline
 * lanes never set these flags, so they never read or send the key.
 */
public record OpenAiCompatibleConfig(
        String apiKey,
        String model,
        String baseUrl,
        double temperature,
        String modeLabel,
        boolean liveCallsOptedIn
) {
    public OpenAiCompatibleConfig(String apiKey, String model, String baseUrl, double temperature, String modeLabel) {
        this(apiKey, model, baseUrl, temperature, modeLabel, false);
    }

    public static OpenAiCompatibleConfig forOnboarding() {
        return fromNames(
                List.of("onboarding.llm.apiKey"),
                List.of("ONBOARDING_LLM_API_KEY", "OPENAI_API_KEY"),
                List.of("onboarding.llm.model"),
                List.of("ONBOARDING_LLM_MODEL", "OPENAI_MODEL"),
                List.of("onboarding.llm.baseUrl"),
                List.of("ONBOARDING_LLM_BASE_URL", "OPENAI_BASE_URL"),
                List.of("onboarding.llm.temperature"),
                List.of("ONBOARDING_LLM_TEMPERATURE", "OPENAI_TEMPERATURE"),
                List.of("onboarding.llm.enabled"),
                List.of("ONBOARDING_LLM_ENABLED"),
                "gpt-4.1-mini",
                "OpenAI"
        );
    }

    public static OpenAiCompatibleConfig forFailureAnalysis() {
        return fromNames(
                List.of("failure.llm.apiKey"),
                List.of("FAILURE_LLM_API_KEY", "OPENAI_API_KEY"),
                List.of("failure.llm.model"),
                List.of("FAILURE_LLM_MODEL", "OPENAI_MODEL"),
                List.of("failure.llm.baseUrl"),
                List.of("FAILURE_LLM_BASE_URL", "OPENAI_BASE_URL"),
                List.of("failure.llm.temperature"),
                List.of("FAILURE_LLM_TEMPERATURE", "OPENAI_TEMPERATURE"),
                List.of("failure.llm.enabled"),
                List.of("FAILURE_LLM_ENABLED"),
                "gpt-4.1-mini",
                "OpenAI"
        );
    }

    public boolean isEnabled() {
        return liveCallsOptedIn && hasText(apiKey) && hasText(model);
    }

    public String modeDescription() {
        if (isEnabled()) {
            return "LLM-backed (OpenAI, explicitly opted in)";
        }
        if (!liveCallsOptedIn) {
            return "deterministic only (live LLM summary not opted in; set -Dfailure.llm.enabled=true to allow)";
        }
        return "deterministic only (LLM opted in but no API key configured)";
    }

    /** Records print every component by default; never let the key reach a log line. */
    @Override
    public String toString() {
        return "OpenAiCompatibleConfig[model=" + model + ", baseUrl=" + baseUrl
                + ", apiKey=" + (hasText(apiKey) ? "<redacted>" : "<none>")
                + ", liveCallsOptedIn=" + liveCallsOptedIn + "]";
    }

    public String chatCompletionsUrl() {
        return trimTrailingSlash(baseUrl) + "/chat/completions";
    }

    private static OpenAiCompatibleConfig fromNames(
            List<String> apiKeyProperties,
            List<String> apiKeyEnv,
            List<String> modelProperties,
            List<String> modelEnv,
            List<String> baseUrlProperties,
            List<String> baseUrlEnv,
            List<String> temperatureProperties,
            List<String> temperatureEnv,
            List<String> optInProperties,
            List<String> optInEnv,
            String defaultModel,
            String modeLabel
    ) {
        boolean optedIn = "true".equalsIgnoreCase(EnvValueResolver.firstNonBlank(optInProperties, optInEnv, "false"));
        // The key is only resolved after an explicit opt-in, so default/CI runs never read it.
        String apiKey = optedIn ? EnvValueResolver.firstNonBlank(apiKeyProperties, apiKeyEnv, "") : "";
        String model = EnvValueResolver.firstNonBlank(modelProperties, modelEnv, defaultModel);
        String baseUrl = EnvValueResolver.firstNonBlank(baseUrlProperties, baseUrlEnv, "https://api.openai.com/v1");
        String temperatureRaw = EnvValueResolver.firstNonBlank(temperatureProperties, temperatureEnv, "0.2");
        return new OpenAiCompatibleConfig(apiKey, model, baseUrl, parseDouble(temperatureRaw), modeLabel, optedIn);
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private static String trimTrailingSlash(String value) {
        if (!hasText(value)) {
            return "https://api.openai.com/v1";
        }
        String trimmed = value.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    private static double parseDouble(String value) {
        try {
            return Double.parseDouble(value);
        } catch (Exception ignored) {
            return 0.2d;
        }
    }
}
