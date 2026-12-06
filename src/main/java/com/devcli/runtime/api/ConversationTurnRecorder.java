package com.devcli.runtime.api;

import com.devcli.agent.Agent;
import com.devcli.concurrent.CancellationContext;
import com.devcli.concurrent.RunContext;
import com.devcli.event.RunEvent;
import com.devcli.event.RunEventSink;
import com.devcli.hitl.TrustedIntentContext;
import com.devcli.llm.LlmClient;
import com.devcli.runtime.RunCoordinator;
import java.nio.file.Path;

import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.function.Function;

/** CLI 与一次性入口在执行期间追加事件；执行失败也保留已记录事实。 */
public final class ConversationTurnRecorder {
    private ConversationTurnRecorder() { }

    public static RunContext openRun(Agent agent, RuntimeThreadStore store, String threadId) {
        String runId = RunContext.newRunId();
        String branch = store.activeBranchId(threadId);
        return CancellationContext.startRunContext(Path.of(agent.getToolRegistry().getProjectPath()),
                runId, threadId, branch, new RunCoordinator(store).recoveryEvidenceSink(runId, threadId, branch));
    }

    public static <T> T run(Agent agent, RuntimeThreadStore store, String threadId,
                            String mode, String input, String modelInput,
                            Callable<T> action, Function<T, String> output) throws Exception {
        RunContext current = CancellationContext.currentRun();
        if (current != null && threadId.equals(current.threadId())) {
            return record(agent, store, current, mode, input, modelInput, action, output);
        }
        try (RunContext context = openRun(agent, store, threadId)) {
            return record(agent, store, context, mode, input, modelInput, action, output);
        }
    }

    private static <T> T record(Agent agent, RuntimeThreadStore store, RunContext run,
                                String mode, String input, String modelInput,
                                Callable<T> action, Function<T, String> output) throws Exception {
        String threadId = run.threadId();
        String turnId = run.runId();
        RunCoordinator coordinator = new RunCoordinator(store);
        coordinator.submitInteractive(turnId, threadId, run.branchId(), mode, input);
        coordinator.start(turnId);
        RuntimeEventPublisher journal = new RuntimeEventPublisher(store, threadId, turnId);
        PreferenceObservations.bind(agent, store, threadId, Path.of(agent.getToolRegistry().getProjectPath()));
        RunEventSink previous = agent.getRunEventSink();
        agent.setRunEventSink(RunEventSink.composite(journal, previous));
        agent.setOriginalHistorySupplier(() -> store.originalConversationMessages(threadId));
        agent.setCompactionSourceCursorSupplier(() -> store.compactionSourceCursor(threadId));
        try (var recording = agent.recordConversation()) {
            String projectScope = TrustedIntentContext.projectScope(agent.getToolRegistry().contextProjectRoot());
            journal.emit(new RunEvent.TurnStarted(input, projectScope));
            if (!"react".equals(mode)) {
                if (!"compact".equals(mode)) agent.appendConversationMessage(LlmClient.Message.user(modelInput));
            }
            T result = action.call();
            String response = output.apply(result);
            if (!"compact".equals(mode) && !"react".equals(mode)) {
                agent.appendConversationMessage(LlmClient.Message.assistant(response));
            }
            RunEvent.ExecutionState state = journal.state();
            if (state == RunEvent.ExecutionState.CANCELLED) {
                journal.emit(new RunEvent.TurnCompleted("cancelled"));
                coordinator.cancel(turnId, response);
            } else if (state == RunEvent.ExecutionState.FAILED || state == RunEvent.ExecutionState.BUDGET_EXCEEDED
                    || state == RunEvent.ExecutionState.ITERATION_LIMIT_REACHED) {
                journal.emit(new RunEvent.TurnFailed(response));
                coordinator.fail(turnId, response);
            } else {
                journal.emit(new RunEvent.TurnCompleted("completed"));
                coordinator.complete(turnId, response.isBlank() ? journal.assistantOutput() : response);
            }
            return result;
        } catch (RunEventSink.PersistenceFailure failure) {
            coordinator.fail(turnId, failure.getMessage());
            throw failure;
        } catch (Exception | Error failure) {
            journal.emit(new RunEvent.TurnFailed(failure.getMessage()));
            coordinator.fail(turnId, failure.getMessage());
            throw failure;
        } finally {
            agent.setRunEventSink(previous);
        }
    }
}
