package com.roadsense.app

import com.roadsense.app.core.fuel.FuelLogCalculator
import com.roadsense.app.core.model.UnitSystem
import com.roadsense.app.data.db.FuelLogEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FuelLogCalculatorTest {

    private fun entry(
        id: Long,
        odoKm: Double,
        liters: Float,
        timestampMs: Long = id * 10_000L,
        totalCost: Float = 0f,
        pricePerLiter: Float = 0f,
        notes: String = ""
    ) = FuelLogEntity(
        id = id,
        timestampMs = timestampMs,
        odometerKm = odoKm,
        liters = liters,
        pricePerLiter = pricePerLiter,
        totalCost = totalCost,
        notes = notes
    )

    @Test
    fun emptyAndSingleBaselineReturnNoMileageOrPrediction() {
        val empty = FuelLogCalculator.analyze(emptyList())
        assertNull(empty.avgKmPerL)
        assertNull(empty.predictRange(5.0))
        assertEquals(0, empty.validIntervalCount)

        val single = FuelLogCalculator.analyze(listOf(entry(1, 1000.0, 4.5f)))
        assertNull(single.avgKmPerL)
        assertNull(single.predictRange(4.5))
        assertTrue(single.entries.single().isBaseline)
    }

    @Test
    fun computesFuelWeightedAverageAcrossMultipleFullTanks() {
        // Interval 1: 100 km / 2 L = 50 km/L
        // Interval 2: 200 km / 10 L = 20 km/L
        // True weighted average: 300 km / 12 L = 25.0 km/L (naive mean would wrongly be 35.0)
        val logs = listOf(
            entry(1, 1000.0, 5f),
            entry(2, 1100.0, 2f),
            entry(3, 1300.0, 10f)
        )
        val analysis = FuelLogCalculator.analyze(logs)
        assertEquals(2, analysis.validIntervalCount)
        assertEquals(300.0, analysis.totalTrackedDistanceKm, 1e-6)
        assertEquals(12.0, analysis.totalTrackedFuelLiters, 1e-6)
        assertEquals(25.0, analysis.avgKmPerL!!, 1e-6)
        assertEquals(20.0, analysis.lastIntervalKmPerL!!, 1e-6)

        val prediction = analysis.predictRange(4.0)
        assertNotNull(prediction)
        assertEquals(100.0, prediction!!.estimatedDistanceKm, 1e-6)
        assertEquals(1400.0, prediction.predictedNextOdoKm!!, 1e-6)
    }

    @Test
    fun sortsByOdometerEvenWhenTimestampsAreOutOfOrder() {
        val logs = listOf(
            // Backdated entry added later with a newer timestamp
            entry(3, 1000.0, 4f, timestampMs = 999_999L),
            entry(1, 1200.0, 5f, timestampMs = 100_000L),
            entry(2, 1380.0, 4f, timestampMs = 200_000L)
        )
        val analysis = FuelLogCalculator.analyze(logs)
        assertEquals(2, analysis.validIntervalCount)
        assertEquals(380.0 / 9.0, analysis.avgKmPerL!!, 1e-6)
        assertEquals(45.0, analysis.lastIntervalKmPerL!!, 1e-6)
        assertEquals(1380.0, analysis.entries.first().entity.odometerKm, 1e-6)
    }

    @Test
    fun accumulatesPartialFillsIntoNextFullTankInterval() {
        val logs = listOf(
            entry(1, 1000.0, 5f), // baseline full
            entry(2, 1120.0, 2f, notes = FuelLogCalculator.encodeNote(false, "Highway top-up")),
            entry(3, 1250.0, 3f, notes = FuelLogCalculator.encodeNote(false, "")),
            entry(4, 1400.0, 5f) // closing full: 400 km / (2 + 3 + 5 = 10 L) = 40 km/L
        )
        val analysis = FuelLogCalculator.analyze(logs)
        assertEquals(1, analysis.validIntervalCount)
        assertEquals(40.0, analysis.avgKmPerL!!, 1e-6)
        assertEquals(400.0, analysis.lastIntervalDistanceKm!!, 1e-6)
        assertEquals(10.0, analysis.lastIntervalFuelLiters!!, 1e-6)
        assertEquals(0.0, analysis.pendingPartialLiters, 1e-6)

        val partialRow = analysis.entries.first { it.entity.id == 2L }
        assertFalse(partialRow.isFullTank)
        assertEquals("Highway top-up", partialRow.displayNote)
    }

    @Test
    fun tracksPendingPartialAfterLastFullTankWithoutCorruptingAverage() {
        val logs = listOf(
            entry(1, 1000.0, 5f),
            entry(2, 1200.0, 4f), // 50 km/L
            entry(3, 1300.0, 2f, notes = FuelLogCalculator.encodeNote(false, "Quick splash"))
        )
        val analysis = FuelLogCalculator.analyze(logs)
        assertEquals(1, analysis.validIntervalCount)
        assertEquals(50.0, analysis.avgKmPerL!!, 1e-6)
        assertEquals(2.0, analysis.pendingPartialLiters, 1e-6)
        assertTrue(analysis.entries.first().isPendingPartial)
    }

    @Test
    fun computesCostPerKmAndPredictionCostWhenPriced() {
        val logs = listOf(
            entry(1, 1000.0, 5f, totalCost = 500f),
            entry(2, 1200.0, 4f, totalCost = 400f) // 100/L, 2.00 per km
        )
        val analysis = FuelLogCalculator.analyze(logs)
        assertEquals(2.0, analysis.avgCostPerKm!!, 1e-6)
        val pred = analysis.predictRange(5.0)!!
        assertEquals(250.0, pred.estimatedDistanceKm, 1e-6)
        assertEquals(500.0, pred.estimatedCost!!, 1e-6)
    }

    @Test
    fun validatesBadInputsAndDuplicates() {
        val existing = listOf(entry(1, 1250.0, 4f))

        assertTrue(
            FuelLogCalculator.validateAndBuildEntry("-10", "4", "", true, "", UnitSystem.METRIC, existing)
                is FuelLogCalculator.ValidationResult.Error
        )
        assertTrue(
            FuelLogCalculator.validateAndBuildEntry("1300", "0", "", true, "", UnitSystem.METRIC, existing)
                is FuelLogCalculator.ValidationResult.Error
        )
        assertTrue(
            FuelLogCalculator.validateAndBuildEntry("1300", "4", "-5", true, "", UnitSystem.METRIC, existing)
                is FuelLogCalculator.ValidationResult.Error
        )
        assertTrue(
            FuelLogCalculator.validateAndBuildEntry("1250.0", "4", "", true, "", UnitSystem.METRIC, existing)
                is FuelLogCalculator.ValidationResult.Error
        )

        val ok = FuelLogCalculator.validateAndBuildEntry("1400", "5", "500", false, "Shell", UnitSystem.METRIC, existing)
        assertTrue(ok is FuelLogCalculator.ValidationResult.Valid)
        val saved = (ok as FuelLogCalculator.ValidationResult.Valid).entity
        assertEquals(1400.0, saved.odometerKm, 1e-6)
        assertEquals(5f, saved.liters, 1e-4f)
        assertEquals(100f, saved.pricePerLiter, 1e-4f)
        assertEquals(500f, saved.totalCost, 1e-4f)
        val parsed = FuelLogCalculator.parseNote(saved.notes)
        assertFalse(parsed.isFullTank)
        assertEquals("Shell", parsed.displayNote)
    }

    @Test
    fun convertsImperialInputsAndEfficiencyAccurately() {
        val built = FuelLogCalculator.validateAndBuildEntry(
            odometerInput = "100",
            fuelInput = "2",
            totalCostInput = "10",
            isFullTank = true,
            noteInput = "",
            unitSystem = UnitSystem.IMPERIAL,
            existingLogs = emptyList()
        ) as FuelLogCalculator.ValidationResult.Valid

        assertEquals(160.9344, built.entity.odometerKm, 1e-3)
        assertEquals(7.57082, built.entity.liters.toDouble(), 1e-3)

        val kmPerL = built.entity.odometerKm / built.entity.liters
        val mpg = FuelLogCalculator.kmPerLToDisplayEfficiency(kmPerL, UnitSystem.IMPERIAL)
        assertEquals(50.0, mpg, 1e-2)
    }
}
