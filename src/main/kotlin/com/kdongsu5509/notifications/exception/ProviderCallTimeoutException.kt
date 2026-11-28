package com.kdongsu5509.notifications.exception

import java.time.Duration

class ProviderCallTimeoutException(timeout: Duration) :
    RuntimeException("외부 발송 호출이 제한 시간(${timeout.toMillis()}ms)을 넘겼습니다.")
