package io.github.vahid01.ledger

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.sql.ResultSet
import java.util.UUID

const val TRANSFER_POSTED = "transfer.posted"

@Service
class LedgerService(private val jdbc: JdbcClient, private val json: ObjectMapper) {

    @Transactional
    fun openAccount(name: String, currency: String, allowNegative: Boolean = false): Account {
        if (name.isBlank()) throw InvalidRequestException("name must not be blank")
        val id = UUID.randomUUID()
        jdbc.sql("INSERT INTO account (id, name, currency, allow_negative) VALUES (?, ?, ?, ?)")
            .params(id, name.trim(), currencyCode(currency), allowNegative)
            .update()
        return account(id)
    }

    @Transactional(readOnly = true)
    fun account(id: UUID): Account =
        jdbc.sql("SELECT * FROM account WHERE id = ?").param(id).query(::toAccount).optional()
            .orElseThrow { AccountNotFoundException(id) }

    @Transactional(readOnly = true)
    fun transfer(id: UUID): Transfer =
        jdbc.sql("SELECT * FROM transfer WHERE id = ?").param(id).query(::toTransfer).optional()
            .orElseThrow { TransferNotFoundException(id) }

    /** Entries of one account, oldest first, starting after [afterId]. */
    @Transactional(readOnly = true)
    fun entries(accountId: UUID, afterId: Long = 0, limit: Int = 100): List<Entry> {
        account(accountId)
        return jdbc.sql("SELECT * FROM entry WHERE account_id = ? AND id > ? ORDER BY id LIMIT ?")
            .params(accountId, afterId, limit.coerceIn(1, 1000))
            .query(::toEntry).list()
    }

    /**
     * Moves [TransferCommand.amount] from the debit account to the credit account.
     *
     * One database transaction does all of it: the transfer row, both entries, both balances and the
     * outbox event. If anything fails, nothing is written, and the idempotency key stays free.
     *
     * Retrying with the same key and the same body returns the first result and moves no money.
     */
    @Transactional
    fun post(command: TransferCommand): TransferResult {
        val cmd = validated(command)
        val hash = requestHash(cmd)
        val id = UUID.randomUUID()

        // Lock both accounts first, always in the same order (by id). Two transfers A->B and B->A then
        // queue up instead of deadlocking. The locks must come before the transfer row is inserted:
        // that insert takes a foreign-key share lock on both accounts, and two transactions that hold
        // the share lock and then both ask for the row lock wait for each other forever.
        // NO KEY UPDATE is enough (ids never change) and does not block those foreign-key checks.
        val locked = jdbc.sql("SELECT * FROM account WHERE id IN (?, ?) ORDER BY id FOR NO KEY UPDATE")
            .params(cmd.debitAccountId, cmd.creditAccountId)
            .query(::toAccount).list().associateBy { it.id }
        val debit = locked[cmd.debitAccountId] ?: throw AccountNotFoundException(cmd.debitAccountId)
        val credit = locked[cmd.creditAccountId] ?: throw AccountNotFoundException(cmd.creditAccountId)

        // The unique index on idempotency_key decides who is first. A concurrent request with the same
        // key waits here until the first one commits or rolls back, then sees its row or inserts its own.
        val inserted = jdbc.sql(
            """
            INSERT INTO transfer (id, idempotency_key, request_hash, debit_account_id, credit_account_id,
                                  amount, currency, reference)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (idempotency_key) DO NOTHING
            """,
        ).params(
            id, cmd.idempotencyKey, hash, cmd.debitAccountId, cmd.creditAccountId,
            cmd.amount, cmd.currency, cmd.reference,
        ).update()

        if (inserted == 0) return replayOrReject(cmd, hash)

        if (debit.currency != cmd.currency || credit.currency != cmd.currency) {
            throw CurrencyMismatchException(
                "Transfer is in ${cmd.currency}, accounts are in ${debit.currency} and ${credit.currency}",
            )
        }
        if (!debit.allowNegative && debit.balance < cmd.amount) {
            throw InsufficientFundsException(debit.id, debit.balance, cmd.amount)
        }

        val debitAfter = Math.subtractExact(debit.balance, cmd.amount)
        val creditAfter = Math.addExact(credit.balance, cmd.amount)
        setBalance(debit.id, debitAfter)
        setBalance(credit.id, creditAfter)
        insertEntry(id, debit.id, Direction.DEBIT, cmd.amount, debitAfter)
        insertEntry(id, credit.id, Direction.CREDIT, cmd.amount, creditAfter)

        val transfer = transfer(id)
        jdbc.sql("INSERT INTO outbox (event_id, event_type, event_key, payload) VALUES (?, ?, ?, ?)")
            .params(id, TRANSFER_POSTED, id.toString(), json.writeValueAsString(TransferPosted.of(transfer)))
            .update()
        return TransferResult(transfer, replayed = false)
    }

