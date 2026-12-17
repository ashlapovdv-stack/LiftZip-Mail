package ru.liftzip.mail

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.SocketTimeoutException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val ARCHIVE_MODE="history-mode-v2"
private const val ARCHIVE_ACCOUNTS="history-accounts-v2"
private const val ARCHIVE_ERRORS="history-errors-v2"

data class MailSnapshot(val accounts: List<MailAccount> = emptyList(), val messages: List<MailItem> = emptyList(), val history: Map<String,InboxHistory> = emptyMap(), val defaultAccountId: String? = null,
    val poll: PollSettings = PollSettings(), val checks: Map<String,SyncCheck> = emptyMap(),val background: BackgroundCheck=BackgroundCheck(),val bodyCache: BodyCacheStatus=BodyCacheStatus(),val autoHidePanels: Boolean=true,val folders: List<ServerFolder> = emptyList(),val actions: List<MailAction> = emptyList(),val storage: StorageStatus=StorageStatus(),val style: MailStyle=MailStyle.STANDARD)
data class SyncResult(val newUnread: Int, val errors: List<String>, val dnsFailed: Boolean=false)

class MailApplication : Application() {
    val repository by lazy { MailRepository(this) }
    val fastMail by lazy {FastMailController(this)}
    internal val startupFrameProbe by lazy { StartupFrameProbe(this) }
    val processToken=UUID.randomUUID().toString()
    private val actions=BodyWarmupSignals()
    private val scope=kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob()+Dispatchers.IO)
    internal val backgroundJournal by lazy {
        BackgroundJournal({getSharedPreferences("mail-background-journal",MODE_PRIVATE)},scope)
    }
    internal lateinit var periodicMailState: StateFlow<PollWorkState?>
        private set
    internal fun logMailVisibility(active: Boolean) {
        val state=periodicMailState.value?.description() ?: "состояние ещё не прочитано"
        backgroundJournal.visibility(active,detail="последнее наблюдение планировщика · $state")
    }
    private val warmup=BodyWarmupSignals()
    @Volatile var visible=false
    override fun onTrimMemory(level: Int){super.onTrimMemory(level);ReaderDocuments.clear()}
    override fun onCreate() {
        super.onCreate()
        periodicMailState=MailWorker.observePeriodic(this)
            .onEach { backgroundJournal.record(BackgroundSource.SCHEDULER,BackgroundStage.STATE,detail=it.description()) }
            .catch { backgroundJournal.record(BackgroundSource.SCHEDULER,BackgroundStage.SCHEDULE_FAILED,detail="чтение состояния задания") }
            .stateIn(scope,SharingStarted.Eagerly,null)
        runCatching { connectivity.registerDefaultNetworkCallback(networkCallback) }
        scope.launchSafe { actions.collect({true},{repository.flushActions(60_000);BodyWarmupResult(0,0,false)}) }
        scope.launchSafe { warmup.collect({visible},{repository.prefetchBodies(45_000)}) }
        scope.launchSafe {
            repository.load()
            scope.launchSafe { repository.indexSearch() }
            if(repository.snapshot.value.accounts.any{it.enabled}) {
                ArchiveWorker.schedule(this@MailApplication)
                MailWorker.schedule(this@MailApplication,"запуск процесса")
                FolderWorker.enqueue(this@MailApplication)
                StorageWorker.enqueue(this@MailApplication)
                if(repository.snapshot.value.actions.any{it.active}) {
                    ActionWorker.enqueue(this@MailApplication)
                    actions.request()
                }
            }else MailWorker.cancel(this@MailApplication,"запуск процесса · нет подключённых аккаунтов")
        }
    }
    fun flushActions(){actions.request()}
    fun warmBodies(){if(visible)warmup.request()}
    private val connectivity by lazy{getSystemService(android.net.ConnectivityManager::class.java)}
    private val networkCallback=object: android.net.ConnectivityManager.NetworkCallback(){
        override fun onAvailable(network: android.net.Network){scope.launchSafe{repository.load();repository.networkAvailable()}}
        override fun onLost(network: android.net.Network){repository.archiveNetworkChanged()}
        override fun onCapabilitiesChanged(network: android.net.Network,caps: android.net.NetworkCapabilities){repository.archiveNetworkChanged()}
    }

    private fun kotlinx.coroutines.CoroutineScope.launchSafe(action: suspend ()->Unit)=launch {
        try{action()}catch(e: CancellationException){throw e}catch(_: Exception){/* Durable work retries separately. */}
    }
}

class MailRepository internal constructor(private val context: Context, private val gateway: MailGateway) {
    constructor(context: Context) : this(context, MailGateway(context))

    private val db=LocalStore(context)
    private val vault=SecretVault()
    private val attachmentCache=AttachmentCache(context)
    private val previews=PreviewStorage(context)
    private var storage=StorageStatus(limitMb=CacheRules.normalized(context.getSharedPreferences("mail-settings",Context.MODE_PRIVATE).getInt("cache-limit-mb",250)))
    private val sharedDrafts=SharedDrafts(context)
    private val queueFiles=QueueFiles(context)
    private val actionMutex=Mutex()
    private val folderLocks=ConcurrentHashMap<String,Mutex>()
    private val forwarded=ForwardAttachments(context)
    private val notifications=MailNotifications(context)
    private val settings=context.getSharedPreferences("mail-settings",Context.MODE_PRIVATE)
    private val syncPrefs=context.getSharedPreferences("sync-baseline",Context.MODE_PRIVATE)
    private val coordinator=MailboxCoordinator()
    private var loaded=false
    private val bodyMutex=Mutex()
    private val bodyFailures=readBodyFailures()
    private var bodyCache=BodyCacheStatus(saved=settings.getInt("body-count",0),finished=settings.getLong("body-end",0),error=settings.getString("body-error","").orEmpty())
    private val parallelChecks=Semaphore(3)
    private val forwardTransfers=Semaphore(2)
    private val forwardLocks=ConcurrentHashMap<String,Mutex>()
    private val attachmentLocks=ConcurrentHashMap<String,Mutex>()
    private val forwardProgress=MutableStateFlow<Map<String,ForwardPlan>>(emptyMap())
    val forwardingProgress=forwardProgress.asStateFlow()
    private val flagVersions=mutableMapOf<String,Long>()
    private var nextFlagVersion=0L
    private val state=MutableStateFlow(MailSnapshot())
    val snapshot=state.asStateFlow()
    // A layout switch has no effect on mail, cached messages or notification reconciliation.
    private val layout = MutableStateFlow(MailLayout.BY_DATE)
    internal val mailLayout = layout.asStateFlow()
    private val startup=MutableStateFlow<MailSnapshot?>(null)
    internal val startupInbox=startup.asStateFlow()

    private fun buildSnapshot(accounts: List<MailAccount>,actions: List<MailAction>,items: List<MailItem>)=
        MailSnapshot(accounts,items,accounts.associate { a->
            a.id to InboxHistory(if(syncPrefs.contains("count:${a.id}"))syncPrefs.getInt("count:${a.id}",0) else null,syncPrefs.getBoolean("older:${a.id}",true),
                if(syncPrefs.contains("unread:${a.id}"))syncPrefs.getInt("unread:${a.id}",0)else null)
        },settings.getString("default-sender",null)?.takeIf{id->accounts.any{it.id==id}},
            PollSettings.normalized(settings.getInt("foreground-minutes",1),settings.getInt("background-minutes",15)),
            accounts.associate{it.id to SyncCheck(syncPrefs.getLong("checked:${it.id}",0),syncPrefs.getString("error:${it.id}","").orEmpty(),syncPrefs.getLong("duration:${it.id}",0))},
            BackgroundCheck(settings.getLong("poll-start",0),settings.getLong("poll-end",0),settings.getString("poll-result","").orEmpty(),settings.getString("poll-error","").orEmpty(),settings.getInt("poll-arrived",0),
                settings.getString("poll-kind","auto").orEmpty(),settings.getLong("poll-auto-start",0),settings.getLong("poll-auto-end",0),settings.getString("poll-auto-result","").orEmpty()),
            bodyCache.copy(pending=pendingBodies(items,accounts).size),settings.getBoolean("auto-hide-panels",true),db.folders(),actions,storage,AppearancePreferences.read(settings))
    private fun refresh(arrived: Set<String> = emptySet(),messages: List<MailItem>?=null) {
        val accounts=db.accounts()
        val actions=db.actions()
        state.value=buildSnapshot(accounts,actions,ActionRules.overlay(messages?:db.messages(),actions))
        val priority=notifications.contentPriorityIds()+arrived
        val candidates=SyncRules.activeMessages(state.value.messages,accounts,null)
        val prepared=if(priority.isEmpty())candidates else candidates.map{message->
            if(message.id in priority && !message.contentCached && message.notificationPreview.isBlank() && db.archive.hasBody(message))
                message.copy(contentCached=true) else message
        }
        notifications.reconcile(prepared,arrived,accounts){id->db.message(id)?.let{message->
            NotificationRules.body(if(message.contentCached)message else archiveText(message) ?: message)
        }}
    }
    suspend fun load(): Unit=withContext(Dispatchers.IO){
        val coroutine=currentCoroutineContext()
        coordinator.data {
            if(loaded)return@data
            layout.value = AppearancePreferences.readLayout(settings)
            val accounts=db.accounts()
            AccountColorSlots.assign(accounts).zip(accounts).filter{(assigned,old)->assigned.colorSlot!=old.colorSlot}
                .forEach{(assigned,_)->db.updateAccount(assigned,resetInbox=false)}
            val process=(context.applicationContext as MailApplication).processToken
            db.actions().forEach { action ->
                val recovered=ActionRules.recovered(action,process)
                val failedInTrash=action.kind==ActionKind.TRASH &&
                    action.status=="failed" && action.error==TrashRules.ALREADY_IN_TRASH
                val cached=if(action.kind==ActionKind.TRASH && (failedInTrash || recovered.status=="pending"))
                    db.message(action.messageId) else null
                if(failedInTrash || cached?.let(FolderRules::trash)==true) {
                    val restored=cached?.takeIf{it.pendingDelete}?.copy(pendingDelete=false)
                    db.finishAction(action,items=listOfNotNull(restored))
                }else if(recovered!=action)db.putAction(recovered)
            }
            try {
                // The coordinator's full snapshot remains authoritative for sync and notifications.
                // Publish only the indexed first page to the UI while the complete snapshot is read.
                try {
                    val currentAccounts=db.accounts()
                    val actions=db.actions()
                    val page=readLocalInboxPage(currentAccounts.enabledIds(),actions,null,LOCAL_INBOX_PAGE_SIZE){coroutine.ensureActive()}
                    if(page.items.isNotEmpty())startup.value=buildSnapshot(currentAccounts,actions,page.items)
                }catch(_: android.database.SQLException){
                    // Full initialization can still use the existing unpaged read.
                }
                refresh()
                if(!settings.getBoolean("server-sync-initialized",false)) {
                    val initial=state.value.messages.filter{it.uid==0L && it.localFolder in setOf("drafts","sent")}.mapNotNull{preview->db.message(preview.id)}
                    db.applyActions(emptyList(),actions=initial.map{actionFor(it,if(it.localFolder=="sent")ActionKind.APPEND_SENT else ActionKind.APPEND_DRAFT)})
                    settings.edit().putBoolean("server-sync-initialized",true).apply();refresh(messages=state.value.messages)
                }
                state.value.messages.filter{it.localFolder=="drafts" && it.forwarding?.active==true}.forEach{ForwardWorker.enqueue(context,it.id)}
                migrateArchiveSettings()
                publishArchive()
                loaded=true
            }finally{startup.value=null}
        }
    }
    private data class Request(val account: MailAccount,val version: Long,val cached: List<MailItem>,val flags: Map<String,Long>,val cursor: ArrivalCursor)
    private data class CheckReply(val inbox: InboxPage?=null,val unread: UnreadPage?=null)
    private fun capture(id: String): Request? {
        val a=state.value.accounts.find{it.id==id && it.enabled}?:return null
        val cached=state.value.messages.filter{it.accountId==id && SyncRules.remoteInbox(it)}
        val cursor=if(syncPrefs.contains("alert-validity:$id"))ArrivalCursor(syncPrefs.getLong("alert-validity:$id",0),syncPrefs.getLong("alert-uid:$id",0),syncPrefs.getBoolean("alert-ready:$id",false))
            else ArrivalCursor(cached.firstOrNull()?.validity?:syncPrefs.getLong("validity:$id",0),cached.filterNot { it.searchOnly }.maxOfOrNull{it.uid}?:0,syncPrefs.getBoolean(id,false))
        return Request(a,coordinator.version(id),cached,flagVersions.toMap(),cursor)
    }
    private fun current(request: Request)=state.value.accounts.any{it.id==request.account.id && it.enabled} && coordinator.version(request.account.id)==request.version
    private fun protected(request: Request)=flagVersions.keys.filter{(flagVersions[it]?:0)!=(request.flags[it]?:0)}.toSet()+ActionRules.protectedIds(db.actions())
    private fun flagsChanged(ids: Collection<String>){nextFlagVersion++;ids.forEach{flagVersions[it]=nextFlagVersion}}
    private fun rememberEpoch(id: String,validity: Long?,total: Int?) {
        if(validity==null)return
        val old=syncPrefs.getLong("validity:$id",state.value.messages.firstOrNull{it.accountId==id && SyncRules.remoteInbox(it)}?.validity?:0)
        if(old!=0L && old!=validity || total==0 && state.value.messages.any{it.accountId==id && SyncRules.remoteInbox(it)})coordinator.invalidate(id)
        syncPrefs.edit().putLong("validity:$id",validity).apply()
    }
    private fun saveRemote(previous: List<MailItem>,merged: List<MailItem>,arrived: Set<String> = emptySet()) {
        if(previous==merged) {
            refresh(arrived,state.value.messages)
        }else {
            db.applyMessages(previous,merged)
            val replacedIds=previous.mapTo(hashSetOf()){it.id}
            merged.mapTo(replacedIds){it.id}
            refresh(arrived,state.value.messages.filterNot{it.id in replacedIds}+merged.map(MailContent::preview))
        }
    }
    /** Resolve a notification before routing, independently of the list's snapshot collector. */
    suspend fun watchInbox(a: MailAccount,onConnected: (Boolean)->Unit,onChanged: ()->Unit)=withContext(Dispatchers.IO) {
        gateway.watchInbox(a,vault.open(a.id,a.secret),onConnected,onChanged)
    }
    private fun archiveText(item: MailItem): MailItem? = if(FolderRules.remote(item)) db.archive.read(item) else null

