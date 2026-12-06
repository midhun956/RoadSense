package com.roadsense.app.ui.navigation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MergeType
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Directions
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.RoundaboutLeft
import androidx.compose.material.icons.outlined.RoundaboutRight
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Straight
import androidx.compose.material.icons.outlined.TurnLeft
import androidx.compose.material.icons.outlined.TurnRight
import androidx.compose.material.icons.outlined.TurnSharpLeft
import androidx.compose.material.icons.outlined.TurnSharpRight
import androidx.compose.material.icons.outlined.TurnSlightLeft
import androidx.compose.material.icons.outlined.TurnSlightRight
import androidx.compose.material.icons.outlined.UTurnLeft
import androidx.compose.material.icons.outlined.UTurnRight
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.roadsense.app.RoadSenseContainer
import com.roadsense.app.core.model.GnssState
import com.roadsense.app.core.model.UnitSystem
import com.roadsense.app.core.model.VehicleType
import com.roadsense.app.core.navigation.NavApiResult
import com.roadsense.app.core.navigation.NavManeuver
import com.roadsense.app.core.navigation.NavigationStatus
import com.roadsense.app.core.navigation.NavigationUiState
import com.roadsense.app.core.navigation.PlaceSuggestion
import com.roadsense.app.core.navigation.RouteGeometry
import com.roadsense.app.core.navigation.PlaceCategory
import com.roadsense.app.core.navigation.PlaceNames
import com.roadsense.app.core.navigation.SharedDestination
import android.content.ClipboardManager
import androidx.compose.ui.platform.LocalContext
import com.roadsense.app.data.prefs.UserSettings
import com.roadsense.app.ui.theme.LocalRoadSensePalette
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID

/**
 * Google Maps-style turn-by-turn navigation & Places search overlay
 * with search loading state, recent search history, and quick category chips.
 */
