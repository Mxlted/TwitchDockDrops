package com.nathan.twitchdropsminer.android.runtime

import app.twitchdockdrops.security.SafeText
import com.nathan.twitchdropsminer.android.data.local.PersistenceFileState
import com.nathan.twitchdropsminer.android.data.local.SessionRecord
import com.nathan.twitchdropsminer.android.data.model.SessionHealth
import com.nathan.twitchdropsminer.android.data.model.hasClaimedDropProgress
import com.nathan.twitchdropsminer.android.data.model.hasViewingProgress
import com.nathan.twitchdropsminer.android.data.model.timing
import com.nathan.twitchdropsminer.android.data.twitch.SessionSignals
import kotlinx.coroutines.withContext
import com.nathan.twitchdropsminer.android.data.local.LogRepository
import com.nathan.twitchdropsminer.android.data.local.SecureSessionStore
import com.nathan.twitchdropsminer.android.data.local.SettingsRepository
import com.nathan.twitchdropsminer.android.data.model.AppSettings
import com.nathan.twitchdropsminer.android.data.model.AutoModePriority
import com.nathan.twitchdropsminer.android.data.model.Campaign
import com.nathan.twitchdropsminer.android.data.model.CampaignDrop
import com.nathan.twitchdropsminer.android.data.model.capabilities
import com.nathan.twitchdropsminer.android.data.model.Channel
import com.nathan.twitchdropsminer.android.data.model.LoginSession
import com.nathan.twitchdropsminer.android.data.model.LoginState
import com.nathan.twitchdropsminer.android.data.model.RuntimeActivity
import com.nathan.twitchdropsminer.android.data.model.RuntimePhase
import com.nathan.twitchdropsminer.android.data.model.RuntimeSnapshot
import com.nathan.twitchdropsminer.android.data.model.SessionCapabilities
import com.nathan.twitchdropsminer.android.data.model.StoredTwitchSession
import com.nathan.twitchdropsminer.android.data.model.BrowserSessionContext
import com.nathan.twitchdropsminer.android.data.model.BrowserLeaseUnavailableException
import com.nathan.twitchdropsminer.android.data.model.BrowserRenewalNotice
import com.nathan.twitchdropsminer.android.data.model.BrowserServiceUnavailableException
import com.nathan.twitchdropsminer.android.data.model.inEarningOrder
import com.nathan.twitchdropsminer.android.data.network.NetworkStatusProvider
import com.nathan.twitchdropsminer.android.data.twitch.CurrentDropProgress
import com.nathan.twitchdropsminer.android.data.twitch.DeviceAuthorization
import com.nathan.twitchdropsminer.android.data.twitch.DeviceAuthorizationException
import com.nathan.twitchdropsminer.android.data.twitch.DeviceTokenPollResult
import com.nathan.twitchdropsminer.android.data.twitch.TokenResponse
import com.nathan.twitchdropsminer.android.data.twitch.TwitchTvClientId
import com.nathan.twitchdropsminer.android.data.twitch.TvRefreshDeferredException
import com.nathan.twitchdropsminer.android.data.twitch.TwitchApi
import com.nathan.twitchdropsminer.android.data.twitch.ExpectedBrowserAccount
import com.nathan.twitchdropsminer.android.data.twitch.ParticipantSearch
import com.nathan.twitchdropsminer.android.data.twitch.TwitchApiErrorType
import com.nathan.twitchdropsminer.android.data.twitch.TwitchApiException
import com.nathan.twitchdropsminer.android.data.model.asStale
import com.nathan.twitchdropsminer.android.data.model.uniqueEvidence
import com.nathan.twitchdropsminer.android.data.model.withRewardEligibility
import java.time.Duration
import java.time.Instant
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel as CoroutineChannel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

private const val UnlinkedProgressCheckIntervals = 3L
private const val MinimumConfirmedProgressObservations = 3
private const val RejectedWatchFailureThreshold = 3
private const val MaxRuntimeActivityEntries = 100
private val MinUnlinkedProgressCheckDelay: Duration = Duration.ofMinutes(2)
private val MaxUnlinkedProgressCheckDelay: Duration = Duration.ofMinutes(5)
private val FailedChannelRetryDelay: Duration = Duration.ofMinutes(15)
private val HigherPriorityChannelCheckInterval: Duration = Duration.ofMinutes(2)
private val ChannelStatusCheckInterval: Duration = Duration.ofMinutes(3)
private val TokenRevalidationInterval: Duration = Duration.ofHours(1)
private val MinLinkedProgressCheckDelay: Duration = Duration.ofMinutes(5)
private val MaxLinkedProgressCheckDelay: Duration = Duration.ofMinutes(10)
private val UnknownDropInventoryRefreshCooldown: Duration = Duration.ofMinutes(5)

