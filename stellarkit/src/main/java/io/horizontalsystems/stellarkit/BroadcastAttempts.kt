package io.horizontalsystems.stellarkit

import okhttp3.Interceptor
import okhttp3.Response

/**
 * Counts the POSTs of one transaction after which Horizon may hold it. Must be a network interceptor:
 * only there OkHttp's own resends are visible, and a failed connection is not counted.
 */
internal class BroadcastAttempts : Interceptor {
    var count = 0
        private set

    override fun intercept(chain: Interceptor.Chain): Response {
        count++
        val response = chain.proceed(chain.request())
        if (response.code == 429) count--
        return response
    }
}
