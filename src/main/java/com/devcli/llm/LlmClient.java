package com.devcli.llm;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

public interface LlmClient {

    ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException;

    ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) throws IOException;

    default ChatResponse chat(List<Message> messages, List<Tool> tools,
                              StreamListener listener, ToolChoice toolChoice) throws IOException {
        return LlmToolChoiceContext.call(toolChoice, () -> chat(messages, tools, listener));
    }

    record ToolChoice(Mode mode, String toolName) {
        public enum Mode { AUTO, NONE, REQUIRED }
        public static final ToolChoice AUTO = new ToolChoice(Mode.AUTO, "");
        public static final ToolChoice NONE = new ToolChoice(Mode.NONE, "");
        public static final ToolChoice REQUIRED = new ToolChoice(Mode.REQUIRED, "");

        public ToolChoice {
            toolName = toolName == null ? "" : toolName.trim();
            if (mode != Mode.REQUIRED) {
                toolName = "";
            }
        }

        public static ToolChoice required(String toolName) {
            if (toolName == null || toolName.isBlank()) {
                return REQUIRED;
            }
            return new ToolChoice(Mode.REQUIRED, toolName);
        }

        public boolean hasSpecificTool() {
            return required() && !toolName.isBlank();
        }

        public boolean required() { return mode == Mode.REQUIRED; }
    }

    String getModelName();

    String getProviderName();

    default ModelCapabilityRegistry.Capabilities capabilities() {
        return ModelCapabilityRegistry.resolve(getProviderName(), getModelName());
    }

    default int maxContextWindow() {
        return capabilities().contextWindow();
    }

    /**
     * 模型单次响应的最大输出 token 数。上下文压缩用它预留输出空间，
     * 避免压缩后剩余窗口装不下模型回复。默认 8192，对齐请求默认 max_tokens。
     */
    default int maxOutputTokens() {
        return capabilities().maxOutputTokens();
    }

    default boolean supportsPromptCaching() {
        return capabilities().promptCaching();
    }

    default String promptCacheMode() {
        return capabilities().promptCacheMode();
    }

    record ImageReference(String path, int width, int height, String description) {
        public String placeholder() {
            return "[image: " + path + ", " + (width > 0 ? width + "x" + height : "尺寸未知")
                    + ", " + (description.isBlank() ? "未生成视觉描述" : description) + "]";
        }
    }

    record ContentPart(String type, String text, String imageBase64, String imageUrl, String mimeType,
                       ImageReference imageReference) {
        public static ContentPart text(String text) {
            return new ContentPart("text", text, null, null, null, null);
        }

        public static ContentPart imageBase64(String imageBase64, String mimeType) {
            return new ContentPart("image_base64", null, imageBase64, null,
                    mimeType == null || mimeType.isBlank() ? "image/png" : mimeType, null);
        }

        public static ContentPart imageUrl(String imageUrl) {
            return new ContentPart("image_url", null, null, imageUrl, null, null);
        }

        public ContentPart withImageReference(ImageReference reference) {
            return new ContentPart(type, text, imageBase64, imageUrl, mimeType, reference);
        }

        public boolean isText() {
            return "text".equals(type);
        }

        public boolean isImage() {
            return "image_base64".equals(type) || "image_url".equals(type);
        }
    }

    enum MessageSource {
        USER,
        SYSTEM_INTERNAL,
        PLUGIN,
        STEERING,
        FOLLOW_UP,
        ASSISTANT,
        TOOL;

        static MessageSource forRole(String role) {
            return switch (role == null ? "" : role) {
                case "system" -> SYSTEM_INTERNAL;
                case "assistant" -> ASSISTANT;
                case "tool" -> TOOL;
                default -> USER;
            };
        }
    }

    record Message(String role, String content, String reasoningContent, List<ToolCall> toolCalls,
                   String toolCallId, List<ContentPart> contentParts, MessageSource source) {
        public Message {
            source = source == null ? MessageSource.forRole(role) : source;
        }

        public Message(String role, String content, String reasoningContent, List<ToolCall> toolCalls,
                       String toolCallId, List<ContentPart> contentParts) {
            this(role, content, reasoningContent, toolCalls, toolCallId, contentParts, null);
        }

        public Message(String role, String content, String reasoningContent, List<ToolCall> toolCalls,
                       String toolCallId) {
            this(role, content, reasoningContent, toolCalls, toolCallId, null);
        }

        public Message(String role, String content) {
            this(role, content, null, null, null);
        }

        public static Message system(String content) {
            return new Message("system", content);
        }

        public static Message user(String content) {
            return new Message("user", content);
        }

        public static Message user(String content, MessageSource source) {
            return new Message("user", content, null, null, null, null, source);
        }

        public static Message user(List<ContentPart> contentParts) {
            return new Message("user", plainText(contentParts), null, null, null,
                    contentParts == null ? null : List.copyOf(contentParts));
        }

        public static Message user(List<ContentPart> contentParts, MessageSource source) {
            return new Message("user", plainText(contentParts), null, null, null,
                    contentParts == null ? null : List.copyOf(contentParts), source);
        }

        public static Message internalUser(String content) {
            return user(content, MessageSource.SYSTEM_INTERNAL);
        }

        public static Message plugin(String content) {
            return user(content, MessageSource.PLUGIN);
        }

        public static Message steering(String content) {
            return user(content, MessageSource.STEERING);
        }

        public static Message followUp(String content) {
            return user(content, MessageSource.FOLLOW_UP);
        }

        public static Message assistant(String content) {
            return new Message("assistant", content);
        }

        public static Message assistant(String reasoningContent, String content) {
            return new Message("assistant", content, reasoningContent, null, null);
        }

        public static Message assistant(String content, List<ToolCall> toolCalls) {
            return new Message("assistant", content, null, toolCalls, null);
        }

        public static Message assistant(String reasoningContent, String content, List<ToolCall> toolCalls) {
            return new Message("assistant", content, reasoningContent, toolCalls, null);
        }

        public static Message tool(String toolCallId, String content) {
            return new Message("tool", content, null, null, toolCallId);
        }

        public boolean hasContentParts() {
            return contentParts != null && !contentParts.isEmpty();
        }

        public boolean hasImageContent() {
            return hasContentParts() && contentParts.stream().anyMatch(ContentPart::isImage);
        }

        public int imagePartCount() {
            if (!hasContentParts()) {
                return 0;
            }
            int count = 0;
            for (ContentPart part : contentParts) {
                if (part != null && part.isImage()) {
                    count++;
                }
            }
            return count;
        }

        public Message withoutImageContent() {
            if ("tool".equals(role)) {
                return new Message(role, content, reasoningContent, toolCalls, toolCallId, null, source);
            }
            if (!hasImageContent()) {
                return this;
            }
            List<ContentPart> stripped = new ArrayList<>();
            for (ContentPart part : contentParts) {
                if (part == null) {
                    continue;
                }
                if (part.isImage()) {
                    stripped.add(ContentPart.text(part.imageReference() == null
                            ? "[image: 未归档，原始载荷保留在会话事件中]" : part.imageReference().placeholder()));
                } else {
                    stripped.add(part);
                }
            }
            return new Message(role, plainText(stripped), reasoningContent, toolCalls,
                    toolCallId, List.copyOf(stripped), source);
        }

        public Message withoutReasoningContent() {
            if (reasoningContent == null || reasoningContent.isBlank()) {
                return this;
            }
            return new Message(role, content, null, toolCalls, toolCallId, contentParts, source);
        }

        private static String plainText(List<ContentPart> parts) {
            if (parts == null || parts.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            int imageCount = 0;
            for (ContentPart part : parts) {
                if (part == null) {
                    continue;
                }
                if (part.isText() && part.text() != null && !part.text().isBlank()) {
                    if (!sb.isEmpty()) {
                        sb.append("\n\n");
                    }
                    sb.append(part.text());
                } else if (part.isImage()) {
                    imageCount++;
                }
            }
            if (imageCount > 0) {
                if (!sb.isEmpty()) {
                    sb.append("\n\n");
                }
                sb.append("[已附加 ").append(imageCount).append(" 张图片]");
            }
            return sb.toString();
        }
    }

    record ToolCall(String id, Function function) {
        public record Function(String name, String arguments) {}
    }

    record Tool(String name, String description, JsonNode parameters) {}

    interface StreamListener {
        StreamListener NO_OP = new StreamListener() {};

        default void onReasoningDelta(String delta) {}

        default void onContentDelta(String delta) {}

        default void onRetryScheduled(String provider, String model, LlmErrorCode code,
                                      int nextAttempt, int maxAttempts, long delayMillis) {}
    }

    record ChatResponse(String role, String content, String reasoningContent, List<ToolCall> toolCalls,
                        int inputTokens, int outputTokens, int cachedInputTokens) {
        public ChatResponse(String role, String content, List<ToolCall> toolCalls,
                            int inputTokens, int outputTokens) {
            this(role, content, null, toolCalls, inputTokens, outputTokens, 0);
        }

        public ChatResponse(String role, String content, String reasoningContent, List<ToolCall> toolCalls,
                            int inputTokens, int outputTokens) {
            this(role, content, reasoningContent, toolCalls, inputTokens, outputTokens, 0);
        }

        public boolean hasToolCalls() {
            return toolCalls != null && !toolCalls.isEmpty();
        }
    }
}
