package com.devcli.runtime.api;

import com.devcli.event.RunEvent;
import com.devcli.tool.ToolPresentation;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Runtime API 运行事件的稳定 JSON 投影。 */
public final class RunEventJsonCodec {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private RunEventJsonCodec() {
    }

    public static String encode(RunEvent event, String turnId) {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("schema_version", 2);
        var run = com.devcli.concurrent.CancellationContext.currentRun();
        if (run != null) payload.put("run_id", run.runId());
        if (turnId != null && !turnId.isBlank()) {
            payload.put("turn_id", turnId);
        }
        if (event instanceof RunEvent.ContextSeed seed) {
            writeEntries(payload.putArray("entries"), seed.entries());
        } else if (event instanceof RunEvent.ContextProjection projection) {
            payload.put("reason", projection.reason());
            writeEntries(payload.putArray("entries"), projection.entries());
        } else if (event instanceof RunEvent.AgentEvent child) {
            payload.put("agent_id", child.agentId());
            payload.put("event_type", child.event().type());
            payload.set("event", parseArguments(encode(child.event(), turnId)));
        } else if (event instanceof RunEvent.ToolResultRecorded recorded) {
            writeToolResult(payload.putObject("result"), recorded.result());
            writeContentParts(payload.putArray("images"), recorded.images());
            payload.set("modified_resources", MAPPER.valueToTree(recorded.modifiedResources()));
            payload.set("artifacts", MAPPER.valueToTree(recorded.artifacts()));
        } else if (event instanceof RunEvent.ThreadCreated created) {
            payload.put("thread_id", created.threadId());
        } else if (event instanceof RunEvent.TurnStarted started) {
            payload.put("input", started.input());
            if (!started.projectScope().isBlank()) payload.put("project_scope", started.projectScope());
        } else if (event instanceof RunEvent.ReasoningDelta reasoning) {
            payload.put("content", reasoning.content());
        } else if (event instanceof RunEvent.MessageDelta message) {
            payload.put("content", message.content());
        } else if (event instanceof RunEvent.ModelContext context) {
            payload.put("iteration", context.iteration());
            payload.set("tools", MAPPER.valueToTree(context.tools()));
            ArrayNode messages = payload.putArray("messages");
            context.messages().forEach(message -> writeModelMessage(messages.addObject(), message));
        } else if (event instanceof RunEvent.ModelMessage message) {
            payload.put("message_id", message.messageId());
            writeModelMessage(payload.putObject("message"), message.message());
        } else if (event instanceof RunEvent.ModelUsage usage) {
            payload.put("input_tokens", usage.inputTokens());
            payload.put("output_tokens", usage.outputTokens());
            payload.put("cached_input_tokens", usage.cachedInputTokens());
            payload.put("estimated_cost_cny", usage.estimatedCostCny());
        } else if (event instanceof RunEvent.ModelRetryScheduled retry) {
            payload.put("provider", retry.provider());
            payload.put("model", retry.model());
            payload.put("error_code", retry.code().name());
            payload.put("next_attempt", retry.nextAttempt());
            payload.put("max_attempts", retry.maxAttempts());
            payload.put("delay_millis", retry.delayMillis());
        } else if (event instanceof RunEvent.ExecutionStateChanged state) {
            payload.put("iteration", state.iteration());
            payload.put("state", state.state().name());
            payload.put("reason", state.reason());
        } else if (event instanceof RunEvent.FailureGuidance guidance) {
            payload.put("category", guidance.category());
            payload.put("reason", guidance.reason());
            payload.put("suggestion", guidance.suggestion());
            ArrayNode actions = payload.putArray("actions");
            for (RunEvent.FailureAction action : guidance.actions()) {
                ObjectNode item = actions.addObject();
                item.put("type", action.type());
                item.put("label", action.label());
                item.put("instruction", action.instruction());
            }
        } else if (event instanceof RunEvent.ContextRefresh refresh) {
            payload.put("scope", refresh.scope());
            payload.put("state", refresh.state().name());
            payload.put("reason", refresh.reason());
            ArrayNode resources = payload.putArray("resources");
            refresh.resources().forEach(resources::add);
        } else if (event instanceof RunEvent.QueueUpdated queue) {
            payload.put("channel", queue.channel());
            payload.put("steering_pending", queue.steeringPending());
            payload.put("follow_up_pending", queue.followUpPending());
            payload.put("action", queue.action());
        } else if (event instanceof RunEvent.SessionStateChanged session) {
            payload.put("session_id", session.sessionId());
            payload.put("state", session.state());
            payload.put("reason", session.reason());
        } else if (event instanceof RunEvent.CustomMessage custom) {
            payload.put("message_type", custom.messageType());
            payload.put("content", custom.content());
            ObjectNode attributes = payload.putObject("attributes");
            custom.attributes().forEach(attributes::put);
        } else if (event instanceof RunEvent.ToolCalls toolCalls) {
            ArrayNode calls = payload.putArray("calls");
            for (RunEvent.ToolCallData call : toolCalls.calls()) {
                ObjectNode item = calls.addObject();
                item.put("id", call.id());
                item.put("name", call.name());
                item.set("arguments", parseArguments(call.argumentsJson()));
                writePresentation(item.putObject("presentation"), call.presentation());
            }
        } else if (event instanceof RunEvent.ToolResults toolResults) {
            ArrayNode results = payload.putArray("results");
            for (RunEvent.ToolResultData result : toolResults.results()) {
                writeToolResult(results.addObject(), result);
            }
        } else if (event instanceof RunEvent.HookInvocationStarted hook) {
            payload.put("invocation_id", hook.invocationId());
            payload.put("hook_id", hook.hookId());
            payload.put("hook_event", hook.hookEvent());
            payload.put("tool_name", hook.toolName());
        } else if (event instanceof RunEvent.HookInvocationCompleted hook) {
            payload.put("invocation_id", hook.invocationId());
            payload.put("hook_id", hook.hookId());
            payload.put("hook_event", hook.hookEvent());
            payload.put("tool_name", hook.toolName());
            payload.put("status", hook.status());
            payload.put("decision", hook.decision());
            payload.put("elapsed_millis", hook.elapsedMillis());
            payload.put("error", hook.error());
        } else if (event instanceof RunEvent.TurnCompleted completed) {
            payload.put("status", completed.status());
        } else if (event instanceof RunEvent.TurnFailed failed) {
            payload.put("error", failed.error());
        } else if (event instanceof RunEvent.TurnRejected rejected) {
            payload.put("error", rejected.error());
        } else if (event instanceof RunEvent.CheckpointCreated checkpoint) {
            payload.put("covered_through_event_id", checkpoint.coveredThroughEventId());
            payload.put("pre_tokens", checkpoint.preTokens());
            payload.put("post_tokens", checkpoint.postTokens());
            payload.put("semantic_guard", checkpoint.semanticGuard());
        } else if (event instanceof RunEvent.CheckpointFailed checkpoint) {
            payload.put("covered_through_event_id", checkpoint.coveredThroughEventId());
            payload.put("error", checkpoint.error());
        } else if (event instanceof RunEvent.ContextCompacted compacted) {
            payload.put("source_event_start", compacted.sourceEventStart());
            payload.put("source_event_end", compacted.sourceEventEnd());
            payload.put("source_hash", compacted.sourceHash());
            payload.put("projection_hash", compacted.projectionHash());
            payload.put("mode", compacted.mode());
        } else {
            throw new IllegalArgumentException("不支持的运行事件: " + event.getClass().getName());
        }
        return payload.toString();
    }

