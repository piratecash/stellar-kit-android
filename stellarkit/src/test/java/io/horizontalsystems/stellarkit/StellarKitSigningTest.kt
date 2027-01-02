package io.horizontalsystems.stellarkit

import androidx.room.DatabaseConfiguration
import androidx.room.InvalidationTracker
import androidx.room.RoomRawQuery
import androidx.sqlite.db.SupportSQLiteOpenHelper
import io.horizontalsystems.stellarkit.room.AssetBalance
import io.horizontalsystems.stellarkit.room.BalanceDao
import io.horizontalsystems.stellarkit.room.KitDatabase
import io.horizontalsystems.stellarkit.room.Operation
import io.horizontalsystems.stellarkit.room.OperationDao
import io.horizontalsystems.stellarkit.room.OperationSyncState
import io.horizontalsystems.stellarkit.room.StellarAsset
import io.horizontalsystems.stellarkit.room.Tag
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.stellar.sdk.Account
import org.stellar.sdk.Asset
import org.stellar.sdk.KeyPair
import org.stellar.sdk.Server
import org.stellar.sdk.Transaction
import org.stellar.sdk.TransactionBuilderAccount
import org.stellar.sdk.operations.CreateAccountOperation
import org.stellar.sdk.operations.PaymentOperation
import org.stellar.sdk.responses.TransactionResponse
import org.stellar.sdk.xdr.DecoratedSignature
import java.math.BigDecimal
import java.util.Base64
import org.stellar.sdk.Network as StellarSdkNetwork

class StellarKitSigningTest {
    private lateinit var database: KitDatabase
    private lateinit var sourceKeyPair: KeyPair
    private lateinit var horizonApi: FakeHorizonApi
    private lateinit var kit: StellarKit

    @Before
    fun setUp() {
        database = FakeKitDatabase()
        sourceKeyPair = KeyPair.random()
        horizonApi = FakeHorizonApi(sourceKeyPair.accountId)
        kit = kitWith(KeyPairSigner(sourceKeyPair))
    }

    private fun kitWith(signer: Signer) = StellarKit(
        signer = signer,
        network = Network.TestNet,
        db = database,
        horizonApi = horizonApi,
    )

    @After
    fun tearDown() {
        if (::kit.isInitialized) {
            runTest { kit.destroy() }
        }
    }

    @Test
    fun signedNative_existingAccount_buildsPaymentWithoutSubmit() = runTest {
        horizonApi.destinationExists = true
        val destination = KeyPair.random()

        val signed = kit.signedNative(destination.accountId, BigDecimal.ONE, memo = null)
        val transaction = transactionFrom(signed.raw)

        assertTrue(transaction.operations.single() is PaymentOperation)
        assertEquals(signed.txHash, transaction.hashHex())
        assertEquals(sourceKeyPair.accountId, signed.sourceAccountId)
        assertEquals(transaction.sequenceNumber, signed.sequenceNumber)
        assertEquals(
            RawTransactionUtils.decode(signed.raw, RawTransactionTestData.network).validUntil,
            signed.validUntil,
        )
        assertEquals(0, horizonApi.submitCount)
    }

    @Test
    fun signedNative_missingAccount_buildsCreateAccountWithoutSubmit() = runTest {
        horizonApi.destinationExists = false
        val destination = KeyPair.random()

        val signed = kit.signedNative(destination.accountId, BigDecimal.ONE, memo = null)
        val transaction = transactionFrom(signed.raw)

        assertTrue(transaction.operations.single() is CreateAccountOperation)
        assertEquals(signed.txHash, transaction.hashHex())
        assertEquals(0, horizonApi.submitCount)
    }

    @Test
    fun signedAsset_validAsset_buildsAssetPaymentWithoutSubmit() = runTest {
        val issuer = KeyPair.random()
        val destination = KeyPair.random()

        val signed = kit.signedAsset("USDC:${issuer.accountId}", destination.accountId, BigDecimal.ONE, memo = null)
        val transaction = transactionFrom(signed.raw)
        val operation = transaction.operations.single()

        assertTrue(operation is PaymentOperation)
        assertEquals(Asset.create("USDC:${issuer.accountId}"), (operation as PaymentOperation).asset)
        assertEquals(signed.txHash, transaction.hashHex())
        assertEquals(0, horizonApi.submitCount)
    }