    private fun contentKey(item: MailItem) = if(FolderRules.remote(item))
        FolderRules.id(item.accountId,item.remoteFolder,item.validity,item.uid) else item.id

    /** A page can contain an archived header that has never been materialized in the recent list. */
    private fun selectedRows(ids: Set<String>): List<MailItem> {
        val known=state.value.messages.filter{it.id in ids}
        val missing=ids-known.mapTo(hashSetOf()){it.id}
        return (known+missing.mapNotNull(db::message)).filterNot{it.pendingDelete}
    }
    private fun completeReaderCache(item: MailItem)=item.contentCached &&
        TRUNCATED_MAIL_TEXT !in item.body && TRUNCATED_MAIL_TEXT !in item.htmlBody
    internal suspend fun cachedHeader(id: String): MailItem?=withContext(Dispatchers.IO){
        db.archive.header(id) ?: db.message(id)?.let(MailContent::preview)
    }
    suspend fun cachedMessage(id: String): MailItem?=withContext(Dispatchers.IO){db.message(id)?.let{
        if(completeReaderCache(it))it else archiveText(it) ?: it.copy(previewOnly=!it.contentCached)
    }}
    suspend fun message(id: String): MailItem?=withContext(Dispatchers.IO){
        val initial=db.message(id)?:return@withContext null
        coordinator.content(contentKey(initial)){
        val cached=db.message(id)?:return@content null
        val archived=if(!completeReaderCache(cached))archiveText(cached) else null
        // Older archives kept only text. Show it immediately offline and restore rich rendering
        // on an explicit open when the server is reachable.
        if(archived!=null && (!MailContent.needsRenderUpdate(archived) || !MailNotifications.access(context).connected))
            return@content archived
        if(cached.contentCached && MailContent.needsRenderUpdate(cached) && !MailNotifications.access(context).connected)
            return@content cached
        if(cached.contentCached && !MailContent.needsRenderUpdate(cached)){
            val now=System.currentTimeMillis()
            // Reopening the same letter must not repeatedly serialize its complete HTML to SQLite.
            if(now-cached.cachedAt<60_000L)return@content cached
            return@content coordinator.data {
                val current=db.message(id)?:return@data null
                if(now-current.cachedAt>=60_000L)db.putMessage(current.copy(cachedAt=now))
                current
            }
        }
        try {
            coordinator.request(prepare={capture(cached.accountId)?.let{request->request to (db.message(id)?:cached)}},fetch={(request,m)->
                val coroutine=currentCoroutineContext()
                if(m.contentCached && !MailContent.needsRenderUpdate(m))m else runInterruptible{gateway.content(request.account,vault.open(request.account.id,request.account.secret),m){coroutine.ensureActive()}}
            },commit={(request,_),full->
                require(current(request)){"Ящик приостановлен или его настройки изменились."}
                val now=state.value.messages.find{it.id==id}?:db.message(id)?:return@request null
                val result=full.copy(searchOnly=now.searchOnly,unread=now.unread,starred=now.starred,localFolder=now.localFolder,answered=full.answered || now.answered,forwarded=full.forwarded || now.forwarded)
                db.putMessage(result.copy(cachedAt=System.currentTimeMillis()));StorageWorker.enqueue(context);refresh(messages=state.value.messages.map{if(it.id==id)MailContent.preview(result)else it});result
            })?:error("Включите ящик в меню, чтобы загрузить текст письма.")
        }catch(e: CancellationException){throw e}catch(e: Exception){archived ?: if(cached.contentCached)cached else throw e}
    }}
    internal suspend fun localInboxPage(accountId: String?,after: LocalInboxCursor?,limit: Int): LocalInboxPage = withContext(Dispatchers.IO) {
        require(limit in 1 until Int.MAX_VALUE)
        val coroutine=currentCoroutineContext()
        coordinator.data {
            val accounts=accountId?.let(::setOf)?:db.accounts().enabledIds()
            readLocalInboxPage(accounts,db.actions(),after,limit){coroutine.ensureActive()}
        }
    }

    internal suspend fun localInboxIds(accountId: String?): Set<String> = withContext(Dispatchers.IO) {
        coordinator.data {
            val accounts=accountId?.let(::setOf)?:state.value.accounts.enabledIds()
            val ordinary=FolderRules.display(state.value.messages).filter{it.localFolder=="inbox" && it.accountId in accounts}
            val pending=state.value.actions.filter{it.active && ActionRules.folderMove(it.kind)}.map{it.messageId}.toSet()
            (db.archiveInboxIds(accounts)+ordinary.map{it.id})-pending
        }
    }

    internal suspend fun localFolderPage(accountId: String?,role: FolderRole?,path: String?,after: LocalInboxCursor?,limit: Int): LocalInboxPage =
        withContext(Dispatchers.IO) {
            require(limit in 1 until Int.MAX_VALUE)
            val snap=state.value
            val accounts=accountId?.let(::setOf)?:snap.accounts.enabledIds()
            val source=FolderRules.display(snap.messages).filter { item ->
                item.accountId in accounts && when {
                    path!=null -> item.remoteFolder==path
                    role==FolderRole.SENT -> FolderRules.sent(item)
                    role==FolderRole.DRAFTS -> FolderRules.draft(item)
                    else -> false
                }
            }
            val order=compareByDescending<MailItem>{it.date}.thenByDescending{it.id}
            val ordinary=FolderRules.deduplicate(source,preferDraft=role==FolderRole.DRAFTS || path!=null)
                .filter{after==null || it.date<after.date || it.date==after.date && it.id<after.id}.sortedWith(order).take(limit+1)
            val archived=db.archiveFolderRows(accounts,role,path,after,limit+1)
            val merged=(ordinary+archived).sortedWith(order)
            val page=merged.take(limit)
            LocalInboxPage(page,if(merged.size>limit)page.last().inboxCursor()else null)
        }

    private fun List<MailAccount>.enabledIds()=filter{it.enabled}.mapTo(mutableSetOf()){it.id}

    private fun readLocalInboxPage(accounts: Set<String>,actions: List<MailAction>,after: LocalInboxCursor?,limit: Int,checkActive: ()->Unit): LocalInboxPage {
        val items=mutableListOf<MailItem>()
        var cursor=after
        while(items.size<=limit) {
            checkActive()
            val batchSize=minOf(LOCAL_INBOX_PAGE_SIZE,limit+1-items.size)
            val batch=db.inboxRows(accounts,cursor,batchSize)
            items+=ActionRules.overlay(batch,actions).filterNot{it.pendingDelete}
            if(batch.size<batchSize)break
            cursor=batch.last().inboxCursor()
        }
        val page=items.take(limit)
        return LocalInboxPage(page,if(items.size>limit)page.last().inboxCursor()else null)
    }
    private val archiveMutex=Mutex()
    private val archiveState=MutableStateFlow(ArchiveStatus(mobile=ArchiveNetwork.mobile(context)))
    val archiveStatus=archiveState.asStateFlow()
    internal val archiveEnabled get()=settings.getString(ARCHIVE_MODE,"idle")=="enabled"

    private fun archiveSelection(): Set<String> = settings.getStringSet(ARCHIVE_ACCOUNTS,emptySet()).orEmpty()
    private fun archiveErrors(): Map<String,String> {
        val data=JSONObject(settings.getString(ARCHIVE_ERRORS,"{}").orEmpty())
        return data.keys().asSequence().associateWith(data::getString)
    }
    private fun setArchiveError(account: String, detail: String) {
        val errors=archiveErrors()
        if(errors[account].orEmpty()==detail)return
        val data=JSONObject(errors)
        if(detail.isEmpty())data.remove(account) else data.put(account,detail)
        settings.edit().putString(ARCHIVE_ERRORS,data.toString()).apply()
    }

    // Keep the old generation's user choice and the SQLite UID inventory. A clean install starts idle.
    // Commit the decision before retiring folder flags so an interrupted upgrade can safely repeat it.
    private fun migrateArchiveSettings() {
        val folders=db.folders().filter{it.syncAll}
        if(!settings.contains(ARCHIVE_MODE)){
            val old=runCatching{JSONObject(settings.getString("history-download","{}").orEmpty())}.getOrDefault(JSONObject())
            val ids=old.optJSONArray("accounts")?:JSONArray()
            val legacy=buildSet { for(i in 0 until ids.length())add(ids.getString(i)) }
            val available=db.accounts().mapTo(hashSetOf()){it.id}
            val selected=(legacy.ifEmpty{db.archive.progress().keys}+folders.map{it.accountId}).intersect(available)
            val mode=when {
                selected.isEmpty()->"idle"
                old.optString("status")=="paused"->"paused"
                else->"enabled"
            }
            check(settings.edit().putString(ARCHIVE_MODE,mode).putStringSet(ARCHIVE_ACCOUNTS,selected).commit()) {
                "Не удалось сохранить настройки загрузки истории."
            }
        }
        if(folders.isNotEmpty())db.putFolders(folders.map{it.copy(syncAll=false)})
    }

    private fun publishArchive() {
        val progress=db.archive.progress()
        val errors=archiveErrors()
        archiveState.update{it.copy(mobile=ArchiveNetwork.mobile(context),networkAllowed=ArchiveNetwork.allowed(context),
            accounts=progress,selected=archiveSelection(),enabled=archiveEnabled,paused=settings.getString(ARCHIVE_MODE,"idle")=="paused",
            revision=it.revision+1,errors=errors,error=errors.values.firstOrNull().orEmpty())}
    }

    internal fun archiveNetworkChanged() {
        val allowed=ArchiveNetwork.allowed(context)
        archiveState.update{it.copy(networkAllowed=allowed)}
    }
    suspend fun allowMobileArchive(allow: Boolean)=withContext(Dispatchers.IO) {
        settings.edit().putBoolean(ArchiveNetwork.MOBILE,allow).apply()
        archiveState.update{it.copy(mobile=allow,networkAllowed=ArchiveNetwork.allowed(context))}
        if(archiveEnabled)ArchiveWorker.schedule(context,replace=true)
    }
    suspend fun startArchive(ids: List<String>)=withContext(Dispatchers.IO) {
        coordinator.data {
            val accounts=db.accounts()
            val selected=ids.intersect(accounts.mapTo(hashSetOf()){it.id})
            require(accounts.any{it.enabled && it.id in selected}){"Выберите хотя бы один включённый ящик."}
            settings.edit().putStringSet(ARCHIVE_ACCOUNTS,selected).putString(ARCHIVE_MODE,"enabled")
                .remove(ARCHIVE_ERRORS).apply()
            publishArchive()
        }
        ArchiveWorker.schedule(context,replace=true)
    }
    suspend fun pauseArchive()=withContext(Dispatchers.IO) {
        coordinator.data {
            settings.edit().putString(ARCHIVE_MODE,"paused").apply()
            publishArchive()
        }
        ArchiveWorker.cancel(context)
    }
    suspend fun retryArchive()=withContext(Dispatchers.IO){
        coordinator.data {
            db.archive.retryDeferred(archiveSelection())
            settings.edit().remove(ARCHIVE_ERRORS).apply()
        }
        startArchive(archiveSelection().toList())
    }

    private fun changedArchiveFolders(account: String, coverage: ArchiveCoverage): Set<String> {
        val result=mutableSetOf<String>()
        val snap=state.value
        for(f in snap.folders) if(f.accountId==account) {
            val old=coverage.folders[f.path]
            if(old==null || f.validity>0 && old.validity!=f.validity ||
                f.checkedAt>old.checked && f.total!=null && f.total!=old.total)result.add(f.path)
        }
        val inbox=coverage.folders.entries.firstOrNull { it.key.equals("INBOX",true) }
        val count=snap.history[account]?.total
        if(inbox!=null && count!=null && (snap.checks[account]?.time?:0)>inbox.value.checked && count!=inbox.value.total)
            result.add(inbox.key)
        for(m in snap.messages) if(m.accountId==account && FolderRules.remote(m) && !m.pendingDelete) {
            val old=coverage.folders[m.remoteFolder]
            if(old!=null && m.validity==old.validity && m.uid>old.newest)result.add(m.remoteFolder)
        }
        return result
    }

    internal suspend fun archiveComplete(account: String): Boolean=withContext(Dispatchers.IO) {
        val coverage=db.archive.coverage(account)
        coverage.complete && changedArchiveFolders(account,coverage).isEmpty() &&
            (!MailNotifications.access(context).connected || archiveFresh(account,coverage))
    }

    private fun archiveFresh(account: String,coverage: ArchiveCoverage): Boolean {
        val oldest=System.currentTimeMillis()-FolderRules.DISCOVERY_MAX_AGE_MS
        return db.archive.listedAt(account)>=oldest && coverage.folders.values.all{it.checked>=oldest}
    }

    internal suspend fun localSearch(request: MailboxQuery): ArchiveHitPage=withContext(Dispatchers.IO) {
        val coroutine=currentCoroutineContext()
        val normal=db.search(request.text){coroutine.ensureActive()}
        val accounts=state.value.accounts.filter{it.enabled && (request.accountId==null || it.id==request.accountId)}.mapTo(hashSetOf()){it.id}
        val hits=db.archive.find(request,accounts){coroutine.ensureActive()}
        coordinator.data {
            val existing=state.value.messages.asSequence().filter{it.accountId in accounts && FolderRules.remote(it)}
                .associateBy{FolderRules.id(it.accountId,it.remoteFolder,it.validity,it.uid)}
            val ids=normal.toMutableSet()
            val added=mutableListOf<MailItem>()
            for(hit in hits.take(request.limit)) {
                val known=existing[hit.id]
                if(known!=null)ids.add(known.id)
                else {
                    // Recheck after the unlocked search: a move or mailbox reset can have removed this UID.
                    val live=db.archive.header(hit.id)?:continue
                    ids.add(live.id)
                    added.add(live)
                }
            }
            if(added.isNotEmpty()){
                db.putMessages(added)
                refresh(messages=state.value.messages+added.map(MailContent::preview))
            }
            ArchiveHitPage(ids,hits.size>request.limit)
        }
    }

