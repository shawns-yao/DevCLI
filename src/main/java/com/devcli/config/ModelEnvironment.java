package com.devcli.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Groups environment settings by supplier and model purpose. */
public final class ModelEnvironment {
    private static final Pattern NAME = Pattern.compile("[A-Z][A-Z0-9_]*");
    private static final Set<String> BUILT_IN_CHAT = Set.of(
            "OPENAI", "ANTHROPIC", "GLM", "DEEPSEEK", "STEP", "KIMI", "MOONSHOT", "EMBEDDING", "RERANK");

    private ModelEnvironment() {}

    public enum Purpose {
        CHAT(""), EMBEDDING("_EMBEDDING"), RERANK("_RERANK");

        private final String suffix;

        Purpose(String suffix) {
            this.suffix = suffix;
        }
    }

    public static Endpoint active(Purpose purpose) {
        Path project = Path.of(".env").toAbsolutePath().normalize();
        Path home = Path.of(System.getProperty("user.home"), ".env").toAbsolutePath().normalize();
        Map<String, String> entries = new LinkedHashMap<>();
        if (!home.equals(project)) readFile(home, entries);
        readFile(project, entries);
        System.getenv().forEach((key, value) -> {
            if (!value.isBlank()) entries.put(key, value.trim());
        });
        System.getProperties().forEach((key, value) -> {
            if (key instanceof String name && value instanceof String text
                    && NAME.matcher(name).matches() && !text.isBlank()) {
                entries.put(name, text.trim());
            }
        });
        return active(purpose, entries);
    }

    static Endpoint active(Purpose purpose, Map<String, String> entries) {
        String modelSuffix = purpose.suffix + "_MODEL";
        var prefixes = new TreeSet<String>();
        for (var entry : entries.entrySet()) {
            String key = entry.getKey();
            if (!key.endsWith(modelSuffix) || entry.getValue().isBlank()) continue;
            String name = key.substring(0, key.length() - modelSuffix.length());
            if (!NAME.matcher(name).matches()) continue;
            if (purpose == Purpose.CHAT && (BUILT_IN_CHAT.contains(name)
                    || name.endsWith("_EMBEDDING") || name.endsWith("_RERANK")
                    || (!entries.containsKey(name + "_API_KEY") && !entries.containsKey(name + "_BASE_URL")))) {
                continue;
            }
            prefixes.add(name + purpose.suffix);
        }
        if (prefixes.size() > 1) {
            throw new IllegalArgumentException(purpose + " 同时启用了多个供应商，请只启用一组: "
                    + String.join(", ", prefixes));
        }
        if (purpose == Purpose.CHAT && !prefixes.isEmpty()
                && !entries.getOrDefault("OPENAI_API_KEY", "").isBlank()) {
            throw new IllegalArgumentException("CHAT 同时启用了 OPENAI 和 " + prefixes.first() + "，请只启用一组");
        }
        return prefixes.isEmpty() ? null : new Endpoint(prefixes.first(), entries);
    }

    private static void readFile(Path path, Map<String, String> entries) {
        if (!Files.isRegularFile(path)) return;
        try {
            List<String> lines = Files.readAllLines(path);
            var fileEntries = new LinkedHashMap<String, String>();
            for (String line : lines) {
                String content = line.strip();
                if (content.startsWith("\uFEFF")) content = content.substring(1);
                int separator = content.indexOf('=');
                if (separator <= 0 || content.startsWith("#")) continue;
                String key = content.substring(0, separator).strip();
                if (NAME.matcher(key).matches()) {
                    fileEntries.putIfAbsent(key, unquote(content.substring(separator + 1).strip()));
                }
            }
            entries.putAll(fileEntries);
        } catch (IOException failure) {
            throw new IllegalStateException("无法读取模型环境配置 " + path, failure);
        }
    }

    private static String unquote(String value) {
        if (value.length() < 2) return value;
        char delimiter = value.charAt(0);
        if ((delimiter == '\'' || delimiter == '"') && value.charAt(value.length() - 1) == delimiter) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    public static final class Endpoint {
        private final String prefix;
        private final Map<String, String> fields;

        private Endpoint(String prefix, Map<String, String> entries) {
            this.prefix = prefix;
            this.fields = entries;
        }

        public String value(String field, String defaultValue) {
            String value = fields.get(prefix + "_" + field);
            return value == null || value.isBlank() ? defaultValue : value;
        }

        public String required(String field) {
            String value = value(field, null);
            if (value == null) throw new IllegalArgumentException("缺少模型配置 " + prefix + "_" + field);
            return value;
        }
    }
}
