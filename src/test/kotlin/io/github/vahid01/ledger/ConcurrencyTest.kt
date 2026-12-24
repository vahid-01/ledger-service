package io.github.vahid01.ledger

import org.junit.jupiter.api.Test
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConcurrencyTest : LedgerTestBase() {

    /** Runs [task] on [threads] threads that all start at the same moment. Returns what each one produced. */
    private fun <T> together(threads: Int, task: (Int) -> T): List<Result<T>> {
        val pool = Executors.newFixedThreadPool(threads)
        val barrier = CyclicBarrier(threads)
        try {
            val futures = (0 until threads).map { i ->
                pool.submit(Callable { barrier.await(10, TimeUnit.SECONDS); runCatching { task(i) } })
            }
            return futures.map { it.get(120, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    /** The checks every ledger state must pass, whatever happened before. */
    private fun assertLedgerIsConsistent(expectedTotal: Long) {
        val total = jdbc.sql("SELECT coalesce(sum(balance), 0) FROM account").query(Long::class.java).single()
        assertEquals(expectedTotal, total, "money was created or destroyed")

        val overdrawn = jdbc.sql("SELECT count(*) FROM account WHERE balance < 0 AND NOT allow_negative")
            .query(Long::class.java).single()
        assertEquals(0, overdrawn, "an account is overdrawn")

        val debits = jdbc.sql("SELECT coalesce(sum(amount), 0) FROM entry WHERE direction = 'D'").query(Long::class.java).single()
        val credits = jdbc.sql("SELECT coalesce(sum(amount), 0) FROM entry WHERE direction = 'C'").query(Long::class.java).single()
        assertEquals(debits, credits, "debits and credits differ")

        val oneSided = jdbc.sql(
            "SELECT count(*) FROM transfer t WHERE (SELECT count(*) FROM entry e WHERE e.transfer_id = t.id) <> 2",
        ).query(Long::class.java).single()
        assertEquals(0, oneSided, "a transfer does not have exactly two entries")

        // Each balance must equal what its entries add up to.
        val drifted = jdbc.sql(
            """
            SELECT count(*) FROM account a
            WHERE a.balance <> (SELECT coalesce(sum(CASE WHEN direction = 'C' THEN amount ELSE -amount END), 0)
                                FROM entry e WHERE e.account_id = a.id)
            """,
        ).query(Long::class.java).single()
        assertEquals(0, drifted, "a balance does not match its entries")

        // The running balance on each entry must follow from the one before it.
        val brokenChain = jdbc.sql(
            """
            SELECT count(*) FROM (
                SELECT balance_after,
                       sum(CASE WHEN direction = 'C' THEN amount ELSE -amount END)
                           OVER (PARTITION BY account_id ORDER BY id) AS running
                FROM entry
            ) x WHERE balance_after <> running
            """,
        ).query(Long::class.java).single()
        assertEquals(0, brokenChain, "an entry's balance_after does not follow from the previous entries")

        val events = count("outbox")
        assertEquals(count("transfer"), events, "every transfer must have exactly one outbox event")
    }

    @Test
    fun `random concurrent transfers never create, destroy or overdraw money`() {
        val accounts = (1..8).map { accountWith(1_000, name = "acc-$it").id }
        val threads = 16
        val perThread = 150

        val results = together(threads) { thread ->
            val random = Random(thread)
            var posted = 0
            repeat(perThread) {
                val from = accounts[random.nextInt(accounts.size)]
                var to = accounts[random.nextInt(accounts.size)]
                while (to == from) to = accounts[random.nextInt(accounts.size)]
                try {
                    // Amounts are large compared with the balances, so many requests must be refused.
                    ledger.post(TransferCommand(key(), from, to, random.nextLong(1, 900), "AUD"))
                    posted++
                } catch (_: InsufficientFundsException) {
                    // expected under contention
                }
            }
            posted
        }

        // Anything other than a clean result or "insufficient funds" (a deadlock, say) fails here.
        val posted = results.sumOf { it.getOrThrow() }
        assertTrue(posted > 0, "no transfer went through")
        assertTrue(posted < threads * perThread, "no transfer was refused, the test did not create contention")
        assertEquals(posted.toLong() + accounts.size, count("transfer"))
        // The bank funded 8 accounts with 1,000 each and went negative by the same amount: the total is zero.
        assertLedgerIsConsistent(expectedTotal = 0)
    }

    @Test
    fun `opposite transfers between two accounts do not deadlock`() {
        val a = accountWith(1_000_000).id
        val b = accountWith(1_000_000).id

        val results = together(12) { thread ->
            repeat(200) {
                if (thread % 2 == 0) ledger.post(TransferCommand(key(), a, b, 1, "AUD"))
                else ledger.post(TransferCommand(key(), b, a, 1, "AUD"))
            }
        }

        results.forEach { it.getOrThrow() }
        assertEquals(1_000_000, ledger.account(a).balance)
        assertEquals(1_000_000, ledger.account(b).balance)
        assertLedgerIsConsistent(expectedTotal = 0)
    }

    @Test
    fun `many concurrent requests with one key move the money once`() {
        val alice = accountWith(10_000).id
        val bob = accountWith(0).id
        val command = TransferCommand(key(), alice, bob, 700, "AUD")

        val results = together(16) { ledger.post(command) }.map { it.getOrThrow() }

        assertEquals(1, results.count { !it.replayed })
        assertEquals(1, results.map { it.transfer.id }.distinct().size)
        assertEquals(9_300, ledger.account(alice).balance)
        assertEquals(700, ledger.account(bob).balance)
        assertLedgerIsConsistent(expectedTotal = 0)
    }

    @Test
    fun `concurrent debits cannot spend the same money twice`() {
        val alice = accountWith(1_000).id
        val bob = accountWith(0).id

        // 20 requests of 100 against a balance of 1,000: exactly 10 can succeed.
        val results = together(20) { ledger.post(TransferCommand(key(), alice, bob, 100, "AUD")) }

        assertEquals(10, results.count { it.isSuccess })
        assertTrue(results.filter { it.isFailure }.all { it.exceptionOrNull() is InsufficientFundsException })
        assertEquals(0, ledger.account(alice).balance)
        assertEquals(1_000, ledger.account(bob).balance)
        assertLedgerIsConsistent(expectedTotal = 0)
    }
}
