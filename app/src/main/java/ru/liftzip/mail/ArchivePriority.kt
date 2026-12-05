package ru.liftzip.mail

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.supervisorScope

/** Arrival checks, notifications and outgoing mail can immediately interrupt archive IMAP I/O. */
internal object ArchivePriority {
    private val lock = Any()
    private val foregroundRequests = MutableStateFlow(0)
    private val downloads = mutableSetOf<Job>()

    private class Preempted : CancellationException("Проверка и отправка почты имеют приоритет")

    suspend fun <T> foreground(block: suspend () -> T): T {
        val active = synchronized(lock) {
            foregroundRequests.value++
            downloads.toList()
        }
        try {
            active.forEach { it.cancel(Preempted()) }
            return block()
        } finally {
            synchronized(lock) { foregroundRequests.value-- }
        }
    }

    suspend fun download(block: suspend () -> ArchiveWork): ArchiveWork = supervisorScope {
        val task = async(start = CoroutineStart.LAZY) { block() }
        // A foreground operation can arrive between the flow notification and taking the lock.
        while (true) {
            foregroundRequests.first { it == 0 }
            val admitted = synchronized(lock) {
                if (foregroundRequests.value == 0) {
                    downloads.add(task)
                    true
                } else false
            }
            if (admitted) break
        }
        try {
            task.await()
        } catch (_: Preempted) {
            ArchiveWork.MORE
        } finally {
            synchronized(lock) { downloads.remove(task) }
        }
    }
}