    @Test
    fun signedNative_watchOnly_throwsWatchOnly() = runTest {
        val watchOnlyKit = kitWith(WatchOnlySigner(sourceKeyPair.publicKey))

        assertFailsWith<StellarKit.WalletError.WatchOnly> {
            watchOnlyKit.signedNative(KeyPair.random().accountId, BigDecimal.ONE, memo = null)
        }
        assertEquals(0, horizonApi.submitCount)
    }

    @Test
    fun sendNative_existingAccount_submitsSignedEnvelope() = runTest {
        horizonApi.destinationExists = true
        val destination = KeyPair.random()

        kit.sendNative(destination.accountId, BigDecimal.ONE, memo = null)

        val transaction = transactionFromBase64(horizonApi.submittedEnvelopes.single())
        assertTrue(transaction.operations.single() is PaymentOperation)
        assertEquals(1, horizonApi.submitCount)
    }

    @Test
    fun sendNative_missingAccount_submitsCreateAccount() = runTest {
        horizonApi.destinationExists = false
        val destination = KeyPair.random()
        val amount = BigDecimal("1.5")

        val response = kit.sendNative(destination.accountId, amount, memo = null)

        val operation = transactionFromBase64(horizonApi.submittedEnvelopes.single()).operations.single()
        assertTrue(operation is CreateAccountOperation)
        operation as CreateAccountOperation
        assertEquals(destination.accountId, operation.destination)
        assertEquals(0, amount.compareTo(operation.startingBalance))
        assertEquals(1, horizonApi.submitCount)
        assertEquals("0".repeat(64), response.hash)
    }

    @Test
    fun sendAsset_existingAccount_submitsSignedEnvelope() = runTest {
        val issuer = KeyPair.random()
        val destination = KeyPair.random()

        kit.sendAsset("USDC:${issuer.accountId}", destination.accountId, BigDecimal.ONE, memo = null)

        val operation = transactionFromBase64(horizonApi.submittedEnvelopes.single()).operations.single()
        assertTrue(operation is PaymentOperation)
        assertEquals(Asset.create("USDC:${issuer.accountId}"), (operation as PaymentOperation).asset)
        assertEquals(1, horizonApi.submitCount)
    }

    @Test
    fun sendTransaction_unsignedEnvelope_signsOnceThenAsksThenSubmits() = runTest {
        val steps = mutableListOf<String>()
        val signer = RecordingSigner(KeyPairSigner(sourceKeyPair)) { steps += "sign" }
        horizonApi.onSubmit = { steps += "submit" }

        kitWith(signer).sendTransaction(RawTransactionTestData.unsignedPayment(sourceKeyPair).toEnvelopeXdrBase64()) { steps += "ask" }

        assertEquals(listOf("sign", "ask", "submit"), steps)
        assertEquals(1, transactionFromBase64(horizonApi.submittedEnvelopes.single()).signatures.size)
    }

    @Test
    fun sendTransaction_envelopeWithForeignSignature_addsExactlyOne() = runTest {
        val envelope = RawTransactionTestData.unsignedPayment(sourceKeyPair).apply { sign(KeyPair.random()) }.toEnvelopeXdrBase64()

        kit.sendTransaction(envelope)

        assertEquals(2, transactionFromBase64(horizonApi.submittedEnvelopes.single()).signatures.size)
    }

    @Test
    fun sendTransaction_beforeBroadcastThrows_sendsNothing() = runTest {
        val envelope = RawTransactionTestData.unsignedPayment(sourceKeyPair).toEnvelopeXdrBase64()

        assertFailsWith<IllegalStateException> { kit.sendTransaction(envelope) { error("expired") } }

        assertEquals(0, horizonApi.submitCount)
    }

    @Test
    fun send_answerLost_everyKindThrowsUnconfirmedWithItsHash() = runTest {
        val recipient = KeyPair.random().accountId
        val assetId = "USDC:${KeyPair.random().accountId}"
        val envelope = RawTransactionTestData.unsignedPayment(sourceKeyPair).toEnvelopeXdrBase64()
        val sends = listOf<suspend () -> Unit>(
            { kit.sendNative(recipient, BigDecimal.ONE, memo = null) },
            { kit.sendAsset(assetId, recipient, BigDecimal.ONE, memo = null) },
            { kit.createAccount(recipient, BigDecimal.ONE, memo = null) },
            { kit.enableAsset(assetId, memo = null) },
            { kit.sendTransaction(envelope) },
        )

        MockWebServer().use { horizon ->
            repeat(sends.size) {
                horizon.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            }
            val url = horizon.url("/").toString()
            horizonApi.submitApi = StellarHorizonApi(Server(url), url)

            sends.forEach { send ->
                val error = assertFailsWith<TransactionError.BroadcastUnconfirmed> { send() }
                assertEquals(transactionFromBase64(horizonApi.submittedEnvelopes.last()).hashHex(), error.txHash)
            }
            assertEquals(sends.size, horizon.requestCount)
        }
    }

