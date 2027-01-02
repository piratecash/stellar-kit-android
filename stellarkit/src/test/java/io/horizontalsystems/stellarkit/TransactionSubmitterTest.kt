package io.horizontalsystems.stellarkit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.stellar.sdk.Server
import org.stellar.sdk.exception.BadRequestException
import org.stellar.sdk.exception.ConnectionErrorException
import org.stellar.sdk.exception.RequestTimeoutException
import org.stellar.sdk.exception.TooManyRequestsException
import org.stellar.sdk.responses.TransactionResponse

/** Submits go to a real local server, so the POSTs are counted by OkHttp itself; lookups run on virtual time. */
@OptIn(ExperimentalCoroutinesApi::class)
class TransactionSubmitterTest {
    private val horizon = MockWebServer()
    private val transaction = RawTransactionTestData.signedPayment()
    private val txHash = transaction.hashHex()
    private val recorded = RawTransactionTestData.response(txHash)

    private lateinit var httpApi: HorizonApi
    private lateinit var horizonApi: FakeLookup
    private lateinit var submitter: TransactionSubmitter

    @Before
    fun setUp() {
        horizon.start()
        val url = horizon.url("/").toString()
        httpApi = StellarHorizonApi(Server(url), url)
        horizonApi = FakeLookup(httpApi)
        submitter = TransactionSubmitter(horizonApi)
    }

    @After
    fun tearDown() {
        horizon.shutdown()
    }

    @Test
    fun submit_accepted_returnsAnswerWithoutLookup() = runTest {
        horizon.enqueue(MockResponse().setBody(transactionJson(successful = true)))

        assertEquals(txHash, submitter.submit(transaction).hash)
        assertEquals(emptyList<String>(), horizonApi.lookups)
    }

    @Test
    fun submit_noConnection_throwsOriginalErrorWithoutLookup() = runTest {
        horizon.shutdown()

        assertTrue(submitError() is ConnectionErrorException)
        assertEquals(emptyList<String>(), horizonApi.lookups)
    }

    @Test
    fun submit_rateLimited_throwsOriginalErrorWithoutLookup() = runTest {
        horizon.enqueue(MockResponse().setResponseCode(429))

        assertTrue(submitError() is TooManyRequestsException)
        assertEquals(emptyList<String>(), horizonApi.lookups)
    }

