package com.example.orgclock.ui.app

import android.Manifest
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.orgclock.data.OrgFileEntry
import com.example.orgclock.domain.ClockMutationResult
import com.example.orgclock.model.ClosedClockEntry
import com.example.orgclock.model.HeadingPath
import com.example.orgclock.model.HeadingViewItem
import com.example.orgclock.notification.NotificationDisplayMode
import com.example.orgclock.presentation.RootReference
import com.example.orgclock.sync.ClockEventStoreSnapshot
import com.example.orgclock.sync.PeerRegistrationRequest
import com.example.orgclock.sync.PeerProbeResult
import com.example.orgclock.sync.SyncIntegrationSnapshot
import com.example.orgclock.template.RootScheduleConfig
import com.example.orgclock.template.TemplateAutoGenerationRuntimeState
import com.example.orgclock.template.TemplateFileStatus
import com.example.orgclock.template.TemplateSyncOutcome
import com.example.orgclock.ui.store.OrgClockStore
import com.example.orgclock.ui.perf.PerformanceMonitor
import com.example.orgclock.ui.state.OrgClockUiAction
import com.example.orgclock.ui.state.OrgClockUiState
import com.example.orgclock.ui.state.Screen
import com.example.orgclock.ui.viewmodel.OrgClockViewModel
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

data class OrgClockRouteDependencies(
    val loadSavedRootReference: () -> RootReference?,
    val saveSavedRootReference: suspend (RootReference) -> Unit,
    val openRoot: suspend (RootReference) -> Result<Unit>,
    val listFiles: suspend () -> Result<List<OrgFileEntry>>,
    val listTemplateCandidateFiles: suspend () -> Result<List<OrgFileEntry>>,
    val listFilesWithOpenClock: suspend () -> Result<Set<String>>,
    val listHeadings: suspend (String) -> Result<List<HeadingViewItem>>,
    val startClock: suspend (String, HeadingPath) -> Result<ClockMutationResult>,
    val stopClock: suspend (String, HeadingPath) -> Result<ClockMutationResult>,
    val cancelClock: suspend (String, HeadingPath) -> Result<ClockMutationResult>,
    val listClosedClocks: suspend (String, HeadingPath) -> Result<List<ClosedClockEntry>>,
    val editClosedClock: suspend (String, HeadingPath, Int, ZonedDateTime, ZonedDateTime) -> Result<Unit>,
    val deleteClosedClock: suspend (String, HeadingPath, Int) -> Result<Unit>,
    val createL1Heading: suspend (String, String, Boolean) -> Result<Unit>,
    val createL2Heading: suspend (String, HeadingPath, String, Boolean) -> Result<Unit>,
    val loadNotificationEnabled: () -> Boolean,
    val saveNotificationEnabled: (Boolean) -> Unit,
    val loadNotificationDisplayMode: () -> NotificationDisplayMode,
    val saveNotificationDisplayMode: (NotificationDisplayMode) -> Unit,
    val notificationPermissionGrantedProvider: () -> Boolean,
    val loadRootScheduleConfig: (RootReference) -> RootScheduleConfig,
    val loadTemplateFileStatus: suspend (RootScheduleConfig) -> TemplateFileStatus,
    val loadTemplateAutoGenerationFailure: (RootReference) -> String?,
    val loadAutoGenerationRuntimeState: suspend (RootReference) -> TemplateAutoGenerationRuntimeState,
    val saveRootScheduleConfig: suspend (RootScheduleConfig) -> Unit,
    val syncRootScheduleConfig: suspend (RootScheduleConfig) -> Unit,
    val runAutoGenerationCatchUp: suspend (RootReference) -> Unit,
    val syncTemplateTaggedHeading: suspend (String) -> Result<Boolean> = { Result.success(false) },
    val syncTemplateNow: suspend () -> Result<TemplateSyncOutcome> = {
        Result.failure(UnsupportedOperationException("template sharing unavailable"))
    },
    val syncNotificationService: (Boolean, NotificationDisplayMode) -> Unit,
    val stopNotificationService: () -> Unit,
    val openAppNotificationSettings: () -> Unit,
    val syncSnapshotFlow: StateFlow<SyncIntegrationSnapshot> = MutableStateFlow(SyncIntegrationSnapshot()),
    val clockEventSyncSnapshotFlow: StateFlow<ClockEventStoreSnapshot> = OrgClockStore.NO_CLOCK_EVENT_SYNC_SNAPSHOT_FLOW,
    val syncPairTrustedPeer: suspend (PeerRegistrationRequest) -> PeerProbeResult = { request ->
        PeerProbeResult(peerId = request.peerId, reachable = false, checkedAtEpochMs = 0L, reason = "sync unavailable")
    },
    val syncEnableStandardMode: suspend () -> Unit = {},
    val syncEnableActiveMode: suspend () -> Unit = {},
    val syncStopRuntime: suspend () -> Unit = {},
    val syncFlushNow: suspend () -> Unit = {},
    val syncSetEnabled: suspend (Boolean) -> Unit = {},
    val syncSetDefaultPeerId: suspend (String) -> Unit = {},
    val syncListTrustedPeers: () -> List<String> = { emptyList() },
    val syncAddTrustedPeer: suspend (String) -> PeerProbeResult = { peerId ->
        PeerProbeResult(
            peerId = peerId,
            reachable = false,
            checkedAtEpochMs = 0L,
            reason = "sync integration unavailable",
        )
    },
    val syncRevokePeer: suspend (String) -> Unit = {},
    val syncProbePeer: suspend (String) -> PeerProbeResult = { peerId ->
        PeerProbeResult(
            peerId = peerId,
            reachable = false,
            checkedAtEpochMs = 0L,
            reason = "sync integration unavailable",
        )
    },
    val syncFeatureEnabled: Boolean = false,
    val syncDebugEnabled: Boolean = false,
    val nowProvider: () -> ZonedDateTime,
    val todayProvider: () -> LocalDate,
    val zoneIdProvider: () -> ZoneId,
    val showPerfOverlay: Boolean,
    val restoreSavedRoot: suspend (RootReference) -> Result<Unit> = openRoot,
)

