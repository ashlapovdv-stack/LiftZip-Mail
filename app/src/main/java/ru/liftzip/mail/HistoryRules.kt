package ru.liftzip.mail

import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException

/** Each completed body is committed before the next network read starts. */
object HistoryBodies {
    suspend fun transfer(messages: List<MailItem>,read: suspend (MailItem)->MailItem?,save: suspend (ContentBatch)->Boolean,describe: (Exception)->String,before: suspend (MailItem)->Boolean={true},
        around: suspend (MailItem,suspend ()->Boolean)->Boolean={_,action->action()}) {
        for(message in messages) {
            val more=around(message) item@{
                if(!before(message))return@item false
                val result=try {
                    val full=read(message)
                    if(full==null)ContentBatch(emptyList(),setOf(message.id)) else ContentBatch(listOf(full),emptySet())
                }catch(e: CancellationException){throw e}
                catch(e: Exception){ContentBatch(emptyList(),emptySet(),mapOf(message.id to describe(e)))}
                save(result) && result.failures.isEmpty() // Reconnect before another message after an error.
            }
            if(!more)return
        }
    }
}

class HistoryReadTimeoutException : SocketTimeoutException("Превышено время чтения одного письма.")
class MailReadBudget(private val limitMs: Long=30_000,private val clock: ()->Long={System.nanoTime()/1_000_000},private val checkCancelled: ()->Unit={}) {
    private val started=clock()
    fun check(){checkCancelled();if(clock()-started>=limitMs)throw HistoryReadTimeoutException()}
}
