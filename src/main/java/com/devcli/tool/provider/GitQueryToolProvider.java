package com.devcli.tool.provider;

import com.devcli.tool.ToolContract;
import com.devcli.tool.command.GitRepositoryQuery;
import com.devcli.tool.command.GitReadOnlyCommand;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Locale;

public final class GitQueryToolProvider implements ToolProvider {
    public static final String NAME = "git_query";

    public static String equivalentShellQueries(JsonNode args) {
        var view = switch (args.path("view").asText()) {
            case "status" -> GitRepositoryQuery.View.STATUS;
            case "log" -> GitRepositoryQuery.View.LOG;
            default -> GitRepositoryQuery.View.SUMMARY;
        };
        return GitReadOnlyCommand.ruleAliases(view, args.path("limit").asInt(GitRepositoryQuery.DEFAULT_COMMITS));
    }

    @Override
    public void register(ToolContext context) {
        JsonNode schema = context.createToolParameters(
                new ToolParameter("view", "string", "status 查看工作区，log 查看最近提交，summary 同时查看", true),
                new ToolParameter("cwd", "string", "项目内的 Git 工作目录，默认项目根目录", false),
                new ToolParameter("limit", "integer", "最近提交条数，1–50，默认 5", false));
        var properties = schema.path("properties");
        ((ObjectNode) properties.path("view")).putArray("enum").add("status").add("log").add("summary");
        ((ObjectNode) properties.path("limit")).put("minimum", 1).put("maximum", GitRepositoryQuery.MAX_COMMITS);
        context.registerTool(ToolContract.Tool.contextualStructured(NAME,
                "只读查询项目 Git 状态与最近提交。查看状态与最近三条提交用 view=summary, limit=3。",
                schema, (args, execution) -> GitRepositoryQuery.query(
                        context.resolveSafePath("."),
                        context.resolveSafePath(args.getOrDefault("cwd", ".")),
                        GitRepositoryQuery.View.valueOf(args.get("view").toUpperCase(Locale.ROOT)),
                        args.containsKey("limit") ? Integer.parseInt(args.get("limit")) : GitRepositoryQuery.DEFAULT_COMMITS,
                        execution), 20));
    }
}
