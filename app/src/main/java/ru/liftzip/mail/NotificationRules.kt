package ru.liftzip.mail

data class ArrivalCursor(val validity: Long=0,val uid: Long=0,val ready: Boolean=false)
data class ArrivalResult(val cursor: ArrivalCursor,val arrived: Set<String>)
data class NotificationPlan(val pending: Set<String>,val dismissed: Set<String>,val messages: List<MailItem>)
data class NotificationAccess(val permission: Boolean=true,val appEnabled: Boolean=true,val channelEnabled: Boolean=true,val backgroundRestricted: Boolean=false,val batteryExempt: Boolean=false,
    val powerSave: Boolean=false,val deviceIdle: Boolean=false,val dataRestricted: Boolean=false,val standbyRestricted: Boolean=false,val connected: Boolean=true) {
    val canPost get()=permission && appEnabled && channelEnabled
}
data class BackgroundCheck(val started: Long=0,val finished: Long=0,val result: String="",val error: String="",val newUnread: Int=0,
    val kind: String="auto",val automaticStarted: Long=0,val automaticFinished: Long=0,val automaticResult: String="")
data class BackgroundRuntime(val state: String="UNKNOWN",val attempt: Int=0,val nextRunAt: Long=0,val stopReason: Int?=null,val testState: String="STOPPED")

object NotificationRules {
    const val MAX_CHILDREN=40
    fun arrivals(cursor: ArrivalCursor,validity: Long,messages: List<MailItem>,complete: Boolean): ArrivalResult {
        if(!cursor.ready || cursor.validity!=validity) {
            return ArrivalResult(if(complete)ArrivalCursor(validity,messages.maxOfOrNull{it.uid}?:0,true) else ArrivalCursor(validity),emptySet())
        }
        val arrived=messages.filter{it.uid>cursor.uid && it.unread}.map{it.id}.toSet()
        return ArrivalResult(cursor.copy(uid=maxOf(cursor.uid,messages.maxOfOrNull{it.uid}?:0)),arrived)
    }
    fun plan(previous: Set<String>,arrived: Set<String>,messages: List<MailItem>,dismissed: Set<String>): NotificationPlan {
        val pending=SyncRules.pendingNotifications(previous,arrived,messages)
        val hidden=dismissed.intersect(pending)
        val ready=messages.filter{
            it.id in pending && it.id !in hidden && (it.contentCached || NotificationText.plain(it.notificationPreview).isNotBlank())
        }.sortedWith(compareByDescending<MailItem>{it.date}.thenBy{it.id})
        return NotificationPlan(pending,hidden,ready)
    }
    fun subject(message: MailItem)=message.subject.ifBlank{"Без темы"}
    fun body(message: MailItem): String {
        val text=if(message.contentCached)NotificationText.cached(message)else NotificationText.plain(message.notificationPreview)
        return text.take(3000).trimEnd().ifBlank{if(message.attachments.isNotEmpty())"Письмо содержит вложения" else "Письмо без текста"}
    }
    fun shouldRetry(result: SyncResult)=result.errors.isNotEmpty()
}