class LocalMinerRuntime(
    private val settingsRepository: SettingsRepository,
    private val secureSessionStore: SecureSessionStore,
    private val logRepository: LogRepository,
    private val twitchApiClient: TwitchApi,
    private val networkStatusProvider: NetworkStatusProvider,
    claimFailureCooldown: Duration = DefaultClaimFailureCooldown,
    private val higherPriorityCheckInterval: Duration = HigherPriorityChannelCheckInterval,
    private val channelStatusCheckInterval: Duration = ChannelStatusCheckInterval,
    private val clock: () -> Instant = Instant::now,
    private val browserRenewal: (suspend (BrowserSessionContext, String) -> BrowserSessionContext)? = null,
    private val browserRenewalMinimumDelay: Duration = Duration.ofSeconds(10),
    private val twitchEvents: com.nathan.twitchdropsminer.android.data.twitch.TwitchEvents? = null,
    private val tvAuthenticationApi: TwitchApi? = null,
    private val browserLeaseRevoke: (suspend (String) -> Unit)? = null,
    private val retryDelay: suspend (Long) -> Unit = { delay(it) },
    onDropClaimed: (Campaign, CampaignDrop) -> Unit = { _, _ -> },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val runtimeCommands = CoroutineChannel<RuntimeCommand>(capacity = 32)
    private val pendingCommandLock = Any()
    private val pendingCommandKeys = mutableSetOf<String>()
    private val _snapshot = MutableStateFlow(
        RuntimeSnapshot(
            phase = RuntimePhase.Stopped,
            currentTask = "Local miner stopped",
            progressSummary = "No local inventory loaded",
        ),
    )

    private var miningJob: Job? = null
    private var authJob: Job? = null
    private var inventoryRefreshJob: Job? = null
    private var browserRenewalJob: Job? = null
    @Volatile private var validation: SessionValidation? = null
    private var validationJob: Job? = null
    private var clockRetry: Job? = null
    private var restoreGeneration = 0L
    private var browserWake: CoroutineChannel<Unit>? = null
    @Volatile private var tvRenewal: TvRenewalRequest? = null
    // Keep explicit Stop authoritative even when its durable write fails.
    private var miningRequested = settingsRepository.settings.value.miningRequested
    private var browserLease: String? = null
    @Volatile private var shuttingDown = false
    @Volatile private var sessionGeneration = 0L
    @Volatile private var authRunGeneration = 0L
    @Volatile private var miningRunGeneration = 0L
    @Volatile private var inventoryRefreshRunGeneration = 0L
    private var dropsClaimedThisSession = 0
    private val claimHistory = com.nathan.twitchdropsminer.android.data.local.ClaimHistoryStore(
        secureSessionStore.dataDirectory, claimFailureCooldown, onDropClaimed, now = clock,
        onChanged = { account, revision ->
            _snapshot.update { if (it.account.userId == account) it.copy(claimRevision = revision) else it }
        },
    )
    fun claimHistoryJson(): String {
        val account = snapshot.value.account
        check(account.isAuthenticated) { "Connect Twitch to view claim history." }
        return claimHistory.view(requireNotNull(account.userId))
    }
    private val dropClaimHandler = DropClaimHandler(
        twitchApiClient,
        ClaimAttemptTracker(claimFailureCooldown, clock),
        claimHistory,
    )
    private var evidenceOwner: String? = null
    private val unlinked = linkedSetOf<String>()

    private fun bindEvidence(user: String?) {
        if (evidenceOwner == user) return
        evidenceOwner = user
        unlinked.clear()
        dropsClaimedThisSession = 0
        dropClaimHandler.clearAttempts()
        _snapshot.update { it.copy(claimRevision = 0, claimIssue = null, dropsClaimedThisSession = 0) }
    }

    private val failedChannelSkips = mutableMapOf<Long, Instant>()
    private val channelControlRequests = MutableStateFlow(ChannelControlRequest())
    private var nextEventRefreshAt = Instant.MIN
    private val inventoryRefreshRequests = MutableStateFlow(0L)
    private var lastLoggedExcludedCampaignIds: Set<String> = emptySet()
    private var waitingForNetwork = false
    private val browserAdmission = BrowserLoginAdmission(clock)
    private var browserPairingTimeout: Job? = null

    private fun clearBrowserAdmission() {
        browserPairingTimeout?.cancel()
        browserPairingTimeout = null
        browserAdmission.clear()
    }

    init {
        scope.launch {
            processRuntimeCommands()
        }
    }

    val snapshot: StateFlow<RuntimeSnapshot> = _snapshot

    private fun now(): Instant = clock()

    suspend fun bootstrap() = restoreStoredSession()

    private fun stopValidation() {
        restoreGeneration++
        clockRetry?.cancel()
        validationJob?.cancel()
        validation = null
        browserWake = null
    }

    fun checkSession(): Boolean = validation?.request() == true

    private fun startValidation(
        session: StoredTwitchSession,
        verified: Boolean,
        verifiedAt: Instant = now(),
        record: SessionRecord = SessionRecord(session),
    ) {
        stopValidation()
        val generation = sessionGeneration
        val browser = session.browserContext
        val mode = when {
            browser?.sdkCookie != null -> "docker_sdk"
            browser?.browserLease != null -> "docker_retained"
            browser != null -> "desktop_helper"
            session.capabilities.publicCatalog && session.refreshToken != null -> "tv_refresh"
            else -> "manual"
        }
        _snapshot.update { it.copy(health = SessionHealth(
            renewalMode = mode,
            restartCapable = (mode == "docker_sdk" && browserRenewal != null) ||
                (mode == "tv_refresh" && (!record.rotating || record.candidate != null)),
            validatedAt = if (verified) verifiedAt else null,
            renewedAt = session.renewedAt,
            oauthExpiresAt = session.tokenExpiresAt,
            proofExpiresAt = browser?.expiresAt,
            nextValidationAt = if (verified) null else now(),
        ), miningRequested = miningRequested) }
        val monitor = SessionValidation(session, twitchApiClient, clock, verified, report = { identity, checked, next ->
            _snapshot.update { current ->
                if (generation != sessionGeneration || shuttingDown || current.account.userId != session.userId) current
                else current.copy(
                    account = current.account.copy(username = identity?.username ?: current.account.username),
                    health = current.health.copy(
                        validatedAt = if (identity == null) current.health.validatedAt else checked,
                        oauthExpiresAt = identity?.expiresAt?.let { expiry ->
                            minOf(expiry, current.health.oauthExpiresAt?.takeIf { it > checked } ?: expiry)
                        } ?: current.health.oauthExpiresAt,
                        nextValidationAt = next,
                        identityMismatch = identity == null && validation?.mismatched == true,
                        validationIssue = when {
                            identity != null -> null
                            validation?.mismatched == true -> IdentityWarning
                            else -> "OAuth check unavailable. Saved login preserved. Retrying automatically."
                        },
                    ),
                )
            }
            if (identity?.expiresAt != null && generation == sessionGeneration) {
                tvRenewal?.takeIf { it.generation == generation }?.updateDeadline(identity.expiresAt)
            }
        }, invalid = { runtimeCommands.send(RuntimeCommand.ExpireSession(generation, "Twitch session expired. Reconnect Twitch.")) },
            ownershipChanged = { matched -> runtimeCommands.send(RuntimeCommand.Ownership(generation, matched)) }, verifiedAt = verifiedAt)
        if (verified) _snapshot.update { it.copy(health = it.health.copy(nextValidationAt = monitor.nextDeadline)) }
        validation = monitor
        validationJob = scope.launch { monitor.monitor() }
    }

    private fun sessionSignals(generation: Long): SessionSignals {
        val checks = requireNotNull(validation)
        return SessionSignals(
            validateRejection = { checks.check(rejection = true) },
            integrityRejected = {
                currentCoroutineContext().ensureActive()
                ensureCurrentOperation()
                runtimeCommands.send(RuntimeCommand.ProofRejected(generation))
            },
        )
    }

    private suspend fun handleOwnership(command: RuntimeCommand.Ownership) {
        val checks = validation ?: return
        if (command.generation != sessionGeneration || shuttingDown || loginInProgress()) return
        if (command.matched) {
            if (!checks.usable) return
            _snapshot.update { it.copy(error = it.error.takeUnless { value -> value == IdentityWarning }) }
            if (miningRequested) handleStartMining(RuntimeCommand.StartMining()) else handleRefreshInventory()
            return
        }
        if (!checks.mismatched) return
        miningRunGeneration++
        inventoryRefreshRunGeneration++
        miningJob?.cancel()
        inventoryRefreshJob?.cancel()
        miningJob = null
        inventoryRefreshJob = null
        _snapshot.update {
            it.copy(phase = RuntimePhase.Error, miningActive = false, currentTask = "Checking saved account",
                currentChannel = null, activeCampaign = null, activeDrop = null, channels = emptyList(),
                campaigns = it.campaigns.map { campaign -> campaign.asStale() }, inventoryComplete = false,
                channelSearchInProgress = false, progressStatus = "not_checked", progressStatusDetail = null,
                error = IdentityWarning, lastUpdate = now())
        }
    }

    private suspend fun restoreStoredSession(failed: Boolean = false, launchWork: Boolean = true) {
        if (shuttingDown) return
        val attempt = ++restoreGeneration
        clockRetry?.cancel()
        val record = secureSessionStore.readRecord()
        val session = record?.accepted
        val warning = secureSessionStore.loadStatus.diagnostic
        if (session == null && secureSessionStore.loadStatus.state in setOf(PersistenceFileState.ClockSkew, PersistenceFileState.Unreadable)) {
            clockRetry = scope.launch { retryDelay(30_000); runtimeCommands.send(RuntimeCommand.RetryRestore(attempt)) }
        }
        bindEvidence(session?.userId)
        twitchApiClient.bindChannelAccount(session?.userId)
        _snapshot.update {
            it.copy(
                loginAttempt = null,
                account = if (session == null) {
                    LoginSession(LoginState.LoggedOut, warning ?: "Twitch login required")
                } else {
                    LoginSession(
                        state = LoginState.LoggedIn,
                        statusText = browserConnectionText(session, "Stored Twitch session"),
                        userId = session.userId,
                        username = session.username,
                        method = session.capabilities.method,
                        capabilities = session.capabilities,
                    )
                },
                miningRequested = miningRequested,
                error = warning ?: if (failed) it.error else null,
                lastUpdate = now(),
            )
        }
        if (session != null) {
            startValidation(session, verified = false, record = record)
            scheduleBrowserRenewal(session, record)
            if (!launchWork || _snapshot.value.account.browserProofExpired) return
            if (miningRequested) {
                appendActivity(RuntimePhase.LoadingInventory, "Resuming mining with the saved Twitch login")
                handleStartMining(RuntimeCommand.StartMining())
            } else if (!failed) {
                handleRefreshInventory()
            }
        }
    }

    private suspend fun processRuntimeCommands() {
        for (command in runtimeCommands) {
            try {
                when (command) {
                    is RuntimeCommand.CancelLogin -> if (command.generation == authRunGeneration &&
                        !shuttingDown && loginInProgress()) restoreAfterBrowserLogin()
                    is RuntimeCommand.Ownership -> handleOwnership(command)
                    is RuntimeCommand.RetryRestore -> if (!shuttingDown && command.generation == restoreGeneration &&
                        validation == null && !loginInProgress()) restoreStoredSession()
                    is RuntimeCommand.ProofRejected -> if (!shuttingDown && command.generation == sessionGeneration &&
                        !_snapshot.value.account.browserProofExpired) {
                        browserWake?.trySend(Unit)
                        val notice = if (browserWake != null) BrowserRenewalNotice.Waiting
                            else if (browserAdmission.hasAcceptedHelper()) BrowserRenewalNotice.HelperRequired
                            else if (_snapshot.value.health.renewalMode == "desktop_helper") BrowserRenewalNotice.HelperDisconnected
                            else BrowserRenewalNotice.ServiceDisabled
                        handleBrowserRenewalUpdate(RuntimeCommand.BrowserRenewalUpdate(command.generation, notice, proofExpired = true))
                    }
                    is RuntimeCommand.LoginFailed -> if (command.generation == authRunGeneration && !shuttingDown) {
                        restoreFailedLogin(command.task, command.reason)
                    }
                    is RuntimeCommand.TwitchEventHint -> if (isCurrentMiningRun(command.sessionGeneration, command.miningGeneration) && !now().isBefore(nextEventRefreshAt)) { nextEventRefreshAt = now().plusSeconds(10); inventoryRefreshRequests.update { it + 1 } }
                    RuntimeCommand.StartTvAuthentication -> handleStartAuthentication(replace = true, television = true)
                    RuntimeCommand.StartAuthentication -> handleStartAuthentication(replace = false)
                    RuntimeCommand.ReplaceAuthentication -> handleStartAuthentication(replace = true)
                    RuntimeCommand.StartBrowserAuthentication -> handleStartBrowserAuthentication()
                    is RuntimeCommand.StartManagedBrowserAuthentication -> {
                        command.completed.complete(handleStartBrowserAuthentication(managed = true)!!)
                    }
                    is RuntimeCommand.EndBrowserLogin -> {
                        if (!shuttingDown && browserAdmission.pendingGeneration() == command.generation) restoreAfterBrowserLogin()
                        command.completed?.complete(Unit)
                    }
                    is RuntimeCommand.SubmitBrowserSession -> handleSubmitBrowserSession(command)
                    is RuntimeCommand.AuthenticationSucceeded -> handleAuthenticationSucceeded(command)
                    is RuntimeCommand.BrowserRenewed -> handleBrowserRenewed(command)
                    is RuntimeCommand.BrowserRenewalUpdate -> handleBrowserRenewalUpdate(command)
                    is RuntimeCommand.StartMining -> handleStartMining(command)
                    is RuntimeCommand.StopMining -> handleStopMining(command)
                    RuntimeCommand.RefreshInventory -> handleRefreshInventory()
                    is RuntimeCommand.ResetSession -> handleResetSession(command)
                    is RuntimeCommand.ExpireSession -> handleExpiredSession(command)
                }
            } catch (error: CancellationException) {
                command.completeExceptionally(error)
                currentCoroutineContext().ensureActive()
            } catch (error: Throwable) {
                command.completeExceptionally(error)
                runCatching {
                    reportUnexpectedCommandFailure(command)
                }
            } finally {
                command.coalescingKey?.let { key ->
                    synchronized(pendingCommandLock) { pendingCommandKeys.remove(key) }
                }
            }
        }
    }

    private suspend fun handleStartAuthentication(replace: Boolean, television: Boolean = false) {
        if (television && tvAuthenticationApi == null) error("Experimental TV login unavailable.")
        if (!television && _snapshot.value.account.isAuthenticated) {
            appendActivity(RuntimePhase.Idle, "Twitch is already connected")
            return
        }
        val currentAuthorization = _snapshot.value.account
        if (
            !replace &&
            authJob?.isActive == true &&
            (currentAuthorization.expiresAt == null || now().isBefore(currentAuthorization.expiresAt))
        ) {
            return
        }
        clearBrowserAdmission()
        stopValidation()
        browserRenewalJob?.cancel(); browserRenewalJob = null
        authRunGeneration += 1L
        val authGeneration = authRunGeneration
        authJob?.cancel()
        authJob = null
        miningRunGeneration += 1L
        miningJob?.cancel()
        miningJob = null
        inventoryRefreshRunGeneration += 1L
        inventoryRefreshJob?.cancel()
        inventoryRefreshJob = null
        waitingForNetwork = false
        val existingDeviceId = secureSessionStore.twitchSession()?.deviceId
        sessionGeneration += 1L
        // Replace atomically only after a new login succeeds. A failed device request must not
        // destroy an older credential (including one preserved because its key did not match).
        _snapshot.update {
            it.copy(
                phase = RuntimePhase.Connecting,
                account = LoginSession(LoginState.LoginRequired, "Preparing Twitch device login", method = if (television) "android_tv" else "device"),
                currentTask = "Preparing Twitch device login",
                loginAttempt = authGeneration,
                currentChannel = null,
                activeCampaign = null,
                activeDrop = null,
                miningActive = false,
                channelSearchInProgress = false,
                error = null,
                lastUpdate = now(),
            )
        }
        val deviceId = if (television) twitchApiClient.newDeviceId() else existingDeviceId ?: twitchApiClient.newDeviceId()
        val job = scope.launch(
            context = RuntimeOperationGuard { isCurrentAuthentication(authGeneration) },
            start = CoroutineStart.LAZY,
        ) {
            runAuthentication(authGeneration, deviceId, television)
        }
        authJob = job
        job.start()
    }

    private suspend fun handleAuthenticationSucceeded(
        command: RuntimeCommand.AuthenticationSucceeded,
    ) {
        if (command.browserLease != null && !browserAdmission.canCommit(command.browserLease)) return
        if (shuttingDown || command.authGeneration != authRunGeneration) {
            return
        }
        val accepted = if (command.helperRenewal) command.session.copy(renewedAt = now()) else command.session
        try {
            accepted.browserContext?.requireFresh(now())
            check(accepted.tokenExpiresAt?.isAfter(now()) != false)
            check(_snapshot.value.account.verificationExpiresAt?.isAfter(now()) != false)
            secureSessionStore.saveTwitchSession(accepted)
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) {
            command.browserLease?.let { if (command.helperRenewal) browserAdmission.retry(it) else browserAdmission.failed(it) }
            if (command.helperRenewal) return
            restoreFailedLogin("Twitch login failed", "The verified login could not be saved. Your previous session is preserved.")
            return
        }
        if (command.helperRenewal) cancelForBrowserAuthentication() else sessionGeneration++
        if (browserLease != command.session.browserContext?.browserLease) revokeBrowserLease()
        command.browserLease?.let {
            browserAdmission.accepted(it, command.session.userId)
            browserPairingTimeout?.cancel()
            browserPairingTimeout = null
        }
        installAuthenticatedSession(accepted)
    }

    private suspend fun installAuthenticatedSession(session: StoredTwitchSession, verifiedAt: Instant = now()) {
        bindEvidence(session.userId)
        twitchApiClient.bindChannelAccount(session.userId)
        authJob = null
        _snapshot.update {
            it.copy(
                phase = RuntimePhase.Idle,
                account = LoginSession(
                    state = LoginState.LoggedIn,
                    statusText = browserConnectionText(session, "Logged in with Twitch"),
                    userId = session.userId,
                    username = session.username,
                    method = session.capabilities.method,
                    capabilities = session.capabilities,
                ),
                currentTask = "Twitch login complete",
                loginAttempt = null,
                progressSummary = "Loading drops inventory.",
                progressStatus = "not_checked",
                progressStatusDetail = null,
                inventorySource = if (session.capabilities.publicCatalog) "twitch_public_catalog" else "twitch",
                inventoryComplete = false,
                inventoryStatus = null,
                catalogUpdatedAt = null,
                rewardCatalogUpdatedAt = null,
                campaigns = if (it.account.userId == session.userId && it.account.method == session.capabilities.method)
                    it.campaigns.map { campaign -> campaign.asStale() } else emptyList(),
                rewardCampaigns = if (it.account.userId == session.userId && it.account.method == session.capabilities.method)
                    it.rewardCampaigns else emptyList(),
                rewardCampaignsAvailable = false,
                rewardCampaignsStatus = if (session.capabilities.openRewardCampaigns) "not_checked" else "unsupported",
                channels = emptyList(),
                currentChannel = null,
                activeCampaign = null,
                activeDrop = null,
                error = null,
                lastUpdate = now(),
            )
        }
        appendActivity(RuntimePhase.Idle, "Twitch session saved securely")
        startValidation(session, verified = true, verifiedAt = verifiedAt)
        scheduleBrowserRenewal(session)
        if (miningRequested) {
            appendActivity(RuntimePhase.LoadingInventory, "Resuming mining after Twitch login")
            handleStartMining(RuntimeCommand.StartMining())
        } else {
            handleRefreshInventory()
        }
    }

    private suspend fun handleStartMining(command: RuntimeCommand.StartMining) {
        if (shuttingDown) return
        if (command.persistIntent && (!miningRequested || !settingsRepository.settings.value.miningRequested)) {
            persistMiningIntent(requested = true)
        }
        if (!miningRequested) return // An explicit Stop can precede a queued automatic resume.
        if (loginInProgress()) return
        if (_snapshot.value.account.tvAccessPaused) return
        if (validation == null) restoreStoredSession(launchWork = false)
        if (validation?.blocked == true) {
            validation?.retryIfDue()
            return
        }
        if (_snapshot.value.account.browserProofExpired) {
            updateSnapshot(RuntimePhase.Idle, "Waiting for browser renewal") { it.copy(miningActive = true) }
            return
        }
        if (miningJob?.isActive == true) {
            return
        }
        val session = validation?.session
        if (session == null) {
            if (secureSessionStore.loadStatus.state in setOf(PersistenceFileState.ClockSkew, PersistenceFileState.Unreadable)) return
            if (authJob?.isActive == true) {
                return
            }
            updateSnapshot(RuntimePhase.Authenticating, "Twitch login required") {
                it.copy(
                    account = LoginSession(LoginState.LoginRequired, "Start Twitch device login"),
                    progressSummary = "Authenticate before the local miner can call Twitch.",
                    miningActive = false,
                    error = "Twitch login required.",
                )
            }
            appendActivity(RuntimePhase.Authenticating, "Login required before mining")
            return
        }
        inventoryRefreshRunGeneration += 1L
        inventoryRefreshJob?.cancel()
        inventoryRefreshJob = null
        miningRunGeneration += 1L
        val runGeneration = miningRunGeneration
        val expectedSessionGeneration = sessionGeneration
        bindEvidence(session.userId)
        twitchApiClient.bindChannelAccount(session.userId)
        failedChannelSkips.clear()
        lastLoggedExcludedCampaignIds = emptySet()
        waitingForNetwork = false
        _snapshot.update { it.copy(miningActive = true, error = null) }
        val job = scope.launch(
            context = sessionSignals(expectedSessionGeneration) + RuntimeOperationGuard {
                isCurrentMiningRun(expectedSessionGeneration, runGeneration)
            },
            start = CoroutineStart.LAZY,
        ) {
            appendActivity(RuntimePhase.LoadingInventory, "Local miner started")
            try {
                coroutineScope {
                    // Subscribe only after the shared monitor proves ownership.
                    validateMiningSession(session, expectedSessionGeneration, runGeneration)
                    val events = twitchEvents?.let { source -> launch {
                        snapshot.map { it.currentChannel?.id }.distinctUntilChanged().collectLatest { channel ->
                            source.listen(session, channel) {
                                ensureCurrentMiningRun(expectedSessionGeneration, runGeneration)
                                enqueueCoalesced(RuntimeCommand.TwitchEventHint(expectedSessionGeneration, runGeneration))
                            }
                        }
                    } }
                    try { runMiningLoop(session, expectedSessionGeneration, runGeneration) }
                    finally { events?.cancel() }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: TwitchApiException) {
                if (error.type == TwitchApiErrorType.InvalidToken) {
                    runtimeCommands.send(
                        RuntimeCommand.ExpireSession(expectedSessionGeneration, error.message),
                    )
                } else if (isCurrentMiningRun(expectedSessionGeneration, runGeneration)) {
                    reportUnexpectedMinerFailure(error)
                }
            } catch (error: Throwable) {
                if (isCurrentMiningRun(expectedSessionGeneration, runGeneration)) {
                    reportUnexpectedMinerFailure(error)
                }
            } finally {
                if (isCurrentMiningRun(expectedSessionGeneration, runGeneration)) {
                    _snapshot.update { it.copy(miningActive = false) }
                }
            }
        }
        miningJob = job
        job.start()
    }

    private suspend fun handleStopMining(command: RuntimeCommand.StopMining) {
        if (command.shutdown) {
            val checks = validationJob
            stopValidation()
            shuttingDown = true
            checks?.join()
            twitchApiClient.bindChannelAccount(null)
            clearBrowserAdmission()
            authRunGeneration++; sessionGeneration++; inventoryRefreshRunGeneration++
            browserRenewalJob?.cancelAndJoin(); browserRenewalJob = null
            revokeBrowserLease()
            authJob?.cancelAndJoin(); authJob = null
            inventoryRefreshJob?.cancelAndJoin(); inventoryRefreshJob = null
        }
        if (command.persistIntent) {
            if (!miningRequested && !settingsRepository.settings.value.miningRequested &&
                miningJob?.isActive != true && !snapshot.value.miningActive) return
            persistMiningIntent(requested = false)
        }
        miningRunGeneration += 1L
        val job = miningJob
        miningJob = null
        job?.cancel()
        if (command.awaitCompletion) {
            job?.join()
        }
        updateSnapshot(RuntimePhase.Stopped, "Local miner stopped") {
            it.copy(
                currentChannel = null,
                activeCampaign = null,
                activeDrop = null,
                miningActive = false,
                channelSearchInProgress = false,
                error = null,
            )
        }
        appendActivity(RuntimePhase.Stopped, "Local miner stopped")
        command.completed?.complete(Unit)
    }

    private suspend fun persistMiningIntent(requested: Boolean) {
        miningRequested = requested
        _snapshot.update { it.copy(miningRequested = requested) }
        try {
            settingsRepository.update { it.copy(miningRequested = requested) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            runCatchingCancellable {
                logRepository.append(
                    "WARN",
                    "Mining intent could not be saved and it will not survive a restart. Check storage and settings capacity.",
                )
            }
        }
    }

    private suspend fun handleRefreshInventory() {
        if (shuttingDown) return
        if (loginInProgress()) return
        if (_snapshot.value.account.browserProofExpired || _snapshot.value.account.tvAccessPaused) return
        if (validation == null) {
            restoreStoredSession(launchWork = false)
            if (_snapshot.value.account.browserProofExpired || _snapshot.value.account.tvAccessPaused) return
            if (validation != null && miningRequested) return handleStartMining(RuntimeCommand.StartMining())
        }
        if (validation?.blocked == true) {
            validation?.retryIfDue()
            return
        }
        if (miningJob?.isActive == true) {
            inventoryRefreshRequests.update { it + 1L }
            _snapshot.update {
                it.copy(
                    currentTask = "Inventory refresh requested",
                    lastUpdate = now(),
                    error = null,
                )
            }
            return
        }
        if (inventoryRefreshJob?.isActive == true) {
            return
        }
        val session = validation?.session
        if (session == null) {
            if (secureSessionStore.loadStatus.state in setOf(PersistenceFileState.ClockSkew, PersistenceFileState.Unreadable)) return
            if (authJob?.isActive == true) {
                return
            }
            updateSnapshot(RuntimePhase.Authenticating, "Twitch login required") {
                it.copy(
                    account = LoginSession(LoginState.LoginRequired, "Start Twitch device login"),
                    error = "Twitch login required.",
                )
            }
            return
        }
        inventoryRefreshRunGeneration += 1L
        val refreshGeneration = inventoryRefreshRunGeneration
        val expectedSessionGeneration = sessionGeneration
        val job = scope.launch(
            context = sessionSignals(expectedSessionGeneration) + RuntimeOperationGuard {
                isCurrentInventoryRefresh(expectedSessionGeneration, refreshGeneration)
            },
            start = CoroutineStart.LAZY,
        ) {
            try {
                refreshInventoryOnce(session, expectedSessionGeneration, refreshGeneration)
            } catch (error: CancellationException) {
                throw error
            } catch (error: TwitchApiException) {
                if (error.type == TwitchApiErrorType.InvalidToken) {
                    runtimeCommands.send(
                        RuntimeCommand.ExpireSession(expectedSessionGeneration, error.message),
                    )
                } else if (isCurrentInventoryRefresh(expectedSessionGeneration, refreshGeneration)) {
                    reportInventoryRefreshFailure(error)
                }
            } catch (error: Throwable) {
                if (isCurrentInventoryRefresh(expectedSessionGeneration, refreshGeneration)) {
                    reportInventoryRefreshFailure(error)
                }
            }
        }
        inventoryRefreshJob = job
        job.start()
    }

    private suspend fun handleResetSession(command: RuntimeCommand.ResetSession) {
        twitchApiClient.bindChannelAccount(null)
        stopValidation()
        miningRequested = false
        browserRenewalJob?.cancel(); browserRenewalJob = null
        clearBrowserAdmission()
        sessionGeneration += 1L
        authRunGeneration += 1L
        miningRunGeneration += 1L
        inventoryRefreshRunGeneration += 1L
        authJob?.cancel()
        miningJob?.cancel()
        inventoryRefreshJob?.cancel()
        authJob = null
        miningJob = null
        inventoryRefreshJob = null
        revokeBrowserLease()
        secureSessionStore.clear()
        settingsRepository.resetSessionSettings()
        bindEvidence(null)
        failedChannelSkips.clear()
        waitingForNetwork = false
        runCatchingCancellable { logRepository.append("INFO", "Twitch session reset") }
        _snapshot.value = RuntimeSnapshot(
            phase = RuntimePhase.Stopped,
            account = LoginSession(LoginState.LoggedOut, "Twitch login required"),
            currentTask = "Session reset",
            progressSummary = "Local session and selections cleared",
            lastUpdate = now(),
        )
        command.completed?.complete(Unit)
    }

    private suspend fun handleExpiredSession(command: RuntimeCommand.ExpireSession) {
        if (command.expectedSessionGeneration != sessionGeneration) {
            return
        }
        validationJob?.cancel(); validation = null
        val record = secureSessionStore.readRecord()
        val expiredSession = record?.accepted
        val renewableTv = expiredSession?.takeIf { it.capabilities == SessionCapabilities.AndroidTv && it.refreshToken != null }
        if (renewableTv != null) {
            if (_snapshot.value.account.tvAccessPaused) return
            if (tvRenewal?.generation != sessionGeneration) scheduleTvRenewal(renewableTv, record)
        } else {
            browserRenewalJob?.cancel()
            browserRenewalJob = null
            sessionGeneration++
        }
        val renewal = tvRenewal?.takeIf { renewableTv != null && it.generation == sessionGeneration }
        clearBrowserAdmission()
        authRunGeneration += 1L
        miningRunGeneration += 1L
        inventoryRefreshRunGeneration += 1L
        authJob?.cancel()
        miningJob?.cancel()
        inventoryRefreshJob?.cancel()
        authJob = null
        miningJob = null
        inventoryRefreshJob = null
        waitingForNetwork = false
        revokeBrowserLease()
        if (renewableTv == null) secureSessionStore.clear()
        appendActivity(RuntimePhase.Authenticating, "Stored Twitch session expired")
        updateSnapshot(RuntimePhase.Authenticating, "Stored Twitch session needs renewal") {
            val renewing = renewal != null && !renewal.reconnectRequired
            val status = when {
                renewing -> "Renewing your saved TV sign-in"
                renewal != null -> "TV renewal needs reconnection. Request a new TV code or use browser login"
                else -> "Twitch session expired"
            }
            it.copy(
                account = LoginSession(if (renewing) LoginState.Renewing else LoginState.Expired, status,
                    method = expiredSession?.capabilities?.method ?: it.account.method, reconnectRequired = !renewing),
                health = it.health.copy(nextValidationAt = null, validationIssue = null, identityMismatch = false),
                channels = it.channels.map { channel -> channel.copy(watching = false) },
                currentChannel = null,
                activeCampaign = null,
                activeDrop = null,
                miningActive = false,
                channelSearchInProgress = false,
                error = if (renewing) null else command.message ?: "Twitch session expired",
            )
        }
        renewal?.wake()
    }

    private suspend fun reportUnexpectedCommandFailure(command: RuntimeCommand) {
        val message = "Runtime command failed. Check storage and try again."
        updateSnapshot(RuntimePhase.Error, "Runtime command failed") {
            it.copy(error = message)
        }
        appendActivity(RuntimePhase.Error, "Runtime command failed", "${command.label}: $message")
    }

    fun cancelLogin(generation: Long) = runtimeCommands.trySend(RuntimeCommand.CancelLogin(generation)).isSuccess

    fun startTvAuthentication(): Boolean = enqueueCoalesced(RuntimeCommand.StartTvAuthentication)

    fun startAuthentication(): Boolean = enqueueCoalesced(RuntimeCommand.StartAuthentication)

    fun startBrowserAuthentication(): Boolean = enqueueCoalesced(RuntimeCommand.StartBrowserAuthentication)
    suspend fun startManagedBrowserAuthentication(): String {
        val completed = CompletableDeferred<String>()
        runtimeCommands.send(RuntimeCommand.StartManagedBrowserAuthentication(completed))
        return completed.await()
    }
    fun claimBrowserLogin(code: String): String {
        val ticket = browserAdmission.claim(code)
        val expiry = browserAdmission.deadline(ticket)
        _snapshot.update {
            if (it.account.oauthCode != code || it.account.method != "browser") it else it.copy(
                account = it.account.copy(oauthCode = null, expiresAt = expiry, statusText = "Waiting for desktop sign-in and capture"),
                currentTask = "Complete sign-in in the desktop browser",
            )
        }
        return ticket
    }

    fun browserLoginDeadline(ticket: String): Instant = browserAdmission.deadline(ticket)
    fun browserLoginStatus(ticket: String): String = browserAdmission.status(ticket)
    private fun loginInProgress(): Boolean =
        browserAdmission.pending() || (snapshot.value.loginAttempt != null && !snapshot.value.account.isAuthenticated)
    fun helperLoginReceipt(ticket: String): Pair<String, Long> = browserAdmission.receipt(ticket)
    suspend fun endManagedBrowserLogin(ticket: String) {
        val generation = browserAdmission.pendingGeneration(ticket) ?: return
        val completed = CompletableDeferred<Unit>()
        runtimeCommands.send(RuntimeCommand.EndBrowserLogin(generation, completed))
        completed.await()
    }

    fun pendingTvApproval(): Long {
        val generation = authRunGeneration
        val account = tvApprovalAccount(generation)
        require(account?.state == LoginState.LoginRequired && account.oauthCode != null && account.expiresAt?.isAfter(now()) == true) {
            "Request a TV sign-in code in the dashboard first."
        }
        return generation
    }

    fun tvApprovalAccount(generation: Long): LoginSession? =
        snapshot.value.account.takeIf { generation == authRunGeneration && it.method == "android_tv" &&
            (it.oauthCode == null || it.expiresAt?.isAfter(now()) == true) }
    suspend fun submitBrowserSession(ticket: String, context: BrowserSessionContext) {
        val completed = CompletableDeferred<Unit>()
        runtimeCommands.send(RuntimeCommand.SubmitBrowserSession(ticket, context, completed))
        completed.await()
    }

    private fun cancelForBrowserAuthentication() {
        stopValidation()
        browserRenewalJob?.cancel(); browserRenewalJob = null
        authRunGeneration++
        sessionGeneration++
        miningRunGeneration++
        inventoryRefreshRunGeneration++
        authJob?.cancel(); miningJob?.cancel(); inventoryRefreshJob?.cancel()
        authJob = null; miningJob = null; inventoryRefreshJob = null
        waitingForNetwork = false
    }

    private suspend fun handleStartBrowserAuthentication(managed: Boolean = false): String? {
        cancelForBrowserAuthentication()
        val (code, pairingExpiry) = browserAdmission.open()
        val attempt = requireNotNull(browserAdmission.pendingGeneration())
        browserPairingTimeout?.cancel()
        val ticket = if (managed) browserAdmission.claim(code, managed = true) else null
        val expiry = ticket?.let(browserAdmission::deadline) ?: pairingExpiry
        browserPairingTimeout = scope.launch {
            while (isActive) {
                val deadline = browserAdmission.deadline(attempt) ?: return@launch
                if (now() >= deadline) {
                    runtimeCommands.send(RuntimeCommand.EndBrowserLogin(attempt))
                    return@launch
                }
                delay(Duration.between(now(), deadline).toMillis().coerceIn(1, 5000))
            }
        }
        updateSnapshot(RuntimePhase.Authenticating, if (managed) "Open dashboard login" else "Connect the browser login helper") {
            it.copy(account = LoginSession(LoginState.LoginRequired, if (managed) "Waiting for dashboard login" else "Waiting for browser helper",
                oauthCode = if (managed) null else code, expiresAt = expiry, method = if (managed) "dashboard" else "browser"),
                miningActive = false, currentChannel = null, activeCampaign = null, activeDrop = null,
                channelSearchInProgress = false, error = null)
        }
        return ticket
    }

    private suspend fun restoreAfterBrowserLogin() {
        cancelForBrowserAuthentication()
        clearBrowserAdmission()
        updateSnapshot(RuntimePhase.Stopped, "Sign-in closed") { it.copy(error = null, miningActive = false) }
        restoreStoredSession()
    }

    private suspend fun restoreFailedLogin(task: String, reason: String) {
        cancelForBrowserAuthentication()
        browserPairingTimeout?.cancel()
        val method = snapshot.value.account.method
        restoreStoredSession(failed = true)
        val saved = snapshot.value.account.isAuthenticated
        _snapshot.update {
            it.copy(loginAttempt = null, phase = if (saved) it.phase else RuntimePhase.Error, currentTask = task,
                account = if (saved) it.account else LoginSession(LoginState.LoginRequired, "Login failed", method = method),
                error = reason, lastUpdate = now())
        }
        appendActivity(RuntimePhase.Error, task, reason)
    }

    private suspend fun handleSubmitBrowserSession(command: RuntimeCommand.SubmitBrowserSession) {
        val lease = browserAdmission.begin(command.ticket)
        val renewing = lease.expectedAccount != null
        if (!renewing) cancelForBrowserAuthentication()
        val generation = authRunGeneration
        if (!renewing) updateSnapshot(RuntimePhase.Authenticating, "Verifying browser login") {
            it.copy(account = LoginSession(LoginState.Verifying, "Verifying browser login", method = it.account.method,
                expiresAt = browserAdmission.deadline(command.ticket)),
                miningActive = false, currentChannel = null, activeCampaign = null, activeDrop = null,
                channelSearchInProgress = false, error = null)
        }
        authJob = scope.launch(RuntimeOperationGuard { isCurrentAuthentication(generation) }) {
            try {
                val session = if (lease.expectedAccount == null) verifyBrowserLogin(command.context, generation)
                    else withContext(ExpectedBrowserAccount(lease.expectedAccount)) { verifyBrowserLogin(command.context, generation) }
                ensureCurrentAuthentication(generation)
                require(lease.expectedAccount == null || session.userId == lease.expectedAccount) { "Account mismatch" }
                if (renewing) {
                    val previous = secureSessionStore.twitchSession()?.browserContext
                    if (previous != null && (command.context.expiresAt <= previous.expiresAt ||
                            command.context.headers["client-integrity"] == previous.headers["client-integrity"])) {
                        browserAdmission.unchanged(lease.generation)
                        return@launch
                    }
                }
                runtimeCommands.send(RuntimeCommand.AuthenticationSucceeded(generation, session, lease.generation, helperRenewal = renewing))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (isCurrentAuthentication(generation)) {
                    if (renewing && temporaryBrowserFailure(error)) browserAdmission.retry(lease.generation)
                    else browserAdmission.failed(lease.generation)
                    if (!renewing) runtimeCommands.send(RuntimeCommand.LoginFailed(generation, "Browser login verification failed",
                        "Twitch did not accept the browser login. Retry sign-in. Saved credentials were preserved."))
                }
            }
        }
        command.completed.complete(Unit)
    }

    private fun temporaryBrowserFailure(error: Exception): Boolean = error is java.io.IOException ||
        error is TwitchApiException && (error.type == TwitchApiErrorType.Network ||
            error.httpStatus == 408 || error.httpStatus == 429 || (error.httpStatus ?: 0) >= 500)

    private suspend fun verifyBrowserLogin(context: BrowserSessionContext, generation: Long): StoredTwitchSession {
        val deadline = minOf(context.usableUntil, now().plusSeconds(120))
        val timeout = Duration.between(now(), deadline).toMillis()
        return withTimeoutOrNull(timeout) {
            var failures = 0
            var verified: StoredTwitchSession? = null
            while (verified == null) {
                ensureCurrentAuthentication(generation)
                context.requireFresh(now())
                try {
                    verified = twitchApiClient.validateBrowserContext(context)
                } catch (error: CancellationException) { throw error }
                catch (error: Exception) {
                    if (!temporaryBrowserFailure(error)) throw error
                    val wait = deviceLoginRetryDelay(++failures, error)
                    if (!now().plus(wait).isBefore(deadline)) throw error
                    delay(wait.toMillis())
                }
            }
            verified
        } ?: throw java.io.IOException("Browser verification timed out.")
    }

    fun replaceAuthentication(): Boolean = enqueueCoalesced(RuntimeCommand.ReplaceAuthentication)

    private suspend fun runAuthentication(
        authGeneration: Long,
        deviceId: String,
        television: Boolean = false,
    ) {
        val authenticationApi = if (television) requireNotNull(tvAuthenticationApi) else twitchApiClient
        try {
            appendActivity(
                RuntimePhase.Authenticating,
                "Starting Twitch device login",
                "No Twitch password is collected by this app.",
            )
            var authorization: DeviceAuthorization? = null
            var requestFailures = 0
            while (currentCoroutineContext().isActive && authorization == null) {
                ensureCurrentAuthentication(authGeneration)
                awaitUsableNetwork()
                ensureCurrentAuthentication(authGeneration)
                authorization = try {
                    authenticationApi.requestDeviceCode(deviceId).also {
                        ensureCurrentAuthentication(authGeneration)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: DeviceAuthorizationException) {
                    throw error
                } catch (error: Throwable) {
                    ensureCurrentAuthentication(authGeneration)
                    requestFailures += 1
                    if (television && !isTransientDeviceFailure(error)) throw error
                    if (television && requestFailures >= 4) {
                        error("Twitch could not issue a TV code after four attempts. Request a new code or use browser login.")
                    }
                    val retryDelay = deviceLoginRetryDelay(requestFailures, error)
                    updateSnapshot(RuntimePhase.Connecting, "Twitch login temporarily unavailable") {
                        it.copy(
                            account = LoginSession(LoginState.LoginRequired, "Preparing Twitch device login", method = if (television) "android_tv" else "device"),
                            error = "${error.safeFailure("Unable to request a Twitch device code.")} " +
                                "Retrying in ${retryDelay.runtimeLabel()}.",
                        )
                    }
                    delay(retryDelay.toMillis())
                    null
                }
            }
            val activeAuthorization = authorization ?: return
            ensureCurrentAuthentication(authGeneration)
            updateSnapshot(RuntimePhase.Authenticating, "Waiting for Twitch activation") {
                it.copy(
                    account = LoginSession(
                        state = LoginState.LoginRequired,
                        statusText = "Enter Twitch device code ${activeAuthorization.userCode}",
                        oauthUrl = activeAuthorization.verificationUri,
                        oauthCode = activeAuthorization.userCode,
                        deviceCode = activeAuthorization.deviceCode,
                        method = if (television) "android_tv" else "device",
                        expiresAt = activeAuthorization.expiresAt,
                    ),
                    progressSummary = "Open Twitch activation and approve the device code.",
                    error = null,
                )
            }

            val token = pollForDeviceToken(authenticationApi, activeAuthorization, deviceId, authGeneration)
            if (token == null) {
                ensureCurrentAuthentication(authGeneration)
                runtimeCommands.send(RuntimeCommand.LoginFailed(authGeneration, "Twitch device code expired",
                    "Twitch device code expired. Start login again."))
                return
            }

            ensureCurrentAuthentication(authGeneration)
            // The code has been exchanged. Its deadline no longer describes the issued TV token.
            val deadline = if (television) minOf(token.expiresAt ?: Instant.MAX, now().plusSeconds(120))
                else activeAuthorization.expiresAt
            updateSnapshot(RuntimePhase.Authenticating, "Validating Twitch login") {
                it.copy(account = LoginSession(LoginState.Verifying, "Checking your Twitch account", method = it.account.method,
                    verificationExpiresAt = deadline.takeIf { television }),
                    progressSummary = "Twitch approved the code. Verifying account access.", error = null)
            }
            val session = withTimeoutOrNull(Duration.between(now(), deadline).toMillis().coerceAtLeast(0)) {
                verifyDeviceToken(authenticationApi, token, deviceId, authGeneration, television, deadline)
            } ?: error("Twitch approved the code, but account verification timed out. Request a new code to reconnect.")
            ensureCurrentAuthentication(authGeneration)
            runtimeCommands.send(RuntimeCommand.AuthenticationSucceeded(authGeneration, session))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            if (isCurrentAuthentication(authGeneration)) {
                runtimeCommands.send(RuntimeCommand.LoginFailed(authGeneration, "Twitch login failed",
                    error.message ?: "Twitch login failed"))
            }
        }
    }

    private suspend fun pollForDeviceToken(
        api: TwitchApi, authorization: DeviceAuthorization, deviceId: String, generation: Long,
    ): TokenResponse? {
        var interval = Duration.ofSeconds(authorization.intervalSeconds.toLong())
        var wait = interval
        var failures = 0
        while (now() < authorization.expiresAt) {
            delay(minOf(wait, Duration.between(now(), authorization.expiresAt)).toMillis().coerceAtLeast(0))
            ensureCurrentAuthentication(generation)
            if (!awaitUsableNetworkBefore(authorization.expiresAt) || now() >= authorization.expiresAt) break
            ensureCurrentAuthentication(generation)
            val result = try {
                api.pollDeviceToken(authorization.deviceCode, deviceId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: DeviceAuthorizationException) {
                throw error
            } catch (error: Exception) {
                ensureCurrentAuthentication(generation)
                wait = maxOf(interval, deviceLoginRetryDelay(++failures, error))
                updateSnapshot(RuntimePhase.Authenticating, "Waiting for Twitch activation") {
                    it.copy(error = "Twitch activation check was interrupted. Retrying in ${wait.runtimeLabel()}.")
                }
                continue
            }
            ensureCurrentAuthentication(generation)
            failures = 0
            when (result) {
                is DeviceTokenPollResult.Authorized -> return result.token
                DeviceTokenPollResult.SlowDown -> interval = interval.plusSeconds(5)
                DeviceTokenPollResult.AuthorizationPending -> Unit
            }
            wait = interval
            if (_snapshot.value.error != null) updateSnapshot(RuntimePhase.Authenticating, "Waiting for Twitch activation") {
                it.copy(error = null)
            }
        }
        return null
    }

    private suspend fun verifyDeviceToken(
        api: TwitchApi, token: TokenResponse, deviceId: String, generation: Long, television: Boolean, initialDeadline: Instant,
    ): StoredTwitchSession {
        var deadline = initialDeadline
        var candidate: StoredTwitchSession? = null
        var failures = 0
        while (now() < deadline) {
            ensureCurrentAuthentication(generation)
            if (!awaitUsableNetworkBefore(deadline)) break
            ensureCurrentAuthentication(generation)
            try {
                if (candidate == null) {
                    val identity = api.validateAccessToken(token.accessToken)
                    ensureCurrentAuthentication(generation)
                    check(!television || identity.clientId == TwitchTvClientId) {
                        "Twitch approved a different client. Request a new TV code or use browser login."
                    }
                    candidate = StoredTwitchSession(
                        accessToken = token.accessToken, userId = identity.userId, deviceId = deviceId,
                        username = identity.username, savedAt = now(), clientId = if (television) TwitchTvClientId else null,
                        refreshToken = if (television) token.refreshToken else null,
                        tokenExpiresAt = listOfNotNull(identity.expiresAt, token.expiresAt).minOrNull(),
                    )
                }
                if (television) {
                    val limit = minOf(deadline, candidate.tokenExpiresAt ?: Instant.MAX)
                    if (limit < deadline) {
                        deadline = limit
                        updateSnapshot(RuntimePhase.Authenticating, "Validating Twitch login") {
                            it.copy(account = it.account.copy(verificationExpiresAt = limit))
                        }
                    }
                    val remaining = Duration.between(now(), deadline).toMillis()
                    if (remaining <= 0 || withTimeoutOrNull(remaining) { api.validateTvAccountInventory(candidate) } == null) break
                }
                ensureCurrentAuthentication(generation)
                if (now() >= deadline) break
                return candidate
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                ensureCurrentAuthentication(generation)
                if (error is TwitchApiException && error.type == TwitchApiErrorType.InvalidToken) throw error
                if (television && !isTransientDeviceFailure(error)) throw error
                val wait = deviceLoginRetryDelay(++failures, error)
                if (now().plus(wait) >= deadline) break
                updateSnapshot(RuntimePhase.Authenticating, "Validating Twitch login") {
                    it.copy(account = it.account.copy(statusText = "Twitch is temporarily unavailable. Retrying verification in ${wait.runtimeLabel()}"))
                }
                delay(wait.toMillis())
            }
        }
        error("Twitch approved the code, but account verification could not finish in time. Request a new code to reconnect.")
    }

    private fun deviceLoginRetryDelay(failures: Int, error: Throwable): Duration =
        maxOf(RuntimeRetryBackoff.delayFor(failures), Duration.ofSeconds((error as? TwitchApiException)?.retryAfterSeconds ?: 0))

    private fun isTransientDeviceFailure(error: Throwable): Boolean =
        error is java.io.IOException || (error is TwitchApiException &&
            (error.type == TwitchApiErrorType.Network || error.httpStatus == 408 || error.httpStatus == 429 || error.httpStatus in 500..599))

    fun startMining(): Boolean = enqueueCoalesced(RuntimeCommand.StartMining(persistIntent = true))

    fun stopMining(): Boolean = enqueueCoalesced(RuntimeCommand.StopMining(persistIntent = true))

    suspend fun stopMiningAndJoin(shutdown: Boolean = false) {
        val completed = CompletableDeferred<Unit>()
        runtimeCommands.send(RuntimeCommand.StopMining(awaitCompletion = true, completed = completed, shutdown = shutdown))
        completed.await()
    }

    fun refreshInventory(): Boolean = enqueueCoalesced(RuntimeCommand.RefreshInventory)

    private suspend fun revokeBrowserLease() {
        val lease = browserLease ?: return
        browserLease = null
        try { browserLeaseRevoke?.invoke(lease) }
        catch (error: CancellationException) { throw error }
        catch (_: Throwable) { /* Lease and runtime generation are already revoked locally. */ }
    }

    private fun browserConnectionText(session: StoredTwitchSession, fallback: String): String = when {
        session.capabilities.renewal == "refresh_token" -> "Connected with experimental TV refresh-token renewal"
        session.browserContext?.browserLease != null -> "Connected with Docker browser renewal (reconnect after service restart)"
        session.browserContext?.sdkCookie != null -> "Connected with restart-capable Docker renewal"
        else -> fallback
    }

    private suspend fun scheduleBrowserRenewal(session: StoredTwitchSession, record: SessionRecord = SessionRecord(session)) {
        browserRenewalJob?.cancel(); browserRenewalJob = null
        tvRenewal = null
        if (session.capabilities.renewal == "refresh_token") { scheduleTvRenewal(session, record); return }
        val context = session.browserContext ?: return
        val cookie = context.sdkCookie
        browserLease = context.browserLease
        if (shuttingDown) return
        val generation = sessionGeneration
        val renew = browserRenewal
        val notice = when {
            cookie == null && context.browserLease == null -> if (browserAdmission.hasAcceptedHelper())
                BrowserRenewalNotice.HelperRequired else BrowserRenewalNotice.HelperDisconnected
            renew == null -> BrowserRenewalNotice.ServiceDisabled
            else -> BrowserRenewalNotice.Waiting
        }
        val wake = CoroutineChannel<Unit>(CoroutineChannel.CONFLATED)
        val checks = requireNotNull(validation)
        if (notice == BrowserRenewalNotice.Waiting) {
            browserWake = wake
            _snapshot.update { it.copy(health = it.health.copy(nextRenewalAt = maxOf(now(), context.renewAt()))) }
        }
        val expiry = RuntimeCommand.BrowserRenewalUpdate(generation, notice, proofExpired = true)
        val alreadyExpired = !now().isBefore(context.usableUntil)
        if (alreadyExpired) handleBrowserRenewalUpdate(expiry)
        browserRenewalJob = scope.launch(RuntimeOperationGuard { generation == sessionGeneration && !shuttingDown }) {
            // Renewal can be running or backing off when the current proof reaches its deadline.
            if (!alreadyExpired) launch {
                waitUntil(context.usableUntil, clock)
                runtimeCommands.send(expiry)
            }
            if (renew == null || notice != BrowserRenewalNotice.Waiting) return@launch
            delay(browserRenewalMinimumDelay.toMillis())
            waitUntil(context.renewAt(), clock, wake)
            var candidate: BrowserSessionContext? = null
            var retry = 15_000L
            var pendingSave: StoredTwitchSession? = null
            while (isActive && generation == sessionGeneration && !shuttingDown) {
                try {
                    updateRenewal(generation, null, true)
                    if (checks.mismatched) checks.check()
                    val pending = pendingSave
                    if (pending != null && now().isBefore(requireNotNull(pending.browserContext).usableUntil)) {
                        commitRenewal(generation, pending)
                        return@launch
                    }
                    pendingSave = null
                    // OAuth identity must be proven before any owned browser bootstrap, including
                    // restoration after the SDK cookie and integrity proof have both expired.
                    val refreshed = candidate?.takeIf { now() < it.usableUntil } ?: run {
                        val identity = checks.check(preflight = true)
                        ensureCurrentOperation()
                        require(identity.userId == session.userId && identity.clientId == context.headers["client-id"])
                        val issued = withTimeoutOrNull(180_000) { renew(context, session.userId) }
                            ?: error("Browser renewal timed out.")
                        currentCoroutineContext().ensureActive()
                        ensureCurrentOperation()
                        issued.requireFresh(now())
                        val validMode = if (cookie != null) {
                            issued.sdkCookie?.expiresAt?.isAfter(cookie.expiresAt) == true &&
                                issued.headers - "client-integrity" == context.headers - "client-integrity"
                        } else {
                            issued.browserLease == context.browserLease || (issued.sdkCookie != null && context.browserLease != null &&
                                settingsRepository.settings.value.upgradeRetainedBrowser)
                        }
                        require(validMode && issued.expiresAt > context.expiresAt && issued.capturedAt > context.capturedAt &&
                            issued.headers["client-integrity"] != context.headers["client-integrity"] &&
                            issued.accessToken == context.accessToken && issued.deviceId == context.deviceId)
                        candidate = issued
                        issued
                    }
                    if (checks.mismatched) checks.check()
                    val validated = withTimeoutOrNull(180_000) {
                        withContext(ExpectedBrowserAccount(session.userId)) { twitchApiClient.validateBrowserContext(refreshed) }
                    }
                        ?: throw java.io.IOException("Browser renewal validation timed out.")
                    currentCoroutineContext().ensureActive()
                    ensureCurrentOperation()
                    require(validated.userId == session.userId && validated.accessToken == refreshed.accessToken &&
                        validated.browserContext?.toJson() == refreshed.toJson())
                    refreshed.requireFresh(now())
                    pendingSave = validated
                    commitRenewal(generation, validated)
                    return@launch
                } catch (error: CancellationException) { throw error }
                catch (error: Throwable) {
                    if (generation != sessionGeneration || shuttingDown) return@launch
                    if (error is TwitchApiException && error.identityMismatch) checks.rejectOwnership()
                    if (error !is Exception || !temporaryBrowserFailure(error)) candidate = null
                    if (error is BrowserLeaseUnavailableException) {
                        runtimeCommands.send(RuntimeCommand.BrowserRenewalUpdate(generation, BrowserRenewalNotice.BrowserMissing))
                        return@launch
                    }
                    if (error is TwitchApiException && error.type == TwitchApiErrorType.InvalidToken) {
                        runtimeCommands.send(RuntimeCommand.ExpireSession(generation, "Twitch session expired. Reconnect Twitch."))
                        return@launch
                    }
                    // No upstream bodies, seed values or browser diagnostics enter public state/logs.
                    val problem = if (error is BrowserServiceUnavailableException) BrowserRenewalNotice.ServiceUnreachable else BrowserRenewalNotice.Retrying
                    val wait = maxOf(retry, ((error as? TwitchApiException)?.retryAfterSeconds ?: 0) * 1000)
                    runtimeCommands.send(RuntimeCommand.BrowserRenewalUpdate(generation, problem, retryAt = now().plusMillis(wait)))
                    retryDelay(wait)
                    retry = (retry * 2).coerceAtMost(300_000)
                }
            }
        }
    }

    private suspend fun handleBrowserRenewalUpdate(command: RuntimeCommand.BrowserRenewalUpdate) {
        if (command.generation != sessionGeneration || shuttingDown) return
        val account = _snapshot.value.account
        val pause = command.proofExpired && !account.browserProofExpired
        // The deadline must preserve a more specific explanation from an earlier attempt.
        val notice = if (command.proofExpired) account.browserRenewalNotice ?: command.notice else command.notice
        val retryAt = if (command.proofExpired) account.browserRetryAt else command.retryAt
        if (!pause && notice == account.browserRenewalNotice && retryAt == account.browserRetryAt) return
        if (pause) {
            miningRunGeneration++
            inventoryRefreshRunGeneration++
            miningJob?.cancel(); miningJob = null
            inventoryRefreshJob?.cancel(); inventoryRefreshJob = null
            waitingForNetwork = false
        }
        _snapshot.update { current ->
            val updated = current.copy(
                health = if (command.proofExpired) current.health else current.health.copy(nextRenewalAt = retryAt, renewing = false),
                account = current.account.copy(browserRenewalNotice = notice, browserProofExpired = pause || current.account.browserProofExpired,
                    browserRetryAt = retryAt),
                error = notice.message, lastUpdate = now(),
            )
            if (!pause) updated else updated.copy(
                phase = if (miningRequested) RuntimePhase.Idle else RuntimePhase.Stopped,
                currentTask = if (miningRequested) "Waiting for browser renewal" else "Local miner stopped",
                miningActive = miningRequested, currentChannel = null, activeCampaign = null, activeDrop = null,
                channels = current.channels.map { it.copy(watching = false) }, channelSearchInProgress = false,
                progressStatus = "not_checked", progressStatusDetail = null,
            )
        }
        if (pause || notice != account.browserRenewalNotice) {
            appendActivity(RuntimePhase.Idle, if (pause) "Browser proof expired" else "Browser renewal needs attention", notice.message)
        }
    }

    private fun updateRenewal(generation: Long, next: Instant?, running: Boolean = false, restartCapable: Boolean? = null) {
        _snapshot.update {
            if (generation != sessionGeneration || shuttingDown) it
            else it.copy(health = it.health.copy(nextRenewalAt = next, renewing = running,
                restartCapable = restartCapable ?: it.health.restartCapable))
        }
    }

    private class TvRenewalRequest(val generation: Long, expiry: Instant?) {
        private val signal = CoroutineChannel<Unit>(CoroutineChannel.CONFLATED)
        @Volatile var reconnectRequired = false
        @Volatile private var deadline = expiry?.minusSeconds(300)
        @Volatile private var urgent = false

        fun wake() { urgent = true; signal.trySend(Unit) }

        fun updateDeadline(expiry: Instant) {
            val earlier = expiry.minusSeconds(300)
            if (earlier < (deadline ?: Instant.MAX)) {
                deadline = earlier
                signal.trySend(Unit)
            }
        }

        suspend fun await(clock: () -> Instant, scheduled: (Instant?) -> Unit) {
            while (!urgent) {
                val next = deadline
                scheduled(next)
                if (next == null) signal.receive()
                else if (next <= clock()) return
                else waitUntil(next, clock, signal)
            }
        }
    }

    private fun scheduleTvRenewal(session: StoredTwitchSession, record: SessionRecord) {
        if (shuttingDown || session.refreshToken == null) return
        val generation = sessionGeneration
        val request = TvRenewalRequest(generation, _snapshot.value.health.oauthExpiresAt ?: session.tokenExpiresAt)
        tvRenewal = request
        // A fast startup validation can finish while the request is being installed.
        _snapshot.value.health.oauthExpiresAt?.let(request::updateDeadline)
        val checks = validation
        browserRenewalJob = scope.launch(RuntimeOperationGuard { generation == sessionGeneration && !shuttingDown }) {
            if (record.rotating && record.candidate == null) {
                tvRenewalNeedsLogin(request, "A previous TV exchange could not be confirmed. Request a new TV code.")
                return@launch
            }
            var rotated = record.candidate
            var saved = rotated != null
            if (rotated == null) {
                if (record.retryAt == null) request.await(clock) { updateRenewal(generation, it) }
                else {
                    updateRenewal(generation, record.retryAt)
                    waitUntil(record.retryAt, clock)
                }
                // Avoid a tight grant loop if Twitch advertises very short lifetimes.
                session.renewedAt?.takeIf { it <= now() }?.plusSeconds(30)?.takeIf { it > now() }?.let {
                    updateRenewal(generation, it)
                    waitUntil(it, clock)
                }
                var backoffSeconds = 5L
                while (rotated == null) {
                    checks?.awaitRotationPermission()
                    ensureCurrentOperation()
                    updateRenewal(generation, null, true)
                    // No send until the marker has replaced the accepted-only envelope atomically.
                    try { secureSessionStore.checkpointTv(SessionRecord(session, rotating = true)) }
                    catch (_: Exception) {
                        val retry = now().plusSeconds(60)
                        updateRenewal(generation, retry)
                        _snapshot.update { it.copy(error = "Cannot save TV rotation state. Check data storage. Retrying before sending.") }
                        delay(60_000)
                        continue
                    }
                    ensureCurrentOperation()
                    updateRenewal(generation, null, running = true, restartCapable = false)
                    try {
                        rotated = twitchApiClient.refreshTvSession(session)
                    } catch (error: CancellationException) { throw error }
                    catch (deferred: TvRefreshDeferredException) {
                        ensureCurrentOperation()
                        val wait = Duration.ofSeconds(maxOf(backoffSeconds, deferred.retryAfterSeconds))
                        val retryAt = now().plus(wait)
                        try { secureSessionStore.checkpointTv(SessionRecord(session, retryAt = retryAt)) }
                        catch (_: Exception) {
                            tvRenewalNeedsLogin(request, "TV exchange was deferred but storage is unavailable. Check storage and reconnect.")
                            return@launch
                        }
                        updateRenewal(generation, retryAt, restartCapable = true)
                        updateSnapshot(_snapshot.value.phase, _snapshot.value.currentTask) {
                            it.copy(account = it.account.copy(statusText = "TV renewal will retry in ${wait.runtimeLabel()}"))
                        }
                        delay(wait.toMillis())
                        backoffSeconds = (backoffSeconds * 2).coerceAtMost(300)
                    } catch (_: Throwable) {
                        ensureCurrentOperation()
                        tvRenewalNeedsLogin(request, "Twitch could not confirm the TV renewal. Reconnect with a new TV code or browser login.")
                        return@launch
                    }
                }
            }
            val candidate = rotated
            var retry = 15_000L
            while (isActive && generation == sessionGeneration && !shuttingDown) {
                updateRenewal(generation, null, true)
                try {
                    ensureCurrentOperation()
                    if (candidate.userId != session.userId || candidate.clientId != session.clientId ||
                        candidate.deviceId != session.deviceId || candidate.browserContext != null ||
                        candidate.refreshToken.isNullOrBlank() || candidate.refreshToken == session.refreshToken ||
                        candidate.tokenExpiresAt?.isAfter(now()) == false) {
                        tvRenewalNeedsLogin(request, "TV replacement identity or expiry could not be verified. Request a new code.")
                        return@launch
                    }
                    checks?.awaitRotationPermission()
                    ensureCurrentOperation()
                    if (!saved) {
                        secureSessionStore.checkpointTv(SessionRecord(session, rotating = true, candidate = candidate))
                        saved = true
                        updateRenewal(generation, null, running = true, restartCapable = true)
                    }
                    val checkedAt = now()
                    val identity = twitchApiClient.validateDropsAccess(candidate)
                    ensureCurrentOperation()
                    val expiry = listOfNotNull(candidate.tokenExpiresAt, identity.expiresAt).minOrNull()
                    if (identity.userId != session.userId || identity.clientId != TwitchTvClientId || expiry?.isAfter(now()) == false) {
                        tvRenewalNeedsLogin(request, "The renewed TV sign-in could not be verified. Request a new code.")
                        return@launch
                    }
                    commitRenewal(generation, candidate.copy(tokenExpiresAt = expiry,
                        username = identity.username ?: candidate.username), checkedAt)
                    return@launch
                } catch (error: CancellationException) { throw error }
                catch (error: Throwable) {
                    ensureCurrentOperation()
                    if (error is TwitchApiException && (error.type == TwitchApiErrorType.InvalidToken || error.identityMismatch)) {
                        tvRenewalNeedsLogin(request, "The renewed TV sign-in expired. Request a new TV code or use browser login.")
                        return@launch
                    }
                    val wait = maxOf(retry, ((error as? TwitchApiException)?.retryAfterSeconds ?: 0) * 1000)
                    updateRenewal(generation, now().plusMillis(wait))
                    updateSnapshot(_snapshot.value.phase, _snapshot.value.currentTask) { it.copy(
                        account = it.account.copy(statusText = "TV renewal validation pending. Retrying with credentials preserved."),
                        error = if (saved) "TV verification or save failed. Check Twitch inventory access and local storage."
                            else "Cannot save the replacement TV credentials. Check storage before restarting.") }
                    delay(wait)
                    retry = (retry * 2).coerceAtMost(300_000)
                }
            }
        }
    }

    private suspend fun tvRenewalNeedsLogin(request: TvRenewalRequest, message: String) {
        request.reconnectRequired = true
        updateRenewal(request.generation, null)
        updateSnapshot(_snapshot.value.phase, _snapshot.value.currentTask) {
            val state = if (it.account.state == LoginState.Renewing) LoginState.Expired else it.account.state
            it.copy(health = it.health.copy(restartCapable = false),
                account = it.account.copy(state = state, statusText = "TV renewal needs reconnection", reconnectRequired = true), error = message)
        }
    }

    private suspend fun commitRenewal(generation: Long, session: StoredTwitchSession, verifiedAt: Instant = now()) {
        val completed = CompletableDeferred<Unit>()
        runtimeCommands.send(RuntimeCommand.BrowserRenewed(generation, session, verifiedAt, completed))
        completed.await()
    }

    private suspend fun handleBrowserRenewed(command: RuntimeCommand.BrowserRenewed) {
        if (command.generation != sessionGeneration || shuttingDown) {
            command.completed.complete(Unit)
            return
        }
        if (validation?.mismatched == true) {
            command.completed.completeExceptionally(IllegalStateException(IdentityWarning))
            return
        }
        val renewed = command.session.copy(renewedAt = now())
        // Storage failure leaves the current session and mining work intact; the issuer retries.
        try {
            command.session.browserContext?.requireFresh(now())
            check(command.session.tokenExpiresAt?.isAfter(now()) != false)
            secureSessionStore.saveTwitchSession(renewed)
        } catch (_: Throwable) {
            command.completed.completeExceptionally(IllegalStateException(
                "Renewed Twitch session could not be saved. Saved credentials were preserved."))
            return
        }
        cancelForBrowserAuthentication()
        clearBrowserAdmission()
        val recovering = _snapshot.value.account.browserRenewalNotice != null
        if (browserLease != renewed.browserContext?.browserLease) revokeBrowserLease()
        installAuthenticatedSession(renewed, command.verifiedAt)
        if (recovering) appendActivity(RuntimePhase.Idle, "Twitch browser access restored")
        command.completed.complete(Unit)
    }

    private suspend fun refreshInventoryOnce(
        session: StoredTwitchSession,
        expectedSessionGeneration: Long,
        refreshGeneration: Long,
    ) {
        val settings = settingsRepository.settings.first()
        awaitUsableNetwork()
        ensureCurrentInventoryRefresh(expectedSessionGeneration, refreshGeneration)
        // Share startup validation with the independent timer. Do not race a known 401
        // with a stopped inventory request. Inconclusive checks retain the saved account.
        val checks = validation ?: return
        try { checks.check() }
        catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            if (!checks.usable) return
        }
        ensureCurrentInventoryRefresh(expectedSessionGeneration, refreshGeneration)
        updateSnapshot(RuntimePhase.LoadingInventory, "Loading Twitch drops inventory")
        val campaignLoad = loadCampaigns(
            settings = settings,
            session = session,
            previousCampaigns = _snapshot.value.campaigns,
            isCurrent = {
                isCurrentInventoryRefresh(expectedSessionGeneration, refreshGeneration)
            },
        )
        ensureCurrentInventoryRefresh(expectedSessionGeneration, refreshGeneration)
        if (campaignLoad.failure != null) {
            updateSnapshot(RuntimePhase.Error, "Inventory refresh failed") {
                it.copy(
                    campaigns = markSelected(campaignLoad.campaigns, campaignLoad.settings),
                    progressSummary = campaignLoad.campaigns.progressSummary(),
                    error = campaignLoad.failure,
                )
            }
            return
        }
        val campaigns = campaignLoad.campaigns
        val effectiveSettings = campaignLoad.settings
        appendActivity(RuntimePhase.Idle, "Inventory refreshed", "${campaigns.size} campaigns")
        updateSnapshot(RuntimePhase.Idle, "Inventory refreshed") {
            it.copy(
                campaigns = markSelected(campaigns, effectiveSettings),
                channels = it.channels,
                progressSummary = campaigns.progressSummary(),
                error = campaignLoad.warning,
            )
        }
    }

    private suspend fun reportInventoryRefreshFailure(error: Throwable) {
        val message = error.safeFailure("Unable to load Twitch inventory.")
        updateSnapshot(RuntimePhase.Error, "Inventory refresh failed") {
            it.copy(error = message)
        }
        appendActivity(RuntimePhase.Error, "Inventory refresh failed", message)
    }

    suspend fun toggleGamePriority(gameName: String) {
        settingsRepository.toggleGamePriority(gameName)
        val settings = settingsRepository.settings.first()
        _snapshot.update {
            it.copy(
                campaigns = markSelected(it.campaigns, settings),
            )
        }
    }

    suspend fun moveGamePriority(gameName: String, offset: Int) {
        settingsRepository.moveGamePriority(gameName, offset)
        val settings = settingsRepository.settings.first()
        _snapshot.update {
            it.copy(campaigns = markSelected(it.campaigns, settings))
        }
    }

    suspend fun setGamePriority(gameName: String, priorityNumber: Int) {
        settingsRepository.setGamePriority(gameName, priorityNumber)
        val settings = settingsRepository.settings.first()
        _snapshot.update {
            it.copy(campaigns = markSelected(it.campaigns, settings))
        }
    }

    suspend fun clearGamePriority() {
        settingsRepository.clearGamePriority()
        val settings = settingsRepository.settings.first()
        _snapshot.update {
            it.copy(
                campaigns = markSelected(it.campaigns, settings),
                selectedCampaignIds = emptySet(),
            )
        }
    }

    fun selectChannel(channelId: Long) {
        val current = _snapshot.value
        if (
            !current.isRunning || current.account.browserProofExpired ||
            current.watchingChannel?.id == channelId ||
            current.account.userId?.let { !twitchApiClient.isChannelAllowed(it, channelId) } == true ||
            current.channels.none { channel -> channel.id == channelId }
        ) {
            return
        }
        _snapshot.update {
            it.copy(
                phase = RuntimePhase.FindingChannel,
                currentTask = "Switching to selected channel",
                channelSearchInProgress = false,
                lastUpdate = now(),
                error = null,
            )
        }
        channelControlRequests.update { request ->
            ChannelControlRequest(
                id = request.id + 1L,
                selectedChannelId = channelId,
            )
        }
        scope.launch {
            appendActivity(RuntimePhase.FindingChannel, "Channel selection requested")
        }
    }

    fun resetSession() {
        enqueueCoalesced(RuntimeCommand.ResetSession())
    }

    suspend fun resetSessionAndJoin() {
        val completed = CompletableDeferred<Unit>()
        runtimeCommands.send(RuntimeCommand.ResetSession(completed))
        completed.await()
    }

    private val watchSessionLock = Any()
    private var watchSessionOwner: Any? = null

    private suspend fun runMiningLoop(
        session: StoredTwitchSession,
        expectedSessionGeneration: Long,
        runGeneration: Long,
    ) {
        val owner = Any()
        synchronized(watchSessionLock) {
            if (!isCurrentMiningRun(expectedSessionGeneration, runGeneration)) throw CancellationException("Mining run replaced")
            twitchApiClient.resetWatchSession()
            watchSessionOwner = owner
        }
        try {
            mineCampaigns(session, expectedSessionGeneration, runGeneration)
        } finally {
            synchronized(watchSessionLock) {
                if (watchSessionOwner === owner) {
                    twitchApiClient.resetWatchSession()
                    watchSessionOwner = null
                }
            }
        }
    }

    private suspend fun mineCampaigns(
        session: StoredTwitchSession,
        expectedSessionGeneration: Long,
        runGeneration: Long,
    ) {
        var lastValidatedAt = now()
        val progressCadence = WatchProgressCadence()

        var inventoryFailures = 0
        var channelDiscoveryFailures = 0
        var handledChannelControlRequestId = channelControlRequests.value.id
        var handledInventoryRefreshRequestId = inventoryRefreshRequests.value
        var nextUnknownDropRefreshAt: Instant? = null
        var consecutiveProgressFailures = 0
        val unconfirmedSessionProbe = UnconfirmedSessionProbe()
        var probeChannel: Pair<Long, String?>? = null
        // One bounded checkpoint for the uninterrupted watch, independent of inventory passes.
        var supervision: WatchSupervision? = null
        // A refresh can end the inner loop before cadence or progress checks run.
        var heartbeat: HeartbeatFailures? = null
        while (currentCoroutineContext().isActive) {
            ensureCurrentMiningRun(expectedSessionGeneration, runGeneration)
            awaitUsableNetwork()
            if (!now().isBefore(lastValidatedAt.plus(TokenRevalidationInterval))) {
                lastValidatedAt = validateMiningSession(session, expectedSessionGeneration, runGeneration)
            }
            var settings = settingsRepository.settings.first()
            updateSnapshot(RuntimePhase.LoadingInventory, "Loading Twitch drops inventory")
            val campaignLoad = loadCampaigns(
                settings = settings,
                session = session,
                previousCampaigns = _snapshot.value.campaigns,
                isCurrent = {
                    isCurrentMiningRun(expectedSessionGeneration, runGeneration)
                },
            )
            ensureCurrentMiningRun(expectedSessionGeneration, runGeneration)
            settings = campaignLoad.settings
            if (campaignLoad.failure != null) {
                inventoryFailures += 1
                val retryDelay = maxOf(RuntimeRetryBackoff.delayFor(inventoryFailures), Duration.ofSeconds(campaignLoad.retryAfter ?: 0))
                updateSnapshot(RuntimePhase.Error, "Inventory unavailable; retrying") {
                    it.copy(
                        campaigns = markSelected(campaignLoad.campaigns, settings),
                        channels = emptyList(),
                        currentChannel = null,
                        activeCampaign = null,
                        activeDrop = null,
                        progressSummary = campaignLoad.campaigns.progressSummary(),
                        error = "${campaignLoad.failure} Retrying in ${retryDelay.runtimeLabel()}.",
                    )
                }
                delay(retryDelay.toMillis())
                continue
            }
            inventoryFailures = 0
            val campaigns = campaignLoad.campaigns
            var campaignSnapshot = campaigns
            campaignSnapshot = claimCompletedDrops(settings, session, campaignSnapshot)
            ensureCurrentMiningRun(expectedSessionGeneration, runGeneration)
            val inventoryLoadedAt = now()
            val inventoryRefreshAt = inventoryLoadedAt.plus(
                if (dropClaimHandler.paused || campaignSnapshot.any { it.awaitingTvClaimEvidence() }) Duration.ofMinutes(1)
                else Duration.ofMinutes(settings.inventoryRefreshMinutes.toLong()),
            )
            val selectedWork = try {
                selectCampaignWork(
                    settings = settings,
                    session = session,
                    campaignSnapshot = campaignSnapshot,
                )
            } catch (error: ChannelDiscoveryUnavailableException) {
                channelDiscoveryFailures += 1
                val retryDelay = maxOf(RuntimeRetryBackoff.delayFor(channelDiscoveryFailures),
                    Duration.ofSeconds((error.cause as? TwitchApiException)?.retryAfterSeconds ?: 0))
                updateSnapshot(RuntimePhase.Error, "Channel discovery unavailable; retrying") {
                    it.copy(
                        campaigns = markSelected(campaignSnapshot, settings),
                        channels = emptyList(),
                        currentChannel = null,
                        activeCampaign = null,
                        activeDrop = null,
                        progressSummary = campaignSnapshot.progressSummary(),
                        error = "${error.message} Retrying in ${retryDelay.runtimeLabel()}.",
                    )
                }
                delay(retryDelay.toMillis())
                continue
            }
            channelDiscoveryFailures = 0
            if (selectedWork is CampaignWorkSelection.Idle) {
                val awaitingClaim = campaignSnapshot.any { it.awaitingTvClaimEvidence() }
                updateSnapshot(RuntimePhase.Idle, if (awaitingClaim) "Waiting for Twitch claim eligibility" else selectedWork.task) {
                    it.copy(
                        campaigns = markSelected(campaignSnapshot, settings),
                        currentChannel = null,
                        activeCampaign = null,
                        activeDrop = null,
                        progressSummary = campaignSnapshot.progressSummary(),
                        progressStatus = if (awaitingClaim) "awaiting_claim_evidence" else "not_checked",
                        progressStatusDetail = if (awaitingClaim) "Waiting for Twitch claim eligibility" else null,
                        error = null,
                    )
                }
                appendActivity(RuntimePhase.Idle, selectedWork.activityTitle, selectedWork.detail)
                val idleNow = now()
                val idleDeadline = channelEligibilityDeadline(session, RuntimeTemporalSchedule.nextIdleDeadline(
                    campaigns = campaignSnapshot.filterNot(settings::isCampaignExcluded),
                    now = idleNow,
                    regularDeadline = idleNow.plusMillis(selectedWork.retryDelayMillis(settings)),
                    inventoryRefreshAt = inventoryRefreshAt,
                    claimRetryAt = dropClaimHandler.nextRetryAt(),
                ))
                val idleWakeup = awaitIdleWakeup(
                    currentSettings = settings,
                    handledInventoryRefreshRequestId = handledInventoryRefreshRequestId,
                    timeoutMillis = Duration.between(idleNow, idleDeadline).toMillis().coerceAtLeast(0L),
                )
                if (idleWakeup == RuntimeWakeup.InventoryRefresh) {
                    handledInventoryRefreshRequestId = inventoryRefreshRequests.value
                }
                continue
            }

            val work = (selectedWork as CampaignWorkSelection.Selected).work
            var currentCampaign: Campaign = work.campaign
            var currentChannel = work.channel.copy(watching = true)
            var channels = work.channels
            var currentMode = work.mode
            var currentDropId = currentCampaign.watchableDrop(now = now())?.id
            var refreshAt = RuntimeTemporalSchedule.earliest(
                inventoryRefreshAt,
                dropClaimHandler.nextRetryAt(),
            )
            fun identity() = WatchIdentity(session.userId, currentCampaign.id, currentDropId,
                currentChannel.id, currentChannel.broadcastId, currentCampaign.canProbeAccount)
            val prior = supervision?.takeIf { it.identity == identity() }
            if (prior == null) supervision = null
            var unlinkedProgressProbe = prior?.unlinked ?: currentCampaign.startUnlinkedProgressProbe(settings, now())
            var linkedProgressProbe = prior?.linked ?: currentCampaign.startLinkedProgressProbe(settings, now())
            if (unlinkedProgressProbe != null) {
                appendActivity(
                    RuntimePhase.Watching,
                    "Watching unlinked game",
                    "${currentCampaign.gameName} on ${currentChannel.name}",
                )
                appendActivity(
                    RuntimePhase.Watching,
                    "Checking unlinked drop progress",
                    "Will verify real Twitch progress in about ${unlinkedProgressProbe.checkWindowLabel}.",
                )
            }
            var watchConfigurationRenewals = prior?.recoveries ?: 0
            var supervised = identity()
            var nextWatchAt = now()
            var nextHigherPriorityCheckAt = RuntimeTemporalSchedule.nextPromotionDeadline(
                campaignSnapshot, now(), higherPriorityCheckInterval,
            )
            var nextChannelStatusCheckAt = now().plus(channelStatusCheckInterval)
            var higherPriorityCheck: Deferred<Result<SelectedCampaignWork?>>? = null
            while (
                currentCoroutineContext().isActive &&
                now().isBefore(refreshAt)
            ) {
                if (!retainEligibleCurrentChannel(session, currentChannel, channels)) break
                val completedHigherPriorityCheck = higherPriorityCheck?.takeIf { check -> check.isCompleted }
                if (completedHigherPriorityCheck != null) {
                    higherPriorityCheck = null
                    val promotionSettings = settingsRepository.settings.first()
                    val promotion = completedHigherPriorityCheck.await().getOrThrow()
                    ensureCurrentOperation()
                    val promotionStillHigher = promotion != null &&
                        CampaignPrioritySelector.higherPriorityDecisions(
                            settings = promotionSettings,
                            campaigns = campaignSnapshot,
                            currentMode = currentMode,
                            currentCampaign = currentCampaign,
                            now = now(),
                        ).any { decision ->
                            decision.mode == promotion.mode &&
                                decision.candidates.any { candidate -> candidate.id == promotion.campaign.id }
                        }
                    if (promotion != null && promotionStillHigher && twitchApiClient.isChannelAllowed(session.userId, promotion.channel.id)) {
                        val previousCampaign = currentCampaign
                        val previousChannel = currentChannel
                        currentCampaign = promotion.campaign
                        currentChannel = promotion.channel.copy(watching = true)
                        channels = promotion.channels
                        currentMode = promotion.mode
                        currentDropId = currentCampaign.watchableDrop(now = now())?.id
                        unlinkedProgressProbe = currentCampaign.startUnlinkedProgressProbe(promotionSettings, now())
                        linkedProgressProbe = currentCampaign.startLinkedProgressProbe(promotionSettings, now())
                        consecutiveProgressFailures = 0
                        watchConfigurationRenewals = 0
                        nextWatchAt = now()
                        nextHigherPriorityCheckAt = RuntimeTemporalSchedule.nextPromotionDeadline(
                            campaignSnapshot, now(), higherPriorityCheckInterval,
                        )
                        nextChannelStatusCheckAt = now().plus(channelStatusCheckInterval)
                        updateSnapshot(
                            RuntimePhase.Watching,
                            "Higher-priority stream available; watching ${currentCampaign.gameName}",
                        ) {
                            it.copy(
                                campaigns = markSelected(campaignSnapshot, promotionSettings),
                                channels = channels.markWatching(currentChannel.id),
                                currentChannel = currentChannel,
                                activeCampaign = currentCampaign,
                                activeDrop = currentCampaign.watchableDrop(currentDropId, now()),
                                progressSummary = listOf(currentCampaign).progressSummary(),
                                error = null,
                            )
                        }
                        appendActivity(
                            RuntimePhase.Watching,
                            "Switched to higher-priority stream",
                            "${previousCampaign.gameName} on ${previousChannel.name} → " +
                                "${currentCampaign.gameName} on ${currentChannel.name}.",
                        )
                        if (unlinkedProgressProbe != null) {
                            appendActivity(
                                RuntimePhase.Watching,
                                "Checking unlinked drop progress",
                                "Will verify real Twitch progress in about ${unlinkedProgressProbe.checkWindowLabel}.",
                            )
                        }
                    }
                }
                val pendingInventoryRefreshRequestId = inventoryRefreshRequests.value
                if (pendingInventoryRefreshRequestId != handledInventoryRefreshRequestId) {
                    handledInventoryRefreshRequestId = pendingInventoryRefreshRequestId
                    updateSnapshot(RuntimePhase.LoadingInventory, "Refreshing inventory now") {
                        it.copy(error = null)
                    }
                    break
                }
                val resumedAfterNetworkLoss = awaitUsableNetwork()
                if (!now().isBefore(refreshAt)) {
                    break
                }
                if (resumedAfterNetworkLoss && unlinkedProgressProbe != null) {
                    unlinkedProgressProbe = currentCampaign.startUnlinkedProgressProbe(settings, now())
                    appendActivity(
                        RuntimePhase.Watching,
                        "Restarting unlinked progress check",
                        "The network interruption is excluded from the progress-check window.",
                    )
                }
                if (resumedAfterNetworkLoss && linkedProgressProbe != null) {
                    linkedProgressProbe = currentCampaign.startLinkedProgressProbe(settings, now())
                }
                val pendingChannelControlRequest = channelControlRequests.value
                if (pendingChannelControlRequest.id != handledChannelControlRequestId) {
                    handledChannelControlRequestId = pendingChannelControlRequest.id
                    val requestedChannelId = pendingChannelControlRequest.selectedChannelId
                    if (requestedChannelId == null) {
                        val search = findCompatibleChannels(
                            session = session,
                            campaign = currentCampaign,
                            originalChannel = currentChannel,
                        )
                        channels = search.channels
                        updateSnapshot(RuntimePhase.Watching, search.task) {
                            it.copy(
                                channels = channels.markWatching(currentChannel.id),
                                currentChannel = currentChannel.copy(watching = true),
                                activeCampaign = currentCampaign,
                                activeDrop = currentCampaign.activeDrop(currentDropId),
                                channelSearchInProgress = false,
                                error = null,
                            )
                        }
                        appendActivity(
                            RuntimePhase.Watching,
                            "Compatible channel list updated",
                            search.detail,
                        )
                    } else {
                        val selected = selectEligibleManualChannel(session, channels, requestedChannelId)
                        if (selected == null || selected.id == currentChannel.id) {
                            reportUnavailableManualChannel(session, currentChannel, channels)
                        } else {
                            val previousChannel = currentChannel
                            currentChannel = selected.copy(watching = true)
                            unconfirmedSessionProbe.reset()
                            unlinkedProgressProbe = currentCampaign.startUnlinkedProgressProbe(settings, now())
                            linkedProgressProbe = currentCampaign.startLinkedProgressProbe(settings, now())
                            consecutiveProgressFailures = 0
                            watchConfigurationRenewals = 0
                            nextWatchAt = now()
                            nextChannelStatusCheckAt = now().plus(channelStatusCheckInterval)
                            updateSnapshot(
                                RuntimePhase.Watching,
                                "Switched to ${currentChannel.name}",
                            ) {
                                it.copy(
                                    channels = channels.markWatching(currentChannel.id),
                                    currentChannel = currentChannel,
                                    activeCampaign = currentCampaign,
                                    activeDrop = currentCampaign.watchableDrop(currentDropId, now()),
                                    channelSearchInProgress = false,
                                    error = null,
                                )
                            }
                            appendActivity(
                                RuntimePhase.Watching,
                                "Switched to selected channel",
                                "${previousChannel.name} → ${currentChannel.name} for ${currentCampaign.gameName}.",
                            )
                        }
                    }
                }
                val latestSettings = settingsRepository.settings.first()
                if (latestSettings != settings) {
                    val settingsChangedAt = now()
                    if (latestSettings.inventoryRefreshMinutes != settings.inventoryRefreshMinutes) {
                        refreshAt = RuntimeTemporalSchedule.earliest(
                            inventoryLoadedAt.plus(
                                Duration.ofMinutes(latestSettings.inventoryRefreshMinutes.toLong()),
                            ),
                            dropClaimHandler.nextRetryAt(),
                        )
                    }
                    if (
                        latestSettings.watchIntervalSeconds != settings.watchIntervalSeconds &&
                        settingsChangedAt.isBefore(nextWatchAt)
                    ) {
                        nextWatchAt = settingsChangedAt.plusSeconds(
                            twitchApiClient.watchPollIntervalSeconds ?: latestSettings.watchIntervalSeconds.toLong(),
                        )
                        unlinkedProgressProbe = currentCampaign.startUnlinkedProgressProbe(latestSettings, now())
                        linkedProgressProbe = currentCampaign.startLinkedProgressProbe(latestSettings, now())
                    }
                    nextHigherPriorityCheckAt = settingsChangedAt
                }
                settings = latestSettings
                currentCampaign = currentCampaign.withRewardEligibility(latestSettings, now())
                if (ActiveWatchGuard.shouldStopForExcludedCampaign(latestSettings, currentCampaign, now())) {
                    updateSnapshot(RuntimePhase.Idle, "Current rewards unavailable; reselecting") {
                        it.copy(
                            campaigns = markSelected(campaignSnapshot, settings),
                            channels = channels.map { channel -> channel.copy(watching = false) },
                            currentChannel = null,
                            activeCampaign = null,
                            activeDrop = null,
                            progressSummary = campaignSnapshot.progressSummary(),
                            error = null,
                        )
                    }
                    appendActivity(
                        RuntimePhase.Idle,
                        "Current reward eligibility changed",
                        "${currentCampaign.gameName}; stopping current watch and reselecting.",
                    )
                    break
                }
                val configuredMode = CampaignPrioritySelector.modeForCampaign(settings, currentCampaign)
                if (configuredMode == null) {
                    updateSnapshot(RuntimePhase.Idle, "Settings changed; reselecting campaign") {
                        it.copy(
                            campaigns = markSelected(campaignSnapshot, settings),
                            channels = channels.map { channel -> channel.copy(watching = false) },
                            currentChannel = null,
                            activeCampaign = null,
                            activeDrop = null,
                            progressSummary = campaignSnapshot.progressSummary(),
                            error = null,
                        )
                    }
                    appendActivity(
                        RuntimePhase.Idle,
                        "Current campaign no longer matches mining settings",
                        "${currentCampaign.gameName}; stopping current watch and reselecting.",
                    )
                    break
                }
                currentMode = configuredMode

                val schedulingNow = now()
                if (higherPriorityCheck == null && !schedulingNow.isBefore(nextHigherPriorityCheckAt)) {
                    pruneExpiredChannelSkips(schedulingNow)
                    val higherPriorityDecisions = CampaignPrioritySelector.higherPriorityDecisions(
                        settings = settings,
                        campaigns = campaignSnapshot,
                        currentMode = currentMode,
                        currentCampaign = currentCampaign,
                        now = schedulingNow,
                    )
                    if (higherPriorityDecisions.isNotEmpty()) {
                        val skippedChannelIds = failedChannelSkips.keys.toSet()
                        higherPriorityCheck = CoroutineScope(currentCoroutineContext()).async {
                            runCatchingCancellable {
                                findHigherPriorityWork(
                                    session = session,
                                    decisions = higherPriorityDecisions,
                                    skippedChannelIds = skippedChannelIds,
                                )
                            }
                        }
                    }
                    nextHigherPriorityCheckAt = RuntimeTemporalSchedule.nextPromotionDeadline(
                        campaignSnapshot, schedulingNow, higherPriorityCheckInterval,
                    )
                }
                if (!schedulingNow.isBefore(nextChannelStatusCheckAt)) {
                    nextChannelStatusCheckAt = schedulingNow.plus(channelStatusCheckInterval)
                    val statusApplication = recheckCurrentChannel(
                        session = session,
                        currentChannel = currentChannel,
                        channels = channels,
                        currentCampaign = currentCampaign,
                        currentDropId = currentDropId,
                        checkedAt = schedulingNow,
                        unlinkedProgressProbe = unlinkedProgressProbe,
                    )
                    if (currentChannel.broadcastId != statusApplication.currentChannel.broadcastId) {
                        unconfirmedSessionProbe.reset()
                        watchConfigurationRenewals = 0
                        unlinkedProgressProbe = currentCampaign.startUnlinkedProgressProbe(settings, now())
                        linkedProgressProbe = currentCampaign.startLinkedProgressProbe(settings, now())
                    }
                    currentChannel = statusApplication.currentChannel
                    channels = statusApplication.channels
                    if (statusApplication.reselect) {
                        break
                    }
                }
                val activeDrop = currentCampaign.watchableDrop(currentDropId, schedulingNow)
                if (activeDrop == null) {
                    val idleStatus = CampaignTemporalPolicy.idleStatus(currentCampaign, schedulingNow)
                    updateSnapshot(RuntimePhase.Idle, idleStatus.task) {
                        it.copy(
                            campaigns = markSelected(campaignSnapshot, settings),
                            channels = channels.map { channel -> channel.copy(watching = false) },
                            currentChannel = null,
                            activeCampaign = currentCampaign,
                            activeDrop = null,
                            progressSummary = listOf(currentCampaign).progressSummary(),
                            error = null,
                        )
                    }
                    appendActivity(RuntimePhase.Idle, idleStatus.activityTitle, idleStatus.detail)
                    break
                }
                if (schedulingNow.isBefore(nextWatchAt)) {
                    awaitActiveWakeup(
                        currentSettings = settings,
                        handledChannelControlRequestId = handledChannelControlRequestId,
                        handledInventoryRefreshRequestId = handledInventoryRefreshRequestId,
                        higherPriorityCheck = higherPriorityCheck,
                        deadline = RuntimeTemporalSchedule.nextActiveDeadline(
                            nextWatchAt,
                            nextHigherPriorityCheckAt.takeIf { higherPriorityCheck == null },
                            nextChannelStatusCheckAt,
                            refreshAt,
                            currentCampaign.endsAt,
                            activeDrop.endsAt,
                        ),
                    )
                    continue
                }
                val watchingTask = currentCampaign.watchingTask(currentChannel, unlinkedProgressProbe)
                if (!_snapshot.value.matchesActiveWatch(currentCampaign, currentChannel, activeDrop, watchingTask)) {
                    updateSnapshot(RuntimePhase.Watching, watchingTask) {
                        it.copy(
                            campaigns = markSelected(campaignSnapshot, settings),
                            channels = channels.markWatching(currentChannel.id),
                            currentChannel = currentChannel,
                            activeCampaign = currentCampaign,
                            activeDrop = activeDrop,
                            progressSummary = listOf(currentCampaign).progressSummary(),
                            error = null,
                        )
                    }
                }

                nextWatchAt = now().plusSeconds(twitchApiClient.watchPollIntervalSeconds ?: settings.watchIntervalSeconds.toLong())
                val watch = identity().copy(drop = activeDrop.id)
                val failures = heartbeat?.takeIf { it.identity == watch } ?: HeartbeatFailures(watch)
                val watchAttempt = sendWatch(session, currentChannel)
                when (watchAttempt) {
                    WatchAttemptResult.Superseded -> continue
                    WatchAttemptResult.Accepted -> heartbeat = null

                    WatchAttemptResult.Rejected -> {
                        val consecutiveRejectedWatchEvents = failures.rejections + 1
                        heartbeat = HeartbeatFailures(watch, rejections = consecutiveRejectedWatchEvents)
                        if (consecutiveRejectedWatchEvents >= RejectedWatchFailureThreshold) {
                            heartbeat = null
                            ensureCurrentOperation()
                            failedChannelSkips[currentChannel.id] = now()
                            updateSnapshot(
                                RuntimePhase.Idle,
                                "Switching away from an unhealthy channel",
                            ) {
                                it.copy(
                                    channels = channels.map { channel -> channel.copy(watching = false) },
                                    currentChannel = null,
                                    activeCampaign = currentCampaign,
                                    activeDrop = activeDrop,
                                    error = null,
                                )
                            }
                            appendActivity(
                                RuntimePhase.Idle,
                                "Channel watch events repeatedly rejected",
                                "${currentChannel.name} rejected $consecutiveRejectedWatchEvents consecutive watch events; trying another channel.",
                            )
                            break
                        }
                    }

                    is WatchAttemptResult.Failed -> {
                        val transientWatchFailures = (failures.transient + 1).coerceAtMost(6)
                        heartbeat = HeartbeatFailures(watch, transient = transientWatchFailures)
                        val cooldown = RuntimeRetryBackoff.delayFor(transientWatchFailures)
                        updateSnapshot(RuntimePhase.Error, "Watch request failed; retrying") {
                            it.copy(
                                error = "${watchAttempt.message} Retrying in ${cooldown.runtimeLabel()}.",
                            )
                        }
                        retryDelay(cooldown.toMillis())
                        continue
                    }
                }
                if (twitchApiClient.watchPollIntervalSeconds != null &&
                    !progressCadence.takeIfDue(now(), settings.watchIntervalSeconds)) continue
                val progressRefresh = updateProgress(
                    session = session,
                    campaign = currentCampaign,
                    campaigns = campaignSnapshot,
                    channel = currentChannel,
                )
                val progressCheckedAt = now()
                val probeIdentity = currentChannel.id to currentChannel.broadcastId
                if (probeChannel != probeIdentity) {
                    probeChannel = probeIdentity
                    unconfirmedSessionProbe.reset()
                    consecutiveProgressFailures = 0
                }
                if (progressRefresh.observation == ProgressObservation.UnexpectedDrop) {
                    val refreshAllowedAt = nextUnknownDropRefreshAt
                    if (refreshAllowedAt == null || !progressCheckedAt.isBefore(refreshAllowedAt)) {
                        nextUnknownDropRefreshAt = progressCheckedAt.plus(UnknownDropInventoryRefreshCooldown)
                        refreshAt = progressCheckedAt
                        appendActivity(
                            RuntimePhase.LoadingInventory,
                            "Refreshing inventory for Twitch-reported drop",
                            progressRefresh.unknownDropRefreshDetail(currentChannel),
                        )
                    } else {
                        appendDebug(
                            "Unknown Twitch drop already prompted an inventory refresh; " +
                                "the next automatic retry is allowed after $refreshAllowedAt.",
                        )
                    }
                } else if (progressRefresh.observation.isConfirmed) {
                    nextUnknownDropRefreshAt = null
                }
                campaignSnapshot = progressRefresh.campaigns
                if (progressRefresh.campaign.id != currentCampaign.id) {
                    val reportedMode = CampaignPrioritySelector.modeForCampaign(
                        settings,
                        progressRefresh.campaign,
                    )
                    if (
                        reportedMode == null ||
                        settings.isCampaignExcluded(progressRefresh.campaign)
                    ) {
                        ensureCurrentOperation()
                        failedChannelSkips[currentChannel.id] = now()
                        appendActivity(
                            RuntimePhase.Idle,
                            "Channel is progressing a campaign outside current settings",
                            "${currentChannel.name} reported ${progressRefresh.campaign.gameName}; trying another channel.",
                        )
                        break
                    }
                    val previousCampaign = currentCampaign
                    currentCampaign = progressRefresh.campaign
                    currentMode = reportedMode
                    currentDropId = progressRefresh.reportedDropId
                    channels = listOf(currentChannel)
                    unlinkedProgressProbe = currentCampaign.startUnlinkedProgressProbe(settings, now())
                    linkedProgressProbe = currentCampaign.startLinkedProgressProbe(settings, now())
                    watchConfigurationRenewals = 0
                    nextChannelStatusCheckAt = now().plus(channelStatusCheckInterval)
                    appendActivity(
                        RuntimePhase.Watching,
                        "Following Twitch-reported campaign",
                        "${previousCampaign.gameName} → ${currentCampaign.gameName} on ${currentChannel.name}.",
                    )
                } else {
                    currentCampaign = progressRefresh.campaign
                    currentDropId = progressRefresh.reportedDropId ?: currentDropId
                }
                val refreshedActiveDrop = currentCampaign.activeDrop(currentDropId)
                currentDropId = refreshedActiveDrop?.id
                currentMode = CampaignPrioritySelector.modeForCampaign(settings, currentCampaign) ?: currentMode
                val reporting = publishProgressObservation(
                    progressRefresh, currentCampaign, currentChannel, channels, campaignSnapshot, settings,
                    refreshedActiveDrop, currentCampaign.watchingTask(currentChannel, unlinkedProgressProbe),
                    consecutiveProgressFailures, unconfirmedSessionProbe, progressCheckedAt,
                )
                consecutiveProgressFailures = reporting.first
                if (reporting.second) break
                if (supervised != identity()) {
                    supervised = identity()
                    unlinkedProgressProbe = currentCampaign.startUnlinkedProgressProbe(settings, now())
                    linkedProgressProbe = currentCampaign.startLinkedProgressProbe(settings, now())
                    watchConfigurationRenewals = 0
                }
                val before = WatchSupervision(supervised, unlinkedProgressProbe, linkedProgressProbe, watchConfigurationRenewals)
                val checked = if (progressRefresh.observation.isConfirmed)
                    superviseProgress(before, currentCampaign, currentChannel, channels, settings) ?: break
                else before
                supervision = checked
                unlinkedProgressProbe = checked.unlinked
                linkedProgressProbe = checked.linked
                watchConfigurationRenewals = checked.recoveries
                val watchAgainImmediately = checked.recheck
                if (currentCampaign.awaitingTvClaimEvidence()) {
                    // CurrentDrop can finish a reward before Inventory exposes its claim instance.
                    // Refresh through the normal guarded loader; do not synthesize a TV claim ID.
                    updateSnapshot(RuntimePhase.LoadingInventory, "Waiting for Twitch claim eligibility") {
                        it.copy(progressStatus = "awaiting_claim_evidence", progressStatusDetail = "Waiting for Twitch claim eligibility")
                    }
                    break
                }
                val claimable = firstClaimableDrop(session, currentCampaign)
                if (claimable != null) {
                    updateSnapshot(RuntimePhase.Claiming, "Claiming ${claimable.name}") {
                        it.copy(
                            campaigns = markSelected(campaignSnapshot, settings),
                            activeCampaign = currentCampaign,
                            activeDrop = claimable,
                        )
                    }
                    val claimApplication = claimDrop(session, currentCampaign, claimable)
                    currentCampaign = claimApplication.campaign
                    campaignSnapshot = campaignSnapshot.replaceCampaign(currentCampaign)
                    currentMode = CampaignPrioritySelector.modeForCampaign(settings, currentCampaign) ?: currentMode
                    val claimedSuccessfully = currentCampaign.drops
                        .firstOrNull { drop -> drop.id == claimable.id }
                        ?.isClaimed == true
                    if (claimedSuccessfully) {
                        currentDropId = null
                        val nextActiveDrop = currentCampaign.activeDrop()
                        currentDropId = nextActiveDrop?.id
                        if (nextActiveDrop == null) {
                            val idleStatus = CampaignTemporalPolicy.idleStatus(currentCampaign, now())
                            updateSnapshot(RuntimePhase.Idle, idleStatus.task) {
                                it.copy(
                                    campaigns = markSelected(campaignSnapshot, settings),
                                    channels = channels.map { channel -> channel.copy(watching = false) },
                                    currentChannel = null,
                                    activeCampaign = currentCampaign,
                                    activeDrop = null,
                                    progressSummary = listOf(currentCampaign).progressSummary(),
                                    error = null,
                                )
                            }
                            appendActivity(RuntimePhase.Idle, idleStatus.activityTitle, idleStatus.detail)
                            break
                        }
                        updateSnapshot(
                            RuntimePhase.Watching,
                            currentCampaign.watchingTask(currentChannel, unlinkedProgressProbe),
                        ) {
                            it.copy(
                                campaigns = markSelected(campaignSnapshot, settings),
                                channels = channels.markWatching(currentChannel.id),
                                currentChannel = currentChannel,
                                activeCampaign = currentCampaign,
                                activeDrop = nextActiveDrop,
                                progressSummary = listOf(currentCampaign).progressSummary(),
                                error = null,
                            )
                        }
                    } else if (currentCoroutineContext().isActive) {
                        val retryAt = claimApplication.result.retryAt
                        updateSnapshot(RuntimePhase.Idle, "Reselecting work after claim failure") {
                            it.copy(
                                campaigns = markSelected(campaignSnapshot, settings),
                                channels = channels.map { channel -> channel.copy(watching = false) },
                                currentChannel = null,
                                activeCampaign = currentCampaign,
                                activeDrop = claimable,
                                progressSummary = listOf(currentCampaign).progressSummary(),
                                error = claimApplication.result.message,
                            )
                        }
                        appendActivity(
                            RuntimePhase.Idle,
                            "Reselecting after drop claim failure",
                            retryAt?.let { "Claim retry is eligible at $it; looking for other useful watch work now." }
                                ?: "The failed claim is terminal for this run; looking for other useful watch work now.",
                        )
                        break
                    }
                }

                if (watchAgainImmediately) nextWatchAt = now()
                awaitActiveWakeup(
                    currentSettings = settings,
                    handledChannelControlRequestId = handledChannelControlRequestId,
                    handledInventoryRefreshRequestId = handledInventoryRefreshRequestId,
                    higherPriorityCheck = higherPriorityCheck,
                    deadline = RuntimeTemporalSchedule.nextActiveDeadline(
                        nextWatchAt,
                        nextHigherPriorityCheckAt.takeIf { higherPriorityCheck == null },
                        nextChannelStatusCheckAt,
                        refreshAt,
                        currentCampaign.endsAt,
                        currentCampaign.watchableDrop(currentDropId, now())?.endsAt,
                    ),
                )
            }
            higherPriorityCheck?.cancelAndJoin()
            if (supervised != identity() || currentChannel.id in failedChannelSkips) supervision = null
        }
    }

    private suspend fun superviseProgress(
        watch: WatchSupervision, campaign: Campaign, channel: Channel, channels: List<Channel>, settings: AppSettings,
    ): WatchSupervision? {
        val time = now()
        val probe = watch.unlinked
        val observed = campaign.onlyObservedDrop(watch.identity.drop)
        val elapsed = if (probe != null) {
            when (val result = probe.observe(observed, settings, time)) {
                is UnlinkedProgressProbeResult.Continue -> {
                    if (result.progressDetectedNow) appendActivity(RuntimePhase.Watching, "Unlinked progress detected",
                        "${campaign.gameName} progress increased. Continuous supervision remains active.")
                    return watch.copy(unlinked = result.probe, recoveries = if (result.progressDetectedNow) 0 else watch.recoveries)
                }
                is UnlinkedProgressProbeResult.Stalled -> result.elapsedLabel
            }
        } else {
            val linked = watch.linked ?: return watch
            when (val result = linked.observe(observed, settings, time)) {
                is LinkedProgressProbeResult.Continue -> {
                    if (result.progressDetectedNow) appendActivity(RuntimePhase.Watching,
                        if (campaign.publicCatalog && !campaign.linkStatusKnown) "Account drop progress confirmed" else "Linked drop progress confirmed",
                        "${campaign.gameName} is continuing to earn progress.")
                    return watch.copy(linked = result.probe, recoveries = if (result.progressDetectedNow) 0 else watch.recoveries)
                }
                is LinkedProgressProbeResult.Stalled -> result.elapsedLabel
            }
        }
        ensureCurrentOperation()
        if (ProgressRecoveryPolicy.afterConfirmedStall(watch.recoveries) == ProgressRecoveryAction.RenewWatchConfiguration) {
            twitchApiClient.invalidateWatchConfiguration(channel.id)
            appendActivity(RuntimePhase.Watching, "Refreshing stale watch configuration",
                "No confirmed progress for $elapsed. Retrying ${channel.name} with fresh Twitch configuration.")
            return watch.copy(
                unlinked = probe?.let { UnlinkedProgressProbe.start(observed, settings, time, it.progressDetected) },
                linked = watch.linked?.let { LinkedProgressProbe.start(observed, settings, time) }, recoveries = watch.recoveries + 1, recheck = true,
            )
        }
        failedChannelSkips[channel.id] = time
        updateSnapshot(RuntimePhase.Idle, "Trying another channel after stalled progress") {
            it.copy(channels = channels.map { item -> item.copy(watching = false) }, currentChannel = null, error = null)
        }
        appendActivity(RuntimePhase.Idle, if (probe != null) "Unlinked progress remained stalled" else "Linked progress remained stalled",
            "${channel.name} made no confirmed progress after a fresh watch configuration. Trying another channel.")
        return null
    }

    private suspend fun validateMiningSession(
        session: StoredTwitchSession,
        expectedSessionGeneration: Long,
        runGeneration: Long,
    ): Instant {
        var validationFailures = 0
        while (currentCoroutineContext().isActive) {
            ensureCurrentMiningRun(expectedSessionGeneration, runGeneration)
            awaitUsableNetwork()
            val validation = runCatchingCancellable {
                (validation ?: throw CancellationException("Login replaced")).check()
            }
            ensureCurrentMiningRun(expectedSessionGeneration, runGeneration)
            if (validation.isSuccess) {
                validation.getOrThrow().takeIf { it.userId == session.userId }?.username?.let { username ->
                    updateAccountUsername(session.userId, username)
                }
                return now()
            }
            val error = validation.exceptionOrNull() ?: continue
            error.throwIfInvalidToken()
            validationFailures += 1
            val retryDelay = maxOf(RuntimeRetryBackoff.delayFor(validationFailures),
                Duration.ofSeconds((error as? TwitchApiException)?.retryAfterSeconds ?: 0))
            updateSnapshot(RuntimePhase.Error, "Unable to validate Twitch session") {
                it.copy(
                    error = "${error.safeFailure("Twitch validation failed")} Retrying in ${retryDelay.runtimeLabel()}.",
                )
            }
            delay(retryDelay.toMillis())
        }
        throw CancellationException("Mining stopped during Twitch session validation")
    }

    private fun channelEligibilityDeadline(session: StoredTwitchSession, deadline: Instant): Instant =
        RuntimeTemporalSchedule.earliest(deadline, twitchApiClient.nextChannelRestrictionExpiry(session.userId))

    private suspend fun retainEligibleCurrentChannel(session: StoredTwitchSession, channel: Channel, channels: List<Channel>): Boolean {
        if (twitchApiClient.isChannelAllowed(session.userId, channel.id)) return true
        updateSnapshot(RuntimePhase.FindingChannel, "Selecting another eligible channel") {
            it.copy(currentChannel = null, channels = channels.filter { candidate ->
                twitchApiClient.isChannelAllowed(session.userId, candidate.id)
            }.map { candidate -> candidate.copy(watching = false) })
        }
        return false
    }

    private suspend fun selectEligibleManualChannel(session: StoredTwitchSession, channels: List<Channel>, channelId: Long): Channel? {
        val channel = ChannelPickerSelection.findCompatibleChannel(channels, channelId) ?: return null
        val allowed = twitchApiClient.checkChannelEligibility(session, channel.id)
        ensureCurrentOperation()
        return channel.takeIf { allowed }
    }

    private suspend fun reportUnavailableManualChannel(session: StoredTwitchSession, currentChannel: Channel, channels: List<Channel>) {
        updateSnapshot(RuntimePhase.Watching, "Selected channel unavailable; keeping ${currentChannel.name}") {
            it.copy(
                channels = channels.filter { channel -> twitchApiClient.isChannelAllowed(session.userId, channel.id) }.markWatching(currentChannel.id),
                currentChannel = currentChannel.copy(watching = true), channelSearchInProgress = false, error = null,
            )
        }
        appendActivity(RuntimePhase.Watching, "Channel selection ignored",
            "The selected streamer is no longer compatible or live; ${currentChannel.name} remains active.")
    }

    private suspend fun recheckCurrentChannel(
        session: StoredTwitchSession,
        currentChannel: Channel,
        channels: List<Channel>,
        currentCampaign: Campaign,
        currentDropId: String?,
        checkedAt: Instant,
        unlinkedProgressProbe: UnlinkedProgressProbe?,
    ): ChannelStatusApplication {
        val accountEligible = twitchApiClient.checkChannelEligibility(session, currentChannel.id)
        ensureCurrentOperation()
        if (!accountEligible) return excludeRestrictedCurrentChannel(session, currentChannel, channels)
        val channelStatus = runCatchingCancellable {
            twitchApiClient.fetchCampaignChannel(
                session,
                currentChannel.login,
                currentCampaign,
            )
        }
        ensureCurrentOperation()
        val refreshedChannel = channelStatus.getOrNull()
        if (refreshedChannel == null) {
            val error = channelStatus.exceptionOrNull()
            error?.throwIfInvalidToken()
            appendDebug(
                "Unable to refresh live status for ${currentChannel.name}: " +
                    (error?.safeFailure("channel lookup failed") ?: "channel lookup failed"),
            )
            return ChannelStatusApplication(currentChannel, channels)
        }
        if (!twitchApiClient.isChannelAllowed(session.userId, currentChannel.id)) {
            return excludeRestrictedCurrentChannel(session, currentChannel, channels)
        }
        if (!refreshedChannel.online || !refreshedChannel.dropsEnabled) {
            failedChannelSkips[currentChannel.id] = checkedAt
            updateSnapshot(RuntimePhase.Idle, "Selecting another channel") {
                it.copy(
                    channels = channels.map { channel -> channel.copy(watching = false) },
                    currentChannel = null,
                    activeCampaign = currentCampaign,
                    activeDrop = currentCampaign.watchableDrop(currentDropId, checkedAt),
                    error = null,
                )
            }
            if (!refreshedChannel.online) {
                appendActivity(
                    RuntimePhase.Idle,
                    "Channel went offline",
                    "${currentChannel.name} is no longer live; selecting another channel.",
                )
            } else {
                appendActivity(
                    RuntimePhase.Idle,
                    "Channel changed category",
                    "${currentChannel.name} is now streaming ${refreshedChannel.game ?: "another category"}; selecting another channel.",
                )
            }
            return ChannelStatusApplication(currentChannel, channels, reselect = true)
        }

        val broadcastChanged = refreshedChannel.broadcastId != currentChannel.broadcastId
        val updatedChannel = currentChannel.copy(
            broadcastId = refreshedChannel.broadcastId,
            viewers = refreshedChannel.viewers,
            title = refreshedChannel.title,
            game = refreshedChannel.game,
            gameId = refreshedChannel.gameId,
        )
        if (updatedChannel == currentChannel) {
            return ChannelStatusApplication(currentChannel, channels)
        }
        val updatedChannels = channels.map { channel ->
            if (channel.id == updatedChannel.id) updatedChannel else channel
        }
        if (broadcastChanged) {
            twitchApiClient.invalidateWatchConfiguration(updatedChannel.id)
            appendDebug("Stream restarted for ${updatedChannel.name}; refreshed broadcast ID.")
        }
        updateSnapshot(RuntimePhase.Watching, currentCampaign.watchingTask(updatedChannel, unlinkedProgressProbe)) {
            it.copy(
                channels = updatedChannels.markWatching(updatedChannel.id),
                currentChannel = updatedChannel,
            )
        }
        return ChannelStatusApplication(updatedChannel, updatedChannels)
    }

    private suspend fun excludeRestrictedCurrentChannel(session: StoredTwitchSession, currentChannel: Channel, channels: List<Channel>): ChannelStatusApplication {
        val eligibleChannels = channels.filter { twitchApiClient.isChannelAllowed(session.userId, it.id) }
        updateSnapshot(RuntimePhase.FindingChannel, "Selecting another eligible channel") {
            it.copy(channels = eligibleChannels.map { channel -> channel.copy(watching = false) }, currentChannel = null)
        }
        appendActivity(RuntimePhase.FindingChannel, "Channel unavailable for this account", "Selecting another eligible channel.")
        return ChannelStatusApplication(currentChannel, eligibleChannels, reselect = true)
    }

    private suspend fun findCompatibleChannels(
        session: StoredTwitchSession,
        campaign: Campaign,
        originalChannel: Channel,
    ): CompatibleChannelSearch {
        updateSnapshot(RuntimePhase.FindingChannel, "Checking compatible live channels") {
            it.copy(error = null)
        }
        val discovered = try {
            loadChannels(session, campaign, liveFollows(session))
        } catch (error: ChannelDiscoveryUnavailableException) {
            return CompatibleChannelSearch(
                channels = listOf(originalChannel),
                task = "Channel search failed; keeping ${originalChannel.name}",
                detail = "Channel search failed, so ${originalChannel.name} remains active: ${error.message}",
            )
        }
        val alternatives = EligibleChannelSelector.candidates(
            channels = discovered,
            skippedChannelIds = failedChannelSkips.keys + originalChannel.id,
            eligibleCampaigns = campaignsForFollowPreference(discovered),
        )
        val availableChannels = listOf(originalChannel) + alternatives
        return CompatibleChannelSearch(
            channels = availableChannels,
            task = if (alternatives.isEmpty()) {
                "No alternate channels found; keeping ${originalChannel.name}"
            } else {
                "Choose from ${alternatives.size} compatible alternate channels"
            },
            detail = "Found ${alternatives.size} alternate streamer${if (alternatives.size == 1) "" else "s"} for ${campaign.gameName}; ${originalChannel.name} remains active until a selection is made.",
        )
    }

    private suspend fun claimCompletedDrops(
        settings: AppSettings,
        session: StoredTwitchSession,
        campaigns: List<Campaign>,
    ): List<Campaign> {
        var updatedCampaigns = campaigns
        for (campaign in campaigns) {
            if (campaign.startsAt?.let { now().isBefore(it) } == true) {
                continue
            }
            var currentCampaign = (updatedCampaigns.firstOrNull { it.id == campaign.id } ?: campaign).withRewardEligibility(settings, now())
            for (orderedDrop in currentCampaign.drops.inEarningOrder()) {
                val drop = currentCampaign.drops.firstOrNull { candidate ->
                    candidate.id == orderedDrop.id
                } ?: continue
                if (currentCampaign.claimableDropsInEarningOrder().none { candidate -> candidate.id == drop.id }) {
                    continue
                }
                if (dropClaimHandler.suppressionFor(session, currentCampaign, drop) != null) {
                    continue
                }
                updateSnapshot(RuntimePhase.Claiming, "Claiming ${drop.name}") {
                    it.copy(
                        campaigns = markSelected(updatedCampaigns, settings),
                        activeCampaign = currentCampaign,
                        activeDrop = drop,
                        progressSummary = updatedCampaigns.progressSummary(),
                        error = null,
                    )
                }
                currentCampaign = claimDrop(session, currentCampaign, drop).campaign
                updatedCampaigns = updatedCampaigns.replaceCampaign(currentCampaign)
            }
        }
        return updatedCampaigns
    }

    private suspend fun selectCampaignWork(
        settings: AppSettings,
        session: StoredTwitchSession,
        campaignSnapshot: List<Campaign>,
    ): CampaignWorkSelection {
        val excludedCampaigns = campaignSnapshot.filter { settings.isCampaignExcluded(it) }
        val excludedCampaignIds = excludedCampaigns.normalizedCampaignIds()
        if (excludedCampaignIds.isNotEmpty() && excludedCampaignIds != lastLoggedExcludedCampaignIds) {
            appendExcludedCampaignSkips(excludedCampaigns)
            lastLoggedExcludedCampaignIds = excludedCampaignIds
        } else if (excludedCampaignIds.isEmpty()) {
            lastLoggedExcludedCampaignIds = emptySet()
        }
        val decision = CampaignPrioritySelector.initialDecision(settings, campaignSnapshot, now())
        return selectFromCandidateDecision(
            settings = settings,
            session = session,
            campaignSnapshot = campaignSnapshot,
            selectionCampaigns = campaignSnapshot,
            decision = decision,
            followedChannels = if (decision is CampaignCandidateDecision.Try) liveFollows(session) else emptyList(),
        )
    }

    private fun pruneExpiredChannelSkips(now: Instant) {
        val expiredChannelIds = failedChannelSkips
            .filterValues { skippedAt ->
                Duration.between(skippedAt, now) >= FailedChannelRetryDelay
            }
            .keys
        expiredChannelIds.forEach(failedChannelSkips::remove)
    }

    private suspend fun appendExcludedCampaignSkips(campaigns: List<Campaign>) {
        val skipped = campaigns.distinctBy { it.id }
        val title = if (skipped.size == 1) {
            "Skipped excluded campaign"
        } else {
            "Skipped excluded campaigns"
        }
        appendActivity(
            RuntimePhase.SelectingCampaign,
            title,
            skipped.selectionLabel(limit = 4),
        )
    }

    private suspend fun selectFromCandidateDecision(
        settings: AppSettings,
        session: StoredTwitchSession,
        campaignSnapshot: List<Campaign>,
        selectionCampaigns: List<Campaign>,
        decision: CampaignCandidateDecision,
        followedChannels: List<Channel>,
    ): CampaignWorkSelection =
        when (decision) {
            is CampaignCandidateDecision.Idle -> CampaignWorkSelection.Idle(decision)
            is CampaignCandidateDecision.Try -> {
                announceCandidateDecision(settings, campaignSnapshot, decision)
                val work = selectCampaignWithChannel(
                    settings = settings,
                    session = session,
                    campaignSnapshot = campaignSnapshot,
                    decision = decision,
                    followedChannels = followedChannels,
                )
                if (work != null) {
                    CampaignWorkSelection.Selected(work)
                } else {
                    selectFromCandidateDecision(
                        settings = settings,
                        session = session,
                        campaignSnapshot = campaignSnapshot,
                        selectionCampaigns = selectionCampaigns,
                        followedChannels = followedChannels,
                        decision = CampaignPrioritySelector.afterNoChannelDecision(
                            settings,
                            selectionCampaigns,
                            decision.mode,
                        ),
                    )
                }
            }
        }

    private suspend fun announceCandidateDecision(
        settings: AppSettings,
        campaignSnapshot: List<Campaign>,
        decision: CampaignCandidateDecision.Try,
    ) {
        val activityTitle = when {
            decision.candidates.any { it.publicCatalog && !it.linkStatusKnown } -> "Considering campaigns with unknown linkage"
            decision.mode.isLinkedFallback -> "Falling back to linked games"
            decision.mode.isUnlinked -> "Trying unlinked games"
            else -> return
        }
        updateSnapshot(RuntimePhase.SelectingCampaign,
            if (decision.candidates.any { it.publicCatalog && !it.linkStatusKnown }) "Checking public campaigns with Twitch" else decision.task) {
            it.copy(
                campaigns = markSelected(campaignSnapshot, settings),
                currentChannel = null,
                activeCampaign = null,
                activeDrop = null,
                progressSummary = campaignSnapshot.progressSummary(),
                error = null,
            )
        }
        appendActivity(RuntimePhase.SelectingCampaign, activityTitle, decision.detail)
    }

    private suspend fun selectCampaignWithChannel(
        settings: AppSettings,
        session: StoredTwitchSession,
        campaignSnapshot: List<Campaign>,
        decision: CampaignCandidateDecision.Try,
        followedChannels: List<Channel>,
    ): SelectedCampaignWork? {
        pruneExpiredChannelSkips(now())
        for (candidate in decision.candidates) {
            appendDebug(
                "Selection candidate ${candidate.gameName} (${decision.mode.name}); checking eligible channels.",
            )
            updateSnapshot(RuntimePhase.SelectingCampaign,
                if (candidate.publicCatalog && !candidate.linkStatusKnown) "Checking ${candidate.gameName} (link unknown)" else decision.mode.selectionTask(candidate)) {
                it.copy(
                    campaigns = markSelected(campaignSnapshot, settings),
                    activeCampaign = candidate,
                    activeDrop = candidate.watchableDrop(now = now()),
                    progressSummary = campaignSnapshot.progressSummary(),
                    selectedCampaignIds = settings.selectedCampaignIds,
                    error = null,
                )
            }

            updateSnapshot(RuntimePhase.FindingChannel, "Finding eligible live channels")
            val channels = try {
                loadChannels(session, candidate, followedChannels)
            } catch (error: ChannelDiscoveryUnavailableException) {
                if ((error.cause as? TwitchApiException)?.httpStatus == 429) throw error
                appendDebug("Selection skipped ${candidate.gameName}: channel discovery failed; trying the next candidate.")
                continue
            }
            val selectedChannel = EligibleChannelSelector.select(
                channels = channels,
                skippedChannelIds = failedChannelSkips.keys,
                eligibleCampaigns = campaignsForFollowPreference(channels),
            )
            if (selectedChannel != null) {
                return SelectedCampaignWork(
                    campaign = candidate,
                    channel = selectedChannel,
                    channels = channels,
                    mode = decision.mode,
                )
            }

            updateSnapshot(RuntimePhase.Idle, "No eligible live channel for ${candidate.gameName}") {
                it.copy(
                    campaigns = markSelected(campaignSnapshot, settings),
                    channels = channels,
                    currentChannel = null,
                )
            }
            appendActivity(
                RuntimePhase.Idle,
                "No eligible live channel",
                decision.mode.noChannelDetail(candidate),
            )
        }
        return null
    }

    private suspend fun findHigherPriorityWork(
        session: StoredTwitchSession,
        decisions: List<CampaignCandidateDecision.Try>,
        skippedChannelIds: Set<Long>,
    ): SelectedCampaignWork? {
        val followedChannels = liveFollows(session)
        for (decision in decisions) {
            for (candidate in decision.candidates) {
                val channels = try {
                    withContext(ParticipantSearch(skippedChannelIds)) {
                        twitchApiClient.fetchEligibleChannels(session, candidate, followedChannels = followedChannels)
                    }.also {
                        ensureCurrentOperation()
                    }.filter { twitchApiClient.isChannelAllowed(session.userId, it.id) }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    ensureCurrentOperation()
                    error.throwIfInvalidToken()
                    if (error is TwitchApiException && error.httpStatus == 429) return null
                    appendDebug("Background promotion check skipped ${candidate.gameName}: candidate lookup failed.")
                    continue
                }
                val selectedChannel = EligibleChannelSelector.select(
                    channels = channels,
                    skippedChannelIds = skippedChannelIds,
                    eligibleCampaigns = campaignsForFollowPreference(channels),
                ) ?: continue
                return SelectedCampaignWork(
                    campaign = candidate,
                    channel = selectedChannel,
                    channels = channels,
                    mode = decision.mode,
                )
            }
        }
        return null
    }

    private suspend fun loadCampaigns(
        settings: AppSettings,
        session: StoredTwitchSession,
        previousCampaigns: List<Campaign>,
        isCurrent: () -> Boolean = { true },
    ): CampaignLoadResult {
        val loaded = try {
            twitchApiClient.fetchCampaignInventory(session).also {
                if (!isCurrent()) {
                    throw CancellationException("Inventory result was superseded by a newer runtime operation.")
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            if (!isCurrent()) {
                throw CancellationException("Inventory failure was superseded by a newer runtime operation.")
            }
            error.throwIfInvalidToken()
            val message = error.safeFailure("Unable to load Twitch inventory.")
            _snapshot.update { it.copy(rewardCampaignsAvailable = false,
                rewardCampaignsStatus = if (session.capabilities.openRewardCampaigns) "unavailable" else "unsupported",
                inventoryComplete = false, inventoryStatus = message) }
            appendActivity(RuntimePhase.Error, "Inventory fetch failed", message)
            return CampaignLoadResult(
                campaigns = previousCampaigns.map { it.asStale() },
                settings = settings,
                failure = message,
                retryAfter = (error as? TwitchApiException)?.retryAfterSeconds,
            )
        }
        if (!isCurrent()) {
            throw CancellationException("Inventory result was superseded by a newer runtime operation.")
        }
        ensureCurrentOperation()
        val fresh = loaded.campaigns.uniqueEvidence().map { campaign ->
            // A partial account reading cannot release an earlier claim deferral.
            if (!campaign.linkStatusKnown && campaign.id in unlinked) campaign.copy(previouslyUnlinked = true)
            else campaign
        }
        dropClaimHandler.reconcile(session, fresh)
        ensureCurrentOperation()
        for (campaign in fresh) {
            if (campaign.stale || !campaign.accountStateUsable || !campaign.linkStatusKnown) continue
            if (!campaign.linked) {
                unlinked.add(campaign.id)
                if (unlinked.size > 2000) unlinked.remove(unlinked.first())
            } else if (campaign.drops.any { !it.stale }) unlinked.remove(campaign.id)
        }
        val campaigns = if (loaded.publicCatalog) {
            com.nathan.twitchdropsminer.android.data.twitch.retainTvInventory(previousCampaigns, loaded.copy(campaigns = fresh), now())
        } else if (loaded.isPartial) {
            mergePartialInventory(previousCampaigns, fresh)
        } else {
            fresh
        }
        // This guarded inventory operation is the only source of display-only rewards.
        // A partial/missing rewards field preserves prior details and marks them stale.
        _snapshot.update {
            it.copy(
                rewardCampaigns = if (loaded.rewardCampaignsAvailable) loaded.rewardCampaigns else
                    (loaded.rewardCampaigns + it.rewardCampaigns).distinctBy { campaign -> campaign.id }.take(500),
                rewardCampaignsAvailable = loaded.rewardCampaignsAvailable,
                rewardCampaignsStatus = if (!session.capabilities.openRewardCampaigns) "unsupported" else
                    if (loaded.rewardCampaignsAvailable) "available" else "unavailable",
                inventorySource = if (loaded.publicCatalog) "twitch_public_catalog" else "twitch",
                inventoryComplete = !loaded.isPartial,
                inventoryStatus = loaded.diagnostics.joinToString("; ").take(768).ifBlank {
                    if (loaded.isPartial) "Partial inventory. Last known records are display-only." else null
                },
                catalogUpdatedAt = loaded.catalogUpdatedAt,
                rewardCatalogUpdatedAt = loaded.rewardCatalogUpdatedAt,
            )
        }
        val warning = loaded.diagnostics.takeIf(List<String>::isNotEmpty)?.let { diagnostics ->
            (if (loaded.publicCatalog) "Campaign data is incomplete; retained safe prior data. " else
                "Twitch inventory was only partially parsed; retained safe prior data. ") +
                diagnostics.joinToString("; ").take(768)
        }
        if (warning != null) {
            appendActivity(RuntimePhase.Error, "Inventory partially parsed", warning)
        }
        return CampaignLoadResult(campaigns, settings, warning = warning)
    }

    private suspend fun liveFollows(session: StoredTwitchSession): List<Channel> =
        if (settingsRepository.settings.value.preferFollowedChannels) {
            twitchApiClient.fetchLiveFollowedChannels(session).also { ensureCurrentOperation() }
        } else emptyList()

    private fun campaignsForFollowPreference(channels: List<Channel>): List<Campaign> {
        val settings = settingsRepository.settings.value
        if (!settings.preferFollowedChannels || channels.none { it.followed } || channels.all { it.followed }) return emptyList()
        return CampaignPrioritySelector.orderedCandidates(settings, snapshot.value.campaigns, now())
    }

    private suspend fun loadChannels(
        session: StoredTwitchSession,
        campaign: Campaign,
        followedChannels: List<Channel>,
    ): List<Channel> {
        return try {
            withContext(ParticipantSearch(failedChannelSkips.keys.toSet())) {
                twitchApiClient.fetchEligibleChannels(session, campaign, followedChannels = followedChannels)
            }.also {
                ensureCurrentOperation()
            }.filter { twitchApiClient.isChannelAllowed(session.userId, it.id) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            ensureCurrentOperation()
            error.throwIfInvalidToken()
            val message = error.safeFailure("Unable to discover Twitch channels.")
            appendActivity(RuntimePhase.Error, "Channel discovery failed", message)
            throw ChannelDiscoveryUnavailableException(message, error)
        }
    }

    fun findNewChannel() {
        val current = _snapshot.value
        if (
            !current.isRunning ||
            current.phase != RuntimePhase.Watching ||
            current.activeCampaign == null ||
            current.watchingChannel == null
        ) {
            return
        }
        _snapshot.update {
            it.copy(
                phase = RuntimePhase.FindingChannel,
                currentTask = "Loading compatible channels",
                channelSearchInProgress = true,
                lastUpdate = now(),
                error = null,
            )
        }
        channelControlRequests.update { request ->
            ChannelControlRequest(id = request.id + 1L)
        }
        scope.launch {
            appendActivity(
                RuntimePhase.FindingChannel,
                "Compatible channel list requested",
                "Searching for streamers compatible with ${current.activeCampaign.gameName}.",
            )
        }
    }

    private suspend fun sendWatch(
        session: StoredTwitchSession,
        channel: Channel,
    ): WatchAttemptResult {
        if (!twitchApiClient.isChannelAllowed(session.userId, channel.id)) return WatchAttemptResult.Superseded
        if (channel.broadcastId == null) {
            return WatchAttemptResult.Rejected
        }
        val context = currentCoroutineContext()
        val requestId = channelControlRequests.value.id
        val isCurrent = {
            context.isActive && twitchApiClient.isChannelAllowed(session.userId, channel.id) && channelControlRequests.value.id == requestId &&
                snapshot.value.currentChannel?.let { it.id == channel.id && it.broadcastId == channel.broadcastId } == true
        }
        return try {
            val accepted = if (twitchApiClient.watchPollIntervalSeconds == null) {
                twitchApiClient.sendWatchMinute(session, channel)
            } else {
                twitchApiClient.pollWatchStream(session, channel, isCurrent)
            }
            ensureCurrentOperation()
            if (!isCurrent()) return WatchAttemptResult.Superseded
            if (accepted) {
                appendDebug("Watch heartbeat accepted for ${channel.name}.")
                WatchAttemptResult.Accepted
            } else {
                val status = twitchApiClient.watchRejectionStatus()?.let { " (HTTP $it)" }.orEmpty()
                appendDebug("Watch heartbeat rejected$status for ${channel.name}; configuration may be stale.")
                WatchAttemptResult.Rejected
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            ensureCurrentOperation()
            if (!isCurrent()) return WatchAttemptResult.Superseded
            error.throwIfInvalidToken()
            val message = error.safeFailure("Twitch watch request failed.")
            appendActivity(RuntimePhase.Error, "Watch event failed", message)
            WatchAttemptResult.Failed(message)
        }
    }

    private suspend fun publishProgressObservation(
        progressRefresh: CampaignProgressRefresh,
        currentCampaign: Campaign,
        currentChannel: Channel,
        channels: List<Channel>,
        campaignSnapshot: List<Campaign>,
        settings: AppSettings,
        refreshedActiveDrop: CampaignDrop?,
        watchingTask: String,
        previousFailures: Int,
        unconfirmedSessionProbe: UnconfirmedSessionProbe,
        progressCheckedAt: Instant,
    ): Pair<Int, Boolean> {
        var failures = previousFailures
        val progressError = when (val observation = progressRefresh.observation) {
            is ProgressObservation.Unavailable -> {
                failures += 1
                if (failures == 1) {
                    appendActivity(
                        RuntimePhase.Watching,
                        "Twitch progress check unavailable",
                        "Keeping ${currentCampaign.gameName} active until progress can be confirmed.",
                    )
                }
                if (failures >= 3) observation.message else null
            }

            else -> {
                if (failures > 0) {
                    appendActivity(RuntimePhase.Watching, "Twitch progress checks recovered")
                }
                failures = 0
                null
            }
        }
        updateSnapshot(
            RuntimePhase.Watching,
            watchingTask,
        ) {
            it.copy(
                campaigns = markSelected(campaignSnapshot, settings),
                channels = channels.markWatching(currentChannel.id),
                currentChannel = currentChannel,
                activeCampaign = currentCampaign,
                activeDrop = refreshedActiveDrop,
                progressSummary = listOf(currentCampaign).progressSummary(),
                error = progressError,
                progressStatus = progressRefresh.observation.status,
                progressStatusDetail = progressRefresh.observation.detail,
            )
        }

        if (unconfirmedSessionProbe.observe(progressRefresh.observation, progressCheckedAt)) {
            ensureCurrentOperation()
            failedChannelSkips[currentChannel.id] = progressCheckedAt
            updateSnapshot(RuntimePhase.Idle, "Earning not confirmed; checking another channel") {
                it.copy(currentChannel = null, progressStatus = "no_active_drop",
                    progressStatusDetail = "Earning not confirmed after five minutes of observations; checking inventory and channels")
            }
            appendActivity(RuntimePhase.Idle, "Earning not confirmed", "Checking inventory and another channel after bounded probing.")
            return failures to true
        }


        return failures to false
    }

    private suspend fun updateProgress(
        session: StoredTwitchSession,
        campaign: Campaign,
        campaigns: List<Campaign>,
        channel: Channel,
    ): CampaignProgressRefresh {
        val channelRequest = channelControlRequests.value.id
        val progressResult = runCatchingCancellable {
            twitchApiClient.currentDrop(session, channel.id)
        }.onFailure { it.throwIfInvalidToken() }
        ensureCurrentOperation()
        if (channelRequest != channelControlRequests.value.id ||
            snapshot.value.currentChannel?.let { it.id != channel.id || it.broadcastId != channel.broadcastId } == true) {
            return CampaignProgressRefresh(campaigns, campaign, observation = ProgressObservation.OtherChannel)
        }
        val failure = progressResult.exceptionOrNull()
        if (failure != null) {
            appendDebug("Progress observation unavailable for ${channel.name}; current watch retained.")
            return CampaignProgressRefresh(
                campaigns = campaigns,
                campaign = campaign,
                observation = ProgressObservation.Unavailable(
                    failure.safeFailure("Twitch progress could not be checked."),
                    malformed = failure is TwitchApiException && failure.type == TwitchApiErrorType.UnexpectedResponse,
                ),
            )
        }
        val progress = progressResult.getOrNull()
        if (progress == null) {
            appendDebug("Progress observation reported no active drop for ${channel.name}.")
            return CampaignProgressRefresh(
                campaigns = campaigns,
                campaign = campaign,
                observation = ProgressObservation.NoActiveDrop,
            )
        }
        if (progress.channelId != null && progress.channelId != channel.id) {
            return CampaignProgressRefresh(campaigns, campaign, observation = ProgressObservation.OtherChannel)
        }
        appendDebug(
            "Progress observation for ${channel.name}: drop ${progress.dropId.take(80)} at ${progress.currentMinutes} minutes.",
        )
        val reportedCampaign = campaigns.singleOrNull { candidate ->
            !candidate.stale && candidate.accountStateUsable && candidate.drops.any { drop -> !drop.stale && drop.id == progress.dropId }
        }
        if (reportedCampaign == null) {
            return CampaignProgressRefresh(
                campaigns = campaigns,
                campaign = campaign,
                reportedDropId = progress.dropId,
                reportedMinutes = progress.currentMinutes,
                observation = ProgressObservation.UnexpectedDrop,
            )
        }
        val applied = reportedCampaign.applyTwitchProgress(progress)
        if (applied !is TwitchProgressUpdate.Updated) {
            return CampaignProgressRefresh(
                campaigns = campaigns,
                campaign = campaign,
                reportedDropId = progress.dropId,
                reportedMinutes = progress.currentMinutes,
                observation = ProgressObservation.UnexpectedDrop,
            )
        }
        return CampaignProgressRefresh(
            campaigns = campaigns.replaceCampaign(applied.campaign),
            campaign = applied.campaign,
            reportedDropId = progress.dropId,
            reportedMinutes = progress.currentMinutes,
            observation = ProgressObservation.Confirmed,
        )
    }

    private suspend fun claimDrop(
        session: StoredTwitchSession,
        campaign: Campaign,
        drop: CampaignDrop,
    ): ClaimApplication {
        val operationGuard = currentCoroutineContext()[RuntimeOperationGuard]
        val result = dropClaimHandler.claim(session, campaign, drop) {
            operationGuard?.ensureCurrent()
        }
        ensureCurrentOperation()
        val updatedCampaign = if (result.isTerminalSuccess) {
            if (result.shouldCountAsNewClaim) {
                operationGuard?.ensureCurrent()
                dropsClaimedThisSession += 1
            }
            val title = when (result.outcome) {
                RuntimeClaimOutcome.AlreadyClaimed -> "Drop already claimed"
                else -> "Drop claimed"
            }
            val generatedNote = if (result.resolved?.generatedClaimId == true) {
                "generated drop instance ID"
            } else {
                result.twitchStatus
            }
            appendActivity(RuntimePhase.Claiming, title, listOfNotNull(drop.name, generatedNote).joinToString(" - "))
            campaign.updateDrop(drop.id) {
                it.copy(
                    currentMinutes = it.requiredMinutes,
                    progress = 1f,
                    isClaimed = true,
                    canClaim = false,
                )
            }
        } else {
            val detail = listOfNotNull(drop.name, result.message, result.retryAt?.let { "retry after $it" })
                .joinToString(" - ")
            appendActivity(RuntimePhase.Error, result.failureTitle(), detail)
            result.retryAt?.let { retryAt ->
                appendDebug("Claim retry scheduled for ${drop.name} at $retryAt after ${result.outcome.name}.")
            }
            if (result.outcome == RuntimeClaimOutcome.InvalidToken) {
                throw TwitchApiException(
                    TwitchApiErrorType.InvalidToken,
                    result.message ?: "Twitch session expired while claiming a drop.",
                )
            }
            if (result.outcome == RuntimeClaimOutcome.WaitingForLink) {
                unlinked.add(campaign.id)
                if (unlinked.size > 2000) unlinked.remove(unlinked.first())
                campaign.copy(linked = false, linkStatusKnown = true)
            } else campaign
        }
        val activeDrop = updatedCampaign.drops.firstOrNull { it.id == drop.id } ?: drop
        updateSnapshot(
            phase = if (result.outcome == RuntimeClaimOutcome.InvalidToken) {
                RuntimePhase.Authenticating
            } else {
                RuntimePhase.Claiming
            },
            task = result.statusTask(drop),
        ) {
            it.copy(
                activeCampaign = updatedCampaign,
                activeDrop = activeDrop,
                progressSummary = listOf(updatedCampaign).progressSummary(),
                error = if (result.isTerminalSuccess) null else result.message,
            )
        }
        return ClaimApplication(updatedCampaign, result)
    }

    private fun firstClaimableDrop(
        session: StoredTwitchSession,
        campaign: Campaign,
    ): CampaignDrop? {
        return campaign.withRewardEligibility(settingsRepository.settings.value, now()).claimableDropsInEarningOrder().firstOrNull { drop ->
            dropClaimHandler.suppressionFor(session, campaign, drop) == null
        }
    }

    private fun markSelected(campaigns: List<Campaign>, settings: AppSettings): List<Campaign> =
        campaigns.map { campaign ->
            val selected = settings.isCampaignSelected(campaign)
            if (campaign.selected == selected) campaign else campaign.copy(selected = selected)
        }

    private fun isCurrentAuthentication(authGeneration: Long): Boolean =
        authGeneration == authRunGeneration

    private fun ensureCurrentAuthentication(authGeneration: Long) {
        if (!isCurrentAuthentication(authGeneration)) {
            throw CancellationException("Twitch authentication was replaced by a newer request.")
        }
    }

    private fun isCurrentMiningRun(
        expectedSessionGeneration: Long,
        runGeneration: Long,
    ): Boolean =
        expectedSessionGeneration == sessionGeneration &&
            runGeneration == miningRunGeneration && validation?.blocked == false

    private fun ensureCurrentMiningRun(
        expectedSessionGeneration: Long,
        runGeneration: Long,
    ) {
        if (!isCurrentMiningRun(expectedSessionGeneration, runGeneration)) {
            throw CancellationException("Mining work was replaced by a newer runtime operation.")
        }
    }

    private fun isCurrentInventoryRefresh(
        expectedSessionGeneration: Long,
        refreshGeneration: Long,
    ): Boolean =
        expectedSessionGeneration == sessionGeneration &&
            refreshGeneration == inventoryRefreshRunGeneration && validation?.blocked == false

    private fun ensureCurrentInventoryRefresh(
        expectedSessionGeneration: Long,
        refreshGeneration: Long,
    ) {
        if (!isCurrentInventoryRefresh(expectedSessionGeneration, refreshGeneration)) {
            throw CancellationException("Inventory refresh was replaced by a newer runtime operation.")
        }
    }

    private suspend fun ensureCurrentOperation() {
        currentCoroutineContext()[RuntimeOperationGuard]?.ensureCurrent()
    }

    private fun enqueueCoalesced(command: RuntimeCommand): Boolean {
        val key = command.coalescingKey ?: return runtimeCommands.trySend(command).isSuccess
        synchronized(pendingCommandLock) {
            if (!pendingCommandKeys.add(key)) return true
            if (runtimeCommands.trySend(command).isSuccess) return true
            pendingCommandKeys.remove(key)
            return false
        }
    }

    private suspend fun awaitIdleWakeup(
        currentSettings: AppSettings,
        handledInventoryRefreshRequestId: Long,
        timeoutMillis: Long,
    ): RuntimeWakeup = coroutineScope {
        val settingsChange = async {
            settingsRepository.settings.first { candidate -> candidate != currentSettings }
        }
        val inventoryRefresh = async {
            inventoryRefreshRequests.first { requestId ->
                requestId != handledInventoryRefreshRequestId
            }
        }
        val timeout = async {
            delay(timeoutMillis.coerceAtLeast(0L))
        }
        try {
            select {
                settingsChange.onAwait { RuntimeWakeup.Settings }
                inventoryRefresh.onAwait { RuntimeWakeup.InventoryRefresh }
                timeout.onAwait { RuntimeWakeup.Timeout }
            }
        } finally {
            settingsChange.cancel()
            inventoryRefresh.cancel()
            timeout.cancel()
        }
    }

    private suspend fun awaitActiveWakeup(
        currentSettings: AppSettings,
        handledChannelControlRequestId: Long,
        handledInventoryRefreshRequestId: Long,
        higherPriorityCheck: Deferred<Result<SelectedCampaignWork?>>?,
        deadline: Instant,
    ): RuntimeWakeup = coroutineScope {
        val settingsChange = async {
            settingsRepository.settings.first { candidate -> candidate != currentSettings }
        }
        val channelControl = async {
            channelControlRequests.first { request -> request.id != handledChannelControlRequestId }
        }
        val inventoryRefresh = async {
            inventoryRefreshRequests.first { requestId ->
                requestId != handledInventoryRefreshRequestId
            }
        }
        val timeout = async {
            delay(Duration.between(now(), deadline).toMillis().coerceAtLeast(0L))
        }
        try {
            select {
                settingsChange.onAwait { RuntimeWakeup.Settings }
                channelControl.onAwait { RuntimeWakeup.ChannelControl }
                inventoryRefresh.onAwait { RuntimeWakeup.InventoryRefresh }
                higherPriorityCheck?.onAwait { RuntimeWakeup.HigherPriority }
                timeout.onAwait { RuntimeWakeup.Timeout }
            }
        } finally {
            settingsChange.cancel()
            channelControl.cancel()
            inventoryRefresh.cancel()
            timeout.cancel()
        }
    }

    private suspend fun awaitUsableNetwork(): Boolean {
        if (networkStatusProvider.advisoryOnly) {
            waitingForNetwork = false
            return false
        }
        if (networkStatusProvider.isOnline.value) {
            waitingForNetwork = false
            return false
        }
        if (!waitingForNetwork) {
            waitingForNetwork = true
            updateSnapshot(RuntimePhase.Idle, "Waiting for internet connection") {
                it.copy(
                    channels = it.channels.map { channel -> channel.copy(watching = false) },
                    currentChannel = null,
                    error = null,
                )
            }
            appendActivity(
                RuntimePhase.Idle,
                "Internet connection unavailable",
                "Network work is paused until the local host can reach Twitch again.",
            )
        }
        networkStatusProvider.awaitOnline()
        waitingForNetwork = false
        appendActivity(RuntimePhase.Connecting, "Internet connection restored")
        return true
    }

    private suspend fun awaitUsableNetworkBefore(deadline: Instant): Boolean {
        val remainingMillis = Duration.between(now(), deadline).toMillis()
        if (remainingMillis <= 0L) {
            return false
        }
        val available = withTimeoutOrNull(remainingMillis) {
            awaitUsableNetwork()
            true
        } ?: false
        if (!available) {
            waitingForNetwork = false
        }
        return available
    }

    private suspend fun reportUnexpectedMinerFailure(error: Throwable) {
        updateSnapshot(RuntimePhase.Error, "Local miner stopped after an unexpected error") {
            it.copy(
                channels = it.channels.map { channel -> channel.copy(watching = false) },
                currentChannel = null,
                channelSearchInProgress = false,
                error = if (error is TwitchApiException) error.message else "Unexpected local miner failure.",
            )
        }
        appendActivity(
            RuntimePhase.Error,
            "Local miner stopped after unexpected error",
            error.safeFailure("Unexpected local miner failure."),
        )
    }

    private suspend fun updateAccountUsername(userId: String, username: String) {
        val guard = currentCoroutineContext()[RuntimeOperationGuard]
        _snapshot.update {
            guard?.ensureCurrent()
            if (it.account.isAuthenticated && it.account.userId == userId) {
                it.copy(account = it.account.copy(username = username))
            } else it
        }
    }

    private suspend fun updateSnapshot(
        phase: RuntimePhase,
        task: String,
        transform: (RuntimeSnapshot) -> RuntimeSnapshot = { it },
    ) {
        val guard = currentCoroutineContext()[RuntimeOperationGuard]
        guard?.ensureCurrent()
        val now = now()
        _snapshot.update { current ->
            guard?.ensureCurrent()
            val updated = transform(current)
            // A confirmed observation belongs to one watch only. Do not announce recovery on
            // a channel switch before Twitch has reported the new session's progress.
            val clearProgress = phase in setOf(RuntimePhase.Stopped, RuntimePhase.Authenticating) ||
                (updated.progressStatus == "confirmed" && current.progressStatus == "confirmed" &&
                    (phase != RuntimePhase.Watching || updated.currentChannel?.id != current.currentChannel?.id ||
                        updated.currentChannel?.broadcastId != current.currentChannel?.broadcastId ||
                        updated.activeCampaign?.id != current.activeCampaign?.id))
            updated.copy(
                loginAttempt = if (phase in setOf(RuntimePhase.Connecting, RuntimePhase.Authenticating) &&
                    updated.account.state in setOf(LoginState.LoginRequired, LoginState.Verifying) && task != "Twitch login required") authRunGeneration
                    else updated.loginAttempt,
                phase = phase,
                currentTask = task,
                lastUpdate = now,
                dropsClaimedThisSession = dropsClaimedThisSession,
                claimRevision = claimHistory.revision,
                claimIssue = if (dropClaimHandler.paused)
                    "Claims paused. Restore the preserved history file or fix storage permissions. Retrying with inventory." else null,
                progressStatus = if (clearProgress) "not_checked" else updated.progressStatus,
                progressStatusDetail = if (clearProgress) null else updated.progressStatusDetail,
            )
        }
    }

    private suspend fun appendActivity(
        phase: RuntimePhase,
        title: String,
        detail: String? = null,
    ) {
        val guard = currentCoroutineContext()[RuntimeOperationGuard]
        guard?.ensureCurrent()
        val entry = RuntimeActivity(now(), phase, title, detail)
        runCatchingCancellable { logRepository.append(if (phase == RuntimePhase.Error) "ERROR" else "INFO", entry.toLine()) }
        guard?.ensureCurrent()
        _snapshot.update {
            guard?.ensureCurrent()
            it.copy(
                activity = (it.activity + entry).takeLast(MaxRuntimeActivityEntries),
                lastUpdate = entry.timestamp,
            )
        }
    }

    private suspend fun appendDebug(message: String) {
        if (settingsRepository.settings.value.debugLogging) {
            runCatchingCancellable { logRepository.append("DEBUG", message) }
        }
    }
}

private class RuntimeOperationGuard(
    private val isCurrent: () -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    fun ensureCurrent() {
        if (!isCurrent()) {
            throw CancellationException("Runtime operation was superseded before committing local state.")
        }
    }

    companion object Key : CoroutineContext.Key<RuntimeOperationGuard>
}

private fun Campaign.onlyObservedDrop(id: String?): Campaign =
    if (id == null) this else copy(drops = drops.filter { it.id == id })

private fun Campaign.startUnlinkedProgressProbe(
    settings: AppSettings,
    startedAt: Instant,
): UnlinkedProgressProbe? =
    if (canTryUnlinkedLocallyAt(startedAt)) {
        UnlinkedProgressProbe.start(onlyObservedDrop(watchableDrop(now = startedAt)?.id), settings, startedAt)
    } else {
        null
    }

private fun Campaign.startLinkedProgressProbe(
    settings: AppSettings,
    startedAt: Instant,
): LinkedProgressProbe? =
    if (canEarnLocallyAt(startedAt)) {
        LinkedProgressProbe.start(onlyObservedDrop(watchableDrop(now = startedAt)?.id), settings, startedAt)
    } else {
        null
    }

private fun Campaign.watchingTask(
    channel: Channel,
    unlinkedProgressProbe: UnlinkedProgressProbe?,
): String =
    when {
        publicCatalog && !linkStatusKnown -> "Checking account progress on ${channel.name} (link unknown)"
        unlinkedProgressProbe != null && !unlinkedProgressProbe.progressDetected ->
            "Checking unlinked progress on ${channel.name}"

        canTryUnlinkedLocally -> "Watching unlinked game on ${channel.name}"
        else -> "Watching ${channel.name}"
    }

private fun RuntimeSnapshot.matchesActiveWatch(
    campaign: Campaign,
    channel: Channel,
    drop: CampaignDrop,
    task: String,
): Boolean =
    phase == RuntimePhase.Watching &&
        currentTask == task &&
        currentChannel == channel &&
        activeCampaign == campaign &&
        activeDrop == drop &&
        !channelSearchInProgress

internal fun Campaign.awaitingTvClaimEvidence(): Boolean = publicCatalog && drops.any {
    // Retained minutes come only from prior Twitch observations, never an estimate/catalog.
    !it.isClaimed && !claimRequiresAccountLink(it) && it.requiredMinutes > 0 && it.currentMinutes >= it.requiredMinutes &&
        (!it.progressKnown || !it.claimEvidenceKnown || it.claimId.isNullOrBlank())
}

internal sealed class TwitchProgressUpdate {
    data class Updated(val campaign: Campaign) : TwitchProgressUpdate()
    object UnexpectedDrop : TwitchProgressUpdate()
}

/**
 * Applies Twitch-reported progress to the matching drop. If Twitch reports progress for a drop
 * that is not part of this campaign, this is a safe no-op signalled by [TwitchProgressUpdate.UnexpectedDrop]
 * so the caller can log enough detail to diagnose the mismatch.
 */
internal fun Campaign.applyTwitchProgress(progress: CurrentDropProgress): TwitchProgressUpdate {
    if (!accountStateUsable || drops.count { it.id == progress.dropId } != 1) {
        return TwitchProgressUpdate.UnexpectedDrop
    }
    return TwitchProgressUpdate.Updated(
        updateDrop(progress.dropId) { drop ->
            val required = drop.requiredMinutes.coerceAtLeast(0)
            val reported = progress.currentMinutes.coerceIn(0, required)
            drop.copy(
                currentMinutes = reported,
                progressKnown = true,
                progress = if (required == 0) 0f else reported.toFloat() / required,
                canClaim = required > 0 && reported >= required && !drop.isClaimed &&
                    (!publicCatalog || (drop.claimEvidenceKnown && !drop.claimId.isNullOrBlank())),
            )
        },
    )
}

private data class WatchIdentity(
    val user: String, val campaign: String, val drop: String?, val channel: Long, val broadcast: String?, val linked: Boolean,
)
private data class HeartbeatFailures(val identity: WatchIdentity, val rejections: Int = 0, val transient: Int = 0)

private data class WatchSupervision(
    val identity: WatchIdentity, val unlinked: UnlinkedProgressProbe?, val linked: LinkedProgressProbe?, val recoveries: Int,
    val recheck: Boolean = false,
)

internal data class UnlinkedProgressProbe(
    val campaignId: String,
    val startedAt: Instant,
    val checkAt: Instant,
    val baselineMinutes: Int,
    val progressDetected: Boolean = false,
    val confirmedObservations: Int = 0,
) {
    val checkWindowLabel: String
        get() = Duration.between(startedAt, checkAt).runtimeLabel()

    fun observe(
        campaign: Campaign,
        settings: AppSettings,
        now: Instant,
    ): UnlinkedProgressProbeResult {
        val currentMinutes = campaign.unlinkedProbeMinutes
        val progressDetectedNow = currentMinutes > baselineMinutes
        if (progressDetectedNow) {
            return UnlinkedProgressProbeResult.Continue(
                probe = start(
                    campaign = campaign,
                    settings = settings,
                    now = now,
                    progressDetected = true,
                ),
                progressDetectedNow = true,
            )
        }
        val updated = copy(
            confirmedObservations = confirmedObservations + 1,
        )
        return if (
            updated.confirmedObservations >= MinimumConfirmedProgressObservations &&
            !now.isBefore(checkAt)
        ) {
            UnlinkedProgressProbeResult.Stalled(
                checkedAt = now,
                elapsedLabel = Duration.between(startedAt, now).runtimeLabel(),
                progressHadBeenDetected = progressDetected,
            )
        } else {
            UnlinkedProgressProbeResult.Continue(
                probe = updated,
                progressDetectedNow = progressDetectedNow,
            )
        }
    }

    companion object {
        fun start(
            campaign: Campaign,
            settings: AppSettings,
            now: Instant,
            progressDetected: Boolean = false,
        ): UnlinkedProgressProbe {
            val configuredDelay = Duration.ofSeconds(
                settings.watchIntervalSeconds.toLong() * UnlinkedProgressCheckIntervals,
            )
            val checkDelay = if (progressDetected) {
                configuredDelay
                    .coerceAtLeast(MinLinkedProgressCheckDelay)
                    .coerceAtMost(MaxLinkedProgressCheckDelay)
            } else {
                configuredDelay
                    .coerceAtLeast(MinUnlinkedProgressCheckDelay)
                    .coerceAtMost(MaxUnlinkedProgressCheckDelay)
            }
            return UnlinkedProgressProbe(
                campaignId = campaign.id,
                startedAt = now,
                checkAt = now.plus(checkDelay),
                baselineMinutes = campaign.unlinkedProbeMinutes,
                progressDetected = progressDetected,
            )
        }
    }
}

internal data class LinkedProgressProbe(
    val campaignId: String,
    val startedAt: Instant,
    val checkAt: Instant,
    val baselineMinutes: Int,
    val confirmedObservations: Int = 0,
) {
    fun observe(
        campaign: Campaign,
        settings: AppSettings,
        now: Instant,
    ): LinkedProgressProbeResult {
        val currentMinutes = campaign.unlinkedProbeMinutes
        if (currentMinutes > baselineMinutes) {
            return LinkedProgressProbeResult.Continue(
                probe = start(campaign, settings, now),
                progressDetectedNow = true,
            )
        }
        val updated = copy(confirmedObservations = confirmedObservations + 1)
        return if (
            updated.confirmedObservations >= MinimumConfirmedProgressObservations &&
            !now.isBefore(checkAt)
        ) {
            LinkedProgressProbeResult.Stalled(
                checkedAt = now,
                elapsedLabel = Duration.between(startedAt, now).runtimeLabel(),
            )
        } else {
            LinkedProgressProbeResult.Continue(updated, progressDetectedNow = false)
        }
    }

    companion object {
        fun start(campaign: Campaign, settings: AppSettings, now: Instant): LinkedProgressProbe {
            val configuredDelay = Duration.ofSeconds(
                settings.watchIntervalSeconds.toLong() * UnlinkedProgressCheckIntervals,
            )
            val checkDelay = configuredDelay
                .coerceAtLeast(MinLinkedProgressCheckDelay)
                .coerceAtMost(MaxLinkedProgressCheckDelay)
            return LinkedProgressProbe(
                campaignId = campaign.id,
                startedAt = now,
                checkAt = now.plus(checkDelay),
                baselineMinutes = campaign.unlinkedProbeMinutes,
            )
        }
    }
}

internal sealed class LinkedProgressProbeResult {
    data class Continue(
        val probe: LinkedProgressProbe,
        val progressDetectedNow: Boolean,
    ) : LinkedProgressProbeResult()

    data class Stalled(
        val checkedAt: Instant,
        val elapsedLabel: String,
    ) : LinkedProgressProbeResult()
}

internal sealed class UnlinkedProgressProbeResult {
    data class Continue(
        val probe: UnlinkedProgressProbe,
        val progressDetectedNow: Boolean,
    ) : UnlinkedProgressProbeResult()

    data class Stalled(
        val checkedAt: Instant,
        val elapsedLabel: String,
        val progressHadBeenDetected: Boolean,
    ) : UnlinkedProgressProbeResult()
}

internal enum class ProgressRecoveryAction {
    RenewWatchConfiguration,
    AbandonChannel,
}

internal object ProgressRecoveryPolicy {
    fun afterConfirmedStall(watchConfigurationRenewals: Int): ProgressRecoveryAction =
        if (watchConfigurationRenewals <= 0) {
            ProgressRecoveryAction.RenewWatchConfiguration
        } else {
            ProgressRecoveryAction.AbandonChannel
        }
}

internal object ActiveWatchGuard {
    fun shouldStopForExcludedCampaign(settings: AppSettings, campaign: Campaign, now: Instant = Instant.now()): Boolean =
        settings.isCampaignExcluded(campaign) || campaign.withRewardEligibility(settings, now).watchableDrop(now = now) == null
}

internal data class CampaignIdleStatus(
    val task: String,
    val activityTitle: String,
    val detail: String,
)

internal object CampaignTemporalPolicy {
    fun nextEligibilityBoundary(campaigns: List<Campaign>, now: Instant): Instant? = campaigns
        .asSequence()
        .filter { campaign -> campaign.drops.any { drop -> !drop.isClaimed } }
        .flatMap { campaign ->
            sequence {
                campaign.startsAt?.takeIf { it.isAfter(now) }?.let { yield(it) }
                campaign.drops.forEach { drop ->
                    if (!drop.isClaimed && !drop.hasCompletedProgress) {
                        drop.startsAt?.takeIf { it.isAfter(now) }?.let { yield(it) }
                    }
                }
            }
        }
        .minOrNull()

    fun idleStatus(campaign: Campaign, now: Instant): CampaignIdleStatus {
        val nextBoundary = nextEligibilityBoundary(listOf(campaign), now)
        return when {
            nextBoundary != null -> CampaignIdleStatus(
                task = "Waiting for next scheduled drop",
                activityTitle = "Campaign has later scheduled drops",
                detail = "${campaign.name}; next eligibility boundary is $nextBoundary.",
            )

            campaign.drops.any { drop -> campaign.awaitsAccountLink(drop) } -> CampaignIdleStatus(
                task = "Waiting for game account link",
                activityTitle = "Completed reward awaiting game account link",
                detail = campaign.name,
            )

            campaign.drops.any { drop -> !drop.isClaimed && (drop.canClaim || drop.hasCompletedProgress) } ->
                CampaignIdleStatus(
                    task = "Completed drop awaiting claim",
                    activityTitle = "Completed drop awaiting claim",
                    detail = campaign.name,
                )

            campaign.drops.any { drop -> !drop.isClaimed } -> CampaignIdleStatus(
                task = "No drop is currently open",
                activityTitle = "Campaign has no open drop",
                detail = campaign.name,
            )

            else -> CampaignIdleStatus(
                task = "Campaign completed",
                activityTitle = "Campaign completed",
                detail = campaign.name,
            )
        }
    }
}

internal object RuntimeTemporalSchedule {
    fun nextPromotionDeadline(campaigns: List<Campaign>, now: Instant, interval: Duration): Instant =
        earliest(now.plus(interval), CampaignTemporalPolicy.nextEligibilityBoundary(campaigns, now))

    fun earliest(required: Instant, optional: Instant?): Instant =
        optional?.let { minOf(required, it) } ?: required

    fun nextIdleDeadline(
        campaigns: List<Campaign>,
        now: Instant,
        regularDeadline: Instant,
        inventoryRefreshAt: Instant,
        claimRetryAt: Instant?,
    ): Instant = listOfNotNull(
        regularDeadline,
        inventoryRefreshAt,
        claimRetryAt,
        CampaignTemporalPolicy.nextEligibilityBoundary(campaigns, now),
    ).minOrNull() ?: regularDeadline

    fun nextActiveDeadline(
        nextWatchAt: Instant,
        nextPromotionCheckAt: Instant?,
        nextChannelStatusCheckAt: Instant,
        refreshAt: Instant,
        activeCampaignEndsAt: Instant?,
        activeDropEndsAt: Instant?,
    ): Instant = listOfNotNull(
        nextWatchAt,
        nextPromotionCheckAt,
        nextChannelStatusCheckAt,
        refreshAt,
        activeCampaignEndsAt,
        activeDropEndsAt,
    ).minOrNull() ?: refreshAt
}

internal object RuntimeIdleWait {
    suspend fun awaitSettingsChangeOrTimeout(
        settings: Flow<AppSettings>,
        currentSettings: AppSettings,
        timeoutMillis: Long,
    ): AppSettings? = withTimeoutOrNull(timeoutMillis) {
        settings.first { candidate -> candidate != currentSettings }
    }
}

internal object CampaignPrioritySelector {
    // Shared with the redacted dashboard preview; channel availability is still resolved by the miner.
    fun orderedCandidates(
        settings: AppSettings,
        campaigns: List<Campaign>,
        now: Instant = Instant.now(),
    ): List<Campaign> = orderedDecisions(settings, campaigns, now).flatMap { it.candidates }

    fun select(
        settings: AppSettings,
        campaigns: List<Campaign>,
        now: Instant = Instant.now(),
    ): Campaign? {
        return candidates(settings, campaigns, now).firstOrNull()
    }

    fun candidates(
        settings: AppSettings,
        campaigns: List<Campaign>,
        now: Instant = Instant.now(),
    ): List<Campaign> {
        return when (val decision = initialDecision(settings, campaigns, now)) {
            is CampaignCandidateDecision.Try -> decision.candidates
            is CampaignCandidateDecision.Idle -> emptyList()
        }
    }

    fun initialDecision(
        settings: AppSettings,
        campaigns: List<Campaign>,
        now: Instant = Instant.now(),
    ): CampaignCandidateDecision {
        val selectableCampaigns = campaigns.withoutExcludedCampaigns(settings, now)
        orderedDecisions(settings, selectableCampaigns, now).firstOrNull()?.let { return it }

        val waitingForLink = selectableCampaigns.any { campaign ->
            (settings.allowsCampaign(campaign) || settings.fallbackToOtherGames) &&
                campaign.drops.any { it.eligibleByFilter && campaign.awaitsAccountLink(it) }
        }
        if (waitingForLink) return CampaignCandidateDecision.Idle(
            task = "Waiting for game account link",
            detail = "A completed reward can be claimed after Twitch confirms the game account link.",
        )

        if (!settings.hasGamePriority) {
            return CampaignCandidateDecision.Idle(
                task = "No available campaign can be mined",
                detail = if (settings.fallbackToOtherGames) {
                    "No linked or unlinked campaign has usable work for this session."
                } else {
                    "Auto Mode found no linked active campaign with remaining or claimable drops."
                },
            )
        }

        val prioritiesComplete = prioritizedGamesComplete(settings, selectableCampaigns)
        val prioritiesExcluded = prioritizedGamesCompleteOrExcluded(settings, campaigns)
        if (!settings.fallbackToOtherGames) {
            return when {
                prioritiesComplete -> CampaignCandidateDecision.Idle(
                    task = "All prioritized games are complete",
                    detail = "Fallback to other games is disabled.",
                    activityTitle = "Priority mining idle",
                )

                prioritiesExcluded -> CampaignCandidateDecision.Idle(
                    task = "Prioritized campaigns are excluded",
                    detail = "Fallback to other games is disabled.",
                    activityTitle = "Priority mining idle",
                )

                else -> CampaignCandidateDecision.Idle(
                    task = "No prioritized game can be mined",
                    detail = "Prioritized games have no usable linked campaign for this session, and fallback is disabled.",
                )
            }
        }

        return CampaignCandidateDecision.Idle(
            task = "No fallback campaign can be mined",
            detail = "Priority and all linked or unlinked fallback stages have no usable work for this session.",
            activityTitle = "Fallback idle",
        )
    }

    fun afterNoPrioritizedChannelDecision(
        settings: AppSettings,
        campaigns: List<Campaign>,
    ): CampaignCandidateDecision =
        afterNoChannelDecision(settings, campaigns, CampaignSelectionMode.Prioritized)

    fun afterNoChannelDecision(
        settings: AppSettings,
        campaigns: List<Campaign>,
        mode: CampaignSelectionMode,
        now: Instant = Instant.now(),
    ): CampaignCandidateDecision {
        val selectableCampaigns = campaigns.withoutExcludedCampaigns(settings, now)
        if (!settings.fallbackToOtherGames) {
            return noChannelDecision(mode)
        }

        return orderedDecisions(settings, selectableCampaigns, now)
            .firstOrNull { decision ->
                decision.mode.priorityRank(settings) > mode.priorityRank(settings)
            }
            ?: CampaignCandidateDecision.Idle(
                task = "No fallback game has an eligible live channel",
                detail = "Priority and all linked or unlinked fallback stages currently have no eligible live channel.",
                activityTitle = "Fallback idle",
                retry = CampaignIdleRetry.WatchInterval,
            )
    }

    fun noChannelDecision(mode: CampaignSelectionMode): CampaignCandidateDecision.Idle =
        when (mode) {
            CampaignSelectionMode.Auto -> CampaignCandidateDecision.Idle(
                task = "No eligible live channel found",
                detail = "Auto Mode found eligible campaigns, but no eligible live channel is currently available.",
                activityTitle = "No eligible live channel",
                retry = CampaignIdleRetry.WatchInterval,
            )

            CampaignSelectionMode.Prioritized -> CampaignCandidateDecision.Idle(
                task = "No prioritized games have eligible live channels",
                detail = "Fallback to other games is disabled.",
                activityTitle = "Priority mining idle",
                retry = CampaignIdleRetry.WatchInterval,
            )

            CampaignSelectionMode.LinkedClaimedProgress,
            CampaignSelectionMode.UnlinkedClaimedProgress,
            CampaignSelectionMode.LinkedViewingProgress,
            CampaignSelectionMode.UnlinkedViewingProgress,
            CampaignSelectionMode.LinkedFallback,
            CampaignSelectionMode.Unlinked -> CampaignCandidateDecision.Idle(
                task = "No fallback game has an eligible live channel",
                detail = "Priority and all linked or unlinked fallback stages currently have no eligible live channel.",
                activityTitle = "Fallback idle",
                retry = CampaignIdleRetry.WatchInterval,
            )
        }

    fun prioritizedCandidates(
        settings: AppSettings,
        campaigns: List<Campaign>,
        now: Instant = Instant.now(),
    ): List<Campaign> {
        val earnableCampaigns = campaigns
            .withoutExcludedCampaigns(settings, now)
            .filter { campaign ->
                !campaign.isLocallyComplete &&
                    campaign.watchableDrop(now = now) != null &&
                    (
                        campaign.canEarnLocallyAt(now) ||
                            (settings.fallbackToOtherGames && campaign.canTryUnlinkedLocallyAt(now))
                        )
            }
        return settings.selectedGamePriority.flatMap { gameName ->
            earnableCampaigns.filter { campaign ->
                campaign.gameName.equals(gameName, ignoreCase = true)
            }.ranked(settings, now)
        }
    }

    fun autoFallbackCandidates(settings: AppSettings, campaigns: List<Campaign>): List<Campaign> =
        fallbackCandidates(settings, campaigns)
            .filter { campaign -> campaign.canProbeAccount }

    fun unlinkedCandidates(settings: AppSettings, campaigns: List<Campaign>): List<Campaign> =
        if (settings.fallbackToOtherGames) {
            fallbackCandidates(settings, campaigns)
                .filter { campaign -> campaign.canTryUnlinkedLocally }
                .ranked(settings, Instant.now())
        } else {
            emptyList()
        }

    fun higherPriorityDecisions(
        settings: AppSettings,
        campaigns: List<Campaign>,
        currentMode: CampaignSelectionMode,
        currentCampaign: Campaign? = null,
        now: Instant = Instant.now(),
    ): List<CampaignCandidateDecision.Try> {
        if (currentMode == CampaignSelectionMode.Prioritized && currentCampaign != null) {
            val currentIndex = settings.gamePriorityIndex(currentCampaign.gameName) ?: return emptyList()
            val earlierCandidates = prioritizedCandidates(settings, campaigns, now).filter { campaign ->
                val candidateIndex = settings.gamePriorityIndex(campaign.gameName)
                candidateIndex != null && candidateIndex < currentIndex
            }
            return if (earlierCandidates.isEmpty()) {
                emptyList()
            } else {
                listOf(
                    CampaignCandidateDecision.Try(
                        mode = CampaignSelectionMode.Prioritized,
                        candidates = earlierCandidates,
                        task = "Checking earlier prioritized games",
                        detail = "Only games earlier than ${currentCampaign.gameName} are valid promotions.",
                    ),
                )
            }
        }
        return if (settings.fallbackToOtherGames) {
            orderedDecisions(settings, campaigns, now)
                .filter { decision ->
                    decision.mode.priorityRank(settings) < currentMode.priorityRank(settings)
                }
        } else {
            emptyList()
        }
    }

    fun modeForCampaign(
        settings: AppSettings,
        campaign: Campaign,
        now: Instant = Instant.now(),
    ): CampaignSelectionMode? {
        val eligible = campaign.withRewardEligibility(settings, now)
        val canEarn = eligible.canEarnLocallyAt(now) && eligible.watchableDrop(now = now) != null
        val canTryUnlinked = eligible.canTryUnlinkedLocallyAt(now) && eligible.watchableDrop(now = now) != null
        if (settings.isGamePrioritized(eligible.gameName)) {
            return if (
                canEarn ||
                (settings.fallbackToOtherGames && canTryUnlinked)
            ) {
                CampaignSelectionMode.Prioritized
            } else {
                null
            }
        }
        if (!settings.fallbackToOtherGames) {
            return if (!settings.hasGamePriority && canEarn) {
                CampaignSelectionMode.Auto
            } else {
                null
            }
        }
        return when {
            canEarn && eligible.hasClaimedDropProgress ->
                CampaignSelectionMode.LinkedClaimedProgress
            canTryUnlinked && eligible.hasClaimedDropProgress ->
                CampaignSelectionMode.UnlinkedClaimedProgress
            canEarn && eligible.hasViewingProgress(now) ->
                CampaignSelectionMode.LinkedViewingProgress
            canTryUnlinked && eligible.hasViewingProgress(now) ->
                CampaignSelectionMode.UnlinkedViewingProgress
            canEarn && settings.hasGamePriority -> CampaignSelectionMode.LinkedFallback
            canEarn -> CampaignSelectionMode.Auto
            canTryUnlinked -> CampaignSelectionMode.Unlinked
            else -> null
        }
    }

    fun prioritizedGamesComplete(settings: AppSettings, campaigns: List<Campaign>): Boolean {
        if (!settings.hasGamePriority) {
            return false
        }
        val selectableCampaigns = campaigns
            .withoutExcludedCampaigns(settings)
            .filterNot { it.expired }
        return settings.selectedGamePriority.all { gameName ->
            val gameCampaigns = selectableCampaigns.filter { campaign ->
                campaign.gameName.equals(gameName, ignoreCase = true)
            }
            gameCampaigns.isNotEmpty() && gameCampaigns.all { it.isLocallyComplete }
        }
    }

    private fun prioritizedGamesCompleteOrExcluded(settings: AppSettings, campaigns: List<Campaign>): Boolean {
        if (!settings.hasGamePriority) {
            return false
        }
        val availableCampaigns = campaigns.filterNot { it.expired }
        val hasExcludedPrioritizedCampaign = availableCampaigns.any { campaign ->
            settings.isGamePrioritized(campaign.gameName) && settings.isCampaignExcluded(campaign)
        }
        if (!hasExcludedPrioritizedCampaign) {
            return false
        }
        return settings.selectedGamePriority.all { gameName ->
            val gameCampaigns = availableCampaigns.filter { campaign ->
                campaign.gameName.equals(gameName, ignoreCase = true)
            }
            gameCampaigns.isNotEmpty() &&
                gameCampaigns.all { campaign ->
                    settings.isCampaignExcluded(campaign) || campaign.isLocallyComplete
                }
        }
    }

    private fun orderedDecisions(
        settings: AppSettings,
        campaigns: List<Campaign>,
        now: Instant,
    ): List<CampaignCandidateDecision.Try> {
        val selectableCampaigns = campaigns.withoutExcludedCampaigns(settings, now)
        val decisions = mutableListOf<CampaignCandidateDecision.Try>()
        if (settings.hasGamePriority) {
            prioritizedCandidates(settings, selectableCampaigns, now)
                .takeIf { candidates -> candidates.isNotEmpty() }
                ?.let { candidates ->
                    decisions += CampaignCandidateDecision.Try(
                        mode = CampaignSelectionMode.Prioritized,
                        candidates = candidates,
                        task = "Selecting prioritized campaign",
                        detail = "Trying all prioritized games in saved order.",
                    )
                }
        }

        if (!settings.fallbackToOtherGames) {
            if (!settings.hasGamePriority) {
                autoCandidates(settings, selectableCampaigns, now)
                    .takeIf { candidates -> candidates.isNotEmpty() }
                    ?.let { candidates ->
                        decisions += CampaignCandidateDecision.Try(
                            mode = CampaignSelectionMode.Auto,
                            candidates = if (settings.deadlineAware) candidates.ranked(settings, now) else candidates,
                            task = "Auto Mode selecting campaign",
                            detail = "No game priority is set.",
                        )
                    }
            }
            return decisions
        }

        val fallbackCandidates = fallbackCandidates(settings, selectableCampaigns, now)
        val linkedClaimed = fallbackCandidates.filter { campaign ->
            campaign.canProbeAccount && campaign.hasClaimedDropProgress
        }
        val unlinkedClaimed = fallbackCandidates.filter { campaign ->
            campaign.canTryUnlinkedLocallyAt(now) && campaign.hasClaimedDropProgress
        }
        val linkedViewing = fallbackCandidates.filter { campaign ->
            campaign.canProbeAccount && !campaign.hasClaimedDropProgress && campaign.hasViewingProgress(now)
        }
        val unlinkedViewing = fallbackCandidates.filter { campaign ->
            campaign.canTryUnlinkedLocallyAt(now) && !campaign.hasClaimedDropProgress && campaign.hasViewingProgress(now)
        }
        val linkedFresh = fallbackCandidates.filter { campaign ->
            campaign.canProbeAccount && !campaign.hasClaimedDropProgress && !campaign.hasViewingProgress(now)
        }
        val unlinkedFresh = fallbackCandidates.filter { campaign ->
            campaign.canTryUnlinkedLocallyAt(now) && !campaign.hasClaimedDropProgress && !campaign.hasViewingProgress(now)
        }

        val candidatesByPriority = mapOf(
            AutoModePriority.LinkedClaimedProgress to linkedClaimed,
            AutoModePriority.UnlinkedClaimedProgress to unlinkedClaimed,
            AutoModePriority.LinkedViewingProgress to linkedViewing,
            AutoModePriority.UnlinkedViewingProgress to unlinkedViewing,
            AutoModePriority.LinkedFresh to linkedFresh,
            AutoModePriority.UnlinkedFresh to unlinkedFresh,
        )
        settings.autoModePriorityOrder.forEach { priority ->
            decisions.addStage(
                mode = priority.selectionMode(settings),
                candidates = candidatesByPriority.getValue(priority).ranked(settings, now),
                task = priority.selectionTask(settings),
                detail = "No higher-priority stream is currently available.",
            )
        }
        return decisions
    }

    private fun autoCandidates(
        settings: AppSettings,
        campaigns: List<Campaign>,
        now: Instant,
    ): List<Campaign> =
        campaigns
            .withoutExcludedCampaigns(settings, now)
            .filter { campaign ->
                campaign.canEarnLocallyAt(now) &&
                    !campaign.isLocallyComplete &&
                    campaign.watchableDrop(now = now) != null
            }

    private fun fallbackCandidates(
        settings: AppSettings,
        campaigns: List<Campaign>,
        now: Instant = Instant.now(),
    ): List<Campaign> =
        campaigns
            .withoutExcludedCampaigns(settings, now)
            .filter { campaign ->
                !campaign.isLocallyComplete &&
                    campaign.watchableDrop(now = now) != null &&
                    (campaign.canEarnLocallyAt(now) || campaign.canTryUnlinkedLocallyAt(now)) &&
                    (!settings.hasGamePriority || !settings.isGamePrioritized(campaign.gameName))
            }

    private fun MutableList<CampaignCandidateDecision.Try>.addStage(
        mode: CampaignSelectionMode,
        candidates: List<Campaign>,
        task: String,
        detail: String,
    ) {
        if (candidates.isNotEmpty()) {
            this += CampaignCandidateDecision.Try(
                mode = mode,
                candidates = candidates,
                task = task,
                detail = detail,
            )
        }
    }

}

internal sealed class CampaignCandidateDecision {
    data class Try(
        val mode: CampaignSelectionMode,
        val candidates: List<Campaign>,
        val task: String,
        val detail: String,
    ) : CampaignCandidateDecision()

    data class Idle(
        val task: String,
        val detail: String,
        val activityTitle: String = "No available work",
        val retry: CampaignIdleRetry = CampaignIdleRetry.InventoryRefresh,
    ) : CampaignCandidateDecision()
}

internal enum class CampaignSelectionMode {
    Auto,
    Prioritized,
    LinkedClaimedProgress,
    UnlinkedClaimedProgress,
    LinkedViewingProgress,
    UnlinkedViewingProgress,
    LinkedFallback,
    Unlinked,
}

internal enum class CampaignIdleRetry {
    InventoryRefresh,
    WatchInterval,
}

private val CampaignSelectionMode.isLinkedFallback: Boolean
    get() = when (this) {
        CampaignSelectionMode.LinkedClaimedProgress,
        CampaignSelectionMode.LinkedViewingProgress,
        CampaignSelectionMode.LinkedFallback -> true

        else -> false
    }

private val CampaignSelectionMode.isUnlinked: Boolean
    get() = when (this) {
        CampaignSelectionMode.UnlinkedClaimedProgress,
        CampaignSelectionMode.UnlinkedViewingProgress,
        CampaignSelectionMode.Unlinked -> true

        else -> false
    }

private fun CampaignSelectionMode.priorityRank(settings: AppSettings): Int =
    if (this == CampaignSelectionMode.Prioritized) {
        0
    } else {
        settings.autoModePriorityOrder.indexOf(autoModePriority()) + 1
    }

private fun CampaignSelectionMode.autoModePriority(): AutoModePriority =
    when (this) {
        CampaignSelectionMode.Prioritized -> error("Prioritized games are outside Auto Mode ordering")
        CampaignSelectionMode.LinkedClaimedProgress -> AutoModePriority.LinkedClaimedProgress
        CampaignSelectionMode.UnlinkedClaimedProgress -> AutoModePriority.UnlinkedClaimedProgress
        CampaignSelectionMode.LinkedViewingProgress -> AutoModePriority.LinkedViewingProgress
        CampaignSelectionMode.UnlinkedViewingProgress -> AutoModePriority.UnlinkedViewingProgress
        CampaignSelectionMode.Auto,
        CampaignSelectionMode.LinkedFallback -> AutoModePriority.LinkedFresh
        CampaignSelectionMode.Unlinked -> AutoModePriority.UnlinkedFresh
    }

private fun AutoModePriority.selectionMode(settings: AppSettings): CampaignSelectionMode =
    when (this) {
        AutoModePriority.LinkedClaimedProgress -> CampaignSelectionMode.LinkedClaimedProgress
        AutoModePriority.UnlinkedClaimedProgress -> CampaignSelectionMode.UnlinkedClaimedProgress
        AutoModePriority.LinkedViewingProgress -> CampaignSelectionMode.LinkedViewingProgress
        AutoModePriority.UnlinkedViewingProgress -> CampaignSelectionMode.UnlinkedViewingProgress
        AutoModePriority.LinkedFresh -> if (settings.hasGamePriority) {
            CampaignSelectionMode.LinkedFallback
        } else {
            CampaignSelectionMode.Auto
        }
        AutoModePriority.UnlinkedFresh -> CampaignSelectionMode.Unlinked
    }

private fun AutoModePriority.selectionTask(settings: AppSettings): String =
    when (this) {
        AutoModePriority.LinkedClaimedProgress ->
            "Trying linked campaigns with claimed-drop progress"
        AutoModePriority.UnlinkedClaimedProgress ->
            "Trying unlinked campaigns with claimed-drop progress"
        AutoModePriority.LinkedViewingProgress ->
            "Trying linked campaigns with viewing progress"
        AutoModePriority.UnlinkedViewingProgress ->
            "Trying unlinked campaigns with viewing progress"
        AutoModePriority.LinkedFresh -> if (settings.hasGamePriority) {
            "Trying linked games outside priority"
        } else {
            "Auto Mode selecting linked game"
        }
        AutoModePriority.UnlinkedFresh -> "Trying unlinked games"
    }

private fun CampaignSelectionMode.selectionTask(candidate: Campaign): String =
    when (this) {
        CampaignSelectionMode.Auto -> "Auto Mode selected ${candidate.gameName}"
        CampaignSelectionMode.Prioritized -> "Selected ${candidate.gameName}"
        CampaignSelectionMode.LinkedClaimedProgress -> "Selected linked claimed-progress game ${candidate.gameName}"
        CampaignSelectionMode.UnlinkedClaimedProgress -> "Trying unlinked claimed-progress game ${candidate.gameName}"
        CampaignSelectionMode.LinkedViewingProgress -> "Selected linked viewing-progress game ${candidate.gameName}"
        CampaignSelectionMode.UnlinkedViewingProgress -> "Trying unlinked viewing-progress game ${candidate.gameName}"
        CampaignSelectionMode.LinkedFallback -> "Linked fallback selected ${candidate.gameName}"
        CampaignSelectionMode.Unlinked -> "Trying unlinked game ${candidate.gameName}"
    }

private fun CampaignSelectionMode.noChannelDetail(candidate: Campaign): String =
    when (this) {
        CampaignSelectionMode.Auto -> "${candidate.gameName}; trying next Auto Mode campaign."
        CampaignSelectionMode.Prioritized -> "${candidate.gameName}; trying next prioritized campaign."
        CampaignSelectionMode.LinkedClaimedProgress ->
            "${candidate.gameName}; trying the next linked campaign with claimed-drop progress."
        CampaignSelectionMode.UnlinkedClaimedProgress ->
            "${candidate.gameName}; trying the next unlinked campaign with claimed-drop progress."
        CampaignSelectionMode.LinkedViewingProgress ->
            "${candidate.gameName}; trying the next linked campaign with viewing progress."
        CampaignSelectionMode.UnlinkedViewingProgress ->
            "${candidate.gameName}; trying the next unlinked campaign with viewing progress."
        CampaignSelectionMode.LinkedFallback ->
            "${candidate.gameName}; trying next linked fallback campaign."
        CampaignSelectionMode.Unlinked -> "${candidate.gameName}; trying next unlinked game."
    }

private fun CampaignCandidateDecision.Idle.retryDelayMillis(settings: AppSettings): Long =
    when (retry) {
        CampaignIdleRetry.InventoryRefresh -> settings.inventoryRefreshMinutes * 60_000L
        CampaignIdleRetry.WatchInterval -> settings.watchIntervalSeconds * 1000L
    }

private fun Duration.runtimeLabel(): String {
    val totalSeconds = seconds.coerceAtLeast(0)
    val minutes = totalSeconds / 60
    val secondsPart = totalSeconds % 60
    return when {
        minutes > 0L && secondsPart == 0L -> "$minutes min"
        minutes > 0L -> "$minutes min ${secondsPart}s"
        else -> "${totalSeconds}s"
    }
}

private const val IdentityWarning = "Twitch account or client mismatch. Account work paused until validation succeeds or you reconnect."

private sealed interface RuntimeCommand {
    data class Ownership(val generation: Long, val matched: Boolean) : RuntimeCommand
    data class CancelLogin(val generation: Long) : RuntimeCommand
    data class RetryRestore(val generation: Long) : RuntimeCommand
    data class ProofRejected(val generation: Long) : RuntimeCommand
    data class LoginFailed(val generation: Long, val task: String, val reason: String) : RuntimeCommand
    data class TwitchEventHint(val sessionGeneration: Long, val miningGeneration: Long) : RuntimeCommand
    data class BrowserRenewed(val generation: Long, val session: StoredTwitchSession, val verifiedAt: Instant,
        val completed: CompletableDeferred<Unit>) : RuntimeCommand
    data class BrowserRenewalUpdate(val generation: Long, val notice: BrowserRenewalNotice, val proofExpired: Boolean = false,
        val retryAt: Instant? = null) : RuntimeCommand
    data object StartBrowserAuthentication : RuntimeCommand
    data class StartManagedBrowserAuthentication(val completed: CompletableDeferred<String>) : RuntimeCommand
    data class EndBrowserLogin(val generation: Long, val completed: CompletableDeferred<Unit>? = null) : RuntimeCommand
    data class SubmitBrowserSession(val ticket: String, val context: BrowserSessionContext,
        val completed: CompletableDeferred<Unit>) : RuntimeCommand
    data object StartTvAuthentication : RuntimeCommand
    data object StartAuthentication : RuntimeCommand
    data object ReplaceAuthentication : RuntimeCommand
    data class AuthenticationSucceeded(
        val authGeneration: Long,
        val session: StoredTwitchSession,
        val browserLease: Long? = null,
        val helperRenewal: Boolean = false,
    ) : RuntimeCommand
    data class StartMining(
        val persistIntent: Boolean = false,
    ) : RuntimeCommand
    data class StopMining(
        val persistIntent: Boolean = false,
        val awaitCompletion: Boolean = false,
        val completed: CompletableDeferred<Unit>? = null,
        val shutdown: Boolean = false,
    ) : RuntimeCommand
    data object RefreshInventory : RuntimeCommand
    data class ResetSession(
        val completed: CompletableDeferred<Unit>? = null,
    ) : RuntimeCommand
    data class ExpireSession(
        val expectedSessionGeneration: Long,
        val message: String?,
    ) : RuntimeCommand
}

private val RuntimeCommand.label: String
    get() = when (this) {
        is RuntimeCommand.Ownership -> "check account ownership"
        is RuntimeCommand.CancelLogin -> "cancel login"
        is RuntimeCommand.RetryRestore -> "check saved session"
        is RuntimeCommand.ProofRejected -> "renew rejected proof"
        is RuntimeCommand.LoginFailed -> "restore saved login"
        is RuntimeCommand.BrowserRenewed -> "renew browser session"
        is RuntimeCommand.BrowserRenewalUpdate -> "update browser renewal status"
        RuntimeCommand.StartBrowserAuthentication -> "start browser login"
        is RuntimeCommand.StartManagedBrowserAuthentication -> "start dashboard login"
        is RuntimeCommand.EndBrowserLogin -> "close dashboard login"
        is RuntimeCommand.SubmitBrowserSession -> "verify browser login"
        is RuntimeCommand.TwitchEventHint -> "refresh Twitch event evidence"
        RuntimeCommand.StartTvAuthentication -> "start experimental TV authentication"
        RuntimeCommand.StartAuthentication -> "start authentication"
        RuntimeCommand.ReplaceAuthentication -> "replace authentication"
        is RuntimeCommand.AuthenticationSucceeded -> "complete authentication"
        is RuntimeCommand.StartMining -> "start mining"
        is RuntimeCommand.StopMining -> "stop mining"
        RuntimeCommand.RefreshInventory -> "refresh inventory"
        is RuntimeCommand.ResetSession -> "reset session"
        is RuntimeCommand.ExpireSession -> "expire session"
    }

private val RuntimeCommand.coalescingKey: String?
    get() = when (this) {
        is RuntimeCommand.Ownership, is RuntimeCommand.CancelLogin, is RuntimeCommand.RetryRestore, is RuntimeCommand.ProofRejected, is RuntimeCommand.LoginFailed -> null
        is RuntimeCommand.BrowserRenewed -> null
        is RuntimeCommand.BrowserRenewalUpdate -> null
        RuntimeCommand.StartBrowserAuthentication -> "start-browser-login"
        is RuntimeCommand.StartManagedBrowserAuthentication -> null
        is RuntimeCommand.EndBrowserLogin -> null
        is RuntimeCommand.SubmitBrowserSession -> null
        is RuntimeCommand.TwitchEventHint -> "twitch-event-hint"
        RuntimeCommand.StartTvAuthentication -> "start-tv-authentication"
        RuntimeCommand.StartAuthentication -> "start-authentication"
        RuntimeCommand.ReplaceAuthentication -> "replace-authentication"
        is RuntimeCommand.StartMining, is RuntimeCommand.StopMining -> null
        RuntimeCommand.RefreshInventory -> "refresh-inventory"
        is RuntimeCommand.ResetSession -> if (completed == null) "reset-session" else null
        is RuntimeCommand.ExpireSession -> "expire-session:$expectedSessionGeneration"
        is RuntimeCommand.AuthenticationSucceeded -> null
    }

private fun RuntimeCommand.completeExceptionally(error: Throwable) {
    when (this) {
        is RuntimeCommand.BrowserRenewed -> completed.completeExceptionally(error)
        is RuntimeCommand.StartManagedBrowserAuthentication -> completed.completeExceptionally(error)
        is RuntimeCommand.EndBrowserLogin -> completed?.completeExceptionally(error)
        is RuntimeCommand.SubmitBrowserSession -> completed.completeExceptionally(error)
        is RuntimeCommand.StopMining -> completed?.completeExceptionally(error)
        is RuntimeCommand.ResetSession -> completed?.completeExceptionally(error)
        else -> Unit
    }
}

private enum class RuntimeWakeup {
    Settings,
    ChannelControl,
    InventoryRefresh,
    HigherPriority,
    Timeout,
}

private sealed class CampaignWorkSelection {
    data class Selected(val work: SelectedCampaignWork) : CampaignWorkSelection()

    data class Idle(private val decision: CampaignCandidateDecision.Idle) : CampaignWorkSelection() {
        val task: String
            get() = decision.task
        val detail: String
            get() = decision.detail
        val activityTitle: String
            get() = decision.activityTitle

        fun retryDelayMillis(settings: AppSettings): Long = decision.retryDelayMillis(settings)
    }
}

private data class SelectedCampaignWork(
    val campaign: Campaign,
    val channel: Channel,
    val channels: List<Channel>,
    val mode: CampaignSelectionMode,
)

private data class CompatibleChannelSearch(
    val channels: List<Channel>,
    val task: String,
    val detail: String,
)

private data class ChannelControlRequest(
    val id: Long = 0L,
    val selectedChannelId: Long? = null,
)

private data class ChannelStatusApplication(
    val currentChannel: Channel,
    val channels: List<Channel>,
    val reselect: Boolean = false,
)

private data class CampaignLoadResult(
    val campaigns: List<Campaign>,
    val settings: AppSettings,
    val failure: String? = null,
    val retryAfter: Long? = null,
    val warning: String? = null,
)

private data class CampaignProgressRefresh(
    val campaigns: List<Campaign>,
    val campaign: Campaign,
    val reportedDropId: String? = null,
    val reportedMinutes: Int? = null,
    val observation: ProgressObservation,
) {
    fun unknownDropRefreshDetail(channel: Channel): String {
        val dropLabel = reportedDropId
            ?.takeIf(String::isNotBlank)
            ?.take(80)
            ?.let { "drop $it" }
            ?: "an unrecognized drop"
        val minuteLabel = reportedMinutes?.coerceAtLeast(0)?.let { " at ${it}m" }.orEmpty()
        return "Twitch reported $dropLabel$minuteLabel on ${channel.name}; " +
            "refreshing inventory now while retaining the current watch."
    }
}

private data class ClaimApplication(
    val campaign: Campaign,
    val result: RuntimeClaimResult,
)

internal sealed interface ProgressObservation {
    val isConfirmed: Boolean

    data object Confirmed : ProgressObservation {
        override val isConfirmed: Boolean = true
    }

    data object NoActiveDrop : ProgressObservation {
        override val isConfirmed: Boolean = false
    }

    data object UnexpectedDrop : ProgressObservation {
        override val isConfirmed: Boolean = false
    }

    data object OtherChannel : ProgressObservation {
        override val isConfirmed: Boolean = false
    }

    data class Unavailable(val message: String, val malformed: Boolean = false) : ProgressObservation {
        override val isConfirmed: Boolean = false
    }
}

private sealed interface WatchAttemptResult {
    data object Superseded : WatchAttemptResult
    data object Accepted : WatchAttemptResult
    data object Rejected : WatchAttemptResult
    data class Failed(val message: String) : WatchAttemptResult
}

private class ChannelDiscoveryUnavailableException(
    message: String,
    cause: Throwable,
) : IllegalStateException(message, cause)

internal object EligibleChannelSelector {
    fun select(channels: List<Channel>, skippedChannelIds: Set<Long>, eligibleCampaigns: List<Campaign> = emptyList()): Channel? =
        candidates(channels, skippedChannelIds, eligibleCampaigns).firstOrNull()

    fun candidates(channels: List<Channel>, skippedChannelIds: Set<Long>, eligibleCampaigns: List<Campaign> = emptyList()): List<Channel> {
        val ranked = channels
            .asSequence()
            .filter { channel ->
                channel.online &&
                    channel.dropsEnabled &&
                    channel.id > 0L &&
                    !channel.broadcastId.isNullOrBlank() &&
                    channel.id !in skippedChannelIds
            }
            .sortedWith(
                compareByDescending<Channel> { it.aclBased }
                    .thenByDescending { it.viewers ?: -1 }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name },
            )
            .toList()
        if (eligibleCampaigns.isEmpty()) return ranked

        // All watchable drops of a campaign share its channel rules. Only exchange positions
        // within an identical set, so a follow cannot displace streamer-specific work.
        val positions = ranked.indices.groupBy { index ->
            val channel = ranked[index]
            channel.aclBased to eligibleCampaigns.filter { it.includesStream(channel) }.map { it.id }
        }
        val result = ranked.toMutableList()
        for ((group, indices) in positions) {
            if (group.second.isEmpty() || indices.size < 2) continue
            val preferred = indices.map(ranked::get).sortedByDescending { it.followed }
            indices.forEachIndexed { order, index -> result[index] = preferred[order] }
        }
        return result
    }
}

internal object ChannelPickerSelection {
    fun findCompatibleChannel(
        channels: List<Channel>,
        channelId: Long,
    ): Channel? = EligibleChannelSelector.candidates(
        channels = channels,
        skippedChannelIds = emptySet(),
    ).firstOrNull { channel -> channel.id == channelId }
}

internal object RuntimeRetryBackoff {
    private val MaxDelay: Duration = Duration.ofMinutes(5)

    fun delayFor(consecutiveFailures: Int): Duration {
        val exponent = (consecutiveFailures.coerceAtLeast(1) - 1).coerceAtMost(5)
        val seconds = 15L shl exponent
        return Duration.ofSeconds(seconds).coerceAtMost(MaxDelay)
    }
}

private val Campaign.isLocallyComplete: Boolean
    get() = !stale && accountStateUsable && drops.filter { !it.stale && it.eligibleByFilter }.let { fresh ->
        fresh.isNotEmpty() && fresh.all { it.isClaimed || it.hasCompletedProgress }
    }

private fun Campaign.progressPriorityRank(now: Instant): Int = when {
    hasClaimedDropProgress -> 0
    hasViewingProgress(now) -> 1
    else -> 2
}

private fun List<Campaign>.ranked(settings: AppSettings, now: Instant): List<Campaign> {
    if (!settings.deadlineAware) return sortedWith(campaignProgressComparator(now))
    val timing = associate { it.id to it.timing(now) }
    return sortedWith(compareBy<Campaign> { timing.getValue(it.id).rank }
        .thenBy { timing.getValue(it.id).marginSeconds ?: Long.MAX_VALUE }
        .thenBy { it.progressPriorityRank(now) }
        .thenBy { timing.getValue(it.id).minutes ?: Long.MAX_VALUE })
}

private fun campaignProgressComparator(now: Instant) =
    compareBy<Campaign> { it.progressPriorityRank(now) }.thenBy { campaign ->
        val eligible = campaign.drops.filter { !it.stale && it.eligibleByFilter && !it.isClaimed }
        if (eligible.any { !it.progressKnown && !it.canClaim }) Long.MAX_VALUE
        else eligible.sumOf { if (it.canClaim) 0L else it.remainingMinutes.toLong() }
    }

private val Campaign.unlinkedProbeMinutes: Int
    get() = drops.filter { !it.stale && it.eligibleByFilter && it.progressKnown }.sumOf { it.currentMinutes.coerceAtLeast(0) }

private fun List<Campaign>.withoutExcludedCampaigns(settings: AppSettings, now: Instant = Instant.now()): List<Campaign> =
    filterNot { settings.isCampaignExcluded(it) }.map { it.withRewardEligibility(settings, now) }

private fun List<Campaign>.normalizedCampaignIds(): Set<String> =
    map { it.id.trim().lowercase() }
        .filter { it.isNotBlank() }
        .toSet()

private fun List<Campaign>.selectionLabel(limit: Int): String {
    val labels = take(limit).map { campaign ->
        "${campaign.gameName}: ${campaign.name.ifBlank { "Unnamed campaign" }}"
    }
    val suffix = if (size > limit) ", +${size - limit} more" else ""
    return labels.joinToString() + suffix
}

private fun Campaign.updateDrop(
    dropId: String,
    transform: (CampaignDrop) -> CampaignDrop,
): Campaign {
    val updatedDrops = drops.map { drop -> if (drop.id == dropId) transform(drop) else drop }
    return copy(
        drops = updatedDrops,
        claimedDrops = updatedDrops.count { it.isClaimed },
        totalDrops = updatedDrops.size,
    )
}

private fun List<Campaign>.replaceCampaign(campaign: Campaign): List<Campaign> =
    map { existing -> if (existing.id == campaign.id) campaign else existing }

private fun mergePartialInventory(
    previous: List<Campaign>,
    partial: List<Campaign>,
): List<Campaign> {
    val previousById = previous.associateBy(Campaign::id)
    val merged = partial.map { campaign ->
        val known = previousById[campaign.id]
        if (known == null) {
            campaign
        } else {
            val partialDropIds = campaign.drops.mapTo(mutableSetOf(), CampaignDrop::id)
            val mergedDrops = campaign.drops + known.drops.filterNot { drop -> drop.id in partialDropIds }.take(500).map { it.asStale() }
            campaign.copy(
                drops = mergedDrops.inEarningOrder(),
                claimedDrops = mergedDrops.count(CampaignDrop::isClaimed),
                totalDrops = mergedDrops.size,
            )
        }
    }.toMutableList()
    val loadedIds = partial.mapTo(mutableSetOf(), Campaign::id)
    merged += previous.filterNot { it.id in loadedIds }.take(500).map { it.asStale() }
    return merged
}

private fun List<Channel>.markWatching(channelId: Long): List<Channel> =
    map { channel -> channel.copy(watching = channel.id == channelId) }

private fun List<Campaign>.progressSummary(): String {
    if (isEmpty()) {
        return "No campaign data"
    }
    val instant = Instant.now()
    val active = count { it.isActiveAt(instant) }
    val claimed = sumOf { it.claimedDrops }
    val total = sumOf { it.totalDrops }
    val percent = if (total > 0) ((claimed.toFloat() / total) * 100).toInt() else 0
    return "$active active campaigns, $claimed/$total drops claimed ($percent%)"
}

private fun RuntimeClaimResult.failureTitle(): String =
    when (outcome) {
        RuntimeClaimOutcome.MissingIdentifier -> "Drop claim missing required ID"
        RuntimeClaimOutcome.NotClaimable -> "No claimable drops"
        RuntimeClaimOutcome.InvalidToken -> "Drop claim needs login renewal"
        RuntimeClaimOutcome.NetworkFailure -> "Drop claim network failure"
        RuntimeClaimOutcome.UnexpectedResponse -> "Drop claim response unexpected"
        RuntimeClaimOutcome.WaitingForLink -> "Waiting for game account link"
        RuntimeClaimOutcome.TerminalRejection -> "Drop claim eligibility rejected"
        RuntimeClaimOutcome.Suppressed -> "Drop claim retry delayed"
        RuntimeClaimOutcome.Failed -> "Drop claim failed"
        RuntimeClaimOutcome.Claimed,
        RuntimeClaimOutcome.AlreadyClaimed -> "Drop claimed"
    }

private fun RuntimeClaimResult.statusTask(drop: CampaignDrop): String =
    when (outcome) {
        RuntimeClaimOutcome.Claimed -> "Claimed ${drop.name}"
        RuntimeClaimOutcome.AlreadyClaimed -> "${drop.name} was already claimed"
        RuntimeClaimOutcome.Suppressed -> "Claim retry delayed for ${drop.name}"
        RuntimeClaimOutcome.MissingIdentifier -> "Cannot claim ${drop.name}"
        RuntimeClaimOutcome.NotClaimable -> "No claimable drops"
        RuntimeClaimOutcome.InvalidToken -> "Twitch session needs renewal"
        RuntimeClaimOutcome.NetworkFailure -> "Claim network failure for ${drop.name}"
        RuntimeClaimOutcome.UnexpectedResponse -> "Unexpected claim response for ${drop.name}"
        RuntimeClaimOutcome.WaitingForLink -> "Waiting for game account link"
        RuntimeClaimOutcome.TerminalRejection -> "Twitch rejected eligibility for ${drop.name}"
        RuntimeClaimOutcome.Failed -> "Claim failed for ${drop.name}"
    }

private suspend inline fun <T> runCatchingCancellable(
    crossinline block: suspend () -> T,
): Result<T> =
    try {
        Result.success(block())
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        Result.failure(error)
    }

// Unclassified transport errors may contain endpoints or local paths.
private fun Throwable.safeFailure(fallback: String): String = when (this) {
    is TwitchApiException, is DeviceAuthorizationException -> message ?: fallback
    else -> fallback
}

private fun Throwable.throwIfInvalidToken() {
    if (this is TwitchApiException && type == TwitchApiErrorType.InvalidToken) {
        throw this
    }
}