    /** Commit by server identity. A worker killed between any two UIDs resumes from the index. */
    internal suspend fun syncSearchArchive(): ArchiveWork=withContext(Dispatchers.IO){archiveMutex.withLock {
        if(!archiveEnabled)return@withLock ArchiveWork.DONE
        val deadline=android.os.SystemClock.elapsedRealtime()+120_000
        archiveState.update{it.copy(running=true)}
        val blockedAccounts=mutableSetOf<String>()
        val blockedFolders=mutableMapOf<String,MutableSet<String>>()
        try {
            withTimeoutOrNull(145_000) {
                do {
                    val accounts=state.value.accounts.filter{it.enabled && it.id in archiveSelection()}
                    val last=settings.getString("archive-last-account",null)
                    val start=(accounts.indexOfFirst{it.id==last}+1).coerceAtMost(accounts.size)
                    var more=false
                    var advanced=false
                    var retry=blockedAccounts.isNotEmpty() || blockedFolders.isNotEmpty()
                    for(account in accounts.drop(start)+accounts.take(start)) {
                        if(!archiveEnabled)return@withTimeoutOrNull ArchiveWork.DONE
                        if(android.os.SystemClock.elapsedRealtime()>=deadline)return@withTimeoutOrNull ArchiveWork.MORE
                        if(!ArchiveNetwork.allowed(context))return@withTimeoutOrNull ArchiveWork.RETRY
                        val id=account.id
                        if(id in blockedAccounts)continue
                        val version=coordinator.data{coordinator.version(id)}
                        fun current()=archiveEnabled && id in archiveSelection() && coordinator.version(id)==version &&
                            state.value.accounts.any{it==account && it.enabled}
                        val now=System.currentTimeMillis()
                        val old=db.archive.coverage(id)
                        val changed=changedArchiveFolders(id,old)
                        fun stale(checked: Long)=now-checked>=FolderRules.DISCOVERY_MAX_AGE_MS
                        if(old.complete && !stale(db.archive.listedAt(id)) && old.folders.values.none{stale(it.checked)} &&
                            changed.isEmpty() && archiveErrors()[id]==null)continue

                        settings.edit().putString("archive-last-account",id).apply()
                        var failure=if(blockedFolders.containsKey(id))archiveErrors()[id].orEmpty() else ""
                        fun folderFailed(e: Exception) {
                            if(e is ArchiveFolderFailure) {
                                blockedFolders.getOrPut(id){mutableSetOf()}.add(e.path)
                                failure="${e.path}: ${friendlyError(e.failure)}"
                            }else {
                                blockedAccounts.add(id)
                                failure=friendlyError(e)
                            }
                            retry=true
                        }
                        try {
                            gateway.archiveMailbox(account,vault.open(id,account.secret),choose={folders->
                                coordinator.data {
                                    if(!current())return@data emptyList()
                                    removeArchivedRows(db.archive.discover(id,folders,now))
                                    reconcileFolderList(id,folders)
                                    syncPrefs.edit().putLong("folders-listed:$id",now).apply()
                                    val turns=db.archive.turns(id)
                                    folders.filter{f->val coverage=old.folders[f.path]
                                        f.path !in blockedFolders[id].orEmpty() &&
                                            (coverage==null || !coverage.complete || f.path in changed || stale(coverage.checked))
                                    }.sortedBy{turns[it.path]?:0L}
                                }
                            },visit={folder,remote->
                                if(!ArchiveNetwork.allowed(context))throw CancellationException("Сеть для загрузки изменилась")
                                if(coordinator.data{current()}) {
                                    val prior=old.folders[folder.path]
                                    db.archive.served(folder,System.currentTimeMillis())
                                    if(prior==null || prior.validity!=remote.validity || folder.path in changed || stale(prior.checked)) {
                                        val protectedAtStart=coordinator.data{flagVersions.toMap()}
                                        val flags=remote.inventory()
                                        coordinator.data {
                                            if(current()) {
                                                reconcileArchiveFolder(folder,remote.validity,flags,protectedAtStart)
                                                advanced=true
                                            }
                                        }
                                    }
                                    val folderDeadline=minOf(deadline,android.os.SystemClock.elapsedRealtime()+10_000)
                                    var batches=0
                                    while(batches<4 && android.os.SystemClock.elapsedRealtime()<folderDeadline &&
                                        downloadArchiveBatch(folder,remote,deadline,::current)) {
                                        advanced=true
                                        batches++
                                    }
                                    publishArchive()
                                }
                            },failed=::folderFailed,canVisit={archiveEnabled && android.os.SystemClock.elapsedRealtime()<deadline})
                        }catch(e: CancellationException){throw e}catch(e: Exception){
                            blockedAccounts.add(id);failure=friendlyError(e);retry=true
                        }
                        coordinator.data{if(current())setArchiveError(id,failure)}
                        if(!db.archive.coverage(id).complete)more=true
                    }
                    publishArchive()
                    // Exhaust healthy work, even if another account or folder is waiting for retry.
                    if(!more || !advanced)return@withTimeoutOrNull if(retry || more)ArchiveWork.RETRY else ArchiveWork.DONE
                }while(android.os.SystemClock.elapsedRealtime()<deadline)
                ArchiveWork.MORE
            } ?: ArchiveWork.MORE
        } finally {
            archiveState.update{it.copy(running=false)}
        }
    }}

    private fun removeArchivedRows(ids: Set<String>) {
        if(ids.isNotEmpty())refresh(messages=state.value.messages.filterNot{it.id in ids})
    }

    private fun reconcileArchiveFolder(folder: ServerFolder,validity: Long,flags: List<ArchiveUid>,versions: Map<String,Long>) {
        removeArchivedRows(db.archive.inventory(folder,validity,flags,System.currentTimeMillis()))
        val flagsByUid=flags.associateBy{it.uid}
        val pending=ActionRules.protectedIds(db.actions())
        val updates=state.value.messages.mapNotNull{m->
            if(m.accountId!=folder.accountId || m.remoteFolder!=folder.path || m.validity!=validity || m.pendingDelete)return@mapNotNull null
            val remote=flagsByUid[m.uid]?:return@mapNotNull null
            if(m.id in pending || flagVersions[m.id]!=versions[m.id]) {
                db.archive.localFlags(m)
                null
            }else if(m.unread!=remote.unread || m.starred!=remote.starred)m.copy(unread=remote.unread,starred=remote.starred)
            else null
        }.associateBy{it.id}
        if(updates.isNotEmpty()){
            db.putMessages(updates.values.toList())
            refresh(messages=state.value.messages.map{updates[it.id] ?: it})
        }
    }

    private suspend fun downloadArchiveBatch(folder: ServerFolder,remote: ArchiveMailbox,deadline: Long,current: ()->Boolean): Boolean {
        val candidates=db.archive.next(folder,remote.validity,32,System.currentTimeMillis())
        if(candidates.isEmpty())return false
        // Each adoption releases the data lock, so a migration of many large cached letters
        // cannot monopolize the coordinator across the whole batch.
        val reused=mutableSetOf<Long>()
        for(uid in candidates) {
            currentCoroutineContext().ensureActive()
            val active=coordinator.data {
                if(current()){
                    reused.addAll(db.archive.reuseCached(folder,remote.validity,listOf(uid)))
                    true
                }else false
            }
            if(!active)return false
        }
        val missing=candidates.filterNot(reused::contains)
        if(missing.isEmpty())return true
        // One malformed envelope must not cause repeated failure of the entire batch.
        val batch=try { remote.headers(missing) } catch(e: CancellationException){throw e} catch(_: Exception){null}
        var advanced=reused.isNotEmpty()
        for(uid in missing) {
            val owner=currentCoroutineContext()
            owner.ensureActive()
            if(android.os.SystemClock.elapsedRealtime()>=deadline || !archiveEnabled)break
            if(!ArchiveNetwork.allowed(context))throw CancellationException("Сеть для загрузки изменилась")
            val key=FolderRules.id(folder.accountId,folder.path,remote.validity,uid)
            coordinator.content(key) {
                val needed=coordinator.data{current() && db.archive.reuseCached(folder,remote.validity,listOf(uid)).isEmpty()}
                if(!needed)return@content
                try {
                    val envelope=if(batch!=null)batch[uid] else remote.headers(listOf(uid))[uid]
                    val full=envelope?.let{remote.read(uid,it){owner.ensureActive()}}
                    coordinator.data {
                        if(current()) {
                            if(full==null)removeArchivedRows(db.archive.gone(key)) else {
                                db.archive.save(full)
                                if(key in notifications.contentPriorityIds())refresh(messages=state.value.messages)
                            }
                            advanced=true
                        }
                    }
                }catch(e: CancellationException){throw e}catch(e: Exception){
                    // Disconnects belong to the account; do not quarantine healthy messages.
                    if(mailErrorChain(e).any{it is jakarta.mail.FolderClosedException || it is jakarta.mail.StoreClosedException ||
                        it is java.net.SocketException || it is java.net.UnknownHostException})throw e
                    val reason="${folder.title}, UID $uid: ${friendlyError(e)}"
                    coordinator.data{if(current())db.archive.defer(key,System.currentTimeMillis()+15*60_000,reason)}
                }
            }
        }
        return advanced
    }

    internal suspend fun indexSearch()=withContext(Dispatchers.IO){
        val coroutine=currentCoroutineContext()
        while(db.indexSearchBatch{coroutine.ensureActive()})yield()
    }
    suspend fun search(query: String): Set<String> =withContext(Dispatchers.IO){
        val coroutine=currentCoroutineContext();db.search(query){coroutine.ensureActive()}
    }
    internal suspend fun searchServer(
        query: MailboxQuery, account: MailAccount, onPage: (Set<String>, Boolean) -> Unit
    ): List<String> = withContext(Dispatchers.IO) {
        val captured = coordinator.data {
            if (state.value.accounts.none { it == account && it.enabled }) return@data null
            coordinator.version(account.id) to state.value.messages.filter { it.accountId == account.id }
        } ?: return@withContext emptyList()
        val archive=db.archive.coverage(account.id)
        val changed=changedArchiveFolders(account.id,archive)
        if(!MailNotifications.access(context).connected)return@withContext emptyList()
        if(archive.complete && changed.isEmpty() && archiveFresh(account.id,archive))return@withContext emptyList()
        val oldest=System.currentTimeMillis()-FolderRules.DISCOVERY_MAX_AGE_MS
        val covered=archive.folders.filter{(path,folder)->path !in changed && folder.checked>=oldest}
        val existing = captured.second.mapTo(hashSetOf()) { it.id }
        gateway.searchMailbox(account, vault.open(account.id, account.secret), query, captured.second,covered) { page ->
            currentCoroutineContext().ensureActive()
            val ids = coordinator.data {
                if (coordinator.version(account.id) != captured.first || state.value.accounts.none { it == account && it.enabled }) {
                    return@data emptySet<String>()
                }
                // Sync can replace an outgoing local ID with a server UID while SEARCH is in flight.
                val known = state.value.messages.asSequence().filter {
                    it.accountId == account.id && it.remoteFolder == page.folder.path && it.validity == page.validity
                }.associateBy { it.uid }
                val additions = mutableListOf<MailItem>()
                val matched = mutableSetOf<String>()
                for (hit in page.messages) {
                    val current = known[hit.uid]
                    if (current != null) matched.add(current.id)
                    else if (hit.id !in existing) {
                        additions.add(hit)
                        matched.add(hit.id)
                    }
                }
                if (additions.isNotEmpty()) {
                    db.putMessages(additions)
                    refresh(messages = state.value.messages + additions.map(MailContent::preview))
                }
                matched
            }
            onPage(ids, page.hasMore)
        }
    }

