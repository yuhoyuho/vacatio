package com.yuhoyuho.staygate.core.quote

import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

data class QuoteResponse(
    val quoteId: String,
    val roomTypeId: String,
    val checkIn: String,
    val checkOut: String,
    val quantity: Int,
    val nightlyPrices: List<NightlyPrice>,
    val total: Long,
    val expiresAt: Instant,
) {
    companion object {
        fun of(quote: Quote) = QuoteResponse(
            quote.quoteId, quote.roomTypeId, quote.checkIn, quote.checkOut, quote.quantity, quote.nightlyPrices, quote.total, quote.expiresAt,
        )
    }
}

@RestController
class QuoteController(private val quotes: QuoteService) {

    @PostMapping("/quotes")
    @ResponseStatus(HttpStatus.CREATED)
    fun issue(@RequestBody request: QuoteRequest): QuoteResponse = QuoteResponse.of(quotes.issue(request))
}
