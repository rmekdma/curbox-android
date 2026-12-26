package neth.iecal.curbox.blockers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.Bundle
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import neth.iecal.curbox.data.db.AppDatabase
import neth.iecal.curbox.data.db.RoomUsageResetRepository
import neth.iecal.curbox.data.models.AppRule
import neth.iecal.curbox.data.models.AppRuleAppGroup
import neth.iecal.curbox.data.models.AppRuleGuardianGrant
import neth.iecal.curbox.data.models.AppRuleOverrideState
import neth.iecal.curbox.data.models.AppRuleRolloverState
import neth.iecal.curbox.data.models.AppRuleScope
import neth.iecal.curbox.data.models.AppRuleSnapshot
import neth.iecal.curbox.data.models.GuardianApprovalGrantOrigin
import neth.iecal.curbox.data.models.GuardianApprovalGrantReceipt
import neth.iecal.curbox.data.models.GuardianApprovalWorkReceipt
import neth.iecal.curbox.data.models.RuleRolloverPool
import neth.iecal.curbox.data.models.Settings
import neth.iecal.curbox.domain.apprules.AppRulePackageScopeReader
import neth.iecal.curbox.domain.apprules.AppRuleReceiverLifecycle
import neth.iecal.curbox.domain.apprules.BlockOverlayCoordinator
import neth.iecal.curbox.domain.apprules.BlockOverlayWindows
import neth.iecal.curbox.domain.apprules.DecisionOutcome
import neth.iecal.curbox.services.BaseBlockingService
import neth.iecal.curbox.ui.activity.GuardianApprovalActivity
import neth.iecal.curbox.utils.ConfigurableUseDayCalculator
import neth.iecal.curbox.utils.DataStoreManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal const val GUARDIAN_WORKER_TARGET_PACKAGE = "com.example.reader"

internal const val GUARDIAN_WORKER_TEST_TIMEOUT_MS = 10_000L

private const val RECEIVED_AT_ELAPSED_MS_EXTRA = "test_received_at_elapsed_ms"

/** When the recording service received this broadcast, in `SystemClock.elapsedRealtime()` ms. */
internal fun Intent.receivedAtElapsedMs(): Long = getLongExtra(RECEIVED_AT_ELAPSED_MS_EXTRA, -1L)

/**
 * A timeout result must come a full 10 seconds after the confirmation it times out was accepted.
 * [acceptedAtElapsedMs] is read just before the accepting call, so it is never later than the
 * real acceptance. The 1 second slack absorbs clock granularity and keeps the check far from the
 * several seconds an inherited, earlier deadline would be off by.
 */
internal fun assertArrivedAfterFullTimeout(result: Intent, acceptedAtElapsedMs: Long) {
    val earliestMs = acceptedAtElapsedMs + 10_000L - 1_000L
    val receivedAtMs = result.receivedAtElapsedMs()
    assertTrue(
        "the timeout arrived ${earliestMs - receivedAtMs} ms before its own 10 second deadline",
        receivedAtMs >= earliestMs
    )
}

internal fun assertTimeoutIdentity(
    fixture: ConfirmationHostFixture,
    result: Intent,
    checkId: String
) {
    assertEquals(
        fixture.screenRequestId,
        result.getStringExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID)
    )
    assertEquals(fixture.operationId, result.getStringExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID))
    assertEquals(checkId, result.getStringExtra(GuardianApprovalActivity.EXTRA_CHECK_ID))
    assertEquals(
        fixture.serviceConnectionId,
        result.getStringExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID)
    )
    assertEquals(
        GuardianApprovalActivity.CONFIRMATION_STATUS_TIMEOUT,
        result.getStringExtra(GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS)
    )
}

