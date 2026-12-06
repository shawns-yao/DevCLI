package com.devcli.render.inline;

import com.devcli.hitl.ApprovalRequest;
import com.devcli.hitl.ApprovalResult;
import com.devcli.util.AnsiStyle;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Attributes;
import org.jline.terminal.Terminal;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * Inline 形态的 HITL 审批提示。
 *
 * <p>主菜单选项 {@code y / a / n / s} 通过 raw mode 单字符读取（不需要回车），
 * 后续输入（拒绝原因）回退到 {@code BufferedReader.readLine}。
 *
 * <p>有意保持和 {@link com.devcli.render.PlainRenderer#promptApproval} 一致的语义；
 * 只是首选项交互更紧凑。
 */
public final class InlineApprovalPrompter {

    private static final int MAX_ATTEMPTS = 5;

    private final PrintStream out;
    private final Terminal terminal;
    private final BufferedReader stdinReader;
    private final LineReader lineReader;

    public InlineApprovalPrompter(PrintStream out, Terminal terminal) {
        this(out, terminal, new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)), null);
    }

    public InlineApprovalPrompter(PrintStream out, Terminal terminal, LineReader lineReader) {
        this(out, terminal, new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)), lineReader);
    }

    InlineApprovalPrompter(PrintStream out, Terminal terminal, BufferedReader stdinReader) {
        this(out, terminal, stdinReader, null);
    }

    InlineApprovalPrompter(PrintStream out, Terminal terminal, BufferedReader stdinReader,
                           LineReader lineReader) {
        this.out = out;
        this.terminal = terminal;
        this.stdinReader = stdinReader;
        this.lineReader = lineReader;
    }

    public ApprovalResult prompt(ApprovalRequest request) {
        boolean sensitive = request.sensitiveNotice() != null && !request.sensitiveNotice().isBlank();
        out.println();
        out.println(AnsiStyle.heading("⚠️  HITL 审批"));
        out.println(request.toDisplayText());

        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            String optionsLine = request.hostExecution()
                    ? request.hostConfirmationOptions()
                    : request.singleDecisionOnly()
                    ? (request.redactionAllowed()
                    ? "[y] 单次允许原文  [r] 脱敏后继续  [n/Enter] 拒绝"
                    : "[y] 单次允许原文  [n/Enter] 拒绝")
                    : sensitive
                    ? AnsiStyle.subtle("[y] approve  [n] reject  [s] skip")
                    : AnsiStyle.subtle("[y] approve  [a] all  [n] reject  [s] skip");
            if (lineReader != null) out.println(optionsLine);
            else out.print("> " + optionsLine + " ");
            out.flush();

            int key = readSingleKey();
            if (key < 0) {
                out.println();
                return ApprovalResult.reject("无法读取按键");
            }
            char ch = Character.toLowerCase((char) key);
            // echo + newline so后续输出不和提示行挤在一起
            out.println(ch);
            out.flush();

            if (request.singleDecisionOnly()) {
                if (ch == 'p' && request.commandAllowRule() != null) return ApprovalResult.approvePrefix();
                if (ch == 'a' && request.taskCommandApprovalAllowed()) return ApprovalResult.approveAll();
                if (ch == 'y') return ApprovalResult.approve();
                if (ch == 'r' && request.redactionAllowed()) return ApprovalResult.redact();
                if (ch == 'n' || ch == '\n' || ch == '\r') return ApprovalResult.reject("用户拒绝本次操作");
                out.println("请选择单次允许、拒绝或可用的脱敏选项");
                continue;
            }
            switch (ch) {
                case 'y', '\n', '\r' -> {
                    return ApprovalResult.approve();
                }
                case 'a' -> {
                    if (sensitive) {
                        out.println(AnsiStyle.subtle("  敏感操作不支持全部放行，请选 y/n/s"));
                        continue;
                    }
                    return ApprovalResult.approveAll();
                }
                case 'n' -> {
                    return ApprovalResult.reject(promptForReason());
                }
                case 's' -> {
                    return ApprovalResult.skip();
                }
                default -> out.println(AnsiStyle.subtle("  ❓ 未识别按键 '" + ch + "'，重新选择"));
            }
        }
        out.println(AnsiStyle.subtle("  连续多次无效输入，保守处理为拒绝"));
        return ApprovalResult.reject("连续多次无效输入");
    }

    private int readSingleKey() {
        if (lineReader != null) {
            try {
                String response = lineReader.readLine("审批> ").trim();
                return response.isEmpty() ? '\n' : response.length() == 1 ? response.charAt(0) : '?';
            } catch (UserInterruptException | EndOfFileException e) {
                return -1;
            }
        }
        Attributes original;
        try {
            original = terminal.enterRawMode();
        } catch (Exception e) {
            return -1;
        }
        try {
            terminal.flush();
            return terminal.reader().read();
        } catch (Exception e) {
            return -1;
        } finally {
            try {
                terminal.setAttributes(original);
            } catch (Exception ignored) {
            }
        }
    }

    private String promptForReason() {
        out.print("  拒绝原因（可直接回车跳过）: ");
        out.flush();
        try {
            String line = readFollowUpLine();
            return line == null ? "" : line.trim();
        } catch (IOException e) {
            return "";
        }
    }

    private String readFollowUpLine() throws IOException {
        if (lineReader == null) {
            return stdinReader.readLine();
        }
        try {
            return lineReader.readLine("");
        } catch (UserInterruptException | EndOfFileException e) {
            return null;
        }
    }

}
