# DevCLI

DevCLI 是面向本地代码仓库的 Java 编码 Agent CLI。它能查找和编辑文件、执行命令，并记录会话与工具结果，供后续查看和恢复。

- 交互模式支持直接处理任务，也可以用 `/plan` 先确认计划。
- `-p` 以 JSON 输出结果，便于在脚本中调用。
- 复杂任务可按角色委派。Runtime API 支持通过 SSE 读取会话事件。

## 构建与启动

构建需要 JDK 21。构建产物可在 Java 17 或更高版本运行。模型及服务地址见 [配置示例](.env.example)。

### Windows PowerShell

```powershell
Copy-Item .env.example .env
```

在本地 `.env` 中填入默认 Anthropic provider 的 `ANTHROPIC_AUTH_TOKEN`，然后构建并启动。

```powershell
.\mvnw.cmd -DskipTests package
.\devcli.cmd
```

### Linux

在终端环境中配置 `ANTHROPIC_AUTH_TOKEN` 后运行以下命令。

```sh
./mvnw -DskipTests package
java -jar target/devcli-16.1.0-SNAPSHOT.jar
```

模型凭据已配置在当前进程环境时，可以通过 JAR 使用无交互模式。

```sh
java -jar target/devcli-16.1.0-SNAPSHOT.jar -p "梳理当前仓库的入口"
```

## 许可证

[MIT](LICENSE)