internal fun createConfirmationHostFixture(
    includeRemainingRule: Boolean,
    seededWallClockMs: Long = System.currentTimeMillis(),
    fixtureGrantMillis: Long = 60L * 60_000L,
    wrapSettingsInput: ((AppRuleSettingsInput) -> AppRuleSettingsInput)? = null,
    wrapForegroundSource: ((neth.iecal.curbox.domain.apprules.ForegroundObservationSource) ->
        neth.iecal.curbox.domain.apprules.ForegroundObservationSource)? = null,
    ownerPost: OwnerPost = MainHandlerOwnerPost(),
    packageScopeReader: AppRulePackageScopeReader? = null,
    beforeBlockerSetup: ((AppRuleBlocker) -> Unit)? = null
): ConfirmationHostFixture {
    val context = InstrumentationContext.context
    val dataStore = DataStoreManager(context)
    val originalSettings = runBlocking { dataStore.settings.first() }
    val restoreSettings: () -> Unit = {
        updateGuardianHostTestSettings(context) { current ->
            current.copy(
                appRuleSnapshot = originalSettings.appRuleSnapshot,
                appRuleOverrideState = originalSettings.appRuleOverrideState,
                appRuleRolloverState = originalSettings.appRuleRolloverState
            )
        }
    }
    var blocker: AppRuleBlocker? = null

    try {
        val nowMs = seededWallClockMs
        val useDayId = ConfigurableUseDayCalculator(
            resetTime = originalSettings.useDayResetTime
        ).idAt(nowMs)
        val ruleId = "guardian-target-allowance"
        val groupId = "guardian-target"
        val grant = AppRuleGuardianGrant(
            ruleId = ruleId,
            useDayId = useDayId,
            grantedAtMs = nowMs,
            grantedMillis = fixtureGrantMillis
        )
        val receipt = GuardianApprovalWorkReceipt.Grant(
            grant = GuardianApprovalGrantReceipt(
                ruleId = ruleId,
                useDayId = useDayId,
                grantedAtMs = nowMs,
                grantedMillis = fixtureGrantMillis
            ),
            origin = GuardianApprovalGrantOrigin.DIRECT,
            useDayGenerationStartedAtMs = originalSettings.useDayGenerationStartedAtMs
        )
        val rules = buildList {
            add(
                AppRule(
                    id = ruleId,
                    name = "Target allowance",
                    weekdays = (0..6).toSet(),
                    startMinute = 0,
                    endMinute = 0,
                    scope = AppRuleScope.forGroup(groupId),
                    allowedMinutes = 0
                )
            )
            if (includeRemainingRule) {
                add(
                    AppRule(
                        id = "guardian-remaining-denial",
                        name = "Remaining target rule",
                        weekdays = (0..6).toSet(),
                        startMinute = 0,
                        endMinute = 0,
                        scope = AppRuleScope.forGroup(groupId),
                        allowedMinutes = 0
                    )
                )
            }
        }
        val snapshot = AppRuleSnapshot(
            appGroups = listOf(
                AppRuleAppGroup(
                    id = groupId,
                    name = "Guardian target",
                    selectedPackages = listOf(GUARDIAN_WORKER_TARGET_PACKAGE)
                )
            ),
            appRules = rules
        ).normalized()
        val overrideState = AppRuleOverrideState(
            useDayId = useDayId,
            useDayGenerationStartedAtMs = originalSettings.useDayGenerationStartedAtMs,
            grants = listOf(grant)
        )
        val seededSettings = updateGuardianHostTestSettings(context) { current ->
            current.copy(
                appRuleSnapshot = snapshot,
                appRuleOverrideState = overrideState,
                // The service stores a pool for a rule it has not seen. Seeding settled pools
                // keeps it from changing the settings after [seededSettings] is read.
                appRuleRolloverState = AppRuleRolloverState(
                    pools = rules.associate { rule ->
                        rule.id to RuleRolloverPool(
                            ruleId = rule.id,
                            lastSettledUseDayId = useDayId
                        )
                    }
                )
            )
        }
        val screenRequestId = "guardian-host-screen-${java.util.UUID.randomUUID()}"
        val operationId = "guardian-host-operation-${java.util.UUID.randomUUID()}"
        val checkId = "guardian-host-check-${java.util.UUID.randomUUID()}"
        val gateId = "guardian-host-gate-${java.util.UUID.randomUUID()}"
        val workerOutcome = AtomicReference<DecisionOutcome.GuardianApprovalEvaluationReady?>()
        val workerOutcomePublished = CountDownLatch(1)
        val workerOutcomesByCheckId = ConcurrentHashMap<
            String,
            DecisionOutcome.GuardianApprovalEvaluationReady
        >()
        val workerOutcomesPublishedByCheckId = ConcurrentHashMap<String, CountDownLatch>()
        val service = RecordingService().also {
            it.attach(context)
            it.lastBackPressTimeStamp = 0L
        }
        // The attached test service is not a framework-bound AccessibilityService, so the host
        // gates need deterministic foreground and display facts instead of Android's live source.
        val observation = SnapshotForegroundObservation(
            activeWindow = {
                AppRuleBlocker.ActiveWindowSnapshot(packageName = service.packageName)
            },
            applicationWindows = {
                AppRuleBlocker.ApplicationWindowSnapshot(
                    packages = setOf(service.packageName),
                    hasApplicationWindow = true,
                    hasUnknownApplicationWindow = false
                )
            },
            displayState = { SnapshotForegroundObservation.displayStateOf(true, keyguardLocked = false) }
        )
        blocker = AppRuleBlocker(
            depsFactory = { host, depsContext ->
                val deps = DefaultAppRuleDepsFactory.create(host, depsContext)
                deps.copy(
                    foregroundObservationSource = wrapForegroundSource?.invoke(observation.source)
                        ?: observation.source,
                    settingsInput = wrapSettingsInput?.invoke(deps.settingsInput) ?: deps.settingsInput,
                    packageScopeReader = packageScopeReader ?: deps.packageScopeReader
                )
            },
            ownerPost = ownerPost
        ).apply {
            wallClockMsProvider = { seededWallClockMs }
            screenInteractiveProvider = { true }
            keyguardLockedProvider = { false }
            decisionOutcomeSinkObserver = { outcome ->
                if (outcome is DecisionOutcome.GuardianApprovalEvaluationReady &&
                    outcome.request.operationId == operationId
                ) {
                    workerOutcomesByCheckId[outcome.request.checkId] = outcome
                    workerOutcomesPublishedByCheckId
                        .computeIfAbsent(outcome.request.checkId) { CountDownLatch(1) }
                        .countDown()
                    if (outcome.request.checkId == checkId) {
                        workerOutcome.set(outcome)
                        workerOutcomePublished.countDown()
                    }
                }
            }
        }
        val createdBlocker = checkNotNull(blocker)
        beforeBlockerSetup?.invoke(createdBlocker)
        onMain { createdBlocker.setup(service) }
        awaitReady(createdBlocker)
        onMain { createdBlocker.setupReceivers() }
        val serviceConnectionId = getField(createdBlocker, "serviceConnectionId") as String
        return ConfirmationHostFixture(
            context = context,
            service = service,
            blocker = createdBlocker,
            seededSettings = seededSettings,
            receipt = receipt,
            screenRequestId = screenRequestId,
            operationId = operationId,
            checkId = checkId,
            gateId = gateId,
            serviceConnectionId = serviceConnectionId,
            targetPackage = GUARDIAN_WORKER_TARGET_PACKAGE,
            workerOutcome = workerOutcome,
            workerOutcomePublished = workerOutcomePublished,
            workerOutcomesByCheckId = workerOutcomesByCheckId,
            workerOutcomesPublishedByCheckId = workerOutcomesPublishedByCheckId,
            restoreSettings = restoreSettings
        )
    } catch (error: Throwable) {
        try {
            blocker?.let { onMain { it.onDestroy() } }
        } catch (cleanupError: Throwable) {
            if (cleanupError !== error) error.addSuppressed(cleanupError)
        }
        try {
            restoreSettings()
        } catch (restoreError: Throwable) {
            if (restoreError !== error) error.addSuppressed(restoreError)
        }
        throw error
    }
}

