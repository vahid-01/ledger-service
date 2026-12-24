package io.github.vahid01.ledger

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class OutboxRelayTest : LedgerTestBase() {

    @Autowired lateinit var relay: OutboxRelay
    @Autowired lateinit var json: ObjectMapper

    private class Recorder : EventPublisher {
        val events: MutableList<OutboxEvent> = Collections.synchronizedList(mutableListOf())
        override fun publish(events: List<OutboxEvent>) {
            this.events += events
        }
    }

    private fun drain(target: EventPublisher) {
        while (relay.relayOnce(target) > 0) Unit
    }

    @Test
    fun `every posted transfer has one event with the transfer in it`() {
        val alice = accountWith(1_000)
        val bob = accountWith(0)
        val transfer = ledger.post(TransferCommand(key(), alice.id, bob.id, 250, "AUD", "invoice 7")).transfer
        val recorder = Recorder()

        drain(recorder)

        val event = recorder.events.single { it.eventId == transfer.id }
        assertEquals(TRANSFER_POSTED, event.type)
        assertEquals(transfer.id.toString(), event.key)
        val payload: TransferPosted = json.readValue(event.payload)
        assertEquals(transfer.id, payload.transferId)
        assertEquals(alice.id, payload.debitAccountId)
        assertEquals(bob.id, payload.creditAccountId)
        assertEquals(250, payload.amount)
        assertEquals("AUD", payload.currency)
        assertEquals("invoice 7", payload.reference)
    }

    @Test
    fun `a retried or rejected request adds no event`() {
        val alice = accountWith(1_000)
        val bob = accountWith(0)
        val command = TransferCommand(key(), alice.id, bob.id, 250, "AUD")
        ledger.post(command)
        val events = count("outbox")

        ledger.post(command)
        assertThrows<InsufficientFundsException> { ledger.post(TransferCommand(key(), alice.id, bob.id, 5_000, "AUD")) }

        assertEquals(events, count("outbox"))
    }

    @Test
    fun `published events are not sent again`() {
        accountWith(1_000)
        accountWith(500)
        val first = Recorder()
        drain(first)
        assertEquals(2, first.events.size)
        assertEquals(0, relay.pending())

        val second = Recorder()
        drain(second)

        assertEquals(0, second.events.size)
    }

    @Test
    fun `when publishing fails the events stay in the outbox and go out on the next pass`() {
        accountWith(1_000)
        accountWith(500)

        assertThrows<IllegalStateException> { relay.relayOnce { error("broker is down") } }

        assertEquals(2, relay.pending())
        assertNull(jdbc.sql("SELECT max(published_at) FROM outbox").query(java.sql.Timestamp::class.java).optional().orElse(null))
        val recorder = Recorder()
        drain(recorder)
        assertEquals(2, recorder.events.size)
        assertEquals(0, relay.pending())
        assertNotNull(jdbc.sql("SELECT min(published_at) FROM outbox").query(java.sql.Timestamp::class.java).single())
    }

    @Test
    fun `events go out in the order the transfers were posted`() {
        val bank = bank()
        val alice = ledger.openAccount("alice", "AUD")
        val posted = (1..25).map { ledger.post(TransferCommand(key(), bank.id, alice.id, it.toLong(), "AUD")).transfer.id }
        val recorder = Recorder()

        drain(recorder)

        assertEquals(posted, recorder.events.map { it.eventId })
    }

    @Test
    fun `two relays running at once never publish the same event twice`() {
        val bank = bank()
        val alice = ledger.openAccount("alice", "AUD")
        repeat(300) { ledger.post(TransferCommand(key(), bank.id, alice.id, 1, "AUD")) }
        val recorder = Recorder()
        val start = CountDownLatch(1)
        // A slow publisher keeps each batch locked long enough for the relays to overlap.
        val slow = EventPublisher { events -> Thread.sleep(20); recorder.publish(events) }
        val pool = Executors.newFixedThreadPool(4)

        val workers = (1..4).map {
            pool.submit {
                start.await()
                var idle = 0
                // Another relay may hold every remaining row for a moment, so one empty pass is not the end.
                while (idle < 20) if (relay.relayOnce(slow) == 0) { idle++; Thread.sleep(10) } else idle = 0
            }
        }
        start.countDown()
        workers.forEach { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()

        assertEquals(300, recorder.events.size)
        assertEquals(300, recorder.events.map { it.eventId }.distinct().size)
        assertEquals(0, relay.pending())
    }
}
