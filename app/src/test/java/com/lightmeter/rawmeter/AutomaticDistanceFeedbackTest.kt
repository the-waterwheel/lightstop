package com.lightmeter.rawmeter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AutomaticDistanceFeedbackTest {
    @Test fun unsupportedDistanceFallsBackImmediately() {
        assertEquals(0L, AutomaticDistanceFeedback().delayUntilFallback(
            DistanceMeasurementStatus.UNSUPPORTED, false, 1_000L,
        ))
    }

    @Test fun waitingAndUnusableEstimatesShareOneDeadline() {
        val feedback = AutomaticDistanceFeedback(timeoutMs = 4_000L)
        assertEquals(4_000L, feedback.delayUntilFallback(DistanceMeasurementStatus.SAMPLING, false, 1_000L))
        assertEquals(2_000L, feedback.delayUntilFallback(DistanceMeasurementStatus.AVAILABLE, false, 3_000L))
        assertEquals(0L, feedback.delayUntilFallback(DistanceMeasurementStatus.STALE, false, 5_000L))
    }

    @Test fun aUsableDistanceOrSwitchingToManualClearsTheDeadline() {
        val feedback = AutomaticDistanceFeedback(timeoutMs = 4_000L)
        feedback.delayUntilFallback(DistanceMeasurementStatus.WAITING_FOR_FOCUS, false, 1_000L)
        assertNull(feedback.delayUntilFallback(DistanceMeasurementStatus.AVAILABLE, true, 2_000L))
        assertEquals(4_000L, feedback.delayUntilFallback(DistanceMeasurementStatus.STALE, false, 3_000L))
        feedback.reset()
        assertEquals(4_000L, feedback.delayUntilFallback(DistanceMeasurementStatus.SAMPLING, false, 4_000L))
    }
}