internal fun updateGuardianHostTestSettings(
    context: Context,
    transform: (Settings) -> Settings
): Settings {
    val storeField = DataStoreManager::class.java.getDeclaredField("settingsDataStore").apply {
        isAccessible = true
    }
    @Suppress("UNCHECKED_CAST")
    val store = storeField.get(DataStoreManager(context)) as androidx.datastore.core.DataStore<Settings>
    return runBlocking { store.updateData { current -> transform(current) } }
}

internal fun approvalCheckIntent(
    action: String,
    screenRequestId: String,
    operationId: String,
    checkId: String,
    receipt: GuardianApprovalWorkReceipt,
    connectionId: String
): Intent = Intent(action)
    .putExtra(GuardianApprovalActivity.EXTRA_GUARDIAN_PACKAGE, GUARDIAN_WORKER_TARGET_PACKAGE)
    .putExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID, screenRequestId)
    .putExtra(GuardianApprovalActivity.EXTRA_OPERATION_ID, operationId)
    .putExtra(GuardianApprovalActivity.EXTRA_CHECK_ID, checkId)
    .putExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID, connectionId)
    .putExtra(
        GuardianApprovalActivity.EXTRA_RECEIPT_USE_DAY_GENERATION,
        receipt.useDayGenerationStartedAtMs
    )
    .apply {
        when (receipt) {
            is GuardianApprovalWorkReceipt.Grant -> {
                putExtra(
                    GuardianApprovalActivity.EXTRA_APPROVAL_KIND,
                    when (receipt.origin) {
                        GuardianApprovalGrantOrigin.DIRECT ->
                            GuardianApprovalActivity.APPROVAL_KIND_DIRECT
                        GuardianApprovalGrantOrigin.ACCUMULATED_POOL ->
                            GuardianApprovalActivity.APPROVAL_KIND_ACCUMULATED
                    }
                )
                putExtra(GuardianApprovalActivity.EXTRA_RECEIPT_RULE_ID, receipt.grant.ruleId)
                putExtra(GuardianApprovalActivity.EXTRA_RECEIPT_USE_DAY_ID, receipt.grant.useDayId)
                putExtra(
                    GuardianApprovalActivity.EXTRA_RECEIPT_GRANTED_AT_MS,
                    receipt.grant.grantedAtMs
                )
                putExtra(
                    GuardianApprovalActivity.EXTRA_RECEIPT_GRANTED_MILLIS,
                    receipt.grant.grantedMillis
                )
            }
            is GuardianApprovalWorkReceipt.RuleSkip -> {
                putExtra(
                    GuardianApprovalActivity.EXTRA_APPROVAL_KIND,
                    GuardianApprovalActivity.APPROVAL_KIND_SKIP
                )
                putExtra(GuardianApprovalActivity.EXTRA_RECEIPT_RULE_ID, receipt.ruleId)
                putExtra(GuardianApprovalActivity.EXTRA_RECEIPT_USE_DAY_ID, receipt.useDayId)
                putExtra(GuardianApprovalActivity.EXTRA_SKIP_FROM_MS, receipt.skipFromMs)
                putExtra(GuardianApprovalActivity.EXTRA_SKIP_UNTIL_MS, receipt.skipUntilMs)
            }
        }
    }

