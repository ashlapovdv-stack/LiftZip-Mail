package ru.liftzip.mail

import jakarta.mail.internet.MimeBodyPart
import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class HistoryRecoveryTest {
    private fun mail(uid: Long,cached: Boolean=false,account: String="a")=MailItem("$account:1:$uid",account,uid,1,sender="Sender",senderEmail="sender@example.com",recipients="to@example.com",subject="Subject $uid",body=if(cached)"saved $uid" else "",date=uid,contentCached=cached)
    @Test fun aBodyIsSavedBeforeTheNextReadHasFinished()=runBlocking {
        withTimeout(5000) {
            val release=CompletableDeferred<Unit>();val secondStarted=CompletableDeferred<Unit>()
            val saved=mutableListOf<String>()
            val worker=async(start=CoroutineStart.UNDISPATCHED){HistoryBodies.transfer(listOf(mail(1),mail(2)),read={m->if(m.uid==2L){secondStarted.complete(Unit);release.await()};m.copy(contentCached=true)},save={saved+=it.messages.map{m->m.id};true},describe={"failed"})}
            secondStarted.await()
            assertEquals(listOf("a:1:1"),saved)
            release.complete(Unit);worker.await()
            assertEquals(listOf("a:1:1","a:1:2"),saved)
        }
    }
    @Test fun anErrorPreservesEarlierBodiesAndEndsTheConnectionBeforeTheNextMessage()=runBlocking {
        val read=mutableListOf<Long>();val saved=mutableListOf<ContentBatch>()
        HistoryBodies.transfer(listOf(mail(1),mail(2),mail(3)),read={m->read+=m.uid;if(m.uid==2L)throw IOException("broken");m.copy(contentCached=true)},save={saved+=it;true},describe={it.message.orEmpty()})
        assertEquals(listOf(1L,2L),read)
        assertEquals("a:1:1",saved[0].messages.single().id)
        assertEquals(mapOf("a:1:2" to "broken"),saved[1].failures)
    }
    @Test fun aStoppedGenerationDoesNotReadOrSaveTheRestOfTheBatch()=runBlocking {
        var reads=0;var saves=0
        HistoryBodies.transfer(listOf(mail(1),mail(2)),read={reads++;it},save={saves++;false},describe={"failed"})
        assertEquals(1,reads);assertEquals(1,saves)
    }
    @Test fun cancellationDoesNotTurnIntoAMessageErrorOrLoseAnEarlierSave()=runBlocking {
        val saved=mutableListOf<ContentBatch>()
        try {
            HistoryBodies.transfer(listOf(mail(1),mail(2)),read={if(it.uid==2L)throw CancellationException("stopped");it},save={saved+=it;true},describe={"should not be called"})
            fail("Cancellation must propagate")
        }catch(_: CancellationException){assertEquals(1,saved.size);assertTrue(saved.single().failures.isEmpty())}
    }
    @Test fun stoppingBeforeAReadAvoidsThatNetworkRequest()=runBlocking {
        var contacted=false
        HistoryBodies.transfer(listOf(mail(1)),read={contacted=true;it},save={true},describe={"failed"},before={false})
        assertFalse(contacted)
    }
    @Test fun aMissingUidIsCommittedAndTheOtherMessageStillLoads()=runBlocking {
        var cached=listOf(mail(1),mail(2))
        HistoryBodies.transfer(cached,read={if(it.uid==1L)null else it.copy(contentCached=true)},save={cached=SyncRules.contentBatch(cached,it);true},describe={"failed"})
        assertEquals(listOf("a:1:2"),cached.map{it.id});assertTrue(cached.single().contentCached)
    }
    @Test fun storageErrorsPropagateInsteadOfBeingMisreportedAsBadMail()=runBlocking {
        try {
            HistoryBodies.transfer(listOf(mail(1)),read={it},save={throw IOException("disk")},describe={"bad mail"})
            fail("The save must fail")
        }catch(e: IOException){assertEquals("disk",e.message)}
    }
    @Test fun aContinuouslyDribblingBodyStillHasAnOverallReadBudget() {
        var clock=100L
        val budget=MailReadBudget(limitMs=30,clock={clock})
        clock=129;budget.check()
        clock=130
        try{budget.check();fail("The total budget must expire even if every socket read succeeds")}catch(_: HistoryReadTimeoutException){/* expected */}
    }
    @Test fun readBudgetPreservesCancellationInsteadOfReplacingItWithATimeout() {
        val budget=MailReadBudget(limitMs=0,clock={0},checkCancelled={throw CancellationException("stopped")})
        try{budget.check();fail("Cancellation must propagate")}catch(e: CancellationException){assertEquals("stopped",e.message)}
    }
    @Test fun mimeReaderChecksCancellationInsideTheTextReadLoop() {
        val part=MimeBodyPart().apply{setText("a".repeat(100_000),"UTF-8")}
        var checks=0
        val reader=MimeReader(checkCancelled={if(++checks>4)throw CancellationException("stopped")}){it}
        try{reader.read(part);fail("The body loop must cooperate with cancellation")}catch(_: CancellationException){assertTrue(checks>4)}
    }
}
