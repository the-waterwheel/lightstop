package com.lightmeter.rawmeter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FlashMeterExposureTest {
    private val distance = DistanceMeasurementState()
    private val input = FlashMeterInput(
        ambientEv100 = 10.0,
        iso = 100,
        lockMode = ExposureLockMode.APERTURE,
        apertureCoordinate = 6.0,
        shutterCoordinate = -4.0,
        exposureCompensationEv = 0.0,
    )
    private val flash = FlashConfiguration(guideNumber = 8.0, iso = 200, distanceMeters = 2.0)

    @Test fun lockedApertureKeepsItsValueAndShortensTheShutterAtTheMeterIso() {
        val output = input.exposure(input.adjustment(flash, distance))
        val correction = -ExposureMath.log2(0.75)
        assertTrue(output.isCompensated)
        assertEquals(6.0, checkNotNull(output.apertureCoordinate), 1e-9)
        assertEquals(-4.0 - correction, checkNotNull(output.shutterCoordinate), 1e-9)
        assertEquals(10.0 + correction, checkNotNull(output.ev100), 1e-9)
    }

    @Test fun lockedShutterKeepsItsValueAndStopsDownTheAperture() {
        val lockedShutter = input.copy(lockMode = ExposureLockMode.SHUTTER)
        val output = lockedShutter.exposure(lockedShutter.adjustment(flash.copy(guideNumber = 16.0), distance))
        assertTrue(output.isCompensated)
        assertEquals(-4.0, checkNotNull(output.shutterCoordinate), 1e-9)
        assertEquals(7.0, checkNotNull(output.apertureCoordinate), 1e-9)
    }

    @Test fun autoFailureAndOverpowerKeepTheAmbientRecommendation() {
        val ambient = input.exposure()
        val failed = listOf(
            flash.copy(distanceMeters = null) to FlashAdjustmentStatus.DISTANCE_UNAVAILABLE,
            flash.copy(guideNumber = 100.0) to FlashAdjustmentStatus.FLASH_DOMINATES,
        )
        for ((configuration, status) in failed) {
            val output = input.exposure(input.adjustment(configuration, distance))
            assertFalse(output.isCompensated)
            assertEquals(status, output.adjustment?.status)
            assertEquals(ambient.apertureCoordinate, output.apertureCoordinate)
            assertEquals(ambient.shutterCoordinate, output.shutterCoordinate)
        }
    }

    @Test fun noReadingKeepsOnlyTheLockedValue() {
        val withoutReading = input.copy(ambientEv100 = null)
        val output = withoutReading.exposure(withoutReading.adjustment(flash, distance))
        assertFalse(output.isCompensated)
        assertEquals(6.0, checkNotNull(output.apertureCoordinate), 1e-9)
        assertNull(output.shutterCoordinate)
        assertNull(output.ev100)
    }
}