@Composable
fun OrgClockRoute(
    dependencies: OrgClockRouteDependencies,
    performanceMonitor: PerformanceMonitor,
) {
    val factory = remember(dependencies) {
        orgClockViewModelFactory(dependencies)
    }

    val viewModel: OrgClockViewModel = viewModel(factory = factory)
    val state by viewModel.uiState.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val pairingScanner = remember(context) {
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .enableAutoZoom()
            .build()
        GmsBarcodeScanning.getClient(context, options)
    }

    var rootPickerOpen by remember { mutableStateOf(false) }
    val rootPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        rootPickerOpen = false
        if (uri != null) {
            viewModel.onAction(OrgClockUiAction.PickRoot(uri.toRootReference()))
        }
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.onAction(OrgClockUiAction.NotificationPermissionResult(granted))
    }

    LaunchedEffect(Unit) {
        viewModel.onAction(OrgClockUiAction.Initialize)
    }
    LaunchedEffect(state.screen, state.rootReference) {
        if (shouldRefreshFilesOnScreenOpen(state)) {
            viewModel.onAction(OrgClockUiAction.RefreshFiles)
        }
    }
    DisposableEffect(lifecycleOwner, state.screen, state.rootReference) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.onAction(OrgClockUiAction.RefreshNotificationPermissionState)
                if (shouldRefreshFilesOnScreenOpen(state)) {
                    viewModel.onAction(OrgClockUiAction.RefreshFiles)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && !rootPickerOpen && viewModel.uiState.value.rootToRetry != null) {
                viewModel.onAction(OrgClockUiAction.RetrySavedRoot)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(state.notificationPermissionRequestPending) {
        if (!state.notificationPermissionRequestPending) return@LaunchedEffect
        viewModel.onAction(OrgClockUiAction.RequestNotificationPermissionHandled)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.onAction(OrgClockUiAction.NotificationPermissionResult(true))
        }
    }
    LaunchedEffect(state.openAppNotificationSettingsPending) {
        if (!state.openAppNotificationSettingsPending) return@LaunchedEffect
        dependencies.openAppNotificationSettings()
        viewModel.onAction(OrgClockUiAction.AppNotificationSettingsOpened)
    }
    LaunchedEffect(state.screen) {
        if (state.screen == Screen.Settings) {
            viewModel.onAction(OrgClockUiAction.RefreshSyncDebug)
        }
    }
    val notificationSyncKey = remember(state) { buildNotificationSyncKey(state) }
    LaunchedEffect(notificationSyncKey) {
        if (!state.notificationEnabled || state.rootReference == null) {
            dependencies.stopNotificationService()
            return@LaunchedEffect
        }
        delay(NOTIFICATION_SYNC_DEBOUNCE_MS)
        dependencies.syncNotificationService(
            state.notificationEnabled,
            state.notificationDisplayMode,
        )
    }

    DisposableEffect(state.screen) {
        if (state.screen == Screen.HeadingList) {
            performanceMonitor.reset()
            performanceMonitor.setTrackingEnabled(true)
        } else {
            performanceMonitor.setTrackingEnabled(false)
        }
        onDispose { }
    }

    OrgClockScreen(
        state = state,
        performanceMonitor = performanceMonitor,
        zoneIdProvider = dependencies.zoneIdProvider,
        nowProvider = dependencies.nowProvider,
        onPickRoot = {
            rootPickerOpen = true
            rootPicker.launch(state.rootToRetry?.rawValue?.let(Uri::parse))
        },
        onScanPairingCode = {
            pairingScanner.startScan()
                .addOnSuccessListener { barcode ->
                    barcode.rawValue?.let { viewModel.onAction(OrgClockUiAction.SyncApplyPairingCode(it)) }
                }
                .addOnFailureListener { _ ->
                    viewModel.onAction(OrgClockUiAction.SyncApplyPairingCode("scan-error:"))
                }
        },
        onAction = viewModel::onAction,
    )
}