    suspend fun addAccount(account: MailAccount,password: String)=withContext(Dispatchers.IO) {
        fun validate(){require(db.accounts().none{it.email.equals(account.email,true) && it.imapHost.equals(account.imapHost,true)}){"Этот ящик уже добавлен."}}
        coordinator.data{validate()}
        runInterruptible{gateway.verify(account,password)}
        coordinator.data{validate();db.putAccount(account.copy(secret=vault.seal(account.id,password),colorSlot=AccountColorSlots.next(db.accounts().map{it.colorSlot})));refresh()}
        FolderWorker.enqueue(context)
        ArchiveWorker.schedule(context)
    }
    suspend fun editAccount(account: MailAccount,password: String)=withContext(Dispatchers.IO) {
        val (old,version)=coordinator.data {
            val old=db.accounts().find{it.id==account.id}?:error("Ящик не найден.")
            require(db.accounts().none{it.id!=old.id && it.email.equals(account.email,true) && it.imapHost.equals(account.imapHost,true)}){"Этот ящик уже добавлен."}
            require(old.email.equals(account.email,true)){"Для другого адреса добавьте отдельный ящик."}
            MailRules.validateAccount(account,password,passwordRequired=false)?.let{error(it)}
            old to coordinator.version(old.id)
        }
        val secret=password.ifEmpty{vault.open(old.id,old.secret)}
        runInterruptible{gateway.verify(account,secret)}
        coordinator.data {
            require(coordinator.version(old.id)==version && db.accounts().any{it.id==old.id}){"Ящик изменён во время проверки. Повторите сохранение."}
            val reset=!SyncRules.sameInbox(old,account)
            if(reset)syncPrefs.edit().remove(old.id).remove("count:${old.id}").remove("unread:${old.id}").remove("older:${old.id}").remove("alert-validity:${old.id}").remove("alert-uid:${old.id}").remove("alert-ready:${old.id}").remove("folders-listed:${old.id}").apply()
            coordinator.invalidate(old.id)
            if(reset)attachmentCache.removeAccount(old.id)
            db.updateAccount(account.copy(secret=vault.seal(old.id,secret),enabled=old.enabled,colorSlot=old.colorSlot),reset)
            db.actions().filter{it.accountId==old.id && it.status=="auth" && it.serverKey==AuthRules.serverKey(account)}.forEach{db.putAction(it.copy(status="pending",nextAttempt=0,error=""))}
            if(reset)publishArchive()
            refresh()
        }
        wakeActions();FolderWorker.enqueue(context);ArchiveWorker.schedule(context)
    }
    suspend fun removeAccount(id: String)=withContext(Dispatchers.IO){coordinator.data{
        val outgoing=db.messages().filter{it.accountId==id}.flatMap{it.outgoing}.map{it.uri}.toSet()
        val retained=db.messages().filter{it.accountId!=id}.flatMap{it.outgoing}.map{it.uri}.toSet()
        db.messages().filter{it.accountId==id}.forEach{ForwardWorker.cancel(context,it.id);forwardProgress.update{progress->progress-it.id};forwarded.remove(it.id);sharedDrafts.discard(it.id)}
        queueFiles.removeUris(outgoing-retained)
        coordinator.invalidate(id);db.removeAccount(id);attachmentCache.removeAccount(id)
        if(settings.getString("default-sender",null)==id)settings.edit().remove("default-sender").apply()
        syncPrefs.edit().remove(id).remove("count:$id").remove("unread:$id").remove("older:$id").remove("checked:$id").remove("error:$id").remove("folders-listed:$id").apply()
        val retainedAccounts=archiveSelection()-id
        settings.edit().putStringSet(ARCHIVE_ACCOUNTS,retainedAccounts).apply {
            if(retainedAccounts.isEmpty()) putString(ARCHIVE_MODE,"idle")
        }.apply()
        setArchiveError(id,"")
        publishArchive()
        refresh()
    }}
    suspend fun setAccountEnabled(id: String,enabled: Boolean)=withContext(Dispatchers.IO){coordinator.data {
        val account=state.value.accounts.find{it.id==id}?:return@data
        if(account.enabled==enabled)return@data
        coordinator.invalidate(id)
        db.updateAccount(account.copy(enabled=enabled),resetInbox=false)
        if(enabled)db.actions().filter{it.accountId==id && it.status=="pending"}.forEach{db.putAction(it.copy(nextAttempt=0))}
        refresh(messages=state.value.messages)
        if(enabled){wakeActions();ArchiveWorker.schedule(context)}
    }}
    suspend fun setDefaultAccount(id: String?)=withContext(Dispatchers.IO){coordinator.data{
        require(id==null || db.accounts().any{it.id==id}){"Ящик не найден."}
        settings.edit().putString("default-sender",id).apply();refresh()
    }}
    fun setMailLayout(choice: MailLayout) {
        // Settings have already been loaded on the IO dispatcher. apply() persists asynchronously.
        AppearancePreferences.writeLayout(settings, choice)
        layout.value = choice
    }
    suspend fun setStyle(style: MailStyle)=withContext(Dispatchers.IO){coordinator.data{
        AppearancePreferences.write(settings,style);refresh(messages=state.value.messages)
    }}
    suspend fun setAutoHidePanels(enabled: Boolean)=withContext(Dispatchers.IO){coordinator.data{
        settings.edit().putBoolean("auto-hide-panels",enabled).apply();refresh(messages=state.value.messages)
    }}
    suspend fun setPoll(poll: PollSettings)=withContext(Dispatchers.IO){coordinator.data{
        val p=PollSettings.normalized(poll.foregroundMinutes,poll.backgroundMinutes)
        settings.edit().putInt("foreground-minutes",p.foregroundMinutes).putInt("background-minutes",p.backgroundMinutes).apply();refresh()
    }}
    suspend fun sync(accountId: String?=null,warmBodies: Boolean=true,notificationPreviews: Boolean=false): SyncResult=
        checkAccounts(accountId,false,notificationPreviews).also{if(warmBodies)requestBodyWarmup()}
    suspend fun syncUnread(accountId: String?): SyncResult=checkAccounts(accountId,true).also{requestBodyWarmup()}
    private suspend fun checkAccounts(accountId: String?,unread: Boolean,notificationPreviews: Boolean=false): SyncResult=supervisorScope {
        val ids=coordinator.data{state.value.accounts.filter{it.enabled && (accountId==null || it.id==accountId)}.map{it.id}}
        val results=ids.map{id->async(Dispatchers.IO){parallelChecks.withPermit{ArchivePriority.foreground { checkAccount(id,unread,notificationPreviews) }}}}.awaitAll()
        SyncResult(results.sumOf{it.newUnread},results.flatMap{it.errors},results.any{it.dnsFailed})
    }
    private suspend fun checkAccount(id: String,unread: Boolean,notificationPreviews: Boolean): SyncResult=coordinator.poll(id) {
        var request: Request?=null
        val started=System.nanoTime()
        try {
            coordinator.request(prepare={capture(id).also{request=it}},fetch={captured->
                val password=vault.open(id,captured.account.secret)
                if(notificationPreviews && !unread && captured.cursor.ready) {
                    CheckReply(inbox=gateway.inboxWithNotificationPreviews(captured.account,password,captured.cached,captured.cursor))
                } else withTimeout(30_000){val coroutine=currentCoroutineContext();runInterruptible(Dispatchers.IO){
                    if(unread)CheckReply(unread=gateway.unread(captured.account,password,captured.cached){coroutine.ensureActive()})
                    else CheckReply(inbox=gateway.inbox(captured.account,password,captured.cached,checkCancelled={coroutine.ensureActive()}))
                }}
            },commit={captured,response->
                if(!current(captured))return@request SyncResult(0,emptyList())
                val now=state.value.messages.filter{it.accountId==id && SyncRules.remoteInbox(it)}
                val guarded=protected(captured)
                val page=response.inbox
                val unreadPage=response.unread
                val merged=if(page!=null)SyncRules.checkedPage(captured.cached,now,page,guarded) else SyncRules.unreadPage(captured.cached,now,unreadPage!!,guarded)
                val validity=page?.validity?:unreadPage!!.validity
                val observedIds=(page?.messages?:unreadPage!!.messages).map{it.id}.toSet()
                val arrival=NotificationRules.arrivals(captured.cursor,validity?:0,merged.filter{it.id in observedIds},complete=page!=null)
                val arrived=arrival.arrived
                val total=page?.history?.total?:unreadPage?.total
                val previousEpoch=now.firstOrNull()?.validity
                rememberEpoch(id,validity,total)
                val deleting=db.actions().filter{ActionRules.folderMove(it.kind) && it.active}.map{it.messageId}.toSet()
                val pendingInWindow=merged.count{it.id in deleting && it.id in observedIds && SyncRules.remoteInbox(it)}
                val edit=syncPrefs.edit().putInt("count:$id",((total?:merged.size)-pendingInWindow).coerceAtLeast(0)).putLong("checked:$id",System.currentTimeMillis())
                    .putLong("duration:$id",(System.nanoTime()-started)/1_000_000).remove("error:$id")
                val unreadCount=page?.history?.unread?:unreadPage?.messages?.count{it.unread}
                if(unreadCount!=null)edit.putInt("unread:$id",UnreadCounts.reconcile(unreadCount,page?.messages?:unreadPage!!.messages,now,guarded))
                else if(previousEpoch!=null && previousEpoch!=validity)edit.remove("unread:$id")
                if(page!=null) {
                    val oldIds=captured.cached.filter{it.localFolder=="inbox" && !it.searchOnly}.map{it.id}.toSet()
                    val expanded=now.any{it.localFolder=="inbox" && !it.searchOnly && it.id !in oldIds}
                    edit.putBoolean(id,true).putBoolean("older:$id",if(expanded && previousEpoch==validity)state.value.history[id]?.hasOlder?:page.history.hasOlder else page.history.hasOlder)
                }else if(previousEpoch!=null && previousEpoch!=validity)edit.putBoolean(id,false).putBoolean("older:$id",true)
                val lastKnown=captured.cached.maxOfOrNull{it.uid}?:0L
                val archiveChanged=total!=null && total!=state.value.history[id]?.total ||
                    validity!=previousEpoch || (page?.messages?:unreadPage!!.messages).any{it.uid>lastKnown}
                edit.apply();saveRemote(now,merged,arrived)
                if(archiveChanged && archiveEnabled && id in archiveSelection())ArchiveWorker.enqueue(context)
                // Commit the cursor only after the mail and pending notification were saved.
                // An interrupted save must leave this UID eligible for a later retry.
                syncPrefs.edit().putLong("alert-validity:$id",arrival.cursor.validity).putLong("alert-uid:$id",arrival.cursor.uid).putBoolean("alert-ready:$id",arrival.cursor.ready).apply()
                SyncResult(arrived.size,emptyList())
            })?:SyncResult(0,emptyList())
        }catch(e: TimeoutCancellationException){checkFailed(request,SocketTimeoutException(),started)}
        catch(e: CancellationException){throw e}catch(e: Exception){checkFailed(request,e,started)}
    }
    private suspend fun checkFailed(request: Request?,error: Exception,started: Long): SyncResult=coordinator.data {
        if(request==null || !current(request))return@data SyncResult(0,emptyList())
        val message=friendlyError(error);val id=request.account.id
        syncPrefs.edit().putString("error:$id",message).putLong("duration:$id",(System.nanoTime()-started)/1_000_000).apply()
        refresh(messages=state.value.messages);SyncResult(0,listOf("${request.account.name}: $message"),error.isMailDnsFailure())
    }
    private fun actionFor(m: MailItem,kind: ActionKind,unread: Boolean?=null,starred: Boolean?=null): MailAction {
        val id=kind.name+":"+m.id
        val previous=db.action(id)
        val original=if(kind==ActionKind.FLAGS && previous!=null)JSONObject(previous.payload)else db.encodeMessage(if(kind in setOf(ActionKind.FLAGS,ActionKind.MARK_ANSWERED,ActionKind.MARK_FORWARDED) || ActionRules.folderMove(kind) || kind==ActionKind.REMOVE_DRAFT)m.copy(body="",attachments=emptyList(),outgoing=emptyList(),forwarding=null)else m)
        m.sourceDraftId?.let{source->db.message(source)?.let{original.put("_origin",db.encodeMessage(it.copy(body="",htmlBody="",composer=null,attachments=emptyList(),outgoing=emptyList(),forwarding=null)))
            state.value.accounts.find{a->a.id==it.accountId}?.let{a->original.put("_originServer",AuthRules.serverKey(a))}}}
        val account=state.value.accounts.find{it.id==m.accountId}?:error("Ящик не найден.")
        return MailAction(id,m.accountId,m.id,kind,original.toString(),maxOf((previous?.revision?:0)+1,m.editRevision),m.subject,AuthRules.serverKey(account),
            unread?:previous?.unread,starred?:previous?.starred,created=previous?.created?:System.currentTimeMillis())
    }
    private fun wakeActions() {
        ActionWorker.enqueue(context)
        (context.applicationContext as MailApplication).flushActions()
    }
    suspend fun changeFlags(message: MailItem,unread: Boolean?=null,starred: Boolean?=null)=withContext(Dispatchers.IO) {
        coordinator.data {
            val now=selectedRows(setOf(message.id)).firstOrNull()?:return@data
            val changed=now.copy(unread=unread?:now.unread,starred=starred?:now.starred)
            adjustUnreadCount(now.accountId,listOf(now),listOf(changed))
            db.applyActions(listOf(changed),actions=if(FolderRules.remote(now))listOf(actionFor(now,ActionKind.FLAGS,unread,starred))else emptyList())
            flagsChanged(listOf(now.id));refresh()
        }
        wakeActions()
    }
    suspend fun markRead(ids: Set<String>,unread: Boolean): FlagChange=withContext(Dispatchers.IO) {
        val changed=coordinator.data {
            val rows=selectedRows(ids)
            val updated=rows.map{it.copy(unread=unread)}
            rows.groupBy{it.accountId}.forEach{(id,before)->adjustUnreadCount(id,before,updated.filter{it.accountId==id})}
            db.applyActions(updated,actions=rows.filter(FolderRules::remote).map{actionFor(it,ActionKind.FLAGS,unread=unread)})
            flagsChanged(rows.map{it.id});refresh();rows.map{it.id}.toSet()
        }
        wakeActions();FlagChange(changed,emptyList())
    }
    suspend fun deleteMessages(ids: Set<String>): DeleteResult=withContext(Dispatchers.IO) {
        val result=coordinator.data {
            val selected=selectedRows(ids)
            val chosen=selected.filterNot(FolderRules::trash)
            val remote=chosen.filter(TrashRules::movesToTrash)
            val local=chosen.filter{TrashRules.local(it) && it.localFolder!="sent"}
            val actions=remote.map{actionFor(it,ActionKind.TRASH)}.toMutableList()
            remote.filter{it.uid==0L}.forEach{m->db.action(ActionKind.APPEND_SENT.name+":"+m.id)?.let{db.completeAction(it)}}
            local.forEach{m->
                db.action(ActionKind.APPEND_DRAFT.name+":"+m.id)?.let{db.completeAction(it)}
                m.sourceDraftId?.let{db.message(it)}?.let{actions+=actionFor(it,ActionKind.REMOVE_DRAFT)}
                ForwardWorker.cancel(context,m.id)
            }
            val pending=remote.map{it.copy(pendingDelete=true)}+actions.filter{it.kind==ActionKind.REMOVE_DRAFT}.mapNotNull{db.message(it.messageId)?.copy(pendingDelete=true)}
            db.applyActions(pending,remove=local.map{it.id}.toSet(),actions=actions)
            local.forEach { sharedDrafts.discard(it.id) }
            remote.groupBy{it.accountId}.forEach{(id,rows)->
                val edit=syncPrefs.edit()
                if(syncPrefs.contains("unread:$id"))edit.putInt("unread:$id",TrashRules.unreadAfter(syncPrefs.getInt("unread:$id",0),rows))
                if(syncPrefs.contains("count:$id"))edit.putInt("count:$id",(syncPrefs.getInt("count:$id",0)-rows.count(SyncRules::remoteInbox)).coerceAtLeast(0))
                edit.apply()
            }
            refresh()
            val errors=buildList {
                if(selected.size!=chosen.size)add(TrashRules.ALREADY_IN_TRASH)
                if(chosen.size!=remote.size+local.size)add("Дождитесь окончания отправки, чтобы удалить оставшиеся письма.")
            }
            DeleteResult((remote+local).map{it.id}.toSet(),errors)
        }
        wakeActions();result
    }
    suspend fun spamMessages(ids: Set<String>,toInbox: Boolean): DeleteResult=withContext(Dispatchers.IO) {
        val result=coordinator.data {
            val chosen=selectedRows(ids)
            val rows=chosen.filter{SpamRules.eligible(it,toInbox)}
            val kind=if(toInbox)ActionKind.RESTORE_INBOX else ActionKind.SPAM
            db.applyActions(rows.map{it.copy(pendingDelete=true)},actions=rows.map{actionFor(it,kind)})
            spamCounts(rows,-1)
            refresh()
            DeleteResult(rows.map{it.id}.toSet(),if(rows.size<chosen.size)listOf("Для части выбранных писем это действие недоступно.")else emptyList())
        }
        wakeActions();result
    }
    private fun spamCounts(rows: List<MailItem>,delta: Int) {
        rows.filter(SyncRules::remoteInbox).groupBy{it.accountId}.forEach{(id,messages)->
            val edit=syncPrefs.edit()
            if(syncPrefs.contains("count:$id"))edit.putInt("count:$id",(syncPrefs.getInt("count:$id",0)+delta*messages.size).coerceAtLeast(0))
            if(syncPrefs.contains("unread:$id"))edit.putInt("unread:$id",(syncPrefs.getInt("unread:$id",0)+delta*messages.count{it.unread}).coerceAtLeast(0))
            edit.apply()
        }
    }
    private fun adjustUnreadCount(id: String,before: List<MailItem>,after: List<MailItem>) {
        if(syncPrefs.contains("unread:$id"))syncPrefs.edit().putInt("unread:$id",UnreadCounts.changed(syncPrefs.getInt("unread:$id",0),before,after)).apply()
    }
    suspend fun notificationEnvironmentChanged()=withContext(Dispatchers.IO){coordinator.data{
        refresh(messages=state.value.messages)
        if(pendingBodies().isNotEmpty()){
            NotificationPreviewWorker.enqueue(context);(context.applicationContext as MailApplication).warmBodies()
        }
    }}
    suspend fun dismissNotifications(ids: Set<String>)=withContext(Dispatchers.IO){coordinator.data{notifications.dismiss(ids);refresh(messages=state.value.messages)}}
    suspend fun testNotification(): Boolean=withContext(Dispatchers.IO){notifications.test()}
    suspend fun backgroundStarted(token: String,kind: String="auto")=withContext(Dispatchers.IO){coordinator.data{
        val now=System.currentTimeMillis()
        settings.edit().putString("poll-token",token).putString("poll-kind",kind).putLong("poll-start",now).putLong("poll-end",0).putInt("poll-arrived",0).putString("poll-result","running").putString("poll-error","")
            .apply{if(kind=="auto")putString("poll-auto-token",token).putLong("poll-auto-start",now).putLong("poll-auto-end",0).putString("poll-auto-result","running")}.apply()
        refresh(messages=state.value.messages)
    }}
    suspend fun backgroundFinished(token: String,result: String,error: String="",newUnread: Int=0)=withContext(Dispatchers.IO){coordinator.data{
        if(settings.getString("poll-auto-token",null)==token)settings.edit().putLong("poll-auto-end",System.currentTimeMillis()).putString("poll-auto-result",result).apply()
        if(settings.getString("poll-token",null)==token)settings.edit().putLong("poll-end",System.currentTimeMillis()).putString("poll-result",result).putString("poll-error",error).putInt("poll-arrived",newUnread).apply()
        refresh(messages=state.value.messages)
    }}
    private fun readBodyFailures(): MutableMap<String,BodyFailure> = runCatching {
        val entries=JSONArray(settings.getString("body-failures","[]"))
        (0 until entries.length()).associate{i->val j=entries.getJSONObject(i);j.getString("id") to BodyFailure(j.getInt("attempts"),j.getLong("retryAt"),j.getString("error"))}.toMutableMap()
    }.getOrDefault(mutableMapOf())
    private fun saveBodyFailures(){
        val missing=state.value.messages.filter{!it.contentCached}.map{it.id}.toSet()
        bodyFailures.keys.retainAll(missing)
        val entries=JSONArray().apply{bodyFailures.entries.sortedByDescending{it.value.retryAt}.take(200).forEach{(id,f)->
            put(JSONObject().put("id",id).put("attempts",f.attempts).put("retryAt",f.retryAt).put("error",f.error))
        }}
        settings.edit().putString("body-failures",entries.toString()).apply()
    }
    suspend fun requestBodyWarmup()=withContext(Dispatchers.IO){
        val pending=coordinator.data{pendingBodies().isNotEmpty()}
        if(pending){NotificationPreviewWorker.enqueue(context);(context.applicationContext as MailApplication).warmBodies()}
    }
    suspend fun retryBodyWarmup()=withContext(Dispatchers.IO){
        coordinator.data{bodyFailures.clear();saveBodyFailures();bodyCache=bodyCache.copy(error="");refresh(messages=state.value.messages)}
        requestBodyWarmup()
    }
    /** Same pipeline is used in the polling worker and while visible; only one pipeline owns a batch. */
    suspend fun prefetchBodies(budgetMs: Long=120_000): BodyWarmupResult=withContext(Dispatchers.IO){bodyMutex.withLock{
        if(coordinator.data{pendingBodies().isEmpty()})return@withLock BodyWarmupResult(0,0,false)
        val deadline=System.nanoTime()+budgetMs*1_000_000
        val served=mutableMapOf<String,Int>();var round=0;var saved=0
        coordinator.data{bodyCache=bodyCache.copy(running=true);refresh(messages=state.value.messages)}
        try {
            while(System.nanoTime()<deadline){
                currentCoroutineContext().ensureActive()
                val batches=coordinator.data{
                    val priority=notifications.contentPriorityIds()
                    val pending=pendingBodies()
                    ContentCacheRules.batches(ContentCacheRules.eligible(pending,bodyFailures,System.currentTimeMillis()),priority,served)
                        .mapNotNull{messages->capture(messages.first().accountId)?.let{it to messages}}
                }
                if(batches.isEmpty())break
                round++;batches.forEach{served[it.first.account.id]=round}
                supervisorScope{batches.map{(request,missing)->async {
                    val account=request.account
                    val source=missing.first()
                    try {
                        gateway.contents(account,vault.open(account.id,account.secret),missing,onItem={batch->
                            coordinator.data{
                                if(!current(request))return@data false
                                val affectedIds=batch.messages.mapTo(hashSetOf()){it.id}
                                affectedIds.addAll(batch.missingIds)
                                // A transfer belongs to one server folder and UIDVALIDITY. Commit only
                                // current rows from that transfer, including Sent, without replacing other folders.
                                val now=state.value.messages.filter {
                                    it.id in affectedIds && it.accountId==account.id &&
                                        it.remoteFolder==source.remoteFolder && it.validity==source.validity &&
                                        !it.pendingDelete
                                }
                                val cachedAt=System.currentTimeMillis()
                                val merged=SyncRules.contentBatch(now,batch).map{it.copy(cachedAt=cachedAt)}
                                affectedIds.forEach{bodyFailures.remove(it)}
                                batch.failures.forEach{(id,error)->bodyFailures[id]=ContentCacheRules.failed(bodyFailures[id],cachedAt,"${account.name}: $error")}
                                saved+=merged.size;bodyCache=bodyCache.copy(saved=saved)
                                if(batch.missingIds.isNotEmpty())coordinator.invalidate(account.id)
                                saveRemote(now,merged);saveBodyFailures();StorageWorker.enqueue(context)
                                batch.missingIds.isEmpty()
                            }
                        },onStart={m->coordinator.data{
                            System.nanoTime()<deadline && current(request) && state.value.messages.any {
                                it.id==m.id && it.accountId==m.accountId && it.remoteFolder==m.remoteFolder &&
                                    it.validity==m.validity && it.uid==m.uid && !it.pendingDelete &&
                                    !it.contentCached && ContentCacheRules.warmSource(it)
                            }
                        }},
                            around={m,action->coordinator.content(contentKey(m)){
                                if(coordinator.data{db.message(m.id)?.contentCached==true || db.archive.hasBody(m)})true
                                else if(m.id in notifications.contentPriorityIds())ArchivePriority.foreground { action() }
                                else action()
                            }})
                    }catch(e: CancellationException){throw e}catch(e: Exception){coordinator.data{
                        if(current(request)){
                            missing.filter{m->state.value.messages.any{it.id==m.id && !it.contentCached}}.forEach{m->
                                bodyFailures[m.id]=ContentCacheRules.failed(bodyFailures[m.id],System.currentTimeMillis(),"${account.name}: ${friendlyError(e)}")
                            }
                            saveBodyFailures()
                        }
                    }}
                }}.awaitAll()}
            }
        } finally {
            withContext(kotlinx.coroutines.NonCancellable){coordinator.data{
                val pending=pendingBodies()
                val error=pending.mapNotNull{bodyFailures[it.id]?.error}.distinct().take(3).joinToString("\n")
                bodyCache=BodyCacheStatus(false,pending.size,saved,System.currentTimeMillis(),error)
                settings.edit().putInt("body-count",saved).putLong("body-end",bodyCache.finished).putString("body-error",error).apply()
                refresh(messages=state.value.messages)
            }}
        }
        coordinator.data{
            val pending=pendingBodies()
            BodyWarmupResult(saved,pending.size,ContentCacheRules.eligible(pending,bodyFailures,System.currentTimeMillis()).isNotEmpty())
        }
    }}
    private fun pendingBodies(messages: List<MailItem> = state.value.messages,accounts: List<MailAccount> = state.value.accounts): List<MailItem> {
        val priority=notifications.contentPriorityIds()
        val active=accounts.filter{it.enabled}.map{it.id}.toSet()
        val source=CacheRules.warmSources(messages.filter{it.accountId in active},priority,CacheRules.bodyBudget(storage.limitMb))
        return db.archive.withoutSaved(ContentCacheRules.pending(source,accounts,priority))
    }
    private fun updateStorageStatus(messages: List<MailItem>, evicted: Set<String>, attachmentBytes: Long) {
        var bytes = 0L
        var count = 0
        for (message in messages) {
            if (FolderRules.remote(message) && message.contentCached && message.id !in evicted) {
                bytes += message.cacheBytes
                count++
            }
        }
        storage = storage.copy(bodyBytes = bytes, attachmentBytes = attachmentBytes, cachedBodies = count,
            checkedAt = System.currentTimeMillis())
    }
    suspend fun storageStatus() = withContext(Dispatchers.IO) {
        val attachmentBytes = previews.bytes()
        coordinator.data {
            updateStorageStatus(db.messages(), emptySet(), attachmentBytes)
            state.value = state.value.copy(storage = storage)
        }
    }
    suspend fun setCacheLimit(value: Int)=withContext(Dispatchers.IO) {
        coordinator.data{storage=storage.copy(limitMb=CacheRules.normalized(value));settings.edit().putInt("cache-limit-mb",storage.limitMb).apply();refresh(messages=state.value.messages)}
        trimCache()
    }
    suspend fun trimCache(clear: Boolean=false): Unit = withContext(Dispatchers.IO) {
        val fileBudget = coordinator.data { CacheRules.fileBudget(storage.limitMb) }
        previews.trim(fileBudget, clear)
        val attachmentBytes = previews.bytes()
        coordinator.data {
            val messages = db.messages()
            val draftSources = messages.filter { it.localFolder in setOf("drafts", "outbox") }
                .flatMap { listOfNotNull(it.sourceDraftId, it.forwarding?.messageId) }
            val protected = db.actions().map { it.messageId }.toSet() + draftSources
            val ids = CacheRules.evict(messages, protected, CacheRules.bodyBudget(storage.limitMb), clear)
            if (ids.isNotEmpty()) {
                db.putMessages(ids.mapNotNull { db.message(it) }.map {
                    it.copy(body = it.body.take(MailContent.PREVIEW_LENGTH), htmlBody = "", contentVersion = 0,
                        contentCached = false, previewOnly = false)
                })
                bodyFailures.keys.removeAll(ids)
                saveBodyFailures()
            }
            updateStorageStatus(messages, ids, attachmentBytes)
            if (ids.isEmpty()) state.value = state.value.copy(storage = storage)
            else refresh()
        }
        if (clear) db.compact()
    }
    /** Returns true only for an actual save. Do not remove any saved or queued revision. */
    internal suspend fun closeDraft(draft: ComposeDraft, explicit: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        if (explicit || draft.shouldSaveOnExit()) {
            saveDraft(draft)
            return@withContext true
        }
        if (draft.responseKind == "reply") coordinator.data {
            val row = db.message(draft.id) ?: return@data
            if (row.localFolder == "drafts" && row.editRevision == 0L && row.sourceDraftId == null &&
                row.responseKind == "reply" && row.responseTo == draft.responseTo && row.delivery.isEmpty() &&
                row.forwarding != null && db.action(ActionKind.APPEND_DRAFT.name + ":" + row.id) == null) {
                ForwardWorker.cancel(context, row.id)
                db.removeMessage(row.id)
                forwardProgress.update { it - row.id }
                forwarded.remove(row.id)
                refresh()
            }
        }
        false
    }

