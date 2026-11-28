package com.kdongsu5509.notifications.application.service

import com.kdongsu5509.notifications.exception.ProviderCallTimeoutException
import org.slf4j.MDC
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private val MAX_SEND_TIMEOUT: Duration = Duration.ofMinutes(5)

@Component
class ProviderCallDeadline(
    @Value("\${notifications.delivery.send-timeout:2m}") private val timeout: Duration,
) : DisposableBean {

    init {
        require(timeout.isPositive && timeout <= MAX_SEND_TIMEOUT) {
            "notifications.delivery.send-timeout은 0보다 크고 $MAX_SEND_TIMEOUT 이하여야 합니다: $timeout"
        }
    }

    private val executor = Executors.newVirtualThreadPerTaskExecutor()

    fun <T> call(block: () -> T): T {
        val logContext = MDC.getCopyOfContextMap()
        val future = executor.submit(Callable {
            logContext?.let(MDC::setContextMap)
            block()
        })

        return try {
            future.get(timeout.toNanos(), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            throw ProviderCallTimeoutException(timeout)
        } catch (error: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw error
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        }
    }

    override fun destroy() {
        executor.shutdownNow()
    }
}