    @Test
    fun submit_refusedNotRecorded_throwsRefusalAfterOneLookup() = runTest {
        horizon.enqueue(refusal("tx_failed", "op_underfunded"))

        val error = submitError() as BadRequestException

        assertEquals(listOf("op_underfunded"), error.problem?.extras?.resultCodes?.operationsResultCodes)
        assertEquals(listOf(txHash), horizonApi.lookups)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun submit_badSequenceNotRecorded_throwsRefusalAfterOneLookup() = runTest {
        horizon.enqueue(refusal("tx_bad_seq"))

        assertTrue(submitError() is BadRequestException)
        assertEquals(listOf(txHash), horizonApi.lookups)
    }

    @Test
    fun submit_refusedButRecorded_returnsRecorded() = runTest {
        horizon.enqueue(refusal("tx_bad_seq"))
        horizonApi.onLookup = { recorded }

        assertSame(recorded, submitter.submit(transaction))
    }

    @Test
    fun submit_refusedLookupHangs_throwsRefusalInTime() = runTest {
        horizon.enqueue(refusal("tx_insufficient_balance"))
        horizonApi.onLookup = { hangIgnoringCancellation() }

        assertTrue(submitError() is BadRequestException)
        assertEquals(5_000L, testScheduler.currentTime)
    }

    @Test
    fun submit_answerLostRecordedLater_returnsRecorded() = runTest {
        horizon.enqueue(LOST_ANSWER)
        horizonApi.onLookup = { if (horizonApi.lookups.size < 3) throw notFound() else recorded }

        assertSame(recorded, submitter.submit(transaction))
        assertEquals(2_000L, testScheduler.currentTime)
    }

    @Test
    fun submit_answerLostNotRecorded_throwsUnconfirmedAfterLookupWindow() = runTest {
        horizon.enqueue(LOST_ANSWER)

        val error = submitError() as TransactionError.BroadcastUnconfirmed

        assertEquals(txHash, error.txHash)
        assertTrue(error.cause is ConnectionErrorException)
        assertEquals(1, horizon.requestCount)
        assertEquals(15_000L, testScheduler.currentTime)
    }

    @Test
    fun submit_answerLostLookupHangs_throwsUnconfirmedInTime() = runTest {
        horizon.enqueue(LOST_ANSWER)
        horizonApi.onLookup = { hangIgnoringCancellation() }

        assertTrue(submitError() is TransactionError.BroadcastUnconfirmed)
        assertEquals(15_000L, testScheduler.currentTime)
    }

    @Test
    fun submit_gatewayTimeoutNotRecorded_throwsUnconfirmed() = runTest {
        horizon.enqueue(MockResponse().setResponseCode(504))

        val error = submitError() as TransactionError.BroadcastUnconfirmed

        assertTrue(error.cause is RequestTimeoutException)
    }

    @Test
    fun submit_unlistedRefusalNotRecorded_throwsUnconfirmed() = runTest {
        horizon.enqueue(refusal("tx_too_early"))

        assertTrue(submitError() is TransactionError.BroadcastUnconfirmed)
    }

    @Test
    fun submit_answerLostFirstLookupIncomplete_looksAgain() = runTest {
        horizon.enqueue(LOST_ANSWER)
        val incomplete = RawTransactionTestData.response(txHash = "")
        horizonApi.onLookup = { if (horizonApi.lookups.size == 1) incomplete else recorded }

        assertSame(recorded, submitter.submit(transaction))
    }

    @Test
    fun submit_acceptedWithEmptyBody_throwsUnconfirmed() = runTest {
        horizon.enqueue(MockResponse())

        assertTrue(submitError() is TransactionError.BroadcastUnconfirmed)
    }

    @Test
    fun submit_resentAfter503ThenRefused_throwsUnconfirmedWithRefusal() = runTest {
        horizon.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        horizon.enqueue(refusal("tx_bad_seq"))

        val error = submitError() as TransactionError.BroadcastUnconfirmed

        assertTrue(error.cause is BadRequestException)
        assertEquals(2, horizon.requestCount)
    }

    @Test
    fun submit_resentOverNewConnectionThenRefused_throwsUnconfirmed() = runTest {
        horizon.enqueue(MockResponse().setBody(transactionJson(successful = true)))
        horizon.enqueue(LOST_ANSWER)
        horizon.enqueue(refusal("tx_bad_seq"))
        submitter.submit(RawTransactionTestData.signedPayment())

        assertTrue(submitError() is TransactionError.BroadcastUnconfirmed)
        assertEquals(3, horizon.requestCount)
    }

    @Test
    fun submit_callerCancelledDuringLookup_rethrowsCancellation() = runTest {
        horizon.enqueue(LOST_ANSWER)
        val lookupStarted = CompletableDeferred<Unit>()
        horizonApi.onLookup = {
            lookupStarted.complete(Unit)
            hangIgnoringCancellation()
        }
        val error = CompletableDeferred<Throwable?>()
        val sending = async { error.complete(submitError()) }

        lookupStarted.await()
        sending.cancel()

        assertTrue(error.await() is CancellationException)
        assertEquals(0L, testScheduler.currentTime)
    }

    // Both lookups are answered at once, so nothing here waits in real time.
    @Test
    fun submit_answerLostHorizonHasSuccess_returnsHorizonRecord() = runBlocking {
        horizon.enqueue(LOST_ANSWER)
        horizon.enqueue(MockResponse().setBody(transactionJson(successful = true)))

        assertEquals(txHash, TransactionSubmitter(httpApi).submit(transaction).hash)
        assertEquals("/transactions", horizon.takeRequest().path)
        assertEquals("/transactions/$txHash", horizon.takeRequest().path)
    }

    @Test
    fun submit_answerLostHorizonHasFailed_throwsOriginalError() = runBlocking {
        horizon.enqueue(LOST_ANSWER)
        horizon.enqueue(MockResponse().setBody(transactionJson(successful = false)))

        assertTrue(submitError(TransactionSubmitter(httpApi)) is ConnectionErrorException)
        assertEquals(2, horizon.requestCount)
    }

    private suspend fun submitError(submitter: TransactionSubmitter = this.submitter): Throwable? = try {
        submitter.submit(transaction)
        null
    } catch (error: Throwable) {
        error
    }

    private suspend fun hangIgnoringCancellation(): Nothing = withContext(NonCancellable) { awaitCancellation() }

    private fun transactionJson(successful: Boolean) = """{"hash":"$txHash","successful":$successful}"""

    private fun refusal(transactionCode: String, vararg operationCodes: String): MockResponse {
        val operations = operationCodes.joinToString { "\"$it\"" }
        return MockResponse().setResponseCode(400).setBody(
            """{"status":400,"extras":{"result_codes":{"transaction":"$transactionCode","operations":[$operations]}}}"""
        )
    }

    private class FakeLookup(horizonApi: HorizonApi) : HorizonApi by horizonApi {
        val lookups = mutableListOf<String>()
        var onLookup: suspend () -> TransactionResponse = { throw notFound() }

        override suspend fun transaction(txHash: String): TransactionResponse {
            lookups += txHash
            return onLookup()
        }
    }

    private companion object {
        val LOST_ANSWER = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

        fun notFound() = BadRequestException(404, null, null, null)
    }
}
