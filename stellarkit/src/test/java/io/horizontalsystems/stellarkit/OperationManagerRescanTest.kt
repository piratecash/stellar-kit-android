package io.horizontalsystems.stellarkit

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import co.touchlab.kermit.Logger
import io.horizontalsystems.stellarkit.room.KitDatabase
import io.horizontalsystems.stellarkit.room.Operation
import io.horizontalsystems.stellarkit.room.OperationDao
import io.horizontalsystems.stellarkit.room.OperationSyncState
import io.horizontalsystems.stellarkit.room.StellarAsset
import io.horizontalsystems.stellarkit.room.Tag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.stellar.sdk.Server
import org.stellar.sdk.exception.BadRequestException
import org.stellar.sdk.exception.BadResponseException
import java.math.BigDecimal
import java.util.Base64
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

@RunWith(StellarSdkTestRunner::class)
class OperationManagerRescanTest {
    private val horizon = MockWebServer()
    private val records = ConcurrentSkipListMap<Long, JSONObject>()
    private val requests = CopyOnWriteArrayList<String>()
    private val requestThreads = CopyOnWriteArrayList<Thread>()

    // Unconfined: a collector runs inside the emit itself, so "nothing was emitted" needs no waiting.
    private val collectors = CoroutineScope(Dispatchers.Unconfined)

    @Volatile
    private var intercept: (requestIndex: Int) -> MockResponse? = { null }

    private lateinit var server: Server
    private lateinit var db: KitDatabase
    private lateinit var manager: OperationManager

    private val dao get() = db.operationDao()

