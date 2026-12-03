package dev.wawlink.app

import dev.wawlink.protocol.ApprovalCardItem
import dev.wawlink.protocol.AskCardItem
import dev.wawlink.protocol.AskQuestion
import dev.wawlink.protocol.ChatSessionUiState
import dev.wawlink.protocol.FeedItem
import dev.wawlink.protocol.NodeStatus
import dev.wawlink.protocol.SessionStatus
import dev.wawlink.protocol.StepGroupNodeItem
import dev.wawlink.runtime.ContainerConfig
import dev.wawlink.runtime.ContainerInfo
import dev.wawlink.runtime.DeploymentProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepAliveWorkTrackerTest {
    private fun container(id: String, running: Boolean) = ContainerInfo(
        config = ContainerConfig(id = id, name = id, rootfsPath = "/tmp/$id"),
        running = running,
    )

    private fun session(
        id: String,
        status: SessionStatus,
        elapsedSec: Int = 0,
        error: String? = null,
        feed: List<FeedItem> = emptyList(),
    ) = HomeSession(
        record = SessionRecord(id = id, title = id, containerId = "c1", workspace = "/workspace"),
        state = ChatSessionUiState(id = id, status = status, elapsedSec = elapsedSec, error = error, feed = feed),
    )

    @Test fun durationFormattingHandlesSecondsMinutesHoursAndDays() {
        assertEquals("0s", formatFloatingDuration(-5))
        assertEquals("0s", formatFloatingDuration(0))
        assertEquals("7s", formatFloatingDuration(7))
        assertEquals("30s", formatFloatingDuration(30))
        assertEquals("59s", formatFloatingDuration(59))
        assertEquals("1m", formatFloatingDuration(60))
        assertEquals("5m", formatFloatingDuration(5 * 60 + 29))
        assertEquals("59m", formatFloatingDuration(3599))
        assertEquals("1h", formatFloatingDuration(3600))
        assertEquals("3h", formatFloatingDuration(3 * 3600 + 45 * 60))
        assertEquals("23h", formatFloatingDuration(24 * 3600 - 1))
        assertEquals("1d", formatFloatingDuration(24 * 3600))
        assertEquals("2d", formatFloatingDuration(48 * 3600 + 123))
    }

    @Test fun standbyAndContainerRunningTrackIndependentContinuousDurations() {
        val tracker = KeepAliveWorkTracker(serviceStartedAtMs = 1_000L, initialForeground = false)

        val standby = tracker.snapshot(emptyList(), emptyList(), emptyList(), busy = 0, nowMs = 16_000L)
        assertEquals(KeepAliveWorkKind.STANDBY, standby.kind)
        assertEquals("保活中", standby.label)
        assertEquals(15, standby.elapsedSec)
        assertTrue(standby.ticking)

        val containerStart = tracker.snapshot(listOf(container("c1", running = true)), emptyList(), emptyList(), busy = 0, nowMs = 20_000L)
        assertEquals(KeepAliveWorkKind.CONTAINER_RUNNING, containerStart.kind)
        assertEquals("容器中", containerStart.label)
        assertEquals(0, containerStart.elapsedSec)

        // Running a short busy task does not reset the still-running container duration.
        val busySnap = tracker.snapshot(listOf(container("c1", running = true)), emptyList(), emptyList(), busy = 1, nowMs = 25_000L)
        assertEquals(KeepAliveWorkKind.BUSY, busySnap.kind)
        assertEquals("处理中", busySnap.label)
        assertEquals(0, busySnap.elapsedSec)

        val containerAfterBusy = tracker.snapshot(listOf(container("c1", running = true)), emptyList(), emptyList(), busy = 0, nowMs = 35_000L)
        assertEquals(KeepAliveWorkKind.CONTAINER_RUNNING, containerAfterBusy.kind)
        assertEquals(15, containerAfterBusy.elapsedSec)

        // Stopping all containers returns to continuous service standby uptime.
        val standbyAgain = tracker.snapshot(listOf(container("c1", running = false)), emptyList(), emptyList(), busy = 0, nowMs = 41_000L)
        assertEquals(KeepAliveWorkKind.STANDBY, standbyAgain.kind)
        assertEquals(40, standbyAgain.elapsedSec)
    }

    @Test fun priorityOrdersWaitingAskApprovalRunningDeploymentAndBusy() {
        val tracker = KeepAliveWorkTracker(serviceStartedAtMs = 0L, initialForeground = false)
        val running1 = session("s1", SessionStatus.RUNNING, elapsedSec = 42)
        val running2 = session("s2", SessionStatus.RUNNING, elapsedSec = 10)
        val waitingApproval = session(
            "s3",
            SessionStatus.WAITING,
            elapsedSec = 18,
            feed = listOf(ApprovalCardItem("a1", "bash", "执行命令", "echo hi")),
        )
        val waitingAsk = session(
            "s4",
            SessionStatus.WAITING,
            elapsedSec = 9,
            feed = listOf(
                StepGroupNodeItem(
                    id = "g1",
                    title = "step",
                    state = NodeStatus.RUNNING,
                    children = listOf(AskCardItem("q1", "确认", listOf(AskQuestion("id1", "继续吗？")))),
                ),
            ),
        )
        val deploying = listOf(DeploymentProgress("d1", "ubuntu", 0.4f, "下载中"))

        val askSnap = tracker.snapshot(emptyList(), deploying, listOf(running1, waitingApproval, waitingAsk), busy = 1, nowMs = 10_000L)
        assertEquals(KeepAliveWorkKind.WAITING_ANSWER, askSnap.kind)
        assertEquals("待回答", askSnap.label)
        assertEquals(9, askSnap.elapsedSec)
        assertEquals("s4", askSnap.targetSessionId)

        val approvalSnap = tracker.snapshot(emptyList(), deploying, listOf(running1, waitingApproval), busy = 1, nowMs = 12_000L)
        assertEquals(KeepAliveWorkKind.WAITING_APPROVAL, approvalSnap.kind)
        assertEquals("待批准", approvalSnap.label)
        assertEquals(20, approvalSnap.elapsedSec)
        assertEquals("s3", approvalSnap.targetSessionId)

        val multiRunning = tracker.snapshot(emptyList(), deploying, listOf(running1, running2), busy = 1, nowMs = 15_000L)
        assertEquals(KeepAliveWorkKind.RUNNING, multiRunning.kind)
        assertEquals("2任务", multiRunning.label)
        assertEquals(47, multiRunning.elapsedSec)
        assertEquals("s1", multiRunning.targetSessionId)

        val singleRunning = tracker.snapshot(emptyList(), deploying, listOf(running1), busy = 1, nowMs = 17_000L)
        assertEquals(KeepAliveWorkKind.RUNNING, singleRunning.kind)
        assertEquals("工作中", singleRunning.label)
        assertEquals(49, singleRunning.elapsedSec)

        val deploySnap = tracker.snapshot(emptyList(), deploying, emptyList(), busy = 1, nowMs = 20_000L)
        assertEquals(KeepAliveWorkKind.DEPLOYING, deploySnap.kind)
        assertEquals("部署中", deploySnap.label)
        assertEquals(10, deploySnap.elapsedSec)
    }

    @Test fun staleHistoricalSessionsNeverTriggerCompletionOrFailureLatches() {
        val tracker = KeepAliveWorkTracker(serviceStartedAtMs = 0L, initialForeground = false)
        val staleDone = session("old-done", SessionStatus.DONE, elapsedSec = 120)
        val staleError = session("old-err", SessionStatus.ERROR, elapsedSec = 30, error = "network")

        val initial = tracker.snapshot(emptyList(), emptyList(), listOf(staleDone, staleError), busy = 0, nowMs = 5_000L)
        assertEquals(KeepAliveWorkKind.STANDBY, initial.kind)
        // Even in standby, tapping falls back to the latest non-archived session.
        assertEquals("old-done", initial.targetSessionId)

        val emptyStandby = tracker.snapshot(emptyList(), emptyList(), emptyList(), busy = 0, nowMs = 6_000L)
        assertEquals(KeepAliveWorkKind.STANDBY, emptyStandby.kind)
        assertNull(emptyStandby.targetSessionId)
    }

    @Test fun remembersLastActiveAndVisibleSessionForDirectReturn() {
        val tracker = KeepAliveWorkTracker(serviceStartedAtMs = 0L, initialForeground = true)
        val s1 = session("s1", SessionStatus.IDLE)
        val s2 = session("s2", SessionStatus.IDLE)
        tracker.setVisibleSession("s2")

        val snap = tracker.snapshot(listOf(container("c1", running = true)), emptyList(), listOf(s1, s2), busy = 0, nowMs = 1_000L)
        assertEquals(KeepAliveWorkKind.CONTAINER_RUNNING, snap.kind)
        assertEquals("s2", snap.targetSessionId)

        // Refresh interval steps down to minute boundaries after 60s.
        val minSnap = tracker.snapshot(listOf(container("c1", running = true)), emptyList(), listOf(s1, s2), busy = 0, nowMs = 66_000L)
        assertEquals(55_000L, tracker.nextRefreshDelayMs(minSnap, 66_000L))
    }

    @Test fun backgroundCompletionAndFailureLatchUntilHostReturnsToForeground() {
        val tracker = KeepAliveWorkTracker(serviceStartedAtMs = 0L, initialForeground = false)
        tracker.snapshot(emptyList(), emptyList(), listOf(session("s1", SessionStatus.RUNNING, elapsedSec = 30)), busy = 0, nowMs = 10_000L)

        val done = tracker.snapshot(emptyList(), emptyList(), listOf(session("s1", SessionStatus.DONE, elapsedSec = 35)), busy = 0, nowMs = 15_000L)
        assertEquals(KeepAliveWorkKind.COMPLETED, done.kind)
        assertEquals("已完成", done.label)
        assertEquals(35, done.elapsedSec)
        assertFalse(done.ticking)
        assertEquals("s1", done.targetSessionId)
        assertNull(tracker.nextRefreshDelayMs(done, 15_000L))

        // Still held while in background long after foreground latch duration.
        val stillDone = tracker.snapshot(emptyList(), emptyList(), listOf(session("s1", SessionStatus.DONE, elapsedSec = 35)), busy = 0, nowMs = 90_000L)
        assertEquals(KeepAliveWorkKind.COMPLETED, stillDone.kind)
        assertEquals(35, stillDone.elapsedSec)

        // Returning to foreground clears the background completion latch.
        tracker.setForeground(true)
        val cleared = tracker.snapshot(emptyList(), emptyList(), listOf(session("s1", SessionStatus.DONE, elapsedSec = 35)), busy = 0, nowMs = 91_000L)
        assertEquals(KeepAliveWorkKind.STANDBY, cleared.kind)
    }

    @Test fun foregroundFailureLatchExpiresAfterGraceWindowOrNewWork() {
        val tracker = KeepAliveWorkTracker(serviceStartedAtMs = 0L, initialForeground = true)
        tracker.snapshot(emptyList(), emptyList(), listOf(session("s1", SessionStatus.RUNNING, elapsedSec = 10)), busy = 0, nowMs = 1_000L)

        val failed = tracker.snapshot(emptyList(), emptyList(), listOf(session("s1", SessionStatus.ERROR, elapsedSec = 12, error = "boom")), busy = 0, nowMs = 3_000L)
        assertEquals(KeepAliveWorkKind.FAILED, failed.kind)
        assertEquals("已出错", failed.label)
        assertEquals(12, failed.elapsedSec)
        assertFalse(failed.ticking)
        assertEquals(KeepAliveWorkTracker.FOREGROUND_LATCH_MS, tracker.nextRefreshDelayMs(failed, 3_000L))

        val expired = tracker.snapshot(
            emptyList(),
            emptyList(),
            listOf(session("s1", SessionStatus.ERROR, elapsedSec = 12, error = "boom")),
            busy = 0,
            nowMs = 3_000L + KeepAliveWorkTracker.FOREGROUND_LATCH_MS,
        )
        assertEquals(KeepAliveWorkKind.STANDBY, expired.kind)
    }
}
