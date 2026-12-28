package com.gccwebos.android.portal

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.gccwebos.android.core.AuthorizedConfig
import com.gccwebos.android.vpn.RoutingMode
import com.gccwebos.android.vpn.RoutingModeSource
import com.gccwebos.android.vpn.SafeProxyConfig
import com.gccwebos.android.vpn.UnsafeProxyConfiguration
import org.json.JSONObject
import com.gccwebos.android.commerce.CommerceJson
import com.gccwebos.android.commerce.CommerceModel
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext

/** The login contract uses ECMAScript String.trim, which differs from Kotlin's whitespace set. */
internal fun normalizedLoginPassword(password: String): String = password.trim { character ->
    character in '\u0009'..'\u000D' || character in '\u2000'..'\u200A' ||
        character in " \u00A0\u1680\u2028\u2029\u202F\u205F\u3000\uFEFF"
}

/** One delivery at a time, scoped to the exact account, session and resource. */
class PortalRepository(private val transport: PortalTransport, private val store: DeliveryStore,
    private val policy: OriginPolicy, private val elapsed: () -> Long,
    private val now: () -> Instant = Instant::now,
    private val subscription: SubscriptionSource = SubscriptionTransport(policy),
    private val sessions: SessionStore = MemorySessionStore(),
    profiles: LocalProfileStore = MemoryLocalProfileStore(),
    private val allowHostnamePreparation: Boolean = false,
    manualSources: ManualSourceStore? = null,
    externalSubscription: SubscriptionSource = ManualSubscriptionTransport(),
    nodeChoices: NodeChoiceStore? = null,
    nodeOverrides: NodeOverrideStore? = null,
    authority: LocalSubscriptionAuthority = LocalSubscriptionAuthority.process,
    routingModes: RoutingModeSource = RoutingModeSource { RoutingMode.Global },
    private val passwordGateway: PasswordGateway = HttpsPasswordGateway()) {
    val localSubscriptions = LocalSubscriptionManager(store, profiles, subscription, policy, now, authority = authority,
        allowHostnamePreparation = allowHostnamePreparation, manualSources = manualSources, externalSource = externalSubscription,
        nodeChoices = nodeChoices, nodeOverrides = nodeOverrides, routingModes = routingModes)
    private val mutex = Mutex()
    private val generation = AtomicLong()
    private val activationLock = Any()
    private var configurationGeneration = 0L
    @Volatile private var session: Session? = null
    // Memory-only evidence of actual parsed reads, including the legacy import path.
    private var overviewRevision = 0L
    private var overviewIssuedSequence = 0L
    private var overviewAcceptedSequence = 0L
    private var overviewIdentity: AccountUsageResourceIdentity? = null
    private class OverviewReadLease(val session: Session, val epoch: Long, val issuedSequence: Long,
        val resourceRevision: Long)
    private var imported: AuthorizedConfig? = null
    private var importedUntil: Instant? = null
    private var importedGeneration: Long? = null
    private fun invalidateImport() { imported?.close(); imported = null; importedUntil = null; importedGeneration = null }
    @Volatile private var totpExpiry: Pair<String, Long>? = null

    /** The form and final submission share the repository's monotonic clock. */
    internal fun remainingHumanChallengeMillis(challenge: HumanChallenge): Long =
        (challenge.expiresElapsed - elapsed()).coerceAtLeast(0L)

    suspend fun humanChallenge(): HumanChallenge = guarded {
        val response = transport.request("/api/portal/human-challenges", JSONObject().put("scope", "portal_login").toString())
        expect(response, setOf(201), false)
        val value = JSONObject(response.body).getJSONObject("challenge")
        val lifetime = value.getLong("expiresInSeconds")
        require(lifetime in 1..3600)
        HumanChallenge(value.optString("challengeRef").ifBlank { value.getString("id") }, value.getString("prompt"), elapsed() + lifetime * 1000)
    }
    suspend fun login(account: String, password: String, challenge: HumanChallenge, answer: String): LoginResult {
        val submittedPassword = normalizedLoginPassword(password)
        if (submittedPassword.isEmpty()) throw PortalFailure(PortalFailure.Reason.LOGIN_FAILED)
        val epoch = synchronized(activationLock) { generation.incrementAndGet().also { session = null; totpExpiry = null } }
        return mutex.withLock {
            guarded {
                checkGeneration(epoch)
                invalidateImport()
                sessions.clear()
                if (elapsed() >= challenge.expiresElapsed) throw PortalFailure(PortalFailure.Reason.LOGIN_FAILED)
                totpExpiry = null
                val body = JSONObject().put("accountId", account).put("password", submittedPassword).put("rememberMe", false)
                    .put("humanVerification", JSONObject().put("challengeRef", challenge.reference).put("answer", answer))
                val response = transport.request("/api/portal/password/session", body.toString())
                expect(response, setOf(200, 202), false)
                val context = currentCoroutineContext()
                context.ensureActive()
                synchronized(activationLock) {
                    checkGeneration(epoch)
                    if (response.status == 202) {
                        val value = JSONObject(response.body).getJSONObject("challenge")
                        require(value.getString("status") == "second_factor_required")
                        val factors = value.getJSONArray("availableFactors")
                        require((0 until factors.length()).any { factors.getString(it) == "totp" })
                        val reference = value.getString("challengeRef")
                        val ttl = java.time.Duration.between(now(), Instant.parse(value.getString("expiresAt"))).toMillis()
                        require(ttl > 0)
                        totpExpiry = reference to (elapsed() + minOf(ttl, 300000))
                        LoginResult.TotpRequired(reference)
                    } else acceptSession(response.body, epoch, context)
                }
            }
        }
    }
    suspend fun totp(reference: String, code: String): LoginResult.Authenticated {
        val context = currentCoroutineContext()
        val epoch = synchronized(activationLock) { generation.get() }
        return mutex.withLock {
            guarded {
                checkGeneration(epoch)
                val ticket = totpExpiry
                if (ticket == null || ticket.first != reference || elapsed() >= ticket.second) {
                    totpExpiry = null; throw PortalFailure(PortalFailure.Reason.LOGIN_FAILED)
                }
                val response = transport.request("/api/portal/password/second-factor", JSONObject().put("challengeRef", reference)
                    .put("factor", "totp").put("code", code).toString())
                expect(response, setOf(200), false); currentCoroutineContext().ensureActive(); checkGeneration(epoch); acceptSession(response.body, epoch, context)
            }
        }
    }
    private fun acceptSession(body: String, epoch: Long, context: CoroutineContext): LoginResult.Authenticated = synchronized(activationLock) {
        context.ensureActive()
        checkGeneration(epoch)
        invalidateImport()
        val value = PortalJson.session(JSONObject(body), elapsed())
        require(value.valid(now(), elapsed()))
        localSubscriptions.whenLegacySource {
            val prior = store.read()
            context.ensureActive()
            if (prior != null && prior.accountId != value.accountId) { store.clear() }
        }
        context.ensureActive()
        totpExpiry = null
        try {
            sessions.save(SavedSession.capture(value, now(), elapsed()))
            context.ensureActive(); checkGeneration(epoch)
        } catch (failure: Throwable) { sessions.clear(); throw failure }
        session = value
        LoginResult.Authenticated(value)
    }
    /** Read-only server validation before a saved native token can expose authenticated UI. */
    suspend fun restoreSession(): Session? {
        val epoch = synchronized(activationLock) { generation.incrementAndGet().also { session = null; totpExpiry = null } }
        return mutex.withLock { guarded {
            checkGeneration(epoch); invalidateImport()
            val saved = sessions.read() ?: return@guarded null
            val value = saved.restore(now(), elapsed())
            if (value == null) { sessions.clear(); return@guarded null }
            val response = transport.request("/api/portal/resources/current/overview", session = value.token)
            expectCurrent(response, setOf(200), epoch)
            PortalJson.resource(response.body) // Unknown/malformed data never admits a saved session.
            val context = currentCoroutineContext(); context.ensureActive()
            synchronized(activationLock) {
                checkGeneration(epoch)
                if (!value.valid(now(), elapsed())) { sessions.clear(); throw PortalFailure(PortalFailure.Reason.SESSION_EXPIRED) }
                localSubscriptions.whenLegacySource {
                    val prior = store.read()
                    if (prior != null && prior.accountId != value.accountId) { store.clear() }
                }
                try {
                    sessions.save(SavedSession.capture(value, now(), elapsed()))
                } catch (failure: Throwable) { sessions.clear(); throw failure }
                // A cancelled UI owner must not delete an already saved, still-valid session.
                context.ensureActive(); checkGeneration(epoch)
                session = value
            }
            value
        } }
    }

    suspend fun security(): AccountSecurity = mutex.withLock { guarded {
        val epoch = generation.get(); val active = activeSession()
        val response = transport.request("/api/portal/security/current", session = active.token)
        expectCurrent(response, setOf(200), epoch); checkGeneration(epoch); activeSession()
        PortalJson.security(response.body)
    } }
    /** Forgot-password email code; unauthenticated, no session touched. */
    suspend fun forgotPassword(email: String) = passwordGateway.forgot(email)
    suspend fun confirmForgotPassword(email: String, code: String, newPassword: String) =
        passwordGateway.confirm(email, code, newPassword)
    /** Signed-in change: bound to the exact active session generation. */
    suspend fun changePassword(current: String, newPassword: String): Unit = mutex.withLock {
        val epoch = generation.get(); val active = activeSession()
        passwordGateway.change(active.token, current, newPassword)
        checkGeneration(epoch); activeSession()
    }
    suspend fun refresh(): Resource = mutex.withLock { guarded { refreshLocked() } }
    private suspend fun refreshLocked(epoch: Long = generation.get()): Resource = refreshOverviewLocked(epoch).resource
    /** Existing import refresh semantics, now carrying the identity of that exact read. */
    internal suspend fun refreshWithObservation(): BoundAccountOverview = mutex.withLock { guarded { refreshOverviewLocked() } }
    private suspend fun refreshOverviewLocked(epoch: Long = generation.get()): BoundAccountOverview {
        // Failed or superseded refreshes must not leave an old profile eligible for use.
        synchronized(activationLock) { configurationGeneration++; invalidateImport() }
        val lease = captureOverviewRead(expectedEpoch = epoch)
        val response = transport.request("/api/portal/resources/current/overview", session = lease.session.token)
        return acceptOverviewResponse(response, lease)
    }

    /** Only an overview GET. HTTP awaits outside the mutex so logout/new login can proceed. */
    internal suspend fun readAccountOverview(expectedOwner: AccountUsageOwner,
        expectedRepositoryEpoch: Long? = null): BoundAccountOverview = guarded {
        val captured = mutex.withLock {
            captureOverviewRead(expectedOwner, expectedRepositoryEpoch)
        }
        val response = transport.request("/api/portal/resources/current/overview", session = captured.session.token)
        mutex.withLock { acceptOverviewResponse(response, captured) }
    }

    /** Atomic authentication context only: no HTTP, resource inference or access credentials. */
    internal suspend fun captureAccountUsageAuthentication(expectedOwner: AccountUsageOwner): AccountUsageAuthentication = mutex.withLock { guarded {
        synchronized(activationLock) {
            val epoch = generation.get(); val active = activeSession()
            if (AccountUsageOwner.fromSession(active) != expectedOwner) throw CancellationException("Overview owner changed")
            AccountUsageAuthentication(expectedOwner, epoch)
        }
    } }

    private fun captureOverviewRead(expectedOwner: AccountUsageOwner? = null, expectedEpoch: Long? = null): OverviewReadLease = synchronized(activationLock) {
        val epoch = generation.get(); val active = activeSession()
        if (expectedEpoch != null && expectedEpoch != epoch) throw CancellationException("Overview authentication changed")
        if (expectedOwner != null && AccountUsageOwner.fromSession(active) != expectedOwner) throw CancellationException("Overview owner changed")
        OverviewReadLease(active, epoch, ++overviewIssuedSequence, overviewRevision)
    }

    private fun checkOverviewOwner(captured: Session, epoch: Long, expected: AccountUsageOwner) = synchronized(activationLock) {
        checkGeneration(epoch)
        val current = activeSession()
        if (AccountUsageOwner.fromSession(current) != expected || AccountUsageOwner.fromSession(captured) != expected)
            throw CancellationException("Overview owner changed")
    }

    private fun acceptOverviewResponse(response: WireResponse, lease: OverviewReadLease): BoundAccountOverview = synchronized(activationLock) {
        val owner = AccountUsageOwner.fromSession(lease.session)
        checkOverviewOwner(lease.session, lease.epoch, owner)
        // Both fences are captured at request start. Failures never advance the accepted fence.
        if (lease.issuedSequence < overviewAcceptedSequence || lease.resourceRevision != overviewRevision)
            throw CancellationException("Overview read superseded")
        expectCurrent(response, setOf(200), lease.epoch)
        val resource = PortalJson.resource(response.body)
        checkOverviewOwner(lease.session, lease.epoch, owner)
        val identity = AccountUsageResourceIdentity.of(resource)
        if (overviewIdentity != identity) { overviewIdentity = identity; overviewRevision++ }
        overviewAcceptedSequence = lease.issuedSequence
        BoundAccountOverview(AccountUsageReadContext(owner, lease.epoch, overviewRevision, lease.issuedSequence), resource)
    }

    /** Called after sign-in and on explicit refresh. No production connection or VPN permission. */
    suspend fun refreshAndImport(onResource: (Resource) -> Unit = {},
        onDeliveryReceived: () -> Unit = {}): ImportSnapshot = importFresh(onResource, onDeliveryReceived)

    internal suspend fun refreshAndImportObserved(onOverview: (BoundAccountOverview) -> Unit,
        onDeliveryReceived: () -> Unit = {}): ImportSnapshot = importFresh(onDeliveryReceived = onDeliveryReceived, onOverview = onOverview)

    internal suspend fun prepareFreshConnection(requested: String?, resolver: ConnectionLineResolver,
        files: AtomicPreparedConfigStore): AuthorizedConfig? {
        var prepared: AuthorizedConfig? = null
        var consumed = false
        try {
            importFresh(selection = { resource -> resolver.resolve(resource, requested)?.also {
                require(requested == null || requested == it.lineId)
            } }, onPrepared = { resource, selected, bytes, epoch, revision ->
                prepared = AuthorizedConfig(selected.lineId, bytes) { action ->
                    synchronized(activationLock) {
                        check(!consumed) { "Preparation already consumed" }
                        consumed = true
                        checkGeneration(epoch)
                        activeSession()
                        check(configurationGeneration == revision && resource.validUntil > now()) {
                            "Preparation expired"
                        }
                        val copy = requireNotNull(prepared).copyMaterial()
                        try { files.replace(copy) } finally { copy.fill(0) }
                        activeSession()
                        check(resource.validUntil > now()) { "Preparation expired" }
                        // Commit and engine acceptance are one account/attempt-fenced handoff.
                        action()
                    }
                }
            })
            currentCoroutineContext().ensureActive()
            return prepared
        } catch (failure: Throwable) { prepared?.close(); throw failure }
    }

    private suspend fun importFresh(onResource: (Resource) -> Unit = {}, onDeliveryReceived: () -> Unit = {},
        selection: ((Resource.Available) -> ResolvedConnectionLine?)? = null,
        onPrepared: ((Resource.Available, ResolvedConnectionLine, ByteArray, Long, Long) -> Unit)? = null,
        onOverview: (BoundAccountOverview) -> Unit = {},
    ): ImportSnapshot = mutex.withLock { localSubscriptions.withLegacySource {
        guarded {
            val epoch = generation.get()
            val clearVersion = localSubscriptions.captureClearVersion()
            val overview = refreshOverviewLocked(epoch)
            val resource = overview.resource
            onResource(resource)
            onOverview(overview)
            checkGeneration(epoch)
            val inactive = when {
                resource == Resource.None -> ImportStatus.NO_RESOURCE
                resource == Resource.Reconciliation -> ImportStatus.RECONCILIATION
                resource is Resource.Available && resource.validUntil <= now() -> ImportStatus.EXPIRED
                resource is Resource.Available && resource.usage.status in setOf("measured", "measured_zero") &&
                    resource.usage.remainingBytes == 0L -> ImportStatus.QUOTA_EXHAUSTED
                else -> null
            }
            if (inactive != null) return@guarded ImportSnapshot(resource, inactive)
            resource as Resource.Available
            val selected = if (selection != null) selection(resource)
                ?: return@guarded ImportSnapshot(resource, ImportStatus.UNSUPPORTED_CONFIGURATION)
                else ResolvedConnectionLine(resource.reference + ":offline-preview-index-0", 0)
            val recovery = if (onPrepared == null) acquireForImportLocked(resource, overview, epoch, clearVersion) else null
            val record = (if (onPrepared != null) acquireFreshLocked(resource, epoch) else recovery?.record)
                ?: return@guarded ImportSnapshot(resource, ImportStatus.WAITING_DELIVERY)
            checkGeneration(epoch); activeSession()
            onDeliveryReceived()
            val read = subscription.read(requireNotNull(record.url))
            val raw = read.bytes
            // Display-only report from this download's own response; null is unknown.
            val usage = read.usage?.let { SubscriptionUsage.observed(it, now()) }
            try {
                checkGeneration(epoch); activeSession(); currentCoroutineContext().ensureActive()
                if (resource.validUntil <= now()) return@guarded ImportSnapshot(resource, ImportStatus.EXPIRED)
                // Offline compatibility preview only: list order is not a stable line ID or
                // server recommendation. Production has no gateway/service consuming this profile.
                // Every node is validated even though only index 0 is retained for this preview.
                val nodes = try {
                    if (allowHostnamePreparation && onPrepared == null) SafeProxyConfig.validateForPreparation(raw)
                    else SafeProxyConfig.inspect(raw)
                }
                    catch (failure: UnsafeProxyConfiguration) {
                        return@guarded ImportSnapshot(resource, ImportStatus.UNSUPPORTED_CONFIGURATION, rejection = failure.reason)
                    }
                // Offline preview projects the first supported node, never an
                // excluded unsupported type or provider notice at index 0.
                val previewIndex = if (selection != null) selected.index
                    else (nodes.firstOrNull { !it.info && it.supported }
                        ?: nodes.firstOrNull { !it.info })?.index ?: -1
                val projected = try { SafeProxyConfig.project(raw, previewIndex) }
                    catch (failure: UnsafeProxyConfiguration) {
                        // The projection only builds the connection preview. A hostname
                        // endpoint is a connection-time concern (resolution is separately
                        // authorized when a connection is prepared); it must not abort the
                        // profile commit below or leave the legacy recovery journal stuck
                        // forever, which would brick node selection for the whole
                        // subscription. With projected == null no connection config is
                        // produced from a hostname profile in this build, so the
                        // connection-time gate is unchanged.
                        if (onPrepared == null &&
                            failure.reason == SafeProxyConfig.RejectionReason.EndpointHostname) null
                        else return@guarded ImportSnapshot(resource, ImportStatus.UNSUPPORTED_CONFIGURATION, nodes, failure.reason)
                    }
                try {
                    val context = currentCoroutineContext()
                    checkGeneration(epoch); activeSession(); context.ensureActive()
                    synchronized(activationLock) {
                        checkGeneration(epoch)
                        if (onPrepared != null) onPrepared(resource, selected, requireNotNull(projected), epoch, configurationGeneration)
                        else {
                            checkImportObservation(overview, epoch, clearVersion)
                            if (recovery?.journal != null) {
                                localSubscriptions.rememberRecoveredLegacy(raw, recovery.journal, resource.validUntil, usage) {
                                    context.ensureActive(); checkImportObservation(overview, epoch, clearVersion)
                                }
                            } else localSubscriptions.remember(raw, requireNotNull(record.url), resource.validUntil, usage)
                            invalidateImport()
                            // Hostname profiles remain original artifacts. Resolution belongs only
                            // to the fresh physical-network connection attempt, never this preview.
                            imported = projected?.let { AuthorizedConfig(selected.lineId, it) }
                            importedUntil = resource.validUntil
                            importedGeneration = epoch
                        }
                    }
                } finally { projected?.fill(0) }
                ImportSnapshot(resource, ImportStatus.IMPORTED, nodes)
            } finally { raw.fill(0) }
        }
    } }

    /** Cached offline preview only. NEVER use as a fresh connect/reconnect/switch source.
     * Not evidence that a tunnel was started or traffic verified.
     * Consumers own/close their copy. Production VPN remains separately gated off.
     */
    suspend fun copyImportedConfig(): AuthorizedConfig? = mutex.withLock {
        guarded {
            activeSession()
            if (importedGeneration != generation.get() || importedUntil?.let { it <= now() } != false) { invalidateImport(); return@guarded null }
            val value = imported ?: return@guarded null
            val bytes = value.copyMaterial()
            try { AuthorizedConfig(value.lineId, bytes) } finally { bytes.fill(0) }
        }
    }

    /** Commerce shares the authenticated session but cannot read or mutate delivery credentials. */
    suspend fun commerce(path: String, body: String? = null, key: String? = null, expectedSession: String? = null): WireResponse = mutex.withLock {
        guarded {
            require(path.startsWith("/api/portal/commerce/") || path.startsWith("/api/portal/catalog/") ||
                path.startsWith("/api/portal/coins/"))
            val epoch = generation.get(); val active = activeSession()
            if (expectedSession != null && expectedSession != sessionBinding(active.token)) throw CancellationException("Commerce session changed")
            val response = transport.commerce(path, body, active.token, key)
            checkGeneration(epoch); activeSession()
            if (response.status == 401) expectCurrent(response, emptySet(), epoch)
            response
        }
    }
    /**
     * A read of an OPTIONAL commerce route. A 401 or 404 is the server's way of saying the route does not exist for this
     * deployment (a disabled feature falls through to the protected fallback), so unlike [commerce] it neither
     * invalidates the session nor throws; every other status is returned for the caller to judge.
     */
    suspend fun commerceOptional(path: String, expectedSession: String? = null): WireResponse = mutex.withLock {
        guarded {
            require(path.startsWith("/api/portal/commerce/") && '?' !in path)
            val epoch = generation.get(); val active = activeSession()
            if (expectedSession != null && expectedSession != sessionBinding(active.token)) throw CancellationException("Commerce session changed")
            val response = transport.commerce(path, null, active.token, null)
            checkGeneration(epoch); activeSession()
            response
        }
    }
    suspend fun remainingSessionMillis(): Long = mutex.withLock {
        val value = activeSession()
        minOf(value.lifetimeMillis - (elapsed() - value.receivedElapsed),
            java.time.Duration.between(now(), value.expiresAt).toMillis(), SavedSession.MAX_NATIVE_SESSION_MILLIS).also { require(it > 0) }
    }
    /** Referral cannot broaden the commerce paths or operate on a replaced native session. */
    internal suspend fun referral(path: String, body: String? = null, expectedSession: String? = null): WireResponse = mutex.withLock {
        guarded {
            require(ReferralJson.validRequest(path, body))
            val epoch = generation.get(); val active = activeSession()
            require(active.token.value.isNotBlank() && active.token.value.length <= 8192 && active.token.value.none { it.isISOControl() })
            if (expectedSession != null && expectedSession != sessionBinding(active.token)) throw CancellationException("Referral session changed")
            val response = transport.referral(path, body, active.token)
            currentCoroutineContext().ensureActive(); checkGeneration(epoch); activeSession()
            if (response.status == 401) expectCurrent(response, emptySet(), epoch)
            response
        }
    }
    /** Notifications cannot broaden the commerce paths or operate on a replaced native session. */
    internal suspend fun notifications(path: String, body: String? = null, expectedSession: String? = null): WireResponse = mutex.withLock {
        guarded {
            require(com.gccwebos.android.notifications.NotificationJson.validRequest(path, body))
            val epoch = generation.get(); val active = activeSession()
            require(active.token.value.isNotBlank() && active.token.value.length <= 8192 && active.token.value.none { it.isISOControl() })
            if (expectedSession != null && expectedSession != sessionBinding(active.token)) throw CancellationException("Notification session changed")
            val response = transport.notifications(path, body, active.token)
            currentCoroutineContext().ensureActive(); checkGeneration(epoch); activeSession()
            if (response.status == 401) expectCurrent(response, emptySet(), epoch)
            response
        }
    }
    suspend fun commerceSessionBinding(): String = mutex.withLock { sessionBinding(activeSession().token) }
    suspend fun commerceAccountBinding(): String = mutex.withLock {
        // Stable account-scoped recovery survives reauthentication without saving account PII or tokens.
        sessionBinding(Secret(activeSession().accountId))
    }
    suspend fun acquire(resource: Resource.Available): Unit = mutex.withLock {
        localSubscriptions.withLegacySource { guarded { acquireLocked(resource); Unit } }
    }
    /** A partial profile write must not make the account UI bypass authenticated recovery. */
    internal fun hasPendingLegacyRecovery(): Boolean = synchronized(activationLock) {
        store.readLegacyRecovery() != null
    }
    private class ImportDelivery(val record: DeliveryRecord, val journal: LegacyRecoveryJournal? = null)

    private fun checkImportObservation(overview: BoundAccountOverview, epoch: Long, clearVersion: Long) = synchronized(activationLock) {
        checkGeneration(epoch)
        localSubscriptions.withClearVersion(clearVersion) { Unit }
        val current = activeSession()
        if (overview.context.owner != AccountUsageOwner.fromSession(current) ||
            overview.context.repositoryEpoch != epoch || overview.context.resourceRevision != overviewRevision ||
            overview.context.readSequence != overviewAcceptedSequence)
            throw CancellationException("Import observation changed")
        if ((overview.resource as? Resource.Available)?.validUntil?.let { it <= now() } != false)
            throw PortalFailure(PortalFailure.Reason.SUBSCRIPTION_EXPIRED)
    }

    /** A verified legacy reveal is repeatable; wallet-first receipts remain one-time and session-bound. */
    private suspend fun acquireForImportLocked(resource: Resource.Available, overview: BoundAccountOverview,
        epoch: Long, clearVersion: Long): ImportDelivery? {
        checkImportObservation(overview, epoch, clearVersion)
        val active = activeSession()
        val response = transport.commerce("/api/portal/commerce/model", null, active.token, null)
        expectCurrent(response, setOf(200), epoch)
        currentCoroutineContext().ensureActive(); checkImportObservation(overview, epoch, clearVersion)
        return when (CommerceJson.model(response.body)) {
            CommerceModel.WALLET_FIRST -> {
                if (store.readLegacyRecovery() != null)
                    throw PortalFailure(PortalFailure.Reason.RECOVERY_REQUIRED, PortalFailure.RecoveryCause.MODEL_CHANGED)
                acquireLocked(resource, epoch)?.let { ImportDelivery(it) }
            }
            CommerceModel.LEGACY -> acquireLegacyImportLocked(resource, overview, epoch, active, clearVersion,
                refreshDelivery = localSubscriptions.snapshot().nodes.isEmpty())
        }
    }

    private suspend fun acquireLegacyImportLocked(resource: Resource.Available, overview: BoundAccountOverview,
        epoch: Long, active: Session, clearVersion: Long, refreshDelivery: Boolean = false): ImportDelivery? {
        var journal = store.readLegacyRecovery()
        val binding = sessionBinding(active.token)
        val main = store.read()
        if (main != null && main.accountId != active.accountId)
            throw PortalFailure(PortalFailure.Reason.RECOVERY_REQUIRED, PortalFailure.RecoveryCause.JOURNAL_CONFLICT)
        if (journal != null && !sameDeliveryRecord(main, journal.original) && !sameDeliveryRecord(main, journal.candidate))
            throw PortalFailure(PortalFailure.Reason.RECOVERY_REQUIRED, PortalFailure.RecoveryCause.JOURNAL_CONFLICT)
        val reusable = journal?.candidate?.let {
            it.accountId == active.accountId && it.sessionBinding == binding && it.resource == resource.reference
        } == true
        if (!reusable) {
            if (!resource.setupAvailable) return null
            journal = LegacyRecoveryJournal(main, DeliveryRecord(active.accountId, binding, resource.reference,
                UUID.randomUUID().toString()), LegacyRecoveryPhase.ATTEMPT)
            synchronized(activationLock) {
                localSubscriptions.withClearVersion(clearVersion) {
                    checkImportObservation(overview, epoch, clearVersion); store.saveLegacyRecovery(journal)
                }
            }
        }
        var staged = requireNotNull(journal)
        fun checkStage() {
            checkImportObservation(overview, epoch, clearVersion)
            val current = store.readLegacyRecovery()
            if (current == null || !sameDeliveryRecord(current.original, staged.original) ||
                !sameDeliveryRecord(current.candidate, staged.candidate) || current.phase != staged.phase)
                throw PortalFailure(PortalFailure.Reason.RECOVERY_REQUIRED, PortalFailure.RecoveryCause.JOURNAL_CONFLICT)
        }
        // A cached candidate URL can be a superseded link (reset/rotation)
        // while the journal stays reusable for the whole session. When the
        // cached profile has no nodes, re-reveal the current stored URL;
        // the formal setup reveal is repeatable. A non-200 reveal keeps the
        // cached candidate so an offline import can still be attempted.
        if (staged.candidate.url == null ||
            refreshDelivery && staged.phase == LegacyRecoveryPhase.ACKNOWLEDGED) {
            val reveal = transport.request("/api/portal/resources/current/setup",
                JSONObject().put("idempotencyKey", staged.candidate.operationKey).toString(), active.token)
            if (reveal.status == 200) {
                currentCoroutineContext().ensureActive()
                val received = PortalJson.delivery(reveal.body, staged.candidate, policy)
                synchronized(activationLock) {
                    localSubscriptions.withClearVersion(clearVersion) {
                        checkStage()
                        staged = LegacyRecoveryJournal(staged.original, received, LegacyRecoveryPhase.REVEALED)
                        store.saveLegacyRecovery(staged)
                    }
                }
            } else if (staged.candidate.url == null) {
                expectCurrent(reveal, setOf(200), epoch)
            }
        }
        if (staged.candidate.pendingAck) {
            synchronized(activationLock) { checkStage() }
            val ack = transport.request("/api/portal/resources/current/setup/ack",
                JSONObject().put("handoffRef", requireNotNull(staged.candidate.handoff).value).toString(), active.token)
            expectCurrent(ack, setOf(204), epoch)
            currentCoroutineContext().ensureActive()
            synchronized(activationLock) {
                localSubscriptions.withClearVersion(clearVersion) {
                    checkStage()
                    val candidate = staged.candidate
                    staged = LegacyRecoveryJournal(staged.original, DeliveryRecord(candidate.accountId,
                        candidate.sessionBinding, candidate.resource, candidate.operationKey, candidate.url, candidate.handoff,
                        false), LegacyRecoveryPhase.ACKNOWLEDGED)
                    store.saveLegacyRecovery(staged)
                }
            }
        }
        synchronized(activationLock) { checkStage() }
        return ImportDelivery(staged.candidate, staged)
    }
    /** Current model is authoritative; do not infer it from setupAvailable or an opaque ID. */
    private suspend fun acquireFreshLocked(resource: Resource.Available, epoch: Long): DeliveryRecord? {
        checkGeneration(epoch)
        val active = activeSession()
        val modelResponse = transport.commerce("/api/portal/commerce/model", null, active.token, null)
        expectCurrent(modelResponse, setOf(200), epoch); checkGeneration(epoch); activeSession()
        return when (CommerceJson.model(modelResponse.body)) {
            CommerceModel.WALLET_FIRST -> acquireLocked(resource, epoch)
            CommerceModel.LEGACY -> {
                // Legacy setup re-reads the current server-selected request; its ACK is non-consuming.
                // Never adopt an old-session handoff or overwrite a potentially wallet-first receipt.
                // No historical request lookup and no subscription refresh/rotation endpoint.
                if (!resource.setupAvailable) return null
                val attempt = DeliveryRecord(active.accountId, sessionBinding(active.token), resource.reference,
                    UUID.randomUUID().toString())
                val response = transport.request("/api/portal/resources/current/setup",
                    JSONObject().put("idempotencyKey", attempt.operationKey).toString(), active.token)
                expectCurrent(response, setOf(200), epoch); checkGeneration(epoch); activeSession()
                val received = PortalJson.delivery(response.body, attempt, policy)
                val ack = transport.request("/api/portal/resources/current/setup/ack",
                    JSONObject().put("handoffRef", requireNotNull(received.handoff).value).toString(), active.token)
                expectCurrent(ack, setOf(204), epoch); checkGeneration(epoch); activeSession()
                received
            }
        }
    }

    private suspend fun acquireLocked(resource: Resource.Available, epoch: Long = generation.get()): DeliveryRecord? {
            require(resource.validUntil > now())
            checkGeneration(epoch); val active = activeSession()
            var record = store.read()
            if (record != null && record.accountId != active.accountId) {
                // A confirmed new login must never adopt another account's material.
                store.clear(); record = null
            }
            if (record != null && record.resource != resource.reference) {
                // A renewal can change resourceRef without issuing new delivery material.
                // Preserve the receipt; no verified stable delivery identity permits rebinding it.
                throw PortalFailure(PortalFailure.Reason.RECOVERY_REQUIRED, PortalFailure.RecoveryCause.RESOURCE_CHANGED)
            }
            if (record != null && record.sessionBinding != sessionBinding(active.token)) {
                // Ack is session-bound. Do not silently create a second claim or lose recoverable material.
                if (record.pendingAck || record.url == null) throw PortalFailure(PortalFailure.Reason.RECOVERY_REQUIRED,
                    PortalFailure.RecoveryCause.SESSION_PENDING)
                policy.subscription(requireNotNull(record.url).value)
                return record // Existing acknowledged material is retained for this same account/resource.
            }
            if (record == null) {
                if (!resource.setupAvailable) return null
                record = DeliveryRecord(active.accountId, sessionBinding(active.token), resource.reference, UUID.randomUUID().toString())
                synchronized(activationLock) { checkGeneration(epoch); store.save(record) } // Persist BEFORE first attempt.
            }
            if (record.url == null) {
                checkGeneration(epoch); activeSession()
                val response = transport.request("/api/portal/resources/current/setup",
                    JSONObject().put("idempotencyKey", record.operationKey).toString(), active.token)
                expectCurrent(response, setOf(200), epoch); checkGeneration(epoch); activeSession()
                record = PortalJson.delivery(response.body, record, policy)
                synchronized(activationLock) { checkGeneration(epoch); store.save(record) } // Only durable receipt permits ACK.
            }
            if (record.pendingAck) {
                activeSession(); checkGeneration(epoch)
                val response = transport.request("/api/portal/resources/current/setup/ack",
                    JSONObject().put("handoffRef", requireNotNull(record.handoff).value).toString(), active.token)
                expectCurrent(response, setOf(204), epoch); checkGeneration(epoch); activeSession()
                record = DeliveryRecord(record.accountId, record.sessionBinding, record.resource, record.operationKey,
                    record.url, record.handoff, false)
                synchronized(activationLock) { checkGeneration(epoch); store.save(record) }
            }
            return record
    }

    /** Cancels authentication without destroying an earlier durable subscription. */
    suspend fun cancelAuthentication() {
        synchronized(activationLock) {
            generation.incrementAndGet(); session = null; totpExpiry = null; invalidateImport()
            sessions.clear() // Synchronous admission: caller cancellation cannot skip token removal.
        }
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            mutex.withLock { invalidateImport(); session = null; totpExpiry = null; sessions.clear() }
        }
    }
    /** Local sign-out only. There is no verified native server revocation endpoint. */
    suspend fun clearLocalData(cleanup: suspend () -> Unit = {},
        commitFence: ((() -> Unit) -> Unit) = { it() }) {
        synchronized(activationLock) {
            generation.incrementAndGet(); session = null; totpExpiry = null; invalidateImport()
            // Revoke the saved session before waiting for an admitted network read to drain.
            // A failed first attempt must still tombstone the source and stop its owner;
            // the final store attempt below remains mandatory and propagates failure.
            try { sessions.clear() } catch (_: Exception) { }
        }
        // Finish admitted local cleanup even if the Activity scope is disposed while IO is draining.
        // HTTPS operations holding the mutex have the transport's bounded timeout.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            localSubscriptions.unlinkAndAwait(cleanup = {
                try { mutex.withLock {
                    invalidateImport(); session = null; totpExpiry = null; sessions.clear()
                } } finally { cleanup() }
            }, commitFence = commitFence)
        }
    }
    /**
     * 退出登录: revoke the local session and forget this device's account subscription (cached config, delivery
     * record, remembered account node). Manually imported configurations stay. There is no verified server
     * revocation endpoint, so the server account is not touched.
     */
    suspend fun logoutClearingAccountSubscription(ownerCleanup: suspend () -> Unit = {},
        commitFence: ((() -> Unit) -> Unit) = { it() }) {
        synchronized(activationLock) {
            generation.incrementAndGet(); session = null; totpExpiry = null; invalidateImport()
            try { sessions.clear() } catch (_: Exception) { }
        }
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            // Each required step runs independently: a session-store failure must never skip the account
            // source revocation or the owner (tunnel) stop. The first failure is preserved and rethrown only
            // after every step was attempted, so logout is reported complete only when all of them succeeded.
            var failure: Throwable? = null
            try { mutex.withLock { invalidateImport(); session = null; totpExpiry = null; sessions.clear() } }
            catch (error: Exception) { failure = PortalFailure(PortalFailure.Reason.STORAGE) }
            try { localSubscriptions.clearAccountSubscription(ownerCleanup, commitFence) }
            catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
            failure?.let { throw it } // Caller keeps the retry entry; a retry re-runs every idempotent step.
        }
    }
    /** Account logout does not unlink a previously acknowledged local subscription capability. */
    suspend fun signOutAccount() = cancelAuthentication()

    private fun invalidateSession() = synchronized(activationLock) {
        generation.incrementAndGet()
        invalidateImport()
        session = null
        sessions.clear()
    }
    private fun activeSession(): Session = synchronized(activationLock) {
        val value = session ?: throw PortalFailure(PortalFailure.Reason.SESSION_EXPIRED)
        if (!value.valid(now(), elapsed())) {
            invalidateSession(); throw PortalFailure(PortalFailure.Reason.SESSION_EXPIRED)
        }
        value
    }
    private fun checkGeneration(epoch: Long) {
        if (generation.get() != epoch) throw CancellationException("Account operation cancelled")
    }
    private fun expectCurrent(response: WireResponse, accepted: Set<Int>, epoch: Long) = synchronized(activationLock) {
        checkGeneration(epoch)
        expect(response, accepted)
    }
    private fun expect(response: WireResponse, accepted: Set<Int>, protected: Boolean = true) {
        if (response.status in accepted) return
        val reason = when(response.status) {
            400, 401 -> if(protected && response.status == 401) {
                invalidateSession(); PortalFailure.Reason.SESSION_EXPIRED
            } else PortalFailure.Reason.LOGIN_FAILED
            409 -> PortalFailure.Reason.RECONCILIATION
            429 -> PortalFailure.Reason.RATE_LIMITED
            in 500..599 -> PortalFailure.Reason.UNAVAILABLE
            else -> PortalFailure.Reason.PROTOCOL
        }
        throw PortalFailure(reason)
    }
    private suspend fun <T> guarded(block: suspend () -> T): T = try { block() }
        catch (failure: CancellationException) { throw failure }
        catch (failure: PortalFailure) { throw failure }
        catch (_: Exception) { throw PortalFailure(PortalFailure.Reason.PROTOCOL) }
}