    suspend fun saveDraft(draft: ComposeDraft)=withContext(Dispatchers.IO) {
        coordinator.data {
            val account=db.accounts().find{it.id==draft.accountId}?:error("Выберите ящик отправителя.")
            val stored=db.message(draft.id)
            require(stored?.localFolder!="outbox"){"Письмо уже в Исходящих. Сначала отмените его отправку."}
            val merged=if(stored!=null)ForwardRules.mergeEditor(draft,stored.forwarding)else draft
            val m=merged.toMessage(account,"drafts").copy(editRevision=(stored?.editRevision?:0)+1,sourceDraftId=stored?.sourceDraftId?:draft.sourceDraftId)
            db.applyActions(listOf(m),actions=listOf(actionFor(m,ActionKind.APPEND_DRAFT)))
            sharedDrafts.discard(m.id, m.outgoing)
            refresh()
        }
        wakeActions()
    }
    suspend fun deleteDraft(id: String) {
        deleteMessages(setOf(id))
        // A newly shared, discarded editor may have no database row yet.
        withContext(Dispatchers.IO) { if (db.message(id) == null) sharedDrafts.discard(id) }
    }
    private suspend fun sourceHeaders(source: MailItem): MessageHeaders {
        source.headers?.let{return it}
        if(source.uid<=0)return MessageHeaders(messageId=source.internetMessageId)
        val (account,version)=coordinator.data {
            val account=db.accounts().find{it.id==source.accountId && it.enabled}?:error("Включите исходный ящик для подготовки ответа.")
            account to coordinator.version(account.id)
        }
        val headers=runInterruptible{gateway.replyHeaders(account,vault.open(account.id,account.secret),source)}
        coordinator.data {
            require(coordinator.version(account.id)==version){"Параметры исходного ящика изменились."}
            db.message(source.id)?.takeIf{it.uid==source.uid && it.validity==source.validity}?.let{db.putMessage(it.copy(headers=headers))}
        }
        return headers
    }
    suspend fun reply(message: MailItem): ComposeDraft=prepareResponse(message,message.accountId,"reply")
    suspend fun forward(message: MailItem,senderId: String): ComposeDraft=prepareResponse(message,senderId,"forward")
    private suspend fun prepareResponse(message: MailItem,senderId: String,kind: String): ComposeDraft=withContext(Dispatchers.IO) {
        var source=this@MailRepository.message(message.id)?:error("Исходное письмо не найдено.")
        if(kind=="reply" && source.headers==null) {
            try {source=source.copy(headers=sourceHeaders(source))}
            catch(e: CancellationException){throw e}catch(_: Exception){/* Offline editing remains available; resolve before enqueue. */}
        }
        coordinator.data {
            val accounts=db.accounts()
            val sender=accounts.find{it.id==senderId && it.enabled}?:error("Включите ящик отправителя в меню.")
            val draft=ComposeDraft(accountId=sender.id,to=if(kind=="reply")ReplyHeaders.recipient(source)else "",
                subject=responseSubject(source.subject,kind),
                quote=ComposeContent.quote(source,kind).copy(serverKey=accounts.find{it.id==source.accountId}?.let(AuthRules::serverKey).orEmpty()),forwarding=ForwardRules.plan(source,accounts.find{it.id==source.accountId},includeOrdinary=kind=="forward"),
                responseTo=source.id,responseKind=kind)
            // Only the attachment worker needs a local row before the first save.
            if (kind != "reply" || draft.forwarding != null) {
                db.putMessage(draft.toMessage(sender,"drafts"));refresh()
                if(draft.forwarding!=null)ForwardWorker.enqueue(context,draft.id)
            }
            draft
        }
    }
    private suspend fun resolveReply(draft: ComposeDraft): ComposeDraft {
        val quote=draft.quote?.takeIf{it.kind=="reply" && it.headers==null}?:return draft
        if(quote.serverKey.isNotBlank())coordinator.data {
            val account=db.accounts().find{it.id==quote.accountId}?:error("Исходный ящик удалён. Не удалось подготовить заголовки ответа.")
            require(AuthRules.serverKey(account)==quote.serverKey){"Параметры исходного сервера изменились. Откройте исходное письмо заново."}
        }
        val headers=sourceHeaders(quote.sourceMessage())
        // Respect an explicitly edited recipient; only complete our original default.
        val to=if(draft.to==quote.senderEmail && headers.replyTo.isNotBlank())headers.replyTo else draft.to
        return draft.copy(to=to,quote=quote.copy(headers=headers))
    }
    // Called only under the short data lock. Text/sender edits and parallel file results are retained.
    private fun updateForward(id: String,change: (ForwardPlan)->ForwardPlan): ForwardPlan? {
        val m=db.message(id)?.takeIf{it.localFolder=="drafts"}?:return null
        val changed=m.forwarding?.let(change)?:return null
        if(changed.ready)db.action(ActionKind.APPEND_DRAFT.name+":"+id)?.takeIf{it.status=="pending"}?.let{db.putAction(it.copy(nextAttempt=0,error=""));wakeActions()}
        val live=forwardProgress.value[id]?.files.orEmpty().associateBy{it.key}
        val plan=changed.copy(files=changed.files.map{f->if(f.status==ForwardStatus.DOWNLOADING)f.copy(bytes=maxOf(f.bytes,live[f.key]?.bytes?:0))else f})
        db.putMessage(m.copy(forwarding=plan));forwardProgress.update{it+(id to plan)};refresh()
        return plan
    }
    suspend fun removeForwardFile(id: String,key: String)=withContext(Dispatchers.IO){coordinator.data{
        updateForward(id){it.copy(files=it.files.filterNot{file->file.key==key})}
    }}
    suspend fun retryForward(id: String)=withContext(Dispatchers.IO){coordinator.data{
        val plan=updateForward(id){it.copy(files=it.files.map{f->if(f.status==ForwardStatus.ERROR)f.copy(status=ForwardStatus.WAITING,bytes=0,error="")else f})}
        if(plan?.active==true)ForwardWorker.enqueue(context,id,androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE)
    }}
    suspend fun forwardFailed(id: String,error: String)=withContext(Dispatchers.IO){coordinator.data{
        updateForward(id){it.copy(files=it.files.map{f->if(f.status==ForwardStatus.WAITING || f.status==ForwardStatus.DOWNLOADING)f.copy(status=ForwardStatus.ERROR,error=error)else f})}
    }}
    private data class ForwardRead(val plan: ForwardPlan,val file: ForwardFile,val account: MailAccount?,val version: Long)
    suspend fun prepareForward(id: String)=withContext(Dispatchers.IO){forwardLocks.computeIfAbsent(id){Mutex()}.withLock{
        val initial=coordinator.data{
            db.message(id)?.takeIf{it.localFolder=="drafts"}?.forwarding?.also{p->forwardProgress.update{it+(id to p)}}
        }?:return@withLock
        val budget=ForwardBudget(initial.files.mapNotNull{f->f.prepared?.let{f.key to it.size}}.toMap())
        try {
            supervisorScope {
                initial.files.filter{it.status==ForwardStatus.WAITING || it.status==ForwardStatus.DOWNLOADING}.map{file->async {
                    forwardTransfers.withPermit{
                        val read=coordinator.data{
                            val plan=updateForward(id){p->p.copy(files=p.files.map{if(it.key==file.key)it.copy(status=ForwardStatus.DOWNLOADING,bytes=0,error="")else it})}?:return@data null
                            val task=plan.files.find{it.key==file.key}?:return@data null
                            ForwardRead(plan,task,db.accounts().find{it.id==plan.accountId},coordinator.version(plan.accountId))
                        }?:return@withPermit
                        try {
                            val coroutine=currentCoroutineContext()
                            var lastProgress=0L
                            val source=read.plan.sourceMessage()
                            val attachment=read.file.path?.let{Attachment(it,read.file.name,read.file.mime,read.file.size.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())}
                            if(attachment!=null)require(read.account!=null && (read.plan.sourceKey.isEmpty() || read.plan.sourceKey==ForwardRules.sourceKey(read.account))){"Параметры исходного сервера изменены. Создайте пересылку из обновлённого письма."}
                            val cached=attachment?.let{attachmentCache.existing(source,it)}
                            val prepared=runInterruptible(Dispatchers.IO){
                                forwarded.prepareFile(id,file.key,file.name,file.mime,file.size,cached=cached,progress={bytes->
                                    coroutine.ensureActive()
                                    val keys=forwardProgress.value[id]?.files.orEmpty().map{it.key}.toSet()
                                    check(file.key in keys){"Вложение удалено из черновика."}
                                    budget.retain(keys)
                                    budget.progress(file.key,bytes)
                                    val now=System.nanoTime()
                                    if(now-lastProgress>=200_000_000){
                                        lastProgress=now
                                        forwardProgress.update{all->all[id]?.let{p->all+(id to p.copy(files=p.files.map{if(it.key==file.key && it.status==ForwardStatus.DOWNLOADING)it.copy(bytes=bytes)else it}))}?:all}
                                    }
                                }) { output->
                                    if(attachment!=null){
                                        val a=read.account?:error("Исходный ящик удалён.")
                                        require(a.enabled){"Включите исходный ящик для загрузки вложений."}
                                        gateway.attachment(a,vault.open(a.id,a.secret),source,attachment,output)
                                    }else (context.contentResolver.openInputStream(Uri.parse(requireNotNull(file.sourceUri)))?:error("Не удалось открыть ${file.name}"))
                                        .use{it.copyTo(output,64*1024)}
                                }
                            }.copy(contentId=read.file.contentId)
                            coordinator.data{
                                require(read.file.path==null || coordinator.version(read.plan.accountId)==read.version){"Исходный ящик изменён. Повторите подготовку вложения."}
                                if(attachment!=null && db.message(id)?.forwarding?.files?.any{it.key==file.key}==true)
                                    forwarded.existing(id,file.key,file.name)?.let{attachmentCache.remember(source,attachment,it)}
                                updateForward(id){p->p.copy(files=p.files.map{if(it.key==file.key)it.copy(status=ForwardStatus.READY,prepared=prepared,bytes=prepared.size,error="")else it})}
                            }
                        }catch(e: CancellationException){throw e}catch(e: Exception){
                            budget.remove(file.key)
                            coordinator.data{updateForward(id){p->p.copy(files=p.files.map{if(it.key==file.key)it.copy(status=ForwardStatus.ERROR,bytes=0,error=friendlyError(e))else it})}}
                        }
                    }
                }}.awaitAll()
            }
        } finally {
            withContext(kotlinx.coroutines.NonCancellable){coordinator.data{
                if(db.message(id)?.localFolder!="drafts"){forwardProgress.update{it-id};if(db.message(id)==null)forwarded.remove(id)}
            }}
        }
    }}
    suspend fun send(draft: ComposeDraft)=withContext(Dispatchers.IO) {
        MailRules.validateDraft(draft)?.let{error(it)}
        val resolved=resolveReply(draft)
        MailRules.validateDraft(resolved)?.let{error(it)}
        val flattened=ForwardRules.sending(resolved).copy(timestamp=System.currentTimeMillis())
        ComposeContent.requireResources(flattened)
        val frozen=queueFiles.freeze(flattened)
        var queued=false
        try {coordinator.data {
            val account=db.accounts().find{it.id==draft.accountId}?:error("Ящик отправителя не найден.")
            val old=db.message(draft.id)
            require(old?.localFolder!="outbox"){"Письмо уже находится в Исходящих."}
            val m=frozen.toMessage(account,"outbox").copy(delivery="queued",sourceDraftId=old?.sourceDraftId?:draft.sourceDraftId,editRevision=(old?.editRevision?:0)+1)
            db.applyActions(listOf(m),actions=listOf(actionFor(m,ActionKind.SEND)),removeActions=setOf(ActionKind.APPEND_DRAFT.name+":"+m.id))
            queued=true
            sharedDrafts.discard(draft.id)
            forwardProgress.update{it-draft.id};refresh()
        }}catch(e: Exception){if(!queued)queueFiles.removeUris(frozen.attachments.map{it.uri}.toSet());throw e}
        wakeActions()
    }
    /** Both the archive LIST and ordinary folder discovery update the same drawer metadata. */
    private fun reconcileFolderList(id: String,folders: List<ServerFolder>) {
        val existing=db.folders().filter{it.accountId==id}.associateBy{it.path}
        val updated=folders.map{f->existing[f.path]?.let{f.copy(total=it.total,unread=it.unread,validity=it.validity,hasOlder=it.hasOlder,checkedAt=it.checkedAt,syncing=it.syncing,error=it.error)}?:f}
        val removed=existing.keys-folders.map{it.path}.toSet()
        val obsolete=state.value.messages.filter{it.accountId==id && FolderRules.remote(it) && it.remoteFolder in removed}.map{it.id}.toSet()
        if(updated.associateBy{it.path}!=existing || obsolete.isNotEmpty()) {
            db.replaceFolders(id,updated,obsolete)
            refresh(messages=state.value.messages.filter{it.id !in obsolete})
        }
    }
    suspend fun discoverFolders(accountId: String?=null,maxAgeMs: Long=0)=withContext(Dispatchers.IO) {
        val ids=state.value.accounts.filter{it.enabled && (accountId==null || it.id==accountId)}.map{it.id}
        for(id in ids) {
            val (a,version)=coordinator.data {
                val account=state.value.accounts.find{it.id==id && it.enabled}?:return@data null
                val age=System.currentTimeMillis()-syncPrefs.getLong("folders-listed:$id",0)
                if(age in 0 until maxAgeMs)return@data null
                account to coordinator.version(id)
            }?:continue
            val folders=runInterruptible{gateway.folders(a,vault.open(a.id,a.secret))}
            coordinator.data {
                if(coordinator.version(a.id)!=version || db.accounts().none{it.id==a.id && it.enabled})return@data
                reconcileFolderList(a.id,folders)
                syncPrefs.edit().putLong("folders-listed:$id",System.currentTimeMillis()).apply()
            }
        }
    }
    suspend fun syncVisibleFolders(accountId: String?,path: String?,role: FolderRole?): List<String> = supervisorScope {
        fun targets(id: String)=state.value.folders.filter {
            it.accountId==id && (if(path!=null)it.path==path else it.role==role)
        }
        state.value.accounts.filter{it.enabled && (accountId==null || it.id==accountId)}.map{account->async(Dispatchers.IO) {
            try {
                if(targets(account.id).isEmpty())discoverFolders(account.id,maxAgeMs=FolderRules.DISCOVERY_MAX_AGE_MS)
                targets(account.id).forEach{syncFolder(it.accountId,it.path)}
                targets(account.id).mapNotNull{folder->folder.error.takeIf{it.isNotBlank()}?.let{"${account.name}: $it"}}
            }catch(e: CancellationException){throw e}catch(e: Exception){listOf("${account.name}: ${friendlyError(e)}")}
        }}.awaitAll().flatten()
    }
    private fun publishFolderState() {
        state.value = state.value.copy(folders = db.folders())
    }

