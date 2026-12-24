package io.github.vahid01.ledger

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.util.UUID

/** One real PostgreSQL server for the whole test run. It is a normal postgres process, not a mock. */
object TestPostgres {
    val server: EmbeddedPostgres by lazy { EmbeddedPostgres.builder().start() }
    val url: String get() = server.getJdbcUrl("postgres", "postgres")
}

@SpringBootTest(properties = ["ledger.outbox.relay.enabled=false"])
abstract class LedgerTestBase {

    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var jdbc: JdbcClient

    @BeforeEach
    fun cleanDatabase() {
        jdbc.sql("TRUNCATE outbox, entry, transfer, account RESTART IDENTITY CASCADE").update()
    }

    /** An account that may go negative: the source of money in the tests. */
    fun bank(currency: String = "AUD") = ledger.openAccount("bank", currency, allowNegative = true)

    fun accountWith(balance: Long, currency: String = "AUD", name: String = "customer"): Account {
        val account = ledger.openAccount(name, currency)
        if (balance > 0) ledger.post(TransferCommand(key(), bank(currency).id, account.id, balance, currency))
        return ledger.account(account.id)
    }

    fun key(): String = UUID.randomUUID().toString()

    fun count(table: String): Long = jdbc.sql("SELECT count(*) FROM $table").query(Long::class.java).single()

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun database(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url") { TestPostgres.url }
            registry.add("spring.datasource.username") { "postgres" }
            registry.add("spring.datasource.password") { "postgres" }
        }
    }
}
