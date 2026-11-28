package com.kdongsu5509.notifications.concurrency

import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.kdongsu5509.notifications.adapter.out.persistence.SpringDataNotificationRepository
import com.kdongsu5509.notifications.application.port.out.ExternalMessagePort
import com.kdongsu5509.notifications.application.port.out.NotificationPersistencePort
import com.kdongsu5509.notifications.application.service.NotificationDeliveryFacade
import com.kdongsu5509.notifications.domain.MessageSendResult
import com.kdongsu5509.notifications.domain.Notification
import com.kdongsu5509.notifications.domain.NotificationMethod
import com.kdongsu5509.notifications.domain.NotificationStatus
import com.kdongsu5509.notifications.domain.NotificationTemplate
import com.kdongsu5509.notifications.domain.NotificationType
import com.kdongsu5509.notifications.domain.SMS
import com.kdongsu5509.notifications.event.NotificationEvent
import com.kdongsu5509.notifications.scheduler.NotificationRecoveryScheduler
import com.solapi.sdk.message.service.DefaultMessageService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.reset
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.whenever
import org.slf4j.MDC
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import java.sql.Timestamp
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@SpringBootTest(
    properties = [
        "notifications.recovery.fixed-delay-ms=86400000",
        "notifications.delivery.send-timeout=5s",
        "spring.datasource.hikari.maximum-pool-size=110",
        "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.format_sql=false",
        "logging.level.com.kdongsu5509=ERROR",
    ]
)
@ActiveProfiles("test")
@Import(NotificationDeliveryConcurrencyTest.FakeProviderConfig::class)
class NotificationDeliveryConcurrencyTest {

    @MockitoBean
    lateinit var firebaseMessaging: FirebaseMessaging

    @MockitoBean
    lateinit var firebaseApp: FirebaseApp

    @MockitoBean
    lateinit var defaultMessageService: DefaultMessageService

    @MockitoSpyBean
    lateinit var persistencePort: NotificationPersistencePort

    @Autowired
    private lateinit var facade: NotificationDeliveryFacade

    @Autowired
    private lateinit var scheduler: NotificationRecoveryScheduler

    @Autowired
    private lateinit var repository: SpringDataNotificationRepository

    @Autowired
    private lateinit var provider: CountingExternalMessagePort

    @Autowired
    private lateinit var jdbcTemplate: JdbcTemplate

    @BeforeEach
    fun setUp() {
        clean()
        printDatabase()
    }

    @AfterEach
    fun tearDown() = clean()

    @Test
    @DisplayName("PENDING 알림 1건을 100개 스레드가 동시에 선점하면 정확히 1개만 성공한다")
    fun claim_is_atomic() {
        val failures = mutableListOf<String>()

        repeat(CLAIM_ITERATIONS) { iteration ->
            clean()
            val id = requireNotNull(seed(UUID.randomUUID()).id)

            val results = race(List(CLAIM_THREADS) { { persistencePort.claimForDelivery(id) } })

            val winners = results.count { it.getOrNull() != null }
            val errors = results.mapNotNull { it.exceptionOrNull() }
            val status = statusOf(id)
            if (winners != 1 || errors.isNotEmpty() || status != NotificationStatus.PROCESSING) {
                failures += "#$iteration winners=$winners status=$status errors=${summarize(errors)}"
            }
        }

        report("S1 claim", CLAIM_ITERATIONS, failures, "threads=$CLAIM_THREADS")
        assertThat(failures).isEmpty()
    }

    @Test
    @DisplayName("FAILED 알림에 요청 경로와 복구 경로가 동시에 들어와도 발송은 1번이다")
    fun request_and_recovery_send_once_for_failed() {
        raceRequestAgainstRecovery("S2-A FAILED, 자연 경합", NotificationStatus.FAILED, forceBothToClaim = false)
    }

    @Test
    @DisplayName("두 경로가 모두 선점 직전에 도달하도록 강제해도 발송은 1번이다")
    fun request_and_recovery_send_once_when_both_claim() {
        raceRequestAgainstRecovery("S2-B FAILED, 선점 직전 동기화", NotificationStatus.FAILED, forceBothToClaim = true)
    }

    @Test
    @DisplayName("PENDING 알림에 두 경로가 동시에 들어와도 발송은 1번이다")
    fun request_and_recovery_send_once_for_pending() {
        raceRequestAgainstRecovery("S2-C PENDING, 자연 경합", NotificationStatus.PENDING, forceBothToClaim = false)
    }

