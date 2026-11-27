package com.example.orgclock.ui.viewmodel

import com.example.orgclock.data.OrgFileEntry
import com.example.orgclock.domain.ClockOperationCode
import com.example.orgclock.domain.ClockOperationException
import com.example.orgclock.domain.ClockMutationResult
import com.example.orgclock.model.ClosedClockEntry
import com.example.orgclock.model.HeadingNode
import com.example.orgclock.model.HeadingPath
import com.example.orgclock.model.HeadingViewItem
import com.example.orgclock.time.toKotlinInstantCompat
import com.example.orgclock.notification.NotificationDisplayMode
import com.example.orgclock.presentation.RootReference
import com.example.orgclock.presentation.StatusMessageKey
import com.example.orgclock.sync.PeerProbeResult
import com.example.orgclock.sync.PeerRegistrationRequest
import com.example.orgclock.template.RootScheduleConfig
import com.example.orgclock.template.ScheduleRuleType
import com.example.orgclock.template.ScheduleWeekday
import com.example.orgclock.template.TemplateAutoGenerationRuntimeState
import com.example.orgclock.template.TemplateAvailability
import com.example.orgclock.template.TemplateFileStatus
import com.example.orgclock.template.TemplateReferenceMode
import com.example.orgclock.ui.state.OrgClockUiAction
import com.example.orgclock.ui.state.Screen
import com.example.orgclock.ui.state.StatusTone
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

@OptIn(ExperimentalCoroutinesApi::class)
class OrgClockViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun initialize_withoutSavedUri_staysOnRootSetup() = runTest {
        val vm = testViewModel(loadSavedRootReference = { null })

        vm.onAction(OrgClockUiAction.Initialize)
        advanceUntilIdle()

