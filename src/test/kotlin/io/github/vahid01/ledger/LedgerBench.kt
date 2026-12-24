package io.github.vahid01.ledger

import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.LongAdder
import kotlin.random.Random

/**
 * Throughput of LedgerService.post against the embedded PostgreSQL. Run with `./gradlew bench`.
 * No HTTP and no network: it measures the service and the database on one machine.
 */
@Tag("bench")
class LedgerBench : LedgerTestBase() {

    @Test
    fun throughput() {
        for ((accounts, threads) in listOf(1_000 to 1, 1_000 to 8, 1_000 to 16, 2 to 16)) run(accounts, threads)
    }

    private fun run(accountCount: Int, threads: Int, seconds: Long = 10) {
        cleanDatabase()
        val bank = bank()
        val accounts = (1..accountCount).map {
            val a = ledger.openAccount("acc-$it", "AUD")
            ledger.post(TransferCommand(key(), bank.id, a.id, 1_000_000_000, "AUD"))
            a.id
        }
        val posted = LongAdder()
        val latencies = Array(threads) { ArrayList<Long>(1 shl 16) }
        val pool = Executors.newFixedThreadPool(threads)
        val warmUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        val end = warmUntil + TimeUnit.SECONDS.toNanos(seconds)
        repeat(threads) { t ->
            pool.submit {
                val random = Random(t)
                while (true) {
                    val from = accounts[random.nextInt(accounts.size)]
                    var to = accounts[random.nextInt(accounts.size)]
                    while (to == from) to = accounts[random.nextInt(accounts.size)]
                    val start = System.nanoTime()
                    if (start >= end) break
                    ledger.post(TransferCommand(key(), from, to, 1, "AUD"))
                    val now = System.nanoTime()
                    if (start >= warmUntil) { posted.increment(); latencies[t].add(now - start) }
                }
            }
        }
        pool.shutdown()
        pool.awaitTermination(seconds + 60, TimeUnit.SECONDS)
        val all = latencies.flatMap { it }.sorted()
        fun pct(p: Double) = all[((all.size - 1) * p).toInt()] / 1_000_000.0
        println(
            "BENCH accounts=%d threads=%d -> %,d transfers/s, p50 %.2f ms, p99 %.2f ms".format(
                accountCount, threads, posted.sum() / seconds, pct(0.50), pct(0.99),
            ),
        )
    }
}
