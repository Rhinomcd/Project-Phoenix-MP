package com.devil.phoenixproject.data.integration

import com.devil.phoenixproject.domain.model.RoutineFlowState
import com.devil.phoenixproject.domain.model.WorkoutState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class WatchWorkoutTrackerTest {
    private class Session(val name: String)

    private class Harness(scope: CoroutineScope) {
        var clock = 1_000_000L
        val sent = mutableListOf<Pair<String, WatchWorkoutMessage>>()
        val heartRates = mutableListOf<Int>()
        var heartRateEnded = 0
        val tracker = WatchWorkoutTracker<Session>(
            scope = scope,
            now = { clock },
            send = { session, message -> sent += session.name to message },
            onHeartRate = { heartRates += it },
            onHeartRateEnded = { heartRateEnded++ },
        )

        fun heartRate(bpm: Double, ageMs: Long = 0L) = WatchWorkoutMessage(heartRate = bpm, timeMs = clock - ageMs)

        fun outcome(saved: Boolean, startMs: Long, endMs: Long) = WatchWorkoutMessage(saved = saved, startMs = startMs, endMs = endMs)
    }

    private val end = WatchWorkoutMessage(end = true)

    private fun TestScope.harness() = Harness(backgroundScope)

    // ---- Heart rate ----

    @Test
    fun heartRateFromTheMirroredSessionIsForwardedWhilePhoenixRuns() = runTest {
        val h = harness()
        val watch = Session("watch")
        h.tracker.start()
        h.clock += 1_000
        h.tracker.attach(watch, startMs = h.clock)

        h.tracker.receive(watch, h.heartRate(97.6))

        assertEquals(listOf(98), h.heartRates)
    }

    @Test
    fun delayedOrPreWorkoutHeartRateSamplesAreDropped() = runTest {
        val h = harness()
        val watch = Session("watch")
        val run = h.tracker.start()
        h.tracker.attach(watch, startMs = run.startMs + 500)
        h.clock += 60_000

        h.tracker.receive(watch, h.heartRate(150.0, ageMs = WATCH_HR_MAX_AGE_MS + 1))
        h.tracker.receive(watch, WatchWorkoutMessage(heartRate = 90.0, timeMs = run.startMs - 1))
        h.tracker.receive(watch, WatchWorkoutMessage(heartRate = 91.0))
        h.tracker.receive(watch, h.heartRate(120.0, ageMs = 2_000))

        assertEquals(listOf(120), h.heartRates)
    }

    @Test
    fun theLiveWatchHeartRateExpiresWhenTheStreamGoesSilent() = runTest {
        val h = harness()
        val watch = Session("watch")
        h.tracker.start()
        h.tracker.attach(watch, startMs = h.clock)
        h.tracker.receive(watch, h.heartRate(100.0))

        advanceTimeBy(WATCH_HR_EXPIRY_MS - 1)
        h.tracker.receive(watch, h.heartRate(101.0))
        advanceTimeBy(WATCH_HR_EXPIRY_MS - 1)
        assertEquals(0, h.heartRateEnded)

        advanceTimeBy(2)
        assertEquals(1, h.heartRateEnded)
    }

    // ---- Ending the watch workout ----

    @Test
    fun endingPhoenixAsksTheWatchToEndAndStopsHeartRate() = runTest {
        val h = harness()
        val watch = Session("watch")
        h.tracker.start()
        h.tracker.attach(watch, startMs = h.clock)

        h.tracker.end()

        assertEquals(listOf("watch" to end), h.sent)
        assertEquals(1, h.heartRateEnded)
    }

    @Test
    fun theEndRequestIsRepeatedWhileTheWatchKeepsRecording() = runTest {
        val h = harness()
        val watch = Session("watch")
        h.tracker.start()
        h.tracker.attach(watch, startMs = h.clock)
        h.tracker.end()

        h.tracker.receive(watch, h.heartRate(120.0))
        h.tracker.receive(watch, h.heartRate(121.0))

        assertEquals(List(3) { "watch" to end }, h.sent)
        assertTrue(h.heartRates.isEmpty())
    }

    @Test
    fun aWatchSessionArrivingOrReconnectingAfterPhoenixEndedIsEndedImmediately() = runTest {
        val h = harness()
        h.tracker.start()
        h.tracker.end()

        h.tracker.attach(Session("late"), startMs = h.clock)

        assertEquals(listOf("late" to end), h.sent)
    }

    @Test
    fun aSessionFromAnEarlierWorkoutReconnectingDuringTheNextIsEnded() = runTest {
        val h = harness()
        val a = h.tracker.start()
        h.tracker.end()
        h.clock += 60_000
        h.tracker.start()

        val stale = Session("a")
        h.tracker.attach(stale, startMs = a.startMs + 500)
        h.tracker.receive(stale, h.heartRate(100.0))

        assertEquals(listOf("a" to end, "a" to end), h.sent)
        assertTrue(h.heartRates.isEmpty())
    }

    @Test
    fun theRunningWatchWorkoutGetsAKeepaliveEveryMinuteUntilPhoenixEnds() = runTest {
        val h = harness()
        val watch = Session("watch")
        h.tracker.start()
        h.tracker.attach(watch, startMs = h.clock)

        advanceTimeBy(2 * WATCH_KEEPALIVE_MS + 1)
        h.tracker.end()
        advanceTimeBy(3 * WATCH_KEEPALIVE_MS)

        val keepalive = "watch" to WatchWorkoutMessage(active = true)
        assertEquals(listOf(keepalive, keepalive, "watch" to end), h.sent)
    }

    // ---- Apple Health dedupe ----

    @Test
    fun phoenixSkipsItsHealthWorkoutWhenTheWatchSavedOneCoveringIt() = runTest {
        val h = harness()
        val watch = Session("watch")
        val run = h.tracker.start()
        h.tracker.attach(watch, startMs = run.startMs + 1_000)
        h.clock += 3_600_000

        val covered = async { h.tracker.savedWorkoutCovers(startMs = run.startMs + 5_000, endMs = h.clock - 1_000) }
        h.tracker.end()
        runCurrent()
        assertFalse(covered.isCompleted)
        h.tracker.receive(watch, h.outcome(saved = true, startMs = run.startMs + 1_000, endMs = h.clock + 2_000))

        assertTrue(covered.await())
    }

    @Test
    fun aPartialWatchWorkoutDoesNotReplacePhoenixsWorkout() = runTest {
        val h = harness()
        val watch = Session("watch")
        val run = h.tracker.start()
        h.tracker.attach(watch, startMs = run.startMs + 1_000)
        h.clock += 3_600_000
        h.tracker.end()

        // The watch workout was ended on the watch after one second.
        h.tracker.receive(watch, h.outcome(saved = true, startMs = run.startMs + 1_000, endMs = run.startMs + 2_000))

        assertFalse(h.tracker.savedWorkoutCovers(startMs = run.startMs, endMs = h.clock))
    }

    @Test
    fun phoenixSavesItsHealthWorkoutWhenTheWatchEndsWithoutSaving() = runTest {
        val h = harness()
        val watch = Session("watch")
        val run = h.tracker.start()
        h.tracker.attach(watch, startMs = run.startMs + 1_000)
        h.clock += 60_000

        val covered = async { h.tracker.savedWorkoutCovers(startMs = run.startMs, endMs = h.clock) }
        h.tracker.end()
        h.tracker.receive(watch, h.outcome(saved = false, startMs = run.startMs + 1_000, endMs = h.clock))

        assertFalse(covered.await())
    }

    @Test
    fun phoenixSavesItsHealthWorkoutWhenTheWatchNeverReports() = runTest {
        val h = harness()
        val run = h.tracker.start()
        h.tracker.attach(Session("watch"), startMs = run.startMs + 1_000)
        h.clock += 60_000

        val covered = async { h.tracker.savedWorkoutCovers(startMs = run.startMs, endMs = h.clock) }
        h.tracker.end()
        advanceTimeBy(WATCH_OUTCOME_TIMEOUT_MS - 1)
        assertFalse(covered.isCompleted)
        advanceTimeBy(2)

        assertFalse(covered.await())
    }

    @Test
    fun noWatchSessionMeansPhoenixSavesWithoutWaiting() = runTest {
        val h = harness()

        assertFalse(h.tracker.savedWorkoutCovers(startMs = 0L, endMs = 10_000L))
    }

    @Test
    fun aWatchAppThatCannotLaunchDoesNotDelayPhoenix() = runTest {
        val h = harness()
        val run = h.tracker.start()
        h.tracker.launchFailed(run)
        h.clock += 60_000
        h.tracker.end()

        assertFalse(h.tracker.savedWorkoutCovers(startMs = run.startMs, endMs = h.clock))
    }

    @Test
    fun anExportBeforeTheWatchMirrorsWaitsForTheWatchOutcome() = runTest {
        val h = harness()
        val run = h.tracker.start()
        h.clock += 20_000
        h.tracker.end()

        val covered = async { h.tracker.savedWorkoutCovers(startMs = run.startMs, endMs = h.clock) }
        runCurrent()
        assertFalse(covered.isCompleted)
        val watch = Session("watch")
        h.tracker.attach(watch, startMs = run.startMs + 1_000)
        h.tracker.receive(watch, h.outcome(saved = true, startMs = run.startMs + 1_000, endMs = h.clock + 1_000))

        assertTrue(covered.await())
    }

    @Test
    fun aReconnectedSessionStillReportsTheOutcomeOfThePendingExport() = runTest {
        val h = harness()
        val run = h.tracker.start()
        val watchStart = run.startMs + 1_000
        h.tracker.attach(Session("first"), startMs = watchStart)
        h.clock += 600_000
        h.tracker.end()

        val covered = async { h.tracker.savedWorkoutCovers(startMs = run.startMs, endMs = h.clock) }
        h.tracker.detach(Session("first"))
        val reconnected = Session("reconnected")
        h.tracker.attach(reconnected, startMs = watchStart)
        h.tracker.receive(reconnected, h.outcome(saved = true, startMs = watchStart, endMs = h.clock + 1_000))

        assertTrue(covered.await())
    }

    @Test
    fun aLateOutcomeForTheFirstWorkoutDoesNotSettleTheNextOne() = runTest {
        val h = harness()
        val a = h.tracker.start()
        h.tracker.attach(Session("a"), startMs = a.startMs + 1_000)
        h.clock += 600_000
        h.tracker.end()
        val aEnd = h.clock
        h.clock += 1_000
        val b = h.tracker.start()
        h.clock += 600_000
        h.tracker.end()

        val bCovered = async { h.tracker.savedWorkoutCovers(startMs = b.startMs, endMs = h.clock) }
        h.tracker.receive(Session("a"), h.outcome(saved = true, startMs = a.startMs + 1_000, endMs = aEnd + 2_000))
        runCurrent()

        assertTrue(h.tracker.savedWorkoutCovers(startMs = a.startMs, endMs = aEnd))
        assertFalse(bCovered.isCompleted)
        val watchB = Session("b")
        h.tracker.attach(watchB, startMs = b.startMs + 1_000)
        h.tracker.receive(watchB, h.outcome(saved = true, startMs = b.startMs + 1_000, endMs = h.clock + 1_000))
        assertTrue(bCovered.await())
    }

    // ---- When Phoenix wants a watch workout ----

    private class Phoenix(scope: TestScope) {
        val state = MutableStateFlow<WorkoutState>(WorkoutState.Idle)
        val flow = MutableStateFlow<RoutineFlowState>(RoutineFlowState.NotInRoutine)
        val inSession = MutableStateFlow(false)
        val emitted = mutableListOf<Boolean>()
        val job = scope.backgroundScope.launch { watchWorkoutActivity(state, flow, inSession).toList(emitted) }

        fun setReady() {
            state.value = WorkoutState.Idle
            flow.value = RoutineFlowState.SetReady(exerciseIndex = 0, setIndex = 0, adjustedWeight = 10f, adjustedReps = 10)
            inSession.value = true
        }

        fun set() {
            state.value = WorkoutState.Active
            inSession.value = true
        }

        fun leave() {
            state.value = WorkoutState.Idle
            flow.value = RoutineFlowState.NotInRoutine
            inSession.value = false
        }
    }

    @Test
    fun backingOutOfSetReadyNeverStartsAWatchWorkout() = runTest {
        val p = Phoenix(this)
        runCurrent()

        p.setReady()
        runCurrent()
        p.leave()
        advanceTimeBy(WATCH_END_DEBOUNCE_MS + 1)

        assertEquals(emptyList(), p.emitted)
    }

    @Test
    fun theWatchWorkoutStartsAtTheFirstSetAndSpansSetReadyAndShortGaps() = runTest {
        val p = Phoenix(this)
        runCurrent()
        p.setReady()
        runCurrent()

        p.set()
        runCurrent()
        p.setReady()
        runCurrent()
        p.leave()
        advanceTimeBy(WATCH_END_DEBOUNCE_MS - 1_000)
        p.set()
        runCurrent()
        p.leave()
        advanceTimeBy(WATCH_END_DEBOUNCE_MS - 1)
        assertEquals(listOf(true), p.emitted)

        advanceTimeBy(2)
        assertEquals(listOf(true, false), p.emitted)
    }

    @Test
    fun aCompletedWorkoutEndsAtOnceSoTheNextWorkoutGetsItsOwnRecording() = runTest {
        val p = Phoenix(this)
        runCurrent()
        p.set()
        runCurrent()

        p.state.value = WorkoutState.Completed
        p.inSession.value = false
        runCurrent()
        advanceTimeBy(1_000)
        p.set()
        runCurrent()
        p.state.value = WorkoutState.Idle
        p.flow.value = RoutineFlowState.Complete(routineName = "R", totalSets = 1, totalExercises = 1, totalDurationMs = 1L)
        p.inSession.value = false
        runCurrent()

        assertEquals(listOf(true, false, true, false), p.emitted)
    }
}
