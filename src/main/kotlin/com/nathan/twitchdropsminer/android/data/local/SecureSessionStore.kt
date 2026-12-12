package com.nathan.twitchdropsminer.android.data.local

import app.twitchdockdrops.storage.AtomicFiles
import com.nathan.twitchdropsminer.android.data.model.StoredTwitchSession
import com.nathan.twitchdropsminer.android.data.model.BrowserSessionContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.AEADBadTagException
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Only the accepted session may be used for mining. A rotating TV grant is never replayable. */
internal class SessionRecord(
    val accepted: StoredTwitchSession,
    val rotating: Boolean = false,
    val candidate: StoredTwitchSession? = null,
    val retryAt: Instant? = null,
)

class SecureSessionStore(
    internal val dataDirectory: Path,
    configuredKey: String? = null,
    private val clock: () -> Instant = Instant::now,
) {
    private val sessionFile = dataDirectory.resolve("session.enc")
    private val discordFile = dataDirectory.resolve("discord-webhook.enc")
    private val keyFile = dataDirectory.resolve("session.key")
    private val secureRandom = SecureRandom()
    private val configuredKeyProvided = configuredKey != null
    private val key: ByteArray = configuredKey?.let(::decodeConfiguredKey) ?: loadOrCreateKey()

    @Volatile
    var loadStatus: PersistenceStatus = PersistenceStatus(PersistenceFileState.Absent)
        private set

    @Synchronized
    fun saveTwitchSession(session: StoredTwitchSession) {
        writeRecord(SessionRecord(session))
    }

    @Synchronized
    internal fun checkpointTv(record: SessionRecord) {
        val current = checkNotNull(readRecord())
        check(current.accepted == record.accepted && record.accepted.browserContext == null &&
            record.accepted.clientId == com.nathan.twitchdropsminer.android.data.twitch.TwitchTvClientId &&
            record.accepted.refreshToken != null && current.candidate == null)
        // An exchange must be durably marked before sending, including after a safe deferral.
        check(if (current.rotating) record.candidate != null || record.retryAt != null
            else record.rotating && record.candidate == null)
        record.candidate?.let {
            check(it.userId == record.accepted.userId && it.clientId == record.accepted.clientId &&
                it.deviceId == record.accepted.deviceId && it.browserContext == null && !it.refreshToken.isNullOrBlank())
        }
        writeRecord(record)
    }

    private fun writeRecord(record: SessionRecord) {
        val session = record.accepted
        val plainText = buildJsonObject {
            if (record.rotating) put("tvExchangePending", true)
            record.retryAt?.let { put("tvRetryAt", it.toString()) }
            record.candidate?.let { next ->
                put("tvCandidate", buildJsonObject {
                    put("accessToken", next.accessToken)
                    put("refreshToken", requireNotNull(next.refreshToken))
                    put("savedAt", next.savedAt.toString())
                    next.tokenExpiresAt?.let { put("tokenExpiresAt", it.toString()) }
                })
            }
            put("accessToken", session.accessToken)
            session.clientId?.let { put("clientId", it) }
            session.refreshToken?.let { put("refreshToken", it) }
            session.tokenExpiresAt?.let { put("tokenExpiresAt", it.toString()) }
            put("userId", session.userId)
            put("deviceId", session.deviceId)
            put("savedAt", session.savedAt.toString())
            session.renewedAt?.let { put("renewedAt", it.toString()) }
            session.username?.let { put("username", it) }
            session.browserContext?.let { put("browserContext", it.toJson()) }
        }.toString().toByteArray(Charsets.UTF_8)
        writeEncrypted(sessionFile, plainText)
        loadStatus = PersistenceStatus(PersistenceFileState.Loaded)
    }

    @Synchronized
    internal fun readDiscordWebhook(): String? {
        if (Files.notExists(discordFile)) return null
        require(Files.size(discordFile) <= 1024)
        return readEncrypted(discordFile, "discord-webhook-v1").toString(Charsets.UTF_8)
    }

    @Synchronized
    internal fun saveDiscordWebhook(url: String?) {
        if (url == null) Files.deleteIfExists(discordFile)
        else writeEncrypted(discordFile, url.toByteArray(Charsets.UTF_8), "discord-webhook-v1")
    }

    private fun writeEncrypted(file: Path, plainText: ByteArray, purpose: String? = null) {
        val initializationVector = ByteArray(12).also(secureRandom::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, initializationVector),
        )
        purpose?.let { cipher.updateAAD(it.toByteArray(Charsets.UTF_8)) }
        val encrypted = cipher.doFinal(plainText)
        val envelope = byteArrayOf(1) + initializationVector + encrypted
        if (file == sessionFile) require(4L * ((envelope.size + 2) / 3) <= MaxSessionEnvelopeBytes)
        AtomicFiles.writeString(
            file,
            Base64.getEncoder().encodeToString(envelope),
            ownerOnly = true,
        )
    }

    private fun readEncrypted(file: Path, purpose: String? = null): ByteArray {
        val envelope = Base64.getDecoder().decode(Files.readString(file).trim())
        require(envelope.size > 29 && envelope[0] == 1.toByte()) { "Unsupported encrypted envelope." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, envelope, 1, 12))
        purpose?.let { cipher.updateAAD(it.toByteArray(Charsets.UTF_8)) }
        return cipher.doFinal(envelope, 13, envelope.size - 13)
    }

    fun twitchSession(): StoredTwitchSession? = readRecord()?.accepted

    @Synchronized
    internal fun readRecord(): SessionRecord? {
        if (Files.notExists(sessionFile)) return null
        return try {
            require(Files.size(sessionFile) <= MaxSessionEnvelopeBytes) {
                "Encrypted session exceeds the safe size limit."
            }
            val root = Json.parseToJsonElement(readEncrypted(sessionFile).toString(Charsets.UTF_8)) as JsonObject
            val accepted = StoredTwitchSession(
                accessToken = root.requiredString("accessToken"),
                clientId = root["clientId"]?.jsonPrimitive?.contentOrNull,
                refreshToken = root["refreshToken"]?.jsonPrimitive?.contentOrNull,
                tokenExpiresAt = root["tokenExpiresAt"]?.jsonPrimitive?.contentOrNull?.let(Instant::parse),
                userId = root.requiredString("userId"),
                deviceId = root.requiredString("deviceId"),
                savedAt = Instant.parse(root.requiredString("savedAt")),
                browserContext = root["browserContext"]?.let { BrowserSessionContext.parse(it as JsonObject, clock()) },
                renewedAt = root["renewedAt"]?.jsonPrimitive?.contentOrNull?.let(Instant::parse),
                username = root["username"]?.jsonPrimitive?.contentOrNull,
            )
            val rotating = root["tvExchangePending"]?.let { require(it == kotlinx.serialization.json.JsonPrimitive(true)); true } ?: false
            val candidate = root["tvCandidate"]?.let { value ->
                require(rotating && accepted.refreshToken != null)
                val next = value as JsonObject
                accepted.copy(accessToken = next.requiredString("accessToken"), refreshToken = next.requiredString("refreshToken"),
                    savedAt = Instant.parse(next.requiredString("savedAt")),
                    tokenExpiresAt = next["tokenExpiresAt"]?.jsonPrimitive?.contentOrNull?.let(Instant::parse))
            }
            val retry = root["tvRetryAt"]?.jsonPrimitive?.contentOrNull?.let(Instant::parse)
            loadStatus = PersistenceStatus(PersistenceFileState.Loaded)
            SessionRecord(accepted, rotating, candidate, retry)
        } catch (_: com.nathan.twitchdropsminer.android.data.model.SessionClockSkew) {
            loadStatus = PersistenceStatus(PersistenceFileState.ClockSkew,
                "Saved browser time is ahead of this server. Synchronize the host clock. The encrypted session is preserved and will be checked again.")
            null
        } catch (error: AEADBadTagException) {
            if (configuredKeyProvided) {
                loadStatus = PersistenceStatus(
                    PersistenceFileState.KeyMismatched,
                    "The configured session key does not match the encrypted Twitch session; restore the correct key or reset the session.",
                )
            } else {
                val quarantined = quarantineCorruptSession()
                loadStatus = PersistenceStatus(
                    PersistenceFileState.Corrupt,
                    if (quarantined) {
                        "The encrypted Twitch session failed authentication and was quarantined; reconnect Twitch."
                    } else {
                        "The encrypted Twitch session failed authentication and was preserved; correct data-directory permissions or reset the session."
                    },
                )
            }
            null
        } catch (error: java.io.IOException) {
            loadStatus = PersistenceStatus(
                PersistenceFileState.Unreadable,
                "The encrypted Twitch session is unreadable; correct data-directory permissions.",
            )
            null
        } catch (error: SecurityException) {
            loadStatus = PersistenceStatus(
                PersistenceFileState.Unreadable,
                "The encrypted Twitch session is unreadable; correct data-directory permissions.",
            )
            null
        } catch (_: Throwable) {
            val quarantined = quarantineCorruptSession()
            loadStatus = PersistenceStatus(
                PersistenceFileState.Corrupt,
                if (quarantined) {
                    "The encrypted Twitch session is corrupt and was quarantined; reconnect Twitch."
                } else {
                    "The encrypted Twitch session is corrupt and was preserved; correct data-directory permissions or reset the session."
                },
            )
            null
        }
    }

    @Synchronized
    fun clear() {
        Files.deleteIfExists(sessionFile)
        loadStatus = PersistenceStatus(PersistenceFileState.Absent)
    }

    private fun loadOrCreateKey(): ByteArray {
        if (Files.exists(keyFile)) {
            return try {
                require(Files.size(keyFile) <= MaxKeyFileBytes) { "Stored session key is corrupt." }
                decodeConfiguredKey(Files.readString(keyFile).trim()).also {
                    AtomicFiles.restrictToOwner(keyFile)
                }
            } catch (error: java.nio.file.AccessDeniedException) {
                throw IllegalStateException(
                    "Stored session key is unreadable; correct data-directory permissions.",
                    error,
                )
            } catch (error: Throwable) {
                throw IllegalStateException(
                    "Stored session key is corrupt; restore the key or remove the encrypted session and key before reconnecting Twitch.",
                    error,
                )
            }
        }
        val generated = ByteArray(32).also(secureRandom::nextBytes)
        AtomicFiles.writeString(
            keyFile,
            Base64.getEncoder().encodeToString(generated),
            ownerOnly = true,
        )
        return generated
    }

    private fun quarantineCorruptSession(): Boolean = runCatching {
            val quarantine = sessionFile.resolveSibling("session.enc.corrupt-${Instant.now().toEpochMilli()}")
            Files.move(sessionFile, quarantine, StandardCopyOption.ATOMIC_MOVE)
            AtomicFiles.restrictToOwner(quarantine)
            true
        }.getOrElse { false }

    private fun decodeConfiguredKey(value: String): ByteArray {
        val decoded = runCatching { Base64.getDecoder().decode(value) }
            .getOrElse { throw IllegalArgumentException("TWITCH_DROPS_SESSION_KEY must be valid base64.") }
        require(decoded.size == 32) {
            "TWITCH_DROPS_SESSION_KEY must decode to exactly 32 bytes."
        }
        return decoded
    }
}

private const val MaxSessionEnvelopeBytes = 64L * 1_024L
private const val MaxKeyFileBytes = 1_024L

private fun JsonObject.requiredString(key: String): String =
    this[key]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
        ?: throw IllegalArgumentException("Encrypted session is missing $key.")
