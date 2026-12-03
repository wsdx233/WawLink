package dev.wawlink.app

import dev.wawlink.protocol.AskCardItem
import dev.wawlink.protocol.FeedItem
import dev.wawlink.protocol.SessionStatus
import dev.wawlink.protocol.StepGroupNodeItem
import dev.wawlink.runtime.ContainerInfo
import dev.wawlink.runtime.DeploymentProgress

internal enum class KeepAliveWorkKind {
    WAITING_ANSWER,
    WAITING_APPROVAL,
    RUNNING,
    DEPLOYING,
    BUSY,
    CONTAINER_RUNNING,
    COMPLETED,
    FAILED,
    STANDBY,
}

internal data class KeepAliveWorkSnapshot(
    val kind: KeepAliveWorkKind,
    val label: String,
    val icon: String,
    val elapsedSec: Int,
    val ticking: Boolean,
    val targetSessionId: String? = null,
)

internal fun formatFloatingDuration(seconds: Int): String {
    val safe = seconds.coerceAtLeast(0)
    val hours = safe / 3600
    val minutes = (safe % 3600) / 60
    val secs = safe % 60
    return if (hours > 0) {
        "$hours:${minutes.toString().padStart(2, '0')}:${secs.toString().padStart(2, '0')}"
    } else {
        "${minutes.toString().padStart(2, '0')}:${secs.toString().padStart(2, '0')}"
    }
}

/**
 * Computes real-time work state and monotonic elapsed duration for the floating status ball.
 * Never restores historical session controllers or synthesizes progress from stale records.
 */
