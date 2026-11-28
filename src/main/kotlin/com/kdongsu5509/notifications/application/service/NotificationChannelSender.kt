package com.kdongsu5509.notifications.application.service

import com.kdongsu5509.notifications.application.port.out.ExternalMessagePort
import com.kdongsu5509.notifications.application.port.out.FcmTokenPersistencePort
import com.kdongsu5509.notifications.application.port.out.FirebasePort
import com.kdongsu5509.notifications.domain.FcmToken
import com.kdongsu5509.notifications.domain.MessageSendResult
import com.kdongsu5509.notifications.domain.Notification
import com.kdongsu5509.notifications.domain.NotificationMethod
import com.kdongsu5509.notifications.domain.SMS
import com.kdongsu5509.notifications.exception.NotificationException
import com.kdongsu5509.notifications.exception.ProviderCallTimeoutException
import com.kdongsu5509.notifications.exception.UnregisteredTokenException
import com.kdongsu5509.support.exception.throwIt
import com.kdongsu5509.support.exception.type.InvalidInputException
import com.kdongsu5509.support.logger.logger
import org.springframework.stereotype.Component
import java.util.*

@Component
class NotificationChannelSender(
    private val firebasePort: FirebasePort,
    private val fcmTokenPersistencePort: FcmTokenPersistencePort,
    private val externalMessagePort: ExternalMessagePort,
    private val providerCallDeadline: ProviderCallDeadline,
) {
    private val log = logger()

    fun sendViaExternalMethod(notification: Notification): MessageSendResult? = try {
        when (notification.method) {
            NotificationMethod.FCM -> sendFcm(notification)
            NotificationMethod.SMS -> sendSms(notification)
        }
    } catch (exception: ProviderCallTimeoutException) {
        log.error("외부 발송 시간 초과. 재발송하지 않는다 - notificationId={}", notification.id, exception)
        MessageSendResult.unknown(requireNotNull(exception.message))
    }

    private fun sendFcm(notification: Notification): MessageSendResult? {
        val receiverId = notification.targetIdentifier.toUuidOrNull()
            ?: throw InvalidInputException(
                "FCM 알림의 수신자는 사용자 식별자여야 합니다.",
                contextData = mapOf("targetIdentifier" to notification.targetIdentifier),
            )

        val token = fcmTokenPersistencePort.findByOwnerId(receiverId)
            ?: NotificationException.FCM_TOKEN_NOT_FOUND.throwIt(
                contextData = mapOf("receiverId" to receiverId),
            )

        try {
            val rendered = notification.toRendered()
            providerCallDeadline.call { firebasePort.send(token.fcmToken, token.deviceType, rendered) }
        } catch (exception: UnregisteredTokenException) {
            deleteTokenAndRethrowException(token, exception)
        }
        return null
    }

    private fun sendSms(notification: Notification): MessageSendResult {
        val newSms = SMS(
            senderNickname = notification.senderAlias,
            receiverNumber = notification.targetIdentifier,
            body = notification.body,
        )
        return providerCallDeadline.call { externalMessagePort.send(newSms) }
    }

    private fun deleteTokenAndRethrowException(
        token: FcmToken,
        exception: UnregisteredTokenException
    ): Nothing {
        token.id?.let(fcmTokenPersistencePort::deleteById)
        throw exception
    }

    private fun String.toUuidOrNull(): UUID? =
        try {
            UUID.fromString(this)
        } catch (_: IllegalArgumentException) {
            null
        }
}
