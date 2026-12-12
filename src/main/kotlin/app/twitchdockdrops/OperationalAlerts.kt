package app.twitchdockdrops

import com.nathan.twitchdropsminer.android.data.model.LoginState
import com.nathan.twitchdropsminer.android.data.model.RuntimePhase
import com.nathan.twitchdropsminer.android.data.model.RuntimeSnapshot
import java.time.Duration
import java.time.Instant

internal enum class OperationalAlert(val title: String, val text: String) {
    Login("Twitch sign-in needed", "Automatic renewal needs attention. Open Settings and reconnect Twitch."),
    Connected("Twitch access restored", "Session verification succeeded. The saved mining choice still applies."),
    Interrupted("Mining interrupted", "Mining has been requested for 30 minutes without a usable watch. Check campaigns and activity."),
    Watching("Mining resumed", "The miner is watching a channel again."),
}

/** One incident at a time. Only record alerts admitted to the delivery queue. */
internal class OperationalAlerts {
    private var authIncident = false
    private var miningIncident = false
    private var idleSince: Instant? = null
    private val sent = mutableMapOf<OperationalAlert, Instant>()

    fun observe(snapshot: RuntimeSnapshot, time: Instant, send: (OperationalAlert) -> Boolean) {
        fun notify(event: OperationalAlert): Boolean {
            val last = sent[event]
            if (last != null && time >= last && time < last.plusSeconds(3600)) return false
            if (!send(event)) return false
            sent[event] = time
            return true
        }
        val account = snapshot.account
        // A known ownership conflict is neither a watch incident nor proof of recovery.
        if (snapshot.health.identityMismatch) {
            idleSince = null
            return
        }
        if (account.state == LoginState.LoggedOut) {
            authIncident = false
            miningIncident = false
            idleSince = null
            return
        }
        val needsLogin = account.state == LoginState.Expired || account.reconnectRequired ||
            account.browserRenewalNotice?.reconnect == true
        if (needsLogin) {
            if (!authIncident) authIncident = notify(OperationalAlert.Login)
            idleSince = null
            return
        }
        if (snapshot.loginAttempt != null) return
        if (authIncident && account.isAuthenticated && !account.browserProofExpired &&
            snapshot.health.validatedAt != null && snapshot.health.validationIssue == null) {
            if (notify(OperationalAlert.Connected)) authIncident = false
        }
        if (!snapshot.miningRequested) {
            idleSince = null
            miningIncident = false
            return
        }
        val watching = account.isAuthenticated && !account.browserProofExpired && snapshot.miningActive &&
            snapshot.currentChannel != null && snapshot.phase == RuntimePhase.Watching && snapshot.progressStatus == "confirmed"
        if (watching) {
            idleSince = null
            if (miningIncident && notify(OperationalAlert.Watching)) miningIncident = false
        } else {
            val since = idleSince
            if (since == null || since > time) idleSince = time
            else if (!miningIncident && !authIncident && Duration.between(since, time).toMinutes() >= 30)
                miningIncident = notify(OperationalAlert.Interrupted)
        }
    }
}
