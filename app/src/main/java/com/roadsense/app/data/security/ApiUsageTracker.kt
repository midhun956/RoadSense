package com.roadsense.app.data.security

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.time.LocalDate
import java.time.format.DateTimeFormatter

private val Context.usageDataStore: DataStore<Preferences> by preferencesDataStore(name = "roadsense_api_usage")

data class ApiUsageSnapshot(
    val monthKey: String = currentMonthKey(),
    val dayKey: String = currentDayKey(),
    val monthlyRoutesCalls: Int = 0,
    val monthlyPlacesCalls: Int = 0,
    val dailyTotalCalls: Int = 0,
    val monthlyLimit: Int = 5_000,
    val stopAtLimit: Boolean = true,
    val lastErrorSummary: String? = null
) {
    val monthlyTotalCalls: Int
        get() = monthlyRoutesCalls + monthlyPlacesCalls

    val remainingMonthlyCalls: Int
        get() = (monthlyLimit - monthlyTotalCalls).coerceAtLeast(0)

    val usageFraction: Float
        get() = if (monthlyLimit <= 0) 1f else (monthlyTotalCalls.toFloat() / monthlyLimit.toFloat()).coerceIn(0f, 1f)

    val isLimitReached: Boolean
        get() = stopAtLimit && monthlyTotalCalls >= monthlyLimit

    companion object {
        fun currentMonthKey(date: LocalDate = LocalDate.now()): String =
            date.format(DateTimeFormatter.ofPattern("yyyy-MM"))

        fun currentDayKey(date: LocalDate = LocalDate.now()): String =
            date.format(DateTimeFormatter.ISO_LOCAL_DATE)
    }
}

/**
 * Local client-side usage & budget tracker for user-supplied Google Maps Platform API keys.
 * Google Cloud does not expose a client-side endpoint to query remaining billing credit,
 * so this provides a transparent local estimate against the user's configured monthly cap.
 */
class ApiUsageTracker(private val context: Context) {

    private object Keys {
        val MONTH_KEY = stringPreferencesKey("month_key")
        val DAY_KEY = stringPreferencesKey("day_key")
        val MONTHLY_ROUTES = intPreferencesKey("monthly_routes")
        val MONTHLY_PLACES = intPreferencesKey("monthly_places")
        val DAILY_TOTAL = intPreferencesKey("daily_total")
        val MONTHLY_LIMIT = intPreferencesKey("monthly_limit")
        val STOP_AT_LIMIT = booleanPreferencesKey("stop_at_limit")
        val LAST_ERROR = stringPreferencesKey("last_error")
    }

    val usage: Flow<ApiUsageSnapshot> = context.usageDataStore.data.map { prefs ->
        val curMonth = ApiUsageSnapshot.currentMonthKey()
        val curDay = ApiUsageSnapshot.currentDayKey()
        val savedMonth = prefs[Keys.MONTH_KEY] ?: curMonth
        val savedDay = prefs[Keys.DAY_KEY] ?: curDay
        val sameMonth = savedMonth == curMonth
        val sameDay = savedDay == curDay

        ApiUsageSnapshot(
            monthKey = curMonth,
            dayKey = curDay,
            monthlyRoutesCalls = if (sameMonth) (prefs[Keys.MONTHLY_ROUTES] ?: 0) else 0,
            monthlyPlacesCalls = if (sameMonth) (prefs[Keys.MONTHLY_PLACES] ?: 0) else 0,
            dailyTotalCalls = if (sameDay) (prefs[Keys.DAILY_TOTAL] ?: 0) else 0,
            monthlyLimit = (prefs[Keys.MONTHLY_LIMIT] ?: 5_000).coerceIn(100, 1_000_000),
            stopAtLimit = prefs[Keys.STOP_AT_LIMIT] ?: true,
            lastErrorSummary = prefs[Keys.LAST_ERROR]
        )
    }

    suspend fun canMakeRequest(): Boolean {
        val snap = usage.first()
        return !snap.isLimitReached
    }

    suspend fun recordRoutesCall() {
        increment(isRoutes = true)
    }

    suspend fun recordPlacesCall() {
        increment(isRoutes = false)
    }

    private suspend fun increment(isRoutes: Boolean) {
        val curMonth = ApiUsageSnapshot.currentMonthKey()
        val curDay = ApiUsageSnapshot.currentDayKey()
        context.usageDataStore.edit { prefs ->
            val sameMonth = (prefs[Keys.MONTH_KEY] ?: curMonth) == curMonth
            val sameDay = (prefs[Keys.DAY_KEY] ?: curDay) == curDay
            val curRoutes = if (sameMonth) (prefs[Keys.MONTHLY_ROUTES] ?: 0) else 0
            val curPlaces = if (sameMonth) (prefs[Keys.MONTHLY_PLACES] ?: 0) else 0
            val curDaily = if (sameDay) (prefs[Keys.DAILY_TOTAL] ?: 0) else 0

            prefs[Keys.MONTH_KEY] = curMonth
            prefs[Keys.DAY_KEY] = curDay
            if (isRoutes) {
                prefs[Keys.MONTHLY_ROUTES] = curRoutes + 1
            } else {
                prefs[Keys.MONTHLY_PLACES] = curPlaces + 1
            }
            prefs[Keys.DAILY_TOTAL] = curDaily + 1
            prefs.remove(Keys.LAST_ERROR)
        }
    }

    suspend fun recordError(summary: String?) {
        context.usageDataStore.edit { prefs ->
            if (summary.isNullOrBlank()) prefs.remove(Keys.LAST_ERROR)
            else prefs[Keys.LAST_ERROR] = summary
        }
    }

    suspend fun setMonthlyLimit(limit: Int) {
        context.usageDataStore.edit { prefs ->
            prefs[Keys.MONTHLY_LIMIT] = limit.coerceIn(100, 1_000_000)
        }
    }

    suspend fun setStopAtLimit(enabled: Boolean) {
        context.usageDataStore.edit { prefs ->
            prefs[Keys.STOP_AT_LIMIT] = enabled
        }
    }

    suspend fun resetUsage() {
        context.usageDataStore.edit { prefs ->
            prefs[Keys.MONTH_KEY] = ApiUsageSnapshot.currentMonthKey()
            prefs[Keys.DAY_KEY] = ApiUsageSnapshot.currentDayKey()
            prefs[Keys.MONTHLY_ROUTES] = 0
            prefs[Keys.MONTHLY_PLACES] = 0
            prefs[Keys.DAILY_TOTAL] = 0
            prefs.remove(Keys.LAST_ERROR)
        }
    }
}
