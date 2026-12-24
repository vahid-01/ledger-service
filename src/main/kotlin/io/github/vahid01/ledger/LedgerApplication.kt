package io.github.vahid01.ledger

import org.apache.kafka.clients.admin.NewTopic
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.kafka.config.TopicBuilder
import org.springframework.scheduling.annotation.EnableScheduling

@SpringBootApplication
@EnableConfigurationProperties(OutboxProperties::class)
class LedgerApplication

/** The background relay. Switch it off (ledger.outbox.relay.enabled=false) to run without Kafka. */
@Configuration
@EnableScheduling
@ConditionalOnProperty("ledger.outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
class RelaySchedule {
    /** Created on start if it is missing. Production topics should be sized by whoever runs the cluster. */
    @Bean
    fun ledgerTopic(props: OutboxProperties): NewTopic = TopicBuilder.name(props.topic).partitions(3).replicas(1).build()
}

fun main(args: Array<String>) {
    runApplication<LedgerApplication>(*args)
}
