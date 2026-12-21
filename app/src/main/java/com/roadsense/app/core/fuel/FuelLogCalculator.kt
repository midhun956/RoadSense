package com.roadsense.app.core.fuel

import com.roadsense.app.core.model.UnitSystem
import com.roadsense.app.data.db.FuelLogEntity

object FuelLogCalculator {
    const val KM_PER_MILE = 1.609344
    const val LITERS_PER_US_GALLON = 3.785411784
    private const val PARTIAL_TAG = "[PARTIAL]"

    data class ParsedNote(
        val isFullTank: Boolean,
        val displayNote: String
    )

    data class FuelEntrySummary(
        val entity: FuelLogEntity,
        val isFullTank: Boolean,
        val displayNote: String,
        val intervalDistanceKm: Double? = null,
        val intervalFuelLiters: Double? = null,
        val intervalKmPerL: Double? = null,
        val intervalCostPerKm: Double? = null,
        val isBaseline: Boolean = false,
        val isPendingPartial: Boolean = false,
        val isInvalidOrder: Boolean = false
    )

    data class FuelRangePrediction(
        val fuelLiters: Double,
        val estimatedDistanceKm: Double,
        val predictedNextOdoKm: Double?,
        val estimatedCost: Double?
    )

    data class FuelLogAnalysis(
        /** Ordered newest odometer first for UI display. */
        val entries: List<FuelEntrySummary>,
        val validIntervalCount: Int,
        val totalTrackedDistanceKm: Double,
        val totalTrackedFuelLiters: Double,
        val avgKmPerL: Double?,
        val lastIntervalKmPerL: Double?,
        val lastIntervalDistanceKm: Double?,
        val lastIntervalFuelLiters: Double?,
        val avgCostPerKm: Double?,
        val latestPricePerLiter: Double?,
        val latestOdometerKm: Double?,
        val latestFillLiters: Double?,
        val pendingPartialLiters: Double
    ) {
        fun predictRange(fuelLiters: Double): FuelRangePrediction? {
            val avg = avgKmPerL ?: return null
            if (!fuelLiters.isFinite() || fuelLiters <= 0.0 || !avg.isFinite() || avg <= 0.0) return null
            val distanceKm = fuelLiters * avg
            val nextOdo = latestOdometerKm?.let { it + distanceKm }
            val cost = latestPricePerLiter?.takeIf { it > 0.0 }?.let { fuelLiters * it }
            return FuelRangePrediction(
                fuelLiters = fuelLiters,
                estimatedDistanceKm = distanceKm,
                predictedNextOdoKm = nextOdo,
                estimatedCost = cost
            )
        }
    }

    sealed class ValidationResult {
        data class Valid(val entity: FuelLogEntity) : ValidationResult()
        data class Error(val message: String) : ValidationResult()
    }

    fun parseNote(rawNotes: String): ParsedNote {
        val trimmed = rawNotes.trim()
        return if (trimmed.startsWith(PARTIAL_TAG)) {
            ParsedNote(
                isFullTank = false,
                displayNote = trimmed.removePrefix(PARTIAL_TAG).trim()
            )
        } else {
            ParsedNote(
                isFullTank = true,
                displayNote = trimmed
            )
        }
    }

    fun encodeNote(isFullTank: Boolean, userNote: String): String {
        val clean = userNote.trim().replace(PARTIAL_TAG, "").trim()
        return if (isFullTank) {
            clean
        } else if (clean.isEmpty()) {
            PARTIAL_TAG
        } else {
            "$PARTIAL_TAG $clean"
        }
    }

    fun validateAndBuildEntry(
        odometerInput: String,
        fuelInput: String,
        totalCostInput: String,
        isFullTank: Boolean,
        noteInput: String,
        unitSystem: UnitSystem,
        existingLogs: List<FuelLogEntity>,
        timestampMs: Long = System.currentTimeMillis()
    ): ValidationResult {
        val odoRaw = odometerInput.trim().toDoubleOrNull()
        if (odoRaw == null || !odoRaw.isFinite() || odoRaw < 0.0) {
            return ValidationResult.Error("Enter a valid odometer reading (0 or greater).")
        }
        val fuelRaw = fuelInput.trim().toDoubleOrNull()
        if (fuelRaw == null || !fuelRaw.isFinite() || fuelRaw <= 0.0) {
            return ValidationResult.Error("Enter a fuel amount greater than 0.")
        }

        val costTrimmed = totalCostInput.trim()
        val totalCost = if (costTrimmed.isEmpty()) {
            0.0
        } else {
            val parsed = costTrimmed.toDoubleOrNull()
            if (parsed == null || !parsed.isFinite() || parsed < 0.0) {
                return ValidationResult.Error("Total cost must be 0 or greater.")
            }
            parsed
        }

        val isImperial = unitSystem == UnitSystem.IMPERIAL
        val odoKm = if (isImperial) odoRaw * KM_PER_MILE else odoRaw
        val liters = if (isImperial) fuelRaw * LITERS_PER_US_GALLON else fuelRaw
        val pricePerLiter = if (totalCost > 0.0) totalCost / liters else 0.0

        val duplicate = existingLogs.any { kotlin.math.abs(it.odometerKm - odoKm) < 0.05 }
        if (duplicate) {
            return ValidationResult.Error("An entry with this odometer reading already exists.")
        }

        return ValidationResult.Valid(
            FuelLogEntity(
                timestampMs = timestampMs,
                odometerKm = odoKm,
                liters = liters.toFloat(),
                pricePerLiter = pricePerLiter.toFloat(),
                totalCost = totalCost.toFloat(),
                notes = encodeNote(isFullTank, noteInput)
            )
        )
    }

