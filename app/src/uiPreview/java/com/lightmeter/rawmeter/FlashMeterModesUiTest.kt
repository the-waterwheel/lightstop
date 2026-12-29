package com.lightmeter.rawmeter

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w420dp-h900dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FlashMeterModesUiTest {
    private val context get() = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_Lightstop)

    @Test fun allReadingSourcesReachTheFlashResultInNormalClearAndZone() {
        val correction = -ExposureMath.log2(0.75)
        for (source in MeteringSource.entries) {
            val state = flashMeterState()
            val view = MeterLayout(context, state)
            val reading = reading(source)
            state.acceptNormalReading(reading)
            assertEquals(10.0 + correction, checkNotNull(view.currentExposurePreviewSelection()).selectedExposureEv100, 1e-8)
            assertEquals(6.0, view.instrumentView.currentApertureCoordinate(), 1e-8)
            assertEquals(-4.0 - correction, view.instrumentView.currentShutterCoordinate(), 1e-8)

            addZoneReading(view, reading)
            assertEquals(-4.0, view.zoneView.session.shutterCoordinate, 1e-8)
            assertEquals(-4.0 - correction, view.zoneView.currentShutterCoordinate(), 1e-8)
            assertEquals(10.0, checkNotNull(view.zoneView.session.markers.single().ev100), 1e-8)

            view.enterAutoMode()
            assertTrue(view.autoSession.beginManual(source == MeteringSource.RAW))
            assertTrue(view.autoSession.finishManual(reading))
            val clear = checkNotNull(view.autoView.flashExposureProvider).invoke()
            assertTrue(clear.isCompensated)
            assertEquals(6.0, checkNotNull(clear.apertureCoordinate), 1e-8)
            assertEquals(-4.0 - correction, checkNotNull(clear.shutterCoordinate), 1e-8)
            assertEquals(10.0 + correction, checkNotNull(view.currentExposurePreviewSelection()).selectedExposureEv100, 1e-8)
        }
    }

    @Test fun eachModeDrawsTheCompensatedValueInBlueAndClearsItWhenRemoved() {
        val state = flashMeterState()
        val view = MeterLayout(context, state)
        val reading = reading(MeteringSource.YUV_PREVIEW)
        state.acceptNormalReading(reading)
        addZoneReading(view, reading)
        view.autoSession.accept(reading)
        val modes = listOf(view.instrumentView, view.zoneView, view.autoView)
        val blue = InstrumentStyle.flashCompensatedValue(darkSurface = false)
        for (mode in modes) {
            assertTrue("${mode.javaClass.simpleName} must tint its shutter readout", pixelCount(mode, blue) > 0)
        }
        state.setAppliedFlashConfiguration(null)
        for (mode in modes) {
            assertEquals("${mode.javaClass.simpleName} must clear the tint", 0, pixelCount(mode, blue))
        }
    }

    @Test fun unsupportedAutoOpensManualDistanceAndOnlyUsesItAfterValidInput() {
        val controller = Robolectric.buildActivity(Activity::class.java)
        controller.get().setTheme(R.style.Theme_Lightstop)
        controller.setup()
        val activity = controller.get()
        val state = flashMeterState()
        val repository = FlashExposureRepository(activity)
        repository.apply(FlashConfiguration(guideNumber = 8.0))
        val view = MeterLayout(activity, state)
        activity.setContentView(view)
        controller.visible().windowFocusChanged(true)
        state.acceptNormalReading(reading(MeteringSource.YUV_PREVIEW))

        view.onDistanceStateChanged(DistanceMeasurementState(status = DistanceMeasurementStatus.UNSUPPORTED))
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = checkNotNull(ShadowAlertDialog.getLatestAlertDialog())
        val pending = checkNotNull(repository.applied(100))
        assertTrue(pending.manualDistanceRequired)
        assertFalse(pending.isAutoDistance)
        assertNull(pending.distanceMeters)

        val input = checkNotNull(dialog.findViewById<EditText>(android.R.id.edit))
        input.setText("0")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        assertTrue(dialog.isShowing)
        assertNull(repository.applied(100)?.distanceMeters)

        input.setText("2.0")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dialog.isShowing)
        assertEquals(2.0, checkNotNull(repository.applied(100)?.distanceMeters), 1e-8)
        assertTrue(state.currentFlashAdjustment().isCompensated)
        controller.pause().stop().destroy()
    }

    @Test fun clearCanOpenTheFlashToolAndReturnWithoutChangingMode() {
        val view = MeterLayout(context, flashMeterState())
        view.enterAutoMode()
        view.measure(
            View.MeasureSpec.makeMeasureSpec(840, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1800, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, 840, 1800)
        val clear = view.autoView
        clear.setSettingsExpanded(true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(240L))
        val row = clear.settingRow(5)
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(0L, 20L, action, row.centerX(), row.centerY(), 0)
            clear.onTouchEvent(event)
            event.recycle()
        }

        assertTrue(view.isToolsOpen)
        assertTrue(view.isAutoMode)
        assertTrue(view.closeTools())
        assertTrue(view.isAutoMode)
    }

    @Test fun anImpossibleLockedApertureAlertsOnceWhileThatFailurePersists() {
        val controller = Robolectric.buildActivity(Activity::class.java)
        controller.get().setTheme(R.style.Theme_Lightstop)
        controller.setup()
        val activity = controller.get()
        val state = flashMeterState()
        FlashExposureRepository(activity).apply(FlashConfiguration(guideNumber = 100.0, distanceMeters = 2.0))
        val view = MeterLayout(activity, state)
        activity.setContentView(view)
        controller.visible().windowFocusChanged(true)
        state.acceptNormalReading(reading(MeteringSource.YUV_PREVIEW))
        view.refresh()
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = checkNotNull(ShadowAlertDialog.getLatestAlertDialog())
        assertTrue(dialog.isShowing)
        assertFalse(state.currentFlashAdjustment().isCompensated)

        dialog.dismiss()
        controller.windowFocusChanged(true)
        view.refresh()
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(dialog, ShadowAlertDialog.getLatestAlertDialog())
        assertFalse(dialog.isShowing)

        view.onFlashMeteringError("Camera did not provide a reading")
        shadowOf(Looper.getMainLooper()).idle()
        val cameraError = checkNotNull(ShadowAlertDialog.getLatestAlertDialog())
        assertTrue(cameraError.isShowing)
        assertTrue(cameraError.findViewById<TextView>(android.R.id.message).text.contains("Camera did not provide a reading"))
        cameraError.dismiss()
        controller.pause().stop().destroy()
    }

    private fun flashMeterState() = MeterState(context).apply {
        appTheme = AppTheme.LIGHT
        isoIndex = isoValues.indexOf(100)
        exposureCompSteps = 0
        setExposureLockModeFromCoordinates(ExposureLockMode.APERTURE, 6.0, -4.0)
        FlashExposureRepository(context).apply(FlashConfiguration(guideNumber = 8.0, distanceMeters = 2.0))
    }

    private fun reading(source: MeteringSource) =
        MeterReading(10.0, .18, 0.0, 1, 100, 10_000_000L, 2f, source)

    private fun addZoneReading(view: MeterLayout, reading: MeterReading) {
        val zone = view.zoneView.session
        zone.initializeFromMeter(view.state)
        checkNotNull(zone.beginMarker(zone.iso))
        checkNotNull(zone.completePending(reading, zone.iso, view.state.exposureLockMode))
    }

    private fun pixelCount(view: View, color: Int): Int {
        val width = 840
        val height = 1800
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, width, height)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            view.draw(Canvas(bitmap))
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            return pixels.count { it == color }
        } finally {
            bitmap.recycle()
        }
    }
}
