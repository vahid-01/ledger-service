package io.github.vahid01.ledger

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.util.UUID
import kotlin.test.assertEquals

@AutoConfigureMockMvc
class ApiTest : LedgerTestBase() {

    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var json: ObjectMapper

    private fun ResultActionsDsl.body(): JsonNode = json.readTree(andReturn().response.contentAsString)

    private fun open(name: String, allowNegative: Boolean = false): String =
        mvc.post("/accounts") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"$name","currency":"AUD","allowNegative":$allowNegative}"""
        }.andExpect { status { isCreated() } }.body()["id"].asText()

    private fun transfer(key: String?, from: String, to: String, amount: Long, currency: String = "AUD") =
        mvc.post("/transfers") {
            contentType = MediaType.APPLICATION_JSON
            if (key != null) header("Idempotency-Key", key)
            content = """{"debitAccountId":"$from","creditAccountId":"$to","amount":$amount,"currency":"$currency"}"""
        }

    @Test
    fun `open accounts, move money, read it back`() {
        val bank = open("bank", allowNegative = true)
        val alice = open("alice")

        val created = transfer("k-1", bank, alice, 1_500).andExpect { status { isCreated() } }.body()

        assertEquals(1_500, created["amount"].asLong())
        mvc.get("/accounts/$alice").andExpect {
            status { isOk() }
            jsonPath("$.balance") { value(1_500) }
            jsonPath("$.currency") { value("AUD") }
        }
        mvc.get("/accounts/$alice/entries").andExpect {
            status { isOk() }
            jsonPath("$.length()") { value(1) }
            jsonPath("$[0].direction") { value("CREDIT") }
            jsonPath("$[0].balanceAfter") { value(1_500) }
        }
        mvc.get("/transfers/${created["id"].asText()}").andExpect {
            status { isOk() }
            jsonPath("$.idempotencyKey") { value("k-1") }
        }
    }

    @Test
    fun `a retry answers 200 with the same transfer`() {
        val bank = open("bank", allowNegative = true)
        val alice = open("alice")

        val first = transfer("k-2", bank, alice, 100).andExpect { status { isCreated() } }.body()
        val second = transfer("k-2", bank, alice, 100).andExpect { status { isOk() } }.body()

        assertEquals(first["id"].asText(), second["id"].asText())
        mvc.get("/accounts/$alice").andExpect { jsonPath("$.balance") { value(100) } }
    }

    @Test
    fun `errors map to the right status`() {
        val bank = open("bank", allowNegative = true)
        val alice = open("alice")
        val bob = open("bob")
        transfer("k-3", bank, alice, 100).andExpect { status { isCreated() } }

        // same key, different body
        transfer("k-3", bank, alice, 101).andExpect {
            status { isConflict() }
            jsonPath("$.title") { value("IdempotencyConflict") }
        }
        // not enough money
        transfer("k-4", alice, bob, 500).andExpect {
            status { isUnprocessableEntity() }
            jsonPath("$.title") { value("InsufficientFunds") }
        }
        // wrong currency
        transfer("k-5", alice, bob, 10, "USD").andExpect { status { isUnprocessableEntity() } }
        // unknown account
        transfer("k-6", alice, UUID.randomUUID().toString(), 10).andExpect { status { isNotFound() } }
        mvc.get("/accounts/${UUID.randomUUID()}").andExpect { status { isNotFound() } }
        mvc.get("/transfers/${UUID.randomUUID()}").andExpect { status { isNotFound() } }
        // invalid input
        transfer(null, alice, bob, 10).andExpect { status { isBadRequest() } }
        transfer("k-7", alice, bob, 0).andExpect { status { isBadRequest() } }
        transfer("k-8", alice, alice, 10).andExpect { status { isBadRequest() } }
        mvc.post("/accounts") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"","currency":"AUD"}"""
        }.andExpect { status { isBadRequest() } }

        // none of the refused requests moved money
        mvc.get("/accounts/$alice").andExpect { jsonPath("$.balance") { value(100) } }
        mvc.get("/accounts/$bob").andExpect { jsonPath("$.balance") { value(0) } }
    }
}
