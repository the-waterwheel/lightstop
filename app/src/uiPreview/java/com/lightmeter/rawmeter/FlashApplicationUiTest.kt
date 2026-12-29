package com.lightmeter.rawmeter

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w420dp-h900dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FlashApplicationUiTest {
    private val controller = Robolectric.buildActivity(Activity::class.java)
    private val activity get() = controller.get()
    private lateinit var state: MeterState
    private lateinit var layout: MeterLayout
    private lateinit var flash: FlashExposureRepository
    private lateinit var film: FilmReciprocityRepository
    private lateinit var filmId: String
    private val auto = FlashConfiguration(guideNumber = 8.0)
    private val manual = auto.withDistance(2.0)
    private val reading = MeterReading(10.0, .18, 0.0, 1, 100, 10_000_000L, 2f, MeteringSource.YUV_PREVIEW)
    private val available = DistanceMeasurementState(
        DistanceEstimate(2.0, 1.98, 2.02, .98, DistanceQuality.HIGH, DistanceSource.FOCUS_CALIBRATED,
            1L, "test", NormalizedPoint.CENTER, 6, true),
        DistanceMeasurementStatus.AVAILABLE,
    )

    @Before fun setup() {
        activity.setTheme(R.style.Theme_Lightstop)
        controller.setup()
        state = MeterState(activity).apply {
            appTheme = AppTheme.LIGHT
            isoIndex = isoValues.indexOf(100)
            exposureCompSteps = 0
            setExposureLockModeFromCoordinates(ExposureLockMode.APERTURE, 6.0, -4.0)
            acceptNormalReading(reading)
        }
        flash = FlashExposureRepository(activity)
        film = FilmReciprocityRepository(activity)
        filmId = FilmLatitudeRepository(activity).films().first { film.hasCalculationData(it.id) }.id
        film.saveSelectedFilmId(filmId)
    }

    private fun attach() {
        layout = MeterLayout(activity, state)
        layout.listener = null // Install the same child listeners used by MainActivity without opening a camera.
        activity.setContentView(layout)
        controller.visible().windowFocusChanged(true)
        idle()
    }

    @After fun destroy() { controller.pause().stop().destroy() }

    @Test fun cancelThenApplyRequiresDistanceAndPreservesReciprocityUntilValid() {
        film.saveAppliedFilmId(filmId)
        flash.saveSelected(auto)
        attach()
        layout.onDistanceStateChanged(DistanceMeasurementState(status = DistanceMeasurementStatus.UNSUPPORTED))
        val tool = openFlash()
        dialog().cancel()
        controller.windowFocusChanged(true)
        idle()
        tool.tapApply()
        val retry = dialog()
        assertNull(state.appliedFlashConfiguration)
        assertNull(flash.applied(100))
        assertEquals(filmId, film.appliedFilmId())
        retry.saveMeters("2")
        assertNull(film.appliedFilmId())
        assertEquals(manual, flash.applied(100))
        assertEquals(10.415037499, state.effectiveEv100!!, 1e-6)
    }

    @Test fun closeWhileWaitingStillPromptsAndUsesManualDistanceWithoutAnotherCallback() {
        flash.saveSelected(auto)
        attach()
        val tool = openFlash()
        tool.tapApply()
        idle(1_500)
        tool.tapClose()
        idle(2_600)
        assertNull(flash.applied(100))
        assertTrue(flash.selected(100).manualDistanceRequired)
        dialog().saveMeters("2")
        assertEquals(manual, state.appliedFlashConfiguration)
        assertTrue(state.currentFlashAdjustment().isCompensated)
    }

    @Test fun backToToolsDoesNotCancelAutoAndFreshDistanceCanCompleteApplication() {
        flash.saveSelected(auto)
        attach()
        val tool = openFlash()
        tool.tapApply()
        tool.tap(tool.geometry().back)
        assertTrue(layout.isToolsOpen)
        assertTrue(layout.isFlashAutomaticDistanceEnabled())
        layout.onDistanceStateChanged(available)
        idle(5_000)
        assertEquals(auto, flash.applied(100))
        assertTrue(state.currentFlashAdjustment().isCompensated)
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
    }

    @Test fun cancelAfterLosingActiveAutoDistanceRemovesTheAppliedFlag() {
        flash.apply(auto)
        attach()
        layout.onDistanceStateChanged(DistanceMeasurementState(status = DistanceMeasurementStatus.UNSUPPORTED))
        idle()
        dialog().cancel()
        controller.windowFocusChanged(true)
        idle()
        assertNull(flash.applied(100))
        assertNull(state.appliedFlashConfiguration)
        assertTrue(flash.selected(100).manualDistanceRequired)
        assertEquals(10.0, state.effectiveEv100!!, 1e-8)
    }

    @Test fun cancellingManualEntryDuringRangingCannotReopenOrApplyFromALateSample() {
        flash.saveSelected(auto)
        attach()
        val tool = openFlash()
        tool.tapApply()
        val scale = tool.geometry().scale
        val x = if (state.isLeftHanded) scale.right - 10f else scale.left + 10f
        tool.tap(RectF(x - 1f, scale.centerY() - 1f, x + 1f, scale.centerY() + 1f))
        val manualDialog = dialog()
        manualDialog.cancel()
        controller.windowFocusChanged(true)
        idle(5_000)
        assertSame(manualDialog, ShadowAlertDialog.getLatestAlertDialog())
        assertFalse(manualDialog.isShowing)
        assertFalse(layout.isFlashAutomaticDistanceEnabled())
        layout.onDistanceStateChanged(available)
        idle()
        assertNull(flash.applied(100))
        tool.tapApply()
        assertEquals(auto, flash.applied(100))
    }

    @Test fun timeSpentInAnOutstandingCaptureCountsTowardTheRangingTimeout() {
        flash.saveSelected(auto)
        attach()
        state.measuring = true
        val tool = openFlash()
        tool.tapApply()
        tool.tapClose()
        idle(4_100)
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
        state.measuring = false
        layout.onFlashMeterReadingChanged()
        idle()
        dialog().saveMeters("2")
        assertTrue(state.currentFlashAdjustment().isCompensated)
    }

    @Test fun reciprocityCancelsPendingAutoEvenWhenAnEstimateArrivesLater() {
        flash.saveSelected(auto)
        attach()
        val tool = openFlash()
        tool.tapApply()
        tool.tapClose()
        openReciprocity().tapApply()
        layout.onDistanceStateChanged(available)
        idle(5_000)
        assertEquals(filmId, film.appliedFilmId())
        assertNull(state.appliedFlashConfiguration)
        assertNull(flash.applied(100))
        assertFalse(layout.isFlashAutomaticDistanceEnabled())
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
    }

    @Test fun eitherToolCanReplaceTheOtherAndOnlyTheWinnerSurvivesRestart() {
        flash.apply(manual)
        attach()
        val reciprocity = openReciprocity()
        assertEquals(manual, state.appliedFlashConfiguration)
        reciprocity.tapApply()
        assertNull(state.appliedFlashConfiguration)
        assertEquals(10.0, state.effectiveEv100!!, 1e-8)
        assertNull(flash.applied(100))
        assertEquals(manual, flash.selected(100))
        assertEquals(filmId, film.appliedFilmId())
        reciprocity.tapClose()
        val tool = openFlash()
        assertEquals(filmId, film.appliedFilmId())
        tool.tapApply()
        assertNull(film.appliedFilmId())
        assertEquals(filmId, film.selectedFilmId())
        assertTrue(state.currentFlashAdjustment().isCompensated)
        val restored = MeterLayout(activity, MeterState(activity))
        assertEquals(manual, restored.state.appliedFlashConfiguration)
        assertNull(film.appliedFilmId())
    }

    @Test fun legacyConflictPrefersFlashButAbandonedDistanceDoesNotReplaceReciprocity() {
        film.saveAppliedFilmId(filmId)
        flash.apply(manual)
        attach()
        assertNull(film.appliedFilmId())
        assertEquals(manual, state.appliedFlashConfiguration)
        film.saveAppliedFilmId(filmId)
        flash.apply(auto.copy(manualDistanceRequired = true))
        val restored = MeterLayout(activity, MeterState(activity))
        assertNull(restored.state.appliedFlashConfiguration)
        assertNull(flash.applied(100))
        assertEquals(filmId, film.appliedFilmId())
    }

    @Test fun impossibleFlashDoesNotDisableAnExistingFilmCorrection() {
        film.saveAppliedFilmId(filmId)
        flash.saveSelected(manual.copy(guideNumber = 100.0))
        attach()
        openFlash().tapApply()
        assertTrue(dialog().isShowing)
        assertNull(state.appliedFlashConfiguration)
        assertEquals(filmId, film.appliedFilmId())
        dialog().dismiss()
    }

    @Test fun clearDrawsTheCalculatedShutterBeyondTheSelectableScale() {
        flash.saveSelected(manual.copy(guideNumber = 12.0))
        attach()
        layout.enterAutoMode()
        assertTrue(layout.autoSession.accept(reading.copy(sceneEv100 = 18.0)))
        val clear = layout.autoView
        clear.setSettingsExpanded(true)
        idle(300)
        clear.tap(clear.settingRow(5))
        idle(400)
        val tool = layout.findChild<FlashExposureView>()
        tool.tapApply()
        tool.tapClose()
        assertTrue(layout.isAutoMode)
        assertEquals(listOf("1/9362"), blueLabels(clear))
    }

    @Test fun flashAppliedInZoneFollowsEachModesOwnReadingAndLock() {
        flash.saveSelected(manual.copy(guideNumber = 16.0))
        state.setExposureLockModeFromCoordinates(ExposureLockMode.SHUTTER, 6.0, -4.0)
        state.acceptNormalReading(reading.copy(sceneEv100 = 11.0))
        attach()
        layout.instrumentView.listener!!.onZoneEntryDrag(1f, false)
        layout.instrumentView.listener!!.onZoneEntryDrag(1f, true)
        assertTrue(layout.isZoneMode)
        checkNotNull(layout.zoneView.session.beginMarker(100))
        checkNotNull(layout.completeZoneMeasurement(reading))
        val tool = openFlash()
        tool.tapApply()
        tool.tapClose()
        assertEquals(listOf("11"), blueLabels(layout.zoneView))
        assertEquals(-4.0, layout.zoneView.currentShutterCoordinate(), 1e-8)
        assertTrue(layout.closeZoneMode())
        idle(600)
        assertEquals(11.5849625, layout.currentExposurePreviewSelection()!!.selectedExposureEv100, 1e-6)
        assertEquals(-4.0, layout.instrumentView.currentShutterCoordinate(), 1e-8)
        layout.enterAutoMode()
        assertTrue(layout.autoSession.accept(reading))
        assertEquals(listOf("f/11"), blueLabels(layout.autoView))
        assertEquals(11.0, layout.currentExposurePreviewSelection()!!.selectedExposureEv100, 1e-8)
    }

    private fun blueLabels(view: View): List<String> {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        val labels = mutableListOf<String>()
        val trace = object : Canvas(bitmap) {
            override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
                if (paint.color == InstrumentStyle.flashCompensatedValue(true) ||
                    paint.color == InstrumentStyle.flashCompensatedValue(false)) labels.add(text)
                super.drawText(text, x, y, paint)
            }
        }
        try {
            view.draw(Canvas(bitmap))
            idle(500)
            view.draw(trace)
            return labels
        } finally {
            bitmap.recycle()
        }
    }

    private fun View.descendants(): Sequence<View> = sequence {
        yield(this@descendants)
        if (this@descendants is ViewGroup) {
            for (i in 0 until childCount) yieldAll(getChildAt(i).descendants())
        }
    }

    private inline fun <reified T : View> View.findChild() = descendants().filterIsInstance<T>().single()

    private fun openTool(id: ToolId) {
        layout.showTools()
        idle(350)
        val tools = layout.findChild<ToolsView>()
        tools.listener!!.onToolRequested(ToolsCatalog.tools.single { it.id == id })
        idle(100)
    }

    private fun openFlash(): FlashExposureView {
        openTool(ToolId.FLASH_INDEX)
        return layout.findChild()
    }

    private fun openReciprocity(): ReciprocityView {
        openTool(ToolId.RECIPROCITY)
        return layout.findChild()
    }

    private fun dialog() = checkNotNull(ShadowAlertDialog.getLatestAlertDialog()).also { assertTrue(it.isShowing) }

    private fun AlertDialog.saveMeters(value: String) {
        findViewById<EditText>(android.R.id.edit).setText(value)
        getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        controller.windowFocusChanged(true)
        idle()
    }

    private fun idle(ms: Long = 50L) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun View.geometry() = ReciprocityGeometryCalculator.calculate(width, height, resources.displayMetrics.density)
    private fun View.tapApply() = tap(geometry().apply)
    private fun View.tapClose() {
        tap(geometry().close)
        idle(350)
        assertFalse(layout.isToolsOpen)
    }

    private fun View.tap(rect: RectF) {
        assertTrue(isShown)
        assertFalse(rect.isEmpty)
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(0L, 20L, action, rect.centerX(), rect.centerY(), 0)
            try {
                assertTrue(dispatchTouchEvent(event))
            } finally {
                event.recycle()
            }
        }
        idle()
    }
}