internal fun guardianLifecycleIntent(
    action: String,
    packageName: String,
    screenRequestId: String,
    connectionId: String,
    previousScreenRequestId: String? = null,
    screenProcess: IBinder? = null
): Intent = Intent(action)
    .putExtra(GuardianApprovalActivity.EXTRA_GUARDIAN_PACKAGE, packageName)
    .putExtra(GuardianApprovalActivity.EXTRA_SCREEN_REQUEST_ID, screenRequestId)
    .putExtra(GuardianApprovalActivity.EXTRA_SERVICE_CONNECTION_ID, connectionId)
    .apply {
        previousScreenRequestId?.let {
            putExtra(GuardianApprovalActivity.EXTRA_PREVIOUS_SCREEN_REQUEST_ID, it)
        }
        screenProcess?.let {
            putExtras(Bundle().apply { putBinder(GuardianApprovalActivity.EXTRA_SCREEN_PROCESS, it) })
        }
    }

/**
 * Stands for the process of a guardian screen. [die] runs every death recipient that was ever
 * linked, also an unlinked one, because a real death can already be on its way when the link goes.
 */
internal class FakeScreenProcess(private var alive: Boolean = true) : Binder() {
    private val recipients = CopyOnWriteArrayList<IBinder.DeathRecipient>()

    override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
        if (!alive) throw DeadObjectException()
        recipients += recipient
    }

    override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean = true

    fun die() {
        alive = false
        recipients.forEach { it.binderDied() }
    }
}

/**
 * Stands in for the Android windows of the block overlay. [shown] gets one entry per cover that
 * appears, not per refresh of an already covered app, so a test can count how many times a denial
 * produced a visible effect. [onShow] sees every show call, including refreshes.
 */
internal class RecordingBlockOverlayWindows(
    private val onCover: (String) -> Unit = {},
    private val onShow: (String) -> Unit = {}
) : BlockOverlayWindows {
    val shown = CopyOnWriteArrayList<String>()
    private val covered = ConcurrentHashMap.newKeySet<String>()

    override fun show(packageName: String) {
        onShow(packageName)
        if (covered.add(packageName)) {
            shown += packageName
            onCover(packageName)
        }
    }

    override fun hide(packageName: String) {
        covered.remove(packageName)
    }

    fun isCovered(packageName: String): Boolean = packageName in covered
}

/** Replaces the blocker's overlay, which only `setup` creates, with a recording one. */
internal fun installRecordingBlockOverlay(
    blocker: AppRuleBlocker,
    onCover: (String) -> Unit = {},
    onShow: (String) -> Unit = {}
): RecordingBlockOverlayWindows {
    val windows = RecordingBlockOverlayWindows(onCover, onShow)
    setField(
        blocker,
        "blockOverlay",
        BlockOverlayCoordinator(
            windows = windows,
            scheduleCheck = {},
            readScreen = {},
            onError = { throw it },
            sendHome = {},
            scheduleOpen = {},
            openGuardianScreen = {},
            canOpenNow = { true }
        )
    )
    return windows
}

/** True when the service has not started the guardian screen. Tests that swap in the recording overlay start no screen on denial. */
internal fun noGuardianLaunch(service: RecordingService): Boolean =
    service.startedActivities.none {
        it.component?.className == GuardianApprovalActivity::class.java.name
    }

