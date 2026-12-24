package io.github.vahid01.ledger

import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Positive
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.MissingRequestHeaderException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.servlet.support.ServletUriComponentsBuilder
import java.util.UUID

data class OpenAccountRequest(
    @field:NotBlank val name: String?,
    @field:NotBlank val currency: String?,
    val allowNegative: Boolean = false,
)

data class TransferRequest(
    @field:NotNull val debitAccountId: UUID?,
    @field:NotNull val creditAccountId: UUID?,
    @field:NotNull @field:Positive val amount: Long?,
    @field:NotBlank val currency: String?,
    val reference: String? = null,
)

@RestController
class LedgerController(private val ledger: LedgerService) {

    @PostMapping("/accounts")
    fun openAccount(@Valid @RequestBody body: OpenAccountRequest): ResponseEntity<Account> {
        val account = ledger.openAccount(body.name!!, body.currency!!, body.allowNegative)
        val location = ServletUriComponentsBuilder.fromCurrentRequest().path("/{id}").buildAndExpand(account.id).toUri()
        return ResponseEntity.created(location).body(account)
    }

    @GetMapping("/accounts/{id}")
    fun account(@PathVariable id: UUID): Account = ledger.account(id)

    @GetMapping("/accounts/{id}/entries")
    fun entries(
        @PathVariable id: UUID,
        @RequestParam(defaultValue = "0") afterId: Long,
        @RequestParam(defaultValue = "100") limit: Int,
    ): List<Entry> = ledger.entries(id, afterId, limit)

    /** 201 when the money moved now, 200 when this key was already processed (a retry). */
    @PostMapping("/transfers")
    fun post(
        @RequestHeader("Idempotency-Key") idempotencyKey: String,
        @Valid @RequestBody body: TransferRequest,
    ): ResponseEntity<Transfer> {
        val result = ledger.post(
            TransferCommand(
                idempotencyKey = idempotencyKey,
                debitAccountId = body.debitAccountId!!,
                creditAccountId = body.creditAccountId!!,
                amount = body.amount!!,
                currency = body.currency!!,
                reference = body.reference,
            ),
        )
        return ResponseEntity.status(if (result.replayed) HttpStatus.OK else HttpStatus.CREATED).body(result.transfer)
    }

    @GetMapping("/transfers/{id}")
    fun transfer(@PathVariable id: UUID): Transfer = ledger.transfer(id)
}

@RestControllerAdvice
class ApiErrors {

    @ExceptionHandler(LedgerException::class)
    fun ledger(e: LedgerException): ProblemDetail {
        val status = when (e) {
            is InvalidRequestException -> HttpStatus.BAD_REQUEST
            is AccountNotFoundException, is TransferNotFoundException -> HttpStatus.NOT_FOUND
            is IdempotencyConflictException -> HttpStatus.CONFLICT
            is CurrencyMismatchException, is InsufficientFundsException -> HttpStatus.UNPROCESSABLE_ENTITY
        }
        return ProblemDetail.forStatusAndDetail(status, e.message ?: status.reasonPhrase).apply {
            title = e::class.simpleName!!.removeSuffix("Exception")
        }
    }

    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun invalidBody(e: MethodArgumentNotValidException): ProblemDetail {
        val detail = e.bindingResult.fieldErrors.joinToString("; ") { "${it.field} ${it.defaultMessage}" }
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, detail).apply { title = "InvalidRequest" }
    }

    @ExceptionHandler(MissingRequestHeaderException::class)
    fun missingHeader(e: MissingRequestHeaderException): ProblemDetail =
        ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Header ${e.headerName} is required")
            .apply { title = "InvalidRequest" }
}