internal fun shouldRefreshFilesOnScreenOpen(state: OrgClockUiState): Boolean {
    return state.rootReference != null && state.screen == Screen.HeadingList
}

private fun orgClockViewModelFactory(
    dependencies: OrgClockRouteDependencies,
): ViewModelProvider.Factory {
    return object : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (!modelClass.isAssignableFrom(OrgClockViewModel::class.java)) {
                throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
            }
            val viewModel = OrgClockViewModel(
                loadSavedRootReference = dependencies.loadSavedRootReference,
                saveRootReference = dependencies.saveSavedRootReference,
                openRoot = dependencies.openRoot,
                restoreSavedRoot = dependencies.restoreSavedRoot,
                listFiles = dependencies.listFiles,
                listTemplateCandidateFiles = dependencies.listTemplateCandidateFiles,
                listFilesWithOpenClock = dependencies.listFilesWithOpenClock,
                listHeadings = dependencies.listHeadings,
                startClock = dependencies.startClock,
                stopClock = dependencies.stopClock,
                cancelClock = dependencies.cancelClock,
                listClosedClocks = dependencies.listClosedClocks,
                editClosedClock = dependencies.editClosedClock,
                deleteClosedClock = dependencies.deleteClosedClock,
                createL1Heading = dependencies.createL1Heading,
                createL2Heading = dependencies.createL2Heading,
                loadNotificationEnabled = dependencies.loadNotificationEnabled,
                saveNotificationEnabled = dependencies.saveNotificationEnabled,
                loadNotificationDisplayMode = dependencies.loadNotificationDisplayMode,
                saveNotificationDisplayMode = dependencies.saveNotificationDisplayMode,
                notificationPermissionGrantedProvider = dependencies.notificationPermissionGrantedProvider,
                loadRootScheduleConfig = dependencies.loadRootScheduleConfig,
                loadTemplateFileStatus = dependencies.loadTemplateFileStatus,
                loadTemplateAutoGenerationFailure = dependencies.loadTemplateAutoGenerationFailure,
                loadAutoGenerationRuntimeState = dependencies.loadAutoGenerationRuntimeState,
                saveRootScheduleConfig = dependencies.saveRootScheduleConfig,
                syncRootScheduleConfig = dependencies.syncRootScheduleConfig,
                runAutoGenerationCatchUp = dependencies.runAutoGenerationCatchUp,
                syncTemplateTaggedHeading = dependencies.syncTemplateTaggedHeading,
                syncTemplateNow = dependencies.syncTemplateNow,
                syncSnapshotFlow = dependencies.syncSnapshotFlow,
                clockEventSyncSnapshotFlow = dependencies.clockEventSyncSnapshotFlow,
                syncPairTrustedPeer = dependencies.syncPairTrustedPeer,
                syncEnableStandardMode = dependencies.syncEnableStandardMode,
                syncEnableActiveMode = dependencies.syncEnableActiveMode,
                syncStopRuntime = dependencies.syncStopRuntime,
                syncFlushNow = dependencies.syncFlushNow,
                syncSetEnabled = dependencies.syncSetEnabled,
                syncSetDefaultPeerId = dependencies.syncSetDefaultPeerId,
                syncListTrustedPeers = dependencies.syncListTrustedPeers,
                syncAddTrustedPeer = dependencies.syncAddTrustedPeer,
                syncRevokePeer = dependencies.syncRevokePeer,
                syncProbePeer = dependencies.syncProbePeer,
                syncFeatureEnabled = dependencies.syncFeatureEnabled,
                syncDebugEnabled = dependencies.syncDebugEnabled,
                nowProvider = dependencies.nowProvider,
                todayProvider = dependencies.todayProvider,
                showPerfOverlay = dependencies.showPerfOverlay,
            )
            return modelClass.cast(viewModel)
                ?: throw IllegalStateException("Failed to cast ViewModel: ${modelClass.name}")
        }
    }
}

internal data class NotificationSyncKey(
    val notificationEnabled: Boolean,
    val notificationDisplayMode: NotificationDisplayMode,
    val rootReference: RootReference?,
    val openClockFootprint: Set<String>,
)

internal fun buildNotificationSyncKey(state: OrgClockUiState): NotificationSyncKey {
    return NotificationSyncKey(
        notificationEnabled = state.notificationEnabled,
        notificationDisplayMode = state.notificationDisplayMode,
        rootReference = state.rootReference,
        openClockFootprint = state.headings
            .asSequence()
            .filter { it.openClock != null }
            .map { it.node.path.toString() }
            .toSet(),
    )
}

private const val NOTIFICATION_SYNC_DEBOUNCE_MS = 120L

private fun Uri.toRootReference(): RootReference = RootReference(toString())
