package com.lightmeter.rawmeter

/** The ambient exposure target and locked setting for the active meter mode. */
internal data class FlashMeterInput(
    val ambientEv100: Double?,
    val iso: Int,
    val lockMode: ExposureLockMode,
    val apertureCoordinate: Double,
    val shutterCoordinate: Double,
    val exposureCompensationEv: Double,
) {
    fun adjustment(configuration: FlashConfiguration, distance: DistanceMeasurementState): FlashAdjustment =
        FlashExposureMath.adjustment(
            configuration = configuration,
            autofocusDistanceMeters = distance.effectiveMetersForFlash,
            distanceMeasurementState = distance,
            meteringIso = iso,
            ambientEv100 = ambientEv100,
            exposureCompensationEv = exposureCompensationEv,
            lockMode = lockMode,
            lockedApertureStop = apertureCoordinate,
            lockedShutterLogSeconds = shutterCoordinate,
        )

    fun exposure(adjustment: FlashAdjustment? = null): FlashMeterExposure {
        val stops = adjustment?.takeIf { it.isCompensated }?.compensationStops ?: 0.0
        val ev100 = ambientEv100?.plus(stops)
        val evAtIso = ev100?.plus(ExposureMath.log2(iso / 100.0))
        return FlashMeterExposure(
            apertureCoordinate = if (lockMode == ExposureLockMode.APERTURE) {
                apertureCoordinate
            } else {
                evAtIso?.plus(shutterCoordinate)
            },
            shutterCoordinate = if (lockMode == ExposureLockMode.SHUTTER) {
                shutterCoordinate
            } else {
                evAtIso?.let { apertureCoordinate - it }
            },
            ev100 = ev100,
            adjustment = adjustment,
        )
    }
}

internal data class FlashMeterExposure(
    val apertureCoordinate: Double?,
    val shutterCoordinate: Double?,
    val ev100: Double?,
    val adjustment: FlashAdjustment?,
) {
    val isCompensated: Boolean get() = adjustment?.isCompensated == true
}

internal val FlashAdjustment.isCompensated: Boolean
    get() = status == FlashAdjustmentStatus.APPLIED && compensationStops > 0.0