    @Test
    @DisplayName("같은 eventId를 50개 스레드가 동시에 발송 요청하면 알림 1행, 발송 1번이다")
    fun duplicate_event_is_registered_and_sent_once() {
        val failures = mutableListOf<String>()
        val insertAttempts = mutableListOf<Int>()

        repeat(DUPLICATE_ITERATIONS) { iteration ->
            clean()
            val event = event(UUID.randomUUID())

            val results = race(List(DUPLICATE_THREADS) { { facade.deliver(event) } })

            insertAttempts += invocations("save").count { (it.arguments[0] as Notification).id == null }
            val rows = repository.findAll()
            val sends = provider.sends.size
            val errors = results.mapNotNull { it.exceptionOrNull() }
            if (rows.size != 1 || sends != 1 || errors.isNotEmpty() || rows.single().status != NotificationStatus.SENT) {
                failures += "#$iteration rows=${rows.size} sends=$sends " +
                    "statuses=${rows.map { it.status }} errors=${summarize(errors)}"
            }
        }

        report(
            "S3 duplicate", DUPLICATE_ITERATIONS, failures,
            "threads=$DUPLICATE_THREADS, INSERT 시도(반복당) min=${insertAttempts.min()} " +
                "avg=${"%.1f".format(insertAttempts.average())} max=${insertAttempts.max()}, " +
                "유니크 제약으로 막힌 INSERT 합계=${insertAttempts.sum() - DUPLICATE_ITERATIONS}"
        )
        assertThat(failures).isEmpty()
    }

    @Test
    @DisplayName("[경계] 발송 중인 알림의 updatedAt이 10분을 넘기면 복구 스케줄러가 한 번 더 발송한다")
    fun long_running_send_is_sent_twice() {
        val eventId = UUID.randomUUID()
        val event = event(eventId)
        val sends = sendCountWhenSchedulerRunsDuringSend(
            request = { facade.deliver(event) },
            whileSending = { age(idOf(eventId), minutes = 11) },
        )

        println("[CONCURRENCY] S4-A 발송 시작 후 11분 경과: sends=$sends, status=${statusOf(idOf(eventId))}")
        assertThat(sends).isEqualTo(2)
    }

    @Test
    @DisplayName("[경계] 발송 중인 알림의 updatedAt이 9분이면 복구 스케줄러는 다시 발송하지 않는다")
    fun send_under_threshold_is_sent_once() {
        val eventId = UUID.randomUUID()
        val event = event(eventId)

        val sends = sendCountWhenSchedulerRunsDuringSend(
            request = { facade.deliver(event) },
            whileSending = { age(idOf(eventId), minutes = 9) },
        )

        println("[CONCURRENCY] S4-B 발송 시작 후 9분 경과: sends=$sends, status=${statusOf(idOf(eventId))}")
        assertThat(sends).isEqualTo(1)
    }

    @Test
    @DisplayName("[경계] 선점은 updatedAt을 갱신하므로, 오래된 알림도 선점 직후에는 다시 발송되지 않는다")
    fun old_row_is_sent_once_right_after_claim() {
        val eventId = UUID.randomUUID()
        val id = requireNotNull(seed(eventId, NotificationStatus.FAILED).id)
        age(id, minutes = 11)
        val before = updatedAtOf(id)
        var duringSend: LocalDateTime? = null

        val sends = sendCountWhenSchedulerRunsDuringSend(
            request = { facade.deliver(event(eventId)) },
            whileSending = { duringSend = updatedAtOf(id) },
        )

        println("[CONCURRENCY] S4-C 선점 직후: updatedAt 선점 전=$before, 선점 후=$duringSend, sends=$sends")
        assertThat(duringSend).isAfter(before.plusMinutes(10))
        assertThat(sends).isEqualTo(1)
        assertThat(statusOf(id)).isEqualTo(NotificationStatus.SENT)
    }

    @Test
    @DisplayName("[경계] 발송이 제한 시간을 넘기면 UNKNOWN으로 기록되고 복구 스케줄러가 다시 발송하지 않는다")
    fun timed_out_send_is_not_resent() {
        val eventId = UUID.randomUUID()
        val release = CountDownLatch(1)
        provider.onSend = { release.await(30, TimeUnit.SECONDS) }

        try {
            facade.deliver(event(eventId))
            val id = idOf(eventId)
            val statusAfterTimeout = statusOf(id)
            age(id, minutes = 11)
            scheduler.recoverStalledNotifications()

            println("[CONCURRENCY] S4-D 제한 시간 초과: status=$statusAfterTimeout, sends=${provider.sends.size}")
            assertThat(statusAfterTimeout).isEqualTo(NotificationStatus.UNKNOWN)
            assertThat(statusOf(id)).isEqualTo(NotificationStatus.UNKNOWN)
            assertThat(provider.sends).hasSize(1)
        } finally {
            release.countDown()
        }
    }

