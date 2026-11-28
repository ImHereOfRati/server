package com.kdongsu5509.notifications.application.service

import com.kdongsu5509.notifications.exception.ProviderCallTimeoutException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ProviderCallDeadlineTest {

    private val deadline = ProviderCallDeadline(Duration.ofMillis(500))

    @AfterEach
    fun tearDown() {
        MDC.clear()
        deadline.destroy()
    }

    @Test
    @DisplayName("제한 시간 안에 끝나면 호출 결과를 그대로 돌려준다")
    fun returns_result_within_deadline() {
        assertThat(deadline.call { "ok" }).isEqualTo("ok")
    }

    @Test
    @DisplayName("호출이 던진 예외는 감싸지 않고 그대로 올려보낸다")
    fun propagates_original_error() {
        // given
        val error = IllegalStateException("공급사 오류")

        // when & then
        assertThatThrownBy { deadline.call { throw error } }.isSameAs(error)
    }

    @Test
    @DisplayName("제한 시간을 넘기면 시간 초과 예외를 던지고 발송 스레드를 중단시킨다")
    fun interrupts_call_after_deadline() {
        // given
        val interrupted = CountDownLatch(1)

        // when
        assertThatThrownBy {
            deadline.call {
                try {
                    Thread.sleep(30_000)
                } catch (error: InterruptedException) {
                    interrupted.countDown()
                    throw error
                }
            }
        }.isInstanceOf(ProviderCallTimeoutException::class.java)

        // then
        assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue()
    }

    @Test
    @DisplayName("호출한 스레드의 로그 컨텍스트를 발송 스레드에 넘긴다")
    fun passes_log_context() {
        // given
        MDC.put("traceId", "trace-1")

        // when
        val traceId = deadline.call { MDC.get("traceId") }

        // then
        assertThat(traceId).isEqualTo("trace-1")
    }

    @Test
    @DisplayName("제한 시간이 0이거나 5분을 넘으면 생성할 수 없다")
    fun rejects_invalid_timeout() {
        assertThatThrownBy { ProviderCallDeadline(Duration.ZERO) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { ProviderCallDeadline(Duration.ofMinutes(5).plusSeconds(1)) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
