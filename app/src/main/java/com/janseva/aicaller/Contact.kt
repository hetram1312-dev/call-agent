package com.janseva.aicaller

import java.util.UUID

enum class CallStatus {
    PENDING,
    CALLING,
    DONE,
    SKIPPED,
    DND,
    FAILED
}

enum class InterestStatus {
    UNKNOWN,
    INTERESTED,
    CALLBACK,
    NOT_INTERESTED
}

data class ContactItem(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val phone: String,
    val notes: String = "",
    var status: CallStatus = CallStatus.PENDING,
    var aiScript: String = "",
    var lastError: String = "",
    var calledAtMs: Long = 0L,
    var interest: InterestStatus = InterestStatus.UNKNOWN,
    var visitDate: String = "",
    var followUpNote: String = "",
    var lastReply: String = ""
)