internal class RecordingService : BaseBlockingService() {
    val startedActivities = mutableListOf<Intent>()
    val sentBroadcasts = CopyOnWriteArrayList<Intent>()
    var startActivityObserver: ((Intent) -> Unit)? = null
    var sendBroadcastObserver: ((Intent) -> Unit)? = null
    var sendBroadcastCompletionObserver: ((Intent) -> Unit)? = null
    var windowsReads = 0
    var visibleWindows: List<AccessibilityWindowInfo> = emptyList()
    @Volatile var failNextConfirmationStatus: String? = null
    private val broadcastExpectations = CopyOnWriteArrayList<BroadcastExpectation>()

    /**
     * Every receiver registered through this service with its filter. The system's package
     * broadcasts are protected, so a test cannot send them. It calls the receiver found here.
     */
    val registeredReceivers = CopyOnWriteArrayList<Pair<BroadcastReceiver, IntentFilter>>()

    fun attach(context: Context) {
        attachBaseContext(context)
    }

    // ContextCompat reaches one of these by API level, so all of them record.
    private fun recordRegistration(receiver: BroadcastReceiver?, filter: IntentFilter?) {
        if (receiver != null && filter != null) registeredReceivers += receiver to filter
    }

    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? {
        recordRegistration(receiver, filter)
        return super.registerReceiver(receiver, filter)
    }

    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, flags: Int): Intent? {
        recordRegistration(receiver, filter)
        return super.registerReceiver(receiver, filter, flags)
    }

    override fun registerReceiver(
        receiver: BroadcastReceiver?,
        filter: IntentFilter?,
        broadcastPermission: String?,
        scheduler: Handler?
    ): Intent? {
        recordRegistration(receiver, filter)
        return super.registerReceiver(receiver, filter, broadcastPermission, scheduler)
    }

    override fun registerReceiver(
        receiver: BroadcastReceiver?,
        filter: IntentFilter?,
        broadcastPermission: String?,
        scheduler: Handler?,
        flags: Int
    ): Intent? {
        recordRegistration(receiver, filter)
        return super.registerReceiver(receiver, filter, broadcastPermission, scheduler, flags)
    }

    /**
     * Calls the package receiver the blocker registered, on main, as the system does when an
     * app is installed. Fails when none was registered, so a test never passes without it.
     */
    fun deliverPackageAdded() {
        val receiver = checkNotNull(
            registeredReceivers.firstOrNull { (_, filter) -> filter.hasAction(Intent.ACTION_PACKAGE_ADDED) }
        ) { "no receiver for ACTION_PACKAGE_ADDED was registered: ${registeredReceivers.map { it.second.actionsIterator().asSequence().toList() }}" }.first
        onMain { receiver.onReceive(baseContext, Intent(Intent.ACTION_PACKAGE_ADDED)) }
    }

    fun deliverUserPresent() = deliverScreenAction(Intent.ACTION_USER_PRESENT)

    fun deliverScreenOff() = deliverScreenAction(Intent.ACTION_SCREEN_OFF)

    fun deliverScreenOn() = deliverScreenAction(Intent.ACTION_SCREEN_ON)

    private fun deliverScreenAction(action: String) {
        val receiver = checkNotNull(
            registeredReceivers.firstOrNull { (_, filter) -> filter.hasAction(action) }
        ) { "no receiver for $action was registered" }.first
        onMain { receiver.onReceive(baseContext, Intent(action)) }
    }

    override fun startActivity(intent: Intent) {
        startedActivities += intent
        startActivityObserver?.invoke(intent)
    }

    fun expectBroadcast(predicate: (Intent) -> Boolean): BroadcastExpectation =
        BroadcastExpectation(predicate).also(broadcastExpectations::add)

    override fun sendBroadcast(intent: Intent) {
        val recorded = Intent(intent)
            .putExtra(RECEIVED_AT_ELAPSED_MS_EXTRA, android.os.SystemClock.elapsedRealtime())
        sentBroadcasts += recorded
        broadcastExpectations.forEach { expectation ->
            expectation.record(recorded)
            if (expectation.isSatisfied) broadcastExpectations.remove(expectation)
        }
        sendBroadcastObserver?.invoke(recorded)
        try {
            val shouldFail = synchronized(this) {
                if (intent.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT &&
                    failNextConfirmationStatus == intent.getStringExtra(
                        GuardianApprovalActivity.EXTRA_CONFIRMATION_STATUS
                    )
                ) {
                    failNextConfirmationStatus = null
                    true
                } else {
                    false
                }
            }
            if (shouldFail) {
                throw IllegalStateException("Injected confirmation broadcast failure")
            }
            super.sendBroadcast(intent)
        } finally {
            sendBroadcastCompletionObserver?.invoke(recorded)
        }
    }

    override fun getWindows(): MutableList<AccessibilityWindowInfo> {
        windowsReads++
        return visibleWindows.toMutableList()
    }
}

