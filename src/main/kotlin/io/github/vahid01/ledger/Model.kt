package io.github.vahid01.ledger

import java.time.Instant
import java.util.UUID

data class Account(
    val id: UUID,
    val name: String,
    val currency: String,
    val balance: Long,
    val allowNegative: Boolean,
    val createdAt: Instant,
)

data class Transfer(
    val id: UUID,
    val idempotencyKey: String,
    val debitAccountId: UUID,
    val creditAccountId: UUID,
    val amount: Long,
    val currency: String,
    val reference: String?,
    val createdAt: Instant,
)

enum class Direction(val code: String) {
    DEBIT("D"),
    CREDIT("C");

    companion object {
        fun of(code: String): Direction = entries.first { it.code == code }
    }
}

data class Entry(
    val id: Long,
    val transferId: UUID,
    val accountId: UUID,
    val direction: Direction,
    val amount: Long,
    val balanceAfter: Long,
    val createdAt: Instant,
)

/** What a client asks for. Amounts are in the currency's minor unit. */
data class TransferCommand(
    val idempotencyKey: String,
    val debitAccountId: UUID,
    val creditAccountId: UUID,
    val amount: Long,
    val currency: String,
    val reference: String? = null,
)

/** [replayed] is true when the idempotency key was seen before and no money moved this time. */
data class TransferResult(val transfer: Transfer, val replayed: Boolean)

sealed class LedgerException(message: String) : RuntimeException(message)

class InvalidRequestException(message: String) : LedgerException(message)

class AccountNotFoundException(val accountId: UUID) : LedgerException("Account $accountId does not exist")

class TransferNotFoundException(val transferId: UUID) : LedgerException("Transfer $transferId does not exist")

class CurrencyMismatchException(message: String) : LedgerException(message)

class InsufficientFundsException(val accountId: UUID, val balance: Long, val amount: Long) :
    LedgerException("Account $accountId has $balance, cannot debit $amount")

class IdempotencyConflictException(val idempotencyKey: String) :
    LedgerException("Idempotency key '$idempotencyKey' was already used with a different request")