    private fun replayOrReject(cmd: TransferCommand, hash: String): TransferResult {
        val existing = jdbc.sql("SELECT *, request_hash AS hash FROM transfer WHERE idempotency_key = ?")
            .param(cmd.idempotencyKey)
            .query { rs, n -> toTransfer(rs, n) to rs.getString("hash") }
            .optional().orElse(null)
        checkNotNull(existing) { "transfer insert skipped but no row has key ${cmd.idempotencyKey}" }
        if (existing.second != hash) throw IdempotencyConflictException(cmd.idempotencyKey)
        return TransferResult(existing.first, replayed = true)
    }

    private fun validated(cmd: TransferCommand): TransferCommand {
        val key = cmd.idempotencyKey.trim()
        if (key.isEmpty() || key.length > 200) throw InvalidRequestException("idempotency key must be 1 to 200 characters")
        if (cmd.amount <= 0) throw InvalidRequestException("amount must be positive")
        if (cmd.debitAccountId == cmd.creditAccountId) {
            throw InvalidRequestException("debit and credit account must be different")
        }
        return cmd.copy(idempotencyKey = key, currency = currencyCode(cmd.currency), reference = cmd.reference?.trim())
    }

    private fun currencyCode(raw: String): String {
        val code = raw.trim().uppercase()
        if (!code.matches(Regex("[A-Z]{3}"))) throw InvalidRequestException("currency must be a 3-letter code")
        return code
    }

    private fun requestHash(cmd: TransferCommand): String {
        val canonical = listOf(cmd.debitAccountId, cmd.creditAccountId, cmd.amount, cmd.currency, cmd.reference ?: "")
            .joinToString("|")
        return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    private fun setBalance(accountId: UUID, balance: Long) {
        jdbc.sql("UPDATE account SET balance = ? WHERE id = ?").params(balance, accountId).update()
    }

    private fun insertEntry(transferId: UUID, accountId: UUID, direction: Direction, amount: Long, balanceAfter: Long) {
        jdbc.sql("INSERT INTO entry (transfer_id, account_id, direction, amount, balance_after) VALUES (?, ?, ?, ?, ?)")
            .params(transferId, accountId, direction.code, amount, balanceAfter)
            .update()
    }

    @Suppress("UNUSED_PARAMETER")
    private fun toAccount(rs: ResultSet, rowNum: Int) = Account(
        id = rs.getObject("id", UUID::class.java),
        name = rs.getString("name"),
        currency = rs.getString("currency"),
        balance = rs.getLong("balance"),
        allowNegative = rs.getBoolean("allow_negative"),
        createdAt = rs.getTimestamp("created_at").toInstant(),
    )

    @Suppress("UNUSED_PARAMETER")
    private fun toTransfer(rs: ResultSet, rowNum: Int) = Transfer(
        id = rs.getObject("id", UUID::class.java),
        idempotencyKey = rs.getString("idempotency_key"),
        debitAccountId = rs.getObject("debit_account_id", UUID::class.java),
        creditAccountId = rs.getObject("credit_account_id", UUID::class.java),
        amount = rs.getLong("amount"),
        currency = rs.getString("currency"),
        reference = rs.getString("reference"),
        createdAt = rs.getTimestamp("created_at").toInstant(),
    )

    @Suppress("UNUSED_PARAMETER")
    private fun toEntry(rs: ResultSet, rowNum: Int) = Entry(
        id = rs.getLong("id"),
        transferId = rs.getObject("transfer_id", UUID::class.java),
        accountId = rs.getObject("account_id", UUID::class.java),
        direction = Direction.of(rs.getString("direction")),
        amount = rs.getLong("amount"),
        balanceAfter = rs.getLong("balance_after"),
        createdAt = rs.getTimestamp("created_at").toInstant(),
    )
}

/** The event published for every posted transfer. [eventId] equals the transfer id: consumers dedupe on it. */
data class TransferPosted(
    val eventId: UUID,
    val transferId: UUID,
    val debitAccountId: UUID,
    val creditAccountId: UUID,
    val amount: Long,
    val currency: String,
    val reference: String?,
    val postedAt: String,
) {
    companion object {
        fun of(t: Transfer) = TransferPosted(
            eventId = t.id,
            transferId = t.id,
            debitAccountId = t.debitAccountId,
            creditAccountId = t.creditAccountId,
            amount = t.amount,
            currency = t.currency,
            reference = t.reference,
            postedAt = t.createdAt.toString(),
        )
    }
}
