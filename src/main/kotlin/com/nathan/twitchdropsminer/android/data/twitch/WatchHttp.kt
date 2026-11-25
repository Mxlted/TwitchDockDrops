package com.nathan.twitchdropsminer.android.data.twitch

import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response

/** These services advertise cooldowns as delta seconds. Bound the delay before converting to millis. */
internal fun Response.retryAfterSeconds(): Long? = header("Retry-After")?.toLongOrNull()
    ?.takeIf { it >= 0 }?.coerceAtMost(7 * 24 * 3600L)

/** Read and close on OkHttp's worker; cancellation closes even a blocked response body. */
internal suspend fun <T> Call.readCancellable(read: (Response) -> T): T =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching { response.use(read) }
                result.fold(continuation::resume, continuation::resumeWithException)
            }
        })
    }