        assertEquals(Screen.RootSetup, vm.uiState.value.screen)
    }

    @Test
    fun initialize_withSavedUri_loadsFilesWithOpenClock() = runTest {
        val savedUri = RootReference("content://orgclock/root")
        val vm = testViewModel(
            loadSavedRootReference = { savedUri },
            openRoot = { _ ->
                Result.success(Unit)
            },
            todayProvider = { LocalDate.of(2026, 2, 16) },
            listFiles = { Result.success(listOf(OrgFileEntry("f_today", "2026-02-16.org", null))) },
            listFilesWithOpenClock = { Result.success(setOf("f_today")) },
            listHeadings = { Result.success(emptyList()) },
        )

        vm.onAction(OrgClockUiAction.Initialize)
        advanceUntilIdle()

        assertEquals(setOf("f_today"), vm.uiState.value.filesWithOpenClock)
    }

    @Test
    fun pickRoot_loadsTodayHeadingsBeforeStartingOpenClockScan() = runTest {
        val today = LocalDate.of(2026, 2, 16)
        val ready = CompletableDeferred<Unit>()
        var scanCalls = 0
        val vm = testViewModel(
            todayProvider = { today },
            openRoot = { Result.success(Unit) },
            listFiles = { Result.success(listOf(OrgFileEntry("today", "$today.org", null))) },
            listHeadings = {
                ready.await()
                Result.success(emptyList())
            },
            listFilesWithOpenClock = {
                scanCalls++
                Result.success(emptySet())
            },
        )

        vm.onAction(OrgClockUiAction.PickRoot(RootReference("content://orgclock/root")))
        runCurrent()
        assertEquals(0, scanCalls)
        ready.complete(Unit)
        advanceUntilIdle()

        assertEquals(Screen.HeadingList, vm.uiState.value.screen)
        assertEquals(1, scanCalls)
    }

    @Test
    fun initialize_preservesAndroidNotificationAndSyncFlagsAfterSharedExtraction() = runTest {
        val vm = testViewModel(
            loadNotificationEnabled = { false },
            loadNotificationDisplayMode = { NotificationDisplayMode.Always },
            notificationPermissionGrantedProvider = { false },
            syncFeatureEnabled = true,
            syncDebugEnabled = true,
        )

        vm.onAction(OrgClockUiAction.Initialize)
        advanceUntilIdle()

        val state = vm.uiState.value
        assertFalse(state.notificationEnabled)
        assertEquals(NotificationDisplayMode.Always, state.notificationDisplayMode)
        assertFalse(state.notificationPermissionGranted)
        assertTrue(state.syncFeatureVisible)
        assertTrue(state.syncDebugVisible)
    }

    @Test
    fun selectFile_loadsHeadingsAndRoutesToHeadingList() = runTest {
        val file = OrgFileEntry("f_today", "2026-02-16.org", null)
        val vm = testViewModel(
            listHeadings = { Result.success(sampleHeadings()) },
        )

        vm.onAction(OrgClockUiAction.SelectFile(file))
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(Screen.HeadingList, state.screen)
        assertEquals("f_today", state.selectedFile?.fileId)
        assertEquals(StatusTone.Success, state.status.tone)
    }

    @Test
    fun collapseAll_setsAllL1AsCollapsed() = runTest {
        val vm = testViewModel(
            listHeadings = { Result.success(sampleHeadings()) },
        )

        vm.onAction(OrgClockUiAction.SelectFile(OrgFileEntry("f1", "2026-02-16.org", null)))
        advanceUntilIdle()
        vm.onAction(OrgClockUiAction.CollapseAll)

        assertTrue("Work" in vm.uiState.value.collapsedL1)
    }

    @Test
    fun startClock_success_refreshesFilesWithOpenClock() = runTest {
        var openFiles = emptySet<String>()
        val vm = testViewModel(
            listHeadings = { Result.success(sampleHeadings()) },
            listFilesWithOpenClock = { Result.success(openFiles) },
        )

        vm.onAction(OrgClockUiAction.SelectFile(OrgFileEntry("f1", "2026-02-16.org", null)))
        advanceUntilIdle()

        openFiles = setOf("f1")
        vm.onAction(OrgClockUiAction.StartClock(sampleHeadings()[1].node.path))
        advanceUntilIdle()

        assertEquals(setOf("f1"), vm.uiState.value.filesWithOpenClock)
    }

    @Test
    fun startClock_failureShowsWarningWhenAlreadyRunning() = runTest {
        val vm = testViewModel(
            listHeadings = { Result.success(sampleHeadings()) },
            startClock = { _, _ ->
                Result.failure(
                    ClockOperationException(
                        code = ClockOperationCode.AlreadyRunning,
                        message = "Clock already running",
                    ),
                )
            },
        )

        vm.onAction(OrgClockUiAction.SelectFile(OrgFileEntry("f1", "2026-02-16.org", null)))
        advanceUntilIdle()
        vm.onAction(OrgClockUiAction.StartClock(sampleHeadings()[1].node.path))
        advanceUntilIdle()

        val status = vm.uiState.value.status
        assertEquals(StatusTone.Warning, status.tone)
        assertEquals(StatusMessageKey.StartFailed, status.text.key)
    }

    @Test
    fun startClock_failureShowsErrorForUnknownCode() = runTest {
        val vm = testViewModel(
            listHeadings = { Result.success(sampleHeadings()) },
            startClock = { _, _ ->
                Result.failure(
                    ClockOperationException(
                        code = ClockOperationCode.IoFailed,
                        message = "write failed",
                    ),
                )
            },
        )

        vm.onAction(OrgClockUiAction.SelectFile(OrgFileEntry("f1", "2026-02-16.org", null)))
        advanceUntilIdle()
        vm.onAction(OrgClockUiAction.StartClock(sampleHeadings()[1].node.path))
        advanceUntilIdle()

        val status = vm.uiState.value.status
        assertEquals(StatusTone.Error, status.tone)
        assertEquals(StatusMessageKey.StartFailed, status.text.key)
    }

    @Test
    fun startClock_appliesOptimisticUiWhileRequestIsRunning() = runTest {
        val startedAt = ZonedDateTime.of(2026, 2, 16, 9, 0, 0, 0, ZoneId.of("Asia/Tokyo"))
        val vm = testViewModel(
            listHeadings = { Result.success(sampleHeadings()) },
            nowProvider = { startedAt },
            startClock = { _, headingPath ->
                kotlinx.coroutines.delay(1_000)
                Result.success(
                    ClockMutationResult(
                        startedAt = startedAt.toKotlinInstantCompat(),
                    ),
                )
            },
        )

        vm.onAction(OrgClockUiAction.SelectFile(OrgFileEntry("f1", "2026-02-16.org", null)))
        advanceUntilIdle()
        vm.onAction(OrgClockUiAction.StartClock(sampleHeadings()[1].node.path))
        runCurrent()

        val pendingState = vm.uiState.value
        assertTrue(HeadingPath.parse("Work/Project A") in pendingState.pendingClockOps)
        assertTrue(pendingState.headings.first { it.node.lineIndex == 1 }.openClock != null)

        advanceUntilIdle()

        assertTrue(vm.uiState.value.pendingClockOps.isEmpty())
    }

    @Test
    fun startClock_whenTriggeredTwiceBeforeCoroutineRuns_executesOnlyOnce() = runTest {
        var calls = 0
        val vm = testViewModel(
            listHeadings = { Result.success(sampleHeadings()) },
            startClock = { _, _ ->
                calls += 1
                kotlinx.coroutines.delay(1_000)
                Result.success(ClockMutationResult())
            },
        )

        vm.onAction(OrgClockUiAction.SelectFile(OrgFileEntry("f1", "2026-02-16.org", null)))
        advanceUntilIdle()

        val path = vm.uiState.value.headings.first { it.node.lineIndex == 1 }.node.path
        vm.onAction(OrgClockUiAction.StartClock(path))
        vm.onAction(OrgClockUiAction.StartClock(path))
        runCurrent()
        advanceUntilIdle()

        assertEquals(1, calls)
    }

    @Test
    fun initialize_loadsTemplateStatusAndLastFailure() = runTest {
        val root = RootReference("content://orgclock/root")
        val vm = testViewModel(
            loadSavedRootReference = { root },
            openRoot = { Result.success(Unit) },
            loadTemplateFileStatus = {
                TemplateFileStatus(
                    availability = TemplateAvailability.Unreadable,
                    referenceMode = TemplateReferenceMode.LegacyHiddenFile,
                    displayName = ".orgclock-template.org",
                    detailMessage = "permission denied",
                )
            },
            loadTemplateAutoGenerationFailure = { "Template file is unreadable" },
        )

        vm.onAction(OrgClockUiAction.Initialize)
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(TemplateAvailability.Unreadable, state.templateFileStatus.availability)
        assertEquals("Template file is unreadable", state.templateAutoGenerationFailure)
    }

    @Test
    fun selectTemplateFile_savesExplicitReferenceAndReturnsToSettings() = runTest {
        val root = RootReference("content://orgclock/root")
        var savedConfig: RootScheduleConfig? = null
        var syncedConfig: RootScheduleConfig? = null
        val picked = OrgFileEntry("content://orgclock/root/template-source", "template-source.org", null)
        val vm = testViewModel(
            openRoot = { Result.success(Unit) },
            loadTemplateFileStatus = { config ->
                TemplateFileStatus(
                    availability = TemplateAvailability.Available,
                    referenceMode = if (config.templateFileUri == null) TemplateReferenceMode.LegacyHiddenFile else TemplateReferenceMode.Explicit,
                    fileId = config.templateFileUri,
                    displayName = picked.displayName,
                )
            },
            saveRootScheduleConfig = { savedConfig = it },
            syncRootScheduleConfig = { syncedConfig = it },
        )

        vm.onAction(OrgClockUiAction.PickRoot(root))
        advanceUntilIdle()
        vm.onAction(OrgClockUiAction.OpenTemplateFilePicker)
        vm.onAction(OrgClockUiAction.SelectTemplateFile(picked))
        advanceUntilIdle()

        assertEquals(picked.fileId, savedConfig?.templateFileUri)
        assertEquals(picked.fileId, syncedConfig?.templateFileUri)
        assertEquals(Screen.Settings, vm.uiState.value.screen)
        assertFalse(vm.uiState.value.selectingTemplateFile)
        assertEquals(TemplateReferenceMode.Explicit, vm.uiState.value.templateFileStatus.referenceMode)
    }

    @Test
    fun clearExplicitTemplateFile_restoresLegacyTemplateMode() = runTest {
        val root = RootReference("content://orgclock/root")
        var currentConfig = RootScheduleConfig(rootUri = root.rawValue, templateFileUri = "content://orgclock/root/template-source")
        val vm = testViewModel(
            openRoot = { Result.success(Unit) },
            loadRootScheduleConfig = { currentConfig },
            loadTemplateFileStatus = { config ->
                TemplateFileStatus(
                    availability = TemplateAvailability.Missing,
                    referenceMode = if (config.templateFileUri == null) TemplateReferenceMode.LegacyHiddenFile else TemplateReferenceMode.Explicit,
                    fileId = config.templateFileUri,
                    displayName = config.templateFileUri ?: ".orgclock-template.org",
                )
            },
            saveRootScheduleConfig = { currentConfig = it },
            syncRootScheduleConfig = { currentConfig = it },
        )

        vm.onAction(OrgClockUiAction.PickRoot(root))
        advanceUntilIdle()
        vm.onAction(OrgClockUiAction.ClearExplicitTemplateFile)
        advanceUntilIdle()

        assertNull(currentConfig.templateFileUri)
        assertEquals(TemplateReferenceMode.LegacyHiddenFile, vm.uiState.value.templateFileStatus.referenceMode)
        assertEquals(StatusMessageKey.TemplateFileSelectionCleared, vm.uiState.value.status.text.key)
    }

    @Test
    fun submitCreateL2Heading_callsUseCaseAndClosesDialog() = runTest {
        var called = false
        val vm = testViewModel(
            listHeadings = { Result.success(sampleHeadings()) },
            createL2Heading = { fileId, parentPath, title, attachTplTag ->
                called = fileId == "f1" && parentPath == HeadingPath.parse("Work") && title == "Project B" && !attachTplTag
                Result.success(Unit)
            },
        )

        vm.onAction(OrgClockUiAction.SelectFile(OrgFileEntry("f1", "2026-02-16.org", null)))
        advanceUntilIdle()
        vm.onAction(OrgClockUiAction.OpenCreateL2Dialog(sampleHeadings().first()))
        vm.onAction(OrgClockUiAction.UpdateCreateHeadingTitle("Project B"))
        vm.onAction(OrgClockUiAction.SubmitCreateHeading)
        advanceUntilIdle()

        assertTrue(called)
        assertNull(vm.uiState.value.createHeadingDialog)
        assertEquals(StatusTone.Success, vm.uiState.value.status.tone)
    }

    @Test
    fun submitCreateL1Heading_failureKeepsDialogAndShowsWarning() = runTest {
        val vm = testViewModel(
            listHeadings = { Result.success(sampleHeadings()) },
            createL1Heading = { _, _, _ -> Result.failure(IllegalArgumentException("already exists")) },
        )

        vm.onAction(OrgClockUiAction.SelectFile(OrgFileEntry("f1", "2026-02-16.org", null)))
        advanceUntilIdle()
        vm.onAction(OrgClockUiAction.OpenCreateL1Dialog)
        vm.onAction(OrgClockUiAction.UpdateCreateHeadingTitle("Work"))
        vm.onAction(OrgClockUiAction.SubmitCreateHeading)
        advanceUntilIdle()

        assertTrue(vm.uiState.value.createHeadingDialog != null)
        assertEquals(StatusTone.Warning, vm.uiState.value.status.tone)
    }

    @Test
    fun submitCreateHeading_withTplTag_syncsTemplate() = runTest {
        var syncedFileId: String? = null
        val vm = testViewModel(
            listHeadings = { Result.success(sampleHeadings()) },
            syncTemplateTaggedHeading = { fileId ->
                syncedFileId = fileId
                Result.success(true)
            },
        )

        vm.onAction(OrgClockUiAction.SelectFile(OrgFileEntry("f1", "2026-02-16.org", null)))
        advanceUntilIdle()
        vm.onAction(OrgClockUiAction.OpenCreateL1Dialog)
        vm.onAction(OrgClockUiAction.SetCreateHeadingTplTag(true))
        vm.onAction(OrgClockUiAction.UpdateCreateHeadingTitle("Template Seed"))
        vm.onAction(OrgClockUiAction.SubmitCreateHeading)
        advanceUntilIdle()

        assertEquals("f1", syncedFileId)
    }

    @Test
    fun saveAutoGenerationSchedule_persistsAndSyncsConfig() = runTest {
        val savedRootReference = RootReference("content://root")
        var savedConfig: RootScheduleConfig? = null
        var syncedConfig: RootScheduleConfig? = null
        val vm = testViewModel(
            loadSavedRootReference = { savedRootReference },
            openRoot = { Result.success(Unit) },
            todayProvider = { LocalDate.of(2026, 2, 16) },
            loadRootScheduleConfig = { rootReference -> RootScheduleConfig(rootUri = rootReference.rawValue) },
            saveRootScheduleConfig = { config -> savedConfig = config },
            syncRootScheduleConfig = { config -> syncedConfig = config },
        )

        vm.onAction(OrgClockUiAction.Initialize)
        advanceUntilIdle()
        vm.onAction(OrgClockUiAction.ToggleAutoGenerationEnabled(true))
        vm.onAction(OrgClockUiAction.SetAutoGenerationRule(ScheduleRuleType.Weekly))
        vm.onAction(OrgClockUiAction.UpdateAutoGenerationHour("09"))
        vm.onAction(OrgClockUiAction.UpdateAutoGenerationMinute("30"))
        vm.onAction(OrgClockUiAction.ToggleAutoGenerationDay(ScheduleWeekday.Wednesday))
        vm.onAction(OrgClockUiAction.SaveAutoGenerationSchedule)
        advanceUntilIdle()

        assertEquals(savedConfig, syncedConfig)
        assertEquals(true, savedConfig?.enabled)
        assertEquals(ScheduleRuleType.Weekly, savedConfig?.ruleType)
        assertEquals(9, savedConfig?.hour)
        assertEquals(30, savedConfig?.minute)
        assertTrue(ScheduleWeekday.Wednesday in (savedConfig?.daysOfWeek ?: emptySet()))
    }

    @Test
    fun openCreateHeadingDialog_dailyFile_enablesTplOption() = runTest {
        val vm = testViewModel(
            listHeadings = { Result.success(sampleHeadings()) },
        )

        vm.onAction(OrgClockUiAction.SelectFile(OrgFileEntry("f1", "2026-02-16.org", null)))
        advanceUntilIdle()
        vm.onAction(OrgClockUiAction.OpenCreateL1Dialog)

        val dialog = vm.uiState.value.createHeadingDialog
        assertTrue(dialog?.canAttachTplTag == true)
        assertTrue(dialog?.attachTplTag == false)
    }

    @Test
    fun openCreateHeadingDialog_nonDailyFile_disablesTplOption() = runTest {
        val vm = testViewModel(
            listHeadings = { Result.success(sampleHeadings()) },
        )

        vm.onAction(OrgClockUiAction.SelectFile(OrgFileEntry("f1", "projects.org", null)))
        advanceUntilIdle()
        vm.onAction(OrgClockUiAction.OpenCreateL1Dialog)

        val dialog = vm.uiState.value.createHeadingDialog
        assertTrue(dialog?.canAttachTplTag == false)
        assertTrue(dialog?.attachTplTag == false)
    }

    @Test
    fun submitCreateL1Heading_withTplEnabled_passesFlagToUseCase() = runTest {
        var called = false
        val vm = testViewModel(
            listHeadings = { Result.success(sampleHeadings()) },
            createL1Heading = { fileId, title, attachTplTag ->
                called = fileId == "f1" && title == "Template Seed" && attachTplTag
                Result.success(Unit)
            },
        )

        vm.onAction(OrgClockUiAction.SelectFile(OrgFileEntry("f1", "2026-02-16.org", null)))
        advanceUntilIdle()
        vm.onAction(OrgClockUiAction.OpenCreateL1Dialog)
        vm.onAction(OrgClockUiAction.UpdateCreateHeadingTitle("Template Seed"))
        vm.onAction(OrgClockUiAction.SetCreateHeadingTplTag(true))
        vm.onAction(OrgClockUiAction.SubmitCreateHeading)
        advanceUntilIdle()

        assertTrue(called)
        assertEquals(StatusTone.Success, vm.uiState.value.status.tone)
    }

    @Test
    fun submitCreateHeading_whenTriggeredTwiceBeforeCoroutineRuns_executesOnlyOnce() = runTest {
        var calls = 0
        val vm = testViewModel(
            listHeadings = { Result.success(sampleHeadings()) },
            createL1Heading = { _, _, _ ->
                calls += 1
                kotlinx.coroutines.delay(1_000)
                Result.success(Unit)
            },
        )

        vm.onAction(OrgClockUiAction.SelectFile(OrgFileEntry("f1", "2026-02-16.org", null)))
        advanceUntilIdle()
        vm.onAction(OrgClockUiAction.OpenCreateL1Dialog)
        vm.onAction(OrgClockUiAction.UpdateCreateHeadingTitle("Work"))
        vm.onAction(OrgClockUiAction.SubmitCreateHeading)
        vm.onAction(OrgClockUiAction.SubmitCreateHeading)
        runCurrent()
        advanceUntilIdle()

        assertEquals(1, calls)
    }

    @Test
    fun beginDelete_setsDeletingEntry() = runTest {
        val vm = testViewModel(
            listHeadings = { Result.success(sampleHeadings()) },
        )
        val entry = sampleClosedEntry()

        vm.onAction(OrgClockUiAction.SelectFile(OrgFileEntry("f1", "2026-02-16.org", null)))
        advanceUntilIdle()
        vm.onAction(OrgClockUiAction.BeginDelete(entry))

        assertEquals(entry, vm.uiState.value.deletingEntry)
        assertFalse(vm.uiState.value.deletingInProgress)
    }

    @Test
    fun confirmDelete_success_clearsDialogAndShowsSuccess() = runTest {
        var called = false
        val vm = testViewModel(
            listHeadings = { Result.success(sampleHeadings()) },
            deleteClosedClock = { fileId, headingPath, clockLineIndex ->
                called = fileId == "f1" && headingPath == HeadingPath.parse("Work/Project A") && clockLineIndex == 3
                Result.success(Unit)
            },
        )
        val entry = sampleClosedEntry()

        vm.onAction(OrgClockUiAction.SelectFile(OrgFileEntry("f1", "2026-02-16.org", null)))
        advanceUntilIdle()
        vm.onAction(OrgClockUiAction.BeginDelete(entry))
        vm.onAction(OrgClockUiAction.ConfirmDelete)
        advanceUntilIdle()

        assertTrue(called)
        assertNull(vm.uiState.value.deletingEntry)
        assertFalse(vm.uiState.value.deletingInProgress)
        assertEquals(StatusTone.Success, vm.uiState.value.status.tone)
    }

    @Test
    fun confirmDelete_failure_showsErrorAndKeepsDialog() = runTest {
        val vm = testViewModel(
            listHeadings = { Result.success(sampleHeadings()) },
            deleteClosedClock = { _, _, _ -> Result.failure(IllegalStateException("boom")) },
        )
        val entry = sampleClosedEntry()

        vm.onAction(OrgClockUiAction.SelectFile(OrgFileEntry("f1", "2026-02-16.org", null)))
        advanceUntilIdle()
        vm.onAction(OrgClockUiAction.BeginDelete(entry))
        vm.onAction(OrgClockUiAction.ConfirmDelete)
        advanceUntilIdle()

        assertEquals(entry, vm.uiState.value.deletingEntry)
        assertFalse(vm.uiState.value.deletingInProgress)
        assertEquals(StatusTone.Error, vm.uiState.value.status.tone)
    }

    @Test
    fun saveEdit_whenTriggeredTwiceBeforeCoroutineRuns_executesOnlyOnce() = runTest {
        var calls = 0
        val entry = sampleClosedEntry()
        val vm = testViewModel(
            listHeadings = { Result.success(sampleHeadings()) },
            editClosedClock = { _, _, _, _, _ ->
                calls += 1
                kotlinx.coroutines.delay(1_000)
                Result.success(Unit)
            },
        )

        vm.onAction(OrgClockUiAction.SelectFile(OrgFileEntry("f1", "2026-02-16.org", null)))
        advanceUntilIdle()
        vm.onAction(OrgClockUiAction.BeginEdit(entry))
        vm.onAction(OrgClockUiAction.SaveEdit)
        vm.onAction(OrgClockUiAction.SaveEdit)
        runCurrent()
        advanceUntilIdle()

        assertEquals(1, calls)
        assertFalse(vm.uiState.value.editingInProgress)
    }

    @Test
    fun toggleNotificationEnabled_withoutPermission_requestsPermission() = runTest {
        val vm = testViewModel(
            loadNotificationEnabled = { false },
            notificationPermissionGrantedProvider = { false },
        )
        vm.onAction(OrgClockUiAction.Initialize)
        advanceUntilIdle()

        vm.onAction(OrgClockUiAction.ToggleNotificationEnabled(true))

        val state = vm.uiState.value
        assertTrue(state.notificationPermissionRequestPending)
        assertFalse(state.notificationEnabled)
    }

    @Test
    fun notificationPermissionResult_granted_enablesNotification() = runTest {
        var savedEnabled = false
        val vm = testViewModel(
            loadNotificationEnabled = { false },
            notificationPermissionGrantedProvider = { false },
            saveNotificationEnabled = { savedEnabled = it },
        )
        vm.onAction(OrgClockUiAction.Initialize)
        advanceUntilIdle()

        vm.onAction(OrgClockUiAction.ToggleNotificationEnabled(true))
        vm.onAction(OrgClockUiAction.NotificationPermissionResult(true))

        val state = vm.uiState.value
        assertTrue(savedEnabled)
        assertTrue(state.notificationEnabled)
        assertTrue(state.notificationPermissionGranted)
    }

    @Test
    fun refreshNotificationPermissionState_updatesPermissionFromProvider() = runTest {
        var granted = false
        val vm = testViewModel(
            notificationPermissionGrantedProvider = { granted },
        )

        vm.onAction(OrgClockUiAction.Initialize)
        advanceUntilIdle()
        assertFalse(vm.uiState.value.notificationPermissionGranted)

        granted = true
        vm.onAction(OrgClockUiAction.RefreshNotificationPermissionState)

        assertTrue(vm.uiState.value.notificationPermissionGranted)
    }

    @Test
    fun beginEdit_roundsMinutesBySharedStepBoundaries() = runTest {
        val vm = testViewModel()
        val zone = ZoneId.of("Asia/Tokyo")

        val cases = listOf(
            0 to 0,
            2 to 0,
            58 to 55,
            59 to 55,
        )

        for ((input, expected) in cases) {
            val start = ZonedDateTime.of(2026, 2, 16, 9, input, 0, 0, zone)
            val end = ZonedDateTime.of(2026, 2, 16, 10, input, 0, 0, zone)
            val entry = ClosedClockEntry(
                headingPath = HeadingPath.parse("Work/Project A"),
                clockLineIndex = 3,
                start = start.toKotlinInstantCompat(),
                end = end.toKotlinInstantCompat(),
                durationMinutes = 60,
            )

            vm.onAction(OrgClockUiAction.BeginEdit(entry))
            val draft = vm.uiState.value.editingDraft
            assertEquals(expected, draft?.startMinute)
            assertEquals(expected, draft?.endMinute)
        }
    }

    @Test
    fun initialize_calledTwice_withSavedUri_runsInitializationOnlyOnce() = runTest {
        val savedUri = RootReference("content://orgclock/root")
        var openRootCalls = 0
        val vm = testViewModel(
            loadSavedRootReference = { savedUri },
            openRoot = { _ ->
                openRootCalls += 1
                Result.success(Unit)
            },
            listFiles = { Result.success(emptyList()) },
            todayProvider = { LocalDate.of(2026, 2, 16) },
        )

        vm.onAction(OrgClockUiAction.Initialize)
        vm.onAction(OrgClockUiAction.Initialize)
        advanceUntilIdle()

        assertEquals(1, openRootCalls)
    }

    @Test
    fun initialize_withSavedUri_openRootFailure_routesToRootSetupAndError() = runTest {
        val savedUri = RootReference("content://orgclock/root")
        val vm = testViewModel(
            loadSavedRootReference = { savedUri },
            openRoot = { Result.failure(IllegalStateException("permission denied")) },
        )

        vm.onAction(OrgClockUiAction.Initialize)
        advanceUntilIdle()

        assertEquals(Screen.RootSetup, vm.uiState.value.screen)
        assertEquals(StatusTone.Error, vm.uiState.value.status.tone)
        assertEquals(savedUri, vm.uiState.value.rootToRetry)
        assertNull(vm.uiState.value.rootReference)
    }

    @Test
    fun androidRestore_unavailableRootIsRetriedWithoutReselectingOrResaving() = runTest {
        val root = RootReference("content://test/tree/root")
        var available = false
        val attempts = mutableListOf<RootReference>()
        val saved = mutableListOf<RootReference>()
        val store = testViewModel(
            loadSavedRootReference = { root },
            saveRootReference = { saved += it },
            openRoot = { error("Restoring must not claim a new folder grant") },
            restoreSavedRoot = {
                attempts += it
                if (available) Result.success(Unit) else Result.failure(IllegalStateException("provider unavailable"))
            },
            listFiles = { Result.success(listOf(OrgFileEntry("f1", "2026-03-10.org", null))) },
            todayProvider = { LocalDate.of(2026, 3, 10) },
        )
        store.onAction(OrgClockUiAction.Initialize)
        advanceUntilIdle()

        assertEquals(Screen.RootSetup, store.uiState.value.screen)
        assertEquals(root, store.uiState.value.rootToRetry)
        assertEquals(StatusMessageKey.FailedOpenRoot, store.uiState.value.status.text.key)
        assertNull(store.uiState.value.rootReference)
        assertTrue(saved.isEmpty())

        available = true
        store.onAction(OrgClockUiAction.RetrySavedRoot)
        advanceUntilIdle()

        assertEquals(listOf(root, root), attempts)
        assertEquals(Screen.HeadingList, store.uiState.value.screen)
        assertEquals(root, store.uiState.value.rootReference)
        assertNull(store.uiState.value.rootToRetry)
        assertFalse(store.uiState.value.openingRoot)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun androidRestore_failedAlternativeKeepsSavedRootAndSuccessfulPickReplacesIt() = runTest {
        val root = RootReference("content://test/tree/root")
        val unavailable = RootReference("content://test/tree/unavailable")
        val replacement = RootReference("content://test/tree/replacement")
        val saved = mutableListOf<RootReference>()
        val store = testViewModel(
            loadSavedRootReference = { root },
            saveRootReference = { saved += it },
            openRoot = {
                if (it == replacement) Result.success(Unit) else Result.failure(IllegalStateException("access denied"))
            },
        )
        store.onAction(OrgClockUiAction.Initialize)
        advanceUntilIdle()

        store.onAction(OrgClockUiAction.PickRoot(unavailable))
        advanceUntilIdle()
        assertEquals(root, store.uiState.value.rootToRetry)
        assertTrue(saved.isEmpty())

        store.onAction(OrgClockUiAction.PickRoot(replacement))
        advanceUntilIdle()
        assertEquals(replacement, store.uiState.value.rootReference)
        assertNull(store.uiState.value.rootToRetry)
        assertEquals(listOf(replacement), saved)
    }

    @Test
    fun androidRestore_ignoresCompetingRetryWhileOpeningRoot() = runTest {
        val root = RootReference("content://test/tree/root")
        val attempts = mutableListOf<RootReference>()
        val pending = kotlinx.coroutines.CompletableDeferred<Result<Unit>>()
        val store = testViewModel(
            loadSavedRootReference = { root },
            openRoot = {
                attempts += it
                if (attempts.size == 1) Result.failure(IllegalStateException("provider unavailable")) else pending.await()
            },
        )
        store.onAction(OrgClockUiAction.Initialize)
        advanceUntilIdle()

        store.onAction(OrgClockUiAction.RetrySavedRoot)
        runCurrent()
        assertTrue(store.uiState.value.openingRoot)
        store.onAction(OrgClockUiAction.RetrySavedRoot)
        store.onAction(OrgClockUiAction.PickRoot(RootReference("content://test/tree/other")))
        runCurrent()
        assertEquals(listOf(root, root), attempts)

        pending.complete(Result.success(Unit))
        advanceUntilIdle()
        assertEquals(root, store.uiState.value.rootReference)
        assertFalse(store.uiState.value.openingRoot)
    }

    @Test
    fun initialize_withRootAndListFilesFailure_routesToFilePickerWithError() = runTest {
        val savedUri = RootReference("content://orgclock/root")
        val vm = testViewModel(
            loadSavedRootReference = { savedUri },
            openRoot = { _ -> Result.success(Unit) },
            listFiles = { Result.failure(IllegalStateException("list failed")) },
        )

        vm.onAction(OrgClockUiAction.Initialize)
        advanceUntilIdle()

        assertEquals(Screen.FilePicker, vm.uiState.value.screen)
        assertEquals(StatusTone.Error, vm.uiState.value.status.tone)
    }

    @Test
    fun initialize_whenTodayFileMissing_setsWarningAndKeepsFilePicker() = runTest {
        val savedUri = RootReference("content://orgclock/root")
        val vm = testViewModel(
            loadSavedRootReference = { savedUri },
            openRoot = { _ -> Result.success(Unit) },
            todayProvider = { LocalDate.of(2026, 2, 16) },
            listFiles = { Result.success(listOf(OrgFileEntry("f1", "projects.org", null))) },
        )

        vm.onAction(OrgClockUiAction.Initialize)
        advanceUntilIdle()

        assertEquals(Screen.FilePicker, vm.uiState.value.screen)
        assertEquals(StatusTone.Warning, vm.uiState.value.status.tone)
    }

    @Test
    fun stopClock_failure_restoresOptimisticOpenClock() = runTest {
        val headings = sampleHeadingsWithOpenClock()
        val vm = testViewModel(
            listHeadings = { Result.success(headings) },
            stopClock = { _, _ -> Result.failure(IllegalStateException("stop failed")) },
        )

        vm.onAction(OrgClockUiAction.SelectFile(OrgFileEntry("f1", "2026-02-16.org", null)))
        advanceUntilIdle()
        val original = vm.uiState.value.headings.first { it.node.lineIndex == 1 }.openClock
        vm.onAction(OrgClockUiAction.StopClock(vm.uiState.value.headings.first { it.node.lineIndex == 1 }.node.path))
        advanceUntilIdle()

        assertEquals(original, vm.uiState.value.headings.first { it.node.lineIndex == 1 }.openClock)
        assertEquals(StatusTone.Error, vm.uiState.value.status.tone)
        assertTrue(vm.uiState.value.pendingClockOps.isEmpty())
    }

    @Test
    fun confirmDelete_whenAlreadyInProgress_ignoresSecondTrigger() = runTest {
        var calls = 0
        val vm = testViewModel(
            listHeadings = { Result.success(sampleHeadings()) },
            deleteClosedClock = { _, _, _ ->
                calls += 1
                kotlinx.coroutines.delay(1_000)
                Result.success(Unit)
            },
        )
        val entry = sampleClosedEntry()

        vm.onAction(OrgClockUiAction.SelectFile(OrgFileEntry("f1", "2026-02-16.org", null)))
        advanceUntilIdle()
        vm.onAction(OrgClockUiAction.BeginDelete(entry))
        vm.onAction(OrgClockUiAction.ConfirmDelete)
        runCurrent()
        vm.onAction(OrgClockUiAction.ConfirmDelete)
        advanceUntilIdle()

        assertEquals(1, calls)
        assertNull(vm.uiState.value.deletingEntry)
        assertFalse(vm.uiState.value.deletingInProgress)
    }

    @Test
    fun toggleNotificationEnabled_off_clearsAllPendingFlags() = runTest {
        val vm = testViewModel(
            loadNotificationEnabled = { false },
            notificationPermissionGrantedProvider = { false },
        )
        vm.onAction(OrgClockUiAction.Initialize)
        advanceUntilIdle()

        vm.onAction(OrgClockUiAction.ToggleNotificationEnabled(true))
        vm.onAction(OrgClockUiAction.ToggleNotificationEnabled(false))

        val state = vm.uiState.value
        assertFalse(state.notificationEnabled)
        assertFalse(state.pendingEnableNotificationAfterPermission)
        assertFalse(state.notificationPermissionRequestPending)
        assertFalse(state.openAppNotificationSettingsPending)
    }

    @Test
    fun notificationPermissionResult_denied_afterPending_showsWarningAndKeepsDisabled() = runTest {
        var savedEnabled = true
        val vm = testViewModel(
            loadNotificationEnabled = { false },
            notificationPermissionGrantedProvider = { false },
            saveNotificationEnabled = { savedEnabled = it },
        )
        vm.onAction(OrgClockUiAction.Initialize)
        advanceUntilIdle()

        vm.onAction(OrgClockUiAction.ToggleNotificationEnabled(true))
        vm.onAction(OrgClockUiAction.NotificationPermissionResult(false))

        val state = vm.uiState.value
        assertFalse(state.notificationEnabled)
        assertFalse(state.pendingEnableNotificationAfterPermission)
        assertFalse(state.notificationPermissionRequestPending)
        assertEquals(StatusTone.Warning, state.status.tone)
        assertFalse(savedEnabled)
    }

    @Test
    fun syncAddPeer_success_clearsInputAndShowsSuccess() = runTest {
        val vm = testViewModel(
            syncFeatureEnabled = true,
            syncPairTrustedPeer = { request ->
                PeerProbeResult(peerId = request.peerId, reachable = true, checkedAtEpochMs = 1L)
            },
        )

        vm.onAction(OrgClockUiAction.SyncUpdatePeerInput("example.local:39091"))
        vm.onAction(OrgClockUiAction.SyncUpdatePeerDeviceId("device-123"))
        vm.onAction(OrgClockUiAction.SyncUpdatePeerDisplayName("Desktop Host"))
        vm.onAction(OrgClockUiAction.SyncUpdatePeerPublicKey("pk-123"))
        vm.onAction(OrgClockUiAction.SyncAddPeer)
        advanceUntilIdle()

        assertEquals("", vm.uiState.value.syncPeerInput)
        assertEquals("", vm.uiState.value.syncPeerDisplayName)
        assertEquals("", vm.uiState.value.syncPeerPublicKey)
        assertNull(vm.uiState.value.syncPeerInputError)
        assertEquals(StatusTone.Success, vm.uiState.value.status.tone)
    }

    @Test
    fun syncAddPeer_probeFailure_keepsInputAndShowsError() = runTest {
        val vm = testViewModel(
            syncFeatureEnabled = true,
            syncPairTrustedPeer = { request ->
                PeerProbeResult(peerId = request.peerId, reachable = false, checkedAtEpochMs = 1L, reason = "timeout")
            },
        )

        vm.onAction(OrgClockUiAction.SyncUpdatePeerInput("example.local:39091"))
        vm.onAction(OrgClockUiAction.SyncUpdatePeerDeviceId("device-123"))
        vm.onAction(OrgClockUiAction.SyncUpdatePeerDisplayName("Desktop Host"))
        vm.onAction(OrgClockUiAction.SyncUpdatePeerPublicKey("pk-123"))
        vm.onAction(OrgClockUiAction.SyncAddPeer)
        advanceUntilIdle()

        assertEquals("example.local:39091", vm.uiState.value.syncPeerInput)
        assertEquals("timeout", vm.uiState.value.syncPeerInputError)
        assertEquals(StatusTone.Warning, vm.uiState.value.status.tone)
    }

    private fun sampleHeadings(): List<HeadingViewItem> {
        val root = HeadingViewItem(
            node = HeadingNode(
                lineIndex = 0,
                level = 1,
                title = "Work",
                path = HeadingPath.parse("Work"),
                parentL1 = "Work",
            ),
            canStart = false,
            openClock = null,
        )
        val child = HeadingViewItem(
            node = HeadingNode(
                lineIndex = 1,
                level = 2,
                title = "Project A",
                path = HeadingPath.parse("Work/Project A"),
                parentL1 = "Work",
            ),
            canStart = true,
            openClock = null,
        )
        return listOf(root, child)
    }

    private fun sampleClosedEntry(): ClosedClockEntry {
        val zone = ZoneId.of("Asia/Tokyo")
        val start = ZonedDateTime.of(2026, 2, 16, 9, 0, 0, 0, zone)
        val end = ZonedDateTime.of(2026, 2, 16, 9, 30, 0, 0, zone)
        return ClosedClockEntry(
            headingPath = HeadingPath.parse("Work/Project A"),
            clockLineIndex = 3,
            start = start.toKotlinInstantCompat(),
            end = end.toKotlinInstantCompat(),
            durationMinutes = 30,
        )
    }

    private fun sampleHeadingsWithOpenClock(): List<HeadingViewItem> {
        val zone = ZoneId.of("Asia/Tokyo")
        val root = HeadingViewItem(
            node = HeadingNode(
                lineIndex = 0,
                level = 1,
                title = "Work",
                path = HeadingPath.parse("Work"),
                parentL1 = "Work",
            ),
            canStart = false,
            openClock = null,
        )
        val child = HeadingViewItem(
            node = HeadingNode(
                lineIndex = 1,
                level = 2,
                title = "Project A",
                path = HeadingPath.parse("Work/Project A"),
                parentL1 = "Work",
            ),
            canStart = true,
            openClock = com.example.orgclock.model.OpenClockState(
                ZonedDateTime.of(2026, 2, 16, 9, 0, 0, 0, zone).toKotlinInstantCompat(),
            ),
        )
        return listOf(root, child)
    }

    private fun testViewModel(
        loadSavedRootReference: () -> RootReference? = { null },
        saveRootReference: suspend (RootReference) -> Unit = {},
        openRoot: suspend (RootReference) -> Result<Unit> = {
            Result.failure(UnsupportedOperationException())
        },
        restoreSavedRoot: suspend (RootReference) -> Result<Unit> = openRoot,
        listFiles: suspend () -> Result<List<OrgFileEntry>> = { Result.success(emptyList()) },
        listTemplateCandidateFiles: suspend () -> Result<List<OrgFileEntry>> = { Result.success(emptyList()) },
        listFilesWithOpenClock: suspend () -> Result<Set<String>> = { Result.success(emptySet()) },
        listHeadings: suspend (String) -> Result<List<HeadingViewItem>> = { Result.success(emptyList()) },
        startClock: suspend (String, HeadingPath) -> Result<ClockMutationResult> = { _, headingPath ->
            Result.success(ClockMutationResult())
        },
        stopClock: suspend (String, HeadingPath) -> Result<ClockMutationResult> = { _, headingPath ->
            Result.success(ClockMutationResult())
        },
        cancelClock: suspend (String, HeadingPath) -> Result<ClockMutationResult> = { _, headingPath ->
            Result.success(ClockMutationResult())
        },
        listClosedClocks: suspend (String, HeadingPath) -> Result<List<com.example.orgclock.model.ClosedClockEntry>> = { _, _ -> Result.success(emptyList()) },
        editClosedClock: suspend (String, HeadingPath, Int, java.time.ZonedDateTime, java.time.ZonedDateTime) -> Result<Unit> = { _, _, _, _, _ -> Result.success(Unit) },
        deleteClosedClock: suspend (String, HeadingPath, Int) -> Result<Unit> = { _, _, _ -> Result.success(Unit) },
        createL1Heading: suspend (String, String, Boolean) -> Result<Unit> = { _, _, _ -> Result.success(Unit) },
        createL2Heading: suspend (String, HeadingPath, String, Boolean) -> Result<Unit> = { _, _, _, _ -> Result.success(Unit) },
        loadNotificationEnabled: () -> Boolean = { true },
        saveNotificationEnabled: (Boolean) -> Unit = {},
        loadNotificationDisplayMode: () -> NotificationDisplayMode = { NotificationDisplayMode.ActiveOnly },
        saveNotificationDisplayMode: (NotificationDisplayMode) -> Unit = {},
        notificationPermissionGrantedProvider: () -> Boolean = { true },
        loadRootScheduleConfig: (RootReference) -> RootScheduleConfig = { rootReference ->
            RootScheduleConfig(rootUri = rootReference.rawValue)
        },
        loadTemplateFileStatus: suspend (RootScheduleConfig) -> TemplateFileStatus = { config ->
            TemplateFileStatus(
                availability = TemplateAvailability.Missing,
                referenceMode = if (config.templateFileUri == null) TemplateReferenceMode.LegacyHiddenFile else TemplateReferenceMode.Explicit,
                fileId = config.templateFileUri,
                displayName = config.templateFileUri ?: ".orgclock-template.org",
            )
        },
        loadTemplateAutoGenerationFailure: (RootReference) -> String? = { null },
        loadAutoGenerationRuntimeState: suspend (RootReference) -> TemplateAutoGenerationRuntimeState = { TemplateAutoGenerationRuntimeState() },
        saveRootScheduleConfig: suspend (RootScheduleConfig) -> Unit = {},
        syncRootScheduleConfig: suspend (RootScheduleConfig) -> Unit = {},
        runAutoGenerationCatchUp: suspend (RootReference) -> Unit = {},
        syncTemplateTaggedHeading: suspend (String) -> Result<Boolean> = { Result.success(false) },
        syncAddTrustedPeer: suspend (String) -> PeerProbeResult = { peerId ->
            PeerProbeResult(peerId = peerId, reachable = true, checkedAtEpochMs = 1L)
        },
        syncPairTrustedPeer: suspend (PeerRegistrationRequest) -> PeerProbeResult = { request ->
            PeerProbeResult(peerId = request.peerId, reachable = true, checkedAtEpochMs = 1L)
        },
        syncRevokePeer: suspend (String) -> Unit = {},
        syncProbePeer: suspend (String) -> PeerProbeResult = { peerId ->
            PeerProbeResult(peerId = peerId, reachable = true, checkedAtEpochMs = 1L)
        },
        syncFeatureEnabled: Boolean = false,
        syncDebugEnabled: Boolean = false,
        nowProvider: () -> ZonedDateTime = { ZonedDateTime.now() },
        todayProvider: () -> LocalDate = { LocalDate.now() },
    ): OrgClockViewModel {
        return OrgClockViewModel(
            loadSavedRootReference = loadSavedRootReference,
            saveRootReference = saveRootReference,
            openRoot = openRoot,
            restoreSavedRoot = restoreSavedRoot,
            listFiles = listFiles,
            listTemplateCandidateFiles = listTemplateCandidateFiles,
            listFilesWithOpenClock = listFilesWithOpenClock,
            listHeadings = listHeadings,
            startClock = startClock,
            stopClock = stopClock,
            cancelClock = cancelClock,
            listClosedClocks = listClosedClocks,
            editClosedClock = editClosedClock,
            deleteClosedClock = deleteClosedClock,
            createL1Heading = createL1Heading,
            createL2Heading = createL2Heading,
            loadNotificationEnabled = loadNotificationEnabled,
            saveNotificationEnabled = saveNotificationEnabled,
            loadNotificationDisplayMode = loadNotificationDisplayMode,
            saveNotificationDisplayMode = saveNotificationDisplayMode,
            notificationPermissionGrantedProvider = notificationPermissionGrantedProvider,
            loadRootScheduleConfig = loadRootScheduleConfig,
            loadTemplateFileStatus = loadTemplateFileStatus,
            loadTemplateAutoGenerationFailure = loadTemplateAutoGenerationFailure,
            loadAutoGenerationRuntimeState = loadAutoGenerationRuntimeState,
            saveRootScheduleConfig = saveRootScheduleConfig,
            syncRootScheduleConfig = syncRootScheduleConfig,
            runAutoGenerationCatchUp = runAutoGenerationCatchUp,
            syncTemplateTaggedHeading = syncTemplateTaggedHeading,
            syncAddTrustedPeer = syncAddTrustedPeer,
            syncPairTrustedPeer = syncPairTrustedPeer,
            syncRevokePeer = syncRevokePeer,
            syncProbePeer = syncProbePeer,
            syncFeatureEnabled = syncFeatureEnabled,
            syncDebugEnabled = syncDebugEnabled,
            nowProvider = nowProvider,
            todayProvider = todayProvider,
            showPerfOverlay = true,
        )
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherRule : TestWatcher() {
    private val dispatcher = StandardTestDispatcher()

    override fun starting(description: Description) {
        Dispatchers.setMain(dispatcher)
    }

    override fun finished(description: Description) {
        Dispatchers.resetMain()
    }
}
