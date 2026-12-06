package com.devcli.tool;

/** 本次工具执行观察到的一个文件变更。 */
public record ModifiedResource(String path) implements ToolSideChannel {
}