    private static void writeToolResult(ObjectNode item, RunEvent.ToolResultData result) {
        item.put("id", result.id());
        item.put("name", result.name());
        item.set("arguments", parseArguments(result.argumentsJson()));
        item.put("result", result.result());
        item.put("status", result.status());
        item.put("error_code", result.errorCode());
        item.put("retryable", result.retryable());
        item.put("elapsed_millis", result.elapsedMillis());
        item.put("image_count", result.imageCount());
        item.put("exit_code", result.exitCode());
        writePresentation(item.putObject("presentation"), result.presentation());
    }

    static Optional<RunEvent.ModelContext> decodeModelContext(String data) {
        if (data == null || data.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = MAPPER.readTree(data);
            JsonNode values = root.path("messages");
            if (!values.isArray()) {
                return Optional.empty();
            }
            List<RunEvent.ModelMessageData> messages = new ArrayList<>();
            for (JsonNode value : values) {
                messages.add(readModelMessage(value));
            }
            return Optional.of(new RunEvent.ModelContext(
                    root.path("iteration").asInt(0), messages,
                    root.has("tools") ? MAPPER.convertValue(root.path("tools"),
                            new com.fasterxml.jackson.core.type.TypeReference<List<com.devcli.llm.LlmClient.Tool>>() {}) : List.of()));
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    static Optional<RunEvent.ModelMessage> decodeModelMessage(String data) {
        if (data == null || data.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = MAPPER.readTree(data);
            JsonNode value = root.path("message");
            return value.isObject()
                    ? Optional.of(new RunEvent.ModelMessage(root.path("message_id").asText(""), readModelMessage(value)))
                    : Optional.empty();
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    private static void writeEntries(ArrayNode target, List<RunEvent.ContextEntry> entries) {
        for (var entry : entries) {
            var item = target.addObject();
            item.put("id", entry.id());
            if (entry.message() != null) writeModelMessage(item.putObject("message"), entry.message());
        }
    }

    static Optional<RunEvent> decodeConversationEvent(String type, String data) {
        if (type.equals("model.message")) return decodeModelMessage(data).map(value -> value);
        if (!type.equals("context.seed") && !type.equals("context.projection")) return Optional.empty();
        try {
            var root = MAPPER.readTree(data);
            List<RunEvent.ContextEntry> entries = new ArrayList<>();
            for (var item : root.path("entries")) {
                entries.add(new RunEvent.ContextEntry(item.path("id").asText(),
                        item.has("message") ? readModelMessage(item.path("message")) : null));
            }
            return Optional.of(type.equals("context.seed") ? new RunEvent.ContextSeed(entries)
                    : new RunEvent.ContextProjection(root.path("reason").asText(), entries));
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IllegalArgumentException("无效的上下文事件", error);
        }
    }

    private static void writeModelMessage(ObjectNode target, RunEvent.ModelMessageData message) {
        target.put("role", message.role());
        target.put("source", message.source());
        target.put("content", message.content());
        target.put("reasoning_content", message.reasoningContent());
        target.put("tool_call_id", message.toolCallId());
        target.put("image_count", message.imageCount());
        writeContentParts(target.putArray("content_parts"), message.contentParts());
        ArrayNode toolCalls = target.putArray("tool_calls");
        for (RunEvent.ToolCallData call : message.toolCalls()) {
            ObjectNode item = toolCalls.addObject();
            item.put("id", call.id());
            item.put("name", call.name());
            item.set("arguments", parseArguments(call.argumentsJson()));
        }
    }

    private static RunEvent.ModelMessageData readModelMessage(JsonNode value) {
        List<RunEvent.ToolCallData> calls = new ArrayList<>();
        JsonNode toolCalls = value.path("tool_calls");
        if (toolCalls.isArray()) {
            for (JsonNode call : toolCalls) {
                calls.add(new RunEvent.ToolCallData(
                        call.path("id").asText(""),
                        call.path("name").asText(""),
                        argumentsJson(call.get("arguments"))));
            }
        }
        return new RunEvent.ModelMessageData(
                value.path("role").asText(""),
                value.path("source").asText(""),
                value.path("content").asText(""),
                value.path("reasoning_content").asText(""),
                calls,
                value.path("tool_call_id").asText(""),
                value.path("image_count").asInt(0), contentParts(value.path("content_parts")));
    }

    static List<com.devcli.llm.LlmClient.ContentPart> contentParts(JsonNode values) {
        List<com.devcli.llm.LlmClient.ContentPart> parts = new ArrayList<>();
        for (JsonNode value : values) {
            parts.add(new com.devcli.llm.LlmClient.ContentPart(value.path("type").asText(),
                    value.path("text").asText(null), value.path("image_base64").asText(null),
                    value.path("image_url").asText(null), value.path("mime_type").asText(null),
                    value.hasNonNull("image_reference") ? MAPPER.convertValue(value.path("image_reference"),
                            com.devcli.llm.LlmClient.ImageReference.class) : null));
        }
        return List.copyOf(parts);
    }

    private static void writeContentParts(ArrayNode target, List<com.devcli.llm.LlmClient.ContentPart> parts) {
        for (var part : parts) {
            ObjectNode item = target.addObject();
            item.put("type", part.type());
            item.put("text", part.text());
            item.put("image_base64", part.imageBase64());
            item.put("image_url", part.imageUrl());
            item.put("mime_type", part.mimeType());
            if (part.imageReference() != null) item.set("image_reference", MAPPER.valueToTree(part.imageReference()));
        }
    }

    private static void writePresentation(ObjectNode target, ToolPresentation presentation) {
        ToolPresentation value = presentation == null
                ? ToolPresentation.generic("")
                : presentation;
        target.put("kind", value.kind().name());
        target.put("title", value.title());
        target.put("primary_argument", value.primaryArgument());
        ObjectNode metadata = target.putObject("metadata");
        value.metadata().forEach(metadata::put);
    }

    static ToolPresentation readPresentation(JsonNode node, String toolName) {
        if (node == null || !node.isObject()) {
            return ToolPresentation.defaultFor(toolName);
        }
        ToolPresentation.Kind kind;
        try {
            kind = ToolPresentation.Kind.valueOf(node.path("kind").asText("GENERIC"));
        } catch (IllegalArgumentException ignored) {
            kind = ToolPresentation.Kind.GENERIC;
        }
        Map<String, String> metadata = new LinkedHashMap<>();
        node.path("metadata").fields().forEachRemaining(entry ->
                metadata.put(entry.getKey(), entry.getValue().asText("")));
        return new ToolPresentation(
                kind,
                node.path("title").asText(toolName),
                node.path("primary_argument").asText(""),
                metadata);
    }

    private static String argumentsJson(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "{}";
        }
        return node.isTextual() ? node.asText() : node.toString();
    }

    private static JsonNode parseArguments(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return MAPPER.createObjectNode();
        }
        try {
            return MAPPER.readTree(argumentsJson);
        } catch (Exception ignored) {
            return MAPPER.getNodeFactory().textNode(argumentsJson);
        }
    }
}
