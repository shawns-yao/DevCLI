package com.devcli.tool.command;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;

/** 内置 Git 调用只从系统 PATH 选择工作区之外的可执行文件。 */
public final class GitExecutable {
    private GitExecutable() { }

    public static String find(Path projectRoot) {
        String executable = System.getProperty("os.name").toLowerCase(Locale.ROOT).startsWith("windows")
                ? "git.exe" : "git";
        String path = Objects.toString(System.getenv("PATH"), "");
        try {
            Path root = projectRoot.toRealPath();
            for (String entry : path.split(File.pathSeparator)) {
                Path directory = Path.of(entry.replace("\"", ""));
                if (!directory.isAbsolute() || directory.normalize().startsWith(root)) continue;
                Path candidate = directory.resolve(executable);
                if (!Files.isRegularFile(candidate) || !Files.isExecutable(candidate)) continue;
                Path resolved = candidate.toRealPath();
                if (!resolved.startsWith(root)) return resolved.toString();
            }
        } catch (IOException unavailable) {
            throw new IllegalStateException("无法解析 Git 可执行文件", unavailable);
        }
        throw new IllegalStateException("PATH 中找不到工作区外的 Git 可执行文件");
    }
}