    fun analyze(logs: List<FuelLogEntity>): FuelLogAnalysis {
        if (logs.isEmpty()) {
            return FuelLogAnalysis(
                entries = emptyList(),
                validIntervalCount = 0,
                totalTrackedDistanceKm = 0.0,
                totalTrackedFuelLiters = 0.0,
                avgKmPerL = null,
                lastIntervalKmPerL = null,
                lastIntervalDistanceKm = null,
                lastIntervalFuelLiters = null,
                avgCostPerKm = null,
                latestPricePerLiter = null,
                latestOdometerKm = null,
                latestFillLiters = null,
                pendingPartialLiters = 0.0
            )
        }

        // Sort strictly by odometer ascending so backdated/out-of-order logs calculate accurately.
        val sortedAsc = logs.sortedWith(
            compareBy<FuelLogEntity>({ it.odometerKm }, { it.timestampMs }, { it.id })
        )

        var baselineFull: FuelLogEntity? = null
        var accumulatedFuel = 0.0
        var accumulatedCost = 0.0
        var allIntervalEntriesPriced = true

        var totalDistance = 0.0
        var totalFuel = 0.0
        var totalPricedDistance = 0.0
        var totalPricedCost = 0.0
        var intervalCount = 0

        var lastKmPerL: Double? = null
        var lastDistKm: Double? = null
        var lastFuelL: Double? = null

        val summariesAsc = ArrayList<FuelEntrySummary>(sortedAsc.size)

        for (entry in sortedAsc) {
            val parsed = parseNote(entry.notes)
            val liters = entry.liters.toDouble()
            val entryCost = when {
                entry.totalCost > 0f && entry.totalCost.isFinite() -> entry.totalCost.toDouble()
                entry.pricePerLiter > 0f && entry.pricePerLiter.isFinite() && liters > 0.0 ->
                    entry.pricePerLiter.toDouble() * liters
                else -> 0.0
            }

            if (!liters.isFinite() || liters <= 0.0 || !entry.odometerKm.isFinite() || entry.odometerKm < 0.0) {
                summariesAsc.add(
                    FuelEntrySummary(
                        entity = entry,
                        isFullTank = parsed.isFullTank,
                        displayNote = parsed.displayNote,
                        isInvalidOrder = true
                    )
                )
                continue
            }

            val currentBaseline = baselineFull
            if (currentBaseline == null) {
                if (parsed.isFullTank) {
                    baselineFull = entry
                    accumulatedFuel = 0.0
                    accumulatedCost = 0.0
                    allIntervalEntriesPriced = true
                    summariesAsc.add(
                        FuelEntrySummary(
                            entity = entry,
                            isFullTank = true,
                            displayNote = parsed.displayNote,
                            isBaseline = true
                        )
                    )
                } else {
                    summariesAsc.add(
                        FuelEntrySummary(
                            entity = entry,
                            isFullTank = false,
                            displayNote = parsed.displayNote,
                            isPendingPartial = true
                        )
                    )
                }
                continue
            }

            val distanceKm = entry.odometerKm - currentBaseline.odometerKm
            if (distanceKm <= 0.0) {
                // Same odometer as the baseline full tank; cannot compute a valid interval.
                summariesAsc.add(
                    FuelEntrySummary(
                        entity = entry,
                        isFullTank = parsed.isFullTank,
                        displayNote = parsed.displayNote,
                        isInvalidOrder = true
                    )
                )
                continue
            }

            accumulatedFuel += liters
            if (entryCost > 0.0) {
                accumulatedCost += entryCost
            } else {
                allIntervalEntriesPriced = false
            }

            if (parsed.isFullTank) {
                val kmPerL = if (accumulatedFuel > 0.0) distanceKm / accumulatedFuel else null
                val costPerKm = if (allIntervalEntriesPriced && distanceKm > 0.0 && accumulatedCost > 0.0) {
                    accumulatedCost / distanceKm
                } else null

                if (kmPerL != null && kmPerL.isFinite() && kmPerL > 0.0) {
                    intervalCount++
                    totalDistance += distanceKm
                    totalFuel += accumulatedFuel
                    lastKmPerL = kmPerL
                    lastDistKm = distanceKm
                    lastFuelL = accumulatedFuel
                    if (costPerKm != null && costPerKm.isFinite()) {
                        totalPricedDistance += distanceKm
                        totalPricedCost += accumulatedCost
                    }
                }

                summariesAsc.add(
                    FuelEntrySummary(
                        entity = entry,
                        isFullTank = true,
                        displayNote = parsed.displayNote,
                        intervalDistanceKm = distanceKm,
                        intervalFuelLiters = accumulatedFuel,
                        intervalKmPerL = kmPerL,
                        intervalCostPerKm = costPerKm
                    )
                )

                baselineFull = entry
                accumulatedFuel = 0.0
                accumulatedCost = 0.0
                allIntervalEntriesPriced = true
            } else {
                summariesAsc.add(
                    FuelEntrySummary(
                        entity = entry,
                        isFullTank = false,
                        displayNote = parsed.displayNote,
                        isPendingPartial = true
                    )
                )
            }
        }

        val latestValid = sortedAsc.lastOrNull { it.odometerKm.isFinite() && it.odometerKm >= 0.0 && it.liters.isFinite() && it.liters > 0f }
        val latestPrice = sortedAsc.lastOrNull {
            (it.pricePerLiter > 0f && it.pricePerLiter.isFinite()) ||
                (it.totalCost > 0f && it.totalCost.isFinite() && it.liters > 0f)
        }?.let {
            if (it.pricePerLiter > 0f && it.pricePerLiter.isFinite()) it.pricePerLiter.toDouble()
            else it.totalCost.toDouble() / it.liters.toDouble()
        }

        val avgKmPerL = if (totalFuel > 0.0 && totalDistance > 0.0) totalDistance / totalFuel else null
        val avgCostPerKm = if (totalPricedDistance > 0.0 && totalPricedCost > 0.0) {
            totalPricedCost / totalPricedDistance
        } else null

        return FuelLogAnalysis(
            entries = summariesAsc.asReversed(),
            validIntervalCount = intervalCount,
            totalTrackedDistanceKm = totalDistance,
            totalTrackedFuelLiters = totalFuel,
            avgKmPerL = avgKmPerL,
            lastIntervalKmPerL = lastKmPerL,
            lastIntervalDistanceKm = lastDistKm,
            lastIntervalFuelLiters = lastFuelL,
            avgCostPerKm = avgCostPerKm,
            latestPricePerLiter = latestPrice,
            latestOdometerKm = latestValid?.odometerKm,
            latestFillLiters = latestValid?.liters?.toDouble(),
            pendingPartialLiters = accumulatedFuel
        )
    }