internal class BroadcastExpectation(
    private val predicate: (Intent) -> Boolean
) {
    private val result = AtomicReference<Intent?>()
    private val received = CountDownLatch(1)
    val isSatisfied: Boolean
        get() = result.get() != null

    fun record(intent: Intent) {
        if (predicate(intent)) {
            result.compareAndSet(null, Intent(intent))
            received.countDown()
        }
    }

    /**
     * Waits for a matching broadcast. A timeout message carries [processThreadDiagnostics] and the
     * caller's [diagnostics], because the cause is on other threads and is gone by the time the
     * test reports. Collecting them never replaces the timeout itself.
     */
    fun awaitBroadcast(
        description: String,
        timeoutMs: Long = 10_000L,
        diagnostics: (() -> String)? = null
    ): Intent {
        check(received.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            buildString {
                append("Timed out waiting for ").append(description)
                append(" (").append(timeoutMs).append(" ms)")
                diagnostics?.let { append("\n").append(safeDiagnostics(it)) }
                append("\n").append(safeDiagnostics(::processThreadDiagnostics))
            }
        }
        return checkNotNull(result.get())
    }
}

private fun safeDiagnostics(collect: () -> String): String = try {
    collect()
} catch (error: Throwable) {
    "diagnostics unavailable: $error"
}

/**
 * The main thread stack and every other thread whose stack passes through the app-rule
 * enforcement classes. The decision worker runs on Dispatchers.IO and has no thread name of its
 * own, so frames are the only way to find it. A suspended coroutine has no thread and no frames.
 */
internal fun processThreadDiagnostics(): String = buildString {
    val main = android.os.Looper.getMainLooper().thread
    val current = Thread.currentThread()
    append("main thread state=").append(main.state).append('\n')
    appendStack(main.stackTrace)
    var matched = 0
    Thread.getAllStackTraces().forEach { (thread, stack) ->
        if (thread === main || thread === current) return@forEach
        if (stack.none { it.className.contains("SerializedDecisionWorker") ||
                it.className.contains("AppRuleBlocker") }) return@forEach
        matched++
        append("thread ").append(thread.name).append(" state=").append(thread.state).append('\n')
        appendStack(stack)
    }
    if (matched == 0) {
        append("no other thread has AppRuleBlocker or SerializedDecisionWorker frames\n")
    }
}

private fun StringBuilder.appendStack(stack: Array<StackTraceElement>) {
    stack.take(25).forEach { append("    at ").append(it).append('\n') }
}