    suspend fun syncFolder(accountId: String,path: String)=withContext(Dispatchers.IO){folderLocks.computeIfAbsent(accountId+"|"+path){Mutex()}.withLock {
        var folder: ServerFolder?=null
        val coroutine = currentCoroutineContext()
        try {
            coordinator.request(prepare={
                val f=db.folders().find{it.accountId==accountId && it.path==path}?:return@request null
                if(f.role==FolderRole.INBOX)return@request null
                folder=f
                val captured=capture(accountId)?:return@request null
                val cache=state.value.messages.filter{it.accountId==accountId && FolderRules.remote(it) && it.remoteFolder==path}
                db.putFolders(listOf(f.copy(syncing=true,error="")))
                publishFolderState()
                captured.copy(cached=cache) to f
            },fetch={(r,f)->runInterruptible {
                gateway.inbox(r.account,vault.open(accountId,r.account.secret),r.cached,pageSize=100,folderPath=f.path,role=f.role) {
                    coroutine.ensureActive()
                }
            }},commit={(r,f),page->
                if(!current(r))return@request
                val now=state.value.messages.filter{it.accountId==accountId && FolderRules.remote(it) && it.remoteFolder==path}
                val byId=now.associateBy{it.id}
                val localCopies=state.value.messages.filter{it.accountId==accountId && it.uid==0L && FolderRules.sent(it) && it.internetMessageId.isNotBlank()}.associateBy{it.internetMessageId}
                val flagActions = mutableListOf<MailAction>()
                val protectedIds=protected(r)
                val incoming=page.messages.map{m->
                    val local=localCopies[m.internetMessageId]
                    val current=byId[m.id]
                    val reused=local?:current
                    val withBody=(if(reused?.contentCached==true)m.copy(id=local?.id?:m.id,body=reused.body,htmlBody=reused.htmlBody,contentVersion=reused.contentVersion,cacheBytes=reused.cacheBytes,attachments=reused.attachments,outgoing=reused.outgoing,contentCached=true,previewOnly=reused.previewOnly)else m)
                        .copy(answered=m.answered || current?.answered==true,forwarded=m.forwarded || current?.forwarded==true)
                    if(local!=null) {
                        if(local.unread!=m.unread || local.starred!=m.starred)flagActions += actionFor(withBody,ActionKind.FLAGS,unread=local.unread,starred=local.starred)
                        withBody.copy(unread=local.unread,starred=local.starred)
                    }else if(m.id in protectedIds && current!=null)withBody.copy(unread=current.unread,starred=current.starred)else withBody
                }
                val ids=incoming.map{it.id}.toSet()
                val firstUid=page.messages.minOfOrNull{it.uid}
                val merged=now.filter{it.validity==page.validity && it.id !in ids && page.history.total!=0 &&
                    (it.searchOnly || page.history.hasOlder && firstUid!=null && it.uid<firstUid)}+incoming
                val latest=db.folders().find{it.accountId==accountId && it.path==path}?:return@request
                val updated=latest.copy(total=page.history.total,unread=page.history.unread?:latest.unread,validity=page.validity?:0,hasOlder=page.history.hasOlder,
                    checkedAt=System.currentTimeMillis(),syncing=false,error="")
                val previews = db.applyFolderSync(now, merged, updated, flagActions)
                if(archiveEnabled && accountId in archiveSelection() && (updated.total!=latest.total ||
                    updated.validity!=latest.validity || incoming.any{it.id !in byId}))ArchiveWorker.enqueue(context)
                if(f.validity>0 && f.validity!=page.validity)coordinator.invalidate(accountId)
                val mergedIds = merged.mapTo(hashSetOf()) { it.id }
                val removedIds = byId.keys - mergedIds
                if (previews.isEmpty() && removedIds.isEmpty() && flagActions.isEmpty()) {
                    publishFolderState()
                } else {
                    val changed = previews.associateBy { it.id }.toMutableMap()
                    val messages = buildList {
                        for (item in state.value.messages) {
                            if (item.id !in removedIds) add(changed.remove(item.id) ?: item)
                        }
                        addAll(changed.values)
                    }
                    refresh(messages=messages)
                }
            })
        }catch(e: CancellationException){throw e}catch(e: Exception){coordinator.data {
            if (folder != null) db.folders().find { it.accountId == accountId && it.path == path }?.let { latest ->
                db.putFolders(listOf(latest.copy(syncing = false, checkedAt = System.currentTimeMillis(), error = friendlyError(e))))
                publishFolderState()
            }
        }}finally{withContext(kotlinx.coroutines.NonCancellable){coordinator.data{
            db.folders().find{it.accountId==accountId && it.path==path && it.syncing}?.let{
                db.putFolders(listOf(it.copy(syncing=false)))
                publishFolderState()
            }
        }}}
        if(folder?.role==FolderRole.SENT)requestBodyWarmup()
    }}
    suspend fun folderStep(): Boolean=withContext(Dispatchers.IO) {
        val target=coordinator.data {
            val active=db.accounts().filter{it.enabled}.map{it.id}.toSet();val now=System.currentTimeMillis()
            db.folders().filter{it.accountId in active && it.role!=FolderRole.INBOX && !it.syncing && (it.error.isBlank() || now-it.checkedAt>60_000) && now-it.checkedAt>15*60_000}
                .sortedWith(compareBy<ServerFolder>{if(it.role in setOf(FolderRole.DRAFTS,FolderRole.SENT))1 else 2}.thenBy{it.checkedAt}).firstOrNull()
        }?:return@withContext false
        syncFolder(target.accountId,target.path)
        true
    }
    suspend fun draftForEditing(id: String): ComposeDraft=withContext(Dispatchers.IO) {
        val m=message(id)?:error("Черновик не найден.")
        if(m.localFolder=="drafts")return@withContext ComposerHtml.forEditing(m.draft())
        require(m.localFolder=="remote-drafts"){"Это письмо не является черновиком."}
        coordinator.data {
            db.messages().firstOrNull{it.localFolder=="drafts" && it.sourceDraftId==m.id}?.let{return@data ComposerHtml.forEditing((db.message(it.id)?:it).draft())}
            val account=db.accounts().find{it.id==m.accountId}?:error("Ящик не найден.")
            val draft=ComposerHtml.forEditing(ComposeDraft(accountId=m.accountId,to=m.composer?.to?:HeaderText.editableRecipients(m.recipients),subject=m.composer?.subject?:m.subject,body=m.composer?.text?:m.body,bodyHtml=m.composer?.bodyHtml?:m.htmlBody.takeIf{m.composer==null && it.isNotBlank()}?.let(ComposerHtml::clean),forwarding=ForwardRules.plan(m,account,restoreDraft=true),quote=m.composer?.quote?:m.takeIf{m.composer==null && it.htmlBody.isNotBlank()}?.let{ComposeContent.quote(it,"draft").copy(plain="",html="")},quoteIncluded=m.composer?.quoteIncluded?:true,responseTo=m.composer?.responseTo?:m.composer?.quote?.messageId,responseKind=m.composer?.responseKind?.takeIf{it.isNotBlank()}?:m.composer?.quote?.kind.orEmpty(),cc=m.composer?.cc?:HeaderText.editableRecipients(m.cc),bcc=m.composer?.bcc?:HeaderText.editableRecipients(m.bcc),internetMessageId=m.internetMessageId,sourceDraftId=m.id))
            db.putMessage(draft.toMessage(account,"drafts"));refresh()
            if(draft.forwarding!=null)ForwardWorker.enqueue(context,draft.id)
            draft
        }
    }
    private fun sameActionServer(a: MailAction)=db.accounts().any{it.id==a.accountId && AuthRules.serverKey(it)==a.serverKey}
    private fun actionMessage(a: MailAction)=db.decodeMessage(JSONObject(a.payload))
    private fun actionOrigin(a: MailAction)=JSONObject(a.payload).optJSONObject("_origin")?.let{db.decodeMessage(it)}
    private fun trustedOrigin(action: MailAction): MailItem? {
        val origin=actionOrigin(action)?:return null
        val owner=state.value.accounts.find{it.id==origin.accountId}?:return null
        val key=JSONObject(action.payload).optString("_originServer").ifBlank{if(origin.accountId==action.accountId)action.serverKey else ""}
        return origin.takeIf{key.isNotBlank() && key==AuthRules.serverKey(owner)}
    }
    private fun MailItem.draft()=ComposeDraft(id,accountId,composer?.to?:recipients,composer?.subject?:subject,composer?.text?:body,outgoing,delivery=="uncertain",forwarding,internetMessageId,sourceDraftId,date,composer?.responseTo?:responseTo,composer?.responseKind?.takeIf{it.isNotBlank()}?:responseKind,
        cc=composer?.cc?:cc,bcc=composer?.bcc?:bcc,quote=composer?.quote,quoteIncluded=composer?.quoteIncluded?:true,bodyHtml=composer?.bodyHtml)
    suspend fun networkAvailable() {
        archiveNetworkChanged()
        coordinator.data{refresh(messages=state.value.messages)}
        if(snapshot.value.accounts.any{it.enabled}){wakeActions();requestBodyWarmup();ArchiveWorker.enqueue(context)}
    }
    suspend fun nextActionDelay(): Long?=withContext(Dispatchers.IO){coordinator.data{
        val accounts=db.accounts().filter{it.enabled}.map{it.id}.toSet()
        db.actions().filter{it.accountId in accounts && it.status=="pending"}.minOfOrNull{(it.nextAttempt-System.currentTimeMillis()).coerceAtLeast(0)}
    }}
    suspend fun flushActions(budgetMs: Long)=withContext(Dispatchers.IO){actionMutex.withLock {
        if(!MailNotifications.access(context).connected)return@withLock
        val started=android.os.SystemClock.elapsedRealtime()
        while(android.os.SystemClock.elapsedRealtime()-started<budgetMs) {
            currentCoroutineContext().ensureActive()
            val claimed=coordinator.data {
                val accounts=db.accounts();val now=System.currentTimeMillis()
                val next=db.actions().firstOrNull{ActionRules.ready(it,accounts,now)}?:return@data emptyList<MailAction>()
                val message=actionMessage(next)
                val batch=if(next.kind==ActionKind.FLAGS || ActionRules.folderMove(next.kind))db.actions().filter{a->
                    ActionRules.ready(a,accounts,now) && a.accountId==next.accountId && a.serverKey==next.serverKey && a.kind==next.kind && a.unread==next.unread && a.starred==next.starred &&
                        actionMessage(a).let{message.uid>0 && it.uid>0 && it.remoteFolder==message.remoteFolder && it.validity==message.validity}
                }.take(100)else listOf(next)
                val process=(context.applicationContext as MailApplication).processToken
                batch.map{it.copy(status=if(it.kind==ActionKind.SEND)"sending" else "running",lease=process)}.onEach{a->
                    db.putAction(a)
                    if(a.kind==ActionKind.SEND)db.message(a.messageId)?.let{db.putMessage(it.copy(delivery="sending"))}
                }.also{refresh()}
            }
            if(claimed.isEmpty())break
            val first=claimed.first()
            try {
                val account=coordinator.data{db.accounts().find{it.id==first.accountId && it.enabled}}?:error("Ящик выключен или удалён.")
                if(first.kind!=ActionKind.SEND)require(first.serverKey==AuthRules.serverKey(account)){"Сервер ящика изменился. Проверьте действие перед повтором."}
                val password=vault.open(account.id,account.secret)
                when(first.kind) {
                    ActionKind.FLAGS -> {
                        val remote=claimed.map(::actionMessage)
                        val uids=runInterruptible{gateway.flagsMany(account,password,remote,seen=first.unread?.not(),starred=first.starred)}
                        coordinator.data {
                            if(!sameActionServer(first)){claimed.forEach{db.completeAction(it)};refresh();return@data}
                            claimed.forEach{a->
                                val m=db.message(a.messageId)
                                val updated=m?.copy(unread=a.unread?:m.unread,starred=a.starred?:m.starred)
                                if(actionMessage(a).uid in uids) {
                                    if(!db.finishAction(a,items=listOfNotNull(updated))) {
                                        db.action(a.id)?.takeIf{it.kind==ActionKind.FLAGS}?.let{newer->
                                            val base=actionMessage(newer).copy(unread=a.unread?:actionMessage(newer).unread,starred=a.starred?:actionMessage(newer).starred)
                                            db.replaceAction(newer,newer.copy(payload=db.encodeMessage(base).toString()))
                                        }
                                    }
                                }else db.finishAction(a,remove=setOf(a.messageId))
                            }
                            coordinator.invalidate(account.id);refresh()
                        }
                    }
                    ActionKind.MARK_ANSWERED,ActionKind.MARK_FORWARDED -> {
                        val original=actionMessage(first)
                        runInterruptible{gateway.markResponse(account,password,original,first.kind==ActionKind.MARK_FORWARDED)}
                        coordinator.data{if(sameActionServer(first))db.finishAction(first) else db.completeAction(first);refresh()}
                    }
                    ActionKind.TRASH -> {
                        val source=actionMessage(first)
                        if(source.uid==0L) {
                            val copies=runInterruptible{gateway.sentCopies(account,password,source)}
                            copies.forEach{copy->gateway.trashMany(account,password,listOf(copy),before={coordinator.data{sameActionServer(first)}},onConfirmed={true})}
                            coordinator.data{if(sameActionServer(first)){db.finishAction(first,remove=setOf(first.messageId));coordinator.invalidate(account.id)};refresh()}
                        }else gateway.trashMany(account,password,claimed.map(::actionMessage),
                            before={coordinator.data{require(db.accounts().any{it.id==account.id && it.enabled && AuthRules.serverKey(it)==first.serverKey}){"Ящик выключен или его сервер изменился."};true}},onConfirmed={uids->coordinator.data {
                                if(!sameActionServer(first)){claimed.forEach{db.completeAction(it)};refresh();return@data false}
                                claimed.filter{actionMessage(it).uid in uids}.forEach{a->db.finishAction(a,remove=setOf(a.messageId))}
                                coordinator.invalidate(account.id);refresh();true
                            }})
                    }
                    ActionKind.SPAM,ActionKind.RESTORE_INBOX -> {
                        val role=if(first.kind==ActionKind.SPAM)FolderRole.JUNK else FolderRole.INBOX
                        val target=gateway.moveMany(account,password,claimed.map(::actionMessage),role,
                            before={coordinator.data{require(db.accounts().any{it.id==account.id && it.enabled && AuthRules.serverKey(it)==first.serverKey}){"Ящик выключен или его сервер изменился."};true}},
                            onConfirmed={uids->coordinator.data {
                                if(!sameActionServer(first)){claimed.forEach{db.completeAction(it)};refresh();return@data false}
                                claimed.filter{actionMessage(it).uid in uids}.forEach{a->db.finishAction(a,remove=setOf(a.messageId))}
                                coordinator.invalidate(account.id);refresh();true
                            }})
                        // The acknowledged move is durable; a failed follow-up refresh must
                        // never repeat it. Folder/inbox sync records its own errors and retries.
                        try {
                            if(coordinator.data{sameActionServer(first)}) {
                                if(role==FolderRole.INBOX)sync(account.id,warmBodies=false)
                                else {discoverFolders(account.id);if(target.isNotBlank())syncFolder(account.id,target)}
                            }
                        }catch(e: CancellationException){throw e}catch(_: Exception){FolderWorker.enqueue(context)}
                    }
                    ActionKind.SEND -> {
                        val source=actionMessage(first)
                        ArchivePriority.foreground { runInterruptible{gateway.send(account,password,source.draft())} }
                        coordinator.data {
                            if(db.accounts().none{it.id==account.id})return@data
                            val sent=source.copy(localFolder="sent",delivery="accepted",pendingDelete=false)
                            val following=mutableListOf(actionFor(sent,ActionKind.APPEND_SENT))
                            trustedOrigin(first)?.let{following+=actionFor(it,ActionKind.REMOVE_DRAFT)}
                            val original=source.responseTo?.let{db.message(it)}
                            val marked=ResponseMarkers.accepted(original,source.responseKind)
                            marked?.let{m->ResponseMarkers.serverAction(m,source.responseKind)?.let{following+=actionFor(m,it)}}
                            if(db.finishAction(first,items=listOfNotNull(sent,marked),enqueue=following) && marked!=null)flagsChanged(listOf(marked.id))
                            refresh()
                        }
                    }
                    ActionKind.APPEND_DRAFT,ActionKind.APPEND_SENT -> {
                        val source=actionMessage(first)
                        val live=coordinator.data{db.message(source.id)}
                        val editing=source.draft().copy(forwarding=live?.forwarding?:source.forwarding)
                        require(editing.resourcesReady()){"Вложения черновика ещё подготавливаются. Сохраните черновик после завершения подготовки."}
                        val draft=ForwardRules.sending(editing)
                        val role=if(first.kind==ActionKind.APPEND_DRAFT)FolderRole.DRAFTS else FolderRole.SENT
                        val copy=ArchivePriority.foreground { runInterruptible{gateway.append(account,password,draft,role,first.revision,trustedOrigin(first))} }
                        coordinator.data {
                            if(!sameActionServer(first)){db.completeAction(first);refresh();return@data}
                            val copyId=FolderRules.id(account.id,copy.folder,copy.validity,copy.uid)
                            val remote=source.copy(id=if(role==FolderRole.SENT)source.id else copyId,uid=copy.uid,validity=copy.validity,remoteFolder=copy.folder,
                                localFolder=FolderRules.local(role),delivery=if(role==FolderRole.SENT)"accepted" else "",sourceDraftId=null,outgoing=draft.attachments,forwarding=null)
                            val local=db.message(source.id)
                            if(role==FolderRole.SENT) {
                                val updated=remote.copy(unread=local?.unread?:remote.unread,starred=local?.starred?:remote.starred)
                                val flags=if(updated.unread || updated.starred)listOf(actionFor(updated,ActionKind.FLAGS,unread=updated.unread,starred=updated.starred))else emptyList()
                                if(!db.finishAction(first,items=listOf(updated),enqueue=flags) && (local==null || local.pendingDelete)) {
                                    // A delete can race an accepted APPEND; clean up the acknowledged copy.
                                    db.putAction(actionFor(remote,ActionKind.TRASH))
                                }
                            }
                            else if(local?.localFolder=="drafts") {
                                // Changing sender may move a server draft between accounts.
                                // Remove the old copy only after the new APPEND is confirmed,
                                // and only in its captured account/server namespace.
                                val cleanup=trustedOrigin(first)?.takeIf{it.accountId!=account.id}?.let{listOf(actionFor(it,ActionKind.REMOVE_DRAFT))}.orEmpty()
                                db.finishAction(first,items=listOf(remote,local.copy(sourceDraftId=copyId)),enqueue=cleanup)
                            }
                            else {
                                val cleanup=actionFor(remote,ActionKind.REMOVE_DRAFT)
                                if(!db.finishAction(first,enqueue=listOf(cleanup)))db.putAction(cleanup)
                            }
                            db.putFolders(listOf(db.folders().find{it.accountId==account.id && it.path==copy.folder}?.copy(validity=copy.validity)?:ServerFolder(account.id,copy.folder,copy.folder.substringAfterLast('/'),role,validity=copy.validity)))
                            coordinator.invalidate(account.id);refresh()
                        }
                    }
                    ActionKind.REMOVE_DRAFT -> {
                        val m=actionMessage(first)
                        runInterruptible{gateway.removeDraft(account,password,m)}
                        coordinator.data{if(sameActionServer(first))db.finishAction(first,remove=setOf(m.id))else db.completeAction(first);coordinator.invalidate(account.id);refresh()}
                    }
                }
            }catch(e: CancellationException) {
                withContext(kotlinx.coroutines.NonCancellable){coordinator.data{claimed.forEach{a->
                    val updated=a.copy(status=if(a.kind==ActionKind.SEND)"uncertain" else "pending",error=if(a.kind==ActionKind.SEND)"Отправка прервана. Проверьте доставку перед повтором." else "",lease="")
                    db.replaceAction(a,updated);if(a.kind==ActionKind.SEND)db.message(a.messageId)?.let{db.putMessage(it.copy(delivery="uncertain"))}
                };refresh()}}
                throw e
            }catch(e: Exception) {
                coordinator.data {
                    val causes=mailErrorChain(e)
                    val uncertain=causes.any{it is DeliveryUncertainException}
                    val auth=causes.any{it is GoogleMailAuthException || it is jakarta.mail.AuthenticationFailedException}
                    val permanent=e is IllegalArgumentException || e is IllegalStateException && !auth && !e.message.orEmpty().contains("подготавливаются") || e is jakarta.mail.MessagingException && causes.none{it is java.io.IOException}
                    claimed.forEach{a->
                        val status=when{uncertain && a.kind==ActionKind.SEND->"uncertain";auth->"auth";permanent->"failed";else->"pending"}
                        val updated=a.copy(status=status,attempt=a.attempt+1,nextAttempt=ActionRules.retryAt(System.currentTimeMillis(),a.attempt),error=friendlyError(e),lease="")
                        if(db.replaceAction(a,updated)) {
                            val current=db.message(a.messageId)
                            if(a.kind==ActionKind.SEND && current!=null)db.putMessage(current.copy(delivery=if(status=="uncertain")"uncertain" else "queued"))
                            if(status=="failed" && current!=null && sameActionServer(a)) {
                                val original=actionMessage(a)
                                if(a.kind in setOf(ActionKind.TRASH,ActionKind.SPAM,ActionKind.RESTORE_INBOX))spamCounts(listOf(current),1)
                                db.putMessage(current.copy(pendingDelete=false,unread=if(a.kind==ActionKind.FLAGS && a.unread!=null)original.unread else current.unread,
                                    starred=if(a.kind==ActionKind.FLAGS && a.starred!=null)original.starred else current.starred))
                            }
                        }
                    }
                    refresh()
                }
            }
        }
    }}
    suspend fun retryAction(id: String,confirmUncertain: Boolean=false)=withContext(Dispatchers.IO) {
        coordinator.data {
            val a=db.action(id)?:return@data
            require(a.status!="uncertain" || confirmUncertain){"Сначала проверьте доставку и подтвердите повторную отправку."}
            require(a.status !in setOf("running","sending")){"Действие уже выполняется."}
            if(!a.active && a.kind in setOf(ActionKind.TRASH,ActionKind.SPAM,ActionKind.RESTORE_INBOX) && sameActionServer(a))spamCounts(listOfNotNull(db.message(a.messageId)),-1)
            db.putAction(a.copy(status="pending",nextAttempt=0,error="",lease=""))
            if(a.kind==ActionKind.SEND)db.message(a.messageId)?.let{db.putMessage(it.copy(delivery="queued"))}
            refresh()
        };wakeActions()
    }
    suspend fun cancelAction(id: String)=withContext(Dispatchers.IO) {
        coordinator.data {
            val a=db.action(id)?:return@data
            require(a.status !in setOf("running","sending")){"Действие уже выполняется. Дождитесь результата."}
            val current=db.message(a.messageId)?.takeIf{a.kind==ActionKind.SEND || sameActionServer(a)};val original=actionMessage(a)
            val restored=when(a.kind) {
                ActionKind.SEND->current?.copy(localFolder="drafts",delivery=if(a.status=="uncertain")"uncertain" else "")
                ActionKind.TRASH,ActionKind.REMOVE_DRAFT,ActionKind.SPAM,ActionKind.RESTORE_INBOX->current?.copy(pendingDelete=false)
                ActionKind.FLAGS->current?.copy(unread=if(a.unread!=null)original.unread else current.unread,starred=if(a.starred!=null)original.starred else current.starred)
                else->null
            }
            if(db.finishAction(a,items=listOfNotNull(restored)) && a.active && a.kind in setOf(ActionKind.TRASH,ActionKind.SPAM,ActionKind.RESTORE_INBOX))spamCounts(listOfNotNull(restored),1)
            refresh()
        }
    }
    private data class AttachmentRequest(val account: MailAccount,val version: Long)
    private suspend fun cachedAttachment(message: MailItem,file: Attachment,limit: Long?=null): java.io.File=withContext(Dispatchers.IO){
        attachmentLocks.computeIfAbsent("${message.id}|${file.path}"){Mutex()}.withLock{
            coordinator.request(prepare={
                db.accounts().find{it.id==message.accountId}?.let{AttachmentRequest(it,coordinator.version(it.id))}
            },fetch={request->runInterruptible{
                val a=request.account
                attachmentCache.prepare(message,file){output->require(a.enabled){"Включите ящик для загрузки вложения."};gateway.attachment(a,vault.open(a.id,a.secret),message,file,if(limit==null)output else BoundedMailOutput(output,limit))}
            }},commit={request,cached->
                require(coordinator.version(request.account.id)==request.version && state.value.accounts.any{it.id==request.account.id}){"Ящик изменён или удалён. Повторите открытие вложения."}
                StorageWorker.enqueue(context);cached
            })?:error("Ящик не найден.")
        }
    }
    suspend fun saveOriginal(message: MailItem,uri: Uri)=withContext(Dispatchers.IO){
        val temporary=java.io.File.createTempFile("original-",".eml",context.cacheDir)
        try {
            require(message.uid>0 && message.validity>0 && message.remoteFolder.isNotBlank()){"У письма нет оригинала на сервере."}
            coordinator.request(prepare={
                db.accounts().find{it.id==message.accountId}?.let{AttachmentRequest(it,coordinator.version(it.id))}
            },fetch={request->runInterruptible {
                val a=request.account
                require(a.enabled){"Включите ящик для сохранения оригинала."}
                temporary.outputStream().use{gateway.original(a,vault.open(a.id,a.secret),message,it)}
            }},commit={request,_->
                require(coordinator.version(request.account.id)==request.version){"Ящик изменён. Повторите сохранение."}
            })?:error("Ящик не найден.")
            currentCoroutineContext().ensureActive()
            context.contentResolver.openOutputStream(uri,"wt")?.use{output->temporary.inputStream().use{it.copyTo(output,64*1024)}}
                ?:error("Не удалось создать файл.")
        } catch(e: Exception) {
            runCatching{android.provider.DocumentsContract.deleteDocument(context.contentResolver,uri)}
            throw e
        } finally { temporary.delete() }
    }
    suspend fun download(message: MailItem,file: Attachment,uri: Uri?): Unit=withContext(Dispatchers.IO){
        if(uri==null){
            if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.Q){
                saveInDownloads(context.contentResolver,file,cachedAttachment(message,file))
            }else error("Для сохранения выберите папку.")
            return@withContext
        }
        try{
            val cached=cachedAttachment(message,file)
            context.contentResolver.openOutputStream(uri)?.use{output->cached.inputStream().use{it.copyTo(output,64*1024)}}?:error("Не удалось создать файл.")
        }catch(e: Exception){runCatching{android.provider.DocumentsContract.deleteDocument(context.contentResolver,uri)};throw e}
    }
    suspend fun openAttachment(message: MailItem,file: Attachment): OpenedAttachment=withContext(Dispatchers.IO){
        attachmentCache.opened(cachedAttachment(message,file),file)
    }
    suspend fun inlineImage(message: MailItem,file: Attachment): OpenedAttachment=withContext(Dispatchers.IO){
        require(file.contentId.isNotBlank() && file.mime.startsWith("image/",true) && message.attachments.any{it.path==file.path && it.contentId==file.contentId}){"Изображение не найдено в письме."}
        message.outgoing.firstOrNull{it.uri==file.path && it.contentId.isNotBlank()}?.let{return@withContext OpenedAttachment(it.uri,it.name,it.mime)}
        require(file.size.toLong()<=MailImageLimits.MAX_BYTES*2){"Изображение слишком большое для просмотра в письме."}
        attachmentCache.opened(cachedAttachment(message,file,MailImageLimits.MAX_BYTES),file)
    }
    suspend fun thumbnailImage(message: MailItem,file: Attachment): OpenedAttachment=withContext(Dispatchers.IO){
        require(AttachmentRules.isImage(file.name,file.mime) && message.attachments.any{it.path==file.path}){"Изображение не найдено в письме."}
        require(file.size>=0 && file.size.toLong()<=AttachmentRules.THUMBNAIL_MAX_BYTES){"Изображение слишком большое для миниатюры."}
        attachmentCache.opened(cachedAttachment(message,file,AttachmentRules.THUMBNAIL_MAX_BYTES),file)
    }
    private fun ComposeDraft.toMessage(a: MailAccount,folder: String): MailItem {
        val content=ComposeContent.render(this)
        val ownId=MessageIdentity.forDraft(id,internetMessageId)
        return MailItem(id,accountId,sender=a.senderName,senderEmail=a.email,recipients=to,cc=cc,bcc=bcc,
            subject=subject,body=content.plain,htmlBody=content.html,contentVersion=MailContent.FORMAT_VERSION,
            date=if(folder in setOf("outbox","sent") && timestamp>0)timestamp else System.currentTimeMillis(),localFolder=folder,outgoing=attachments,
            forwarding=forwarding,internetMessageId=ownId,sourceDraftId=sourceDraftId,responseTo=responseTo,responseKind=responseKind,
            attachments=attachments.filter{it.contentId.isNotBlank() && HtmlMail.cid(it.contentId) in content.inlineIds}.map{file->
                Attachment(file.uri,file.name,file.mime,file.size.coerceIn(0,Int.MAX_VALUE.toLong()).toInt(),content.inlineIds.getValue(HtmlMail.cid(file.contentId)))},
            composer=ComposeCodec.snapshot(this).copy(resourceAliases=content.inlineIds.entries.associate{it.value to it.key}),headers=MessageThread.outgoing(this))
    }
}
