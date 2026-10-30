package dev.egarcia.harness.agent

import android.content.Context
import android.util.Log
import dev.egarcia.harness.Automation
import dev.egarcia.harness.HarnessAccessibilityService
import dev.egarcia.harness.Snapshot
import dev.egarcia.harness.diag.DevPrefs
import dev.egarcia.harness.diag.DiagStore
import dev.egarcia.harness.diag.GuideRecorder
import dev.egarcia.harness.llm.LlmConfigStore
import dev.egarcia.harness.llm.OpenAiCompatibleClient
import dev.egarcia.harness.playbook.PlaybookStore
import dev.egarcia.harness.policy.AuditStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the chat screen shows for a guide session: the task, each step with its reason, and the outcome. */
data class GuideRunState(
    val running: Boolean = false,
    val task: String? = null,
    val current: GuideStep? = null,
    val result: AgentResult? = null,
    val lines: List<UiLine> = emptyList(),
) {
    fun begin(task: String) = GuideRunState(running = true, task = task, lines = lines + UiLine(LineKind.USER, task))

    fun withStep(step: GuideStep) = copy(
        current = step,
        lines = lines + UiLine(LineKind.QUESTION, listOfNotNull("Step ${step.step}: ${step.instruction}", step.why).joinToString("\n")),
    )

    fun finished(result: AgentResult) = copy(
        result = result,
        lines = lines + when (result) {
            is AgentResult.Done -> UiLine(LineKind.RESULT, result.summary.ifBlank { "All done." })
            is AgentResult.NeedsUser -> UiLine(LineKind.QUESTION, result.question)
            is AgentResult.Stopped -> UiLine(LineKind.ERROR, "Stopped: ${result.reason}")
        },
    )

    fun stoppedByUser() = copy(lines = lines + UiLine(LineKind.ERROR, "Stopped."))
}

/**
 * Runs guide mode: one task at a time, sharing the run lock with [AgentRunner] so a do-mode task and a
 * guide-mode session never overlap one controller touching the phone while another is mid-explanation.
 *
 * No wake lock and no foreground notification: the user is actively using the phone, unlike a do-mode run.
 * The user can answer a captcha or login at their own pace; the run waits for the screen to change.
 */
object GuideRunner {
    private const val TAG = "HarnessGuide"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(GuideRunState())
    val state: StateFlow<GuideRunState> = _state.asStateFlow()

    @Volatile
    private var job: Job? = null

    val isRunning: Boolean get() = _state.value.running

    @Synchronized
    fun start(context: Context, task: String, brief: String? = null, startDelayMs: Long = 0): AgentRunner.StartResult {
        if (isRunning || AgentRunner.isRunning) return AgentRunner.StartResult.BUSY
        val automation = HarnessAccessibilityService.automation ?: return AgentRunner.StartResult.NO_ACCESSIBILITY
        val overlay = HarnessAccessibilityService.guideOverlay ?: return AgentRunner.StartResult.NO_ACCESSIBILITY
        val config = LlmConfigStore.load(context) ?: return AgentRunner.StartResult.NO_LLM
        if (automation.isLockedOrAsleep()) return AgentRunner.StartResult.LOCKED
        val app = context.applicationContext
        val audit = AuditStore.get(app)

        _state.update { it.begin(task) }
        audit.newRun()
        val recorder = GuideRecorder(
            runId = audit.runId, taskChars = task.length, detailedTask = task.takeIf { DevPrefs.detailed(app) },
            startPkg = null,
            onComplete = { record -> runCatching { DiagStore.sessions(app).append(record) } },
        )
        audit.log("guide_run_started", mapOf("task_chars" to task.length.toString(), "model" to config.model))

        job = scope.launch {
            val client = OpenAiCompatibleClient(config)
            try {
                if (startDelayMs > 0) delay(startDelayMs)
                val loop = GuideLoop(
                    observe = { automation.snapshot() },
                    llm = client,
                    // The user sets the pace (captcha, login), so the whole session gets far longer than a do-mode run.
                    config = AgentConfig(vision = false, maxSteps = 40, timeoutMs = 30 * 60_000),
                    onEvent = { event ->
                        Log.i(TAG, event.toString())
                        when (event) {
                            is GuideEvent.Step -> {
                                overlay.show(event.step)
                                recorder.onStep()
                                _state.update { it.withStep(event.step) }
                            }
                            is GuideEvent.Finished -> {
                                audit.log("guide_run_finished", mapOf("result" to event.result.toString().take(60)))
                                recorder.finish(event.result)
                            }
                            is GuideEvent.Started -> {}
                        }
                    },
                    hints = { pkg -> PlaybookStore.load(app).hintFor(pkg) },
                    awaitAdvance = { shown -> awaitScreenChange(automation, shown) },
                )
                val result = loop.run(task, brief)
                Log.i(TAG, "RESULT: $result")
                _state.update { it.finished(result) }
            } catch (e: CancellationException) {
                audit.log("guide_run_stopped", emptyMap())
                recorder.aborted("stopped_by_user")
                _state.update { it.stoppedByUser() }
                Log.i(TAG, "RESULT: stopped by user")
                throw e
            } finally {
                overlay.hide()
                client.close()
                _state.update { it.copy(running = false) }
            }
        }
        return AgentRunner.StartResult.STARTED
    }

    fun stop() {
        job?.cancel()
    }

    /** Clears the guide log (not allowed mid-session). */
    fun clear() {
        _state.update { if (it.running) it else GuideRunState() }
    }

    /** Polls until the screen changes (a different foreground package, or a different element signature) or
     * a long timeout passes. The user, not the agent, controls the pace, so this is intentionally patient. */
    private suspend fun awaitScreenChange(automation: Automation, shown: Snapshot) {
        val before = shown.pkg to shown.elements.map { it.ref to it.text }
        val deadline = System.currentTimeMillis() + ADVANCE_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            delay(POLL_INTERVAL_MS)
            val now = automation.snapshot()
            if (now.pkg != before.first || now.elements.map { it.ref to it.text } != before.second) return
        }
    }

    private const val POLL_INTERVAL_MS = 500L
    private const val ADVANCE_TIMEOUT_MS = 5 * 60_000L
}
