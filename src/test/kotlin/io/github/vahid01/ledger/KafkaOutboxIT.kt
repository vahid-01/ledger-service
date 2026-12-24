package io.github.vahid01.ledger

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.apache.kafka.clients.admin.AdminClient
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.common.serialization.StringDeserializer
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.kafka.KafkaContainer
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/**
 * The outbox against a real Kafka broker. Needs Docker, so it is skipped where Docker is missing;
 * the CI workflow fails if it did not run.
 */
@Testcontainers(disabledWithoutDocker = true)
class KafkaOutboxIT : LedgerTestBase() {

    @Autowired lateinit var relay: OutboxRelay
    @Autowired lateinit var kafka: KafkaTemplate<String, String>
    @Autowired lateinit var props: OutboxProperties
    @Autowired lateinit var json: ObjectMapper

    @Test
    fun `posted transfers arrive on the topic, once each, with their event id`() {
        val bank = bank()
        val alice = ledger.openAccount("alice", "AUD")
        val posted = (1..20).map { ledger.post(TransferCommand(key(), bank.id, alice.id, it.toLong(), "AUD")).transfer }
        val publisher = KafkaEventPublisher(kafka, props)
        // Create the topic first: a first send to a missing topic can time out while the broker creates it.
        AdminClient.create(mapOf<String, Any>(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to broker.bootstrapServers)).use {
            it.createTopics(listOf(NewTopic(props.topic, 1, 1.toShort()))).all().get(30, TimeUnit.SECONDS)
        }

        while (relay.relayOnce(publisher) > 0) Unit
        // A second pass must find nothing to send.
        assertEquals(0, relay.relayOnce(publisher))

        val received = mutableMapOf<UUID, TransferPosted>()
        var records = 0
        consumer().use { consumer ->
            consumer.subscribe(listOf(props.topic))
            val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
            while (received.size < posted.size && System.nanoTime() < deadline) {
                for (record in consumer.poll(Duration.ofMillis(500))) {
                    records++
                    val event: TransferPosted = json.readValue(record.value())
                    assertEquals(event.eventId.toString(), String(record.headers().lastHeader("event-id").value()))
                    assertEquals(TRANSFER_POSTED, String(record.headers().lastHeader("event-type").value()))
                    assertEquals(event.transferId.toString(), record.key())
                    received[event.eventId] = event
                }
            }
        }

        assertEquals(posted.map { it.id }.toSet(), received.keys)
        assertEquals(posted.size, records)
        posted.forEach { assertEquals(it.amount, received.getValue(it.id).amount) }
    }

    private fun consumer() = KafkaConsumer<String, String>(
        mapOf(
            ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to broker.bootstrapServers,
            ConsumerConfig.GROUP_ID_CONFIG to "it-${UUID.randomUUID()}",
            ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "earliest",
            ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG to StringDeserializer::class.java,
            ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG to StringDeserializer::class.java,
        ),
    )

    companion object {
        @Container
        @JvmStatic
        val broker: KafkaContainer = KafkaContainer("apache/kafka:3.9.0")
            // Kafka 3.9 also advertises the controller listener and refuses 0.0.0.0 there,
            // so bind the controller to localhost (it is only used inside the container).
            .withEnv(
                "KAFKA_LISTENERS",
                "PLAINTEXT://0.0.0.0:9092,BROKER://0.0.0.0:9093,CONTROLLER://localhost:9094",
            )

        @JvmStatic
        @DynamicPropertySource
        fun kafka(registry: DynamicPropertyRegistry) {
            registry.add("spring.kafka.bootstrap-servers") { broker.bootstrapServers }
        }
    }
}
