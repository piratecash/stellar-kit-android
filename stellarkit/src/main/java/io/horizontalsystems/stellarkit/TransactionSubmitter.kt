package io.horizontalsystems.stellarkit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.stellar.sdk.Transaction
import org.stellar.sdk.responses.TransactionResponse
import kotlin.time.Duration.Companion.seconds

/** A failed submit may still have delivered the transaction; reporting that as a failure invites a second payment. */
internal class TransactionSubmitter(private val horizonApi: HorizonApi) {
    suspend fun submit(transaction: Transaction): TransactionResponse {
        val attempts = BroadcastAttempts()
        return try {
            horizonApi.submitTransactionXdr(transaction.toEnvelopeXdrBase64(), attempts)
        } catch (error: Throwable) {
            currentCoroutineContext().ensureActive()
            if (attempts.count == 0) throw error
            resolve(transaction.hashHex(), error, isRefused = attempts.count == 1 && isRefusal(error))
        }
    }

    private fun isRefusal(error: Throwable) =
        HorizonRefusal.isPermanent(error) || HorizonRefusal.isBadSequence(error)

    private suspend fun resolve(txHash: String, error: Throwable, isRefused: Boolean): TransactionResponse {
        val recorded = if (isRefused) find(txHash) else awaitRecorded(txHash)
        return when {
            recorded == null -> throw if (isRefused) error else TransactionError.BroadcastUnconfirmed(txHash, error)
            recorded.successful -> recorded
            else -> throw error
        }
    }

    private suspend fun awaitRecorded(txHash: String): TransactionResponse? = withTimeoutOrNull(15.seconds) {
        var recorded = find(txHash)
        while (recorded == null) {
            delay(1.seconds)
            recorded = find(txHash)
        }
        recorded
    }

    private suspend fun find(txHash: String): TransactionResponse? {
        // A blocking HTTP call ignores cancellation, so it runs outside the caller's job and is left behind.
        val lookup = CoroutineScope(currentCoroutineContext().minusKey(Job)).async { horizonApi.transaction(txHash) }
        return try {
            withTimeoutOrNull(5.seconds) { lookup.await() }?.takeIf { it.hash == txHash && it.successful != null }
        } catch (_: Throwable) {
            currentCoroutineContext().ensureActive()
            null
        } finally {
            lookup.cancel()
        }
    }
}
