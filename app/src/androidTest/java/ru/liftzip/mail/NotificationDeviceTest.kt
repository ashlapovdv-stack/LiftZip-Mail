package ru.liftzip.mail

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class NotificationDeviceTest {
    @Test fun nativeCardKeepsTheSubjectCollapsedAndShowsReadableTextWhenExpanded() {
        val app=ApplicationProvider.getApplicationContext<Context>()
        if(Build.VERSION.SDK_INT>=33)InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(app.packageName,Manifest.permission.POST_NOTIFICATIONS)
        val preferences="test-notifications-${UUID.randomUUID()}"
        val context=object: ContextWrapper(app) {
            override fun getSharedPreferences(name: String,mode: Int)=app.getSharedPreferences(preferences,mode)
        }
        val manager=app.getSystemService(NotificationManager::class.java)
        val notifications=MailNotifications(context)
        val account=MailAccount(id="test",name="Рабочий",email="test@example.com",provider=Provider.CUSTOM,
            imapHost="imap.example.com",smtpHost="smtp.example.com")
        val message=MailItem("notification-$preferences",account.id,uid=15,validity=1,sender="Отправитель",senderEmail="sender@example.com",
            recipients=account.email,subject="Заказ готов",body="",date=System.currentTimeMillis(),unread=true,contentCached=false,
            notificationPreview="*____________________________*\n*Деталь готова*\n*www.example.com ( https://example.com/ )*")
        val full=message.copy(contentCached=true,body=message.notificationPreview+"\nДополнительный текст\nКод Количество A-17 2",
            htmlBody="<p>Деталь готова</p><p><a href='https://example.com/'>www.example.com</a></p><p>Дополнительный текст</p>"+
                "<table><tr><th>Код</th><th>Количество</th></tr><tr><td>A-17</td><td>2</td></tr></table>")
        val tag="mail:${message.id}"
        fun awaitText(expected: String): Notification {
            val end=SystemClock.elapsedRealtime()+5000
            do {
                val notification=manager.activeNotifications.firstOrNull{it.tag==tag}?.notification
                if(notification!=null && notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()==expected)return notification
                SystemClock.sleep(50)
            }while(SystemClock.elapsedRealtime()<end)
            error("The expected expanded notification was not posted")
        }
        try {
            assertTrue(MailNotifications.access(context).canPost)
            notifications.reconcile(listOf(message),setOf(message.id),listOf(account))
            val first=awaitText("Заказ готов\n\nДеталь готова www.example.com")
            assertEquals(listOf("Ответить", "Прочитано", "Удалить"), first.actions.map { it.title.toString() })
            assertEquals(3, first.actions.map { it.actionIntent }.distinct().size)
            assertFalse(first.actions.any { it.actionIntent == first.contentIntent })
            assertEquals("Отправитель",first.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertEquals("Заказ готов",first.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertEquals("Рабочий",first.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString())
            notifications.reconcile(listOf(MailContent.preview(full)),accounts=listOf(account)){NotificationRules.body(full)}
            val cached=awaitText("Заказ готов\n\nДеталь готова www.example.com Дополнительный текст Код Количество A-17 2")
            assertEquals("Заказ готов",cached.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertTrue((cached.flags and Notification.FLAG_ONLY_ALERT_ONCE)!=0)
        } finally {
            manager.cancel(tag,100)
            app.deleteSharedPreferences(preferences)
        }
    }
}