    fun kmToDisplayDistance(km: Double, unitSystem: UnitSystem): Double =
        if (unitSystem == UnitSystem.IMPERIAL) km / KM_PER_MILE else km

    fun litersToDisplayVolume(liters: Double, unitSystem: UnitSystem): Double =
        if (unitSystem == UnitSystem.IMPERIAL) liters / LITERS_PER_US_GALLON else liters

    fun displayVolumeToLiters(volume: Double, unitSystem: UnitSystem): Double =
        if (unitSystem == UnitSystem.IMPERIAL) volume * LITERS_PER_US_GALLON else volume

    fun kmPerLToDisplayEfficiency(kmPerL: Double, unitSystem: UnitSystem): Double =
        if (unitSystem == UnitSystem.IMPERIAL) kmPerL * (LITERS_PER_US_GALLON / KM_PER_MILE) else kmPerL

    fun costPerKmToDisplayCostPerDist(costPerKm: Double, unitSystem: UnitSystem): Double =
        if (unitSystem == UnitSystem.IMPERIAL) costPerKm * KM_PER_MILE else costPerKm

    fun distUnit(unitSystem: UnitSystem): String = if (unitSystem == UnitSystem.IMPERIAL) "mi" else "km"
    fun volUnit(unitSystem: UnitSystem): String = if (unitSystem == UnitSystem.IMPERIAL) "gal" else "L"
    fun effUnit(unitSystem: UnitSystem): String = if (unitSystem == UnitSystem.IMPERIAL) "mpg" else "km/L"
}
