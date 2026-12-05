package ru.liftzip.mail

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class ArchivePriorityTest {
    @Test fun pollingPreemptsActiveHistoryAndPendingHistoryWaitsUntilSendingFinishes(): Unit = runBlocking {
        withTimeout(5_000) {
            val archiveStarted = CompletableDeferred<Unit>()
            val first = async {
                ArchivePriority.download {
                    archiveStarted.complete(Unit)
                    awaitCancellation()
                }
            }
            archiveStarted.await()
            val sendStarted = CompletableDeferred<Unit>()
            val sent = CompletableDeferred<Unit>()
            val sending = async {
                ArchivePriority.foreground {
                    sendStarted.complete(Unit)
                    sent.await()
                }
            }
            sendStarted.await()
            assertEquals(ArchiveWork.MORE, first.await())
            val next = async { ArchivePriority.download { ArchiveWork.DONE } }
            yield()
            assertFalse(next.isCompleted)
            sent.complete(Unit)
            sending.await()
            assertEquals(ArchiveWork.DONE, next.await())
        }
    }
}