@Composable
fun NavigationTopOverlay(
    onImportDestination: (String) -> Unit,
    container: RoadSenseContainer,
    gnss: GnssState,
    settings: UserSettings,
    navState: NavigationUiState,
    modifier: Modifier = Modifier
) {
    val palette = LocalRoadSensePalette.current
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val context = LocalContext.current
    val hasKey by container.apiKeyVault.hasKey.collectAsStateWithLifecycle()
    val recentSearches by container.settingsRepository.recentSearches.collectAsStateWithLifecycle(emptyList())
    val googleActive = settings.googleNavigationEnabled && hasKey && container.googleMapAvailable

    var searchExpanded by remember { mutableStateOf(false) }
    var googleSearchFailed by remember(searchExpanded, googleActive) { mutableStateOf(false) }
    val useGoogleSearch = googleActive && !googleSearchFailed
    var query by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf<PlaceCategory?>(null) }
    var forceSearchTrigger by remember { mutableIntStateOf(0) }
    val sessionToken = remember(searchExpanded) { UUID.randomUUID().toString() }
    var suggestions by remember { mutableStateOf<List<PlaceSuggestion>>(emptyList()) }
    var isSearching by remember { mutableStateOf(false) }
    var hasSearchedQuery by remember { mutableStateOf(false) }
    var searchStatus by remember { mutableStateOf<String?>(null) }
    val importable = remember(query) { SharedDestination.looksLikeLocation(query) }

    fun submitSearch() {
        keyboard?.hide()
        if (importable) onImportDestination(query) else forceSearchTrigger++
    }

    val waitingForLocation = selectedCategory != null && !gnss.hasPosition
    LaunchedEffect(query, searchExpanded, useGoogleSearch, forceSearchTrigger, selectedCategory, gnss.hasPosition) {
        suggestions = emptyList()
        hasSearchedQuery = false
        if (!searchExpanded || query.trim().length < 2) {
            suggestions = emptyList()
            isSearching = false
            hasSearchedQuery = false
            searchStatus = null
            return@LaunchedEffect
        }
        if (waitingForLocation) {
            isSearching = false
            searchStatus = "Waiting for location…"
            return@LaunchedEffect
        }
        if (importable) {
            isSearching = false
            searchStatus = null
            return@LaunchedEffect
        }
        isSearching = useGoogleSearch || forceSearchTrigger > 0
        searchStatus = null
        if (useGoogleSearch && forceSearchTrigger == 0) {
            delay(420L)
        }
        val biasLat = if (gnss.hasPosition) gnss.latitude else null
        val biasLon = if (gnss.hasPosition) gnss.longitude else null

        val category = selectedCategory
        val localSuggestions = if (!useGoogleSearch && category == null) {
            val wanted = PlaceNames.key(query)
            val history = recentSearches.filter { PlaceNames.nameScore(wanted, it.primaryText) != Int.MAX_VALUE }
                .map { place ->
                    val distance = if (biasLat != null && biasLon != null && place.lat != null && place.lon != null)
                        RouteGeometry.haversineMeters(biasLat, biasLon, place.lat, place.lon).toInt() else null
                    place.copy(distanceMeters = distance)
                }
            suggestions = PlaceNames.merge(query, history)
            if (forceSearchTrigger == 0) delay(120L)
            val towns = container.freeOsmClient.townSuggestions(query, biasLat, biasLon)
            PlaceNames.merge(query, towns + history)
        } else emptyList()
        if (!useGoogleSearch) {
            suggestions = localSuggestions
            if (forceSearchTrigger == 0) {
                if (biasLat != null && biasLon != null && ',' !in query && query.trim().length in 3..80) {
                    // Show local matches first while the rider finishes typing before a tile lookup.
                    delay(300L)
                    val near = container.freeOsmClient.nearbyBusinessSuggestions(query, biasLat, biasLon)
                    if (near is NavApiResult.Success) suggestions = PlaceNames.merge(query, localSuggestions + near.data)
                }
                hasSearchedQuery = true
                return@LaunchedEffect
            }
        }
        if (useGoogleSearch) {
            val response = if (category != null && biasLat != null && biasLon != null)
                container.googleRoutesClient.searchNearbyPlaces(biasLat, biasLon, category = category)
            else container.googleRoutesClient.autocompletePlaces(query, biasLat, biasLon, sessionToken)
            when (val res = response) {
                is NavApiResult.Success -> {
                    suggestions = res.data
                    searchStatus = null
                    if (category == null && res.data.isEmpty() && forceSearchTrigger > 0) googleSearchFailed = true
                }
                is NavApiResult.InvalidKey, is NavApiResult.QuotaExhausted, is NavApiResult.NetworkError ->
                    googleSearchFailed = true
                is NavApiResult.NoRoute -> searchStatus = res.message
            }
        } else {
            val response = if (category != null && biasLat != null && biasLon != null)
                container.freeOsmClient.searchCategory(category, biasLat, biasLon)
            else container.freeOsmClient.searchPlaces(query, biasLat, biasLon) { matches ->
                suggestions = PlaceNames.merge(query, suggestions + matches)
            }
            when (val osm = response) {
                is NavApiResult.Success -> {
                    suggestions = if (category == null) PlaceNames.merge(query, localSuggestions + osm.data) else osm.data
                    searchStatus = null
                }
                is NavApiResult.NetworkError -> searchStatus = osm.message
                else -> searchStatus = "Search unavailable"
            }
        }
        isSearching = false
        hasSearchedQuery = true
    }

    fun launchPlaceNavigation(item: PlaceSuggestion) {
        keyboard?.hide()
        if (item.lat != null && item.lon != null) {
            searchExpanded = false
            selectedCategory = null
            query = ""
            suggestions = emptyList()
            scope.launch { container.settingsRepository.addRecentSearch(item) }
            container.navigationEngine.startNavigationTo(
                destLat = item.lat,
                destLon = item.lon,
                destName = item.primaryText,
                isTwoWheeler = settings.vehicleType == VehicleType.TWO_WHEELER,
                preferGoogle = googleActive
            )
        } else {
            isSearching = true
            scope.launch {
                when (val det = container.googleRoutesClient.fetchPlaceDetails(item.placeId, sessionToken)) {
                    is NavApiResult.Success -> {
                        val p = det.data
                        if (p.lat != null && p.lon != null) {
                            container.settingsRepository.addRecentSearch(p)
                            searchExpanded = false
                            query = ""
                            suggestions = emptyList()
                            container.navigationEngine.startNavigationTo(
                                destLat = p.lat,
                                destLon = p.lon,
                                destName = p.primaryText,
                                isTwoWheeler = settings.vehicleType == VehicleType.TWO_WHEELER,
                                preferGoogle = googleActive
                            )
                        }
                    }
                    is NavApiResult.InvalidKey -> searchStatus = det.message
                    is NavApiResult.QuotaExhausted -> searchStatus = det.message
                    is NavApiResult.NetworkError -> searchStatus = det.message
                    is NavApiResult.NoRoute -> searchStatus = det.message
                }
                isSearching = false
            }
        }
    }

    Column(
        modifier = modifier.fillMaxWidth().padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        when (navState.status) {
            NavigationStatus.NAVIGATING,
            NavigationStatus.REROUTING,
            NavigationStatus.COMPUTING_ROUTE,
            NavigationStatus.ARRIVED -> {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (navState.status == NavigationStatus.ARRIVED) Color(0xFF14532D) else Color(0xFF111827).copy(alpha = 0.94f),
                    shadowElevation = 6.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (navState.status == NavigationStatus.COMPUTING_ROUTE || navState.status == NavigationStatus.REROUTING) {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth(),
                                color = palette.accent
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = maneuverIcon(navState.currentManeuver),
                                contentDescription = navState.currentManeuver.name,
                                tint = palette.accent,
                                modifier = Modifier.size(36.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (navState.status == NavigationStatus.COMPUTING_ROUTE) "Routing…"
                                    else formatDistance(navState.distanceToNextTurnMeters, settings.unitSystem),
                                    fontSize = 22.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White
                                )
                                Text(
                                    text = navState.currentInstruction.ifEmpty { navState.statusMessage ?: "" },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = Color(0xFFE2E8F0),
                                    maxLines = 2
                                )
                            }
                            IconButton(onClick = { container.navigationEngine.stopNavigation() }) {
                                Icon(Icons.Outlined.Close, contentDescription = "End navigation", tint = Color(0xFF94A3B8))
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (navState.nextManeuver != null) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("Then", style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                    Icon(
                                        imageVector = maneuverIcon(navState.nextManeuver),
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            } else {
                                Spacer(modifier = Modifier.size(1.dp))
                            }
                            Text(
                                text = when {
                                    navState.activeRoute?.travelMode == "OSM_DRIVE" -> "OSRM · Driving"
                                    navState.isTwoWheelerRoute -> "TWO-WHEELER"
                                    else -> "CAR"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.accent
                            )
                        }

                        navState.statusMessage?.let { msg ->
                            if (navState.status != NavigationStatus.COMPUTING_ROUTE) {
                                Text(msg, style = MaterialTheme.typography.labelSmall, color = palette.warning)
                            }
                        }
                        navState.activeRoute?.takeIf { it.accessDistanceMeters >= 50 }?.let { route ->
                            Text("Road access · ${formatDistance(route.accessDistanceMeters, settings.unitSystem)} from the selected point",
                                style = MaterialTheme.typography.labelSmall, color = Color(0xFFE2E8F0))
                        }
                    }
                }
            }

            NavigationStatus.IDLE,
            NavigationStatus.ERROR_FALLBACK -> {
                if (navState.status == NavigationStatus.ERROR_FALLBACK && navState.statusMessage != null) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = Color(0xFF7F1D1D).copy(alpha = 0.92f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = navState.statusMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = Color.White,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { container.navigationEngine.stopNavigation() }) {
                                Text("Dismiss", color = palette.accent)
                            }
                        }
                    }
                }

                if (!searchExpanded) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            onClick = {
                                forceSearchTrigger = 0
                                searchExpanded = true
                            },
                            shape = RoundedCornerShape(28.dp),
                            color = palette.surface,
                            border = BorderStroke(1.dp, palette.border),
                            shadowElevation = 3.dp,
                            modifier = Modifier.weight(1f)
                        ) {
                            Row(
                                modifier = Modifier.heightIn(min = 48.dp).padding(horizontal = 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(Icons.Outlined.Search, contentDescription = null, tint = palette.accent)
                                Text(
                                    text = "Search places",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.textSecondary
                                )
                            }
                        }
                        if (googleActive) {
                            Surface(
                                shape = RoundedCornerShape(24.dp),
                                color = palette.surface,
                                shadowElevation = 4.dp,
                                modifier = Modifier.clickable {
                                    if (gnss.hasPosition) {
                                        if (navState.nearbyPlaces.isEmpty()) {
                                            container.navigationEngine.loadNearbyPlaces(gnss.latitude, gnss.longitude)
                                        } else {
                                            container.navigationEngine.clearNearbyPlaces()
                                        }
                                    }
                                }
                            ) {
                                Icon(
                                    Icons.Outlined.Place,
                                    contentDescription = "Toggle nearby places",
                                    tint = if (navState.nearbyPlaces.isNotEmpty()) palette.accent else palette.textSecondary,
                                    modifier = Modifier.size(48.dp).padding(12.dp)
                                )
                            }
                        }
                    }
                } else {
                    val focus = remember { FocusRequester() }
                    LaunchedEffect(Unit) { focus.requestFocus() }
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = palette.surface,
                        border = BorderStroke(1.dp, palette.border),
                        shadowElevation = 4.dp,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            OutlinedTextField(
                                value = query,
                                onValueChange = {
                                    query = it
                                    selectedCategory = null
                                    forceSearchTrigger = 0
                                },
                                placeholder = { Text("Search places", maxLines = 1) },
                                shape = RoundedCornerShape(24.dp),
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = { submitSearch() }),
                                leadingIcon = {
                                    IconButton(
                                        enabled = query.trim().length >= 2 && !isSearching,
                                        onClick = { submitSearch() }
                                    ) {
                                        Icon(if (importable) Icons.Outlined.Directions else Icons.Outlined.Search,
                                            contentDescription = if (importable) "Review destination" else "Search",
                                            tint = palette.accent)
                                    }
                                },
                                trailingIcon = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (query.isBlank()) {
                                            IconButton(onClick = {
                                                keyboard?.hide()
                                                val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
                                                val item = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
                                                onImportDestination(item?.text?.toString() ?: item?.uri?.toString().orEmpty())
                                            }) {
                                                Icon(Icons.Outlined.ContentPaste, contentDescription = "Paste Maps link or coordinates")
                                            }
                                        }
                                        IconButton(onClick = {
                                            if (query.isNotEmpty()) {
                                                query = ""
                                                selectedCategory = null
                                                suggestions = emptyList()
                                            } else {
                                                keyboard?.hide()
                                                searchExpanded = false
                                            }
                                        }) {
                                            Icon(Icons.Outlined.Close, contentDescription = if (query.isEmpty()) "Close search" else "Clear search")
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().focusRequester(focus)
                            )

                            if (isSearching) {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth(),
                                    color = palette.accent
                                )
                            }
                            if (query.trim().length < 2 || selectedCategory != null) {
                                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    PlaceCategory.entries.forEach { cat ->
                                        FilterChip(
                                            selected = selectedCategory == cat,
                                            shape = RoundedCornerShape(18.dp),
                                            onClick = {
                                                selectedCategory = cat
                                                query = cat.label
                                                forceSearchTrigger++
                                                keyboard?.hide()
                                            },
                                            label = { Text(cat.label, style = MaterialTheme.typography.labelSmall) }
                                        )
                                    }
                                }
                            }

                            searchStatus?.let {
                                Text(it, style = MaterialTheme.typography.labelSmall, color = palette.warning)
                            }

                            if (suggestions.isNotEmpty()) {
                                LazyColumn(modifier = Modifier.heightIn(max = 220.dp)) {
                                    items(suggestions, key = { it.placeId }) { item ->
                                        PlaceRowItem(
                                            item = item,
                                            isHistory = false,
                                            gnss = gnss,
                                            unitSystem = settings.unitSystem,
                                            onClick = { launchPlaceNavigation(item) }
                                        )
                                        HorizontalDivider(color = palette.border)
                                    }
                                }
                                val credits = remember(suggestions, useGoogleSearch) {
                                    listOfNotNull(
                                        "© GeoNames · CC BY 4.0".takeIf { suggestions.any { p -> p.placeId.startsWith("town_") } },
                                        "© OpenStreetMap contributors".takeIf { !useGoogleSearch && suggestions.any { p -> p.placeId.startsWith("osm_") } }
                                    ).joinToString(" · ")
                                }
                                if (credits.isNotEmpty()) Text(credits, style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
                            } else if (hasSearchedQuery && !isSearching && searchStatus == null) {
                                if (!useGoogleSearch && forceSearchTrigger == 0) {
                                    TextButton(onClick = { submitSearch() }) { Text("Search wider") }
                                } else Text(
                                    text = if (selectedCategory != null) "No nearby matches" else "No matches",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.textSecondary,
                                    modifier = Modifier.padding(vertical = 6.dp)
                                )
                            } else if (query.trim().length < 2 && recentSearches.isNotEmpty()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Recent", style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
                                    TextButton(onClick = { scope.launch { container.settingsRepository.clearSearchHistory() } }) {
                                        Text("Clear", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                                LazyColumn(modifier = Modifier.heightIn(max = 190.dp)) {
                                    items(recentSearches, key = { it.placeId }) { item ->
                                        PlaceRowItem(
                                            item = item,
                                            isHistory = true,
                                            gnss = gnss,
                                            unitSystem = settings.unitSystem,
                                            onClick = { launchPlaceNavigation(item) },
                                            onRemoveHistory = {
                                                scope.launch { container.settingsRepository.removeRecentSearch(item.placeId) }
                                            }
                                        )
                                        HorizontalDivider(color = palette.border)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaceRowItem(
    item: PlaceSuggestion,
    isHistory: Boolean,
    gnss: GnssState,
    unitSystem: UnitSystem,
    onClick: () -> Unit,
    onRemoveHistory: (() -> Unit)? = null
) {
    val palette = LocalRoadSensePalette.current
    val distM = item.distanceMeters ?: if (gnss.hasPosition && item.lat != null && item.lon != null) {
        RouteGeometry.haversineMeters(gnss.latitude, gnss.longitude, item.lat, item.lon).toInt()
    } else null

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = if (isHistory) Icons.Outlined.History else Icons.Outlined.Place,
            contentDescription = null,
            tint = if (isHistory) palette.textSecondary else palette.accent,
            modifier = Modifier.size(18.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = item.primaryText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                distM?.let { dm ->
                    Text(
                        text = formatDistance(dm, unitSystem),
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.accent
                    )
                }
            }
            if (item.secondaryText.isNotEmpty()) {
                Text(item.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall, color = palette.textSecondary)
            }
        }
        if (onRemoveHistory != null) {
            IconButton(onClick = onRemoveHistory, modifier = Modifier.size(28.dp)) {
                Icon(Icons.Outlined.Close, contentDescription = "Remove", tint = palette.textSecondary, modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
fun NavigationBottomEtaPill(
    navState: NavigationUiState,
    unitSystem: UnitSystem,
    onStop: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalRoadSensePalette.current
    if (navState.status != NavigationStatus.NAVIGATING &&
        navState.status != NavigationStatus.REROUTING &&
        navState.status != NavigationStatus.ARRIVED
    ) return

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF111827).copy(alpha = 0.94f),
        shadowElevation = 6.dp,
        modifier = modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                Text(
                    text = if (navState.status == NavigationStatus.ARRIVED) "Arrived"
                    else formatDurationMin(navState.remainingDurationSeconds),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (navState.trafficDelaySeconds > 120) palette.warning else palette.normal
                )
                val isOsm = navState.activeRoute?.travelMode?.startsWith("OSM_") == true
                val sourceTag = if (isOsm) " · OSM Est." else " · Google Traffic"
                val delayTxt = if (navState.trafficDelaySeconds > 60) " • +${navState.trafficDelaySeconds / 60}m delay" else ""
                Text(
                    text = "${formatDistance(navState.remainingDistanceMeters, unitSystem)}$delayTxt$sourceTag",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFCBD5E1),
                    maxLines = 1
                )
            }
            Button(
                onClick = onStop,
                colors = ButtonDefaults.buttonColors(containerColor = palette.critical, contentColor = Color.White),
                shape = RoundedCornerShape(10.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 18.dp, vertical = 8.dp)
            ) {
                Text("End", fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
            }
        }
    }
}

private fun maneuverIcon(maneuver: NavManeuver): ImageVector = when (maneuver) {
    NavManeuver.TURN_LEFT -> Icons.Outlined.TurnLeft
    NavManeuver.TURN_RIGHT -> Icons.Outlined.TurnRight
    NavManeuver.TURN_SLIGHT_LEFT, NavManeuver.FORK_LEFT, NavManeuver.RAMP_LEFT -> Icons.Outlined.TurnSlightLeft
    NavManeuver.TURN_SLIGHT_RIGHT, NavManeuver.FORK_RIGHT, NavManeuver.RAMP_RIGHT -> Icons.Outlined.TurnSlightRight
    NavManeuver.TURN_SHARP_LEFT -> Icons.Outlined.TurnSharpLeft
    NavManeuver.TURN_SHARP_RIGHT -> Icons.Outlined.TurnSharpRight
    NavManeuver.ROUNDABOUT_LEFT -> Icons.Outlined.RoundaboutLeft
    NavManeuver.ROUNDABOUT_RIGHT -> Icons.Outlined.RoundaboutRight
    NavManeuver.UTURN_LEFT -> Icons.Outlined.UTurnLeft
    NavManeuver.UTURN_RIGHT -> Icons.Outlined.UTurnRight
    NavManeuver.MERGE -> Icons.AutoMirrored.Outlined.MergeType
    NavManeuver.STRAIGHT, NavManeuver.DEPART -> Icons.Outlined.Straight
    NavManeuver.ARRIVE -> Icons.Outlined.Flag
    NavManeuver.UNKNOWN -> Icons.Outlined.Directions
}

private fun formatDistance(meters: Int, unitSystem: UnitSystem): String {
    return if (unitSystem == UnitSystem.IMPERIAL) {
        val feet = meters * 3.28084
        if (feet < 1000) String.format(Locale.US, "%.0f ft", feet)
        else String.format(Locale.US, "%.1f mi", meters / 1609.34)
    } else {
        if (meters < 1000) "$meters m"
        else String.format(Locale.US, "%.1f km", meters / 1000.0)
    }
}

private fun formatDurationMin(seconds: Int): String {
    val mins = (seconds / 60).coerceAtLeast(1)
    return if (mins < 60) "$mins min" else "${mins / 60}h ${mins % 60}m"
}