    @Before
    fun setUp() {
        horizon.dispatcher = HorizonDispatcher()
        horizon.start()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), KitDatabase::class.java).build()
        server = Server(horizon.url("/").toString())
        server.httpClient = server.httpClient.newBuilder()
            .addInterceptor { chain ->
                requestThreads += Thread.currentThread()
                chain.proceed(chain.request())
            }
            .build()
        manager = OperationManager(server, dao, ACCOUNT, Logger.withTag("test"))
    }

    @After
    fun tearDown() {
        collectors.cancel()
        horizon.shutdown()
        db.close()
    }

    @Test
    fun rescanHistory_operationWithoutPathPayment_restoresDataAndSwapTags() = runBlocking {
        storeByOrdinarySync(swap(100))
        val expected = stored(100)
        overwrite(expected.copy(pathPayment = null), tags = emptyList())

        manager.rescanHistory()

        assertNotNull(expected.pathPayment)
        assertEquals(expected, stored(100))
        assertEquals(listOf(100L), swapIds(StellarAsset.Native.id))
        assertEquals(listOf(100L), swapIds(XRP_CUSTODY))
    }

    @Test
    fun rescanHistory_wrongTags_replacesThem() = runBlocking {
        storeByOrdinarySync(swap(100))
        overwrite(stored(100), tags = listOf(outgoingNative(100)))

        manager.rescanHistory()

        assertEquals(setOf(Tag.Type.Swap), dao.tags(100).map { it.type }.toSet())
    }

    @Test
    fun rescanHistory_storedMemo_isKeptWhenRecordIsReplaced() = runBlocking {
        storeByOrdinarySync(swap(100, memo = MEMO))
        overwrite(stored(100).copy(pathPayment = null))

        manager.rescanHistory()

        assertEquals(MEMO, stored(100).memo)
        assertNotNull(stored(100).pathPayment)
    }

    @Test
    fun rescanHistory_answerPoorerThanStored_keepsRecordAndRepairsOthers() = runBlocking {
        storeByOrdinarySync(
            creation(100),
            creation(200, memo = MEMO),
            contractSwap(300),
            contractSwap(400),
            contractSwap(500),
            creation(600),
            contractSwap(700),
        )
        // Another fee: with equal data a rewrite would go unnoticed.
        overwrite(stored(500).copy(contractBalanceChanges = null, fee = BigDecimal.ONE))
        overwrite(stored(600).copy(accountCreated = null))
        val poorerIds = listOf(100L, 200L, 300L, 400L, 500L, 700L)
        val before = poorerIds.map { stored(it) to dao.tags(it) }

        publish(
            creation(100).apply { remove("transaction") },
            creation(200, memo = null),
            contractSwap(300, "invoke_host_function_unknown_asset.json"),
            contractSwap(400).apply { remove("asset_balance_changes") },
            contractSwap(500, "invoke_host_function_unknown_asset.json"),
            contractSwap(700).withoutLastMovement(),
        )
        manager.rescanHistory()

        assertEquals(before, poorerIds.map { stored(it) to dao.tags(it) })
        assertNotNull(stored(600).accountCreated)
    }

    @Test
    fun rescanHistory_operationsMissingInsideRange_addsThemEvenWhenIncomplete() = runBlocking {
        storeByOrdinarySync(creation(100), creation(300))
        publish(creation(200), contractSwap(250, "invoke_host_function_unknown_asset.json"))

        manager.rescanHistory()

        assertEquals(listOf(300L, 250L, 200L, 100L), storedIds())
    }

    @Test
    fun rescanHistory_operationsOutsideStoredRange_leavesThemToOrdinarySync() = runBlocking {
        storeByOrdinarySync(creation(100), creation(300))
        dao.save(OperationSyncState(allSynced = false))
        publish(creation(50), creation(350))
        val syncState = manager.syncStateFlow.value

        manager.rescanHistory()

        assertEquals(listOf(300L, 100L), storedIds())
        assertEquals(false, dao.operationSyncState()?.allSynced)
        assertEquals(syncState, manager.syncStateFlow.value)

        requests.clear()
        manager.sync()

        assertEquals(listOf("asc cursor=300", "desc cursor=100"), requests)
        assertEquals(listOf(350L, 300L, 100L, 50L), storedIds())
    }

    @Test
    fun rescanHistory_severalPages_walksDownWithoutGaps() = runBlocking {
        storeByOrdinarySync(*creations(1L..450L))
        breakAll()

        manager.rescanHistory()

        assertEquals(listOf("desc cursor=451", "desc cursor=251", "desc cursor=51"), requests)
        assertEquals(emptyList<Long>(), brokenIds())
        assertEquals(450, storedIds().size)
    }

    @Test
    fun rescanHistory_fullPageEndsAtOldestStored_requestsNothingOlder() = runBlocking {
        storeByOrdinarySync(*creations(11L..210L))
        publish(*creations(1L..10L))

        manager.rescanHistory()

        assertEquals(listOf("desc cursor=211"), requests)
        assertEquals(200, storedIds().size)
    }

    @Test
    fun rescanHistory_secondPageFails_keepsFirstPageRepairedAndRestIntact() = runBlocking {
        storeByOrdinarySync(*creations(1L..450L))
        breakAll()
        val signals = countEmissions(manager.rescannedFlow)
        intercept = { index -> FakeHorizon.serverError().takeIf { index == 2 } }

        val error = failureOf { manager.rescanHistory() }

        assertTrue("$error", error is BadResponseException)
        assertEquals((250L downTo 1L).toList(), brokenIds())
        assertEquals(450, storedIds().size)
        assertEquals(true, dao.operationSyncState()?.allSynced)
        assertEquals(SyncState.Synced, manager.syncStateFlow.value)
        assertEquals(1, signals.get())

        manager.rescanHistory()

        assertEquals(emptyList<Long>(), brokenIds())
    }

    @Test
    fun rescanHistory_cancelledDuringSecondPage_signalsWrittenPageAndStopsRequesting() = runBlocking {
        storeByOrdinarySync(*creations(1L..450L))
        breakAll()
        val signals = countEmissions(manager.rescannedFlow)

        val error = cancelBeforeHorizonAnswers(requestIndex = 2) { manager.rescanHistory() }

        assertTrue("$error", error is CancellationException)
        assertEquals(2, requests.size)
        assertEquals((250L downTo 1L).toList(), brokenIds())
        assertEquals(1, signals.get())
    }

    @Test
    fun rescanOperation_cancelledDuringRequest_doesNotWriteLateAnswer() = runBlocking {
        storeByOrdinarySync(creation(100))
        breakAll()
        val signals = countEmissions(manager.rescannedFlow)

        val error = cancelBeforeHorizonAnswers(requestIndex = 1) { manager.rescanOperation(100) }

        assertTrue("$error", error is CancellationException)
        assertEquals(1, requests.size)
        assertEquals(listOf(100L), brokenIds())
        assertEquals(0, signals.get())
    }

    @Test
    fun rescan_cancelledDuringSave_commitsAndSignals() = runBlocking {
        storeByOrdinarySync(creation(100))
        val rescans = listOf<suspend (OperationManager) -> Unit>({ it.rescanHistory() }, { it.rescanOperation(100) })

        rescans.forEachIndexed { index, rescan ->
            breakAll()
            val job = Job()
            val cancellingDao = object : OperationDao by dao {
                override suspend fun saveWithTags(operations: List<Operation>, tags: List<Tag>) {
                    job.cancel()
                    dao.saveWithTags(operations, tags)
                }
            }
            val cancelledManager = OperationManager(server, cancellingDao, ACCOUNT, Logger.withTag("test"))
            val signals = countEmissions(cancelledManager.rescannedFlow)

            launch(job) { rescan(cancelledManager) }.join()

            assertEquals("case $index", emptyList<Long>(), brokenIds())
            assertEquals("case $index", 1, signals.get())
        }
    }

    @Test
    fun rescan_firstWriteFails_failsWithoutSignal() = runBlocking {
        storeByOrdinarySync(creation(100))
        val before = stored(100) to dao.tags(100)
        val signals = countEmissions(manager.rescannedFlow)
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_tag BEFORE INSERT ON `Tag` BEGIN SELECT RAISE(ABORT, 'injected'); END"
        )

        assertNotNull(failureOf { manager.rescanHistory() })
        assertNotNull(failureOf { manager.rescanOperation(100) })

        assertEquals(before, stored(100) to dao.tags(100))
        assertEquals(0, signals.get())
    }

    @Test
    fun rescanHistory_oldestNoLongerKeptByHorizon_succeedsAndLeavesItAsStored() = runBlocking {
        storeByOrdinarySync(creation(100), creation(200))
        val oldest = stored(100)
        overwrite(stored(200).copy(accountCreated = null))
        records.remove(100)

        manager.rescanHistory()

        assertEquals(oldest, stored(100))
        assertNotNull(stored(200).accountCreated)
    }

    @Test
    fun rescanHistory_accountUnknownToHorizon_failsAndKeepsRecords() = runBlocking {
        storeByOrdinarySync(creation(100))
        val signals = countEmissions(manager.rescannedFlow)
        intercept = { FakeHorizon.notFound() }

        val error = failureOf { manager.rescanHistory() }

        assertEquals(404, (error as? BadRequestException)?.code)
        assertEquals(listOf(100L), storedIds())
        assertEquals(0, signals.get())
    }

    @Test
    fun rescanHistory_emptyStorage_succeedsWithoutRequests() = runBlocking {
        publish(creation(100))

        manager.rescanHistory()

        assertEquals(emptyList<String>(), requests)
        assertEquals(emptyList<Long>(), storedIds())
    }

    @Test
    fun rescan_success_signalsOnlyRescannedFlow() = runBlocking {
        storeByOrdinarySync(creation(100))
        val signals = countEmissions(manager.rescannedFlow)
        val ordinary = countEmissions(manager.operationFlow(TagQuery(null, null, null)))

        manager.rescanHistory()
        assertEquals(1, signals.get())

        manager.rescanOperation(100)
        assertEquals(2, signals.get())
        assertEquals(0, ordinary.get())
    }

    @Test
    fun rescan_calledOnAnyThread_requestsHorizonOffIt() = runBlocking {
        storeByOrdinarySync(creation(100))
        requestThreads.clear()

        manager.rescanHistory()
        manager.rescanOperation(100)

        assertEquals(2, requestThreads.size)
        assertFalse(Thread.currentThread() in requestThreads)
    }

    @Test
    fun rescanOperation_operationWithoutPathPayment_restoresDataAndReportsChanged() = runBlocking {
        storeByOrdinarySync(swap(100, memo = MEMO))
        val expected = stored(100)
        overwrite(expected.copy(pathPayment = null), tags = emptyList())

        val result = manager.rescanOperation(100)

        assertEquals(true, result?.changed)
        assertEquals(expected, result?.operation)
        assertEquals(expected, stored(100))
        assertEquals(listOf(100L), swapIds(XRP_CUSTODY))
    }

    @Test
    fun rescanOperation_onlyTagsDiffer_replacesTagsAndReportsChanged() = runBlocking {
        storeByOrdinarySync(swap(100))
        overwrite(stored(100), tags = listOf(outgoingNative(100)))

        val result = manager.rescanOperation(100)

        assertEquals(true, result?.changed)
        assertEquals(setOf(Tag.Type.Swap), dao.tags(100).map { it.type }.toSet())
    }

    // A swap tag has no accounts and a whole-ten fee has a negative scale: neither reads back from Room as written.
    @Test
    fun rescanOperation_sameData_reportsUnchanged() = runBlocking {
        storeByOrdinarySync(swap(100, memo = MEMO, feeCharged = 100_000_000), contractSwap(200))

        assertEquals(false, manager.rescanOperation(100)?.changed)
        assertEquals(false, manager.rescanOperation(200)?.changed)
    }

    @Test
    fun rescanOperation_answerPoorerThanStored_failsAndKeepsRecord() = runBlocking {
        val unreadable = contractSwap(100, "invoke_host_function_unknown_asset.json")
        val poorerAnswers = listOf(
            creation(100) to creation(100).apply { remove("transaction") },
            creation(100, memo = MEMO) to creation(100, memo = null),
            contractSwap(100) to unreadable,
            contractSwap(100) to contractSwap(100).apply { remove("asset_balance_changes") },
            unreadable to unreadable,
            contractSwap(100) to contractSwap(100).withoutLastMovement(),
        )

        poorerAnswers.forEachIndexed { index, (full, poorer) ->
            publish(full)
            overwrite(Operation.fromApi(server.operations().includeTransactions(true).operation(100)))
            val before = stored(100) to dao.tags(100)
            publish(poorer)

            assertNotNull("case $index", failureOf { manager.rescanOperation(100) })
            assertEquals("case $index", before, stored(100) to dao.tags(100))
        }
    }

    @Test
    fun rescanOperation_historyRepairsRecordDuringRequest_poorerAnswerDoesNotUndoIt() = runBlocking {
        storeByOrdinarySync(contractSwap(100))
        val repaired = stored(100)
        overwrite(repaired.copy(contractBalanceChanges = null), tags = emptyList())
        val requested = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        intercept = { index -> if (index == 1) stall(requested, release) else null }

        val rescan = async(Dispatchers.Default) { failureOf { manager.rescanOperation(100) } }
        try {
            withTimeout(TIMEOUT_MS) { requested.await() }
            manager.rescanHistory()
            publish(contractSwap(100).apply { remove("asset_balance_changes") })
        } finally {
            release.countDown()
        }

        assertNotNull(withTimeout(TIMEOUT_MS) { rescan.await() })
        assertEquals(repaired, stored(100))
        assertEquals(listOf(100L), swapIds(StellarAsset.Native.id))
    }

    @Test
    fun rescanOperation_notStored_returnsNullWithoutRequests() = runBlocking {
        publish(creation(100))

        assertNull(manager.rescanOperation(100))

        assertEquals(emptyList<String>(), requests)
        assertEquals(emptyList<Long>(), storedIds())
    }

    @Test
    fun rescanOperation_unknownToHorizon_failsAndKeepsRecord() = runBlocking {
        storeByOrdinarySync(creation(100))
        records.clear()

        val error = failureOf { manager.rescanOperation(100) }

        assertEquals(404, (error as? BadRequestException)?.code)
        assertEquals(listOf(100L), storedIds())
    }

    @Test
    fun sync_accountUnknownToHorizon_isSyncedAndEmpty() = runBlocking {
        intercept = { FakeHorizon.notFound() }

        manager.sync()

        assertEquals(SyncState.Synced, manager.syncStateFlow.value)
        assertEquals(emptyList<Long>(), storedIds())
    }

    @Test
    fun sync_unreadableContractMovements_storesOperationWithoutThem() = runBlocking {
        storeByOrdinarySync(contractSwap(100, "invoke_host_function_unknown_asset.json"))

        assertEquals(SyncState.Synced, manager.syncStateFlow.value)
        assertNull(stored(100).contractBalanceChanges)
    }

    private suspend fun storeByOrdinarySync(vararg operations: JSONObject) {
        publish(*operations)
        manager.sync()
        requests.clear()
    }

    private fun publish(vararg operations: JSONObject) = operations.forEach { records[it.getLong("id")] = it }

    private suspend fun overwrite(operation: Operation, tags: List<Tag> = operation.tags(ACCOUNT)) =
        dao.saveWithTags(listOf(operation), tags)

    private suspend fun allStored() = dao.operationsBefore(TagQuery(null, null, null), null, Int.MAX_VALUE)

    private suspend fun stored(id: Long) = dao.operationsByIds(listOf(id)).single()

    private suspend fun storedIds() = allStored().map { it.id }

    private suspend fun breakAll() = dao.saveWithTags(allStored().map { it.copy(accountCreated = null) }, emptyList())

    private suspend fun brokenIds() = allStored().filter { it.accountCreated == null }.map { it.id }

    private suspend fun swapIds(assetId: String) =
        dao.operationsBefore(TagQuery(Tag.Type.Swap, assetId, null), null, 10).map { it.id }

    private fun outgoingNative(operationId: Long) =
        Tag(operationId, Tag.Type.Outgoing, StellarAsset.Native.id, listOf(ACCOUNT))

    private fun countEmissions(flow: Flow<*>): AtomicInteger {
        val count = AtomicInteger()
        collectors.launch { flow.collect { count.incrementAndGet() } }
        return count
    }

    /** The failure the caller of [block] sees when Horizon answers a request only after the caller was cancelled. */
    private suspend fun cancelBeforeHorizonAnswers(requestIndex: Int, block: suspend () -> Unit): Throwable? {
        val requested = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        intercept = { index -> if (index == requestIndex) stall(requested, release) else null }

        var failure: Throwable? = null
        val rescan = CoroutineScope(Dispatchers.IO).launch { failure = failureOf(block) }
        try {
            withTimeout(TIMEOUT_MS) { requested.await() }
            rescan.cancel()
        } finally {
            release.countDown()
        }
        withTimeout(TIMEOUT_MS) { rescan.join() }
        return failure
    }

    private fun stall(requested: CompletableDeferred<Unit>, release: CountDownLatch): MockResponse? {
        requested.complete(Unit)
        release.await()
        return null
    }

    private suspend fun failureOf(block: suspend () -> Unit): Throwable? = try {
        block()
        null
    } catch (e: Throwable) {
        e
    }

    private fun creations(ids: LongRange) = ids.map { creation(it) }.toTypedArray()

    private fun creation(id: Long, memo: String? = null) = JSONObject(
        """{"id":"$id","paging_token":"$id","transaction_successful":true,"source_account":"$OTHER",""" +
            """"type":"create_account","type_i":0,"created_at":"2026-11-25T05:21:42Z","transaction_hash":"hash-$id",""" +
            """"starting_balance":"10.0000000","funder":"$OTHER","account":"$ACCOUNT"}"""
    ).withTransaction(memo)

    private fun swap(id: Long, memo: String? = null, feeCharged: Long = 100) =
        fixture("path_payment_strict_receive_self.json", id).withTransaction(memo, feeCharged)

    private fun contractSwap(id: Long, resource: String = "invoke_host_function_swap.json") =
        fixture(resource, id).withTransaction(memo = null)

    private fun JSONObject.withoutLastMovement() = apply {
        val movements = getJSONArray("asset_balance_changes")
        movements.remove(movements.length() - 1)
    }

    private fun fixture(resource: String, id: Long): JSONObject {
        val json = requireNotNull(javaClass.classLoader?.getResource("horizon/$resource")).readText()
        return JSONObject(json.replace(CONTRACT_FIXTURE_ACCOUNT, ACCOUNT))
            .put("id", "$id")
            .put("paging_token", "$id")
    }

    private fun JSONObject.withTransaction(memo: String?, feeCharged: Long = 100): JSONObject {
        val transaction = JSONObject().put("fee_charged", "$feeCharged").put("memo_type", if (memo == null) "none" else "text")
        memo?.let { transaction.put("memo", it).put("memo_bytes", Base64.getEncoder().encodeToString(it.toByteArray())) }
        return put("transaction", transaction)
    }

    // Serves [records] the way Horizon does: exclusive cursor, order, limit, transactions only when joined.
    private inner class HorizonDispatcher : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val url = requireNotNull(request.requestUrl)
            val order = url.queryParameter("order")
            val cursor = url.queryParameter("cursor")
            val joined = url.queryParameter("join") == "transactions"
            requests += if (order == null) url.encodedPath else "$order cursor=$cursor"

            intercept(requests.size)?.let { return it }

            if (order == null) {
                val record = records[url.pathSegments.last().toLong()] ?: return FakeHorizon.notFound()
                return MockResponse().setBody(record.joined(joined).toString())
            }

            val page = if (order == "desc") {
                records.headMap(cursor?.toLong() ?: Long.MAX_VALUE).descendingMap()
            } else {
                records.tailMap(requireNotNull(cursor).toLong(), false)
            }.values.take(requireNotNull(url.queryParameter("limit")).toInt())

            return MockResponse().setBody(
                JSONObject().put("_embedded", JSONObject().put("records", JSONArray(page.map { it.joined(joined) }))).toString()
            )
        }

        private fun JSONObject.joined(joined: Boolean) =
            if (joined) this else JSONObject(toString()).apply { remove("transaction") }
    }

    private companion object {
        const val ACCOUNT = "GCUOQJ7YDLIFXN5EWA6COMS4H7GNHI7PZMBXEEDNXSSWOYICB3YRIO77"
        const val CONTRACT_FIXTURE_ACCOUNT = "GDQJ6ZIOEFMEB7P3FXOZ4OWJ2HLACVBHLW2DCJGVXEW56JNXJY3BEOHU"
        const val OTHER = "GDJ3KNAXKILI62M2TWMKVTZ6OSS3GRV2DTNGXV6BF6OWF2OXKQGQJYNE"
        const val XRP_CUSTODY = "XRPCUSTODY:GAPXO75ZV72DHTLQI5TWMU5GQXRY5TBE27UX5TJMPKTGI566M3V2O5WJ"
        const val MEMO = "invoice 7"
        const val TIMEOUT_MS = 10_000L
    }
}
