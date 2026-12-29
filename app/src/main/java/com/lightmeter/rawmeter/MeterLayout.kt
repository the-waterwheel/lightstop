package com.lightmeter.rawmeter

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.AttributeSet
import android.view.TextureView
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.MotionEvent
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.Toast
import java.io.File
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val ANGLE_CONTROL_MODE_SWITCH_DELAY_MS = 300L

class MeterLayout @JvmOverloads constructor(
    context: Context,
    val state: MeterState,
    attributeSet: AttributeSet? = null,
    trackerFactory: ZoneMarkerTrackerFactory = OpenCvZoneMarkerTrackerFactory(),
) : ViewGroup(context, attributeSet) {

    private enum class CameraManagementOrigin { SETTINGS, CALIBRATION, PREVIEW_CALIBRATION, VIGNETTING }
    private enum class FilmSelectionTarget { LATITUDE, RECIPROCITY, PARAMETER_RECORD }
    private val automaticDistanceFeedback = AutomaticDistanceFeedback()
    private var flashFeedbackDialog: AlertDialog? = null
    private var reportedFlashFailure: String? = null
    private var flashMeteringError: String? = null
    private val flashFeedbackCheck = Runnable(::showFlashFeedbackIfNeeded)

    fun cancelAutomaticDistanceNotice() {
        removeCallbacks(flashFeedbackCheck)
        automaticDistanceFeedback.reset()
    }

    private fun onFlashToolHidden() {
        // A camera may never issue a second callback. Keep the original deadline alive.
        if (state.appliedFlashConfiguration != null || flashExposureView.waitingForDistance) {
            requestFlashFeedback()
        } else {
            cancelAutomaticDistanceNotice()
        }
        if (!isFlashAutomaticDistanceEnabled() && !depthOfFieldView.isAutomaticDistanceEnabled()) {
            listener?.onAutomaticDistanceStopped()
        }
    }

    fun onDistanceStateChanged(distance: DistanceMeasurementState) {
        state.distanceMeasurementState = distance
        requestFlashFeedback()
    }

    internal fun onFlashMeterReadingChanged() {
        flashMeteringError = null
        requestFlashFeedback()
    }

    internal fun onFlashMeteringError(message: String) {
        if (state.appliedFlashConfiguration != null || flashExposureView.waitingForDistance) {
            flashMeteringError = message
            requestFlashFeedback()
        }
    }

    private fun onDistanceSelectionChanged(automatic: Boolean) {
        automaticDistanceFeedback.reset()
        if (automatic) {
            // Also starts a sample when the flash tool has not yet been applied.
            listener?.onAutomaticDistanceRequested()
        } else if (state.appliedFlashConfiguration?.isAutoDistance != true &&
            !depthOfFieldView.isAutomaticDistanceEnabled()) {
            listener?.onAutomaticDistanceStopped()
        }
        requestFlashFeedback()
    }

    private fun requestFlashFeedback() {
        removeCallbacks(flashFeedbackCheck)
        if (isAttachedToWindow) post(flashFeedbackCheck)
    }

    private fun FlashAdjustment.hasUsableDistance(distance: DistanceMeasurementState): Boolean =
        effectiveDistanceMeters != null ||
            (status == FlashAdjustmentStatus.INVALID && distance.effectiveMetersForFlash != null)

    private fun canApplyFlashToMeter(configuration: FlashConfiguration): Boolean {
        val input = activeFlashMeterInput()
        val distance = state.distanceMeasurementState
        val adjustment = input.adjustment(configuration, distance)
        if (configuration.isAutoDistance && !adjustment.hasUsableDistance(distance)) {
            flashExposureView.awaitAutomaticDistance()
            // Count time spent waiting for a RAW capture too. The dialog itself needs a free window.
            automaticDistanceFeedback.delayUntilFallback(distance.status, false, SystemClock.uptimeMillis())
            listener?.onAutomaticDistanceRequested()
            requestFlashFeedback()
            return false
        }
        // Measuring after enabling flash is valid. Reject only a known impossible exposure.
        if (input.ambientEv100 != null && adjustment.status != FlashAdjustmentStatus.APPLIED) {
            if (configuration.isAutoDistance && !isFlashAutomaticDistanceEnabled() &&
                !depthOfFieldView.isAutomaticDistanceEnabled()) listener?.onAutomaticDistanceStopped()
            showFlashFailure(adjustment.status, null)
            return false
        }
        return true
    }

    private fun showFlashFeedbackIfNeeded() {
        if (!hasWindowFocus() || flashFeedbackDialog?.isShowing == true ||
            isCalibrationOpen || isExposurePreviewCalibrationOpen || isVignettingCalibrationOpen ||
            isCameraManagementOpen || isCombinationSelectionOpen || isFilmNegativeOpen ||
            state.measuring || state.meteringInteractionBusy || autoSession.rawPending) return

        val applied = state.appliedFlashConfiguration
        val automaticEnabled = isFlashAutomaticDistanceEnabled()
        if (applied == null && !automaticEnabled) {
            automaticDistanceFeedback.reset()
            reportedFlashFailure = null
            return
        }
        val input = activeFlashMeterInput()
        val distance = state.distanceMeasurementState
        val adjustment = applied?.let { input.adjustment(it, distance) }
        if (automaticEnabled) {
            val automatic = applied ?: flashExposureRepository.selected(state.iso)
            val autoInput = if (flashExposureView.waitingForDistance) input else input.copy(iso = automatic.iso)
            val autoAdjustment = adjustment ?: autoInput.adjustment(automatic, distance)
            when (val delay = automaticDistanceFeedback.delayUntilFallback(
                distance.status, autoAdjustment.hasUsableDistance(distance), SystemClock.uptimeMillis(),
            )) {
                0L -> {
                    switchToManualFlashDistance(automatic, distance)
                    return
                }
                null -> if (flashExposureView.waitingForDistance) {
                    flashExposureView.applyToMeter()
                    return
                }
                else -> postDelayed(flashFeedbackCheck, delay)
            }
        } else {
            automaticDistanceFeedback.reset()
        }

        val failure = adjustment?.status?.takeIf {
            input.ambientEv100 != null &&
                (it == FlashAdjustmentStatus.FLASH_DOMINATES || it == FlashAdjustmentStatus.INVALID)
        }
        val meterError = flashMeteringError.takeIf { applied != null || flashExposureView.waitingForDistance }
        val failureKey = meterError?.let { "metering:$it" } ?: failure?.name
        if (failureKey == reportedFlashFailure) return
        reportedFlashFailure = failureKey
        showFlashFailure(failure, meterError)
    }

    private fun showFlashFailure(failure: FlashAdjustmentStatus?, meterError: String?) {
        val message = if (meterError != null) {
            localized("本次测光失败，闪光补偿无法更新。", "Metering failed and flash compensation could not be updated.") +
                "\n\n" + meterError
        } else when (failure) {
            FlashAdjustmentStatus.FLASH_DOMINATES -> localized(
                "当前光圈下，闪光单独已达到或超过目标曝光。请缩小光圈、降低闪光功率或拉远距离。",
                "At this aperture, flash alone meets or exceeds the target exposure. Stop down, reduce flash power, or increase the distance.",
            )
            FlashAdjustmentStatus.INVALID -> localized(
                "无法用当前读数和闪光设置计算补偿。请检查闪光设置并重新测光。",
                "The current reading and flash settings cannot produce a correction. Check the flash settings and meter again.",
            )
            else -> return
        }
        trackFlashFeedback(AppDialogs.builder(context, state)
            .setTitle(localized("无法补偿闪光曝光", "Flash compensation unavailable"))
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show())
    }

    private fun switchToManualFlashDistance(
        configuration: FlashConfiguration,
        distance: DistanceMeasurementState,
    ) {
        automaticDistanceFeedback.reset()
        val applyOnSave = flashExposureView.waitingForDistance
        flashExposureView.updateConfiguration(configuration.copy(distanceMeters = null, manualDistanceRequired = true))
        val reason = when (distance.diagnosticReason) {
            "Fixed-focus lens" -> localized("当前镜头为固定焦点。", "The current lens has fixed focus.")
            "CaptureResult has no focus distance" -> localized("当前镜头未提供距离数据。", "The current lens does not report focus distance.")
            else -> localized("没有得到可用于闪光补偿的自动距离。", "No automatic distance usable for flash compensation was obtained.")
        }
        val message = reason + " " + localized(
            "已切换到手动距离。请输入闪光灯到主体的距离。",
            "Switched to manual distance. Enter the distance from the flash to the subject.",
        )
        showManualFlashDistance(null, message, applyOnSave)
    }

    private fun showManualFlashDistance(
        initialMeters: Double?,
        message: String? = null,
        applyOnSave: Boolean = false,
    ) {
        trackFlashFeedback(FlashSettingsDialog.showManualDistanceInput(context, state, initialMeters, message) { meters ->
            val current = state.appliedFlashConfiguration ?: flashExposureRepository.selected(state.iso)
            flashExposureView.updateConfiguration(current.withDistance(meters), applyOnSave)
        })
    }

    private fun trackFlashFeedback(dialog: AlertDialog) {
        flashFeedbackDialog = dialog
        dialog.setOnDismissListener {
            if (flashFeedbackDialog !== dialog) return@setOnDismissListener
            flashFeedbackDialog = null
            // Cancel/back after an active Auto measurement failed must not leave a phantom GN.
            if (state.appliedFlashConfiguration?.manualDistanceRequired == true) {
                flashExposureView.clearApplication()
            }
            requestFlashFeedback()
        }
    }

    internal interface Listener {
        fun onMeasureRequested()
        fun onOrientationToggle()
        fun onPreviewGeometryChanged(width: Int, height: Int)
        fun onControlsChanged(frameChanged: Boolean)
        fun onAutoModeChanged(active: Boolean) = Unit
        fun onAutoTransitionChanged(active:Boolean) = Unit
        fun onAutoRawRequested() = Unit
        fun onAutoResumeRequested() = Unit
        fun onClearOptionsChanged() = Unit
        fun onOriginalPreviewRequested(completion: (Bitmap?) -> Unit) { completion(null) }
        fun onAutomaticDistanceRequested()
        fun onAutomaticDistanceStopped()
        fun onMeterDistanceDisplayChanged() = Unit
        fun onSettingRejected(key: SettingKey, value: String)
        fun onCombinationSelectionModeChanged(mode: MeteringCombinationSelectionMode)
        fun onManualCombinationLooksNormal()
        fun onManualCombinationLooksAbnormal()
        fun onManualCombinationSelectionCancelled()
        fun onCalibrationOpened()
        fun onSafePreviewRequested()
        fun onCameraSelected(cameraId: String)
        fun onCameraNoteRequested(cameraId: String)
        fun onCameraAspectRequested(cameraId: String)
        fun onCameraVisibilityRequested(cameraId: String, hidden: Boolean)
        fun onCalibrationMeasureRequested(referenceEv100: Double)
        fun onCalibrationResetRequested()
        fun onCalibrationHistoryRestoreRequested(updatedAtEpochMs: Long)
        fun onExposurePreviewCalibrationStarted()
        fun onExposurePreviewCalibrationComparisonRequested(correctionEv: Double?)
        fun onExposurePreviewCalibrationSaveRequested(correctionEv: Double)
        fun onExposurePreviewCalibrationResetRequested()
        fun onExposurePreviewCalibrationCancelled()
        fun onVignettingCalibrationOpened()
        fun onVignettingCalibrationRequested()
        fun onVignettingCalibrationResetRequested()
        fun onVignettingHistoryRestoreRequested(createdAtEpochMs: Long)
        fun onZoneMeasureRequested(marker: ZoneMarker, target: ZoneMeteringTarget?): Boolean
        fun onZoneRemeasureHoldPrompt()
        fun onZoneRemeasureAllRequested(markerIds: List<Int>)
        fun onZoneTrackingActiveChanged(active: Boolean)
        fun onParameterGpsEnableRequested()
        fun onColorTemperatureEstimateRequested()
        fun onFilmNegativePreviewChanged(enabled: Boolean)
        fun onFilmNegativeSettingsChanged(settings: FilmNegativeSettings)
        fun onFilmNegativeCameraLockChanged(locked: Boolean)
        fun onFilmNegativeBaseSampleRequested()
        fun onFilmNegativeFrameRequested(mode: FilmNegativePickMode)
        fun onFilmNegativeFrozenSettingsAccepted(frame: FilmNegativeFrozenFrame, settings: FilmNegativeSettings, completion: (Boolean) -> Unit)
        fun onFilmNegativeRetryRequested()
        fun onFilmNegativeCameraSelected(cameraId: String)
        fun onParameterCaptureRequested(
            draftId: String,
            snapshot: ParameterMeterSnapshot,
            options: ParameterRecordOptions,
            previewPath: String,
            previewAspect: Float,
            zoom: Float,
            sensorCrop: NormalizedSensorViewport,
        )
    }

    val textureView = TextureView(context).apply {
        isOpaque = true
    }
    val instrumentView = InstrumentView(context, state)
    private val clearPreferences=ClearModePreferences(context)
    internal val autoSession = AutoMeterSession().apply {clearPreferences.restore(this)}
    internal val autoView = AutoMeterView(context, state, autoSession, clearPreferences)
    private var previewLimit: ExposurePreviewLimit? = null
    private val exposurePreviewLimitBanner = ExposurePreviewLimitBanner()

    fun setExposurePreviewLimit(limit: ExposurePreviewLimit?) {
        if (previewLimit == limit) return
        val newlyLimited = previewLimit == null && limit != null
        previewLimit = limit
        invalidate()
        if (newlyLimited && visibleExposurePreviewLimit() != null) {
            announceForAccessibility("${limit!!.title(state.menuLanguage)}. ${limit.detail(state.menuLanguage)}")
        }
    }

    internal fun visibleExposurePreviewLimit(): ExposurePreviewLimit? {
        if (isSettingsOpen || isInformationOpen || isCalibrationOpen || isExposurePreviewCalibrationOpen ||
            isVignettingCalibrationOpen || isCameraManagementOpen || isCombinationSelectionOpen || isToolsOpen ||
            isFilmSelectorOpen || isParameterEditorOpen || isParameterHistoryOpen || clearTransitionPrepared ||
            zoneTransitionFraction > 0f && zoneTransitionFraction < 1f) return null
        if (listOf(settingsView, informationView, calibrationView, exposurePreviewCalibrationView,
            vignettingCalibrationView, cameraManagementView, combinationSelectionView, toolsHost,
            filmSelectorView, parameterRecordEditorView, parameterHistoryView).any { it.visibility == View.VISIBLE }) return null
        val enabled = if (isAutoMode) autoSession.simulation else state.exposurePreviewMode == ExposurePreviewMode.ON
        return previewLimit.takeIf { enabled }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        visibleExposurePreviewLimit()?.let { limit ->
            exposurePreviewLimitBanner.draw(canvas,
                RectF(textureView.left.toFloat(), textureView.top.toFloat(), textureView.right.toFloat(), textureView.bottom.toFloat()),
                resources.displayMetrics.density, limit, state.menuLanguage)
        }
        drawModeGuide(canvas, instrumentView, instrumentView::drawModeGuide)
        drawModeGuide(canvas, zoneView, zoneView::drawModeGuide)
        drawModeGuide(canvas, autoView, autoView::drawModeGuide)
    }

    private inline fun drawModeGuide(canvas: Canvas, view: View, draw: (Canvas) -> Unit) {
        if (view.visibility != View.VISIBLE || view.alpha <= 0f) return
        val layer = canvas.save()
        canvas.translate(view.x, view.y)
        draw(canvas)
        canvas.restoreToCount(layer)
    }
    internal fun persistClearOptions() {clearPreferences.save(autoSession)}
    var isAutoMode = false
        private set
    val settingsView = SettingsView(context, state)
    val informationView = InformationView(context, state)
    val cameraManagementView = CameraManagementView(context, state)
    val calibrationView = CalibrationView(context, state)
    internal val exposurePreviewCalibrationView = ExposurePreviewCalibrationView(context, state)
    val vignettingCalibrationView = VignettingCalibrationView(context, state)
    internal val combinationSelectionView = CameraCombinationSelectionView(context, state)
    val zoneView = ZoneSystemView(context, state)
    val toolsView = ToolsView(context, state)
    internal val filmNegativeToolView = FilmNegativeToolView(context, state)
    private val filmLatitudeRepository = FilmLatitudeRepository(context)
    private val filmReciprocityRepository = FilmReciprocityRepository(context)
    private val flashExposureRepository = FlashExposureRepository(context)
    val depthOfFieldView = DepthOfFieldView(context, state)
    private val latitudeView = LatitudeView(context, state, filmLatitudeRepository)
    private val reciprocityView = ReciprocityView(
        context,
        state,
        filmLatitudeRepository,
        filmReciprocityRepository,
    )
    private val flashExposureView = FlashExposureView(context, state, flashExposureRepository)
    private val filmSelectorView = FilmSelectorView(
        context,
        state,
        filmLatitudeRepository,
        filmReciprocityRepository,
    )
    private val parameterIoDispatcher = ParameterRecordIoDispatcher(
        mainHandler = Handler(Looper.getMainLooper()),
    )
    private val parameterRecordRepository = ParameterRecordRepository(context)
    private val parameterCaptureGuard = ParameterCaptureGuard()
    private var activeCaptureToken = 0

    init {
        parameterRecordRepository.scheduleRecovery(parameterIoDispatcher)
    }
    private val parameterRecordToolView = ParameterRecordToolView(context, state, parameterRecordRepository)
    private val parameterRecordEditorView = ParameterRecordEditorView(context, state)
    private val parameterHistoryView = ParameterHistoryView(context, state, parameterRecordRepository, parameterIoDispatcher)
    private val colorTemperatureView = ColorTemperatureView(context, state)
    private val grayCardGuideView = GrayCardGuideView(context, state)
    private val angleMeteringDialView = AngleMeteringDialView(context, state)
    private val flashDistanceDialView = FlashDistanceDialView(context, state)
    private val recordCaptureSliderView = RecordCaptureSliderView(context, state)
    private val toolsHost = FrameLayout(context)
    private val zoneMarkerTracker: ZoneMarkerTracker = DeferredZoneMarkerTracker {
        trackerFactory.create(textureView, state) { id, x, y, trackingState ->
            zoneView.updateMarkerTracking(id, x, y, trackingState)
        }
    }
    var isSettingsOpen: Boolean = false
        private set
    var isInformationOpen: Boolean = false
        private set
    var isCalibrationOpen: Boolean = false
        private set
    var isExposurePreviewCalibrationOpen: Boolean = false
        private set
    var isVignettingCalibrationOpen: Boolean = false
        private set
    var isCameraManagementOpen: Boolean = false
        private set
    var isCombinationSelectionOpen: Boolean = false
        private set
    var isToolsOpen: Boolean = false
        private set
    var isFilmSelectorOpen: Boolean = false
        private set
    var isParameterEditorOpen: Boolean = false
        private set
    var isParameterHistoryOpen: Boolean = false
        private set
    private var activeToolId: ToolId? = null
    val isFilmNegativeOpen: Boolean get() = isToolsOpen && activeToolId == ToolId.FILM_NEGATIVE
    private var filmSelectionTarget = FilmSelectionTarget.LATITUDE
    var isZoneMode: Boolean = false
        private set(value) {
            field = value
            state.setZoneMeteringActive(value)
        }
    private var zoneTransitionFraction = 0f
    private var zoneAnimator: ValueAnimator? = null
    private var zoneTransitionPrepared = false
    private var distanceLayoutAnimator: ValueAnimator? = null
    internal var clearTransitionFraction=0f
        private set
    private var clearAnimator:ValueAnimator?=null
    private var clearTransitionPrepared=false
    val isClearTransitionInProgress:Boolean get()=clearTransitionPrepared
    private var clearTransitionLandscape=false
    private var clearTransitionLeftHanded=false
    private var clearAnimationTouchBlocked=false
    private var angleControlSuppressedForModeTransition = false
    private var angleControlFadeInAnimating = false
    private var angleControlFadeInRunnable: Runnable? = null
    private var lastLayoutLandscape: Boolean? = null
    private var zoneOrientationRestartPending = false
    private var cameraManagementOrigin = CameraManagementOrigin.SETTINGS
    private var settingsOpenedFromZone = false
    private var pendingActionAfterZoneExit: (() -> Unit)? = null
    private val previewHistogramSampler = object : Runnable {
        override fun run() {
            if (!isExposurePreviewCalibrationOpen) return
            if (textureView.isAvailable) {
                runCatching {
                    textureView.getBitmap(HISTOGRAM_SAMPLE_WIDTH, HISTOGRAM_SAMPLE_HEIGHT)
                }.getOrNull()?.let { bitmap ->
                    exposurePreviewCalibrationView.updateHistogram(bitmap)
                    bitmap.recycle()
                }
            }
            if (isExposurePreviewCalibrationOpen) {
                postDelayed(this, HISTOGRAM_SAMPLE_INTERVAL_MS)
            }
        }
    }
    @Volatile
    private var evaluativeViewport = EvaluativeMeteringViewport(1f, 1f, NormalizedSensorViewport.FULL)

    internal fun evaluativeMeteringViewport(): EvaluativeMeteringViewport {
        if (textureView.width <= 0 || textureView.height <= 0) return evaluativeViewport
        val aspect = textureView.width.toFloat() / textureView.height
        state.viewfinderAspect = aspect
        val rotation = textureView.display?.rotation ?: Surface.ROTATION_0
        val info = state.cameraInfo
        val transform = ScreenToSensorCoordinateTransform(
            CameraPreviewTransform.relativeRotationDegrees(info.sensorOrientationDegrees, rotation, info.lensFacing),
            CameraPreviewTransform.shouldMirrorPreview(info.lensFacing), info.previewSensorViewport)
        val source = state.sourcePreviewCrop(width > height)
        val crop = state.framingCrop(width > height)
        val original = ViewfinderGeometry.compose(source, crop)
        val visible = ViewfinderGeometry.compose(source, ViewfinderGeometry.project(NormalizedSensorViewport.FULL, 1f / state.previewZoom))
        return EvaluativeMeteringViewport(
            sensorFrameAspect = CameraPreviewTransform.screenAspectInSensorCoordinates(aspect, info.sensorOrientationDegrees, rotation, info.lensFacing),
            zoom = state.zoom,
            displayCrop = ViewfinderGeometry.project(crop, state.previewZoom),
            screenFrameAspect = aspect,
            displayRotation = rotation,
            sensorCrop = ViewfinderGeometry.sensorCrop(original, transform),
            previewZoom = state.previewZoom,
            previewSensorCrop = ViewfinderGeometry.sensorCrop(visible, transform),
            previewSensorViewport = ViewfinderGeometry.sensorCrop(source, transform),
            originalDisplayCrop = original,
        )
    }

    internal var listener: Listener? = null
        set(value) {
            field = value
            autoView.onExit = { closeAutoMode() }
            autoView.onExitDrag = {progress,released->handleClearDrag(progress,released,entering=false)}
            autoView.onControls = { changed -> if(changed) requestLayout(); value?.onControlsChanged(changed) }
            autoView.onOrientation = ::handleOrientationToggle
            autoView.onRaw = { value?.onAutoRawRequested() }
            autoView.onResumeMetering = { autoSession.unlock(resumeContinuous=autoSession.continuousMetering); value?.onAutoResumeRequested() }
            autoView.onOptionsChanged = {persistClearOptions();value?.onClearOptionsChanged()}
            instrumentView.listener = object : InstrumentView.Listener {
                override fun onAutoEntryRequested() { enterAutoMode() }
                override fun onAutoEntryDrag(progress:Float,released:Boolean) {handleClearDrag(progress,released,entering=true)}
                override fun onMeasureRequested() {
                    value?.onMeasureRequested()
                }

                override fun onOrientationToggle() {
                    handleOrientationToggle()
                }

                override fun onMoreRequested() {
                    showSettings()
                }

                override fun onToolsRequested() {
                    toggleTools()
                }

                override fun onZoneEntryDrag(progress: Float, released: Boolean) {
                    if (isToolsOpen) return
                    if (!released) {
                        prepareZoneTransition()
                        applyZoneTransition(progress)
                    } else {
                        animateZoneTransition(if (progress >= 0.45f) 1f else 0f)
                    }
                }

                override fun onControlsChanged(frameChanged: Boolean) {
                    if (frameChanged) requestLayout()
                    value?.onControlsChanged(frameChanged)
                }
            }
            settingsView.listener = object : SettingsView.Listener {
                private fun notifyCombinationSelection() {
                    val notify: () -> Unit = {
                        value?.onCombinationSelectionModeChanged(state.meteringCombinationSelectionMode)
                        Unit
                    }
                    if (settingsOpenedFromZone &&
                        state.meteringCombinationSelectionMode == MeteringCombinationSelectionMode.MANUAL
                    ) {
                        exitZoneForAction(notify)
                    } else {
                        notify()
                    }
                }

                override fun onCloseRequested() {
                    closeSettings()
                }

                override fun onSettingChanged(key: SettingKey) {
                    updateBackground()
                    if (key == SettingKey.THEME) {
                        calibrationView.applyTheme()
                        vignettingCalibrationView.applyTheme()
                    }
                    val frameChanged = key == SettingKey.HANDEDNESS ||
                        key == SettingKey.ZONE_MARKING_METHOD
                    if (frameChanged) requestLayout()
                    instrumentView.invalidate()
                    settingsView.invalidate()
                    value?.onControlsChanged(frameChanged)
                    if (key == SettingKey.COMBINATION_SELECTION) {
                        notifyCombinationSelection()
                    }
                }

                override fun onManualCombinationSelectionRequested() = notifyCombinationSelection()

                override fun onSettingRejected(key: SettingKey, rejectedValue: String) {
                    value?.onSettingRejected(key, rejectedValue)
                }

                override fun onActionRequested(key: SettingActionKey) {
                    if (settingsOpenedFromZone && key != SettingActionKey.SHOW_ABOUT) {
                        if (key == SettingActionKey.MANAGE_CAMERAS ||
                            key == SettingActionKey.MANAGE_OUTPUT_ASPECTS
                        ) {
                            // Camera selection and per-camera output geometry are safe while the
                            // Zone host remains active. Keeping the host alive also avoids an
                            // unnecessary resident-session switch through Normal mode.
                            showCameraManagement(CameraManagementOrigin.SETTINGS)
                            return
                        }
                        exitZoneForAction {
                            when (key) {
                                SettingActionKey.USE_SAFE_PREVIEW -> {
                                    value?.onSafePreviewRequested()
                                }
                                SettingActionKey.MANAGE_CAMERAS -> {
                                    showCameraManagement(CameraManagementOrigin.SETTINGS)
                                }
                                SettingActionKey.MANAGE_OUTPUT_ASPECTS -> {
                                    showCameraManagement(CameraManagementOrigin.SETTINGS)
                                }
                                SettingActionKey.START_METERING_CALIBRATION -> {
                                    showCalibration()
                                    value?.onCalibrationOpened()
                                }
                                SettingActionKey.START_EXPOSURE_PREVIEW_CALIBRATION -> {
                                    showExposurePreviewCalibration()
                                }
                                SettingActionKey.START_VIGNETTING_CALIBRATION -> {
                                    showVignettingCalibration()
                                    value?.onVignettingCalibrationOpened()
                                }
                                SettingActionKey.SHOW_MORE_SETTINGS -> Unit
                                else -> Unit
                            }
                        }
                        return
                    }
                    when (key) {
                        SettingActionKey.USE_SAFE_PREVIEW -> {
                            value?.onSafePreviewRequested()
                        }
                        SettingActionKey.MANAGE_CAMERAS -> {
                            showCameraManagement(CameraManagementOrigin.SETTINGS)
                        }
                        SettingActionKey.MANAGE_OUTPUT_ASPECTS -> {
                            showCameraManagement(CameraManagementOrigin.SETTINGS)
                        }
                        SettingActionKey.SHOW_ABOUT -> {
                            showInformation(InformationView.Page.ABOUT)
                        }
                        SettingActionKey.START_METERING_CALIBRATION -> {
                            showCalibration()
                            value?.onCalibrationOpened()
                        }
                        SettingActionKey.START_EXPOSURE_PREVIEW_CALIBRATION -> {
                            showExposurePreviewCalibration()
                        }
                        SettingActionKey.START_VIGNETTING_CALIBRATION -> {
                            showVignettingCalibration()
                            value?.onVignettingCalibrationOpened()
                        }
                        SettingActionKey.SHOW_MORE_SETTINGS -> Unit
                    }
                }
            }
            combinationSelectionView.listener =
                object : CameraCombinationSelectionView.Listener {
                    override fun onCombinationLooksNormal() {
                        value?.onManualCombinationLooksNormal()
                    }

                    override fun onCombinationLooksAbnormal() {
                        value?.onManualCombinationLooksAbnormal()
                    }

                    override fun onCombinationSelectionCancelled() {
                        value?.onManualCombinationSelectionCancelled()
                    }
                }
            informationView.listener = object : InformationView.Listener {
                override fun onCloseRequested() {
                    closeInformation()
                }
            }
            calibrationView.listener = object : CalibrationView.Listener {
                override fun onExitRequested() {
                    closeCalibration()
                }

                override fun onCameraRequested() {
                    showCameraManagement(CameraManagementOrigin.CALIBRATION)
                }

                override fun onResetRequested() {
                    value?.onCalibrationResetRequested()
                }

                override fun onHistoryRestoreRequested(updatedAtEpochMs: Long) {
                    value?.onCalibrationHistoryRestoreRequested(updatedAtEpochMs)
                }

                override fun onMeasureRequested(referenceEv100: Double) {
                    value?.onCalibrationMeasureRequested(referenceEv100)
                }
            }
            exposurePreviewCalibrationView.listener =
                object : ExposurePreviewCalibrationView.Listener {
                    override fun onExitRequested() {
                        closeExposurePreviewCalibration()
                    }

                    override fun onCameraRequested() {
                        value?.onExposurePreviewCalibrationCancelled()
                        showCameraManagement(CameraManagementOrigin.PREVIEW_CALIBRATION)
                    }

                    override fun onStarted() {
                        value?.onExposurePreviewCalibrationStarted()
                    }

                    override fun onAdjustmentRequested(correctionEv: Double) {
                        value?.onExposurePreviewCalibrationComparisonRequested(correctionEv)
                    }

                    override fun onSaveRequested(correctionEv: Double) {
                        value?.onExposurePreviewCalibrationSaveRequested(correctionEv)
                    }

                    override fun onResetRequested() {
                        value?.onExposurePreviewCalibrationResetRequested()
                    }

                    override fun onCancelled() {
                        value?.onExposurePreviewCalibrationCancelled()
                    }
                }
            vignettingCalibrationView.listener = object : VignettingCalibrationView.Listener {
                override fun onExitRequested() {
                    closeVignettingCalibration()
                }

                override fun onCameraRequested() {
                    showCameraManagement(CameraManagementOrigin.VIGNETTING)
                }

                override fun onResetRequested() {
                    value?.onVignettingCalibrationResetRequested()
                }

                override fun onHistoryRestoreRequested(createdAtEpochMs: Long) {
                    value?.onVignettingHistoryRestoreRequested(createdAtEpochMs)
                }

                override fun onCalibrationRequested() {
                    value?.onVignettingCalibrationRequested()
                }
            }
            cameraManagementView.listener = object : CameraManagementView.Listener {
                override fun onCloseRequested() {
                    closeCameraManagement()
                }

                override fun onCameraSelected(cameraId: String) {
                    value?.onCameraSelected(cameraId)
                    cameraManagementView.invalidate()
                    if (cameraManagementOrigin != CameraManagementOrigin.SETTINGS) {
                        closeCameraManagement()
                    }
                }

                override fun onCameraNoteRequested(cameraId: String) {
                    value?.onCameraNoteRequested(cameraId)
                }

                override fun onCameraAspectRequested(cameraId: String) {
                    value?.onCameraAspectRequested(cameraId)
                }

                override fun onCameraVisibilityRequested(cameraId: String, hidden: Boolean) {
                    value?.onCameraVisibilityRequested(cameraId, hidden)
                }
            }
            zoneView.listener = object : ZoneSystemView.Listener {
                override fun onExitDrag(progress: Float, released: Boolean) {
                    if (isToolsOpen) return
                    if (!released) {
                        applyZoneTransition(1f - progress)
                    } else {
                        animateZoneTransition(if (progress >= 0.55f) 0f else 1f)
                    }
                }

                override fun onMarkRequested(marker: ZoneMarker) {
                    val target = if (state.zoneMarkingMethod == ZoneMarkingMethod.TOUCH) {
                        zoneMeteringTarget(marker)
                    } else {
                        null
                    }
                    val accepted = value?.onZoneMeasureRequested(marker, target) ?: false
                    if (!accepted) {
                        // The capture was refused after the point was created. Roll back the new
                        // marker, its tracker entry and the pending id so the next point can start.
                        zoneView.failMeasurement()
                        zoneMarkerTracker.removeMarker(marker.id)
                        zoneView.invalidate()
                        return
                    }
                    zoneMarkerTracker.addMarker(
                        marker.id,
                        marker.normalizedX,
                        marker.normalizedY,
                    )
                    suspendZoneVisualTrackingForMetering()
                }

                override fun onRemeasureAllRequested(markerIds: List<Int>) {
                    value?.onZoneRemeasureAllRequested(markerIds)
                }

                override fun onRemeasureHoldPrompt() {
                    value?.onZoneRemeasureHoldPrompt()
                }

                override fun onMarkerRemoved(markerId: Int) {
                    zoneMarkerTracker.removeMarker(markerId)
                    value?.onControlsChanged(false)
                }

                override fun onMarkersCleared(markerIds: List<Int>) {
                    zoneMarkerTracker.clearMarkers()
                    value?.onControlsChanged(false)
                }

                override fun onOrientationToggle() {
                    handleOrientationToggle()
                }

                override fun onPreviewMappingChanged() {
                    zoneView.session.markers.forEach { marker ->
                        zoneMarkerTracker.resetMarker(
                            marker.id,
                            marker.normalizedX,
                            marker.normalizedY,
                        )
                    }
                }

                override fun onZoomMappingChanged(zoom: Float) {
                    if (isZoneMode) zoneMarkerTracker.setDisplayZoom(zoom)
                }

                override fun onControlsChanged(frameChanged: Boolean) {
                    if (frameChanged) requestLayout()
                    value?.onControlsChanged(frameChanged)
                }

                override fun onSettingsRequested() {
                    showSettingsFromZone()
                }

                override fun onToolsRequested() {
                    toggleTools()
                }
            }
        }

    init {
        updateBackground()
        addView(textureView)
        addView(instrumentView)
        autoView.visibility = View.GONE
        addView(autoView)
        settingsView.visibility = View.GONE
        addView(settingsView)
        informationView.visibility = View.GONE
        addView(informationView)
        cameraManagementView.visibility = View.GONE
        addView(cameraManagementView)
        calibrationView.visibility = View.GONE
        addView(calibrationView)
        exposurePreviewCalibrationView.visibility = View.GONE
        addView(exposurePreviewCalibrationView)
        vignettingCalibrationView.visibility = View.GONE
        addView(vignettingCalibrationView)
        zoneView.visibility = View.GONE
        addView(zoneView)
        addView(grayCardGuideView)
        toolsHost.visibility = View.GONE
        toolsHost.addView(
            toolsView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        depthOfFieldView.visibility = View.GONE
        toolsHost.addView(
            depthOfFieldView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        latitudeView.visibility = View.GONE
        toolsHost.addView(
            latitudeView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        reciprocityView.visibility = View.GONE
        toolsHost.addView(
            reciprocityView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        flashExposureView.visibility = View.GONE
        toolsHost.addView(
            flashExposureView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        parameterRecordToolView.visibility = View.GONE
        toolsHost.addView(
            parameterRecordToolView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        colorTemperatureView.visibility = View.GONE
        toolsHost.addView(
            colorTemperatureView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        addView(toolsHost)
        filmNegativeToolView.visibility = View.GONE
        addView(filmNegativeToolView)
        angleMeteringDialView.visibility = View.GONE
        addView(angleMeteringDialView)
        flashDistanceDialView.visibility = View.GONE
        addView(flashDistanceDialView)
        recordCaptureSliderView.visibility = View.GONE
        addView(recordCaptureSliderView)
        parameterRecordEditorView.visibility = View.GONE
        addView(parameterRecordEditorView)
        filmSelectorView.visibility = View.GONE
        addView(filmSelectorView)
        parameterHistoryView.visibility = View.GONE
        addView(parameterHistoryView)
        combinationSelectionView.visibility = View.GONE
        addView(combinationSelectionView)
        zoneView.setAppliedLatitude(filmLatitudeRepository.loadApplied()?.range)
        restoreMeterCorrections()
        zoneView.flashExposureProvider = { state.flashExposure(zoneFlashMeterInput()) }
        autoView.flashExposureProvider = { state.flashExposure(clearFlashMeterInput()) }
        autoView.onFlashExposureRequested = {
            if (!isToolsOpen) {
                showTools()
                if (isToolsOpen) showFlashExposure()
            }
        }
        flashExposureView.appliedMeterIsoProvider = { activeFlashMeterInput().iso }
        flashExposureView.previewAdjustmentProvider = { configuration ->
            val input = activeFlashMeterInput()
            val previewInput = if (state.appliedFlashConfiguration == null && !flashExposureView.waitingForDistance) {
                input.copy(iso = configuration.iso)
            } else {
                input
            }
            previewInput.adjustment(configuration, state.distanceMeasurementState)
        }
        angleMeteringDialView.onAngleChanged = {
            instrumentView.invalidate()
            zoneView.invalidate()
        }
        angleMeteringDialView.onExpandedChanged = { expanded ->
            if (expanded) {
                flashDistanceDialView.collapse()
                flashDistanceDialView.visibility = View.INVISIBLE
                angleMeteringDialView.bringToFront()
            } else {
                post { updateAngleMeteringControl() }
            }
        }
        flashDistanceDialView.onDistanceChanged = { distance ->
            onDistanceSelectionChanged(distance == null)
            val base = state.appliedFlashConfiguration ?: flashExposureRepository.selected(state.iso)
            flashExposureView.updateConfiguration(base.withDistance(distance))
            updateFlashPresentation()
        }
        flashDistanceDialView.onExpandedChanged = { expanded ->
            if (expanded) {
                angleMeteringDialView.collapse()
                angleMeteringDialView.visibility = View.INVISIBLE
                flashDistanceDialView.bringToFront()
            } else {
                post { updateAngleMeteringControl() }
            }
        }
        toolsView.listener = object : ToolsView.Listener {
            override fun onCloseRequested() {
                closeTools()
            }

            override fun onToolRequested(spec: ToolSpec) {
                when (spec.id) {
                    ToolId.DEPTH_OF_FIELD -> showDepthOfField()
                    ToolId.LATITUDE -> showLatitude()
                    ToolId.RECIPROCITY -> showReciprocity()
                    ToolId.FLASH_INDEX -> showFlashExposure()
                    ToolId.PARAMETER_LOG -> showParameterRecord()
                    ToolId.COLOR_TEMPERATURE -> showColorTemperature()
                    ToolId.FILM_NEGATIVE -> showFilmNegative()
                    else -> Log.i("lightstop", "Tool requested: ${spec.id}")
                }
            }
        }
        depthOfFieldView.listener = object : DepthOfFieldView.Listener {
            override fun onMeterDistanceDisplayChanged(previouslyEnabled: Boolean) {
                val start = state.distanceDisplayProgressOverride ?: if (previouslyEnabled) 1f else 0f
                state.distanceDisplayProgressOverride = start
                animateDistanceLayout()
                listener?.onMeterDistanceDisplayChanged()
            }

            override fun onBackToToolsRequested() {
                activeToolId = null
                depthOfFieldView.visibility = View.GONE
                toolsView.visibility = View.VISIBLE
                toolsView.bringToFront()
            }

            override fun onCloseRequested() {
                closeTools()
            }

            override fun onAutomaticDistanceSampleRequested() {
                listener?.onAutomaticDistanceRequested()
            }

            override fun onAutomaticDistanceStopped() {
                if (!state.showDistanceOnMeter && state.appliedFlashConfiguration?.isAutoDistance != true) {
                    listener?.onAutomaticDistanceStopped()
                }
            }
        }
        latitudeView.listener = object : LatitudeView.Listener {
            override fun onBackToToolsRequested() {
                activeToolId = null
                latitudeView.visibility = View.GONE
                toolsView.visibility = View.VISIBLE
                toolsView.bringToFront()
            }

            override fun onCloseRequested() {
                closeTools()
            }

            override fun onFilmSelectionRequested() {
                showFilmSelector(FilmSelectionTarget.LATITUDE)
            }

            override fun onAppliedLatitudeChanged(value: AppliedFilmLatitude?) {
                zoneView.setAppliedLatitude(value?.range)
            }
        }
        reciprocityView.listener = object : ReciprocityView.Listener {
            override fun onBackToToolsRequested() {
                activeToolId = null
                reciprocityView.visibility = View.GONE
                toolsView.visibility = View.VISIBLE
                toolsView.bringToFront()
            }

            override fun onCloseRequested() {
                closeTools()
            }

            override fun onFilmSelectionRequested() {
                showFilmSelector(FilmSelectionTarget.RECIPROCITY)
            }

            override fun onAppliedReciprocityChanged(method: ReciprocityMethod?) {
                if (method != null && (state.appliedFlashConfiguration != null || flashExposureView.waitingForDistance)) {
                    flashExposureView.clearApplication()
                    Toast.makeText(context, localized("已关闭闪光补偿", "Flash compensation turned off"), Toast.LENGTH_SHORT).show()
                }
                instrumentView.setAppliedReciprocity(method)
                zoneView.setAppliedReciprocity(method)
            }
        }
        flashExposureView.listener = object : FlashExposureView.Listener {
            override fun onDistanceSelectionChanged(automatic: Boolean) {
                this@MeterLayout.onDistanceSelectionChanged(automatic)
            }
            override fun onBackToToolsRequested() {
                if (isAutoMode) {
                    closeTools()
                    return
                }
                activeToolId = null
                flashExposureView.visibility = View.GONE
                onFlashToolHidden()
                toolsView.visibility = View.VISIBLE
                toolsView.bringToFront()
            }

            override fun onCloseRequested() {
                closeTools()
            }

            override fun onSettingsRequested(configuration: FlashConfiguration) {
                FlashSettingsDialog.show(context, state, configuration) { updated ->
                    flashExposureView.updateConfiguration(updated)
                    updateFlashPresentation()
                }
            }

            override fun onGuideNumberRequested(configuration: FlashConfiguration) {
                FlashSettingsDialog.showGuideNumberInput(context, state, configuration) { guideNumber ->
                    flashExposureView.updateConfiguration(
                        configuration.copy(guideNumber = guideNumber),
                    )
                    updateFlashPresentation()
                }
            }

            override fun onMeteringIsoRequested(configuration: FlashConfiguration) {
                FlashSettingsDialog.showMeteringIsoInput(context, state, configuration) { iso ->
                    flashExposureView.updateConfiguration(configuration.copy(iso = iso))
                    updateFlashPresentation()
                }
            }

            override fun onManualDistanceRequested(configuration: FlashConfiguration, applyOnSave: Boolean) {
                showManualFlashDistance(configuration.distanceMeters, applyOnSave = applyOnSave)
            }

            override fun canApplyFlash(configuration: FlashConfiguration) = canApplyFlashToMeter(configuration)

            override fun onAppliedFlashChanged(configuration: FlashConfiguration?) {
                if (configuration != null && filmReciprocityRepository.appliedFilmId() != null) {
                    reciprocityView.clearApplication()
                    Toast.makeText(context, localized("已关闭倒易率补偿", "Reciprocity correction turned off"), Toast.LENGTH_SHORT).show()
                }
                if (state.appliedFlashConfiguration == null || configuration == null) {
                    reportedFlashFailure = null
                    flashMeteringError = null
                }
                state.setAppliedFlashConfiguration(configuration)
                if (isFlashAutomaticDistanceEnabled()) {
                    listener?.onAutomaticDistanceRequested()
                } else if (!depthOfFieldView.isAutomaticDistanceEnabled()) {
                    listener?.onAutomaticDistanceStopped()
                }
                updateFlashPresentation()
                listener?.onControlsChanged(false)
            }
        }
        parameterRecordToolView.listener = object : ParameterRecordToolView.Listener {
            override fun onBackToToolsRequested() {
                activeToolId = null
                parameterRecordToolView.visibility = View.GONE
                toolsView.visibility = View.VISIBLE
                toolsView.bringToFront()
            }

            override fun onCloseRequested() {
                closeTools()
            }

            override fun onHistoryRequested() {
                showParameterHistory()
            }

            override fun onRecordingStateChanged(recording: Boolean) {
                setRecordSliderVisible(recording)
                if (recording && isToolsOpen) closeTools()
            }

            override fun onGpsEnableRequested() {
                listener?.onParameterGpsEnableRequested()
            }
        }
        colorTemperatureView.listener = object : ColorTemperatureView.Listener {
            override fun onBackToToolsRequested() {
                activeToolId = null
                colorTemperatureView.visibility = View.GONE
                grayCardGuideView.setGuide(RectF(), false)
                toolsView.visibility = View.VISIBLE
                toolsView.bringToFront()
            }

            override fun onCloseRequested() {
                closeTools()
            }

            override fun onEstimateRequested() {
                listener?.onColorTemperatureEstimateRequested()
                    ?: colorTemperatureView.showError(
                        if (state.menuLanguage == MenuLanguage.ENGLISH) {
                            "Camera is not ready"
                        } else {
                            "相机尚未就绪"
                        },
                    )
            }
        }
        filmNegativeToolView.listener = object : FilmNegativeToolView.Listener {
            override fun onBackToToolsRequested() = leaveFilmNegative(backToTools = true)
            override fun onCloseRequested() { closeTools() }
            override fun onSettingsChanged(settings: FilmNegativeSettings) {
                listener?.onFilmNegativeSettingsChanged(settings)
            }
            override fun onCameraLockChanged(locked: Boolean) {
                listener?.onFilmNegativeCameraLockChanged(locked)
            }
            override fun onSampleBaseRequested() { listener?.onFilmNegativeBaseSampleRequested() }
            override fun onFrameRequested(mode: FilmNegativePickMode) { listener?.onFilmNegativeFrameRequested(mode) }
            override fun onFrozenSettingsAccepted(frame: FilmNegativeFrozenFrame, settings: FilmNegativeSettings, completion: (Boolean) -> Unit) {
                listener?.onFilmNegativeFrozenSettingsAccepted(frame, settings, completion)
            }
            override fun onRetryRequested() {
                filmNegativeToolView.setCameraLocked(false)
                listener?.onFilmNegativeRetryRequested()
            }
            override fun onCameraSelected(cameraId: String) { listener?.onFilmNegativeCameraSelected(cameraId) }
        }
        parameterRecordEditorView.listener = object : ParameterRecordEditorView.Listener {
            override fun onCancelRequested(draft: ParameterCaptureDraft) {
                if (!parameterCaptureGuard.cancel(activeCaptureToken, draft.id)) return
                closeParameterEditor(resetCapture = true)
                // Discard only touches pending files; it must not block the main thread.
                parameterIoDispatcher.execute { parameterRecordRepository.discard(draft) }
            }

            override fun onFilmSelectionRequested() {
                showFilmSelector(FilmSelectionTarget.PARAMETER_RECORD)
            }

            override fun onSaveRequested(draft: ParameterCaptureDraft) {
                val token = activeCaptureToken
                if (!parameterCaptureGuard.beginSave(token, draft.id)) return
                parameterRecordEditorView.setSaving(true)
                val accepted = parameterIoDispatcher.submit(
                    background = { runCatching { parameterRecordRepository.save(draft) } },
                    onMain = { result ->
                        result.onSuccess {
                            if (parameterCaptureGuard.complete(token, draft.id)) {
                                parameterRecordEditorView.setSaving(false)
                                closeParameterEditor(resetCapture = true)
                            }
                        }.onFailure {
                            if (!parameterCaptureGuard.finishSave(token, draft.id)) return@onFailure
                            parameterRecordEditorView.setSaving(false)
                            Log.e("lightstop", "Unable to save parameter record", it)
                            Toast.makeText(
                                context,
                                if (state.menuLanguage == MenuLanguage.ENGLISH) {
                                    "Unable to save this record. Check available storage."
                                } else {
                                    "无法保存本条记录，请检查可用存储空间"
                                },
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    },
                )
                if (!accepted && parameterCaptureGuard.finishSave(token, draft.id)) {
                    parameterRecordEditorView.setSaving(false)
                    Toast.makeText(context, localized("保存任务未能启动", "Unable to start saving"), Toast.LENGTH_LONG).show()
                }
            }
        }
        parameterHistoryView.listener = object : ParameterHistoryView.Listener {
            override fun onCloseRequested() {
                closeParameterHistory()
            }

            override fun onRepositoryChanged() {
                if (parameterRecordRepository.activeCategoryId == null) {
                    parameterRecordToolView.stopRecording()
                }
                parameterRecordToolView.invalidate()
            }
        }
        recordCaptureSliderView.onCaptureRequested = {
            if (parameterRecordRepository.needsPrivacyNotice) {
                showParameterCapturePrivacyNotice()
            } else {
                startParameterCapture()
            }
        }
        filmSelectorView.listener = object : FilmSelectorView.Listener {
            override fun onCloseRequested() {
                closeFilmSelector()
            }

            override fun onFilmSelected(profile: FilmLatitudeProfile) {
                when (filmSelectionTarget) {
                    FilmSelectionTarget.LATITUDE -> latitudeView.selectFilm(profile)
                    FilmSelectionTarget.RECIPROCITY -> reciprocityView.selectFilm(profile)
                    FilmSelectionTarget.PARAMETER_RECORD -> parameterRecordEditorView.selectFilm(profile)
                }
                closeFilmSelector()
            }

            override fun onFilmRangeReset(profile: FilmLatitudeProfile) {
                if (filmSelectionTarget == FilmSelectionTarget.LATITUDE) {
                    latitudeView.onFilmRangeReset(profile)
                }
            }

            override fun onFilmReciprocityChanged(profile: FilmLatitudeProfile) {
                if (filmSelectionTarget == FilmSelectionTarget.RECIPROCITY) {
                    reciprocityView.onFilmReciprocityChanged(profile)
                }
            }
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(width, height)
        instrumentView.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        autoView.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
        settingsView.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        informationView.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        cameraManagementView.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        calibrationView.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        exposurePreviewCalibrationView.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        vignettingCalibrationView.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        zoneView.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        grayCardGuideView.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        filmSelectorView.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        recordCaptureSliderView.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        angleMeteringDialView.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        flashDistanceDialView.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        parameterHistoryView.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        combinationSelectionView.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        val toolsRect = toolsPanelRect(width, height)
        filmNegativeToolView.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        toolsHost.measure(
            MeasureSpec.makeMeasureSpec(toolsRect.width().roundToInt().coerceAtLeast(0), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(toolsRect.height().roundToInt().coerceAtLeast(0), MeasureSpec.EXACTLY),
        )
        parameterRecordEditorView.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        val geometry = LayoutGeometry.calculate(
            width,
            height,
            resources.displayMetrics.density,
            state.isLeftHanded,
            state.distanceDisplayProgress,
            state.distanceBesideTools,
        )
        val cameraFrame = if (isCombinationSelectionOpen || isFilmNegativeOpen) {
            RectF(0f, 0f, width.toFloat(), height.toFloat())
        } else if (isVignettingCalibrationOpen) {
            vignettingCalibrationView.calculatePreviewFrame(width, height)
        } else if (isExposurePreviewCalibrationOpen) {
            exposurePreviewCalibrationView.calculatePreviewFrame(width, height)
        } else if (isCalibrationOpen) {
            calibrationView.calculatePreviewFrame(width, height)
        } else if (clearTransitionPrepared) {
            lerpRect(geometry.cameraFrame,autoView.previewFrame(width,height),clearTransitionFraction)
        } else if (isAutoMode) {
            autoView.previewFrame(width, height)
        } else if (zoneTransitionFraction > 0f || isZoneMode) {
            lerpRect(
                geometry.cameraFrame,
                zoneView.calculatePreviewFrame(width, height),
                zoneTransitionFraction,
            )
        } else {
            geometry.cameraFrame
        }
        val textureFrame = when {
            isFilmNegativeOpen || isCombinationSelectionOpen || isVignettingCalibrationOpen ||
                isExposurePreviewCalibrationOpen || isCalibrationOpen ->
                previewTextureFrame(
                    cameraFrame = cameraFrame,
                    width = width,
                    height = height,
                    showFullPreview = isVignettingCalibrationOpen,
                )
            else -> RectF(cameraFrame)
        }
        textureView.measure(
            MeasureSpec.makeMeasureSpec(textureFrame.width().toInt(), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(textureFrame.height().toInt(), MeasureSpec.EXACTLY),
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val width = right - left
        val height = bottom - top
        val layoutLandscape = width > height
        if(clearTransitionPrepared&&(clearTransitionLandscape!=layoutLandscape||clearTransitionLeftHanded!=state.isLeftHanded))cancelClearModeTransition()
        val previousLayoutLandscape = lastLayoutLandscape
        val displayOrientationChanged = previousLayoutLandscape?.let {
            it != layoutLandscape
        } == true
        lastLayoutLandscape = layoutLandscape
        if (isZoneMode && zoneOrientationRestartPending && displayOrientationChanged) {
            // The camera did not move; only Android's app coordinate axes rotated. Counter that
            // one-time display rotation before laying out and restarting the tracker.
            zoneView.remapMarkersForLayoutOrientation(
                fromLandscape = previousLayoutLandscape,
                toLandscape = layoutLandscape,
            )
        }
        val geometry = LayoutGeometry.calculate(
            width,
            height,
            resources.displayMetrics.density,
            state.isLeftHanded,
            state.distanceDisplayProgress,
            state.distanceBesideTools,
        )
        val cameraFrame = if (isCombinationSelectionOpen || isFilmNegativeOpen) {
            RectF(0f, 0f, width.toFloat(), height.toFloat())
        } else if (isVignettingCalibrationOpen) {
            vignettingCalibrationView.calculatePreviewFrame(width, height)
        } else if (isExposurePreviewCalibrationOpen) {
            exposurePreviewCalibrationView.calculatePreviewFrame(width, height)
        } else if (isCalibrationOpen) {
            calibrationView.calculatePreviewFrame(width, height)
        } else if (clearTransitionPrepared) {
            lerpRect(geometry.cameraFrame,autoView.previewFrame(width,height),clearTransitionFraction)
        } else if (isAutoMode) {
            autoView.previewFrame(width, height)
        } else if (zoneTransitionFraction > 0f || isZoneMode) {
            lerpRect(
                geometry.cameraFrame,
                zoneView.calculatePreviewFrame(width, height),
                zoneTransitionFraction,
            )
        } else {
            geometry.cameraFrame
        }
        val textureFrame = when {
            isFilmNegativeOpen || isCombinationSelectionOpen || isVignettingCalibrationOpen ||
                isExposurePreviewCalibrationOpen || isCalibrationOpen ->
                previewTextureFrame(
                    cameraFrame = cameraFrame,
                    width = width,
                    height = height,
                    showFullPreview = isVignettingCalibrationOpen,
                )
            else -> RectF(cameraFrame)
        }
        textureView.layout(
            textureFrame.left.toInt(),
            textureFrame.top.toInt(),
            textureFrame.right.toInt(),
            textureFrame.bottom.toInt(),
        )
        state.viewfinderAspect = textureFrame.width() / textureFrame.height().coerceAtLeast(1f)
        val sourceCrop = state.sourcePreviewCrop(width > height)
        zoneMarkerTracker.setVisibleViewport(sourceCrop.left, sourceCrop.top, sourceCrop.right, sourceCrop.bottom)
        evaluativeViewport = EvaluativeMeteringViewport(
            sensorFrameAspect = CameraPreviewTransform.screenAspectInSensorCoordinates(
                cameraFrame.width() / cameraFrame.height(), state.cameraInfo.sensorOrientationDegrees,
                textureView.display?.rotation ?: android.view.Surface.ROTATION_0, state.cameraInfo.lensFacing,
            ),
            zoom = state.zoom,
            displayCrop = NormalizedSensorViewport(
                ((cameraFrame.left - textureFrame.left) / textureFrame.width()).coerceIn(0f, 1f),
                ((cameraFrame.top - textureFrame.top) / textureFrame.height()).coerceIn(0f, 1f),
                ((cameraFrame.right - textureFrame.left) / textureFrame.width()).coerceIn(0f, 1f),
                ((cameraFrame.bottom - textureFrame.top) / textureFrame.height()).coerceIn(0f, 1f),
            ),
            screenFrameAspect = cameraFrame.width() / cameraFrame.height(),
            displayRotation = textureView.display?.rotation ?: android.view.Surface.ROTATION_0,
        )
        instrumentView.layout(0, 0, width, height)
        autoView.layout(0, 0, width, height)
        settingsView.layout(0, 0, width, height)
        informationView.layout(0, 0, width, height)
        cameraManagementView.layout(0, 0, width, height)
        calibrationView.layout(0, 0, width, height)
        exposurePreviewCalibrationView.layout(0, 0, width, height)
        vignettingCalibrationView.layout(0, 0, width, height)
        zoneView.layout(0, 0, width, height)
        grayCardGuideView.layout(0, 0, width, height)
        grayCardGuideView.setGuide(
            cameraFrame,
            isToolsOpen && activeToolId == ToolId.COLOR_TEMPERATURE,
        )
        layoutToolsPanel()
        filmNegativeToolView.layout(0, 0, width, height)
        angleMeteringDialView.layout(0, 0, width, height)
        flashDistanceDialView.layout(0, 0, width, height)
        recordCaptureSliderView.layout(0, 0, width, height)
        parameterRecordEditorView.layout(
            0, 0, width, height,
        )
        filmSelectorView.layout(0, 0, width, height)
        parameterHistoryView.layout(0, 0, width, height)
        combinationSelectionView.layout(0, 0, width, height)
        updateAngleMeteringControl()
        updateRecordSliderAnchor()
        // A format change can resize this child while the ViewGroup's own bounds stay the
        // same, so `changed` is not a reliable signal. Publish geometry after every layout.
        post {
            listener?.onPreviewGeometryChanged(textureView.width, textureView.height)
            if (isZoneMode && displayOrientationChanged && zoneOrientationRestartPending) {
                // CameraController applies TextureView's new preview matrix in another UI task.
                // Queue behind that task so tracking never observes new layout dimensions with
                // the old camera matrix. Marker coordinates remain frozen until then.
                post {
                    if (isZoneMode && zoneOrientationRestartPending) {
                        zoneOrientationRestartPending = false
                        zoneMarkerTracker.start(zoneView.session.markers)
                    }
                }
            }
        }
    }

    /**
     * Both Normal and Zone own an orientation button. Route them through one entry point so the
     * Zone-specific transition guard cannot accidentally be applied only to the hidden Normal UI.
     */
    private fun handleOrientationToggle() {
        // Freeze before Android changes Display.rotation. Otherwise an in-flight old frame can be
        // projected with the new layout and publish a false 90-degree camera movement.
        if (isZoneMode) {
            zoneOrientationRestartPending = true
            zoneMarkerTracker.stop()
        }
        listener?.onOrientationToggle()
    }

    fun setSurfaceTextureListener(listener: TextureView.SurfaceTextureListener) {
        textureView.surfaceTextureListener = listener
    }

    fun currentSurfaceTexture(): SurfaceTexture? = textureView.surfaceTexture

    internal fun beginFilmNegativeCameraSwitch(cameraId: String) {
        val snapshot = if (textureView.isAvailable && textureView.width > 0 && textureView.height > 0) {
            val scale = min(1f, 384f / max(textureView.width, textureView.height))
            runCatching { textureView.getBitmap((textureView.width * scale).roundToInt().coerceAtLeast(1),
                (textureView.height * scale).roundToInt().coerceAtLeast(1)) }.getOrNull()
        } else null
        filmNegativeToolView.beginCameraSwitch(snapshot,
            RectF(textureView.left.toFloat(), textureView.top.toFloat(),
                textureView.right.toFloat(), textureView.bottom.toFloat()), cameraId)
    }

    fun refresh(frameChanged: Boolean = false) {
        autoView.invalidate()
        if (frameChanged) {
            zoneView.refreshGeometry()
            requestLayout()
        }
        updateBackground()
        instrumentView.invalidate()
        settingsView.invalidate()
        informationView.invalidate()
        cameraManagementView.invalidate()
        calibrationView.invalidate()
        exposurePreviewCalibrationView.invalidate()
        vignettingCalibrationView.invalidate()
        zoneView.invalidate()
        toolsView.invalidate()
        depthOfFieldView.updateAutomaticDistance(state.distanceMeasurementState)
        depthOfFieldView.invalidate()
        latitudeView.invalidate()
        reciprocityView.invalidate()
        flashExposureView.invalidate()
        parameterRecordToolView.resumePage()
        colorTemperatureView.updateRawSupport(state.cameraInfo.rawAvailable)
        parameterRecordEditorView.invalidate()
        parameterHistoryView.invalidate()
        recordCaptureSliderView.invalidate()
        updateAngleMeteringControl()
        filmSelectorView.applyTheme()
        filmNegativeToolView.applyTheme()
        requestFlashFeedback()
    }

    fun showSettings() {
        if (isSettingsOpen || isCalibrationOpen || isExposurePreviewCalibrationOpen ||
            isVignettingCalibrationOpen ||
            isCameraManagementOpen || isCombinationSelectionOpen ||
            isZoneMode || zoneTransitionFraction > 0f
        ) return
        settingsOpenedFromZone = false
        openSettingsPage()
    }

    /** Opens Settings from the Zone overlay; calibration actions then exit Zone first. */
    fun showSettingsFromZone() {
        if (isSettingsOpen || isCalibrationOpen || isExposurePreviewCalibrationOpen ||
            isVignettingCalibrationOpen ||
            isCameraManagementOpen ||
            !isZoneMode || zoneTransitionFraction < 1f
        ) return
        Log.i("lightstop", "Settings opened from Zone overlay")
        settingsOpenedFromZone = true
        openSettingsPage()
    }

    private fun openSettingsPage() {
        isSettingsOpen = true
        angleMeteringDialView.collapse()
        updateAngleMeteringControl()
        settingsView.animate().cancel()
        settingsView.visibility = View.VISIBLE
        settingsView.bringToFront()
        val start = -height.toFloat().coerceAtLeast(1f)
        settingsView.translationY = start
        settingsView.animate()
            .translationY(0f)
            .setDuration(320L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    /** Opens Settings at the calibration choices without starting either calibration flow. */
    fun showCalibrationSettings() {
        settingsView.selectSection(SettingsSectionKey.CALIBRATION)
        showSettings()
    }

    /**
     * The Tools panel replaces the parameter area while the viewfinder stays interactive. The
     * covered region is derived from the active mode's preview panel, so Normal and Zone (whose
     * parameter areas differ) both keep their own viewfinder untouched.
     */
    fun showTools() {
        if (isToolsOpen || isSettingsOpen || isCalibrationOpen ||
            isExposurePreviewCalibrationOpen || isVignettingCalibrationOpen ||
            isCameraManagementOpen || isInformationOpen
        ) return
        instrumentView.setModeTransitionEnabled(false)
        instrumentView.setParameterDialInteractionEnabled(false)
        zoneView.setModeTransitionEnabled(false)
        angleMeteringDialView.collapse()
        isToolsOpen = true
        placeDistanceBesideTools(true)
        updateAngleMeteringControl()
        Log.i("lightstop", "Tools panel opened")
        when (activeToolId) {
            ToolId.DEPTH_OF_FIELD -> {
                toolsView.visibility = View.GONE
                latitudeView.visibility = View.GONE
                reciprocityView.visibility = View.GONE
                parameterRecordToolView.visibility = View.GONE
                colorTemperatureView.visibility = View.GONE
                flashExposureView.visibility = View.GONE
                depthOfFieldView.visibility = View.VISIBLE
                depthOfFieldView.resumePage()
                depthOfFieldView.bringToFront()
            }
            ToolId.LATITUDE -> {
                toolsView.visibility = View.GONE
                depthOfFieldView.visibility = View.GONE
                reciprocityView.visibility = View.GONE
                parameterRecordToolView.visibility = View.GONE
                colorTemperatureView.visibility = View.GONE
                flashExposureView.visibility = View.GONE
                latitudeView.visibility = View.VISIBLE
                latitudeView.resumePage()
                latitudeView.bringToFront()
            }
            ToolId.RECIPROCITY -> {
                toolsView.visibility = View.GONE
                depthOfFieldView.visibility = View.GONE
                latitudeView.visibility = View.GONE
                parameterRecordToolView.visibility = View.GONE
                colorTemperatureView.visibility = View.GONE
                flashExposureView.visibility = View.GONE
                reciprocityView.visibility = View.VISIBLE
                reciprocityView.resumePage()
                reciprocityView.bringToFront()
            }
            ToolId.PARAMETER_LOG -> {
                toolsView.visibility = View.GONE
                depthOfFieldView.visibility = View.GONE
                latitudeView.visibility = View.GONE
                reciprocityView.visibility = View.GONE
                colorTemperatureView.visibility = View.GONE
                flashExposureView.visibility = View.GONE
                parameterRecordToolView.visibility = View.VISIBLE
                parameterRecordToolView.resumePage()
                parameterRecordToolView.bringToFront()
            }
            ToolId.COLOR_TEMPERATURE -> {
                toolsView.visibility = View.GONE
                depthOfFieldView.visibility = View.GONE
                latitudeView.visibility = View.GONE
                reciprocityView.visibility = View.GONE
                parameterRecordToolView.visibility = View.GONE
                flashExposureView.visibility = View.GONE
                colorTemperatureView.visibility = View.VISIBLE
                colorTemperatureView.updateRawSupport(state.cameraInfo.rawAvailable)
                colorTemperatureView.bringToFront()
            }
            ToolId.FLASH_INDEX -> {
                toolsView.visibility = View.GONE
                depthOfFieldView.visibility = View.GONE
                latitudeView.visibility = View.GONE
                reciprocityView.visibility = View.GONE
                parameterRecordToolView.visibility = View.GONE
                colorTemperatureView.visibility = View.GONE
                flashExposureView.visibility = View.VISIBLE
                flashExposureView.resumePage()
                flashExposureView.bringToFront()
            }
            else -> {
                depthOfFieldView.visibility = View.GONE
                latitudeView.visibility = View.GONE
                reciprocityView.visibility = View.GONE
                parameterRecordToolView.visibility = View.GONE
                colorTemperatureView.visibility = View.GONE
                flashExposureView.visibility = View.GONE
                toolsView.visibility = View.VISIBLE
                toolsView.bringToFront()
            }
        }
        toolsHost.bringToFront()
        layoutToolsPanel()
        val rect = toolsPanelRect(width, height)
        val landscape = width > height
        // Position off-screen before becoming visible so the first frame is already mid-slide
        // instead of flashing at the final position.
        toolsHost.animate().cancel()
        toolsHost.translationX = if (landscape) {
            if (state.isLeftHanded) -rect.width() else rect.width()
        } else {
            0f
        }
        toolsHost.translationY = if (landscape) 0f else rect.height()
        toolsHost.visibility = View.VISIBLE
        toolsHost.animate()
            .translationX(0f)
            .translationY(0f)
            .setDuration(300L)
            .setInterpolator(DecelerateInterpolator())
            .start()
        requestLayout()
    }

    fun toggleTools() {
        if (isToolsOpen) {
            closeTools()
        } else {
            showTools()
        }
    }

    fun closeTools(): Boolean {
        if (!isToolsOpen) return false
        if (isFilmNegativeOpen) {
            leaveFilmNegative(backToTools = false)
            return true
        }
        if (isFilmSelectorOpen) closeFilmSelector(animate = false)
        depthOfFieldView.pausePage()
        activeToolId = null
        isToolsOpen = false
        onFlashToolHidden()
        grayCardGuideView.setGuide(RectF(), false)
        val rect = toolsPanelRect(width, height)
        val landscape = width > height
        toolsHost.animate().cancel()
        toolsHost.animate()
            .translationX(if (landscape) {
                if (state.isLeftHanded) -rect.width() else rect.width()
            } else {
                0f
            })
            .translationY(if (landscape) 0f else rect.height())
            .setDuration(260L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!isToolsOpen) {
                    toolsHost.visibility = View.GONE
                    instrumentView.setModeTransitionEnabled(true)
                    instrumentView.setParameterDialInteractionEnabled(true)
                    zoneView.setModeTransitionEnabled(true)
                    updateAngleMeteringControl()
                    placeDistanceBesideTools(false)
                }
            }
            .start()
        return true
    }

    internal fun canSampleMeterDistance(): Boolean = state.showDistanceOnMeter &&
        (!isToolsOpen || activeToolId == null || activeToolId == ToolId.DEPTH_OF_FIELD) &&
        !isSettingsOpen && !isInformationOpen && !isCalibrationOpen &&
        !isExposurePreviewCalibrationOpen && !isVignettingCalibrationOpen &&
        !isCameraManagementOpen && !isCombinationSelectionOpen && !isFilmSelectorOpen &&
        !isParameterEditorOpen && !isParameterHistoryOpen &&
        !clearTransitionPrepared && (zoneTransitionFraction <= 0f || zoneTransitionFraction >= 1f)

    internal fun refreshMeterDistance() {
        when {
            isAutoMode -> autoView.invalidate()
            isZoneMode -> zoneView.invalidate()
            else -> instrumentView.invalidate()
        }
    }

    private fun animateDistanceLayout() {
        val start = state.distanceDisplayProgressOverride ?: return
        val end = if (state.showDistanceOnMeter) 1f else 0f
        cancelDistanceLayoutAnimation()
        if (start == end || !ValueAnimator.areAnimatorsEnabled()) {
            state.distanceDisplayProgressOverride = null
            updateDistanceLayout()
            return
        }
        distanceLayoutAnimator = ValueAnimator.ofFloat(start, end).apply {
            duration = 280L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                state.distanceDisplayProgressOverride = it.animatedValue as Float
                updateDistanceLayout()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (distanceLayoutAnimator !== animation) return
                    distanceLayoutAnimator = null
                    state.distanceDisplayProgressOverride = null
                    updateDistanceLayout()
                }
            })
        }
        distanceLayoutAnimator?.start()
    }

    private fun cancelDistanceLayoutAnimation() {
        val animator = distanceLayoutAnimator
        distanceLayoutAnimator = null
        animator?.cancel()
    }

    private fun updateDistanceLayout() {
        if (clearTransitionPrepared) applyClearTransition(clearTransitionFraction)
        autoView.invalidate()
        instrumentView.invalidate()
        zoneView.refreshGeometry()
        requestLayout()
    }

    private fun placeDistanceBesideTools(beside: Boolean) {
        if (state.distanceBesideTools == beside) return
        state.distanceBesideTools = beside
        if (width > height && state.distanceDisplayProgress > 0f) updateDistanceLayout()
    }

    fun isDepthOfFieldAutomaticDistanceEnabled(): Boolean =
        depthOfFieldView.isAutomaticDistanceEnabled()

    fun isFlashAutomaticDistanceEnabled(): Boolean = state.appliedFlashConfiguration?.isAutoDistance == true ||
        flashExposureView.waitingForDistance ||
        (isToolsOpen && activeToolId == ToolId.FLASH_INDEX && flashExposureView.isAutomaticDistanceEnabled())

    private fun toolsPanelRect(width: Int, height: Int): RectF {
        val density = resources.displayMetrics.density
        val landscape = width > height
        val previewPanel = if (isAutoMode) {
            autoView.previewFrame(width, height)
        } else if (isZoneMode || zoneTransitionFraction > 0f) {
            ZoneLayoutCalculator.calculate(width, height, density, state, distanceProgress = 0f).previewPanel
        } else {
            LayoutGeometry.calculate(
                width,
                height,
                density,
                state.isLeftHanded,
            ).previewPanel
        }
        return if (landscape) {
            if (state.isLeftHanded) {
                RectF(0f, 0f, previewPanel.left, height.toFloat())
            } else {
                RectF(previewPanel.right, 0f, width.toFloat(), height.toFloat())
            }
        } else {
            RectF(0f, previewPanel.bottom, width.toFloat(), height.toFloat())
        }
    }

    private fun layoutToolsPanel() {
        val rect = toolsPanelRect(width, height)
        toolsHost.layout(rect.left.toInt(), rect.top.toInt(), rect.right.toInt(), rect.bottom.toInt())
    }

    private fun showFilmNegative() {
        activeToolId = ToolId.FILM_NEGATIVE
        pauseZoneTracking()
        listener?.onZoneTrackingActiveChanged(false)
        toolsHost.animate().cancel()
        toolsHost.visibility = View.GONE
        instrumentView.visibility = View.INVISIBLE
        zoneView.visibility = View.INVISIBLE
        grayCardGuideView.setGuide(RectF(), false)
        filmNegativeToolView.openPage()
        filmNegativeToolView.visibility = View.VISIBLE
        filmNegativeToolView.bringToFront()
        listener?.onFilmNegativeSettingsChanged(filmNegativeToolView.settings)
        listener?.onFilmNegativePreviewChanged(true)
        requestLayout()
        Log.i("lightstop", "Film negative tool opened")
    }

    private fun leaveFilmNegative(backToTools: Boolean) {
        if (!isFilmNegativeOpen) return
        activeToolId = null
        filmNegativeToolView.visibility = View.GONE
        listener?.onFilmNegativePreviewChanged(false)
        filmNegativeToolView.closePage()
        instrumentView.visibility = if (isZoneMode) View.INVISIBLE else View.VISIBLE
        zoneView.visibility = if (isZoneMode) View.VISIBLE else View.GONE
        if (backToTools) {
            toolsView.visibility = View.VISIBLE
            toolsView.bringToFront()
            toolsHost.translationX = 0f
            toolsHost.translationY = 0f
            toolsHost.visibility = View.VISIBLE
            toolsHost.bringToFront()
        } else {
            isToolsOpen = false
            toolsHost.visibility = View.GONE
            instrumentView.setModeTransitionEnabled(true)
            instrumentView.setParameterDialInteractionEnabled(true)
            zoneView.setModeTransitionEnabled(true)
            placeDistanceBesideTools(false)
        }
        resumeZoneTracking()
        listener?.onZoneTrackingActiveChanged(isZoneMode)
        updateAngleMeteringControl()
        requestLayout()
        Log.i("lightstop", "Film negative tool closed")
    }

    private fun showDepthOfField() {
        activeToolId = ToolId.DEPTH_OF_FIELD
        val apertureStop = if (isZoneMode) {
            zoneView.currentApertureCoordinate()
        } else {
            instrumentView.currentApertureCoordinate()
        }
        depthOfFieldView.openWithMeterDefaults(apertureStop)
        toolsView.visibility = View.GONE
        latitudeView.visibility = View.GONE
        reciprocityView.visibility = View.GONE
        parameterRecordToolView.visibility = View.GONE
        colorTemperatureView.visibility = View.GONE
        flashExposureView.visibility = View.GONE
        depthOfFieldView.visibility = View.VISIBLE
        depthOfFieldView.bringToFront()
        Log.i("lightstop", "Depth-of-field tool opened")
    }

    private fun showLatitude() {
        activeToolId = ToolId.LATITUDE
        latitudeView.openPage()
        toolsView.visibility = View.GONE
        depthOfFieldView.visibility = View.GONE
        reciprocityView.visibility = View.GONE
        parameterRecordToolView.visibility = View.GONE
        colorTemperatureView.visibility = View.GONE
        flashExposureView.visibility = View.GONE
        latitudeView.visibility = View.VISIBLE
        latitudeView.bringToFront()
        Log.i("lightstop", "Latitude tool opened")
    }

    private fun showReciprocity() {
        activeToolId = ToolId.RECIPROCITY
        // A reciprocity estimate must start from the ambient shutter, even during a flash preview.
        val shutterCoordinate = activeFlashMeterInput().exposure().shutterCoordinate
            ?: if (isZoneMode) zoneView.session.shutterCoordinate else state.lockedShutterLogSeconds
        reciprocityView.openPage(shutterCoordinate)
        toolsView.visibility = View.GONE
        depthOfFieldView.visibility = View.GONE
        latitudeView.visibility = View.GONE
        parameterRecordToolView.visibility = View.GONE
        colorTemperatureView.visibility = View.GONE
        flashExposureView.visibility = View.GONE
        reciprocityView.visibility = View.VISIBLE
        reciprocityView.bringToFront()
        Log.i("lightstop", "Reciprocity tool opened")
    }

    private fun showFlashExposure() {
        activeToolId = ToolId.FLASH_INDEX
        flashExposureView.openPage()
        toolsView.visibility = View.GONE
        depthOfFieldView.visibility = View.GONE
        latitudeView.visibility = View.GONE
        reciprocityView.visibility = View.GONE
        parameterRecordToolView.visibility = View.GONE
        colorTemperatureView.visibility = View.GONE
        flashExposureView.visibility = View.VISIBLE
        flashExposureView.bringToFront()
        if (flashExposureView.isAutomaticDistanceEnabled()) listener?.onAutomaticDistanceRequested()
        requestFlashFeedback()
        Log.i("lightstop", "Flash-exposure tool opened")
    }

    private fun showParameterRecord() {
        activeToolId = ToolId.PARAMETER_LOG
        parameterRecordToolView.resumePage()
        toolsView.visibility = View.GONE
        depthOfFieldView.visibility = View.GONE
        latitudeView.visibility = View.GONE
        reciprocityView.visibility = View.GONE
        colorTemperatureView.visibility = View.GONE
        flashExposureView.visibility = View.GONE
        parameterRecordToolView.visibility = View.VISIBLE
        parameterRecordToolView.bringToFront()
        Log.i("lightstop", "Parameter-record tool opened")
    }

    private fun showColorTemperature() {
        activeToolId = ToolId.COLOR_TEMPERATURE
        colorTemperatureView.openPage(state.cameraInfo.rawAvailable)
        toolsView.visibility = View.GONE
        depthOfFieldView.visibility = View.GONE
        latitudeView.visibility = View.GONE
        reciprocityView.visibility = View.GONE
        parameterRecordToolView.visibility = View.GONE
        flashExposureView.visibility = View.GONE
        colorTemperatureView.visibility = View.VISIBLE
        colorTemperatureView.bringToFront()
        requestLayout()
        Log.i("lightstop", "Color-temperature tool opened")
    }

    internal fun showColorTemperatureReading(reading: ColorTemperatureReading) {
        colorTemperatureView.showReading(reading)
    }

    fun showColorTemperatureError(message: String) {
        colorTemperatureView.showError(message)
    }

    private fun showFilmSelector(target: FilmSelectionTarget) {
        val allowed = when (target) {
            FilmSelectionTarget.LATITUDE -> isToolsOpen && activeToolId == ToolId.LATITUDE
            FilmSelectionTarget.RECIPROCITY -> isToolsOpen && activeToolId == ToolId.RECIPROCITY
            FilmSelectionTarget.PARAMETER_RECORD -> isParameterEditorOpen
        }
        if (isFilmSelectorOpen || !allowed) return
        filmSelectionTarget = target
        isFilmSelectorOpen = true
        filmSelectorView.open(
            when (target) {
                FilmSelectionTarget.LATITUDE -> FilmSelectorMode.LATITUDE
                FilmSelectionTarget.RECIPROCITY -> FilmSelectorMode.RECIPROCITY
                FilmSelectionTarget.PARAMETER_RECORD -> FilmSelectorMode.STANDARD
            },
        )
        filmSelectorView.animate().cancel()
        filmSelectorView.visibility = View.VISIBLE
        filmSelectorView.bringToFront()
        val landscape = width > height
        filmSelectorView.translationX = if (landscape) {
            if (state.isLeftHanded) -width.toFloat() else width.toFloat()
        } else {
            0f
        }
        filmSelectorView.translationY = if (landscape) 0f else -height.toFloat()
        filmSelectorView.animate()
            .translationX(0f)
            .translationY(0f)
            .setDuration(300L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    fun closeFilmSelector(animate: Boolean = true): Boolean {
        if (!isFilmSelectorOpen) return false
        isFilmSelectorOpen = false
        filmSelectorView.releaseInput()
        filmSelectorView.animate().cancel()
        if (!animate) {
            filmSelectorView.visibility = View.GONE
            filmSelectorView.translationX = 0f
            filmSelectorView.translationY = 0f
            return true
        }
        val landscape = width > height
        filmSelectorView.animate()
            .translationX(if (landscape) {
                if (state.isLeftHanded) -width.toFloat() else width.toFloat()
            } else {
                0f
            })
            .translationY(if (landscape) 0f else -height.toFloat())
            .setDuration(260L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!isFilmSelectorOpen) filmSelectorView.visibility = View.GONE
            }
            .start()
        return true
    }

    private fun currentParameterSnapshot(): ParameterMeterSnapshot = if (isZoneMode) {
        val exposure = state.flashExposure(zoneFlashMeterInput())
        ParameterMeterSnapshot(
            mode = ParameterRecordMode.ZONE,
            apertureCoordinate = exposure.apertureCoordinate ?: zoneView.session.apertureCoordinate,
            shutterCoordinate = exposure.shutterCoordinate ?: zoneView.session.shutterCoordinate,
            ei = zoneView.session.iso,
            ev100 = exposure.ev100.takeIf { exposure.isCompensated } ?: zoneView.currentMeanEv100(),
            zonePoints = zoneView.recordedZonePoints(),
            flash = exposure.adjustment?.let { ParameterRecordCaptureSnapshot.flash(state, it) },
            distance = state.parameterRecordDistanceMemory.forRecording(parameterRecordRepository.latestRecordedDistance()),
        )
    } else {
        ParameterMeterSnapshot(
            mode = ParameterRecordMode.NORMAL,
            apertureCoordinate = instrumentView.currentApertureCoordinate(),
            shutterCoordinate = instrumentView.currentShutterCoordinate(),
            ei = state.iso,
            ev100 = state.effectiveEv100,
            zonePoints = emptyList(),
            flash = ParameterRecordCaptureSnapshot.flash(state),
            distance = state.parameterRecordDistanceMemory.forRecording(parameterRecordRepository.latestRecordedDistance()),
        )
    }

    private fun showParameterCapturePrivacyNotice() {
        AppDialogs.builder(context,state)
            .setTitle(localized("参数记录与系统备份", "Parameter records and system backup"))
            .setMessage(
                localized(
                    "保存记录会把取景照片、曝光参数、备注、当时已应用的闪光灯与距离状态，以及你选择记录的位置写入应用私有存储；启用 RAW 时还会保存 DNG。Android 或设备厂商启用的云备份/换机功能可能复制这些内容。备份由系统或厂商执行，开发者无法访问。你可以在系统设置关闭本应用备份，也可以随时删除记录。",
                    "Saving a record stores a viewfinder photo, exposure parameters, notes, the applied flash and distance state at capture, and any location you choose to record in app-private storage. Enabling RAW also saves a DNG. Android or your device manufacturer may copy this data through cloud backup or device transfer. Those backups are operated by the system or vendor, not accessible to the developer. You can disable this app's backup in system settings or delete records at any time.",
                ),
            )
            .setNegativeButton(localized("取消保存", "Cancel save")) { _, _ ->
                recordCaptureSliderView.setCapturePending(false)
            }
            .setNeutralButton(localized("查看隐私说明", "View privacy notice")) { _, _ ->
                recordCaptureSliderView.setCapturePending(false)
                showParameterCapturePrivacyDetails()
            }
            .setPositiveButton(localized("我已了解并继续", "I understand and continue")) { _, _ ->
                parameterRecordRepository.acknowledgePrivacyNotice()
                startParameterCapture()
            }
            .setOnCancelListener { recordCaptureSliderView.setCapturePending(false) }
            .show()
    }

    private fun showParameterCapturePrivacyDetails() {
        AppDialogs.builder(context,state)
            .setTitle(localized("隐私说明", "Privacy notice"))
            .setMessage(
                localized(
                    "光档不会通过网络向开发者上传照片、测光数据、位置、备注、闪光灯或距离信息。位置仅在你启用参数记录的位置选项并授权后使用，不会在后台持续跟踪；只有足够新且精度合理的定位才会写入记录，粗略位置会标注为粗略。系统或设备厂商的备份服务可能按你的系统设置复制应用私有数据；是否备份、加密、保留或成功恢复取决于设备、账号、系统版本、厂商政策和备份配额。较大的 DNG 不保证会被备份。",
                    "lightstop does not upload photos, meter readings, locations, notes, flash settings, or distance information to the developer. Location is used only after you enable it for parameter records and grant permission; it is not tracked in the background. Only a fresh, plausibly accurate fix is attached, and a coarse fix is labelled as coarse. System or device-vendor backup services may copy app-private data according to your settings. Backup, encryption, retention, and restore depend on the device, account, OS version, vendor policy, and quota. Large DNG files are not guaranteed to be backed up.",
                ),
            )
            .setPositiveButton(localized("确定", "OK"), null)
            .show()
    }

    private fun startParameterCapture() {
        val id = UUID.randomUUID().toString()
        activeCaptureToken = parameterCaptureGuard.begin(id)
        // Freeze every value the record must keep even if the user changes settings while the
        // preview is being encoded off the main thread.
        val options = parameterRecordRepository.options
        val viewport = evaluativeMeteringViewport()
        // Framed records retain the unzoomed window, including the surroundings of the gray
        // frame. None records retain exactly the visible crop. Freeze both image and RAW domains.
        val imageCrop = if (state.isUnframed) state.originalFramingCrop(width > height) else state.sourcePreviewCrop(width > height)
        val sensorCrop = checkNotNull(if (state.isUnframed) viewport.sensorCrop else viewport.previewSensorViewport)
        val rawSnapshot = currentParameterSnapshot()
        val snapshot = rawSnapshot.copy(
            viewfinder = RecordedViewfinder(state.frameFormat.id, state.frameLandscape, state.equivalentFrameFocalMm(),
                if (state.isUnframed) 1f else state.zoom, state.previewZoom, if (state.isUnframed) null else state.framingCrop(width > height),
                state.meteringMode, state.angleMeteringDegrees.takeIf { state.meteringMode == MeteringMode.ANGLE },
                if (isZoneMode) rawSnapshot.zonePoints.map { it.source }.distinct().singleOrNull() else state.lastReading?.source,
                CameraPreviewTransform.relativeRotationDegrees(state.cameraInfo.sensorOrientationDegrees, viewport.displayRotation, state.cameraInfo.lensFacing),
                CameraPreviewTransform.shouldMirrorPreview(state.cameraInfo.lensFacing)),
            zonePoints = rawSnapshot.zonePoints.mapNotNull { point ->
                val x = if (state.isUnframed) point.normalizedX else .5f + (point.normalizedX - .5f) / state.previewZoom
                val y = if (state.isUnframed) point.normalizedY else .5f + (point.normalizedY - .5f) / state.previewZoom
                point.copy(normalizedX = x, normalizedY = y).takeIf { x in 0f..1f && y in 0f..1f }
            },
        )
        val previewAspect = viewport.screenFrameAspect
        val zoom = 1f // The frozen sensor crop already contains the saved image's entire mapping.
        val previewFile = parameterRecordRepository.createPendingPreviewFile(id)
        val token = activeCaptureToken
        val receive: (Bitmap?) -> Unit = receive@ { source ->
            if (!parameterCaptureGuard.isCurrent(token, id)) { source?.recycle(); return@receive }
            if (source == null) {
                parameterCaptureGuard.cancel()
                recordCaptureSliderView.setCapturePending(false)
                Toast.makeText(
                    context,
                    if (state.menuLanguage == MenuLanguage.ENGLISH) {
                        "Unable to capture the current preview. Try again."
                    } else {
                        "无法截取当前画面，请重试"
                    },
                    Toast.LENGTH_LONG,
                ).show()
                return@receive
            }
            // Crop geometry depends on live view layout, so it is resolved on the main thread before
            // the bitmap is handed to the I/O dispatcher, which owns and recycles it.
            val crop = PixelCrop((imageCrop.left * source.width).roundToInt().coerceIn(0, source.width - 1),
                (imageCrop.top * source.height).roundToInt().coerceIn(0, source.height - 1),
                (imageCrop.right * source.width).roundToInt().coerceIn(1, source.width),
                (imageCrop.bottom * source.height).roundToInt().coerceIn(1, source.height))
            parameterIoDispatcher.submit(
                background = { writeParameterPreview(source, crop, previewFile) },
                onMain = { path ->
                    if (!parameterCaptureGuard.isCurrent(token, id)) {
                        path?.let { File(it).delete() }
                        return@submit
                    }
                    if (path == null) {
                        parameterCaptureGuard.cancel()
                        recordCaptureSliderView.setCapturePending(false)
                        Toast.makeText(
                            context,
                            if (state.menuLanguage == MenuLanguage.ENGLISH) {
                                "Unable to capture the current preview. Try again."
                            } else {
                                "无法截取当前画面，请重试"
                            },
                            Toast.LENGTH_LONG,
                        ).show()
                    } else {
                        listener?.onParameterCaptureRequested(
                            id,
                            snapshot,
                            options,
                            path,
                            previewAspect,
                            zoom,
                            sensorCrop,
                        ) ?: recordCaptureSliderView.setCapturePending(false)
                    }
                },
            )
        }
        listener?.onOriginalPreviewRequested(receive) ?: receive(null)
    }

    private data class PixelCrop(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /** Runs on the I/O dispatcher; owns and recycles [source] and any cropped copy. */
    private fun writeParameterPreview(source: Bitmap, crop: PixelCrop, file: File): String? {
        try {
            val cropped = Bitmap.createBitmap(
                source,
                crop.left,
                crop.top,
                crop.right - crop.left,
                crop.bottom - crop.top,
            )
            try {
                file.outputStream().use { output ->
                    check(cropped.compress(Bitmap.CompressFormat.JPEG, 92, output))
                }
                return file.absolutePath
            } finally {
                if (cropped !== source) cropped.recycle()
            }
        } catch (error: Exception) {
            file.delete()
            Log.e("lightstop", "Unable to capture parameter-record preview", error)
            return null
        } finally {
            source.recycle()
        }
    }

    fun createParameterRawFile(id: String) = parameterRecordRepository.createPendingRawFile(id)

    fun setParameterGpsEnabled(enabled: Boolean) {
        parameterRecordToolView.setGpsEnabled(enabled)
    }

    fun setParameterLocationState(state: ParameterLocationDisplayState) {
        parameterRecordToolView.setLocationState(state)
    }

    fun isParameterGpsEnabled(): Boolean = parameterRecordRepository.options.recordGps

    fun completeParameterCapture(draft: ParameterCaptureDraft) {
        if (parameterCaptureGuard.isCurrent(activeCaptureToken, draft.id)) showParameterEditor(draft)
    }

    fun discardParameterCapture(draft: ParameterCaptureDraft) {
        if (!parameterCaptureGuard.cancel(activeCaptureToken, draft.id)) return
        recordCaptureSliderView.setCapturePending(false)
        parameterIoDispatcher.execute { parameterRecordRepository.discard(draft) }
    }

    private fun showParameterEditor(draft: ParameterCaptureDraft) {
        if (isParameterEditorOpen) return
        isParameterEditorOpen = true
        bringRecordSliderToFrontIfDialsCollapsed()
        parameterRecordEditorView.open(parameterRecordRepository.applyActiveCategoryDefaults(draft))
        parameterRecordEditorView.animate().cancel()
        parameterRecordEditorView.visibility = View.VISIBLE
        parameterRecordEditorView.bringToFront()
        val landscape = width > height
        parameterRecordEditorView.translationX = if (landscape) {
            if (state.isLeftHanded) -width.toFloat() else width.toFloat()
        } else {
            0f
        }
        parameterRecordEditorView.translationY = if (landscape) 0f else height.toFloat()
        parameterRecordEditorView.animate()
            .translationX(0f)
            .translationY(0f)
            .setDuration(300L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun closeParameterEditor(resetCapture: Boolean): Boolean {
        if (!isParameterEditorOpen) return false
        if (isFilmSelectorOpen) closeFilmSelector(animate = false)
        isParameterEditorOpen = false
        val landscape = width > height
        parameterRecordEditorView.animate().cancel()
        parameterRecordEditorView.animate()
            .translationX(if (landscape) {
                if (state.isLeftHanded) -width.toFloat() else width.toFloat()
            } else 0f)
            .translationY(if (landscape) 0f else height.toFloat())
            .setDuration(260L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!isParameterEditorOpen) {
                    parameterRecordEditorView.visibility = View.GONE
                    parameterRecordEditorView.clearDraft()
                }
                if (resetCapture) recordCaptureSliderView.setCapturePending(false)
                if (parameterRecordToolView.recording) bringRecordSliderToFrontIfDialsCollapsed()
            }
            .start()
        return true
    }

    fun closeParameterEditorFromBack(): Boolean {
        val draft = parameterRecordEditorView.currentDraft()
        return when (
            ParameterEditorBackPolicy.decide(
                isOpen = isParameterEditorOpen,
                hasDraft = draft != null,
                saving = parameterCaptureGuard.isSaving,
            )
        ) {
            ParameterEditorBackAction.NOT_HANDLED -> false
            ParameterEditorBackAction.CONSUME_SAVING -> true
            ParameterEditorBackAction.CLOSE_STALE -> closeParameterEditor(resetCapture = true)
            ParameterEditorBackAction.CLOSE_AND_DISCARD -> {
                if (draft != null && parameterCaptureGuard.cancel(activeCaptureToken, draft.id)) {
                    parameterIoDispatcher.execute { parameterRecordRepository.discard(draft) }
                }
                closeParameterEditor(resetCapture = true)
            }
        }
    }

    private fun showParameterHistory() {
        if (isParameterHistoryOpen) return
        isParameterHistoryOpen = true
        bringRecordSliderToFrontIfDialsCollapsed()
        parameterHistoryView.open()
        parameterHistoryView.animate().cancel()
        parameterHistoryView.visibility = View.VISIBLE
        parameterHistoryView.bringToFront()
        parameterHistoryView.translationY = -height.toFloat().coerceAtLeast(1f)
        parameterHistoryView.animate()
            .translationY(0f)
            .setDuration(300L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun closeParameterHistory(): Boolean {
        if (!isParameterHistoryOpen) return false
        isParameterHistoryOpen = false
        parameterRecordToolView.invalidate()
        parameterHistoryView.animate().cancel()
        parameterHistoryView.animate()
            .translationY(-height.toFloat().coerceAtLeast(1f))
            .setDuration(260L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!isParameterHistoryOpen) {
                    parameterHistoryView.visibility = View.GONE
                    bringRecordSliderToFrontIfDialsCollapsed()
                }
            }
            .start()
        return true
    }

    fun closeParameterHistoryFromBack(): Boolean {
        if (!isParameterHistoryOpen) return false
        if (parameterHistoryView.navigateBack()) return true
        return closeParameterHistory()
    }

    private fun setRecordSliderVisible(visible: Boolean) {
        if (!visible) recordCaptureSliderView.visibility = View.GONE
        recordCaptureSliderView.setCapturePending(false)
        bringRecordSliderToFrontIfDialsCollapsed()
    }

    private fun updateRecordSliderAnchor() {
        if (recordCaptureSliderView.visibility != View.VISIBLE) return
        recordCaptureSliderView.setAnchor(
            if (isZoneMode) zoneView.recordButtonRect() else instrumentView.recordButtonRect(),
        )
    }

    private fun updateAngleMeteringControl(fadeIn: Boolean = false) {
        bringRecordSliderToFrontIfDialsCollapsed()
        if (angleControlSuppressedForModeTransition) {
            flashDistanceDialView.visibility = View.GONE
            flashDistanceDialView.collapse()
            return
        }
        val transitionSettled = zoneTransitionFraction <= 0f || zoneTransitionFraction >= 1f
        val unobstructed = !isAutoMode && !clearTransitionPrepared && transitionSettled &&
            !isCalibrationOpen && !isExposurePreviewCalibrationOpen &&
            !isVignettingCalibrationOpen &&
            !isCameraManagementOpen && !isCombinationSelectionOpen && !isInformationOpen &&
            !isSettingsOpen && !isToolsOpen && !isFilmSelectorOpen &&
            !isParameterEditorOpen && !isParameterHistoryOpen
        val flashVisible = state.appliedFlashConfiguration != null && unobstructed
        val visible = state.meteringMode == MeteringMode.ANGLE &&
            state.meteringPipelineMode != MeteringPipelineMode.FAST &&
            unobstructed
        val anchor = if (isZoneMode) zoneView.recordButtonRect() else instrumentView.recordButtonRect()
        // Keep the pair distinct while pulling it slightly closer to the primary action center.
        val pairOffset = 38f * resources.displayMetrics.density
        val angleOffset = if (visible && flashVisible) -pairOffset else 0f
        val flashOffset = if (visible && flashVisible) pairOffset else 0f
        val flashBounds = if (isZoneMode) zoneView.auxiliaryBadge(1) else null
        updateFlashDistanceControl(flashVisible, anchor, flashOffset, flashBounds)
        if (!visible) {
            angleMeteringDialView.animate().cancel()
            angleControlFadeInAnimating = false
            angleMeteringDialView.alpha = 1f
            angleMeteringDialView.visibility = View.GONE
            angleMeteringDialView.collapse()
            bringRecordSliderToFrontIfDialsCollapsed()
            return
        }
        val angleBounds = if (isZoneMode) zoneView.auxiliaryBadge(0) else null
        angleMeteringDialView.setAnchor(anchor, angleOffset, angleBounds)
        angleMeteringDialView.refreshSupport()
        if (fadeIn) {
            angleMeteringDialView.animate().cancel()
            angleControlFadeInAnimating = true
            angleMeteringDialView.alpha = 0f
            angleMeteringDialView.visibility = View.VISIBLE
            angleMeteringDialView.animate()
                .alpha(1f)
                .setDuration(160L)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction {
                    angleControlFadeInAnimating = false
                    angleMeteringDialView.alpha = 1f
                }
                .start()
        } else if (!angleControlFadeInAnimating) {
            angleMeteringDialView.alpha = 1f
            angleMeteringDialView.visibility = View.VISIBLE
        }
        when {
            flashDistanceDialView.isExpanded() -> {
                angleMeteringDialView.visibility = View.INVISIBLE
                flashDistanceDialView.visibility = View.VISIBLE
                flashDistanceDialView.bringToFront()
            }

            angleMeteringDialView.isExpanded() -> {
                flashDistanceDialView.visibility = View.INVISIBLE
                angleMeteringDialView.visibility = View.VISIBLE
                angleMeteringDialView.bringToFront()
            }

            else -> angleMeteringDialView.bringToFront()
        }
        bringRecordSliderToFrontIfDialsCollapsed()
    }

    private fun bringRecordSliderToFrontIfDialsCollapsed() {
        val unobstructed = !isAutoMode && !clearTransitionPrepared && !angleControlSuppressedForModeTransition &&
            (zoneTransitionFraction <= 0f || zoneTransitionFraction >= 1f) &&
            !isSettingsOpen && !isInformationOpen && !isCalibrationOpen &&
            !isExposurePreviewCalibrationOpen && !isVignettingCalibrationOpen &&
            !isCameraManagementOpen && !isCombinationSelectionOpen && !isToolsOpen &&
            !isFilmSelectorOpen && !isParameterEditorOpen && !isParameterHistoryOpen &&
            listOf(settingsView, informationView, calibrationView, exposurePreviewCalibrationView,
                vignettingCalibrationView, cameraManagementView, combinationSelectionView, toolsHost,
                filmSelectorView, parameterRecordEditorView, parameterHistoryView).none { it.visibility == View.VISIBLE }
        val visible = parameterRecordToolView.recording && unobstructed &&
            !angleMeteringDialView.isExpanded() &&
            !flashDistanceDialView.isExpanded()
        recordCaptureSliderView.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            updateRecordSliderAnchor()
            if (indexOfChild(recordCaptureSliderView) != childCount - 1) recordCaptureSliderView.bringToFront()
        }
    }

    private fun updateFlashDistanceControl(
        visible: Boolean,
        anchor: RectF,
        compactCenterOffsetX: Float,
        compactBounds: RectF?,
    ) {
        if (!visible) {
            flashDistanceDialView.visibility = View.GONE
            flashDistanceDialView.collapse()
            return
        }
        flashDistanceDialView.setConfiguration(
            state.appliedFlashConfiguration,
            state.distanceMeasurementState,
        )
        flashDistanceDialView.setAnchor(anchor, compactCenterOffsetX, compactBounds)
        flashDistanceDialView.visibility = View.VISIBLE
        flashDistanceDialView.bringToFront()
    }

    private fun restoreMeterCorrections() {
        val flash = flashExposureRepository.applied(state.iso)
        // Older versions could persist both tools. Keep flash unless manual input was abandoned.
        if (flash?.manualDistanceRequired == true) {
            flashExposureRepository.clearApplied()
        } else if (flash != null && filmReciprocityRepository.appliedFilmId() != null) {
            filmReciprocityRepository.clearApplied()
        }
        state.setAppliedFlashConfiguration(flash?.takeUnless { it.manualDistanceRequired })
        val method = filmReciprocityRepository.appliedMethod()
        instrumentView.setAppliedReciprocity(method)
        zoneView.setAppliedReciprocity(method)
    }

    private fun updateFlashPresentation() {
        flashDistanceDialView.setConfiguration(
            state.appliedFlashConfiguration,
            state.distanceMeasurementState,
        )
        instrumentView.invalidate()
        autoView.invalidate()
        zoneView.invalidate()
        flashExposureView.invalidate()
        updateAngleMeteringControl()
        requestFlashFeedback()
    }

    private fun suppressAngleControlForModeTransition() {
        angleControlFadeInRunnable?.let(::removeCallbacks)
        angleControlFadeInRunnable = null
        if (angleControlSuppressedForModeTransition) return
        angleControlSuppressedForModeTransition = true
        angleControlFadeInAnimating = false
        angleMeteringDialView.animate().cancel()
        flashDistanceDialView.visibility = View.GONE
        flashDistanceDialView.collapse()
        if (angleMeteringDialView.visibility == View.VISIBLE && angleMeteringDialView.alpha > 0f) {
            angleMeteringDialView.animate()
                .alpha(0f)
                .setDuration(110L)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction {
                    if (angleControlSuppressedForModeTransition) {
                        angleMeteringDialView.visibility = View.GONE
                        angleMeteringDialView.collapse()
                    }
                }
                .start()
        } else {
            angleMeteringDialView.alpha = 0f
            angleMeteringDialView.visibility = View.GONE
            angleMeteringDialView.collapse()
        }
    }

    private fun scheduleAngleControlAfterModeTransition() {
        if (!angleControlSuppressedForModeTransition) return
        angleControlFadeInRunnable?.let(::removeCallbacks)
        angleMeteringDialView.animate().cancel()
        angleMeteringDialView.alpha = 0f
        angleMeteringDialView.visibility = View.GONE
        angleMeteringDialView.collapse()
        val runnable = Runnable {
            angleControlFadeInRunnable = null
            angleControlSuppressedForModeTransition = false
            updateAngleMeteringControl(fadeIn = true)
        }
        angleControlFadeInRunnable = runnable
        postDelayed(runnable, ANGLE_CONTROL_MODE_SWITCH_DELAY_MS)
    }

    fun closeSettings(): Boolean {
        if (isInformationOpen) return closeInformationFromBack()
        if (!isSettingsOpen) return false
        isSettingsOpen = false
        settingsView.animate().cancel()
        settingsView.animate()
            .translationY(-height.toFloat().coerceAtLeast(1f))
            .setDuration(260L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!isSettingsOpen) {
                    settingsView.visibility = View.GONE
                    settingsView.resetNestedSection()
                    updateAngleMeteringControl()
                }
            }
            .start()
        return true
    }

    internal fun showCombinationSelection(
        index: Int,
        count: Int,
        ready: Boolean,
        status: String,
    ) {
        if (!isCombinationSelectionOpen) {
            closeSettingsImmediately()
            closeTools()
            isCombinationSelectionOpen = true
            instrumentView.visibility = View.GONE
            zoneView.visibility = View.GONE
            combinationSelectionView.visibility = View.VISIBLE
            combinationSelectionView.bringToFront()
            updateAngleMeteringControl()
            requestLayout()
        }
        combinationSelectionView.showCandidate(index, count, ready, status)
    }

    internal fun updateCombinationProbeState(ready: Boolean, status: String) {
        combinationSelectionView.updateProbeState(ready, status)
    }

    internal fun closeCombinationSelection(): Boolean {
        if (!isCombinationSelectionOpen) return false
        isCombinationSelectionOpen = false
        combinationSelectionView.visibility = View.GONE
        instrumentView.visibility = if (isZoneMode) View.GONE else View.VISIBLE
        zoneView.visibility = if (isZoneMode) View.VISIBLE else View.GONE
        updateAngleMeteringControl()
        requestLayout()
        return true
    }

    fun closeCombinationSelectionFromBack(): Boolean {
        if (!isCombinationSelectionOpen) return false
        listener?.onManualCombinationSelectionCancelled()
        return true
    }

    private fun closeSettingsImmediately() {
        isSettingsOpen = false
        settingsView.animate().cancel()
        settingsView.translationY = 0f
        settingsView.visibility = View.GONE
    }

    private fun showInformation(page: InformationView.Page) {
        if (isInformationOpen || !isSettingsOpen) return
        isInformationOpen = true
        settingsView.visibility = View.GONE
        informationView.animate().cancel()
        informationView.show(page)
        informationView.visibility = View.VISIBLE
        informationView.bringToFront()
        informationView.translationX = width.toFloat().coerceAtLeast(1f)
        informationView.animate()
            .translationX(0f)
            .setDuration(280L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    /** Android Back first leaves a license document, then leaves the information screen. */
    fun closeInformationFromBack(): Boolean {
        if (!isInformationOpen) return false
        if (informationView.navigateBack()) return true
        return closeInformation()
    }

    private fun closeInformation(): Boolean {
        if (!isInformationOpen) return false
        isInformationOpen = false
        informationView.animate().cancel()
        informationView.animate()
            .translationX(width.toFloat().coerceAtLeast(1f))
            .setDuration(240L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!isInformationOpen) {
                    informationView.visibility = View.GONE
                    informationView.clearContentCache()
                }
            }
            .start()
        settingsView.translationY = 0f
        settingsView.visibility = View.VISIBLE
        settingsView.bringToFront()
        informationView.bringToFront()
        return true
    }

    private fun showCameraManagement(origin: CameraManagementOrigin) {
        val allowedOverZoneSettings = origin == CameraManagementOrigin.SETTINGS &&
            settingsOpenedFromZone && isZoneMode && zoneTransitionFraction >= 1f
        if (isCameraManagementOpen ||
            (isZoneMode || zoneTransitionFraction > 0f) && !allowedOverZoneSettings
        ) return
        cameraManagementOrigin = origin
        isCameraManagementOpen = true
        when (origin) {
            CameraManagementOrigin.SETTINGS -> settingsView.visibility = View.GONE
            CameraManagementOrigin.CALIBRATION -> calibrationView.visibility = View.GONE
            CameraManagementOrigin.PREVIEW_CALIBRATION -> {
                exposurePreviewCalibrationView.visibility = View.GONE
                stopPreviewHistogramSampling()
            }
            CameraManagementOrigin.VIGNETTING -> vignettingCalibrationView.visibility = View.GONE
        }
        cameraManagementView.animate().cancel()
        cameraManagementView.visibility = View.VISIBLE
        cameraManagementView.bringToFront()
        cameraManagementView.translationY = -height.toFloat().coerceAtLeast(1f)
        cameraManagementView.animate()
            .translationY(0f)
            .setDuration(280L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    fun closeCameraManagement(): Boolean {
        if (!isCameraManagementOpen) return false
        isCameraManagementOpen = false
        cameraManagementView.animate().cancel()
        cameraManagementView.animate()
            .translationY(-height.toFloat().coerceAtLeast(1f))
            .setDuration(240L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!isCameraManagementOpen) {
                    cameraManagementView.visibility = View.GONE
                    when (cameraManagementOrigin) {
                        CameraManagementOrigin.SETTINGS -> settingsView.bringToFront()
                        CameraManagementOrigin.CALIBRATION -> calibrationView.bringToFront()
                        CameraManagementOrigin.PREVIEW_CALIBRATION ->
                            exposurePreviewCalibrationView.bringToFront()
                        CameraManagementOrigin.VIGNETTING ->
                            vignettingCalibrationView.bringToFront()
                    }
                }
            }
            .start()
        when (cameraManagementOrigin) {
            CameraManagementOrigin.SETTINGS -> {
                settingsView.visibility = View.VISIBLE
            }
            CameraManagementOrigin.CALIBRATION -> {
                calibrationView.visibility = View.VISIBLE
                calibrationView.invalidate()
            }
            CameraManagementOrigin.PREVIEW_CALIBRATION -> {
                exposurePreviewCalibrationView.visibility = View.VISIBLE
                exposurePreviewCalibrationView.open(
                    currentCalibrationCameraId(),
                    state.exposurePreviewExecutionCorrectionEv(currentCalibrationCameraId()),
                )
                exposurePreviewCalibrationView.invalidate()
                startPreviewHistogramSampling()
            }
            CameraManagementOrigin.VIGNETTING -> {
                vignettingCalibrationView.visibility = View.VISIBLE
                vignettingCalibrationView.invalidate()
            }
        }
        cameraManagementView.bringToFront()
        requestLayout()
        return true
    }

    fun showCalibration() {
        if (isCalibrationOpen || isExposurePreviewCalibrationOpen ||
            isVignettingCalibrationOpen || isCameraManagementOpen ||
            isZoneMode || zoneTransitionFraction > 0f
        ) return
        settingsView.animate().cancel()
        settingsView.visibility = View.GONE
        isCalibrationOpen = true
        instrumentView.visibility = View.GONE
        calibrationView.applyTheme()
        calibrationView.visibility = View.VISIBLE
        calibrationView.bringToFront()
        updateBackground()
        requestLayout()
    }

    fun closeCalibration(): Boolean {
        if (!isCalibrationOpen) return false
        if (calibrationView.isMeasuring) return true
        isCalibrationOpen = false
        calibrationView.visibility = View.GONE
        instrumentView.visibility = View.VISIBLE
        settingsView.translationY = 0f
        settingsView.visibility = View.VISIBLE
        settingsView.bringToFront()
        isSettingsOpen = true
        updateBackground()
        requestLayout()
        invalidate()
        return true
    }

    fun showExposurePreviewCalibration() {
        if (isExposurePreviewCalibrationOpen || isCalibrationOpen ||
            isVignettingCalibrationOpen || isCameraManagementOpen ||
            isZoneMode || zoneTransitionFraction > 0f
        ) return
        settingsView.animate().cancel()
        settingsView.visibility = View.GONE
        isExposurePreviewCalibrationOpen = true
        instrumentView.visibility = View.GONE
        exposurePreviewCalibrationView.visibility = View.VISIBLE
        exposurePreviewCalibrationView.bringToFront()
        val cameraId = currentCalibrationCameraId()
        exposurePreviewCalibrationView.open(
            cameraId,
            state.exposurePreviewExecutionCorrectionEv(cameraId),
        )
        startPreviewHistogramSampling()
        updateBackground()
        requestLayout()
    }

    fun closeExposurePreviewCalibration(): Boolean {
        if (!isExposurePreviewCalibrationOpen) return false
        exposurePreviewCalibrationView.close()
        stopPreviewHistogramSampling()
        isExposurePreviewCalibrationOpen = false
        exposurePreviewCalibrationView.visibility = View.GONE
        instrumentView.visibility = View.VISIBLE
        settingsView.translationY = 0f
        settingsView.visibility = View.VISIBLE
        settingsView.bringToFront()
        isSettingsOpen = true
        updateBackground()
        requestLayout()
        invalidate()
        return true
    }

    fun completeExposurePreviewCalibration(correctionEv: Double) {
        if (!isExposurePreviewCalibrationOpen) return
        exposurePreviewCalibrationView.showSaved(correctionEv)
        closeExposurePreviewCalibration()
    }

    private fun currentCalibrationCameraId(): String =
        state.cameraInfo.calibrationCameraId
            .ifBlank { state.selectedCameraId }
            .ifBlank { state.currentCamera()?.cameraId.orEmpty() }
            .ifBlank { "0" }

    private fun startPreviewHistogramSampling() {
        removeCallbacks(previewHistogramSampler)
        post(previewHistogramSampler)
    }

    private fun stopPreviewHistogramSampling() {
        removeCallbacks(previewHistogramSampler)
    }

    fun showVignettingCalibration() {
        if (isVignettingCalibrationOpen || isCalibrationOpen ||
            isExposurePreviewCalibrationOpen || isCameraManagementOpen ||
            isZoneMode || zoneTransitionFraction > 0f
        ) return
        settingsView.animate().cancel()
        settingsView.visibility = View.GONE
        isVignettingCalibrationOpen = true
        instrumentView.visibility = View.GONE
        vignettingCalibrationView.applyTheme()
        vignettingCalibrationView.visibility = View.VISIBLE
        vignettingCalibrationView.bringToFront()
        updateBackground()
        requestLayout()
    }

    fun closeVignettingCalibration(): Boolean {
        if (!isVignettingCalibrationOpen) return false
        if (vignettingCalibrationView.closeEnlargedPreview()) return true
        if (vignettingCalibrationView.isCalibrating) return true
        isVignettingCalibrationOpen = false
        vignettingCalibrationView.visibility = View.GONE
        instrumentView.visibility = View.VISIBLE
        settingsView.translationY = 0f
        settingsView.visibility = View.VISIBLE
        settingsView.bringToFront()
        isSettingsOpen = true
        updateBackground()
        requestLayout()
        invalidate()
        return true
    }

    fun closeZoneMode(): Boolean {
        if (!isZoneMode && zoneTransitionFraction <= 0f) return false
        animateZoneTransition(0f)
        return true
    }

    private fun prepareClearTransition():Boolean {
        if(clearTransitionPrepared)return true
        if(isZoneMode||state.measuring||state.meteringInteractionBusy||autoSession.rawPending||isToolsOpen||isSettingsOpen||zoneAnimator!=null)return false
        if(zoneTransitionPrepared)finishZoneTransition(0f)
        clearTransitionPrepared=true
        clearTransitionLandscape=width>height;clearTransitionLeftHanded=state.isLeftHanded
        clearTransitionFraction=if(isAutoMode)1f else 0f
        if(!isAutoMode) {
            autoSession.unlock(clear=true,resumeContinuous=autoSession.continuousMetering)
            autoView.closeTransientUi()
        }
        instrumentView.visibility=View.VISIBLE;instrumentView.alpha=1f
        autoView.visibility=View.VISIBLE;autoView.alpha=1f;autoView.bringToFront()
        zoneView.visibility=View.GONE
        suppressAngleControlForModeTransition()
        listener?.onAutoTransitionChanged(true)
        return true
    }

    private fun handleClearDrag(progress:Float,released:Boolean,entering:Boolean) {
        if(clearAnimator!=null)return
        if(released) {
            if(clearTransitionPrepared)animateClearTransition(if(entering) {if(progress>=.45f)1f else 0f} else {if(progress>=.55f)0f else 1f})
        } else if((progress>0f||clearTransitionPrepared)&&prepareClearTransition()) {
            applyClearTransition(if(entering)progress else 1f-progress)
        }
    }

    private fun applyClearTransition(fraction:Float) {
        clearTransitionFraction=fraction.coerceIn(0f,1f)
        val normal = LayoutGeometry.calculate(width, height, resources.displayMetrics.density,
            state.isLeftHanded, state.distanceDisplayProgress, state.distanceBesideTools)
        val frame=lerpRect(normal.cameraFrame,autoView.previewFrame(width,height),clearTransitionFraction)
        val normalDensity=AdaptiveLayout.density(width,height,resources.displayMetrics.density,LayoutProfile.METER)
        val clearDensity=min(resources.displayMetrics.density,min(width,height).coerceAtLeast(1)/380f)
        val density=normalDensity+(clearDensity-normalDensity)*clearTransitionFraction
        val travel=if(width>height)width*.16f else height*.16f
        val x=if(width>height)ModeTransitionDirection.normalEntrySign(state.isLeftHanded)*travel else 0f
        val y=if(width>height)0f else travel
        val f=clearTransitionFraction
        instrumentView.setClearMotion(ModePanelMotion(frame,f,1-f,x*f,y*f,density))
        autoView.setClearMotion(ModePanelMotion(frame,f,f,x*(f-1),y*(f-1),density))
        requestLayout();invalidate()
    }

    private fun animateClearTransition(target:Float) {
        val start=clearTransitionFraction
        if(!ValueAnimator.areAnimatorsEnabled()||kotlin.math.abs(start-target)<.001f) {finishClearTransition(target);return}
        clearAnimator=ValueAnimator.ofFloat(start,target).apply {
            duration=(260+160*kotlin.math.abs(target-start)).toLong()
            interpolator=DecelerateInterpolator()
            addUpdateListener{applyClearTransition(it.animatedValue as Float)}
            addListener(object:AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation:Animator) {
                    if(clearAnimator===this@apply){clearAnimator=null;finishClearTransition(target)}
                }
            })
            start()
        }
    }

    private fun finishClearTransition(target:Float) {
        val wasPrepared=clearTransitionPrepared
        val wasAuto=isAutoMode
        clearTransitionFraction=target.coerceIn(0f,1f)
        clearTransitionPrepared=false
        instrumentView.setClearMotion(null);autoView.setClearMotion(null)
        instrumentView.cancelModeGesture();autoView.closeTransientUi()
        isAutoMode=target>=1f
        instrumentView.visibility=if(isAutoMode)View.GONE else View.VISIBLE
        autoView.visibility=if(isAutoMode)View.VISIBLE else View.GONE
        instrumentView.alpha=1f;autoView.alpha=1f
        if(isAutoMode)autoView.bringToFront()
        if(wasAuto!=isAutoMode) {
            onFlashMeterReadingChanged()
            listener?.onAutoModeChanged(isAutoMode)
        }
        if(wasPrepared)listener?.onAutoTransitionChanged(false)
        scheduleAngleControlAfterModeTransition()
        requestLayout();invalidate()
    }

    internal fun cancelClearModeTransition() {
        val animator=clearAnimator;clearAnimator=null;animator?.cancel()
        if(clearTransitionPrepared)finishClearTransition(if(isAutoMode)1f else 0f)
    }

    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int) {
        super.onSizeChanged(w,h,oldw,oldh)
        if(clearTransitionPrepared&&(w!=oldw||h!=oldh))cancelClearModeTransition()
    }

    override fun onInterceptTouchEvent(event:MotionEvent):Boolean {
        if(event.actionMasked==MotionEvent.ACTION_DOWN)clearAnimationTouchBlocked=clearAnimator!=null
        return clearAnimationTouchBlocked||super.onInterceptTouchEvent(event)
    }

    override fun onTouchEvent(event:MotionEvent):Boolean {
        if(clearAnimationTouchBlocked) {
            if(event.actionMasked==MotionEvent.ACTION_UP||event.actionMasked==MotionEvent.ACTION_CANCEL)clearAnimationTouchBlocked=false
            if(event.actionMasked==MotionEvent.ACTION_UP)performClick()
            return true
        }
        return super.onTouchEvent(event)
    }

    override fun performClick():Boolean {super.performClick();return true}

    internal fun enterAutoMode() {
        if (isAutoMode || isZoneMode || state.measuring || state.meteringInteractionBusy ||
            isToolsOpen || isSettingsOpen || zoneAnimator != null) return
        cancelClearModeTransition()
        if (zoneTransitionPrepared) finishZoneTransition(0f)
        autoSession.unlock(clear = true,resumeContinuous=autoSession.continuousMetering)
        isAutoMode = true
        clearTransitionFraction=1f
        instrumentView.visibility = View.GONE
        zoneView.visibility = View.GONE
        autoView.visibility = View.VISIBLE
        autoView.bringToFront()
        updateAngleMeteringControl()
        onFlashMeterReadingChanged()
        listener?.onAutoModeChanged(true)
        requestLayout()
    }

    internal fun closeAutoMode(): Boolean {
        if(!isAutoMode&&clearTransitionPrepared){cancelClearModeTransition();return true}
        if (!isAutoMode) return false
        if (autoSession.rawPending || state.meteringInteractionBusy) return true
        cancelClearModeTransition()
        isAutoMode = false
        clearTransitionFraction=0f
        autoView.closeTransientUi()
        autoView.visibility = View.GONE
        instrumentView.visibility = View.VISIBLE
        instrumentView.alpha = 1f
        onFlashMeterReadingChanged()
        listener?.onAutoModeChanged(false)
        updateAngleMeteringControl()
        requestLayout()
        return true
    }

    fun pauseZoneTracking() {
        zoneMarkerTracker.stop()
    }

    fun resumeZoneTracking() {
        if (isZoneMode && !isFilmNegativeOpen) zoneMarkerTracker.start(zoneView.session.markers)
    }

    fun offerZoneTrackingFrame(frame: ZoneTrackingFrame) {
        zoneMarkerTracker.offerFrame(frame)
    }

    /** Called on the camera thread before any Y-plane bytes are copied. */
    fun tryReserveZoneTrackingFrame(): Boolean = zoneMarkerTracker.tryReserveFrame()

    fun cancelZoneTrackingFrameReservation() {
        zoneMarkerTracker.cancelFrameReservation()
    }

    fun completeZoneMeasurement(reading: MeterReading): ZoneMarker? {
        zoneMarkerTracker.onMeteringStateChanged(false)
        return zoneView.completeMeasurement(reading)
    }

    /** Called only when the resident preview/YUV stream is live again (or never stopped). */
    fun resumeZoneVisualTrackingAfterMetering() {
        zoneMarkerTracker.resumeVisualTrackingAfterMetering()
    }

    private fun suspendZoneVisualTrackingForMetering() {
        zoneView.freezeMarkerDisplayPositions()
        zoneMarkerTracker.onMeteringStateChanged(true)
    }

    /** Uses the point's latest tracked position and always enables preview-to-RAW registration. */
    fun beginZoneRemeasure(markerId: Int): ZoneMeteringTarget? {
        val marker = zoneView.beginRemeasure(markerId) ?: return null
        suspendZoneVisualTrackingForMetering()
        return zoneMeteringTarget(marker)
    }

    /** Freezes only points currently visible in the film frame for one shared RAW batch. */
    fun beginZoneRemeasureBatch(markerIds: List<Int>): List<ZoneMeteringRequest> {
        if (zoneView.session.pendingMarkerId != null) return emptyList()
        val requestedIds = markerIds.toSet()
        val requests = zoneView.session.markers.mapNotNull { marker ->
            if (marker.id !in requestedIds || marker.ev100 == null ||
                marker.trackingState == ZoneTrackingState.LOST ||
                marker.normalizedX !in 0f..1f || marker.normalizedY !in 0f..1f
            ) {
                return@mapNotNull null
            }
            ZoneMeteringRequest(marker.id, zoneMeteringTarget(marker))
        }
        if (requests.isNotEmpty()) suspendZoneVisualTrackingForMetering()
        return requests
    }

    fun completeZoneRemeasureBatch(results: List<ZoneMeteringResult>): Int {
        zoneMarkerTracker.onMeteringStateChanged(false)
        return zoneView.completeRemeasurements(results).size
    }

    fun failZoneRemeasureBatch() {
        zoneMarkerTracker.onMeteringStateChanged(false)
        zoneView.invalidate()
    }

    /** Zone readings cannot survive a change to the per-camera metering calibration. */
    fun invalidateZoneMeasurementsAfterCalibration() {
        zoneView.session.clear()
        zoneMarkerTracker.clearMarkers()
        zoneView.invalidate()
    }

    private companion object {
        const val HISTOGRAM_SAMPLE_WIDTH = 160
        const val HISTOGRAM_SAMPLE_HEIGHT = 90
        const val HISTOGRAM_SAMPLE_INTERVAL_MS = 500L
    }

    private fun activeFlashMeterInput(): FlashMeterInput = when {
        isAutoMode -> clearFlashMeterInput()
        isZoneMode -> zoneFlashMeterInput()
        else -> state.normalFlashMeterInput()
    }

    private fun clearFlashMeterInput(): FlashMeterInput =
        state.normalFlashMeterInput().copy(
            ambientEv100 = autoSession.reading?.let {
                it.sceneEv100 + (it.evaluative?.exposureReductionEv ?: 0.0) - state.exposureCompEv
            },
        )

    private fun zoneFlashMeterInput(): FlashMeterInput {
        val session = zoneView.session
        val hasReading = session.markers.any { it.ev100 != null && it.weight > 0.0 }
        val ambientTarget = session.selectedExposureEv100(session.iso).takeIf { hasReading }
        return FlashMeterInput(
            ambientEv100 = ambientTarget,
            iso = session.iso,
            lockMode = state.exposureLockMode,
            apertureCoordinate = session.apertureCoordinate,
            shutterCoordinate = session.shutterCoordinate,
            exposureCompensationEv = ambientTarget?.let { session.weightedMeanEv100() - it } ?: 0.0,
        )
    }

    fun currentExposurePreviewSelection(): ExposurePreviewSelection? {
        val sceneEv100: Double
        val selectedExposureEv100: Double
        if (isAutoMode) {
            autoSession.recoveryCameraEv100?.let { cameraEv ->
                val correction = state.previewCameraCorrectionEv()
                val execution = state.exposurePreviewExecutionCorrectionEv()
                return ExposurePreviewSelection(cameraEv+correction,cameraEv+correction-execution,correction,execution)
            }
            val reading = autoSession.reading ?: return null
            sceneEv100 = state.previewCalibratedSceneEv100(reading.sceneEv100, reading.source)
            selectedExposureEv100 = state.flashExposure(clearFlashMeterInput()).ev100 ?: return null
        } else if (isZoneMode) {
            sceneEv100 = zoneView.currentPreviewCalibratedMeanEv100() ?: return null
            selectedExposureEv100 = state.flashExposure(zoneFlashMeterInput()).ev100 ?: return null
        } else {
            val reading = state.lastNormalReading ?: return null
            sceneEv100 = state.previewCalibratedSceneEv100(
                reading.sceneEv100,
                reading.source,
            )
            // This is the final combined EV driving both parameter rows. Reading their animated
            // centers here can capture the previous frame immediately after a new measurement.
            selectedExposureEv100 = state.effectiveEv100 ?: return null
        }
        if (!sceneEv100.isFinite() || !selectedExposureEv100.isFinite()) {
            return null
        }
        return ExposurePreviewSelection(
            previewCalibratedSceneEv100 = sceneEv100,
            selectedExposureEv100 = selectedExposureEv100,
            previewCorrectionEv = state.previewCameraCorrectionEv(),
            executionCorrectionEv = state.exposurePreviewExecutionCorrectionEv(),
        )
    }

    fun failZoneMeasurement(): ZoneMarker? {
        zoneMarkerTracker.onMeteringStateChanged(false)
        return zoneView.failMeasurement()?.also {
            zoneMarkerTracker.removeMarker(it.id)
        }
    }

    private fun prepareZoneTransition() {
        if (zoneTransitionPrepared) return
        if (isToolsOpen) closeTools()
        zoneTransitionPrepared = true
        zoneView.enter()
        zoneView.visibility = View.VISIBLE
        zoneView.alpha = 0f
        zoneView.bringToFront()
        instrumentView.visibility = View.VISIBLE
    }

    private fun applyZoneTransition(fraction: Float) {
        val value = fraction.coerceIn(0f, 1f)
        if (value > 0f && value < 1f) suppressAngleControlForModeTransition()
        if (value > 0f) prepareZoneTransition()
        zoneTransitionFraction = value
        if (value < 1f) instrumentView.visibility = View.VISIBLE
        if (value > 0f) zoneView.visibility = View.VISIBLE
        instrumentView.setZoneTransitionFraction(value)
        instrumentView.alpha = 1f - value
        zoneView.alpha = value
        if (width > height) {
            val direction = ModeTransitionDirection.normalEntrySign(state.isLeftHanded)
            zoneView.translationX = direction * (1f - value) * width * 0.08f
            zoneView.translationY = 0f
        } else {
            zoneView.translationY = (1f - value) * height * 0.08f
            zoneView.translationX = 0f
        }
        requestLayout()
    }

    private fun animateZoneTransition(target: Float) {
        prepareZoneTransition()
        zoneAnimator?.cancel()
        val start = zoneTransitionFraction
        if (kotlin.math.abs(start - target) < 0.001f) {
            finishZoneTransition(target)
            return
        }
        zoneAnimator = ValueAnimator.ofFloat(start, target).apply {
            duration = (260L + 160L * kotlin.math.abs(target - start)).toLong()
            interpolator = DecelerateInterpolator()
            addUpdateListener { applyZoneTransition(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (zoneAnimator === this@apply) {
                        zoneAnimator = null
                        finishZoneTransition(target)
                    }
                }
            })
            start()
        }
    }

    private fun exitZoneForAction(action: () -> Unit) {
        settingsOpenedFromZone = false
        closeSettings()
        pendingActionAfterZoneExit = action
        animateZoneTransition(0f)
    }

    private fun finishZoneTransition(target: Float) {
        applyZoneTransition(target)
        if (target >= 1f) {
            isZoneMode = true
            instrumentView.visibility = View.GONE
            zoneView.visibility = View.VISIBLE
            zoneView.alpha = 1f
            zoneView.translationX = 0f
            zoneView.translationY = 0f
            zoneMarkerTracker.start(zoneView.session.markers)
            listener?.onZoneTrackingActiveChanged(true)
        } else {
            isZoneMode = false
            zoneTransitionPrepared = false
            zoneView.visibility = View.GONE
            instrumentView.visibility = View.VISIBLE
            instrumentView.alpha = 1f
            instrumentView.setZoneTransitionFraction(0f)
            zoneMarkerTracker.stop()
            listener?.onZoneTrackingActiveChanged(false)
        }
        onFlashMeterReadingChanged()
        val pending = pendingActionAfterZoneExit
        pendingActionAfterZoneExit = null
        pending?.invoke()
        if (recordCaptureSliderView.visibility == View.VISIBLE && !isParameterEditorOpen) {
            updateRecordSliderAnchor()
            bringRecordSliderToFrontIfDialsCollapsed()
        }
        scheduleAngleControlAfterModeTransition()
        requestLayout()
    }

    private fun lerpRect(start: RectF, end: RectF, fraction: Float): RectF = RectF(
        start.left + (end.left - start.left) * fraction,
        start.top + (end.top - start.top) * fraction,
        start.right + (end.right - start.right) * fraction,
        start.bottom + (end.bottom - start.bottom) * fraction,
    )

    private fun previewTextureFrame(
        cameraFrame: RectF,
        width: Int,
        height: Int,
        showFullPreview: Boolean = false,
    ): RectF {
        // Vignetting calibration needs the entire camera output, including the corners. Its
        // overlay is already fitted to the stream aspect, so never enlarge/crop this TextureView.
        if (showFullPreview) return RectF(cameraFrame)
        val info = state.cameraInfo
        val relativeRotation = CameraPreviewTransform.relativeRotationDegrees(
            sensorOrientationDegrees = info.sensorOrientationDegrees,
            displayRotation = textureView.display?.rotation ?: Surface.ROTATION_0,
            lensFacing = info.lensFacing,
        )
        val displayedAspect = PreviewOutputGeometry.displayAspect(
            landscapeAspect = state.currentPreviewLandscapeAspect(),
            relativeRotationDegrees = relativeRotation,
        )
        val frameAspect = cameraFrame.width() / cameraFrame.height().coerceAtLeast(1f)
        return if (frameAspect > displayedAspect) {
            val textureHeight = cameraFrame.width() / displayedAspect
            RectF(
                cameraFrame.left,
                cameraFrame.centerY() - textureHeight / 2f,
                cameraFrame.right,
                cameraFrame.centerY() + textureHeight / 2f,
            )
        } else {
            val textureWidth = cameraFrame.height() * displayedAspect
            RectF(
                cameraFrame.centerX() - textureWidth / 2f,
                cameraFrame.top,
                cameraFrame.centerX() + textureWidth / 2f,
                cameraFrame.bottom,
            )
        }
    }

    private fun zoneMeteringTarget(marker: ZoneMarker): ZoneMeteringTarget {
        val cameraFrame = zoneView.calculatePreviewFrame(width, height)
        val textureFrame = RectF(textureView.left.toFloat(), textureView.top.toFloat(), textureView.right.toFloat(), textureView.bottom.toFloat())
        val screenX = cameraFrame.left + marker.normalizedX * cameraFrame.width()
        val screenY = cameraFrame.top + marker.normalizedY * cameraFrame.height()
        return ZoneMeteringTarget(
            frameX = marker.normalizedX,
            frameY = marker.normalizedY,
            previewX = ((screenX - textureFrame.left) / textureFrame.width())
                .coerceIn(0f, 1f),
            previewY = ((screenY - textureFrame.top) / textureFrame.height())
                .coerceIn(0f, 1f),
            previewFrameWidthFraction =
                (cameraFrame.width() / textureFrame.width()).coerceIn(0f, 1f),
            previewFrameHeightFraction =
                (cameraFrame.height() / textureFrame.height()).coerceIn(0f, 1f),
            sourceViewport = state.sourcePreviewCrop(width > height),
        )
    }

    private fun updateBackground() {
        setBackgroundColor(
            if (state.isDarkMode) Color.BLACK else Color.WHITE,
        )
    }

    private fun localized(chinese: String, english: String): String =
        if (state.menuLanguage == MenuLanguage.ENGLISH) english else chinese

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) requestFlashFeedback()
    }

    override fun onDetachedFromWindow() {
        flashFeedbackDialog?.dismiss()
        cancelAutomaticDistanceNotice()
        cancelDistanceLayoutAnimation()
        state.distanceDisplayProgressOverride = null
        state.distanceBesideTools = false
        cancelClearModeTransition()
        clearAnimationTouchBlocked=false
        zoneAnimator?.cancel()
        stopPreviewHistogramSampling()
        angleControlFadeInRunnable?.let(::removeCallbacks)
        angleControlFadeInRunnable = null
        angleMeteringDialView.animate().cancel()
        zoneMarkerTracker.release()
        parameterIoDispatcher.shutdown()
        super.onDetachedFromWindow()
    }

    override fun generateDefaultLayoutParams(): LayoutParams =
        LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)

    override fun generateLayoutParams(attrs: AttributeSet?): LayoutParams =
        LayoutParams(context, attrs)

    override fun checkLayoutParams(params: LayoutParams?): Boolean = params != null
}
