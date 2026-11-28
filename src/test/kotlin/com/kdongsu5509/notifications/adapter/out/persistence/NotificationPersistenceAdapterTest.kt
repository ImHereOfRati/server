package com.kdongsu5509.notifications.adapter.out.persistence

import com.common.testsupport.PersistenceTestSupport
import com.kdongsu5509.notifications.application.port.out.NotificationPersistencePort
import com.kdongsu5509.notifications.domain.Notification
import com.kdongsu5509.notifications.domain.NotificationMethod
import com.kdongsu5509.notifications.domain.NotificationStatus
import com.kdongsu5509.notifications.domain.NotificationTemplate
import com.kdongsu5509.notifications.domain.NotificationType
import jakarta.persistence.EntityManager
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.Timestamp
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

class NotificationPersistenceAdapterTest : PersistenceTestSupport() {

    @Autowired
    private lateinit var port: NotificationPersistencePort

    @Autowired
    private lateinit var repository: SpringDataNotificationRepository

    @Autowired
    private lateinit var mapper: NotificationMapper

    @Autowired
    private lateinit var jdbcTemplate: JdbcTemplate

    @Autowired
    private lateinit var entityManager: EntityManager

    private val now: LocalDateTime = LocalDateTime.of(2026, 7, 29, 15, 0, 0)

    @BeforeEach
    fun setUp() {
        repository.deleteAll()
    }

    private fun requested(dedupeKey: String = "event-1:FCM"): Notification = Notification.request(
        dedupeKey = dedupeKey,
        targetIdentifier = "receiver@imhere.com",
        method = NotificationMethod.FCM,
        rendered = NotificationTemplate.render(
            type = NotificationType.ARRIVAL,
            senderAlias = "길동이",
            extraData = mapOf(NotificationTemplate.PLACE_NAME_KEY to "학교"),
        ),
    )

    @Test
    @DisplayName("접수한 알림을 저장하면 식별자가 생기고 값이 그대로 돌아온다")
    fun save_success() {
        val saved = port.save(requested())

        assertThat(saved.id).isNotNull()
        assertThat(saved.status).isEqualTo(NotificationStatus.PENDING)
        assertThat(saved.type).isEqualTo(NotificationType.ARRIVAL)
        assertThat(saved.extraData).containsEntry(NotificationTemplate.PLACE_NAME_KEY, "학교")
    }

    @Test
    @DisplayName("추가 데이터 맵이 JSON 컬럼을 거쳐도 그대로 복원된다")
    fun save_success_preserves_extra_data() {
        val original = requested()

        val reloaded = port.findById(port.save(original).id!!)

        assertThat(reloaded).isNotNull
        assertThat(reloaded!!.extraData).isEqualTo(original.extraData)
    }

    @Test
    @DisplayName("상태 전이 결과를 저장하면 발송 시각과 시도 횟수가 남는다")
    fun save_success_persists_transition() {
        val saved = port.save(requested())

        val sent = port.save(saved.markSent(now))

        val reloaded = port.findById(sent.id!!)!!
        assertThat(reloaded.status).isEqualTo(NotificationStatus.SENT)
        assertThat(reloaded.sentAt).isEqualTo(now)
        assertThat(reloaded.isInbox).isTrue()
    }

    @Test
    @DisplayName("멱등 키로 이미 접수된 발송을 찾는다")
    fun findByDedupeKey_success() {
        port.save(requested(dedupeKey = "event-42:FCM"))

        val found = port.findByDedupeKey("event-42:FCM")

        assertThat(found).isNotNull
        assertThat(found!!.deduplicationKey).isEqualTo("event-42:FCM")
    }

    @Test
    @DisplayName("접수된 적 없는 멱등 키는 null이다")
    fun findByDedupeKey_returnsNull() {
        assertThat(port.findByDedupeKey("존재하지-않는-키")).isNull()
    }

    @Test
    @DisplayName("선점하면 PROCESSING이 되고 updatedAt이 선점 시각으로 갱신된다")
    fun claimForDelivery_success_refreshes_updated_at() {
        val id = savedBefore(minutes = 11)
        val claimStartedAt = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS)

        val claimed = port.claimForDelivery(id)

        assertThat(claimed?.status).isEqualTo(NotificationStatus.PROCESSING)
        assertThat(updatedAtOf(id)).isAfterOrEqualTo(claimStartedAt)
    }

    @Test
    @DisplayName("선점에 실패하면 updatedAt은 바뀌지 않는다")
    fun claimForDelivery_fail_keeps_updated_at() {
        val id = savedBefore(minutes = 11) { it.markSent(now) }
        val before = updatedAtOf(id)

        val claimed = port.claimForDelivery(id)

        assertThat(claimed).isNull()
        assertThat(updatedAtOf(id)).isEqualTo(before)
    }

    @Test
    @DisplayName("오래된 알림이라도 선점 직후에는 방치된 알림으로 회수되지 않는다")
    fun recoverStalled_skips_just_claimed_notification() {
        val id = savedBefore(minutes = 11)
        port.claimForDelivery(id)

        val recovered = port.recoverStalled(LocalDateTime.now().minusMinutes(10))

        entityManager.clear()
        assertThat(recovered).isZero()
        assertThat(port.findById(id)?.status).isEqualTo(NotificationStatus.PROCESSING)
    }

    private fun savedBefore(minutes: Long, transition: (Notification) -> Notification = { it }): Long {
        val pending = port.save(requested())
        val id = requireNotNull(port.save(transition(pending)).id)
        entityManager.flush()
        jdbcTemplate.update(
            "update notification set updated_at = ? where id = ?",
            Timestamp.valueOf(LocalDateTime.now().minusMinutes(minutes)),
            id,
        )
        entityManager.clear()
        return id
    }

    private fun updatedAtOf(id: Long): LocalDateTime {
        entityManager.clear()
        return repository.findById(id).orElseThrow().updatedAt
    }

    @Test
    @DisplayName("같은 멱등 키로 두 번 접수하면 유니크 제약이 막는다")
    fun save_fail_when_dedupe_key_duplicated() {
        repository.saveAndFlush(mapper.toEntity(requested(dedupeKey = "event-1:FCM")))

        assertThatThrownBy {
            repository.saveAndFlush(mapper.toEntity(requested(dedupeKey = "event-1:FCM")))
        }.isInstanceOf(DataIntegrityViolationException::class.java)
    }
}
