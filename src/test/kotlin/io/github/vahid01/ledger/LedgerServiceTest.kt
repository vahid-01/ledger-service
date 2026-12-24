package io.github.vahid01.ledger

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LedgerServiceTest : LedgerTestBase() {

    @Test
    fun `a transfer moves the amount and writes one debit and one credit`() {
        val alice = accountWith(10_000)
        val bob = accountWith(0)

        val result = ledger.post(TransferCommand(key(), alice.id, bob.id, 2_500, "AUD", "rent"))

        assertFalse(result.replayed)
        assertEquals(7_500, ledger.account(alice.id).balance)
        assertEquals(2_500, ledger.account(bob.id).balance)

        val debit = ledger.entries(alice.id).last()
        val credit = ledger.entries(bob.id).single()
        assertEquals(result.transfer.id, debit.transferId)
        assertEquals(Direction.DEBIT, debit.direction)
        assertEquals(2_500, debit.amount)
        assertEquals(7_500, debit.balanceAfter)
        assertEquals(Direction.CREDIT, credit.direction)
        assertEquals(2_500, credit.balanceAfter)
        assertEquals("rent", ledger.transfer(result.transfer.id).reference)
    }

    @Test
    fun `retrying with the same key returns the first transfer and moves no money`() {
        val alice = accountWith(10_000)
        val bob = accountWith(0)
        val command = TransferCommand(key(), alice.id, bob.id, 2_500, "AUD")

        val first = ledger.post(command)
        val second = ledger.post(command)
        val third = ledger.post(command.copy(currency = " aud "))

        assertTrue(second.replayed)
        assertTrue(third.replayed)
        assertEquals(first.transfer.id, second.transfer.id)
        assertEquals(7_500, ledger.account(alice.id).balance)
        assertEquals(2_500, ledger.account(bob.id).balance)
        assertEquals(1, ledger.entries(bob.id).size)
    }

    @Test
    fun `the same key with a different request is a conflict`() {
        val alice = accountWith(10_000)
        val bob = accountWith(0)
        val command = TransferCommand(key(), alice.id, bob.id, 2_500, "AUD")
        ledger.post(command)

        assertThrows<IdempotencyConflictException> { ledger.post(command.copy(amount = 2_501)) }
        assertThrows<IdempotencyConflictException> { ledger.post(command.copy(reference = "other")) }
        assertEquals(7_500, ledger.account(alice.id).balance)
    }

    @Test
    fun `an overdraft is rejected, writes nothing and leaves the key free`() {
        val alice = accountWith(1_000)
        val bob = accountWith(0)
        val transfers = count("transfer")
        val entries = count("entry")
        val events = count("outbox")
        val command = TransferCommand(key(), alice.id, bob.id, 1_001, "AUD")

        val error = assertThrows<InsufficientFundsException> { ledger.post(command) }

        assertEquals(1_000, error.balance)
        assertEquals(1_000, ledger.account(alice.id).balance)
        assertEquals(0, ledger.account(bob.id).balance)
        assertEquals(transfers, count("transfer"))
        assertEquals(entries, count("entry"))
        assertEquals(events, count("outbox"))

        // After a top-up the same key goes through: a rejected request did not burn it.
        ledger.post(TransferCommand(key(), bank().id, alice.id, 1, "AUD"))
        assertFalse(ledger.post(command).replayed)
        assertEquals(0, ledger.account(alice.id).balance)
    }

    @Test
    fun `the whole balance can be sent`() {
        val alice = accountWith(1_000)
        val bob = accountWith(0)
        ledger.post(TransferCommand(key(), alice.id, bob.id, 1_000, "AUD"))
        assertEquals(0, ledger.account(alice.id).balance)
    }

    @Test
    fun `an account that allows negative balances can fund others`() {
        val bank = bank()
        val alice = ledger.openAccount("alice", "AUD")
        ledger.post(TransferCommand(key(), bank.id, alice.id, 5_000, "AUD"))
        assertEquals(-5_000, ledger.account(bank.id).balance)
        assertEquals(5_000, ledger.account(alice.id).balance)
    }

    @Test
    fun `currencies must match on both accounts`() {
        val aud = accountWith(1_000, "AUD")
        val usd = accountWith(1_000, "USD")
        assertThrows<CurrencyMismatchException> { ledger.post(TransferCommand(key(), aud.id, usd.id, 100, "AUD")) }
        assertThrows<CurrencyMismatchException> { ledger.post(TransferCommand(key(), aud.id, usd.id, 100, "USD")) }
        val other = accountWith(0, "AUD")
        assertThrows<CurrencyMismatchException> { ledger.post(TransferCommand(key(), aud.id, other.id, 100, "USD")) }
        assertEquals(1_000, ledger.account(aud.id).balance)
        assertEquals(1_000, ledger.account(usd.id).balance)
    }

    @Test
    fun `bad requests are rejected before anything is written`() {
        val alice = accountWith(1_000)
        val bob = accountWith(0)
        val transfers = count("transfer")

        assertThrows<InvalidRequestException> { ledger.post(TransferCommand(key(), alice.id, bob.id, 0, "AUD")) }
        assertThrows<InvalidRequestException> { ledger.post(TransferCommand(key(), alice.id, bob.id, -5, "AUD")) }
        assertThrows<InvalidRequestException> { ledger.post(TransferCommand(key(), alice.id, alice.id, 5, "AUD")) }
        assertThrows<InvalidRequestException> { ledger.post(TransferCommand(" ", alice.id, bob.id, 5, "AUD")) }
        assertThrows<InvalidRequestException> { ledger.post(TransferCommand(key(), alice.id, bob.id, 5, "DOLLARS")) }
        assertThrows<InvalidRequestException> { ledger.openAccount(" ", "AUD") }
        assertEquals(transfers, count("transfer"))
    }

    @Test
    fun `unknown accounts are reported and nothing is written`() {
        val alice = accountWith(1_000)
        val transfers = count("transfer")
        val ghost = UUID.randomUUID()

        assertEquals(ghost, assertThrows<AccountNotFoundException> { ledger.post(TransferCommand(key(), alice.id, ghost, 5, "AUD")) }.accountId)
        assertEquals(ghost, assertThrows<AccountNotFoundException> { ledger.post(TransferCommand(key(), ghost, alice.id, 5, "AUD")) }.accountId)
        assertThrows<AccountNotFoundException> { ledger.account(ghost) }
        assertThrows<AccountNotFoundException> { ledger.entries(ghost) }
        assertThrows<TransferNotFoundException> { ledger.transfer(ghost) }
        assertEquals(transfers, count("transfer"))
    }

    @Test
    fun `entries are paged in order`() {
        val alice = accountWith(0)
        val bank = bank()
        repeat(5) { ledger.post(TransferCommand(key(), bank.id, alice.id, 100, "AUD")) }

        val firstPage = ledger.entries(alice.id, limit = 2)
        val secondPage = ledger.entries(alice.id, afterId = firstPage.last().id, limit = 10)

        assertEquals(listOf(100L, 200L), firstPage.map { it.balanceAfter })
        assertEquals(listOf(300L, 400L, 500L), secondPage.map { it.balanceAfter })
    }

    @Test
    fun `the database itself refuses an overdraft and a one-sided transfer`() {
        val alice = accountWith(100)
        // Bypass the service: the CHECK constraint is the last line of defence.
        assertThrows<Exception> { jdbc.sql("UPDATE account SET balance = -1 WHERE id = ?").param(alice.id).update() }
        val transferId = jdbc.sql("SELECT id FROM transfer LIMIT 1").query(UUID::class.java).single()
        assertThrows<Exception> {
            jdbc.sql("INSERT INTO entry (transfer_id, account_id, direction, amount, balance_after) VALUES (?, ?, 'C', 1, 1)")
                .params(transferId, alice.id).update()
        }
    }
}
