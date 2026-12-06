package com.devcli.llm;

import com.devcli.config.DevCliConfig;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Locale;

/**
 * OpenAI 兼容 client：对接 OpenAI 官方及任意 OpenAI Chat Completions 兼容端点
 * （vLLM / Ollama OpenAI 模式 / OneAPI / 各类代理网关）。base URL 与 model 由用户经
 * OPENAI_BASE_URL / OPENAI_MODEL 配置，默认指向 OpenAI 官方。
 */
public class OpenAiClient extends AbstractOpenAiCompatibleClient {

    private static final String DEFAULT_BASE_URL = "https://api.openai.com/v1";
    private static final String DEFAULT_MODEL = "gpt-4o";
    private final String apiKey;
    private final String model;
    private final String apiUrl;
    private final String channel;
    private final boolean sendReasoningContentInRequestHistory;

    public OpenAiClient(String apiKey) {
        this(apiKey, DEFAULT_MODEL, DEFAULT_BASE_URL);
    }

    public OpenAiClient(String apiKey, String model, String baseUrl) {
        this(apiKey, model, baseUrl, configuredChannel());
    }

    OpenAiClient(String apiKey, String model, String baseUrl, String channel) {
        this.apiKey = apiKey;
        this.model = model != null && !model.isBlank() ? model : DEFAULT_MODEL;
        this.apiUrl = toChatCompletionsUrl(baseUrl);
        this.channel = channel;
        this.sendReasoningContentInRequestHistory = shouldEnableReasoningHistory(this.model);
    }

    @Override
    protected String getApiUrl() {
        return apiUrl;
    }

    @Override
    protected String getModel() {
        return model;
    }

    @Override
    protected String getApiKey() {
        return apiKey;
    }

    @Override
    public String getModelName() {
        return model;
    }

    @Override
    protected boolean shouldSendReasoningContentInRequestHistory() {
        return sendReasoningContentInRequestHistory;
    }

    @Override
    public String getProviderName() {
        return "openai";
    }

    @Override
    protected void customizeRequestBody(ObjectNode requestBody) {
        if (channel != null) {
            requestBody.put("channel", channel);
            requestBody.put("group", channel);
        }
    }

    private static String configuredChannel() {
        String channel = DevCliConfig.getEnvOrDotEnv("OPENAI_CHANNEL");
        return channel == null ? DevCliConfig.getEnvOrDotEnv("OPENAI_GROUP") : channel;
    }

    private static String toChatCompletionsUrl(String baseUrl) {
        String normalized = baseUrl != null && !baseUrl.isBlank() ? baseUrl.trim() : DEFAULT_BASE_URL;
        String withoutTrailingSlash = normalized.replaceAll("/+$", "");
        if (withoutTrailingSlash.endsWith("/chat/completions")) {
            return withoutTrailingSlash;
        }
        return withoutTrailingSlash + "/chat/completions";
    }

    private static boolean shouldEnableReasoningHistory(String model) {
        return model != null && model.toLowerCase(Locale.ROOT).contains("deepseek");
    }
}