    private fun raceRequestAgainstRecovery(label: String, initial: NotificationStatus, forceBothToClaim: Boolean) {
        val failures = mutableListOf<String>()
        val claimCalls = mutableMapOf<Int, Int>()
        val winners = mutableMapOf<String, Int>()

        repeat(RACE_ITERATIONS) { iteration ->
            clean()
            val eventId = UUID.randomUUID()
            val id = requireNotNull(seed(eventId, initial).id)
            val event = event(eventId)
            if (forceBothToClaim) {
                val barrier = CyclicBarrier(2)
                doAnswer {
                    barrier.await(10, TimeUnit.SECONDS)
                    it.callRealMethod()
                }.whenever(persistencePort).claimForDelivery(any())
            }

            val request = { onThreadNamed("request") { facade.deliver(event) } }
            val recovery = { onThreadNamed("recovery") { facade.redeliver(id) } }
            val results = race(if (iteration % 2 == 0) listOf(request, recovery) else listOf(recovery, request))

            claimCalls.merge(invocations("claimForDelivery").size, 1, Int::plus)
            provider.sends.forEach { winners.merge(it, 1, Int::plus) }
            val sends = provider.sends.size
            val errors = results.mapNotNull { it.exceptionOrNull() }
            val status = statusOf(id)
            if (sends != 1 || errors.isNotEmpty() || status != NotificationStatus.SENT) {
                failures += "#$iteration sends=$sends status=$status errors=${summarize(errors)}"
            }
        }

        report(label, RACE_ITERATIONS, failures, "선점 호출 수별 반복={$claimCalls}, 발송한 경로={$winners}")
        assertThat(failures).isEmpty()
        if (forceBothToClaim) assertThat(claimCalls).containsOnlyKeys(2)
    }

