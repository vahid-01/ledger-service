package io.github.vahid01.ledger

import org.apache.kafka.clients.producer.ProducerRecord
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.TimeUnit

@ConfigurationProperties("ledger.outbox")
data class OutboxProperties(
    /** Kafka topic for ledger events. */
    val topic: String = "ledger.transfers",
    /** Rows claimed per relay pass. */
    val batchSize: Int = 200,
    /** How long one batch may wait for broker acknowledgements. */
    val sendTimeoutMs: Long = 30_000,
)

data class OutboxEvent(val id: Long, val eventId: UUID, val type: String, val key: String, val payload: String)

/** Where outbox events go. Returns only after the broker has acknowledged every event, or throws. */
fun interface EventPublisher {
    fun publish(events: List<OutboxEvent>)
}

@Component
@ConditionalOnProperty("ledger.outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
class KafkaEventPublisher(
    private val kafka: KafkaTemplate<String, String>,
    private val props: OutboxProperties,
) : EventPublisher {

    override fun publish(events: List<OutboxEvent>) {
        val sends = events.map { e ->
            val record = ProducerRecord(props.topic, e.key, e.payload)
            record.headers().add("event-id", e.eventId.toString().toByteArray())
            record.headers().add("event-type", e.type.toByteArray())
            kafka.send(record)
        }
        // Wait for every acknowledgement. One failure fails the batch and the rows stay unpublished.
        sends.forEach { it.get(props.sendTimeoutMs, TimeUnit.MILLISECONDS) }
    }
}

/**
 * Moves outbox rows to the publisher.
 *
 * One pass = one transaction: claim a batch with FOR UPDATE SKIP LOCKED, publish it, mark it published.
 * If publishing fails, the transaction rolls back and the rows are picked up again later. If the process
 * dies after the broker acknowledged but before the commit, the batch is sent again.
 * So delivery is at-least-once, and consumers must dedupe on the event id.
 *
 * SKIP LOCKED lets several instances run the relay at once without sending the same row twice,
 * but then events are not published in strict id order.
 */
@Component
class OutboxRelay(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val publisher: EventPublisher?,
    private val props: OutboxProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Publishes one batch. Returns the number of events published. */
    fun relayOnce(): Int = relayOnce(checkNotNull(publisher) { "No EventPublisher configured" })

    fun relayOnce(target: EventPublisher): Int = tx.execute {
        val batch = jdbc.sql(
            """
            SELECT id, event_id, event_type, event_key, payload FROM outbox
            WHERE published_at IS NULL ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED
            """,
        ).param(props.batchSize).query { rs, _ ->
            OutboxEvent(
                rs.getLong("id"), rs.getObject("event_id", UUID::class.java),
                rs.getString("event_type"), rs.getString("event_key"), rs.getString("payload"),
            )
        }.list()
        if (batch.isNotEmpty()) {
            target.publish(batch)
            jdbc.sql("UPDATE outbox SET published_at = now() WHERE id = ANY (?)")
                .param(batch.map { it.id }.toTypedArray())
                .update()
        }
        batch.size
    }!!

    fun pending(): Long = jdbc.sql("SELECT count(*) FROM outbox WHERE published_at IS NULL").query(Long::class.java).single()

    @Scheduled(fixedDelayString = "\${ledger.outbox.relay.delay-ms:200}")
    fun scheduled() {
        if (publisher == null) return
        try {
            // Drain: keep going while full batches come back.
            while (relayOnce() == props.batchSize) Unit
        } catch (e: Exception) {
            log.warn("Outbox relay pass failed, will retry: {}", e.toString())
        }
    }
}