internal class ConfirmationHostFixture(
    val context: Context,
    val service: RecordingService,
    val blocker: AppRuleBlocker,
    val seededSettings: Settings,
    val receipt: GuardianApprovalWorkReceipt,
    val screenRequestId: String,
    val operationId: String,
    val checkId: String,
    val gateId: String,
    val serviceConnectionId: String,
    val targetPackage: String,
    val workerOutcome: AtomicReference<DecisionOutcome.GuardianApprovalEvaluationReady?>,
    val workerOutcomePublished: CountDownLatch,
    private val workerOutcomesByCheckId:
        ConcurrentHashMap<String, DecisionOutcome.GuardianApprovalEvaluationReady>,
    private val workerOutcomesPublishedByCheckId: ConcurrentHashMap<String, CountDownLatch>,
    private val restoreSettings: () -> Unit
) : AutoCloseable {
    private val gateIdsToRelease = linkedSetOf<String>()
    private val acceptedGateIds = linkedSetOf<String>()
    private val releasedGateIds = linkedSetOf<String>()
    private var closed = false

    fun armOutcomeGate(gateId: String = this.gateId): Boolean {
        gateIdsToRelease += gateId
        val acknowledgement = service.expectBroadcast {
            it.action == AppRuleBlocker.INTENT_ACTION_TEST_ARM_GUARDIAN_EVALUATION_GATE &&
                it.getStringExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID) == gateId
        }
        sendTestBroadcast(
            Intent(AppRuleBlocker.INTENT_ACTION_TEST_ARM_GUARDIAN_EVALUATION_GATE)
                .putExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID, gateId)
                .putExtra(
                    AppRuleBlocker.EXTRA_TEST_ACK_PACKAGE,
                    context.packageName
                )
        )
        val accepted = acknowledgement.awaitBroadcast(
            "worker outcome gate arm",
            timeoutMs = 2_000L,
            diagnostics = { gateDiagnostics(gateId) }
        ).getBooleanExtra("guardian_test_gate_accepted", false)
        if (accepted) acceptedGateIds += gateId
        return accepted
    }

    fun armOutcomeGateWhenAvailable(baseGateId: String): String {
        repeat(10) { attempt ->
            val gateId = "$baseGateId-$attempt"
            if (armOutcomeGate(gateId)) return gateId
        }
        error("The previous worker outcome gate did not finish")
    }

    /** Sent again for a registered screen, the blocker changes nothing and ends with a dismissal check. */
    fun sendScreenOpened() {
        sendTestBroadcast(
            guardianLifecycleIntent(
                action = GuardianApprovalActivity.INTENT_ACTION_OPENED,
                packageName = targetPackage,
                screenRequestId = screenRequestId,
                connectionId = serviceConnectionId
            )
        )
    }

    fun openScreenAndSubmitCheck() {
        sendScreenOpened()
        submitCheck(
            action = GuardianApprovalActivity.INTENT_ACTION_APPROVAL_STORED,
            checkId = checkId
        )
    }

    fun submitCheck(action: String, checkId: String) {
        sendTestBroadcast(
            approvalCheckIntent(
                action = action,
                screenRequestId = screenRequestId,
                operationId = operationId,
                checkId = checkId,
                receipt = receipt,
                connectionId = serviceConnectionId
            )
        )
    }

    fun receiveCheckSynchronously(action: String, checkId: String) {
        val check = approvalCheckIntent(
            action = action,
            screenRequestId = screenRequestId,
            operationId = operationId,
            checkId = checkId,
            receipt = receipt,
            connectionId = serviceConnectionId
        )
        onMain {
            invokePrivate(
                blocker,
                "receiveGuardianApprovalCheck",
                check,
                action == GuardianApprovalActivity.INTENT_ACTION_APPROVAL_CHECK_RETRY,
                action == GuardianApprovalActivity.INTENT_ACTION_APPROVAL_RECOVER
            )
        }
    }

    fun awaitWorkerOutcome(
        checkId: String,
        timeoutMs: Long = GUARDIAN_WORKER_TEST_TIMEOUT_MS
    ): DecisionOutcome.GuardianApprovalEvaluationReady {
        val published = workerOutcomesPublishedByCheckId.computeIfAbsent(checkId) {
            CountDownLatch(1)
        }
        check(published.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            "The actual serialized worker did not publish check $checkId"
        }
        return checkNotNull(workerOutcomesByCheckId[checkId])
    }

    fun confirmationResults(): List<Intent> = service.sentBroadcasts.filter {
        it.action == GuardianApprovalActivity.INTENT_ACTION_CONFIRMATION_RESULT
    }

    fun releaseOutcomeGate(
        gateId: String = this.gateId,
        requireAccepted: Boolean = gateId in acceptedGateIds
    ) {
        if (gateId !in gateIdsToRelease || gateId in releasedGateIds) return
        val released = service.expectBroadcast {
            it.action == AppRuleBlocker.INTENT_ACTION_TEST_RELEASE_GUARDIAN_EVALUATION_GATE &&
                it.getStringExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID) == gateId
        }
        sendTestBroadcast(
            Intent(AppRuleBlocker.INTENT_ACTION_TEST_RELEASE_GUARDIAN_EVALUATION_GATE)
                .putExtra(AppRuleBlocker.EXTRA_TEST_GATE_ID, gateId)
        )
        val acknowledgement = released.awaitBroadcast(
            "worker outcome gate release",
            diagnostics = { gateDiagnostics(gateId) }
        )
        check(
            !requireAccepted ||
                acknowledgement.getBooleanExtra("guardian_test_gate_accepted", false)
        ) {
            "the worker outcome gate release was rejected"
        }
        releasedGateIds += gateId
    }

    /**
     * What the gate protocol looked like when an arm or release acknowledgement did not arrive.
     * An unanswered arm means the blocker's receiver never ran. A release can also go unanswered
     * by design, when the production gate holder no longer knows the id.
     */
    private fun gateDiagnostics(gateId: String): String = buildString {
        append("gate id=").append(gateId)
        append(" armed(sent)=").append(gateIdsToRelease)
        append(" accepted=").append(acceptedGateIds)
        append(" released=").append(releasedGateIds).append('\n')
        val lifecycle = getField(blocker, "receiverLifecycle")
        if (lifecycle == null) {
            append("receiverLifecycle=null (no receivers registered)")
        } else {
            val lifecycleClass = AppRuleReceiverLifecycle::class.java
            val total = (lifecycleClass.getDeclaredField("registrations")
                .apply { isAccessible = true }.get(lifecycle) as List<*>).size
            val registered = (lifecycleClass.getDeclaredField("registered")
                .apply { isAccessible = true }.get(lifecycle) as List<*>).size
            append("receivers registered=").append(registered).append('/').append(total)
            append(" (the gate receiver is registered last)")
        }
        append(" setupReady=").append(getField(blocker, "setupReady")).append('\n')
        append("last broadcasts sent by the service: ")
        append(service.sentBroadcasts.takeLast(8).joinToString { it.action.orEmpty().substringAfterLast('.') })
    }

    override fun close() {
        if (closed) return
        closed = true

        var cleanupError: Throwable? = null
        fun recordCleanupError(error: Throwable) {
            val previousError = cleanupError
            if (previousError == null) {
                cleanupError = error
            } else if (previousError !== error) {
                previousError.addSuppressed(error)
            }
        }

        gateIdsToRelease.toList().forEach { gateId ->
            try {
                releaseOutcomeGate(
                    gateId = gateId,
                    requireAccepted = gateId in acceptedGateIds
                )
            } catch (error: Throwable) {
                recordCleanupError(error)
            }
        }
        try {
            onMain { blocker.onDestroy() }
        } catch (error: Throwable) {
            recordCleanupError(error)
        }
        try {
            restoreSettings()
        } catch (error: Throwable) {
            recordCleanupError(error)
        }
        cleanupError?.let { throw it }
    }

    private fun sendTestBroadcast(intent: Intent) {
        context.sendBroadcast(intent.setPackage(context.packageName))
    }
}

