package io.horizontalsystems.stellarkit

import org.stellar.sdk.exception.BadRequestException
import org.stellar.sdk.responses.Problem
import org.stellar.sdk.xdr.CreateAccountResultCode
import org.stellar.sdk.xdr.OperationResult
import org.stellar.sdk.xdr.OperationResultCode
import org.stellar.sdk.xdr.OperationType
import org.stellar.sdk.xdr.PaymentResultCode
import org.stellar.sdk.xdr.TransactionResult
import org.stellar.sdk.xdr.TransactionResultCode

/** Reads the typed result codes of Horizon's answer to a submitted transaction. */
internal object HorizonRefusal {
    /** Proves nothing alone: a transaction that has just been accepted gets the same answer when sent again. */
    fun isBadSequence(error: Throwable): Boolean =
        transactionResultCode(error) == TransactionResultCode.txBAD_SEQ

    /** A result that no repeat of the same transaction can change. */
    fun isPermanent(error: Throwable): Boolean {
        return when (transactionResultCode(error)) {
            TransactionResultCode.txTOO_LATE,
            TransactionResultCode.txBAD_AUTH,
            TransactionResultCode.txBAD_AUTH_EXTRA,
            TransactionResultCode.txINSUFFICIENT_FEE,
            TransactionResultCode.txNO_ACCOUNT,
            TransactionResultCode.txINSUFFICIENT_BALANCE,
            TransactionResultCode.txMISSING_OPERATION,
            TransactionResultCode.txNOT_SUPPORTED,
            TransactionResultCode.txMALFORMED,
            TransactionResultCode.txBAD_SPONSORSHIP,
            TransactionResultCode.txBAD_MIN_SEQ_AGE_OR_GAP,
            TransactionResultCode.txSOROBAN_INVALID -> true
            TransactionResultCode.txFAILED -> hasPermanentOperationFailure(error)
            TransactionResultCode.txBAD_SEQ,
            TransactionResultCode.txINTERNAL_ERROR,
            TransactionResultCode.txTOO_EARLY,
            TransactionResultCode.txSUCCESS,
            TransactionResultCode.txFEE_BUMP_INNER_SUCCESS,
            TransactionResultCode.txFEE_BUMP_INNER_FAILED,
            null -> false
        }
    }

    private fun transactionResultCode(error: Throwable): TransactionResultCode? {
        val extras = (error as? BadRequestException)?.problem?.extras ?: return null
        val parsed = parseTransactionResult(extras)
        if (parsed != null) return parsed.result.discriminant

        return extras.resultCodes?.transactionResultCode?.toEnumNameOrNull<TransactionResultCode>()
    }

    private fun hasPermanentOperationFailure(error: Throwable): Boolean {
        val extras = (error as? BadRequestException)?.problem?.extras ?: return false
        val parsed = parseTransactionResult(extras)
        if (parsed != null) {
            return parsed.result.results.orEmpty().any(::isPermanentOperationResult)
        }

        return extras.resultCodes?.operationsResultCodes.orEmpty()
            .map { it.normalizedCode() }
            .any { it in PERMANENT_OPERATION_STRING_CODES }
    }

    private fun isPermanentOperationResult(result: OperationResult): Boolean {
        return when (result.discriminant) {
            OperationResultCode.opINNER -> isPermanentInnerOperationResult(result)
            OperationResultCode.opBAD_AUTH,
            OperationResultCode.opNO_ACCOUNT,
            OperationResultCode.opNOT_SUPPORTED,
            OperationResultCode.opTOO_MANY_SUBENTRIES,
            OperationResultCode.opEXCEEDED_WORK_LIMIT,
            OperationResultCode.opTOO_MANY_SPONSORING -> true
        }
    }

    private fun isPermanentInnerOperationResult(result: OperationResult): Boolean {
        val tr = result.tr ?: return true
        return when (tr.discriminant) {
            OperationType.PAYMENT -> tr.paymentResult?.discriminant in permanentPaymentCodes
            OperationType.CREATE_ACCOUNT -> tr.createAccountResult?.discriminant in permanentCreateAccountCodes
            else -> true
        }
    }

    private fun parseTransactionResult(extras: Problem.Extras): TransactionResult? =
        try {
            extras.parseResultXdr()
        } catch (error: Throwable) {
            null
        }

    private inline fun <reified T : Enum<T>> String.toEnumNameOrNull(): T? {
        val normalized = normalizedCode()
        return enumValues<T>().firstOrNull { it.name.normalizedCode() == normalized }
    }

    private fun String.normalizedCode(): String =
        replace("_", "").uppercase()

    private val permanentPaymentCodes = setOf(
        PaymentResultCode.PAYMENT_MALFORMED,
        PaymentResultCode.PAYMENT_UNDERFUNDED,
        PaymentResultCode.PAYMENT_SRC_NO_TRUST,
        PaymentResultCode.PAYMENT_SRC_NOT_AUTHORIZED,
        PaymentResultCode.PAYMENT_NO_DESTINATION,
        PaymentResultCode.PAYMENT_NO_TRUST,
        PaymentResultCode.PAYMENT_NOT_AUTHORIZED,
        PaymentResultCode.PAYMENT_LINE_FULL,
        PaymentResultCode.PAYMENT_NO_ISSUER,
    )

    private val permanentCreateAccountCodes = setOf(
        CreateAccountResultCode.CREATE_ACCOUNT_MALFORMED,
        CreateAccountResultCode.CREATE_ACCOUNT_UNDERFUNDED,
        CreateAccountResultCode.CREATE_ACCOUNT_LOW_RESERVE,
        CreateAccountResultCode.CREATE_ACCOUNT_ALREADY_EXIST,
    )

    private val PERMANENT_OPERATION_STRING_CODES = setOf(
        "OPBADAUTH",
        "OPNOACCOUNT",
        "OPNOTSUPPORTED",
        "OPTOOMANYSUBENTRIES",
        "OPEXCEEDEDWORKLIMIT",
        "OPTOOMANYSPONSORING",
        "PAYMENTMALFORMED",
        "PAYMENTUNDERFUNDED",
        "PAYMENTSRCNOTRUST",
        "PAYMENTSRCNOTAUTHORIZED",
        "PAYMENTNODESTINATION",
        "PAYMENTNOTRUST",
        "PAYMENTNOTAUTHORIZED",
        "PAYMENTLINEFULL",
        "PAYMENTNOISSUER",
        "OPMALFORMED",
        "OPUNDERFUNDED",
        "OPNODESTINATION",
        "OPNOTRUST",
        "OPNOTAUTHORIZED",
        "OPLINEFULL",
        "OPNOISSUER",
        "CREATEACCOUNTMALFORMED",
        "CREATEACCOUNTUNDERFUNDED",
        "CREATEACCOUNTLOWRESERVE",
        "CREATEACCOUNTALREADYEXIST",
        "OPALREADYEXIST",
        "OPLOWRESERVE",
    )
}