    private fun transactionFrom(raw: ByteArray): Transaction {
        val envelope = Base64.getEncoder().encodeToString(raw)
        return transactionFromBase64(envelope)
    }

    private fun transactionFromBase64(envelope: String): Transaction {
        return Transaction.fromEnvelopeXdr(envelope, StellarSdkNetwork.TESTNET) as Transaction
    }

    private class RecordingSigner(private val signer: Signer, private val onSign: () -> Unit) : Signer by signer {
        override suspend fun sign(hash: ByteArray): DecoratedSignature {
            onSign()
            return signer.sign(hash)
        }
    }

    private class FakeKitDatabase : KitDatabase() {
        private val balanceDao = FakeBalanceDao()
        private val operationDao = FakeOperationDao()
        private val rawDao = InMemoryRawTransactionBroadcastDao()

        override fun balanceDao(): BalanceDao = balanceDao
        override fun operationDao(): OperationDao = operationDao
        override fun rawTransactionBroadcastDao() = rawDao
        override fun clearAllTables() = Unit
        override fun close() = Unit
        override fun createInvalidationTracker() = InvalidationTracker(
            this,
            "AssetBalance",
            "Operation",
            "OperationSyncState",
            "Tag",
            "RawTransactionBroadcastRecord",
        )

        override fun createOpenHelper(config: DatabaseConfiguration): SupportSQLiteOpenHelper {
            throw UnsupportedOperationException("Fake database does not support open helpers")
        }
    }

    private class FakeBalanceDao : BalanceDao {
        override suspend fun delete() = Unit
        override suspend fun insertAll(balances: List<AssetBalance>) = Unit
        override fun getAssetBalancesFlow(): Flow<List<AssetBalance>> = flowOf(emptyList())
        override suspend fun getBalance(asset: StellarAsset): AssetBalance? = null
        override suspend fun getAll(): List<AssetBalance> = emptyList()
    }

    private class FakeOperationDao : OperationDao {
        override suspend fun operations(query: RoomRawQuery): List<Operation> = emptyList()
        override suspend fun oldestTimestamp(query: RoomRawQuery): Long? = null
        override suspend fun latestOperation(): Operation? = null
        override suspend fun operationSyncState(): OperationSyncState? = null
        override suspend fun oldestOperation(): Operation? = null
        override suspend fun operationsByIds(ids: List<Long>): List<Operation> = emptyList()
        override suspend fun tags(operationId: Long): List<Tag> = emptyList()
        override suspend fun save(operationSyncState: OperationSyncState) = Unit
        override suspend fun save(operations: List<Operation>) = Unit
        override suspend fun deleteTags(operationIds: List<Long>) = Unit
        override suspend fun insertTags(tags: List<Tag>) = Unit
    }

    private class FakeHorizonApi(private val sourceAccountId: String) : HorizonApi {
        var destinationExists = true
        var submitCount = 0
        var onSubmit: () -> Unit = {}
        var submitApi: HorizonApi? = null
        val submittedEnvelopes = mutableListOf<String>()

        override suspend fun loadAccount(accountId: String): TransactionBuilderAccount {
            if (accountId != sourceAccountId && !destinationExists) {
                throw AssertionError("Destination account lookup should not be used for create-account signing")
            }

            return Account(accountId, 1)
        }

        override suspend fun accountExists(accountId: String): Boolean = destinationExists
        override suspend fun transactionExists(txHash: String): Boolean = false

        override suspend fun transaction(txHash: String): TransactionResponse =
            throw NoSuchElementException(txHash)

        override suspend fun submitTransactionXdr(
            envelopeXdrBase64: String,
            attempts: BroadcastAttempts,
        ): TransactionResponse {
            submitCount += 1
            onSubmit()
            submittedEnvelopes.add(envelopeXdrBase64)
            return submitApi?.submitTransactionXdr(envelopeXdrBase64, attempts)
                ?: RawTransactionTestData.response("0".repeat(64))
        }
    }

    private suspend inline fun <reified T : Throwable> assertFailsWith(block: suspend () -> Unit): T {
        return try {
            block()
            throw AssertionError("Expected ${T::class.java.simpleName}")
        } catch (error: Throwable) {
            if (error is T) {
                error
            } else {
                throw error
            }
        }
    }
}