internal class KeepAliveWorkTracker(
    private val serviceStartedAtMs: Long,
    initialForeground: Boolean = false,
) {
    private data class SessionObservation(val status: SessionStatus, val error: String?, val elapsedSec: Int)
    private data class TerminalLatch(
        val kind: KeepAliveWorkKind,
        val sessionId: String,
        val elapsedSec: Int,
        val latchedAtMs: Long,
        val clearOnForeground: Boolean,
    )

    private var isForeground: Boolean = initialForeground
    private var seeded: Boolean = false
    private val previousSessions = mutableMapOf<String, SessionObservation>()
    private val sessionAnchorsMs = mutableMapOf<String, Long>()
    private var containerRunningSinceMs: Long? = null
    private var deploymentSinceMs: Long? = null
    private var busySinceMs: Long? = null
    private var terminalLatch: TerminalLatch? = null

    fun setForeground(inForeground: Boolean) {
        isForeground = inForeground
        if (inForeground && terminalLatch?.clearOnForeground == true) {
            terminalLatch = null
        }
    }

    fun snapshot(
        containers: List<ContainerInfo>,
        deployments: List<DeploymentProgress>,
        sessions: List<HomeSession>,
        busy: Int,
        nowMs: Long,
    ): KeepAliveWorkSnapshot {
        val hasRunningContainer = containers.any { it.running }
        if (hasRunningContainer) {
            if (containerRunningSinceMs == null) containerRunningSinceMs = nowMs
        } else {
            containerRunningSinceMs = null
        }

        val hasActiveDeployment = deployments.any { it.error == null && (it.progress?.let { p -> p < 1f } ?: true) }
        if (hasActiveDeployment) {
            if (deploymentSinceMs == null) deploymentSinceMs = nowMs
        } else {
            deploymentSinceMs = null
        }

        if (busy > 0) {
            if (busySinceMs == null) busySinceMs = nowMs
        } else {
            busySinceMs = null
        }

        val ids = sessions.mapTo(mutableSetOf()) { it.record.id }
        previousSessions.keys.retainAll(ids)
        sessionAnchorsMs.keys.retainAll(ids)
        if (terminalLatch != null && terminalLatch!!.sessionId !in ids) {
            terminalLatch = null
        }

        for (session in sessions) {
            val id = session.record.id
            val state = session.state
            val before = previousSessions[id]
            if (state.isRunning) {
                val reportedStartMs = nowMs - state.elapsedSec.coerceAtLeast(0).toLong() * 1_000L
                val existingAnchor = sessionAnchorsMs[id]
                val anchor = when {
                    existingAnchor == null -> reportedStartMs
                    before != null && before.elapsedSec > 2 && state.elapsedSec == 0 -> nowMs
                    else -> minOf(existingAnchor, reportedStartMs)
                }
                sessionAnchorsMs[id] = anchor
            } else {
                val finishedAnchor = sessionAnchorsMs.remove(id)
                if (seeded && before != null) {
                    val failed = state.error != null && state.error != before.error && state.status != SessionStatus.STOPPED
                    val completed = (before.status == SessionStatus.RUNNING || before.status == SessionStatus.WAITING) &&
                        state.status == SessionStatus.DONE && state.error == null
                    if (failed || completed) {
                        val anchorElapsed = finishedAnchor?.let { secondsBetween(it, nowMs) } ?: 0
                        val finalElapsed = maxOf(state.elapsedSec.coerceAtLeast(0), before.elapsedSec.coerceAtLeast(0), anchorElapsed)
                        terminalLatch = TerminalLatch(
                            kind = if (failed) KeepAliveWorkKind.FAILED else KeepAliveWorkKind.COMPLETED,
                            sessionId = id,
                            elapsedSec = finalElapsed,
                            latchedAtMs = nowMs,
                            clearOnForeground = !isForeground,
                        )
                    }
                }
            }
            previousSessions[id] = SessionObservation(state.status, state.error, state.elapsedSec)
        }
        seeded = true

        val waitingSessions = sessions.filter { it.state.status == SessionStatus.WAITING }
        val runningSessions = sessions.filter { it.state.status == SessionStatus.RUNNING }

        if (waitingSessions.isNotEmpty() || runningSessions.isNotEmpty() || hasActiveDeployment || busy > 0) {
            terminalLatch = null
        } else {
            val latch = terminalLatch
            if (latch != null && ((latch.clearOnForeground && isForeground) ||
                    (!latch.clearOnForeground && (nowMs - latch.latchedAtMs) >= FOREGROUND_LATCH_MS))) {
                terminalLatch = null
            }
        }

        if (waitingSessions.isNotEmpty()) {
            val answerSession = waitingSessions.firstOrNull { hasUnresolvedAsk(it.state.feed) }
            val target = answerSession ?: waitingSessions.first()
            return KeepAliveWorkSnapshot(
                kind = if (answerSession != null) KeepAliveWorkKind.WAITING_ANSWER else KeepAliveWorkKind.WAITING_APPROVAL,
                label = if (answerSession != null) "待回答" else "待批准",
                icon = if (answerSession != null) "help" else "gpp_maybe",
                elapsedSec = liveSessionSeconds(target, nowMs),
                ticking = true,
                targetSessionId = target.record.id,
            )
        }

        if (runningSessions.isNotEmpty()) {
            val primary = runningSessions.first()
            return KeepAliveWorkSnapshot(
                kind = KeepAliveWorkKind.RUNNING,
                label = if (runningSessions.size > 1) "${runningSessions.size}任务" else "工作中",
                icon = "smart_toy",
                elapsedSec = liveSessionSeconds(primary, nowMs),
                ticking = true,
                targetSessionId = primary.record.id,
            )
        }

        if (hasActiveDeployment) {
            return KeepAliveWorkSnapshot(
                kind = KeepAliveWorkKind.DEPLOYING,
                label = "部署中",
                icon = "downloading",
                elapsedSec = secondsBetween(deploymentSinceMs ?: nowMs, nowMs),
                ticking = true,
            )
        }

        if (busy > 0) {
            return KeepAliveWorkSnapshot(
                kind = KeepAliveWorkKind.BUSY,
                label = "处理中",
                icon = "sync",
                elapsedSec = secondsBetween(busySinceMs ?: nowMs, nowMs),
                ticking = true,
            )
        }

        terminalLatch?.let { latch ->
            return KeepAliveWorkSnapshot(
                kind = latch.kind,
                label = if (latch.kind == KeepAliveWorkKind.FAILED) "已出错" else "已完成",
                icon = if (latch.kind == KeepAliveWorkKind.FAILED) "error" else "check_circle",
                elapsedSec = latch.elapsedSec,
                ticking = false,
                targetSessionId = latch.sessionId,
            )
        }

        if (hasRunningContainer) {
            return KeepAliveWorkSnapshot(
                kind = KeepAliveWorkKind.CONTAINER_RUNNING,
                label = "容器中",
                icon = "terminal",
                elapsedSec = secondsBetween(containerRunningSinceMs ?: nowMs, nowMs),
                ticking = true,
            )
        }

        return KeepAliveWorkSnapshot(
            kind = KeepAliveWorkKind.STANDBY,
            label = "保活中",
            icon = "shield",
            elapsedSec = secondsBetween(serviceStartedAtMs, nowMs),
            ticking = true,
        )
    }

    fun nextRefreshDelayMs(snapshot: KeepAliveWorkSnapshot, nowMs: Long): Long? {
        if (snapshot.ticking) return 1_000L
        val latch = terminalLatch ?: return null
        if (latch.clearOnForeground) return null
        val remaining = FOREGROUND_LATCH_MS - (nowMs - latch.latchedAtMs)
        return remaining.coerceAtLeast(50L)
    }

    private fun liveSessionSeconds(session: HomeSession, nowMs: Long): Int {
        val anchor = sessionAnchorsMs[session.record.id]
        val computed = anchor?.let { secondsBetween(it, nowMs) } ?: 0
        return maxOf(session.state.elapsedSec.coerceAtLeast(0), computed)
    }

    private fun secondsBetween(startMs: Long, nowMs: Long): Int =
        ((nowMs - startMs).coerceAtLeast(0L) / 1_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    private fun hasUnresolvedAsk(feed: List<FeedItem>): Boolean {
        for (item in feed) {
            when (item) {
                is AskCardItem -> if (!item.isResolved) return true
                is StepGroupNodeItem -> if (hasUnresolvedAsk(item.children)) return true
                else -> Unit
            }
        }
        return false
    }

    companion object {
        internal const val FOREGROUND_LATCH_MS = 8_000L
    }
}