    private fun sendCountWhenSchedulerRunsDuringSend(request: () -> Unit, whileSending: () -> Unit): Int {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        provider.onSend = { call ->
            if (call == 1) {
                entered.countDown()
                check(release.await(30, TimeUnit.SECONDS)) { "첫 발송이 풀리지 않았습니다." }
            }
        }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val first = pool.submit(request)
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue()
            whileSending()
            scheduler.recoverStalledNotifications()
            release.countDown()
            first.get(10, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
        return provider.sends.size
    }

    private fun <T> race(tasks: List<() -> T>): List<Result<T>> {
        val pool = Executors.newFixedThreadPool(tasks.size)
        val ready = CountDownLatch(tasks.size)
        val start = CountDownLatch(1)
        try {
            val futures = tasks.map { task ->
                pool.submit<Result<T>> {
                    ready.countDown()
                    start.await()
                    runCatching(task)
                }
            }
            check(ready.await(30, TimeUnit.SECONDS)) { "스레드가 준비되지 않았습니다." }
            start.countDown()
            return futures.map { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun onThreadNamed(name: String, block: () -> Unit) {
        MDC.putCloseable(DELIVERY_PATH, name).use { block() }
    }

    private fun seed(eventId: UUID, status: NotificationStatus = NotificationStatus.PENDING): Notification {
        val pending = persistencePort.save(
            Notification.request(
                dedupeKey = Notification.dedupeKeyOf(eventId, NotificationMethod.SMS),
                targetIdentifier = PHONE,
                method = NotificationMethod.SMS,
                rendered = NotificationTemplate.render(NotificationType.ARRIVAL, SENDER, PLACE),
                bodyOverride = BODY,
            )
        )
        val seeded = when (status) {
            NotificationStatus.PENDING -> pending
            NotificationStatus.FAILED -> persistencePort.save(pending.markFailed("이전 발송 실패"))
            else -> error("지원하지 않는 초기 상태: $status")
        }
        reset(persistencePort)
        return seeded
    }

    private fun event(eventId: UUID) = NotificationEvent(
        eventId = eventId,
        senderNickname = SENDER,
        senderId = UUID.randomUUID(),
        notificationMethod = NotificationMethod.SMS,
        targetIdentifier = PHONE,
        type = NotificationType.ARRIVAL,
        extraData = PLACE + ("body" to BODY),
    )

    private fun idOf(eventId: UUID): Long = requireNotNull(
        repository.findByDedupeKey(Notification.dedupeKeyOf(eventId, NotificationMethod.SMS))?.id
    )

    private fun statusOf(id: Long): NotificationStatus = repository.findById(id).orElseThrow().status

    private fun updatedAtOf(id: Long): LocalDateTime = repository.findById(id).orElseThrow().updatedAt

    private fun age(id: Long, minutes: Long) {
        val past = LocalDateTime.now().minusMinutes(minutes).truncatedTo(ChronoUnit.MICROS)
        val updated = jdbcTemplate.update(
            "update notification set updated_at = ? where id = ?", Timestamp.valueOf(past), id
        )
        check(updated == 1)
    }

    private fun invocations(method: String) =
        mockingDetails(persistencePort).invocations.filter { it.method.name == method }

    private fun clean() {
        reset(persistencePort)
        repository.deleteAllInBatch()
        provider.reset()
    }

    private fun summarize(errors: List<Throwable>): Map<String, Int> =
        errors.groupingBy { "${it.javaClass.simpleName}: ${it.message?.take(200)}" }.eachCount()

    private fun report(label: String, iterations: Int, failures: List<String>, detail: String) {
        println("[CONCURRENCY] $label: ${iterations - failures.size}/$iterations 성공, $detail")
        failures.take(10).forEach { println("[CONCURRENCY]   실패 $it") }
    }

    private fun printDatabase() {
        jdbcTemplate.dataSource!!.connection.use {
            println(
                "[CONCURRENCY] DB=${it.metaData.databaseProductName} ${it.metaData.databaseProductVersion}, " +
                    "isolation=${it.transactionIsolation}"
            )
        }
    }

    @TestConfiguration
    class FakeProviderConfig {
        @Bean
        @Primary
        fun countingExternalMessagePort() = CountingExternalMessagePort()
    }

    class CountingExternalMessagePort : ExternalMessagePort {
        val sends = ConcurrentLinkedQueue<String>()
        private val calls = AtomicInteger()

        @Volatile
        var onSend: (Int) -> Unit = {}

        override fun send(sms: SMS): MessageSendResult {
            val call = calls.incrementAndGet()
            sends += MDC.get(DELIVERY_PATH) ?: "unspecified"
            onSend(call)
            return MessageSendResult.success("fake-$call")
        }

        override fun sendMultiple(multiSMS: List<SMS>): List<MessageSendResult> = multiSMS.map(::send)

        override fun findStatus(providerMessageId: String): MessageSendResult? = null

        fun reset() {
            sends.clear()
            calls.set(0)
            onSend = {}
        }
    }

    companion object {
        private const val CLAIM_THREADS = 100
        private const val CLAIM_ITERATIONS = 50
        private const val RACE_ITERATIONS = 100
        private const val DUPLICATE_THREADS = 50
        private const val DUPLICATE_ITERATIONS = 50

        private const val DELIVERY_PATH = "deliveryPath"
        private const val PHONE = "01000000000"
        private const val SENDER = "보낸이"
        private const val BODY = "도착했어요"
        private val PLACE = mapOf(NotificationTemplate.PLACE_NAME_KEY to "학교")

        @JvmStatic
        @DynamicPropertySource
        fun datasource(registry: DynamicPropertyRegistry) {
            val mysqlUrl = System.getenv("IMHERE_CONCURRENCY_MYSQL_URL")
            if (mysqlUrl == null) {
                registry.add("spring.datasource.url") {
                    "jdbc:h2:mem:notification-concurrency;MODE=MySQL;DB_CLOSE_DELAY=-1"
                }
                return
            }
            registry.add("spring.datasource.url") { mysqlUrl }
            registry.add("spring.datasource.username") { System.getenv("IMHERE_CONCURRENCY_MYSQL_USER") ?: "root" }
            registry.add("spring.datasource.password") { System.getenv("IMHERE_CONCURRENCY_MYSQL_PASSWORD") ?: "" }
            registry.add("spring.datasource.driver-class-name") { "com.mysql.cj.jdbc.Driver" }
            registry.add("spring.jpa.database-platform") { "org.hibernate.dialect.MySQLDialect" }
            registry.add("spring.jpa.hibernate.ddl-auto") { "none" }
        }
    }
}
