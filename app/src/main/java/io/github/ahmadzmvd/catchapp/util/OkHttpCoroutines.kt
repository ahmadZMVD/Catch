package io.github.ahmadzmvd.catchapp.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Cancellation-aware OkHttp coroutine bridge.
 * Immediately invokes `Call.cancel()` when the calling coroutine is cancelled and closes
 * any late-arriving [Response] if the continuation is no longer active.
 */
suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation {
        try {
            cancel()
        } catch (_: Throwable) {
            // Ignore cancellation race
        }
    }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) {
                continuation.resumeWithException(e)
            }
        }

        override fun onResponse(call: Call, response: Response) {
            if (!continuation.isActive) {
                response.close()
                return
            }
            continuation.resume(response) { _, value, _ ->
                value.close()
            }
        }
    })
}

/**
 * Executes an OkHttp [request] on [Dispatchers.IO] with full cooperative cancellation both
 * while waiting for headers and while reading the streaming [Response] body.
 */
suspend fun <T> OkHttpClient.executeCancellable(
    request: Request,
    block: suspend (Response) -> T
): T = withContext(Dispatchers.IO) {
    val call = newCall(request)
    val cancelHandle = coroutineContext.job.invokeOnCompletion { cause ->
        if (cause is CancellationException) {
            try {
                call.cancel()
            } catch (_: Throwable) {
                // Ignore cancellation race
            }
        }
    }
    try {
        val response = call.awaitResponse()
        response.use { resp ->
            block(resp)
        }
    } finally {
        cancelHandle.dispose()
    }
}