internal object InstrumentationContext {
    val context: Context
        get() = androidx.test.platform.app.InstrumentationRegistry
            .getInstrumentation()
            .targetContext
}

internal fun setField(target: Any, name: String, value: Any?) {
    target.javaClass.getDeclaredField(name).apply {
        isAccessible = true
        set(target, value)
    }
    if (target is AppRuleBlocker && name == "sessionRepository") {
        val service = target.javaClass.getDeclaredField("service").apply {
            isAccessible = true
        }.get(target) as BaseBlockingService
        target.javaClass.getDeclaredField("usageResetRepository").apply {
            isAccessible = true
            set(target, RoomUsageResetRepository(AppDatabase.getInstance(service)))
        }
    }
}

/**
 * A settings store a test controls. [readCurrent] returns [settings] as they are now, so a test
 * that changes [settings] changes what the blocker's checks see as stored. [updates] delivers
 * the settings once, so a real setup becomes ready. [reads] counts the
 * reads, so a test can wait for a check to look at the store before it asserts that nothing was
 * sent. [afterRead] runs on the reading thread right after each read returns, before the caller
 * continues, so a test can arm a hold for that thread's next post.
 */
internal class StoredSettingsInput(settings: Settings) : AppRuleSettingsInput {
    @Volatile var settings: Settings = settings
    @Volatile var afterRead: (() -> Unit)? = null
    private val readCount = java.util.concurrent.atomic.AtomicInteger()
    val reads: Int get() = readCount.get()

    override suspend fun readCurrent(): Settings =
        settings.also {
            readCount.incrementAndGet()
            afterRead?.invoke()
        }

    // The first value makes a blocker with a real setup ready. Nothing changes after it.
    override val updates: kotlinx.coroutines.flow.Flow<Settings> =
        kotlinx.coroutines.flow.flow { emit(settings) }
}

/**
 * Gives a blocker that skipped `setup` the settings store its checks read. Without it a check
 * that reads the store throws on the uninitialized field. Seed the store with the same snapshot
 * the test applies to the runtime, so the store equals what the runtime applied.
 */
internal fun installStoredSettingsInput(blocker: AppRuleBlocker, input: StoredSettingsInput) {
    setField(blocker, "settingsInput", input)
}

internal fun getField(target: Any, name: String): Any? =
    target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

internal fun invokePrivate(target: Any, name: String, vararg args: Any?) {
    val method = target.javaClass.declaredMethods.first { it.name == name && it.parameterTypes.size == args.size }
    method.isAccessible = true
    method.invoke(target, *args)
}

internal fun invokePrivateResult(target: Any, name: String, vararg args: Any?): Any? {
    val method = target.javaClass.declaredMethods.first { it.name == name && it.parameterTypes.size == args.size }
    method.isAccessible = true
    return method.invoke(target, *args)
}
