package io.horizontalsystems.stellarkit

import co.touchlab.kermit.Logger
import io.horizontalsystems.stellarkit.room.Operation
import io.horizontalsystems.stellarkit.room.OperationDao
import io.horizontalsystems.stellarkit.room.OperationInfo
import io.horizontalsystems.stellarkit.room.OperationSyncState
import io.horizontalsystems.stellarkit.room.RescannedOperation
import io.horizontalsystems.stellarkit.room.Tag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.stellar.sdk.Server
import org.stellar.sdk.exception.BadRequestException
import org.stellar.sdk.requests.RequestBuilder
import org.stellar.sdk.responses.operations.InvokeHostFunctionOperationResponse
import org.stellar.sdk.responses.operations.OperationResponse

class OperationManager(
    private val server: Server,
    private val dao: OperationDao,
    private val accountId: String,
    private val logger: Logger,
) {
    private val operationFlow = MutableSharedFlow<OperationInfoWithTags>()

    private val _syncStateFlow =
        MutableStateFlow<SyncState>(SyncState.NotSynced(StellarKit.SyncError.NotStarted))
    val syncStateFlow = _syncStateFlow.asStateFlow()

    // Buffered so that a cancelled rescan can still signal the pages it has written.
    private val _rescannedFlow =
        MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val rescannedFlow: Flow<Unit> = _rescannedFlow.asSharedFlow()

    suspend fun operationsBefore(
        tagQuery: TagQuery,
        fromId: Long?,
        limit: Int?,
        sinceTimestamp: Long? = null,
        untilTimestamp: Long? = null,
    ): List<Operation> {
        return dao.operationsBefore(tagQuery, fromId ?: Long.MAX_VALUE, limit ?: 100, sinceTimestamp, untilTimestamp)
    }

    suspend fun oldestOperationTimestamp(tagQuery: TagQuery): Long? {
        return dao.oldestTimestamp(tagQuery)
    }

    suspend fun operationsAfter(tagQuery: TagQuery, fromId: Long?, limit: Int?): List<Operation> {
        return dao.operationsAfter( tagQuery,fromId ?: Long.MIN_VALUE, limit ?: 100)
    }

    fun operationFlow(tagQuery: TagQuery): Flow<OperationInfo> {
        var filteredOperationFlow: Flow<OperationInfoWithTags> = operationFlow.asSharedFlow()

        if (!tagQuery.isEmpty) {
            filteredOperationFlow = filteredOperationFlow.filter { info: OperationInfoWithTags ->
                info.operations.any { operationWithTags ->
                    operationWithTags.tags.any { it.conforms(tagQuery) }
                }
            }
        }

        return filteredOperationFlow.map { info ->
            OperationInfo(
                info.operations.map { it.operation },
                info.initial
            )
        }
    }

    suspend fun sync() {
        logger.d { "Syncing operations..." }

        if (_syncStateFlow.value is SyncState.Syncing) {
            logger.d { "Syncing operations is in progress" }
            return
        }

        _syncStateFlow.update {
            SyncState.Syncing
        }

        try {
            val latestOperation = dao.latestOperation()
            if (latestOperation != null) {
                logger.d { "Fetching latest operations..." }

                var pagingToken = latestOperation.pagingToken

                do {
                    val operations = getOperations(accountId, pagingToken, limit, RequestBuilder.Order.ASC)
                    logger.d { "Got latest operations: ${operations.size}, pagingToken: $pagingToken" }

                    handle(operations, false)

                    if (operations.size < limit) {
                        break
                    }

                    pagingToken = operations.last().pagingToken

                } while (true)
            }

            val operationSyncState = dao.operationSyncState()
            val allSynced = operationSyncState?.allSynced ?: false
            if (!allSynced) {
                logger.d { "Fetching history operations..." }

                val oldestOperation = dao.oldestOperation()
                var pagingToken = oldestOperation?.pagingToken
                do {
                    val operations = getOperations(accountId, pagingToken, limit, RequestBuilder.Order.DESC)
                    logger.d { "Got history operations: ${operations.size}, pagingToken: $pagingToken" }

                    handle(operations, true)

                    if (operations.size < limit) {
                        break
                    }

                    pagingToken = operations.last().pagingToken

                } while (true)

                val newOldestOperation = dao.oldestOperation()

                if (newOldestOperation != null) {
                    dao.save(OperationSyncState(allSynced = true))
                }
            }

            _syncStateFlow.update {
                SyncState.Synced
            }
        } catch (e: Throwable) {
            logger.e { "Error on OperationManager:sync() $e" }
            _syncStateFlow.update {
                SyncState.NotSynced(e)
            }
        }
    }

    suspend fun rescanHistory() {
        val latest = dao.latestOperation() ?: return
        val oldest = dao.oldestOperation() ?: return
        var pagingToken = (latest.id + 1).toString()
        var written = false

        try {
            do {
                val page = withContext(Dispatchers.IO) {
                    fetchOperations(accountId, pagingToken, limit, RequestBuilder.Order.DESC)
                }
                logger.d { "Rescanning operations: ${page.size}, pagingToken: $pagingToken" }

                // Only the range ordinary sync has already passed, so its position stays where it was.
                val replacements = replacements(page.filter { it.id in oldest.id..latest.id })
                if (replacements.isNotEmpty()) {
                    // Not cancellable: a cancelled save may still commit, and then it would go without a signal.
                    withContext(NonCancellable) {
                        save(replacements)
                        written = true
                    }
                }

                val hasMore = page.size == limit && page.last().id > oldest.id
                if (hasMore) pagingToken = page.last().pagingToken
            } while (hasMore)
        } finally {
            if (written) _rescannedFlow.tryEmit(Unit)
        }
    }

    suspend fun rescanOperation(id: Long): RescannedOperation? {
        if (dao.operationsByIds(listOf(id)).isEmpty()) return null

        val response = withContext(Dispatchers.IO) {
            server.operations().includeTransactions(true).operation(id)
        }

        // Read after the request: a history rescan may have repaired the record meanwhile.
        val stored = dao.operationsByIds(listOf(id)).single()
        val storedTags = tagContents(id)
        val replacement = checkNotNull(replacement(response, stored)) {
            "Horizon returned less data for operation $id than is stored"
        }

        withContext(NonCancellable) {
            save(listOf(replacement))
            _rescannedFlow.tryEmit(Unit)
        }

        // Read back: Room converters normalize some values, so a fresh object may differ from an equal stored one.
        val operation = dao.operationsByIds(listOf(id)).single()
        return RescannedOperation(operation, changed = operation != stored || tagContents(id) != storedTags)
    }

    private suspend fun tagContents(operationId: Long) = dao.tags(operationId).map { it.copy(id = 0) }.toSet()

    private suspend fun replacements(responses: List<OperationResponse>): List<Operation> {
        val stored = dao.operationsByIds(responses.map { it.id }).associateBy { it.id }

        return responses.mapNotNull { response ->
            replacement(response, stored[response.id]).also {
                if (it == null) logger.w { "Operation ${response.id} kept: Horizon returned less data than is stored" }
            }
        }
    }

    /** Null when the [response] is poorer than the [stored] operation and must not overwrite it. */
    private fun replacement(response: OperationResponse, stored: Operation?): Operation? {
        val operation = Operation.fromApi(response)
        if (stored == null) return operation

        val memoLost = stored.memo != null && operation.memo == null
        val suppliedMovements = (response as? InvokeHostFunctionOperationResponse)?.assetBalanceChanges
        val expectedMovements = maxOf(stored.contractBalanceChanges.orEmpty().size, suppliedMovements.orEmpty().size)
        val movementsLost = operation.contractBalanceChanges.orEmpty().size < expectedMovements

        return operation.takeUnless { response.transaction == null || memoLost || movementsLost }
    }

    private fun fetchOperations(
        accountId: String, pagingToken: String?, limit: Int, order: RequestBuilder.Order
    ): List<OperationResponse> {
        return server.operations()
            .forAccount(accountId)
            .limit(limit)
            .order(order)
            .cursor(pagingToken)
            .includeFailed(true)
            .includeTransactions(true)
            .execute()
            .records
    }

    private fun getOperations(
        accountId: String, pagingToken: String?, limit: Int, order: RequestBuilder.Order
    ): List<Operation> {
        try {
            return fetchOperations(accountId, pagingToken, limit, order).map {
                Operation.fromApi(it)
            }
        } catch (e: BadRequestException) {
            if (e.code == 404) {
                return listOf()
            }

            throw e
        }
    }

    private suspend fun handle(operations: List<Operation>, initial: Boolean) {
        if (operations.isEmpty()) return

        operationFlow.emit(OperationInfoWithTags(save(operations), initial))
    }

    private suspend fun save(operations: List<Operation>): List<OperationWithTags> {
        val operationWithTags = operations.map { operation ->
            OperationWithTags(operation, operation.tags(accountId))
        }

        val tags = operationWithTags.map { it.tags }.flatten()
        dao.saveWithTags(operations, tags)

        return operationWithTags
    }

    companion object {
        private const val limit = 200
    }

    private data class OperationWithTags(
        val operation: Operation,
        val tags: List<Tag>,
    )

    private data class OperationInfoWithTags(
        val operations: List<OperationWithTags>,
        val initial: Boolean,
    )
}