package neth.iecal.todo

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.selects.onTimeout
import neth.iecal.plugin.Foreground
import neth.iecal.plugin.Screen
import java.math.BigInteger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import neth.iecal.plugin.Connection
import neth.iecal.plugin.CurboxHost
import neth.iecal.plugin.CurboxPlugin
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class NotificationPermission(val granted: Boolean, val revision: Long = 0)

/** Runs initial reports in the service process; the publisher only sees committed state. */
class InitialMonitor(
    api: TodoApi,
    private val store: LearningStore,
    private val permission: StateFlow<NotificationPermission>,
    private val freshPermission: () -> Boolean,
    private val publish: suspend (StoredLearning, NotificationPermission) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val elapsed: () -> Long = { System.nanoTime() / 1_000_000 },
    private val achievement: suspend (StoredLearning, NotificationPermission, String, Subject, suspend () -> Boolean) -> Unit = { _, _, _, _, _ -> },
    private val subjectPackages: SubjectPackages = SubjectPackages()
) : CurboxPlugin {
    private val api = RecoveringTodoApi(api, store, now)
    private companion object { val cycleMutex = Mutex() }
    private data class Control(val owner: Long, val version: Long, val goalVersions: Map<Pair<String, Subject>, Long>, val registration: Long, val account: String?, val child: String?, val registrations: Map<String, Long>, val ref: String?, val goals: Map<Pair<String, Subject>, Int>, val connected: Boolean, val permission: NotificationPermission, val interval: String)
    private class RegularCycle(var started: Boolean = false)
    private fun today() = java.time.Instant.ofEpochMilli(now()).atZone(ZoneId.of("Asia/Seoul")).toLocalDate().format(DateTimeFormatter.BASIC_ISO_DATE)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override suspend fun run(host: CurboxHost) {
        val owner = withContext(Dispatchers.IO) {
            requireNotNull(store.updateMonitor { doc ->
                var monitor = doc.monitor.resetLearningBaselines().copy(ownerEpoch = Math.addExact(doc.monitor.ownerEpoch, 1))
                val sameAccount = doc.state.accountId != null && doc.state.accountId == monitor.accountId
                val monitorKnown = (monitor.monitorCatalogOrder ?: 0) > (monitor.manualCatalogOrder ?: 0)
                if (sameAccount && (monitorKnown || doc.state.catalogCheckedAt != null)) {
                    monitor = monitor.reconcileCatalog(learningCatalog(doc.state, monitor), doc.sessionRef)
                }
                monitor
            }).monitor.ownerEpoch
        }
        coroutineScope {
            val controls = Channel<Control>(Channel.CONFLATED)
            val finished = Channel<Unit>(Channel.CONFLATED)
            val connectionEpoch = java.util.concurrent.atomic.AtomicLong()
            val dateEpoch = java.util.concurrent.atomic.AtomicLong()
            var lastConnected: Boolean? = null
            launch {
                combine(store.changes, host.observations, permission) { doc, observation, notification ->
                    val connected = observation.connection == Connection.CONNECTED && observation.accessibilityEnabled
                    if (lastConnected != null && lastConnected != connected) connectionEpoch.incrementAndGet()
                    lastConnected = connected
                    Control(owner, doc.monitor.controlRevision, doc.monitor.goalVersions[doc.state.accountId].orEmpty(), doc.monitor.registrationEpoch,
                        doc.state.accountId, doc.monitor.childName, doc.monitor.registeredChildren(), doc.sessionRef,
                        doc.state.goalsByAccount[doc.state.accountId].orEmpty(),
                        observation.connection == Connection.CONNECTED && observation.accessibilityEnabled, notification, doc.monitor.effectiveIntervalSeconds())
                }.distinctUntilChanged().collect { controls.send(it) }
            }
            launch {
                store.changes.map { listOf(it.state.accountId, it.state.children, it.state.reports, it.monitor.manualCatalogOrder, it.monitor.alertSettingsRevision, it.authFailure, it.sessionRef) }
                    .distinctUntilChanged().collect {
                        val latest = withContext(Dispatchers.IO) { store.read() }
                        if (latest.monitor.ownerEpoch == owner) publish(latest, permission.value)
                    }
            }
            val wake = Channel<Unit>(Channel.CONFLATED)
            launch { host.observations.collect { wake.trySend(Unit) } }
            var current: Control? = null
            var running: Job? = null
            var pending = false
            var restartInitial: java.util.concurrent.atomic.AtomicBoolean? = null
            // Whether the last job found nothing to do, such as a goal already reached. It leaves no
            // start time, so it still counts as due. Its end alone must not start the next one.
            val foundNothing = java.util.concurrent.atomic.AtomicBoolean()
            var observedDate = today()
            while (isActive) {
                val waitMillis = current?.let { control ->
                    val doc = withContext(Dispatchers.IO) { store.read() }
                    val interval = runCatching { BigInteger(control.interval).multiply(BigInteger.valueOf(1_000)).min(BigInteger.valueOf(Long.MAX_VALUE)).toLong() }.getOrDefault(60_000)
                    val age = if (doc.monitor.cycleOwner == owner) (elapsed() - doc.monitor.cycleStartedElapsedMillis).coerceAtLeast(0) else interval
                    if (age >= interval) 60_000L else interval - age
                } ?: 60_000L
                val wall = now()
                val zone = ZoneId.of("Asia/Seoul")
                val nextMidnight = java.time.Instant.ofEpochMilli(wall).atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                val untilMidnight = (nextMidnight - wall).coerceAtLeast(1)
                var onlyAnEmptyJobEnded = false
                select<Unit> {
                    controls.onReceive { control ->
                        val old = current
                        if (old?.connected == true && !control.connected) {
                            withContext(Dispatchers.IO) { store.updateMonitor { doc -> if (doc.monitor.ownerEpoch == owner) doc.monitor.resetLearningBaselines() else null } }
                        }
                        val schedulingOnly = old != null && old.copy(goals = control.goals, goalVersions = control.goalVersions, interval = control.interval) == control
                        pending = pending || !schedulingOnly
                        current = control
                        launch {
                            val latest = withContext(Dispatchers.IO) { store.read() }
                            if (latest.monitor.ownerEpoch == owner) publish(latest, control.permission)
                        }
                    }
                    finished.onReceive {
                        if (restartInitial?.get() == true) pending = true
                        onlyAnEmptyJobEnded = foundNothing.get()
                        running = null
                        restartInitial = null
                    }
                    wake.onReceive { }
                    onTimeout(minOf(waitMillis, untilMidnight, 60_000L)) { }
                }
                val date = today()
                if (date != observedDate) {
                    observedDate = date
                    dateEpoch.incrementAndGet()
                    pending = true
                    val reset = withContext(Dispatchers.IO) {
                        store.updateMonitor { doc ->
                            if (doc.monitor.ownerEpoch != owner) null else doc.monitor.resetLearningBaselines()
                        }
                    }
                    if (reset != null) current?.let { publish(reset, it.permission) }
                }
                val control = current
                if (running == null && control != null && control.connected && control.permission.granted && freshPermission() && control.account != null && control.registrations.isNotEmpty() && control.ref != null) {
                    val observation = host.observations.value
                    val subject = if (observation.screen == Screen.UNLOCKED) subjectPackages.subjectFor((observation.foreground as? Foreground.Confirmed)?.packageName) else null
                    val doc = withContext(Dispatchers.IO) { store.read() }
                    val interval = runCatching { BigInteger(control.interval).multiply(BigInteger.valueOf(1_000)).min(BigInteger.valueOf(Long.MAX_VALUE)).toLong() }.getOrDefault(60_000)
                    val due = !onlyAnEmptyJobEnded &&
                        (doc.monitor.cycleOwner != owner || elapsed() - doc.monitor.cycleStartedElapsedMillis >= interval)
                    val autoRetry = doc.authFailure != null && doc.authFailure != LearningFailure.AUTHENTICATION && now() >= doc.authRetryAfter && due
                    val initial = pending || autoRetry
                    if (doc.authFailure != LearningFailure.AUTHENTICATION &&
                        (initial || (subject != null && due)) && doc.monitor.goalVersions[control.account].orEmpty() == control.goalVersions) {
                        pending = false
                        val restart = java.util.concurrent.atomic.AtomicBoolean(false)
                        restartInitial = restart.takeIf { initial }
                        val requestDateEpoch = dateEpoch.get()
                        val requestConnectionEpoch = connectionEpoch.get()
                        foundNothing.set(false)
                        running = launch(Dispatchers.IO) {
                            cycleMutex.withLock {
                                val cycle = if (initial) null else RegularCycle()
                                for ((child, registration) in control.registrations) {
                                    initialize(control.copy(child = child, registration = registration), host, if (initial) null else subject, cycle, restart, dateEpoch, requestDateEpoch, connectionEpoch, requestConnectionEpoch)
                                }
                                if (autoRetry && subject != null) {
                                    val after = store.read()
                                    // A regular report can fail after its initial baseline already succeeded.
                                    val initialSkipped = after.monitor.cycleOwner == doc.monitor.cycleOwner &&
                                        after.monitor.cycleStartedElapsedMillis == doc.monitor.cycleStartedElapsedMillis
                                    if (initialSkipped && after.sessionRef == control.ref &&
                                        after.authFailure == doc.authFailure && after.authRetryAfter == doc.authRetryAfter) {
                                        val regularCycle = RegularCycle()
                                        for ((child, registration) in control.registrations) {
                                            initialize(control.copy(child = child, registration = registration), host, subject, regularCycle, restart, dateEpoch, requestDateEpoch, connectionEpoch, requestConnectionEpoch)
                                        }
                                    }
                                }
                                // A first check asked for by a change may still be followed by a regular one.
                                if (autoRetry || !initial) {
                                    val after = store.read().monitor
                                    foundNothing.set(after.cycleOwner == doc.monitor.cycleOwner &&
                                        after.cycleStartedElapsedMillis == doc.monitor.cycleStartedElapsedMillis)
                                }
                            }
                        }.also { job -> job.invokeOnCompletion { finished.trySend(Unit) } }
                    }
                }
            }
        }
    }

    private suspend fun initialize(control: Control, host: CurboxHost, regularSubject: Subject?, cycle: RegularCycle?, restartInitial: java.util.concurrent.atomic.AtomicBoolean, dateEpoch: java.util.concurrent.atomic.AtomicLong, requestDateEpoch: Long, connectionEpoch: java.util.concurrent.atomic.AtomicLong, requestConnectionEpoch: Long) {
        val date = today()
        fun valid(doc: StoredLearning, subject: Subject? = null): Boolean = doc.monitor.ownerEpoch == control.owner &&
            doc.monitor.registeredChildren()[control.child] == control.registration &&
            doc.state.accountId == control.account && doc.monitor.accountId == control.account && doc.sessionRef == control.ref &&
            (subject == null || (doc.monitor.goalVersions[control.account].orEmpty()[control.child to subject] ?: 0L) == (control.goalVersions[control.child to subject] ?: 0L)) && permission.value == control.permission && control.permission.granted && freshPermission() &&
            host.observations.value.connection == Connection.CONNECTED && host.observations.value.accessibilityEnabled &&
            today() == date && dateEpoch.get() == requestDateEpoch && connectionEpoch.get() == requestConnectionEpoch
        var doc = store.read()
        if (!valid(doc) || doc.monitor.authenticationRequired(control.ref)) return
        if (doc.monitor.catalogRetryRequested || doc.monitor.reportRetryRequested != null) {
            doc = store.updateMonitor { if (valid(it)) it.monitor.migrateRetries(it.sessionRef) else null } ?: return
        }
        val session = try { store.readSession(requireNotNull(control.ref)) } catch (e: LearningSessionUnavailableException) { return }
        if (session.accountId != control.account) return
        val childName = requireNotNull(control.child)
        fun failure(monitor: MonitorState) = monitor.catalogFailureFor(childName)
        fun failureSession(monitor: MonitorState) = monitor.catalogFailureSessionFor(childName)
        fun eligible(intent: RetryIntent?) = intent?.registration == control.registration && intent.sessionRef == control.ref
        fun retry(monitor: MonitorState) = eligible(monitor.catalogRetries[childName])
        fun reportRetry(monitor: MonitorState, key: Pair<String, Subject>) = eligible(monitor.reportRetries[key])
        fun goal(subject: Subject) = control.goals[requireNotNull(control.child) to subject] ?: subject.defaultGoal
        val knownChild = learningCatalog(doc.state, doc.monitor).firstOrNull { it.name == control.child }
        val initialized = knownChild != null && knownChild.userIds.keys.all { subject ->
            val key = knownChild.name to subject
            val report = doc.monitor.reports[key]
            goal(subject) == 0 || (!reportRetry(doc.monitor, key) && ((report?.failed == true && report.initialFailure != false && (doc.monitor.reportFailureSessions[key] == null || doc.monitor.reportFailureSessions[key] == control.ref) && !reportRetry(doc.monitor, key)) ||
                ((report?.failed != true || report.initialFailure == false) && report?.date == date && doc.monitor.baselineEpochs[key] == control.owner &&
                    doc.monitor.baselineRegistrations[key] == control.registration && doc.monitor.baselineSessions[key] == control.ref &&
                    doc.monitor.baselinePermissions[key] == control.permission.revision)))
        }
        if (doc.monitor.reports.any { (key, report) -> report.failure == LearningFailure.AUTHENTICATION && doc.monitor.reportFailureSessions[key] == control.ref }) return
        val needsCatalog = retry(doc.monitor) || (failure(doc.monitor) != null && failureSession(doc.monitor) != null && failureSession(doc.monitor) != control.ref) || (failure(doc.monitor) == null &&
            (!doc.monitor.catalogAttempted || doc.monitor.catalogOwner != control.owner || (doc.monitor.catalogRegistrations[childName] ?: doc.monitor.catalogRegistration) != control.registration || doc.monitor.catalogSession != control.ref || doc.monitor.catalogPermissionRevision != control.permission.revision))
        if (regularSubject == null && initialized && failure(doc.monitor) == null && !needsCatalog) return
        val childBefore = learningCatalog(doc.state, doc.monitor).firstOrNull { it.name == control.child }
        fun needsInitial(subject: Subject): Boolean {
            if (goal(subject) == 0) return false
            val key = requireNotNull(control.child) to subject
            val previous = doc.monitor.reports[key]
            return (previous?.failed != true || previous.initialFailure == false || reportRetry(doc.monitor, key) || (doc.monitor.reportFailureSessions[key] != null && doc.monitor.reportFailureSessions[key] != control.ref)) &&
                (reportRetry(doc.monitor, key) || previous?.date != date || doc.monitor.baselineEpochs[key] != control.owner || doc.monitor.baselineRegistrations[key] != control.registration || doc.monitor.baselineSessions[key] != control.ref || doc.monitor.baselinePermissions[key] != control.permission.revision)
        }
        if (regularSubject == null && !needsCatalog && (failure(doc.monitor) != null || childBefore == null || childBefore.userIds.keys.none(::needsInitial))) return
        if (regularSubject != null) {
            val key = requireNotNull(control.child) to regularSubject
            val previous = doc.monitor.reports[key]
            val hasBaseline = previous?.value != null && previous.date == date && doc.monitor.baselineEpochs[key] == control.owner && doc.monitor.baselineRegistrations[key] == control.registration && doc.monitor.baselineSessions[key] == control.ref && doc.monitor.baselinePermissions[key] == control.permission.revision
            if (goal(regularSubject) == 0 || needsCatalog || failure(doc.monitor) != null || childBefore?.userIds?.containsKey(regularSubject) != true ||
                (previous?.failed == true && (previous.initialFailure != false || !hasBaseline)) ||
                (hasBaseline && previous!!.value!!.count >= goal(regularSubject))) return
        }
        if (regularSubject != null) {
            val observation = host.refreshObservation()
            val expected = subjectPackages.packageFor(regularSubject)
            if (observation.connection != Connection.CONNECTED || !observation.accessibilityEnabled || observation.screen != Screen.UNLOCKED || observation.foreground != Foreground.Confirmed(expected) || !valid(store.read(), regularSubject)) return
        }
        if (cycle == null || !cycle.started) {
            doc = store.updateMonitor { current ->
                if (!valid(current, regularSubject)) null else current.monitor.copy(cycleOwner = control.owner, cycleStartedElapsedMillis = elapsed())
            } ?: return
            if (cycle != null) cycle.started = true
        }
        if (retry(doc.monitor) || (failure(doc.monitor) != null && failureSession(doc.monitor) != null && failureSession(doc.monitor) != control.ref) || (failure(doc.monitor) == null &&
                (!doc.monitor.catalogAttempted || doc.monitor.catalogOwner != control.owner || (doc.monitor.catalogRegistrations[childName] ?: doc.monitor.catalogRegistration) != control.registration || doc.monitor.catalogSession != control.ref || doc.monitor.catalogPermissionRevision != control.permission.revision))) {
            val catalogIntent = doc.monitor.catalogRetries[childName]?.takeIf(::eligible)
            val children = try { api.catalog(session) } catch (e: TodoApiException) {
                currentCoroutineContext().ensureActive()
                val auth = store.read()
                if (auth.authFailure != null && auth.authFailure != LearningFailure.AUTHENTICATION) { publish(auth, control.permission); return }
                val failed = store.updateMonitor { if (valid(it)) it.monitor.copy(catalogAttempted = true, catalogFailure = e.kind, catalogFailureSession = control.ref, catalogFailures = it.monitor.catalogFailures + (childName to e.kind), catalogFailureSessions = it.monitor.catalogFailureSessions + (childName to requireNotNull(control.ref)), catalogRetries = if (catalogIntent != null && it.monitor.catalogRetries[childName] == catalogIntent) it.monitor.catalogRetries - childName else it.monitor.catalogRetries) else null }
                if (failed != null && valid(store.read())) publish(failed, control.permission)
                return
            }
            currentCoroutineContext().ensureActive()
            doc = store.updateMonitor { current ->
                if (!valid(current)) null else current.monitor.copy(catalogAttempted = true, catalogFailure = null, catalogFailureSession = null, catalogFailures = current.monitor.catalogFailures - childName, catalogFailureSessions = current.monitor.catalogFailureSessions - childName, catalogRetries = if (catalogIntent != null && current.monitor.catalogRetries[childName] == catalogIntent) current.monitor.catalogRetries - childName else current.monitor.catalogRetries,
                    catalogRegistrations = current.monitor.catalogRegistrations + (childName to control.registration), catalogOwner = control.owner, catalogRegistration = control.registration, catalogSession = control.ref,
                    catalogPermissionRevision = control.permission.revision, catalogCheckedAt = now(), monitorCatalogOrder = Math.addExact(maxOf(current.monitor.manualCatalogOrder ?: 0, current.monitor.monitorCatalogOrder ?: 0), 1), children = children).reconcileCatalog(children, current.sessionRef)
            } ?: return
            if (valid(store.read())) publish(doc, control.permission)
        }
        if (failure(doc.monitor) != null) return
        val child = learningCatalog(doc.state, doc.monitor).firstOrNull { it.name == control.child } ?: return
        for ((subject, id) in child.userIds) {
            if (regularSubject != null && subject != regularSubject) continue
            doc = store.read()
            if (doc.monitor.authenticationRequired(control.ref)) return
            if (learningSubjects(doc.state, doc.monitor, child.name)[subject] != id) continue
            val key = child.name to subject
            val goal = goal(subject)
            if (goal == 0) continue
            if (!valid(doc, subject)) {
                if (regularSubject == null && valid(doc)) {
                    restartInitial.set(true)
                }
                return
            }
            val previous = doc.monitor.reports[key]
            val hasBaseline = previous?.value != null && previous.date == date && doc.monitor.baselineEpochs[key] == control.owner && doc.monitor.baselineRegistrations[key] == control.registration && doc.monitor.baselineSessions[key] == control.ref && doc.monitor.baselinePermissions[key] == control.permission.revision
            if (regularSubject == null && ((previous?.failed == true && previous.initialFailure != false && !reportRetry(doc.monitor, key) && (doc.monitor.reportFailureSessions[key] == null || doc.monitor.reportFailureSessions[key] == control.ref)) || (!reportRetry(doc.monitor, key) && (previous?.failed != true || previous.initialFailure == false) && previous?.date == date && doc.monitor.baselineEpochs[key] == control.owner && doc.monitor.baselineRegistrations[key] == control.registration && doc.monitor.baselineSessions[key] == control.ref &&
                    doc.monitor.baselinePermissions[key] == control.permission.revision))) continue
            val reportIntent = doc.monitor.reportRetries[key]?.takeIf(::eligible)
            val result = try { ReportState(api.report(session, subject, id, date), now(), date) }
                catch (e: TodoApiException) { (previous ?: ReportState(date = date)).copy(failed = true, failure = e.kind, initialFailure = regularSubject == null || !hasBaseline) }
            currentCoroutineContext().ensureActive()
            val auth = store.read()
            if (result.failed && auth.authFailure != null && auth.authFailure != LearningFailure.AUTHENTICATION) { publish(auth, control.permission); return }
            var achieved = false
            val committed = store.updateMonitor { current ->
                val old = current.monitor.reports[key]
                achieved = regularSubject != null && goal > 0 && !result.failed && result.value != null &&
                    old?.value != null && old.date == date && old.value.count < goal && result.value.count >= goal &&
                    current.monitor.baselineEpochs[key] == control.owner && current.monitor.baselineRegistrations[key] == control.registration &&
                    current.monitor.baselineSessions[key] == control.ref && current.monitor.baselinePermissions[key] == control.permission.revision
                if (!valid(current, subject) || learningSubjects(current.state, current.monitor, child.name)[subject] != id) null else current.monitor.copy(reports = current.monitor.reports + (key to result),
                    reportVersions = current.monitor.reportVersions + (key to Math.addExact(current.monitor.reportVersions[key] ?: 0, 1)),
                    latestAchievements = if (achieved) current.monitor.latestAchievements + ((requireNotNull(control.account) to child.name) to subject) else current.monitor.latestAchievements,
                    reportRetries = if (reportIntent != null && current.monitor.reportRetries[key] == reportIntent) current.monitor.reportRetries - key else current.monitor.reportRetries,
                    reportFailureSessions = if (result.failed) current.monitor.reportFailureSessions + (key to requireNotNull(control.ref)) else current.monitor.reportFailureSessions - key,
                    baselineEpochs = if (result.failed) current.monitor.baselineEpochs else current.monitor.baselineEpochs + (key to control.owner),
                    baselineRegistrations = if (result.failed) current.monitor.baselineRegistrations else current.monitor.baselineRegistrations + (key to control.registration),
                    baselineSessions = if (result.failed) current.monitor.baselineSessions else current.monitor.baselineSessions + (key to requireNotNull(control.ref)),
                    baselinePermissions = if (result.failed) current.monitor.baselinePermissions else current.monitor.baselinePermissions + (key to control.permission.revision))
            }
            if (committed == null) {
                if (regularSubject == null && (store.read().monitor.goalVersions[control.account].orEmpty()[key] ?: 0L) != (control.goalVersions[key] ?: 0L)) restartInitial.set(true)
                return
            }
            doc = committed
            if (achieved) {
                currentCoroutineContext().ensureActive()
                val version = doc.monitor.reportVersions[key]
                achievement(doc, control.permission, child.name, subject) {
                    currentCoroutineContext().ensureActive()
                    val latest = store.read()
                    valid(latest, subject) && latest.monitor.reportVersions[key] == version
                }
            } else if (valid(store.read())) publish(doc, control.permission)
            if (result.failure == LearningFailure.AUTHENTICATION) return
        }
    }
}
