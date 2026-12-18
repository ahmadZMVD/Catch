package io.github.ahmadzmvd.catchapp.ui

import android.Manifest
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import io.github.ahmadzmvd.catchapp.ui.components.DownloadTray
import io.github.ahmadzmvd.catchapp.ui.components.UnifiedRowDownloadAction
import io.github.ahmadzmvd.catchapp.ui.components.status
import io.github.ahmadzmvd.catchapp.oem.LaunchResult
import io.github.ahmadzmvd.catchapp.oem.SettingsDestination
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.ahmadzmvd.catchapp.R
import io.github.ahmadzmvd.catchapp.data.local.CapturedSongEntity
import io.github.ahmadzmvd.catchapp.ui.components.LegacyPrototypeWarningCard
import io.github.ahmadzmvd.catchapp.ui.components.MinimalistEmptyLibraryCard
import io.github.ahmadzmvd.catchapp.ui.components.SongActionContextSheet
import io.github.ahmadzmvd.catchapp.ui.components.SystemSetupWizardCard
import io.github.ahmadzmvd.catchapp.ui.theme.LocalBoneTokens
import io.github.ahmadzmvd.catchapp.util.AddedTileOutcome
import io.github.ahmadzmvd.catchapp.util.PersianDownloadBrowserLauncher
import io.github.ahmadzmvd.catchapp.util.SystemPermissionHelper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Primary song history screen for **Catch**:
 * - Consumes `WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)`
 *   plus a proportional top clearance (`>= 20.dp`, `maxHeight * 0.022f`) for display cutouts.
 * - Top bar contains:
 *   - Left: Title **`Catch`** (`24.sp`, `FontWeight.Bold`).
 *   - Right: Search toggle (`Icons.Outlined.Search` / `Close`), Favorites filter (`Icons.Outlined.BookmarkBorder` / `Filled.Bookmark`), and Settings (`Icons.Outlined.Settings`) icon buttons.
 *   - Expandable pinned search field above the hairline divider when search is visible.
 * - Bottom bar anchors the `56.dp` circular `"Catch Now"` action above `WindowInsets.navigationBars`
 *   only when Accessibility is enabled, ensuring zero overlap with the Setup Wizard card.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun SongHistoryScreen(
    uiState: CatchSongUiState,
    viewModel: CatchViewModel,
    simulatedTopCutoutInset: Dp = 0.dp,
    simulatedBottomNavInset: Dp = 0.dp
) {
    val tokens = LocalBoneTokens.current
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var selectedSongIdForContextSheet by rememberSaveable { mutableStateOf<Long?>(null) }
    var showSettingsSheet by rememberSaveable { mutableStateOf(false) }

    val listState = rememberLazyListState()
    var expandedDownloadRowId by rememberSaveable { mutableStateOf<Long?>(null) }
    var expandedBounds by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    LaunchedEffect(listState.isScrollInProgress, uiState.songs, showSettingsSheet, selectedSongIdForContextSheet) {
        if (listState.isScrollInProgress || showSettingsSheet || selectedSongIdForContextSheet != null ||
            uiState.songs.none { it.id == expandedDownloadRowId }) expandedDownloadRowId = null
    }
    BackHandler(enabled = expandedDownloadRowId != null && !showSettingsSheet && selectedSongIdForContextSheet == null) {
        expandedDownloadRowId = null
    }
    val contextSong = selectedSongIdForContextSheet?.let { id ->
        uiState.songs.firstOrNull { it.id == id }
    }
    LaunchedEffect(selectedSongIdForContextSheet, contextSong) {
        if (selectedSongIdForContextSheet != null && contextSong == null) {
            selectedSongIdForContextSheet = null
        }
    }

    BackHandler(
        enabled = expandedDownloadRowId == null && uiState.isSearchVisible && !showSettingsSheet && selectedSongIdForContextSheet == null
    ) {
        focusManager.clearFocus()
        keyboardController?.hide()
        viewModel.dismissSearch()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshSystemHealth()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        viewModel.refreshSystemHealth()
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.backgroundPrimary)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(false, PointerEventPass.Initial)
                    if (expandedBounds?.contains(down.position) != true) expandedDownloadRowId = null
                }
            }
    ) {
        val horizontalMargin = (maxWidth * 0.055f).coerceIn(20.dp, 24.dp)
        val extraTopSafetyClearance = (maxHeight * 0.022f).coerceAtLeast(20.dp)
        val bottomSafetyClearance = (maxHeight * 0.025f).coerceAtLeast(24.dp)

        Scaffold(
            containerColor = tokens.backgroundPrimary,
            contentColor = tokens.textPrimary,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(tokens.surfaceGlass)
                        .windowInsetsPadding(
                            WindowInsets.safeDrawing.only(
                                WindowInsetsSides.Top + WindowInsetsSides.Horizontal
                            )
                        )
                        .padding(
                            top = simulatedTopCutoutInset + extraTopSafetyClearance,
                            start = horizontalMargin,
                            end = horizontalMargin,
                            bottom = 12.dp
                        )
                        .testTag("home_top_header")
                ) {
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            modifier = Modifier
                                .widthIn(max = 680.dp)
                                .fillMaxWidth()
                                .testTag("top_header_optical_row"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = stringResource(R.string.app_name),
                                style = MaterialTheme.typography.headlineMedium.copy(
                                    fontSize = 24.sp,
                                    fontWeight = FontWeight.Bold
                                ),
                                color = tokens.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .testTag("app_header_title")
                            )

                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = {
                                        if (uiState.isSearchVisible) {
                                            focusManager.clearFocus()
                                            keyboardController?.hide()
                                        }
                                        viewModel.toggleSearchVisibility()
                                    },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("search_toggle_button")
                                ) {
                                    Icon(
                                        imageVector = if (uiState.isSearchVisible) Icons.Outlined.Close else Icons.Outlined.Search,
                                        contentDescription = "Search songs",
                                        tint = if (uiState.isSearchVisible) tokens.accentInteractive else tokens.textPrimary,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }

                                IconButton(
                                    onClick = { viewModel.toggleFavoritesOnly() },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("filter_favorites_chip")
                                ) {
                                    Icon(
                                        imageVector = if (uiState.favoritesOnly) Icons.Filled.Bookmark else Icons.Outlined.BookmarkBorder,
                                        contentDescription = "Filter saved favorites",
                                        tint = if (uiState.favoritesOnly) tokens.accentInteractive else tokens.textPrimary,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }

                                IconButton(
                                    onClick = { showSettingsSheet = true },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("open_settings_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Settings,
                                        contentDescription = stringResource(R.string.action_settings),
                                        tint = tokens.textPrimary,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }
                        }
                    }
                    AnimatedVisibility(
                        visible = uiState.isSearchVisible,
                        enter = expandVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeIn(),
                        exit = shrinkVertically() + fadeOut(),
                        modifier = Modifier
                            .widthIn(max = 680.dp)
                            .fillMaxWidth()
                            .align(Alignment.CenterHorizontally)
                    ) {
                        OutlinedTextField(
                            value = uiState.searchQuery,
                            onValueChange = { viewModel.updateSearchQuery(it) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(
                                onSearch = {
                                    focusManager.clearFocus()
                                    keyboardController?.hide()
                                }
                            ),
                            placeholder = {
                                Text(
                                    text = stringResource(R.string.search_placeholder),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = tokens.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Outlined.Search,
                                    contentDescription = null,
                                    tint = tokens.textSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            trailingIcon = {
                                if (uiState.searchQuery.isNotEmpty()) {
                                    IconButton(onClick = { viewModel.updateSearchQuery("") }) {
                                        Icon(
                                            imageVector = Icons.Outlined.Close,
                                            contentDescription = "Clear search",
                                            tint = tokens.textSecondary,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = tokens.cardSurface,
                                unfocusedContainerColor = tokens.cardSurface,
                                focusedBorderColor = tokens.accentPrimary,
                                unfocusedBorderColor = tokens.borderHairline,
                                focusedTextColor = tokens.textPrimary,
                                unfocusedTextColor = tokens.textPrimary
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp)
                                .testTag("song_search_input")
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    HorizontalDivider(thickness = 0.75.dp, color = tokens.borderHairline)
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .widthIn(max = 680.dp)
                        .fillMaxSize()
                        .align(Alignment.TopCenter)
                        .testTag("song_history_lazy_column"),
                    contentPadding = PaddingValues(
                        start = horizontalMargin,
                        end = horizontalMargin,
                        top = 12.dp,
                        bottom = 112.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (uiState.healthStatus.isLegacyPrototypeInstalled) {
                        item(key = "legacy_prototype_warning") {
                            LegacyPrototypeWarningCard(
                                onUninstallLegacyPrototype = {
                                    SystemPermissionHelper.promptUninstallLegacyPrototype(context)
                                }
                            )
                        }
                    }

                    if (!uiState.healthStatus.isGoogleQuickSearchInstalled) {
                        item(key = "google_unavailable") {
                            Text(
                                "Capture unavailable. Install or enable the Google app to use music recognition.",
                                color = tokens.textPrimary, modifier = Modifier.testTag("google_unavailable")
                            )
                        }
                    }

                    item(key = "setup_wizard_card") {
                        AnimatedVisibility(
                            visible = uiState.isSetupCardExpanded || !uiState.healthStatus.isCoreReady,
                            enter = expandVertically(
                                spring(
                                    dampingRatio = Spring.DampingRatioLowBouncy,
                                    stiffness = Spring.StiffnessMediumLow
                                )
                            ) + fadeIn(),
                            exit = shrinkVertically() + fadeOut()
                        ) {
                            SystemSetupWizardCard(
                                uiState = uiState,
                                onRequestAddTile = {
                                    SystemPermissionHelper.requestAddQuickSettingsTile(context) { outcome ->
                                        when (outcome) {
                                            AddedTileOutcome.ADDED,
                                            AddedTileOutcome.ALREADY_ADDED -> {
                                                viewModel.markTileAdded()
                                                Toast.makeText(
                                                    context,
                                                    "Catch tile is ready in Quick Settings",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            }
                                            AddedTileOutcome.DISMISSED_OR_UNSUPPORTED -> {
                                                viewModel.markTileAdded()
                                                Toast.makeText(
                                                    context,
                                                    "Pull down Quick Settings -> Tap Edit (Pencil) -> Add 'Catch'",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            }
                                        }
                                    }
                                },
                                onOpenAppInfoForRestrictedSettings = {
                                    if (SystemPermissionHelper.openSettings(context, SettingsDestination.APP_INFO) ==
                                        LaunchResult.LaunchedPrimary) viewModel.markVisitedAppInfoSettings()
                                },
                                onOpenAccessibilitySettings = {
                                    if (SystemPermissionHelper.openSettings(context, SettingsDestination.ACCESSIBILITY) ==
                                        LaunchResult.LaunchedPrimary) viewModel.markVisitedAccessibilitySettings()
                                },
                                onRequestNotificationPermission = {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                },
                                onRequestBatteryUnrestricted = {
                                    SystemPermissionHelper.openSettings(context, SettingsDestination.BATTERY)
                                },
                                onDismissSetupCard = {
                                    viewModel.setSetupCardExpanded(false)
                                }
                            )
                        }
                    }

                    when {
                        uiState.songs.isNotEmpty() -> {
                            items(
                                items = uiState.songs,
                                key = { song -> song.id }
                            ) { song ->
                                val currentSong by rememberUpdatedState(song)
                                val dismissState = rememberSwipeToDismissBoxState(
                                    confirmValueChange = { value ->
                                        if (value == SwipeToDismissBoxValue.EndToStart) {
                                            expandedDownloadRowId = null
                                            viewModel.deleteSong(currentSong)
                                            true
                                        } else {
                                            false
                                        }
                                    }
                                )
                                LaunchedEffect(song.id) {
                                    if (dismissState.currentValue != SwipeToDismissBoxValue.Settled) {
                                        dismissState.snapTo(SwipeToDismissBoxValue.Settled)
                                    }
                                }

                                LaunchedEffect(dismissState.targetValue) {
                                    if (dismissState.targetValue != SwipeToDismissBoxValue.Settled) expandedDownloadRowId = null
                                }
                                SwipeToDismissBox(
                                    state = dismissState,
                                    enableDismissFromStartToEnd = false,
                                    backgroundContent = {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .clip(RoundedCornerShape(16.dp))
                                                .background(tokens.accentInteractive.copy(alpha = 0.16f))
                                                .padding(horizontal = 20.dp),
                                            contentAlignment = Alignment.CenterEnd
                                        ) {
                                            Icon(
                                                imageVector = Icons.Outlined.DeleteOutline,
                                                contentDescription = "Delete song",
                                                tint = tokens.accentInteractive
                                            )
                                        }
                                    },
                                    modifier = Modifier.animateItem(
                                        fadeInSpec = spring(stiffness = Spring.StiffnessMediumLow),
                                        placementSpec = spring(
                                            dampingRatio = Spring.DampingRatioLowBouncy,
                                            stiffness = Spring.StiffnessMediumLow
                                        )
                                    )
                                ) {
                                    val progress = uiState.acquisitions[song.id] ?: SongAcquisitionProgress()
                                    val expanded = expandedDownloadRowId == song.id
                                    CapturedSongRowCard(
                                        song = song,
                                        isTelegramPaired = uiState.isTelegramDeliveryConfigured,
                                        row = RowAcquisitionUiState(progress, song.id in uiState.savedIds),
                                        expanded = expanded,
                                        modifier = Modifier.onGloballyPositioned {
                                            if (expanded) expandedBounds = it.boundsInRoot()
                                        },
                                        onClickDownloadSearch = {
                                            expandedDownloadRowId = null
                                            PersianDownloadBrowserLauncher.launchPersianDownloadSearch(context, song)
                                        },
                                        onClickActionButton = {
                                            expandedDownloadRowId = if (expanded) null else song.id
                                        },
                                        onSelect = { destination ->
                                            expandedDownloadRowId = null
                                            val stage = progress.stage(destination)
                                            when {
                                                stage.active -> viewModel.cancelAcquisition(AcquisitionKey(song.id, destination))
                                                destination == AcquisitionDestination.LOCAL_DEVICE -> viewModel.requestLocalDownload(song)
                                                !uiState.isTelegramDeliveryConfigured ||
                                                    (stage is io.github.ahmadzmvd.catchapp.music.AcquisitionStage.Failed &&
                                                        stage.authRequired) -> showSettingsSheet = true
                                                else -> viewModel.requestTelegramDelivery(song)
                                            }
                                        },
                                        onLongClickContext = {
                                            selectedSongIdForContextSheet = song.id
                                        }
                                    )
                                }
                            }
                        }

                        uiState.totalCount > 0 -> {
                            item(key = "filtered_empty_state") {
                                Surface(
                                    color = tokens.cardSurface,
                                    shape = RoundedCornerShape(16.dp),
                                    border = BorderStroke(0.75.dp, tokens.borderHairline),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp)
                                        .testTag("filtered_empty_state_card")
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 24.dp, vertical = 28.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Text(
                                            text = "No matching tracks",
                                            style = MaterialTheme.typography.titleLarge,
                                            color = tokens.textPrimary,
                                            textAlign = TextAlign.Center
                                        )
                                        Text(
                                            text = "Try a different query or clear active filters.",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = tokens.textSecondary,
                                            textAlign = TextAlign.Center
                                        )
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Surface(
                                            color = tokens.accentPrimary,
                                            shape = RoundedCornerShape(20.dp),
                                            modifier = Modifier
                                                .heightIn(min = 48.dp)
                                                .clip(RoundedCornerShape(20.dp))
                                                .clickable {
                                                    focusManager.clearFocus()
                                                    keyboardController?.hide()
                                                    viewModel.clearFilters()
                                                }
                                                .testTag("clear_filters_button")
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .heightIn(min = 48.dp)
                                                    .padding(horizontal = 20.dp, vertical = 12.dp),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(
                                                    text = "Clear Filters",
                                                    style = MaterialTheme.typography.labelLarge.copy(
                                                        fontWeight = FontWeight.SemiBold
                                                    ),
                                                    color = tokens.accentOnPrimary
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        else -> {
                            item(key = "empty_library_state") {
                                MinimalistEmptyLibraryCard(
                                    onAddQuickSettingsTile = {
                                        SystemPermissionHelper.requestAddQuickSettingsTile(context) { _ ->
                                            viewModel.markTileAdded()
                                        }
                                    },
                                    onRunSampleCapture = {
                                        viewModel.runDiagnosticSampleCapture()
                                    }
                                )
                            }
                        }
                    }
                }

                if (uiState.lastDeletedSong != null) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .windowInsetsPadding(WindowInsets.navigationBars)
                            .padding(
                                start = horizontalMargin,
                                end = horizontalMargin,
                                bottom = simulatedBottomNavInset + bottomSafetyClearance + 68.dp
                            )
                    ) {
                        Surface(
                            color = tokens.accentPrimary,
                            shape = RoundedCornerShape(24.dp),
                            modifier = Modifier.testTag("undo_delete_banner")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                Text(
                                    text = "Removed \"${uiState.lastDeletedSong.displayTitle}\"",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = tokens.accentOnPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                Text(
                                    text = "Undo",
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                    color = tokens.undoActionColor,
                                    modifier = Modifier
                                        .clickable { viewModel.undoDeleteSong() }
                                        .testTag("undo_delete_button")
                                )
                            }
                        }
                    }
                }

                // Compact 56.dp Circular "Catch Now" Button anchored at the bottom above Navigation Bar.
                // Hidden while Accessibility is not yet enabled so it never overlaps the Setup Wizard card.
                AnimatedVisibility(
                    visible = uiState.healthStatus.isAccessibilityServiceEnabled,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .windowInsetsPadding(WindowInsets.navigationBars)
                        .padding(bottom = simulatedBottomNavInset + bottomSafetyClearance)
                ) {
                    BottomCircularCatchNowButton(
                        isActive = uiState.interceptionSession.isActiveWindow,
                        onCatchNow = { viewModel.triggerCatchSongNow() },
                        onCancelListening = { viewModel.cancelActiveListening() }
                    )
                }
            }
        }
    }

    if (contextSong != null) {
        SongActionContextSheet(
            song = contextSong,
            saved = contextSong.id in uiState.savedIds,
            onDismiss = { selectedSongIdForContextSheet = null },
            onSearchPersianDownload = {
                PersianDownloadBrowserLauncher.launchPersianDownloadSearch(context, contextSong)
                selectedSongIdForContextSheet = null
            },
            onCopySongName = {
                PersianDownloadBrowserLauncher.copySongToClipboard(context, contextSong)
                selectedSongIdForContextSheet = null
            },
            onSearchYouTube = {
                PersianDownloadBrowserLauncher.launchYouTubeSearch(context, contextSong)
                selectedSongIdForContextSheet = null
            },
            onSearchSpotify = {
                PersianDownloadBrowserLauncher.launchSpotifySearch(context, contextSong)
                selectedSongIdForContextSheet = null
            },
            onToggleFavorite = {
                viewModel.toggleFavorite(contextSong)
                selectedSongIdForContextSheet = null
            },
            onToggleDownloaded = {
                viewModel.toggleSongDownloaded(contextSong)
                selectedSongIdForContextSheet = null
            },
            onDeleteEntry = {
                viewModel.deleteSong(contextSong)
                selectedSongIdForContextSheet = null
            }
        )
    }

    if (showSettingsSheet) {
        SettingsBottomSheet(
            uiState = uiState,
            onDismiss = {
                viewModel.clearExportPreview()
                showSettingsSheet = false
            },
            onSelectThemeMode = { viewModel.setThemeMode(it) },
            onToggleMergeDuplicates = { viewModel.setMergeDuplicates(it) },
            onToggleTreeDebugger = { viewModel.setTreeDebuggerEnabled(it) },
            onChangeTimeoutSeconds = { viewModel.setActiveWindowTimeoutSeconds(it) },
            onExportFormat = { viewModel.exportHistory(it) },
            onClearExportPreview = { viewModel.clearExportPreview() },
            onImportJson = { json -> viewModel.importBackupJson(json) {} },
            onRunSampleCapture = { viewModel.runDiagnosticSampleCapture() },
            onClearDiagnosticLogs = { viewModel.clearDiagnosticLogs() },
            onClearAllHistory = { viewModel.clearAllHistory() },
            onSaveTelegramConfig = { relayUrl, botUsername, useOwnBot, customToken, customChatId ->
                viewModel.saveTelegramRelayConfig(
                    relayUrl = relayUrl,
                    botUsername = botUsername,
                    useOwnBot = useOwnBot,
                    customBotToken = customToken,
                    customChatId = customChatId
                )
            },
            onSaveAndConnectTelegramBot = { relayUrl, botUsername, useOwnBot, customToken, customChatId ->
                viewModel.saveAndStartTelegramPairing(
                    relayUrl = relayUrl,
                    botUsername = botUsername,
                    useOwnBot = useOwnBot,
                    customBotToken = customToken,
                    customChatId = customChatId
                ) { deepLinkUrl ->
                    runCatching {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(deepLinkUrl)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(intent)
                    }
                }
            },
            onConnectTelegramBot = {
                viewModel.startTelegramPairing { deepLinkUrl ->
                    runCatching {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(deepLinkUrl)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(intent)
                    }
                }
            },
            onDisconnectTelegram = { viewModel.disconnectTelegram() }
        )
    }
}

/**
 * Apple-minimalist `56.dp` Circular `"Catch Now"` Button anchored at the bottom of the Home Screen.
 * Maintains exact `56.dp x 56.dp` layout bounds while rendering a concentric pulse ring via `drawBehind`
 * when active/listening.
 */
@Composable
fun BottomCircularCatchNowButton(
    isActive: Boolean,
    onCatchNow: () -> Unit,
    onCancelListening: () -> Unit
) {
    val tokens = LocalBoneTokens.current
    val pulseTransition = rememberInfiniteTransition(label = "circularCatchPulse")
    val pulseRadiusFactor by pulseTransition.animateFloat(
        initialValue = 1.0f,
        targetValue = 1.32f,
        animationSpec = infiniteRepeatable(
            animation = tween(900),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulseRadiusFactor"
    )
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 0.55f,
        targetValue = 0.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(900),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulseAlpha"
    )

    val ringColor = tokens.accentInteractive

    Surface(
        color = if (isActive) tokens.accentInteractive else tokens.accentPrimary,
        shape = CircleShape,
        border = BorderStroke(1.dp, if (isActive) tokens.accentInteractive else tokens.borderHairline),
        shadowElevation = 6.dp,
        modifier = Modifier
            .size(56.dp)
            .drawBehind {
                if (isActive) {
                    drawCircle(
                        color = ringColor.copy(alpha = pulseAlpha),
                        radius = (size.minDimension / 2f) * pulseRadiusFactor,
                        style = Stroke(width = 3.dp.toPx())
                    )
                }
            }
            .clip(CircleShape)
            .clickable {
                if (isActive) onCancelListening() else onCatchNow()
            }
            .semantics {
                contentDescription = if (isActive) {
                    "Stop Circle to Search listening"
                } else {
                    "Catch Now via Circle to Search"
                }
            }
            .testTag("catch_now_button")
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (isActive) Icons.Outlined.Close else Icons.Outlined.GraphicEq,
                contentDescription = null,
                tint = tokens.accentOnPrimary,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CapturedSongRowCard(
    song: CapturedSongEntity,
    isTelegramPaired: Boolean = false,
    onClickDownloadSearch: () -> Unit,
    onLongClickContext: () -> Unit,
    onClickActionButton: () -> Unit,
    onSelect: (AcquisitionDestination) -> Unit,
    expanded: Boolean,
    row: RowAcquisitionUiState = RowAcquisitionUiState(),
    modifier: Modifier = Modifier
) {
    val tokens = LocalBoneTokens.current
    val cardBg = if (song.isDownloaded) tokens.cardDownloadedSurface else tokens.cardSurface
    val titleColor = if (song.isDownloaded) tokens.textDownloadedPrimary else tokens.textPrimary
    val metaColor = if (song.isDownloaded) tokens.textDownloadedSecondary else tokens.textSecondary
    val badgeTint = if (song.isFavorite) tokens.accentInteractive else titleColor

    val relativeTime = remember(song.capturedAtEpochMillis) {
        formatRelativeTimestamp(song.capturedAtEpochMillis)
    }
    val sourceLabel = remember(song.sourceAppPackage) {
        SystemPermissionHelper.formatSourceAppName(song.sourceAppPackage)
    }
    val subtitleLine = remember(song.displayArtist, relativeTime, sourceLabel, song.captureCount) {
        buildString {
            append(song.displayArtist)
            append(" \u2022 ")
            append(relativeTime)
            if (!song.sourceAppPackage.isNullOrBlank()) {
                append(" \u2022 ")
                append(sourceLabel)
            }
            if (song.captureCount > 1) {
                append(" \u00D7")
                append(song.captureCount)
            }
        }
    }

    val marker = if (row.saved) "Saved" else if (song.isDownloaded) "Marked" else null
    val delivered = if (song.telegramDeliveryState == CapturedSongEntity.TELEGRAM_STATE_DELIVERED)
        "Telegram delivered" else null
    val status = AcquisitionDestination.entries.firstOrNull { row.progress.stage(it).active }
        ?.let { row.progress.status(it) }
    Surface(
        color = cardBg,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(0.75.dp, tokens.borderHairline),
        shadowElevation = 0.dp,
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .combinedClickable(
                onClick = onClickDownloadSearch,
                onLongClick = onLongClickContext
            )
            .semantics {
                contentDescription = "${song.displayTitle} by ${song.displayArtist}. Tap to search download."
            }
            .testTag("song_item_card_${song.id}")
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(tokens.iconBadgeSurface),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.MusicNote,
                        contentDescription = null,
                        tint = badgeTint,
                        modifier = Modifier.size(18.dp)
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = song.displayTitle,
                        modifier = Modifier.testTag("title_${song.id}"),
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-0.3).sp
                        ),
                        color = titleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = listOfNotNull(status, marker, delivered, subtitleLine).joinToString(" \u2022 "),
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Normal
                        ),
                        color = metaColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(modifier = Modifier.width(4.dp))

                UnifiedRowDownloadAction(song.id, song.displayTitle, row.progress, expanded, onClickActionButton)
            }
            DownloadTray(song.id, expanded, isTelegramPaired, row.progress, onSelect)
        }
    }
}

fun formatRelativeTimestamp(epochMillis: Long, nowMillis: Long = System.currentTimeMillis()): String {
    val diffMs = abs(nowMillis - epochMillis)
    val seconds = diffMs / 1000L
    val minutes = seconds / 60L
    val hours = minutes / 60L
    val days = hours / 24L

    return when {
        seconds < 45L -> "Just now"
        minutes < 60L -> "${minutes}m ago"
        hours < 24L -> "${hours}h ago"
        days == 1L -> "Yesterday"
        days < 7L -> "${days}d ago"
        else -> SimpleDateFormat("MMM d", Locale.US).format(Date(epochMillis))
    }
}
