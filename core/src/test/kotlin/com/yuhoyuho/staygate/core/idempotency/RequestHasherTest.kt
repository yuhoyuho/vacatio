package com.yuhoyuho.staygate.core.idempotency

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class RequestHasherTest {

    @Test
    fun `같은 필드 값이면 넘기는 순서와 관계없이 같은 해시다`() {
        val a = RequestHasher.hash(linkedMapOf("quoteId" to "q1", "roomTypeId" to "deluxe", "quantity" to 1))
        val b = RequestHasher.hash(linkedMapOf("quantity" to 1, "roomTypeId" to "deluxe", "quoteId" to "q1"))

        assertThat(a).isEqualTo(b)
    }

    @Test
    fun `값이 하나라도 다르면 다른 해시다`() {
        val base = RequestHasher.hash(mapOf("quoteId" to "q1", "quantity" to 1))

        assertThat(RequestHasher.hash(mapOf("quoteId" to "q2", "quantity" to 1))).isNotEqualTo(base)
        assertThat(RequestHasher.hash(mapOf("quoteId" to "q1", "quantity" to 2))).isNotEqualTo(base)
    }

    @Test
    fun `null과 빈 문자열은 다른 값이다`() {
        val withNull = RequestHasher.hash(mapOf("quoteId" to "q1", "roomTypeId" to null))
        val withEmpty = RequestHasher.hash(mapOf("quoteId" to "q1", "roomTypeId" to ""))

        assertThat(withNull).isNotEqualTo(withEmpty)
    }

    @Test
    fun `구분자를 값에 넣어 다른 요청을 같은 해시로 만들 수 없다`() {
        val a = RequestHasher.hash(mapOf("a" to "x;b:1:y"))
        val b = RequestHasher.hash(mapOf("a" to "x", "b" to "y"))

        assertThat(a).isNotEqualTo(b)
    }

    @Test
    fun `해시는 SHA-256 16진수 64자다`() {
        assertThat(RequestHasher.hash(mapOf("quoteId" to "q1"))).hasSize(64).matches("[0-9a-f]+")
    }
}
