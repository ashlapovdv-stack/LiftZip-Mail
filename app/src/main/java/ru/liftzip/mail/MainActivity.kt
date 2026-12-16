@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package ru.liftzip.mail

import android.Manifest
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.IntentSenderRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.identity.AuthorizationResult
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity: ComponentActivity() {
    private val mailModel by viewModels<MailViewModel>()

    private fun receive(request: Intent) {
        if (SharedDrafts.accepts(request)) {
            requestedMessage.value = null
            // A share is a one-shot editor request. Keep the Activity's launch identity
            // stable across onNewIntent and recreation, without retaining its payload.
            if (intent === request) setIntent(request.cloneFilter())
            mailModel.requestedDraft.value = request
        } else {
            setIntent(request)
            handleNotification(request)
        }
    }
    private val requestedMessage=MutableStateFlow<NotificationOpenRequest?>(null)
    private fun handleNotification(intent: Intent?) {
        requestedMessage.value=NotificationNavigation.destination(intent?.dataString,intent?.getStringExtra(MailNotifications.MESSAGE_EXTRA),
            intent?.getBooleanExtra("mail-open-inbox",false)==true)?.let{NotificationOpenRequest(it, reply=intent?.action==MailNotifications.REPLY)}
    }
    private fun consumeNotification(token: String) {
        if(requestedMessage.value?.token!=token)return
        requestedMessage.update{NotificationNavigation.consume(it,token)}
        intent.data=null
        intent.removeExtra(MailNotifications.MESSAGE_EXTRA)
        intent.removeExtra("mail-open-inbox")
    }
    override fun onStart() {
        (application as MailApplication).logMailVisibility(true)
        super.onStart()
    }
    override fun onStop() {
        val mail = application as MailApplication
        mail.startupFrameProbe.stop(window)
        mail.logMailVisibility(false)
        super.onStop()
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val refreshHz = if (Build.VERSION.SDK_INT >= 30) display?.refreshRate else null
        (application as MailApplication).startupFrameProbe.start(window, refreshHz ?: 60f)
        edgeMailWindow()
        if (!SharedDrafts.accepts(intent) ||
            (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0)
        ) receive(intent)
        setContent {
            val vm = mailModel
            val share by vm.requestedDraft.collectAsStateWithLifecycle()
            val message by requestedMessage.collectAsStateWithLifecycle()
            val style by remember(vm){vm.state.map{it.style}.distinctUntilChanged()}.collectAsStateWithLifecycle(initialValue=MailStyle.STANDARD)
            MailTheme(style=style) { MailApp(vm,notificationRequest=message,onNotificationConsumed=::consumeNotification, share=share, onShared={vm.requestedDraft.compareAndSet(it,null)}) }
        }
    }
}

private val Olive=Color(0xFF4C5D47)
private val Paper=Color(0xFFF8F9F6)

@Composable internal fun MailTheme(style: MailStyle=MailStyle.STANDARD,content: @Composable ()->Unit) {
    val dark=isSystemInDarkTheme() && !style.lightNature
    val colors=if(dark)darkColorScheme(primary=Color(0xFFBDD0B2),secondary=Color(0xFFD5D8B8),secondaryContainer=Color(0xFF354332),onSecondaryContainer=Color(0xFFE2EADB),surface=Color(0xFF171B16),background=Color(0xFF111510))
    else lightColorScheme(primary=Olive,secondary=Color(0xFF69775F),secondaryContainer=Color(0xFFE3E8DC),onSecondaryContainer=Color(0xFF293525),primaryContainer=Color(0xFFE4EBD9),surface=Paper,background=Paper,surfaceContainer=Color(0xFFF0F2EB))
    val palette=style.palette
    val selected=if(style==MailStyle.STANDARD)colors else if(dark)colors.copy(
        primary=if(style==MailStyle.COZY)Color(0xFFD3B8FF)else Color(0xFFA4C8FF),onPrimary=Color(0xFF172338),
        primaryContainer=if(style==MailStyle.COZY)Color(0xFF45315F)else Color(0xFF203F65),onPrimaryContainer=Color(0xFFF0EAFF),
        secondaryContainer=Color(0xFF303B50),onSecondaryContainer=Color(0xFFE2EAFF),surface=Color(0xFF171D29),background=Color(0xFF171D29),surfaceContainer=Color(0xFF242C3A))
    else colors.copy(primary=palette.accent,onPrimary=Color.White,primaryContainer=palette.container,
        onPrimaryContainer=palette.onContainer,secondary=palette.accent,
        secondaryContainer=palette.secondaryContainer,onSecondaryContainer=palette.onSecondaryContainer,
        surface=palette.surface,background=palette.surface,surfaceContainer=palette.card)
    CompositionLocalProvider(LocalMailStyle provides style){MaterialTheme(colorScheme=selected,content=content)}
}

@Composable private fun MailApp(vm: MailViewModel=viewModel(),notificationRequest: NotificationOpenRequest?=null,onNotificationConsumed: (String)->Unit={},
    share: Intent?=null, onShared: (Intent)->Unit={}) {
    val s by vm.state.collectAsStateWithLifecycle()
    val navigationScope=rememberCoroutineScope()
    var historyReturn by rememberSaveable { mutableStateOf("settings") }
    val context=LocalContext.current
    var route by rememberSaveable { mutableStateOf("inbox") }
    var currentAccount by rememberSaveable { mutableStateOf<String?>(null) }
    var folder by rememberSaveable { mutableStateOf(MailFolder.INBOX) }
    var serverPath by rememberSaveable { mutableStateOf<String?>(null) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var openingSummary by remember { mutableStateOf<MailItem?>(null) }
    val editorSession=remember{ComposeEditorSession()}
    val draftCache=remember(context.applicationContext){DraftSessionCache(context.applicationContext)}
    val draftSaver=remember(draftCache){draftSessionSaver(draftCache,editorSession)}
    val draftState=key("compose-session-v1"){rememberSaveable(stateSaver=draftSaver){mutableStateOf<ComposeDraft?>(null)}}
    var draft by draftState
    SideEffect{if(draft==null)draftCache.clear()}
    var preview by rememberSaveable { mutableStateOf<OpenedAttachment?>(null) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    val inboxMemory=rememberSaveable(saver=InboxMemorySaver){mutableMapOf<String,InboxMemory>()}
    val savedScreens=rememberSaveableStateHolder()
    val inboxDrawer=rememberDrawerState(DrawerValue.Closed)
    val snack=remember { SnackbarHostState() }
    val density=LocalDensity.current
    var rootHeight by remember{mutableIntStateOf(0)}
    var noticeAnchor by remember{mutableStateOf<NoticeAnchor?>(null)}
    val safeBottom=WindowInsets.navigationBars.union(WindowInsets.ime).getBottom(density)
    val noticeBottom=with(density){InboxInteractionRules.noticeBottom(rootHeight,route,noticeAnchor,safeBottom,12.dp.roundToPx()).toDp()}
    fun anchor(owner: String,top: Float?) {
        val next=top?.let{NoticeAnchor(owner,it)}
        if(next!=null || noticeAnchor?.owner==owner)noticeAnchor=next
    }
    LifecycleStartEffect(vm){vm.visible(true);onStopOrDispose{vm.visible(false)}}
    val notificationPermission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){vm.notificationEnvironmentChanged()}
    var download by remember { mutableStateOf<Pair<MailItem,Attachment>?>(null) }
    val saveFile=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")){uri->
        val requested=download
        if(uri!=null && requested!=null)vm.download(requested.first,requested.second,uri)
        download=null
    }
    var originalMessage by rememberSaveable(stateSaver=androidx.compose.runtime.saveable.listSaver<MailItem?,String>(
        save={m->if(m==null)emptyList() else listOf(m.id,m.accountId,m.uid.toString(),m.validity.toString(),m.remoteFolder)},
        restore={if(it.isEmpty())null else MailItem(id=it[0],accountId=it[1],uid=it[2].toLong(),validity=it[3].toLong(),remoteFolder=it[4],sender="",senderEmail="",recipients="",subject="",body="",date=0)}
    )) { mutableStateOf<MailItem?>(null) }
    val saveOriginal=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("message/rfc822")){uri->
        val message=originalMessage
        originalMessage=null
        if(uri!=null && message!=null)vm.saveOriginal(message,uri)
    }
    fun goInbox(){route="inbox";selected=null;openingSummary=null}
    fun systemInbox(){folder=MailFolder.INBOX;serverPath=null;preview=null;editing=null;goInbox()}
    fun openExternal(file: OpenedAttachment) {
        runCatching {
            val uri=Uri.parse(file.uri)
            context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,file.mime)
                .apply{clipData=ClipData.newRawUri(file.name,uri)}.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure { vm.notice("Не удалось открыть файл. Установите приложение для просмотра этого формата или сохраните вложение.",error=true) }
    }
    fun openFile(file: OpenedAttachment) {
        if(AttachmentRules.canPreview(file.mime)){preview=file;route="preview"}else openExternal(file)
    }
    fun compose(value: ComposeDraft?=null){
        val senderId=SenderRules.forNewMessage(s.accounts,s.defaultAccountId,currentAccount)
        val a=s.accounts.firstOrNull { it.id==senderId }
        if(a==null){if(s.accounts.isEmpty())route="add" else vm.notice("Включите ящик переключателем в меню.");return}
        draft=value?:ComposeDraft(accountId=a.id);route="compose"
    }
    var shareError by rememberSaveable { mutableStateOf<String?>(null) }
    if (share != null) {
        androidx.compose.ui.window.Dialog(onDismissRequest={},
            properties=DialogProperties(dismissOnBackPress=false, dismissOnClickOutside=false)) {
            Surface(shape=MaterialTheme.shapes.large) {
                Row(Modifier.padding(24.dp), verticalAlignment=Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                    Text("Открываем черновик…", Modifier.padding(start=16.dp))
                }
            }
        }
    }
    shareError?.let { message ->
        AlertDialog(onDismissRequest={shareError=null}, title={Text("Импорт письма")},
            text={Text(message, Modifier.verticalScroll(rememberScrollState()))},
            confirmButton={TextButton(onClick={shareError=null}){Text("Понятно")}})
    }
    LaunchedEffect(share, s.loaded, s.busy) {
        val request = share ?: return@LaunchedEffect
        if (!s.loaded || s.busy) return@LaunchedEffect
        val sender = SenderRules.forNewMessage(s.accounts, s.defaultAccountId, currentAccount)
        if (sender == null) {
            shareError = if (s.accounts.isEmpty()) "Добавьте почтовый ящик и снова поделитесь письмом."
                else "Включите почтовый ящик в меню и снова поделитесь письмом."
            onShared(request)
            return@LaunchedEffect
        }
        try {
            // Complete the current DOM edit and save it under its own ID before switching.
            val previous = draft
            if (route == "compose" && previous != null) {
                val flushed = kotlinx.coroutines.CompletableDeferred<ComposeDraft>()
                editorSession.flush(previous) { flushed.complete(it) }
                if (!vm.preserveDraft(flushed.await())) {
                    shareError = "Не удалось сохранить открытый черновик. Он остался в редакторе. Повторите импорт после сохранения."
                    onShared(request)
                    return@LaunchedEffect
                }
            }
            val result = SharedDrafts(context.applicationContext).read(request, sender)
            compose(result.draft)
            shareError = if (result.errors.isEmpty()) null else
                "Не удалось добавить вложения:\n" + result.errors.joinToString("\n")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            shareError = "Не удалось прочитать данные письма. Повторите действие «Поделиться»."
        }
        onShared(request)
    }
    LaunchedEffect(notificationRequest?.token,s.loaded) {
        val request=notificationRequest
        if(s.loaded && request!=null) {
            if(route=="compose" && !s.busy)draft?.let{vm.preserveDraft(editorSession.snapshot(it))}
            val id=request.destination.messageId
            if(id==null){serverPath=null;currentAccount=null;folder=MailFolder.UNREAD;goInbox()}
            else {
                val message=try{vm.notificationMessage(id)}catch(e: CancellationException){throw e}catch(e: Exception){vm.notice(friendlyError(e),error=true);null}
                currentCoroutineContext().ensureActive()
                selected=id;openingSummary=message
                if(message==null)route="message-missing"
                else {
                    route="reader"
                    vm.notificationOpened(id)
                    if(request.reply) {
                        try {
                            val ready=vm.notificationReply(message)
                            currentCoroutineContext().ensureActive()
                            if(route=="reader" && selected==id)compose(ready)
                        } catch(e: CancellationException){throw e}
                        catch(e: Exception){vm.notice(friendlyError(e),error=true)}
                    }
                }
            }
            onNotificationConsumed(request.token)
        }
    }
    LaunchedEffect(s.notice?.id){s.notice?.let { snack.showSnackbar(NoticeVisuals(it));vm.dismissNotice(it.id) }}
    LaunchedEffect(route,selected,s.loaded){if(s.loaded && route=="reader")selected?.let(vm::openMessage)}
    LaunchedEffect(route,folder,currentAccount,serverPath,s.loaded){
        vm.showUnread(route=="inbox" && serverPath==null && folder==MailFolder.UNREAD,currentAccount)
        if(s.loaded && route=="inbox")vm.showFolders(folder,currentAccount,serverPath)
    }
    RouteBackHandler(route,onPreview={preview=null;route="reader"},onMessage={goInbox()},onCompose={
        val d=draft?.let(editorSession::snapshot)
        if(d!=null && (ComposerHtml.hasContent(d)||d.subject.isNotBlank()||d.to.isNotBlank()||d.attachments.isNotEmpty()||d.forwarding!=null))
            editorSession.flush(d){latest->vm.saveDraft(latest){if(route=="compose" && draft?.id==d.id){draft=null;goInbox()}}}
        else {draft=null;goInbox()}
    },onHome={systemInbox()})
    val openingCachedInbox=s.startupInbox && route=="inbox" && folder==MailFolder.INBOX && currentAccount==null && serverPath==null
    SideEffect {
        (context.applicationContext as MailApplication).startupFrameProbe.markInbox(openingCachedInbox,
            s.loaded && route == "inbox" && s.accounts.isNotEmpty())
    }
    if(route!="inbox" || (!s.loaded && !openingCachedInbox) || s.accounts.isEmpty())SystemBarIcons(forceLightSurface=route=="compose")
    Scaffold(modifier=Modifier.onSizeChanged{rootHeight=it.height},snackbarHost={
        SnackbarHost(snack,Modifier.fillMaxWidth().padding(start=16.dp,end=16.dp,bottom=noticeBottom)){ServiceSnackbar(it)}
    },contentWindowInsets=WindowInsets(0,0,0,0)) { outer->
        Box(Modifier.fillMaxSize().padding(outer)) {
            when {
                !s.loaded && !openingCachedInbox -> Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center){CircularProgressIndicator()}
                route=="add" -> AddAccount(s.busy,onBack={goInbox()},onAdd={a,p->vm.addAccount(a,p){
                    if(route=="add"){currentAccount=a.id;goInbox()}
                    if(Build.VERSION.SDK_INT>=33)notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }})
                route=="edit" -> {
                    val account=s.accounts.find{it.id==editing}
                    if(account==null)LaunchedEffect(Unit){route="settings"}
                    else key(account.id){AddAccount(s.busy,initial=account,onBack={route="settings"},onAdd={a,p->vm.editAccount(a,p){if(route=="edit" && editing==a.id){route="settings";editing=null}}})}
                }
                route=="actions" -> ActionsScreen(s,onBack={goInbox()},onRetry=vm::retryAction,onCancel=vm::cancelAction,onAccounts={route="settings"})
                route=="history" || route=="folder-history" -> HistoryScreen(s,onBack={route=historyReturn},onStart=vm::startArchive,
                    onPause=vm::pauseArchive,onRetry=vm::retryArchive,onMobile=vm::allowMobileArchive)
                route=="settings" -> SettingsScreen(s,onBack={goInbox()},onAdd={route="add"},onEdit={editing=it;route="edit"},onSection={route=it},
                    onHistory={historyReturn="settings";route="history"},onRemove={id->if(currentAccount==id){currentAccount=null;serverPath=null};vm.removeAccount(id)})
                route=="delivery" -> DeliverySettingsScreen(s,onBack={route="settings"},onPoll=vm::setPoll,onFastMail=vm::setFastMail,onPermission={
                    if(Build.VERSION.SDK_INT>=33 && !s.notificationAccess.permission)notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,context.packageName))
                },onDiagnostics={route="diagnostics"})
                route=="storage" -> StorageSettingsScreen(s,onBack={route="settings"},onInspect=vm::storageStatus)
                route=="appearance" -> AppearanceSettingsScreen(s,onBack={route="settings"},onAutoHide=vm::setAutoHidePanels,onStyle=vm::setStyle)
                route=="sender" -> SenderSettingsScreen(s,onBack={route="settings"},onDefault=vm::setDefaultAccount)
                route=="advanced" -> AdvancedSettingsScreen(onBack={route="settings"},onSection={route=it})
                route=="about" -> AboutSettingsScreen(onBack={route="settings"})
                route=="diagnostics" -> Column(Modifier.fillMaxSize()) {
                    if(BuildConfig.DEBUG) {
                        var htmlDiagnosticStatus by remember { mutableStateOf("Сначала воспроизведите рывки в письме, затем вернитесь сюда.") }
                        var zoomDiagnosticsEnabled by remember { mutableStateOf(MailZoomDiagnostics.isEnabled) }
                        Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal=16.dp,vertical=12.dp)) {
                            Text("Диагностика HTML",style=MaterialTheme.typography.titleMedium)
                            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                                Text("Записывать диагностику масштабирования",Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium)
                                Switch(checked=zoomDiagnosticsEnabled,onCheckedChange={enabled->
                                    MailZoomDiagnostics.setEnabled(enabled)
                                    zoomDiagnosticsEnabled=MailZoomDiagnostics.isEnabled
                                })
                            }
                            Text(htmlDiagnosticStatus,style=MaterialTheme.typography.bodySmall)
                            Spacer(Modifier.height(8.dp))
                            Button(onClick={
                                val report=MailZoomDiagnostics.snapshot()
                                val clipboard=context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("Диагностика HTML",report))
                                htmlDiagnosticStatus="Скопировано: ${report.length} символов. Можно вставить в сообщение."
                                android.widget.Toast.makeText(context,"HTML-диагностика скопирована (${report.length} символов)",android.widget.Toast.LENGTH_LONG).show()
                            },modifier=Modifier.fillMaxWidth()) { Text("Скопировать диагностику HTML") }
                            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
                                OutlinedButton(onClick={
                                    val report=MailZoomDiagnostics.snapshot()
                                    val intent=Intent(Intent.ACTION_SEND).apply {
                                        type="text/plain"
                                        putExtra(Intent.EXTRA_SUBJECT,"Диагностика HTML Почта")
                                        putExtra(Intent.EXTRA_TEXT,report)
                                    }
                                    context.startActivity(Intent.createChooser(intent,"Отправить диагностику HTML"))
                                    htmlDiagnosticStatus="Отчёт подготовлен: ${report.length} символов."
                                },modifier=Modifier.weight(1f)) { Text("Отправить") }
                                TextButton(onClick={
                                    MailZoomDiagnostics.clear()
                                    htmlDiagnosticStatus="Журнал очищен. Повторите жест в письме."
                                    android.widget.Toast.makeText(context,"Журнал HTML очищен",android.widget.Toast.LENGTH_SHORT).show()
                                }) { Text("Очистить") }
                            }
                        }
                        HorizontalDivider()
                    }
                    Box(Modifier.weight(1f)) {
                        val backgroundEvents by vm.backgroundEvents.collectAsStateWithLifecycle()
                        DiagnosticsScreen(s,backgroundEvents,onBack={route="settings"},onPermission={
                            if(Build.VERSION.SDK_INT>=33 && !s.notificationAccess.permission)notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            else context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,context.packageName))
                        },onTestNotification=vm::testNotification,onCheck=vm::refresh,onTestBackground=vm::testBackground,onRestore=vm::restoreBackground,onRetryBodies=vm::retryBodies)
                    }
                }
                route=="message-missing" -> MissingMessageScreen(onBack={goInbox()})
                route=="preview" && preview!=null -> AttachmentPreviewScreen(preview!!,onBack={preview=null;route="reader"},onExternal={openExternal(preview!!)})
                route=="compose" && draft!=null -> {
                    val editor=draft!!
                    val stored=s.messages.find{it.id==editor.id}
                    val active=editor.copy(forwarding=s.forwarding[editor.id]?:stored?.forwarding?:editor.forwarding)
                    key(active.id) { ComposeScreen(active,s,editorSession=editorSession,onChange={if(route=="compose" && draft?.id==it.id)draft=it},onBack={value->vm.saveDraft(value){if(route=="compose" && draft?.id==active.id){draft=null;goInbox()}}},
                        onDelete={vm.deleteDraft(active.id){if(route=="compose" && draft?.id==active.id){draft=null;goInbox()}}},onSend={value->vm.send(value){if(route=="compose" && draft?.id==active.id){draft=null;goInbox()}}},
                        onNoticeAnchor={anchor("compose",it)},onDefaultAccount=vm::setDefaultAccount,
                        onRetryForward={vm.retryForward(active.id)},onRemoveForward={vm.removeForwardFile(active.id,it)}) }
                }
                route=="reader" -> {
                    val summary=s.messages.find{it.id==selected}
                    val full=s.opened?.takeIf{it.id==selected}?:openingSummary?.takeIf{it.id==selected}
                    val message=full?.let{if(summary==null)it else it.copy(unread=summary.unread,starred=summary.starred)}?:summary
                    if(message==null)MissingMessageScreen(onBack={goInbox()})
                    else ReaderDrawer(s,currentAccount,serverPath,onAccount={currentAccount=it;serverPath=null;goInbox()},onEnable=vm::setAccountEnabled,
                        onFolder={folder=it;serverPath=null;goInbox()},onServerFolder={currentAccount=it.accountId;folder=MailFolder.INBOX;serverPath=it.path;goInbox()},
                        onQueue={route="actions"},onAdd={route="add"},onSettings={route="settings"}) { ReaderScreen(message,s.accounts.find{it.id==message.accountId},s.busy || message.previewOnly || !message.contentCached,ownAddresses=s.accounts.map{it.email},attachmentBusy=s.attachmentBusy,onBack={goInbox()},onStar={vm.star(message)},
                        onInline={file->vm.inlineImage(message,file)},onThumbnail={file->vm.thumbnailImage(message,file)},onLink={url->HtmlMail.link(url)?.let{safe->runCatching{context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(safe)).addCategory(Intent.CATEGORY_BROWSABLE))}.onFailure{vm.notice("Не удалось открыть ссылку",error=true)}}},
                        onDownload={attachment->
                            if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.Q)vm.download(message,attachment)
                            else{download=message to attachment;saveFile.launch(attachment.name)}
                        },
                        onSaveOriginal={originalMessage=message;saveOriginal.launch(OriginalMessageFile.name(message.subject))},
                        onOpenAttachment={file->vm.openAttachment(message,file){if(route=="reader" && selected==message.id)openFile(it)}},
                        onOpenLocal={file->openFile(OpenedAttachment(file.uri,file.name,AttachmentRules.mime(file.name,file.mime)))},
                        onDelete={
                            vm.deleteMessages(setOf(message.id)){removed->
                                if(message.id in removed && route=="reader" && selected==message.id)goInbox()
                            }
                        },
                        onSpam={vm.spamMessages(setOf(message.id),SpamRules.junk(message)){moved->if(message.id in moved && route=="reader" && selected==message.id)goInbox()}},
                        onReply={vm.reply(message){ready->if(route=="reader" && selected==message.id)compose(ready)else vm.notice("Ответ подготовлен в черновиках")}},
                        loadingError=s.openingError?.takeIf{it.first==message.id}?.second,onRetryLoad={vm.openMessage(message.id)},onForward={
                            val senderId=SenderRules.forNewMessage(s.accounts,s.defaultAccountId,message.accountId)?:message.accountId
                            vm.forward(message,senderId){ready->if(route=="reader" && selected==message.id)compose(ready)else vm.notice("Пересылка подготовлена в черновиках")}
                        }) }
                }
                s.accounts.isEmpty() -> Welcome(onAdd={route="add"})
                else -> {
                    val memoryKey="${currentAccount?:"all"}:${folder.name}:${serverPath.orEmpty()}"
                    val memory=inboxMemory.getOrPut(memoryKey){InboxMemory()}
                    savedScreens.SaveableStateProvider(memoryKey){InboxScreen(s,currentAccount,folder,serverPath,memory,drawerState=inboxDrawer,readLocalInboxPage=vm::localInboxPage,readLocalFolderPage=vm::localFolderPage,readLocalInboxIds=vm::localInboxIds,
                    onHistory={historyReturn="inbox";route="history"},onAccount={currentAccount=it;serverPath=null},onEnable=vm::setAccountEnabled,onFolder={folder=it;serverPath=null},
                    onServerFolder={currentAccount=it.accountId;folder=MailFolder.INBOX;serverPath=it.path},onQueue={route="actions"},onAdd={route="add"},onExit={(context as? ComponentActivity)?.finish()},
                    onNoticeAnchor={anchor("inbox",it)},onSettings={route="settings"},onDelivery={route="delivery"},onRefresh={if(serverPath!=null || folder in setOf(MailFolder.SENT,MailFolder.DRAFTS))vm.refreshFolders(folder,currentAccount,serverPath)else vm.refresh()},onCompose={compose()},onStar=vm::star,onMarkRead=vm::markRead,onDelete=vm::deleteMessages,onSpam=vm::spamMessages,onSearch={vm.search(it,currentAccount,folder.searchScope)},onMoreSearch=vm::moreSearchResults,onRetrySearch=vm::retrySearch,onOpen={m->
                        selected=m.id
                        navigationScope.launch {
                            val row=try { if(s.loaded)vm.messageForOpening(m.id) else m }
                                catch(e: CancellationException){throw e}
                                catch(e: Exception){vm.notice(friendlyError(e),error=true);null}
                            if(route!="inbox" || selected!=m.id)return@launch
                            if(row==null){selected=null;return@launch}
                            openingSummary=row
                            if(FolderRules.draft(row))vm.openDraft(row.id){draftValue->
                                if(route=="inbox" && selected==row.id)compose(draftValue)
                            } else route="reader"
                        }
                    })}
                }
            }
        }
    }
}

@Composable internal fun RouteBackHandler(route: String,onPreview: ()->Unit,onMessage: ()->Unit,onCompose: ()->Unit,onHome: ()->Unit) {
    BackHandler(enabled=route!="inbox") {
        when(route){"preview"->onPreview();"reader","message-missing"->onMessage();"compose"->onCompose();else->onHome()}
    }
}

@Composable private fun Welcome(onAdd: ()->Unit) {
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(28.dp),verticalArrangement=Arrangement.Center) {
        Surface(color=Olive,shape=RoundedCornerShape(24.dp)) { Icon(Icons.Outlined.MailOutline,null,Modifier.padding(22.dp).size(44.dp),tint=Color.White) }
        Spacer(Modifier.height(32.dp))
        Text("Ваша почта.\nВ одном месте.",style=MaterialTheme.typography.headlineLarge,fontWeight=FontWeight.Bold)
        Spacer(Modifier.height(14.dp))
        Text("Рабочие и личные ящики — с отдельными папками, поиском и черновиками.",style=MaterialTheme.typography.bodyLarge,color=MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(32.dp))
        Button(onClick=onAdd,modifier=Modifier.fillMaxWidth().height(54.dp)){Icon(Icons.Outlined.Add,null);Spacer(Modifier.width(8.dp));Text("Подключить почту")}
        Spacer(Modifier.height(28.dp))
        Text("REG.RU  ·  Mail.ru  ·  Яндекс  ·  Gmail\nи другие серверы IMAP / SMTP",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,lineHeight=20.sp)
    }
}

@Composable internal fun ReaderDrawer(s: UiState,accountId: String?,serverPath: String?,onAccount: (String?)->Unit,
    onEnable: (String,Boolean)->Unit,onFolder: (MailFolder)->Unit,onServerFolder: (ServerFolder)->Unit,
    onQueue: ()->Unit,onAdd: ()->Unit,onSettings: ()->Unit,drawerState: DrawerState?=null,content: @Composable ()->Unit) {
    val localDrawer=rememberDrawerState(DrawerValue.Closed)
    val drawer=drawerState?:localDrawer
    val scope=rememberCoroutineScope()
    val density=LocalDensity.current
    val edgeStart=with(density){16.dp.toPx()};val edgeEnd=with(density){32.dp.toPx()}
    ModalNavigationDrawer(drawerState=drawer,gesturesEnabled=drawer.currentValue==DrawerValue.Open || drawer.targetValue==DrawerValue.Open,drawerContent={
        MailDrawerContent(s,accountId,serverPath,drawer,onAccount,onEnable,onFolder,onServerFolder,onQueue,onAdd,onSettings)
    }) {
        Box(Modifier.fillMaxSize().pointerInput(drawer,edgeStart,edgeEnd) {
            awaitEachGesture {
                val down=awaitFirstDown(requireUnconsumed=false,pass=PointerEventPass.Initial)
                val eligible=drawer.currentValue==DrawerValue.Closed && down.position.x in edgeStart..edgeEnd
                var decided=!eligible
                do {
                    val event=awaitPointerEvent(PointerEventPass.Initial)
                    if(event.changes.count{it.pressed}>1)decided=true
                    val pointer=event.changes.firstOrNull{it.id==down.id}
                    if(!decided && pointer!=null) {
                        val delta=pointer.position-down.position
                        if(kotlin.math.abs(delta.y)>viewConfiguration.touchSlop)decided=true
                        else if(delta.x>viewConfiguration.touchSlop && delta.x>kotlin.math.abs(delta.y)*1.5f) {
                            decided=true;pointer.consume();scope.launch{drawer.open()}
                        } else if(delta.x < -viewConfiguration.touchSlop)decided=true
                    }
                }while(event.changes.any{it.pressed})
            }
        }) {
            content()
            BackHandler(enabled=drawer.currentValue!=DrawerValue.Closed || drawer.targetValue!=DrawerValue.Closed){scope.launch{drawer.close()}}
        }
    }
}

@Composable private fun MailDrawerContent(s: UiState,accountId: String?,serverPath: String?,drawer: DrawerState,
    onAccount: (String?)->Unit,onEnable: (String,Boolean)->Unit,onFolder: (MailFolder)->Unit,onServerFolder: (ServerFolder)->Unit,
    onQueue: ()->Unit,onAdd: ()->Unit,onSettings: ()->Unit) {
    val scope=rememberCoroutineScope()
    val current=s.accounts.find{it.id==accountId}
        ModalDrawerSheet {
            LazyColumn {
            item { Column(Modifier.padding(24.dp)){Text("Почта",style=MaterialTheme.typography.headlineMedium,fontWeight=FontWeight.Bold);Text("Ваши почтовые ящики",style=MaterialTheme.typography.bodySmall)} }
            item { NavigationDrawerItem(label={Text("Все ящики")},selected=accountId==null,icon={Icon(Icons.Outlined.AllInbox,null)},modifier=Modifier.padding(horizontal=12.dp),onClick={scope.launch{drawer.close();onAccount(null)}}) }
            items(s.accounts,key={it.id}){a->Row(Modifier.fillMaxWidth().padding(end=12.dp),verticalAlignment=Alignment.CenterVertically) {
                NavigationDrawerItem(label={Column{Text(a.name,maxLines=1,overflow=TextOverflow.Ellipsis);Text(a.email,maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.labelSmall);if(!a.enabled)Text("Синхронизация выключена",style=MaterialTheme.typography.labelSmall)}},selected=a.id==accountId,
                    icon={AccountMark(a)},modifier=Modifier.testTag("drawer-account:${a.id}").weight(1f).padding(start=12.dp,end=4.dp),onClick={if(a.id==accountId)scope.launch{drawer.close()}else onAccount(a.id)})
                val unread=s.history[a.id]?.unread?:UnreadCounts.cached(s.messages,a.id)
                val color=accountColor(a)
                Surface(shape=RoundedCornerShape(10.dp),color=color.background,
                    modifier=Modifier.padding(end=8.dp).semantics{contentDescription="${a.name}: непрочитанных $unread"}) {
                    Text(unread.toString(),Modifier.padding(horizontal=8.dp,vertical=4.dp),fontWeight=if(unread>0)FontWeight.Bold else FontWeight.Normal,
                        style=MaterialTheme.typography.labelMedium,color=color.foreground)
                }
                Switch(checked=a.enabled,onCheckedChange={onEnable(a.id,it)},enabled=!s.startupInbox,modifier=Modifier.semantics{contentDescription="Синхронизация ящика ${a.name}"})
            }}
            item { HorizontalDivider(Modifier.padding(horizontal=24.dp,vertical=12.dp)) }
            if(current!=null) {
                item { Text("Папки на сервере",Modifier.padding(horizontal=24.dp,vertical=8.dp),style=MaterialTheme.typography.labelLarge) }
                items(s.folders.filter{it.accountId==current.id},key={"folder:"+it.path}){f->
                    NavigationDrawerItem(label={Text(f.title,maxLines=1,overflow=TextOverflow.Ellipsis)},selected=serverPath==f.path,
                        icon={Icon(serverFolderIcon(f.role),null)},badge={f.unread?.takeIf{it>0}?.let{Text(it.toString())}},modifier=Modifier.padding(horizontal=12.dp),
                        onClick={scope.launch{drawer.close();if(f.role==FolderRole.INBOX){onAccount(f.accountId);onFolder(MailFolder.INBOX)}else onServerFolder(f)}})
                }
            }
            item { NavigationDrawerItem(label={Text("Исходящие и синхронизация")},selected=false,icon={Icon(Icons.Outlined.Outbox,null)},
                badge={s.actions.size.takeIf{it>0}?.let{Text(it.toString())}},modifier=Modifier.padding(horizontal=12.dp),onClick={scope.launch{drawer.close();onQueue()}}) }
            item {
            TextButton(onClick={scope.launch{drawer.close();onAdd()}},modifier=Modifier.padding(12.dp)){Icon(Icons.Outlined.Add,null);Spacer(Modifier.width(12.dp));Text("Добавить ящик")}

            TextButton(onClick={scope.launch{drawer.close();onSettings()}},modifier=Modifier.padding(12.dp)){Icon(Icons.Outlined.Settings,null);Spacer(Modifier.width(12.dp));Text("Настройки")}
            Text("Почта · ${BuildConfig.VERSION_NAME}",Modifier.padding(24.dp),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            }
        }
}

@Composable internal fun InboxScreen(s: UiState,accountId: String?,folder: MailFolder,serverPath: String?,memory: InboxMemory,onAccount: (String?)->Unit,onEnable: (String,Boolean)->Unit,onFolder: (MailFolder)->Unit,
    onServerFolder: (ServerFolder)->Unit,onQueue: ()->Unit,
    onAdd: ()->Unit,onExit: ()->Unit,onNoticeAnchor: (Float?)->Unit,onSettings: ()->Unit,onDelivery: ()->Unit,onRefresh: ()->Unit,onCompose: ()->Unit,onStar: (MailItem)->Unit,
    onMarkRead: (Set<String>,Boolean,(Set<String>)->Unit)->Unit,onDelete: (Set<String>,(Set<String>)->Unit)->Unit,onSearch: (String)->Unit,onOpen: (MailItem)->Unit,
    onSpam: (Set<String>,Boolean,(Set<String>)->Unit)->Unit={_,_,_->},drawerState: DrawerState?=null,
    readLocalInboxPage: (suspend (String?,LocalInboxCursor?,Int)->LocalInboxPage)?=null,
    onMoreSearch: () -> Unit = {}, onRetrySearch: () -> Unit = {},
    readLocalFolderPage: (suspend (String?,FolderRole?,String?,LocalInboxCursor?,Int)->LocalInboxPage)?=null,
    readLocalInboxIds: (suspend (String?)->Set<String>?)?=null,onHistory: (() -> Unit)?=null) {
    val style=LocalMailStyle.current
    val navigationAccent=if(isSystemInDarkTheme())MaterialTheme.colorScheme.primary else style.navAccent
    val contactPhotos=rememberContactPhotos()
    val localDrawer=rememberDrawerState(DrawerValue.Closed)
    val drawer=drawerState?:localDrawer
    val scope=rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var checked by remember { mutableStateOf(arrayListOf<String>()) }
    var bulkInboxIds by remember(accountId,folder,serverPath,query) { mutableStateOf(emptySet<String>()) }
    var exitRequested by rememberSaveable { mutableStateOf(false) }
    var deleting by remember{mutableStateOf<Set<String>?>(null)}
    val controlsProgress=memory.controlsProgress
    val bottomVisible=memory.bottomVisible
    val focus=LocalFocusManager.current
    val keyboard=LocalSoftwareKeyboardController.current
    val density=LocalDensity.current
    val safeTop=WindowInsets.safeDrawing.getTop(density)
    val safeBottom=with(density){WindowInsets.safeDrawing.getBottom(density).toDp()}
    var fabTop by remember{mutableStateOf<Float?>(null)}
    var navigationTop by remember{mutableStateOf<Float?>(null)}
    val anchorCallback by rememberUpdatedState(onNoticeAnchor)
    DisposableEffect(Unit){onDispose{anchorCallback(null)}}
    val viewedFolders=s.folders.filter{(accountId==null || it.accountId==accountId) && if(serverPath!=null)it.path==serverPath else when(folder){MailFolder.SENT->it.role==FolderRole.SENT;MailFolder.DRAFTS->it.role==FolderRole.DRAFTS;else->false}}
    val refreshing=s.refreshing || s.unreadRefreshing || viewedFolders.any{it.syncing}
    val pullState=rememberPullToRefreshState()
    var pullAccepted by remember{mutableStateOf(false)}
    var pullGestureArmed by remember{mutableStateOf(false)}
    val latestRefreshing by rememberUpdatedState(refreshing)
    ObservePullRefresh(pullState,refreshing,onRefreshing={pullGestureArmed=false},onRest={pullAccepted=false;pullGestureArmed=false})
    val chrome=remember(memory){InboxChromeController(controlsProgress.floatValue)}
    fun showPanels(){
        chrome.show()
        controlsProgress.floatValue=1f
        bottomVisible.value=true
    }

    LaunchedEffect(query,accountId,folder.searchScope,s.startupInbox){if(!s.startupInbox)onSearch(query)}
    var usingStartupRows by remember{mutableStateOf(s.startupInbox)}
    val visibleState=remember(accountId,folder,serverPath,query){
        mutableStateOf(if(s.startupInbox)InboxRows(s.messages) else if(query.isBlank())memory.rows else null)
    }
    var pinFirstId by remember(accountId,folder,serverPath,query){mutableStateOf<String?>(null)}
    val inboxView=folder==MailFolder.INBOX && serverPath==null
    val archiveRole=when(folder){MailFolder.SENT->FolderRole.SENT;MailFolder.DRAFTS->FolderRole.DRAFTS;else->null}
    val usesLocalPages=query.isBlank() && (if(inboxView) readLocalInboxPage!=null else readLocalFolderPage!=null && (serverPath!=null || archiveRole!=null))
    LaunchedEffect(s.startupInbox,s.messages,s.accounts,s.actions,s.archive.revision.takeIf{usesLocalPages},accountId,folder,query,s.searchIds,s.serverSearchIds,s.searchQuery,s.searchAccountId,s.searchScope,serverPath) {
        fun publish(updated: InboxRows) {
            val atTop=!memory.list.isScrollInProgress && memory.list.firstVisibleItemIndex==0 && memory.list.firstVisibleItemScrollOffset==0
            val first=updated.ids.firstOrNull()
            val pinNewFirst=atTop && memory.restore==null && first!=null && visibleState.value?.ids?.firstOrNull()!=first
            visibleState.value=updated
            usingStartupRows=false
            pinFirstId=first.takeIf{pinNewFirst}
            if(query.isBlank())memory.rows=updated
        }
        if(s.startupInbox) {
            usingStartupRows=true
            visibleState.value=InboxRows(s.messages)
            return@LaunchedEffect
        }
        if(usesLocalPages) {
            suspend fun readPage(after: LocalInboxCursor?,limit: Int)=if(inboxView)
                requireNotNull(readLocalInboxPage)(accountId,after,limit)
            else requireNotNull(readLocalFolderPage)(accountId,archiveRole,serverPath,after,limit)
            try {
                // Retain the loaded window on refresh or when returning to a lower row.
                val limit=maxOf(LOCAL_INBOX_PAGE_SIZE,memory.rows?.items?.size?:0,
                    (memory.restore?.index?:0)+LOCAL_INBOX_PAGE_SIZE)
                val anchor=memory.restore?.takeUnless{it.atTop}?.id ?: memory.list.let{list->
                    if(list.firstVisibleItemIndex!=0 || list.firstVisibleItemScrollOffset!=0)
                        visibleState.value?.ids?.getOrNull(list.firstVisibleItemIndex) else null
                }
                var page=readPage(null,limit)
                val window=page.items.toMutableList()
                if(anchor!=null && s.messages.any{it.id==anchor && !it.pendingDelete}) {
                    while(window.none{it.id==anchor}) {
                        val cursor=page.next?:break
                        page=readPage(cursor,LOCAL_INBOX_PAGE_SIZE)
                        window+=page.items
                    }
                }
                publish(InboxRows(window))
                if(page.next!=null)snapshotFlow {
                    val count=visibleState.value?.items?.size?:0
                    val last=memory.list.layoutInfo.visibleItemsInfo.lastOrNull()?.index?:-1
                    count.takeIf{it>0 && last>=it-8}
                }.collect { nearEnd->
                    val cursor=page.next
                    if(nearEnd!=null && cursor!=null) {
                        page=readPage(cursor,LOCAL_INBOX_PAGE_SIZE)
                        val existing=visibleState.value?.items.orEmpty()
                        val priorIds=visibleState.value?.byId.orEmpty()
                        publish(InboxRows(existing+page.items.filterNot{it.id in priorIds}))
                    }
                }
                return@LaunchedEffect
            }catch(e: CancellationException){throw e}
            catch(_: android.database.SQLException){
                // The current session already has a complete snapshot for synchronization.
                // Keep the list accessible if the paged query fails.
            }
        }
        val updated=withContext(kotlinx.coroutines.Dispatchers.Default) {
            val active=SyncRules.activeMessages(s.messages,s.accounts,accountId)
            val items = when {
                query.isNotBlank() && (s.searchQuery != query || s.searchAccountId != accountId || s.searchScope != folder.searchScope) -> emptyList()
                query.isNotBlank() -> MailRules.searchResults(active, accountId, folder.searchScope) { it.id in s.searchIds || it.id in s.serverSearchIds }
                serverPath == null -> MailRules.filter(active, accountId, folder, "")
                else -> FolderRules.deduplicate(active.filter { it.remoteFolder == serverPath }, preferDraft = true)
            }
            InboxRows(items)
        }
        publish(updated)
    }
    val rows=visibleState.value
    val visible=rows?.items.orEmpty()
    val visibleIds=rows?.ids.orEmpty()
    val visibleUnread=rows?.unread?:0
    val visibleById=rows?.byId.orEmpty()
    // Bulk selection includes all saved inbox messages, even past the loaded UI pages.
    val hasSelectionOutsidePage=usesLocalPages && inboxView && checked.any{it !in visibleById}
    val selectionById=remember(rows,s.messages.takeIf{hasSelectionOutsidePage},s.accounts,accountId){
        if(hasSelectionOutsidePage)visibleById + SyncRules.activeMessages(s.messages,s.accounts,accountId)
            .filter{it.localFolder=="inbox"}.associateBy{it.id}
        else visibleById
    }
    val selected=remember(checked,selectionById,bulkInboxIds){checked.filterTo(mutableSetOf()){it in selectionById || it in bulkInboxIds}}
    val selectionMode=selected.isNotEmpty()
    val chromeFraction=remember(controlsProgress){ {controlsProgress.floatValue} }
    val panelMetrics=remember(memory){mutableStateOf<InboxPanelMetrics?>(null)}
    val nearEnd=remember(memory){derivedStateOf{val info=memory.list.layoutInfo;info.totalItemsCount==0 || (info.visibleItemsInfo.lastOrNull()?.index?:0)>=info.totalItemsCount-3}}
    val nearEndValue=remember(nearEnd){{nearEnd.value}}
    var scrollableContent by remember(memory){mutableStateOf<Boolean?>(null)}
    val historyFooter=inboxView && !s.startupInbox && query.isBlank() && onHistory!=null
    val searchPending = query.isNotBlank() && (s.searchQuery != query || s.searchAccountId != accountId || s.searchScope != folder.searchScope || s.searching || s.serverSearching)
    val itemKeys=remember(visibleIds,historyFooter){buildSet<Any>{if(visibleIds.isEmpty())add("empty")else addAll(visibleIds);if(historyFooter)add("history-footer")}}
    if(visibleState.value!=null)ObserveInboxScrollability(memory.list,itemKeys,visibleIds to LocalDensity.current.fontScale,panelMetrics){scrollable->
        scrollableContent=scrollable
        if(!scrollable)showPanels()
    }
    val forceControls by rememberUpdatedState(!s.autoHidePanels || scrollableContent==false)
    LaunchedEffect(selectionMode){snapshotFlow{if(bottomVisible.value)listOfNotNull(navigationTop,fabTop.takeUnless{selectionMode}).minOrNull()else null}.distinctUntilChanged().collect{anchorCallback(it)}}
    val scrollControls=remember(memory,chrome,focus,keyboard,density){InboxScrollConnection(chrome,controlsProgress,bottomVisible,
        forced={forceControls},canPull={!memory.list.canScrollBackward},refreshing={latestRefreshing},
        onHide={focus.clearFocus();keyboard?.hide()},onPull={pullGestureArmed=true},listState=memory.list,fallbackRowHeight=with(density){96.dp.toPx()})}
    // Selecting rows must not reveal hidden panels and move the list underneath the finger.
    LaunchedEffect(drawer.currentValue,s.autoHidePanels){if(!s.autoHidePanels || drawer.currentValue==DrawerValue.Open)showPanels()}

    val current=s.accounts.find{it.id==accountId}
    fun toggle(id: String){checked=ArrayList(if(id in selected)selected-id else selected+id)}
    fun mark(unread: Boolean){onMarkRead(selected,unread){updated->checked=ArrayList(checked.filter{it !in updated})}}
    fun spam(toInbox: Boolean){onSpam(selected,toInbox){updated->checked=ArrayList(checked.filter{it !in updated})}}
    fun selectAll(){
        if(usesLocalPages && inboxView && readLocalInboxIds!=null) {
            val before=checked
            scope.launch {
                val ids=readLocalInboxIds(accountId) ?: return@launch
                if(checked===before) {bulkInboxIds=ids;checked=ArrayList(ids)}
            }
        } else {
            val ids=if(usesLocalPages && inboxView)SyncRules.activeMessages(s.messages,s.accounts,accountId)
                .filter{it.localFolder=="inbox"}.map{it.id} else visibleIds
            checked=ArrayList(ids)
        }
    }
    val selectedRows=remember(selectionById,selected){selected.mapNotNull(selectionById::get)}
    val canSpam=selected.isNotEmpty() && selectedRows.all{SpamRules.eligible(it,false)}
    val canRestore=selectedRows.isNotEmpty() && selectedRows.size==selected.size && selectedRows.all{SpamRules.eligible(it,true)}
    val selectionActions=buildList {
        add(SelectionAction("Выбрать все загруженные",SelectionIcons.selectAll,::selectAll))
        add(SelectionAction("Отметить прочитанными",SelectionIcons.read){mark(false)})
        add(SelectionAction("Отметить непрочитанными",SelectionIcons.unread){mark(true)})
        if(canSpam)add(SelectionAction("В спам",SelectionIcons.spam){spam(false)})
        if(canRestore)add(SelectionAction("Не спам · во Входящие",Icons.Outlined.MoveToInbox){spam(true)})
    }
    deleting?.let{ids->
        val rows=s.messages.filter{it.id in ids}
        AlertDialog(onDismissRequest={deleting=null},title={Text("Удалить выбранные письма?")},text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("Выбрано писем: ${rows.size}")
            if(rows.any(TrashRules::remote))Text("Письма будут перемещены в Корзину на сервере после подключения к сети.")
            if(rows.any(TrashRules::local))Text("Черновики будут удалены; удаление серверной копии выполнится при подключении к сети.")
        }},confirmButton={TextButton(onClick={deleting=null;onDelete(ids){removed->checked=ArrayList(checked.filter{it !in removed})}},enabled=rows.isNotEmpty() && !s.busy){Text("Удалить")}},dismissButton={TextButton(onClick={deleting=null}){Text("Отмена")}})
    }
    LaunchedEffect(selectionById,bulkInboxIds){checked=ArrayList(checked.filter{it in selectionById || it in bulkInboxIds})}
    LaunchedEffect(memory,visibleIds.firstOrNull(),usingStartupRows) {
        if(!usingStartupRows && visibleIds.isNotEmpty()) {
            val restore=memory.restore
            if(restore!=null){memory.list.scrollToItem(restore.indexIn(visibleIds),if(restore.atTop)0 else restore.offset);memory.pinned=restore.atTop;memory.restore=null}
            else if(pinFirstId==visibleIds.firstOrNull() && !memory.list.isScrollInProgress)memory.list.requestScrollToItem(0)
            pinFirstId=null
            memory.firstId=visibleIds.firstOrNull()
        }
    }
    LaunchedEffect(memory) {
        snapshotFlow{Triple(memory.list.firstVisibleItemIndex,memory.list.firstVisibleItemScrollOffset,memory.list.isScrollInProgress)}.collect{(index,offset,moving)->
            if(moving)memory.pinned=index==0 && offset==0
        }
    }
    val artworkStatus by remember(style,drawer,controlsProgress,panelMetrics,safeTop){derivedStateOf{
        style!=MailStyle.STANDARD && drawer.currentValue==DrawerValue.Closed && drawer.targetValue==DrawerValue.Closed &&
            (panelMetrics.value?.headerHeight?:0)*controlsProgress.floatValue>=safeTop
    }}
    SystemBarIcons(decorativeStatus=artworkStatus)
    InboxCanvas(style) {
    ModalNavigationDrawer(drawerState=drawer,drawerContent={
        MailDrawerContent(s,accountId,serverPath,drawer,onAccount,onEnable,onFolder,onServerFolder,onQueue,onAdd,onSettings)
    }) {
        BackHandler {
            when {
                drawer.currentValue!=DrawerValue.Closed || drawer.targetValue!=DrawerValue.Closed -> scope.launch{drawer.close()}
                selectionMode -> checked=arrayListOf()
                folder!=MailFolder.INBOX || serverPath!=null || query.isNotBlank() -> {query="";focus.clearFocus();keyboard?.hide();onFolder(MailFolder.INBOX)}
                else -> exitRequested=true
            }
        }
        if(exitRequested)AlertDialog(onDismissRequest=onExit,properties=DialogProperties(dismissOnClickOutside=false),
            title={Text("Выйти из Почты?")},text={Text("Нажмите «Выйти» или кнопку Android «Назад» ещё раз. Фоновая проверка почты продолжится по настройкам.")},
            confirmButton={TextButton(onClick=onExit){Text("Выйти")}},dismissButton={TextButton(onClick={exitRequested=false}){Text("Остаться")}})
        InboxViewport(fraction=chromeFraction,bottomVisible=bottomVisible,onHeaderMeasured=chrome::measureHeader,onPanelsMeasured={panelMetrics.value=it},endInset=safeBottom,nearEnd=nearEndValue,
            modifier=Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),header={
            Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)).testTag("inbox-header")) {
                if(selectionMode)Spacer(Modifier.height(if(style==MailStyle.STANDARD)64.dp else DecorativeHeaderHeight))
                else if(style!=MailStyle.STANDARD)DecorativeHeader(viewedFolders.firstOrNull()?.takeIf{serverPath!=null}?.title?:folder.label,
                    current?.let{it.name+if(!it.enabled)" · выключен"else ""}?:"Все ящики",{scope.launch{drawer.open()}})
                else TopAppBar(windowInsets=WindowInsets(0,0,0,0),title={Column{Text(viewedFolders.firstOrNull()?.takeIf{serverPath!=null}?.title?:folder.label,fontWeight=FontWeight.Bold);Text((current?.name?:"Все ящики")+if(current?.enabled==false)" · выключен" else "",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)}},
                    navigationIcon={IconButton(onClick={scope.launch{drawer.open()}}){Icon(Icons.Outlined.Menu,"Выбрать ящик")}})
                Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        // Preserve the header's measured space when the compact
                        // selection strip occupies part of the filter controls.
                        val covered=selectionMode && !selectionActionsFitInline(maxWidth,selectionActions.size,density.fontScale,selected.size)
                        val visibility=if(covered)Modifier.alpha(0f).clearAndSetSemantics{} else Modifier
                        Column(Modifier.fillMaxWidth().then(visibility)) {
                            Box(Modifier.fillMaxWidth().height(2.dp)) {
                                if(s.busy || refreshing || searchPending)LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp).semantics{contentDescription="Обновление почты"})
                            }
                            if(!s.notificationAccess.canPost)TextButton(onClick=onDelivery,enabled=!covered,modifier=Modifier.fillMaxWidth()){Icon(Icons.Outlined.NotificationsOff,null);Spacer(Modifier.width(8.dp));Text("Уведомления выключены · настроить")}
                            InboxSearchField(query,{query=it},enabled=!s.startupInbox && !covered)
                            if(s.notificationAccess.backgroundRestricted || s.notificationAccess.dataRestricted || s.notificationAccess.standbyRestricted || s.poll.backgroundMinutes==0)
                                TextButton(onClick=onDelivery,enabled=!covered,modifier=Modifier.fillMaxWidth()){Text("Фоновая проверка ограничена · настроить")}
                        }
                    }
                Row(Modifier.fillMaxWidth().padding(horizontal=22.dp,vertical=2.dp),verticalAlignment=Alignment.CenterVertically) {
                    val scopeLabel = if (folder.searchScope == MailFolder.INBOX) "Все папки" else folder.label
                    val description = when {
                        query.isBlank() -> "${visible.size} писем · $visibleUnread непрочитанных"
                        searchPending -> "$scopeLabel · Идёт поиск…"
                        s.searchIssue != null -> s.searchIssue
                        else -> "$scopeLabel · Найдено: ${visible.size}"
                    }
                    Text(description, modifier=Modifier.weight(1f), style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    if (query.isNotBlank() && !searchPending && s.searchIssue != null)
                        TextButton(onClick=onRetrySearch) { Text("Повторить") }
                }
                }
            }
        },bottom={
            val composeButtonSize=56.dp
            Column(Modifier.fillMaxWidth().testTag("inbox-bottom")) {
                // Keep the action slot when selection hides its button; reducing the
                // list's end padding would move rows at the bottom of the mailbox.
                Box(Modifier.fillMaxWidth().padding(end=16.dp,bottom=16.dp).height(composeButtonSize),contentAlignment=Alignment.CenterEnd) {
                    if(!selectionMode) {
                        FloatingActionButton(onClick=onCompose,shape=CircleShape,
                            containerColor=if(style==MailStyle.STANDARD)MaterialTheme.colorScheme.primaryContainer else style.accent,
                            contentColor=if(style==MailStyle.STANDARD)MaterialTheme.colorScheme.onPrimaryContainer else Color.White,modifier=Modifier.size(composeButtonSize).semantics{contentDescription="Написать письмо"}.onGloballyPositioned{fabTop=it.boundsInRoot().top}) {Icon(Icons.Outlined.Edit,null)}
                    }
                }
                Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))) {
                Box(if(style==MailStyle.STANDARD)Modifier else Modifier.padding(horizontal=8.dp)) {
                    NavigationBar(windowInsets=WindowInsets(0,0,0,0),containerColor=MaterialTheme.colorScheme.surfaceContainer,
                        modifier=Modifier.height(64.dp).then(if(style==MailStyle.STANDARD)Modifier else Modifier.clip(RoundedCornerShape(26.dp))).onGloballyPositioned{navigationTop=it.boundsInRoot().top}) {
                        MailFolder.entries.forEach{f->NavigationBarItem(colors=if(style==MailStyle.STANDARD)NavigationBarItemDefaults.colors()else NavigationBarItemDefaults.colors(
                            selectedIconColor=navigationAccent,selectedTextColor=navigationAccent,indicatorColor=navigationAccent.copy(alpha=0.08f)),selected=serverPath==null && f==folder,onClick={onFolder(f)},modifier=Modifier.semantics{contentDescription=f.label},icon={Icon(folderIcon(f),null,Modifier.size(22.dp))},label={Text(f.navigationLabel,fontSize=10.sp,maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis)},alwaysShowLabel=true)}
                    }
                }
                }
            }
        },overlay={
            if(selectionMode)Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)).testTag("inbox-selection-actions")) {
                SelectionToolbar(style,selected.size,!s.busy,selectionActions,onClear={checked=arrayListOf()},onDelete={deleting=selected.toSet()})
            }

            val showTop by remember(memory){derivedStateOf {
                val state=memory.list;val info=state.layoutInfo
                val row=info.visibleItemsInfo.firstOrNull()?.size?:1
                state.firstVisibleItemIndex.toLong()*row+state.firstVisibleItemScrollOffset>info.viewportSize.height
            }}
            Box(Modifier.fillMaxSize().padding(end=16.dp,bottom=safeBottom+148.dp),contentAlignment=Alignment.BottomEnd) {
                AnimatedVisibility(visible=showTop && !selectionMode,enter=fadeIn(animationSpec=tween(180)),exit=fadeOut(animationSpec=tween(180))) {
                    SmallFloatingActionButton(onClick={scope.launch {
                        showPanels()
                        if(memory.list.firstVisibleItemIndex>8)memory.list.scrollToItem(8)
                        memory.list.animateScrollToItem(0)
                    }},shape=CircleShape,modifier=Modifier.size(48.dp).semantics{contentDescription="Вернуться к началу списка"}) {Icon(Icons.Outlined.ArrowUpward,null)}
                }
            }
        },list={bottomPadding->
                PullToRefreshBox(isRefreshing=refreshing,state=pullState,onRefresh={if(!s.startupInbox && !refreshing){pullAccepted=true;pullGestureArmed=false;onRefresh()}},
                    indicator={PullRefreshHint(pullState.distanceFraction,refreshing,pullAccepted,pullGestureArmed,Modifier.align(Alignment.TopCenter))},modifier=Modifier.fillMaxSize()) {
                    LazyColumn(Modifier.fillMaxSize().testTag("inbox-list").mailNestedScroll(scrollControls,scrollControls.drag),state=memory.list,contentPadding=bottomPadding) {
                        if(visible.isEmpty())item(key="empty") {Box(Modifier.fillMaxWidth().padding(vertical=30.dp),contentAlignment=Alignment.Center) {
                            Column(horizontalAlignment=Alignment.CenterHorizontally,modifier=Modifier.padding(24.dp)) {
                                if(visibleState.value==null || searchPending){CircularProgressIndicator();Text(if(query.isNotBlank())"Ищем письма…" else "Загружаем список…",Modifier.padding(top=12.dp));return@Column}
                                Icon(folderIcon(folder),null,Modifier.size(48.dp),tint=MaterialTheme.colorScheme.outline)
                                Spacer(Modifier.height(16.dp));Text(if(query.isNotBlank() && s.searchIssue!=null)"В доступных письмах совпадений нет" else if(query.isNotBlank())"Ничего не найдено" else if(folder==MailFolder.UNREAD)"Нет непрочитанных писем" else "Здесь пока нет писем",style=MaterialTheme.typography.titleMedium)
                                Text(if(query.isNotBlank())"Попробуйте другое слово" else "Потяните список вниз для проверки почты",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }}
                        itemsIndexed(visible,key={_,m->m.id}) { index,m->
                            MailRow(m,s.accounts.find{it.id==m.accountId},onOpen={if(selectionMode)toggle(m.id)else {memory.rememberPosition();onOpen(m)}},
                                onSelect=({toggle(m.id)}).takeUnless{s.startupInbox},selectionMode=selectionMode,checked=m.id in selected,
                                onStar={onStar(m)},busy=s.busy || s.startupInbox,contactPhotos=contactPhotos,
                                last=index==visible.lastIndex,folderLabel=if(query.isBlank())null else FolderRules.searchLabel(m,s.folders))
                        }
                        if(query.isNotBlank() && !searchPending && (s.moreSearchResults || s.moreArchiveResults))item(key="more-search") {
                            TextButton(onClick=onMoreSearch,modifier=Modifier.fillMaxWidth()){Text("Показать ещё")}
                        }
                        if(historyFooter)item(key="history-footer") {
                            TextButton(onClick=requireNotNull(onHistory),modifier=Modifier.fillMaxWidth()) { Text("Загрузка истории") }
                        }
                    }
                }
        })
    }
    }
}

@Composable private fun InboxSearchField(query: String, onChange: (String) -> Unit, enabled: Boolean) {
    val interaction = remember { MutableInteractionSource() }
    val colors = MaterialTheme.colorScheme
    val standard = LocalMailStyle.current == MailStyle.STANDARD
    val textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp)
    BasicTextField(
        value = query, onValueChange = onChange, enabled = enabled, singleLine = true,
        interactionSource = interaction, cursorBrush = SolidColor(colors.primary),
        textStyle = textStyle.copy(color = colors.onSurface),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp).heightIn(min = 48.dp)
    ) { input ->
        OutlinedTextFieldDefaults.DecorationBox(
            value = query, innerTextField = input, enabled = enabled, singleLine = true,
            visualTransformation = VisualTransformation.None, interactionSource = interaction,
            placeholder = { Text("Поиск писем", style = textStyle) },
            leadingIcon = { Icon(Icons.Outlined.Search, null, Modifier.size(21.dp)) },
            trailingIcon = if (query.isEmpty()) null else ({
                IconButton(onClick = { onChange("") }, enabled = enabled) { Icon(Icons.Outlined.Close, "Очистить поиск") }
            }),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            container = {
                OutlinedTextFieldDefaults.Container(
                    enabled = enabled, isError = false, interactionSource = interaction,
                    shape = RoundedCornerShape(if (standard) 16.dp else 24.dp),
                    colors = if (standard) OutlinedTextFieldDefaults.colors() else OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = colors.surfaceContainer, unfocusedContainerColor = colors.surfaceContainer,
                        focusedBorderColor = Color.Transparent, unfocusedBorderColor = Color.Transparent)
                )
            }
        )
    }
}

private fun serverFolderIcon(role: FolderRole)=when(role){FolderRole.INBOX->Icons.Outlined.Inbox;FolderRole.SENT->Icons.AutoMirrored.Outlined.Send;FolderRole.DRAFTS->Icons.Outlined.Drafts;FolderRole.TRASH->Icons.Outlined.DeleteOutline;FolderRole.JUNK->Icons.Outlined.Report;FolderRole.ARCHIVE->Icons.Outlined.Archive;else->Icons.Outlined.Folder}

private fun folderIcon(folder: MailFolder)=when(folder){MailFolder.INBOX->Icons.Outlined.Inbox;MailFolder.UNREAD->Icons.Outlined.MarkEmailUnread;MailFolder.STARRED->Icons.Outlined.StarOutline;MailFolder.SENT->Icons.AutoMirrored.Outlined.Send;MailFolder.DRAFTS->Icons.Outlined.Drafts}
@Composable fun AccountMark(account: MailAccount) {
    val color=accountColor(account)
    Surface(color=color.background,shape=CircleShape,modifier=Modifier.size(34.dp)) {
        Box(contentAlignment=Alignment.Center){Text(account.provider.mark,fontWeight=FontWeight.Bold,color=color.foreground)}
    }
}
private fun displayDate(time: Long)=SimpleDateFormat(if(System.currentTimeMillis()-time<24*3600000L)"HH:mm" else "d MMM",Locale("ru")).format(Date(time))

@Composable internal fun MailRow(
    m: MailItem, account: MailAccount?, onOpen: ()->Unit, onSelect: (() -> Unit)?,
    selectionMode: Boolean, checked: Boolean, onStar: ()->Unit, busy: Boolean,
    contactPhotos: ContactPhotoCache?, last: Boolean=false, folderLabel: String?=null
) {
    val colors=MaterialTheme.colorScheme
    val listBackground=inboxListColor()
    val background=if(checked)colors.primaryContainer else listBackground
    val ink=if(checked)colors.onPrimaryContainer else colors.onSurface
    val secondaryInk=lerp(if(checked)colors.onPrimaryContainer else colors.onSurfaceVariant,background,0.18f)
    val statusBlue=if(background.luminance()>0.45f)Color(0xFF1565C0) else Color(0xFF90CAFF)
    val mailboxColor=accountColor(account)
    val date=remember(m.date,System.currentTimeMillis()/60_000L){displayDate(m.date)}
    val sender=remember(m.sender,m.senderEmail) {
        HeaderText.displayName(m.sender).trim().ifBlank{m.senderEmail.ifBlank{"Неизвестный отправитель"}}
    }
    val snippet=remember(m.body){MailContent.snippet(m.body)}
    val messageWeight=if(m.unread)FontWeight.SemiBold else FontWeight.Normal

    Column(Modifier.fillMaxWidth().background(background).testTag("mail-row:${m.id}")
        .combinedClickable(onClick=onOpen,onLongClick=onSelect,onLongClickLabel="Выделить письмо")
        .semantics{stateDescription=if(m.unread)"Не прочитано" else "Прочитано";selected=checked}) {
        Row(Modifier.fillMaxWidth().padding(horizontal=10.dp,vertical=13.dp),
            verticalAlignment=Alignment.CenterVertically) {
            Column(Modifier.width(64.dp),horizontalAlignment=Alignment.CenterHorizontally,
                verticalArrangement=Arrangement.spacedBy(4.dp)) {
                Box(Modifier.size(48.dp),contentAlignment=Alignment.Center) {
                    if(selectionMode)MessageSelector(checked,sender){onSelect?.invoke()}
                    else SenderAvatar(sender,m.senderEmail,background,contactPhotos)
                }
                if(account!=null)Text(account.name,Modifier.testTag("mail-row-account")
                    .widthIn(max=64.dp).background(mailboxColor.background,RoundedCornerShape(7.dp))
                    .padding(horizontal=6.dp,vertical=1.dp),maxLines=1,overflow=TextOverflow.Ellipsis,
                    fontSize=10.sp,lineHeight=14.sp,fontWeight=FontWeight.Medium,color=mailboxColor.foreground)
            }
            Column(Modifier.weight(1f).padding(start=6.dp)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    // Reserve the same gutter for every sender so read-state changes never shift the text.
                    Box(Modifier.width(12.dp),contentAlignment=Alignment.CenterStart) {
                        if(m.unread)Box(Modifier.size(8.dp).background(colors.primary,CircleShape).testTag("unread-message-dot"))
                    }
                    Text(sender,Modifier.weight(1f).testTag("mail-row-sender"),maxLines=1,overflow=TextOverflow.Ellipsis,
                        fontWeight=messageWeight,fontSize=16.sp,lineHeight=20.sp,color=ink)
                    if (folderLabel != null) Text(folderLabel, Modifier.widthIn(max=100.dp).padding(start=4.dp),
                        maxLines=1,overflow=TextOverflow.Ellipsis,fontSize=11.sp,color=secondaryInk)
                    if(m.answered) {
                        Spacer(Modifier.width(5.dp))
                        Icon(Icons.AutoMirrored.Outlined.Reply,"Ответили",Modifier.size(20.dp),tint=statusBlue)
                    }
                    if(m.forwarded) {
                        Spacer(Modifier.width(5.dp))
                        Icon(Icons.AutoMirrored.Outlined.Forward,"Переслали",Modifier.size(20.dp),tint=statusBlue)
                    }
                    Text(date,Modifier.padding(start=7.dp),fontSize=12.sp,lineHeight=16.sp,color=secondaryInk,maxLines=1)
                }
                Text(m.subject.ifBlank{"Без темы"},Modifier.fillMaxWidth().padding(start=12.dp).testTag("mail-row-subject"),
                    maxLines=1,overflow=TextOverflow.Ellipsis,fontWeight=messageWeight,fontSize=16.sp,lineHeight=21.sp,color=ink)
                Row(Modifier.fillMaxWidth().padding(start=12.dp),verticalAlignment=Alignment.CenterVertically) {
                    Text(if(MailContent.hasListPreview(m))snippet else "Текст загрузится при открытии",
                        Modifier.weight(1f).testTag("mail-row-preview"),maxLines=1,overflow=TextOverflow.Ellipsis,
                        fontSize=13.sp,lineHeight=17.sp,color=secondaryInk)
                    if(m.attachments.isNotEmpty()||m.outgoing.isNotEmpty()) {
                        Spacer(Modifier.width(5.dp))
                        Icon(Icons.Outlined.AttachFile,"Есть вложения",Modifier.size(14.dp),tint=secondaryInk)
                    }
                    // Keep the action slot while selecting so preview width and row height remain stable.
                    Box(Modifier.size(32.dp),contentAlignment=Alignment.Center) {
                        if(!selectionMode)IconButton(onClick=onStar,enabled=!busy,modifier=Modifier.fillMaxSize()) {
                            Icon(if(m.starred)Icons.Outlined.Star else Icons.Outlined.StarOutline,
                                if(m.starred)"Убрать из избранного" else "В избранное",Modifier.size(21.dp),
                                tint=if(m.starred)colors.primary else colors.outline)
                        }
                    }
                }
                if(m.delivery=="uncertain")Text("Результат отправки неизвестен",Modifier.padding(start=12.dp),
                    color=colors.error,style=MaterialTheme.typography.labelSmall)
            }
        }
        HorizontalDivider(Modifier.padding(start=92.dp,end=10.dp),
            color=if(last)Color.Transparent else lerp(colors.outlineVariant,listBackground,0.55f))
    }
}

@Composable internal fun ReaderScreen(m: MailItem,account: MailAccount?,busy: Boolean,ownAddresses: List<String>,attachmentBusy: Set<String>,onBack: ()->Unit,onStar: ()->Unit,onInline: suspend (Attachment)->OpenedAttachment,onLink: (String)->Unit,onDownload: (Attachment)->Unit,onOpenAttachment: (Attachment)->Unit,onOpenLocal: (OutgoingFile)->Unit,onReply: ()->Unit,onForward: ()->Unit,onSpam: (() -> Unit)?=null,onThumbnail: (suspend (Attachment)->OpenedAttachment)?=null,loadingError: String?=null,onRetryLoad: ()->Unit={},onSaveOriginal: (() -> Unit)?=null,onDelete: (() -> Unit)?=null) {
    val theme=MaterialTheme.colorScheme
    val style=LocalMailStyle.current
    val accent=if(isSystemInDarkTheme())if(style==MailStyle.STANDARD)Olive else style.accent else theme.primary
    val readerColors=theme.copy(primary=accent,onPrimary=Color.White,surface=Color.White,background=Color.White,
        onSurface=Color(0xFF191919),onBackground=Color(0xFF191919),onSurfaceVariant=Color(0xFF4A4A4A),
        surfaceContainer=Color(0xFFF8F8F8),surfaceContainerHigh=Color(0xFFEFEFEF))
    MaterialTheme(colorScheme=readerColors) {
    val content by rememberReaderContent(m)
    // Observe the async result in the screen composition, before passing it to Scaffold subcomposition.
    val currentContent=content
    val identity="${m.accountId}:${m.id}:${m.validity}"
    var contentPresented by remember(identity){mutableStateOf(false)}
    val showLoading=rememberReaderProgress(identity,loadingError==null && (!contentPresented || busy))
    SideEffect{if(MailZoomDiagnostics.isEnabled)android.util.Log.i("MailReaderReady","reader state parsed=${currentContent!=null} preview=${m.previewOnly} cached=${m.contentCached}")}
    val outer=rememberScrollState()
    val scroll=remember(outer,m.id){ReaderScroll(outer)}
    var messageMenu by remember(m.id){mutableStateOf(false)}
    var confirmDelete by rememberSaveable(m.id){mutableStateOf(false)}
    val canDelete=onDelete!=null && !m.pendingDelete && !FolderRules.trash(m) && TrashRules.movesToTrash(m)
    if(confirmDelete && canDelete)AlertDialog(
        onDismissRequest={confirmDelete=false},
        title={Text("Удалить письмо?")},
        text={Text("Письмо будет перемещено в Корзину на сервере после подключения к сети.")},
        confirmButton={
            TextButton(onClick={confirmDelete=false;onDelete?.invoke()},enabled=!busy){Text("Удалить")}
        },
        dismissButton={TextButton(onClick={confirmDelete=false}){Text("Отмена")}}
    )
    var actionsExpanded by rememberSaveable(m.id){mutableStateOf(false)}
    var subjectExpanded by rememberSaveable(m.id){mutableStateOf(false)}
    var detailsExpanded by rememberSaveable(m.id){mutableStateOf(false)}
    val externalImageState=rememberSaveable(m.id){mutableStateOf(false)}
    var hasExternalImages by remember(m.id){mutableStateOf(false)}
    var originalHtmlScale by rememberSaveable(m.id){mutableStateOf(false)}
    var expandedHistoryBounds by remember(m.id){mutableStateOf<androidx.compose.ui.geometry.Rect?>(null)}
    var htmlZoomed by remember(m.id){mutableStateOf(false)}
    var historyExpanded by remember(m.id,currentContent?.message?.body,currentContent?.message?.htmlBody){mutableStateOf(false)}
    val rendererFailed=remember(m.id,currentContent?.message?.contentVersion){mutableStateOf(false)}
    var readerOrigin by remember(m.id){mutableStateOf(Offset.Zero)}
    var pinchActive by remember(m.id){mutableStateOf(false)}
    val readerContext=LocalContext.current
    val readerScope=rememberCoroutineScope()
    val copyNotice = remember(identity) { SnackbarHostState() }
    val updatePinch: (Boolean)->Unit={active->
        // Synchronous ownership transfer: no later scale/layout callback can move the
        // WebView while the native two-pointer stream is active.
        scroll.pinchActive=active
        pinchActive=active
        MailZoomDiagnostics.record {"composePinch active=$active outer=${outer.value}"}
        if(active)readerScope.launch(start=CoroutineStart.UNDISPATCHED){
            // Cancels an already running outer fling instead of merely disabling future drags.
            outer.scroll(MutatePriority.UserInput){}
        }
    }
    // The toolbar is an overlay: hiding it never changes the native reading viewport.
    val toolbar: @Composable () -> Unit = {Box(Modifier.fillMaxWidth().onSizeChanged{scroll.toolbar.height=it.height}.readerChrome(scroll.toolbar.zoomProgress,if(scroll.zoomProgress>0f)scroll.chromeOffset else scroll.toolbar.hiddenPixels).testTag("reader-toolbar").onGloballyPositioned{MailZoomDiagnostics.record {"topBar hidden=${scroll.toolbar.hiddenPixels} pinch=$pinchActive top=${it.positionInWindow().y} height=${it.size.height}"}}) {TopAppBar(windowInsets=WindowInsets(0,0,0,0),colors=TopAppBarDefaults.topAppBarColors(containerColor=Color.White,scrolledContainerColor=Color.White),title={Text(account?.name?:"Письмо",style=MaterialTheme.typography.titleSmall)},navigationIcon={IconButton(onClick=onBack){Icon(Icons.AutoMirrored.Outlined.ArrowBack,"Назад")}},actions={
        IconButton(onClick=onStar,enabled=!busy){Icon(if(m.starred)Icons.Outlined.Star else Icons.Outlined.StarOutline,"Избранное")}
        if(canDelete)IconButton(onClick={confirmDelete=true},enabled=!busy){Icon(Icons.Outlined.DeleteOutline,"Удалить письмо")}
        if(onSaveOriginal!=null || (onSpam!=null && SpamRules.eligible(m,SpamRules.junk(m))))Box {
            IconButton(onClick={messageMenu=true},enabled=!busy){Icon(Icons.Outlined.MoreVert,"Действия с письмом")}
            DropdownMenu(expanded=messageMenu,onDismissRequest={messageMenu=false}) {
                if(onSaveOriginal!=null)DropdownMenuItem(
                    text={Text("Сохранить оригинал (.eml)")},leadingIcon={Icon(Icons.Outlined.SaveAlt,null)},
                    enabled=m.uid>0 && m.validity>0 && m.remoteFolder.isNotBlank(),
                    onClick={messageMenu=false;onSaveOriginal()})
                if(onSpam!=null && SpamRules.eligible(m,SpamRules.junk(m)))DropdownMenuItem(text={Text(if(SpamRules.junk(m))"Не спам · во Входящие" else "В спам")},leadingIcon={Icon(if(SpamRules.junk(m))Icons.Outlined.MoveToInbox else Icons.Outlined.Report,null)},
                    onClick={messageMenu=false;onSpam()})
            }
        }
    })}}
    val messageHeader: @Composable () -> Unit = {
            // Measured overlay content; its space is represented inside the HTML document.
            Spacer(Modifier.height(with(LocalDensity.current){scroll.toolbar.height.toDp()}))
            Column(Modifier.fillMaxWidth().padding(horizontal=16.dp)) {
            Text(HeaderText.decode(m.subject),style=MaterialTheme.typography.titleMedium,fontSize=18.sp,fontWeight=FontWeight.SemiBold,maxLines=if(subjectExpanded)Int.MAX_VALUE else 2,overflow=TextOverflow.Ellipsis,modifier=Modifier.fillMaxWidth().combinedClickable(onClick={subjectExpanded=!subjectExpanded},onLongClick={
                val clipboard=readerContext.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Тема письма",HeaderText.decode(m.subject)))
                android.widget.Toast.makeText(readerContext,"Тема скопирована",android.widget.Toast.LENGTH_SHORT).show()
            },onLongClickLabel="Скопировать тему").padding(top=8.dp,bottom=12.dp))
            Row(verticalAlignment=Alignment.CenterVertically) {
                if(account!=null)AccountMark(account)
                Column(Modifier.padding(start=12.dp).weight(1f)) {Text(HeaderText.displayName(m.sender),fontWeight=FontWeight.SemiBold,maxLines=1,overflow=TextOverflow.Ellipsis);Text(m.senderEmail,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)}
                Text(displayDate(m.date),style=MaterialTheme.typography.labelSmall)
                IconButton(onClick={detailsExpanded=!detailsExpanded}){Icon(if(detailsExpanded)Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,if(detailsExpanded)"Свернуть сведения" else "Показать сведения")}
            }
            if(detailsExpanded)Column(Modifier.fillMaxWidth().padding(start=12.dp,top=8.dp,bottom=8.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                Text("От: ${HeaderText.displayName(m.sender)} <${m.senderEmail}>",style=MaterialTheme.typography.bodySmall)
                if(m.recipients.isNotBlank())Text("Кому: ${HeaderText.recipients(m.recipients)}",style=MaterialTheme.typography.bodySmall)
                if(m.cc.isNotBlank())Text("Копия: ${HeaderText.recipients(m.cc)}",style=MaterialTheme.typography.bodySmall)
                Text("Дата: ${SimpleDateFormat("dd.MM.yyyy HH:mm",Locale.getDefault()).format(Date(m.date))}",style=MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.height(10.dp))
            if(m.localFolder=="sent")InfoCard("Письмо принято SMTP-сервером. Копия ожидает сохранения в серверной папке «Отправленные».")
            val received=currentContent?.let{it.history.visibleAttachments(it.message.attachments)}
                ?:m.attachments.filter{it.explicitAttachment || !it.mime.startsWith("image/",true) || it.contentId.isBlank()}
            val local=m.outgoing.filter{it.contentId.isBlank()}.map{file->Attachment(file.uri,file.name,file.mime,file.size.coerceIn(0,Int.MAX_VALUE.toLong()).toInt())}
            if(received.isNotEmpty() || local.isNotEmpty()) {
                Text("Вложения",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant,modifier=Modifier.padding(bottom=6.dp))
                if(received.isNotEmpty())key(m.id){AttachmentThumbnails(received,!busy,onThumbnail,onOpenAttachment,onDownload,
                    busyPaths=received.filter{"${m.id}|${it.path}" in attachmentBusy}.map{it.path}.toSet())}
                if(local.isNotEmpty()) {
                    key(m.id,"local"){AttachmentThumbnails(local,!busy,{file->OpenedAttachment(file.path,file.name,AttachmentRules.mime(file.name,file.mime))},
                        onOpen={file->m.outgoing.firstOrNull{it.uri==file.path}?.let(onOpenLocal)})}
                }
            }
            HorizontalDivider(Modifier.padding(vertical=10.dp))
            }
    }
    BackHandler(enabled=actionsExpanded){actionsExpanded=false}
    Scaffold(containerColor=Color.White,snackbarHost={
        // Scaffold anchors the notice above the reader actions. Leave space for the clipboard preview.
        key(identity) {
            SnackbarHost(copyNotice, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 32.dp)) { notice ->
                Row(Modifier.background(Color(0xFF243247), RoundedCornerShape(22.dp))
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Outlined.CheckCircle, null, Modifier.size(20.dp), tint = Color(0xFF99D3FF))
                    Text(notice.visuals.message, color = Color.White, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    },floatingActionButton={
        Row(verticalAlignment=Alignment.Bottom,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        if((currentContent?.message?:m).htmlBody.isNotBlank() && !rendererFailed.value)SmallFloatingActionButton(
            onClick={originalHtmlScale=!originalHtmlScale},shape=CircleShape,containerColor=readerColors.primary,contentColor=Color.White,
            modifier=Modifier.semantics{contentDescription=if(originalHtmlScale)"Подогнать HTML по ширине"else "Оригинальный масштаб HTML";stateDescription=if(originalHtmlScale)"100%"else "По ширине"}) {
            Icon(if(originalHtmlScale)Icons.Outlined.FitScreen else Icons.Outlined.AspectRatio,null)
        }
        if(htmlZoomed)SmallFloatingActionButton(onClick={scroll.view?.resetZoom()},shape=CircleShape,containerColor=readerColors.primary,contentColor=Color.White,modifier=Modifier.semantics{contentDescription="Вернуть исходный масштаб"}) {Icon(Icons.Outlined.ZoomOutMap,null)}
        Column(horizontalAlignment=Alignment.End,verticalArrangement=Arrangement.spacedBy(12.dp)) {
        if(hasExternalImages && !rendererFailed.value)SmallFloatingActionButton(
            onClick={externalImageState.value=!externalImageState.value},shape=CircleShape,containerColor=readerColors.primary,contentColor=Color.White) {
            Icon(if(externalImageState.value)Icons.Outlined.HideImage else Icons.Outlined.Image,
                if(externalImageState.value)"Скрыть внешние изображения"else "Показать изображения")
        }
        ReaderActions(expanded=actionsExpanded,canReply=!FolderRules.sent(m),enabled=!busy,
            onExpand={actionsExpanded=true},onReply={actionsExpanded=false;onReply()},onForward={actionsExpanded=false;onForward()})
        }
        }
    }) { padding->
        Box(Modifier.padding(padding).fillMaxSize().clipToBounds().onGloballyPositioned{readerOrigin=it.positionInWindow();MailZoomDiagnostics.record {"readerContainer top=${readerOrigin.y} height=${it.size.height}"}}.pointerInput(scroll) {
            awaitEachGesture {
                val down=awaitFirstDown(requireUnconsumed=false,pass=PointerEventPass.Initial)
                val outsideContent=down.position.y+readerOrigin.y !in scroll.contentTop..scroll.contentBottom
                val overHistory=expandedHistoryBounds?.contains(down.position+readerOrigin)==true
                val view=scroll.view?.takeIf{it.interactionEnabled && !overHistory}
                var pinch=false
                try {
                    do {
                        val event=awaitPointerEvent(PointerEventPass.Initial)
                        // The original DOWN decides ownership, including gestures over Compose
                        // history/header controls and below a short document's logical extent.
                        if(view!=null && (pinch || outsideContent || !view.ownsTouchStream) && event.changes.count{it.pressed}>=2) {
                            if(!pinch) {
                                MailZoomDiagnostics.start()
                                view.setExternalPinchActive(true)
                                updatePinch(true)
                            }
                            pinch=true
                            val factor=event.calculateZoom()
                            MailZoomDiagnostics.record {"outsidePinch factor=$factor pointers=${event.changes.size}"}
                            if(factor.isFinite() && factor>0f && factor!=1f)view.zoomBy(factor.coerceIn(0.8f,1.25f))
                        }
                        if(pinch)event.changes.forEach{it.consume()}
                    }while(event.changes.any{it.pressed})
                }finally {
                    if(pinch) {
                        view?.setExternalPinchActive(false)
                        updatePinch(false)
                        MailZoomDiagnostics.finish()
                    }
                }
            }
        }) {
        Column(Modifier.fillMaxSize().testTag("reader-viewport").onGloballyPositioned{scroll.viewportTop=it.positionInWindow().y.toInt();scroll.viewportHeight=it.size.height;MailZoomDiagnostics.record {"scrollViewport top=${scroll.viewportTop} height=${scroll.viewportHeight} outer=${outer.value} pinch=$pinchActive"}}
            .mailNestedScroll(scroll.connection,scroll.drag).verticalScroll(outer,enabled=!pinchActive)) {
            val prepared=currentContent
            if(prepared==null) {
                messageHeader()
                if(loadingError!=null)Column(Modifier.padding(16.dp)) {
                    Text("Не удалось загрузить письмо: $loadingError",color=MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick=onRetryLoad){Text("Повторить")}
                }
            }
            else if(scroll.toolbar.height<=0) {
                // Native document insets depend on the measured toolbar. Starting
                // before it is known would reload a warm document with a second inset.
                messageHeader()
            }
            else {
                val source=prepared.message
                val parsed=prepared.conversation
                val history=prepared.history
                // All source formats share one native scale and document order.
                val unifiedHistory=parsed.messages.isNotEmpty()
                val unifiedHtml=remember(source.htmlBody,history,parsed,historyExpanded) {
                    if(unifiedHistory) UnifiedReaderDocument.assemble(
                        if(source.htmlBody.isNotBlank())history.currentHtml else HtmlMail.plain(parsed.current),
                        QuoteDisplay.nested(history.quotedHtml,parsed.messages).ifBlank { "<blockquote style=\"margin:0;padding-left:12px;border-left:2px solid #a58ac7\">"+HtmlMail.plain(parsed.quotedBody.orEmpty())+"</blockquote>" },
                        historyExpanded,history.messageCount(parsed)
                    ) else source.htmlBody
                }
                val readingSource=remember(source,unifiedHtml){if(unifiedHistory)source.copy(htmlBody=unifiedHtml)else source}
                val readingHistory=remember(unifiedHtml,history){if(unifiedHistory)HtmlMail.noHistory(unifiedHtml)else history}
                val readerLink: (String)->Unit={url->
                    if(unifiedHistory && url==UnifiedReaderDocument.TOGGLE_URL) {
                        val change={
                            if(historyExpanded)scroll.toolbar.onHistoryCollapsed()
                            historyExpanded=!historyExpanded
                        }
                        scroll.view?.retainFrameForHistoryChange(change)?:change()
                    } else onLink(url)
                }
                MailHtmlBody(readingSource,parsed.current.ifBlank{"В письме нет доступного текстового содержимого."},readingHistory,onInline,readerLink,scroll,zoomed=htmlZoomed,header=messageHeader,onZoomChanged={progress->
                    // One zoom progress drives every chrome overlay, never the native viewport.
                    scroll.zoomProgress=progress
                    val zoomed=kotlin.math.abs(scroll.nativeScaleRatio-1f)>0.03f
                    htmlZoomed=zoomed
                },onPinchChanged=updatePinch,rendererFailed=rendererFailed,originalScale=originalHtmlScale,onContentReady={contentPresented=true},externalImageState=externalImageState,onImageAvailability={hasExternalImages=it},showImageControl=false,
                    onLinkCopied = {
                        copyNotice.currentSnackbarData?.dismiss()
                        readerScope.launch { copyNotice.showSnackbar("Ссылка скопирована") }
                    })
            }
            Spacer(Modifier.height(100.dp))
        }
        toolbar()
        if(showLoading)CircularProgressIndicator(Modifier.align(Alignment.Center).size(24.dp)
            .testTag("reader-opening-progress").semantics{contentDescription="Загрузка письма"},strokeWidth=2.dp)
        val showHorizontal by remember(scroll){derivedStateOf{scroll.horizontal.let{it.range>it.extent && it.extent>0}}}
        if(htmlZoomed && showHorizontal)Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(start=4.dp,end=80.dp,bottom=4.dp).height(4.dp).testTag("reader-horizontal-scrollbar").drawBehind {
            val horizontal=scroll.horizontal
            val track=size.width
            val bar=(track*horizontal.extent.toFloat()/horizontal.range).coerceIn(16.dp.toPx(),track)
            val start=((track-bar)*horizontal.offset.toFloat()/(horizontal.range-horizontal.extent).coerceAtLeast(1)).coerceIn(0f,track-bar)
            drawRoundRect(Color.Gray.copy(alpha=0.65f),topLeft=Offset(start,0f),size=androidx.compose.ui.geometry.Size(bar,size.height),cornerRadius=androidx.compose.ui.geometry.CornerRadius(size.height/2))
        })
        if(actionsExpanded)Box(Modifier.matchParentSize().background(Color.White.copy(alpha=0.78f)).clickable{actionsExpanded=false}.semantics{contentDescription="Закрыть действия"})
        }
    }
    }
}

@Composable internal fun ReaderActions(expanded: Boolean,canReply: Boolean,enabled: Boolean,onExpand: ()->Unit,onReply: ()->Unit,onForward: ()->Unit) {
    val color=MaterialTheme.colorScheme.primary
    Column(horizontalAlignment=Alignment.End,verticalArrangement=Arrangement.spacedBy(12.dp)) {
        if(expanded && canReply)Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            Surface(shape=RoundedCornerShape(16.dp),color=Color.White,shadowElevation=2.dp,modifier=Modifier.clickable(enabled=enabled,onClick=onForward)){Text("Переслать",Modifier.padding(horizontal=12.dp,vertical=7.dp))}
            SmallFloatingActionButton(onClick={if(enabled)onForward()},shape=CircleShape,containerColor=color,contentColor=Color.White,modifier=Modifier.semantics{contentDescription="Переслать письмо"}) {Icon(Icons.AutoMirrored.Outlined.Forward,null)}
        }
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            if(expanded)Surface(shape=RoundedCornerShape(16.dp),color=Color.White,shadowElevation=2.dp,modifier=Modifier.clickable(enabled=enabled){if(canReply)onReply()else onForward()}){Text(if(canReply)"Ответить" else "Переслать",Modifier.padding(horizontal=12.dp,vertical=7.dp))}
            FloatingActionButton(onClick={if(enabled){if(!expanded)onExpand()else if(canReply)onReply()else onForward()}},shape=CircleShape,containerColor=color,contentColor=Color.White,
                modifier=Modifier.semantics{contentDescription=if(!expanded)"Ответить или переслать" else if(canReply)"Ответить на письмо" else "Переслать письмо"}) {
                Icon(if(canReply)Icons.AutoMirrored.Outlined.Reply else Icons.AutoMirrored.Outlined.Forward,null)
            }
        }
    }
}

@Composable internal fun RecipientSummary(id: String,value: String,ownAddress: String?=null) {
    val recipients=remember(value){HeaderText.recipientList(value)}
    val preferred=remember(recipients,ownAddress){HeaderText.preferredRecipientIndex(recipients,ownAddress)}
    var expanded by rememberSaveable(id){mutableStateOf(false)}
    val collapsible=recipients.size>1
    Column(Modifier.padding(top=12.dp,bottom=18.dp)) {
        Row(Modifier.fillMaxWidth().then(if(collapsible)Modifier.clickable{expanded=!expanded}else Modifier),verticalAlignment=Alignment.CenterVertically) {
            val summary="Кому: ${recipients.getOrNull(preferred).orEmpty()}"
            Text(summary,Modifier.weight(1f),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=if(expanded || !collapsible)Int.MAX_VALUE else 1,overflow=TextOverflow.Ellipsis)
            if(collapsible)Icon(if(expanded)Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,if(expanded)"Свернуть получателей" else "Показать всех получателей",Modifier.size(24.dp),tint=MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if(expanded)recipients.forEachIndexed{index,recipient->if(index!=preferred)Text(recipient,Modifier.padding(top=4.dp),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)}
    }
}

@Composable private fun InfoCard(text: String) {
    Surface(color=MaterialTheme.colorScheme.primaryContainer.copy(alpha=0.6f),shape=RoundedCornerShape(12.dp),modifier=Modifier.fillMaxWidth().padding(vertical=8.dp)) {
        Text(text,Modifier.padding(14.dp),style=MaterialTheme.typography.bodySmall,lineHeight=19.sp)
    }
}

@Composable private fun AddAccount(busy: Boolean,initial: MailAccount?=null,onBack: ()->Unit,onAdd: (MailAccount,String)->Unit) {
    val context=LocalContext.current
    val newId=rememberSaveable{java.util.UUID.randomUUID().toString()}
    var authKind by rememberSaveable{mutableStateOf(initial?.authKind?:AuthKind.PASSWORD)}
    var googleBusy by rememberSaveable{mutableStateOf(false)}
    val formBusy=busy || googleBusy
    var provider by rememberSaveable { mutableStateOf(initial?.provider?:Provider.REG) }
    var name by rememberSaveable { mutableStateOf(initial?.name.orEmpty()) };var email by rememberSaveable { mutableStateOf(initial?.email.orEmpty()) };var user by rememberSaveable { mutableStateOf(initial?.username.orEmpty()) }
    var senderName by rememberSaveable { mutableStateOf(initial?.senderName?:"Дмитрий") }
    var password by remember { mutableStateOf("") };var showPassword by remember { mutableStateOf(false) }
    var imap by rememberSaveable { mutableStateOf(initial?.imapHost?:provider.imap) };var smtp by rememberSaveable { mutableStateOf(initial?.smtpHost?:provider.smtp) }
    var imapPort by rememberSaveable { mutableStateOf((initial?.imapPort?:993).toString()) };var smtpPort by rememberSaveable { mutableStateOf((initial?.smtpPort?:465).toString()) }
    var imapTls by rememberSaveable { mutableStateOf(initial?.imapStartTls?:false) };var smtpTls by rememberSaveable { mutableStateOf(initial?.smtpStartTls?:false) }
    var advanced by rememberSaveable { mutableStateOf(initial!=null) };var error by remember { mutableStateOf<String?>(null) }
    fun account()=MailAccount(id=initial?.id?:newId,name=name.trim(),email=email.trim(),username=user.ifBlank{email}.trim(),provider=provider,imapHost=imap,imapPort=imapPort.toIntOrNull()?:0,imapStartTls=imapTls,smtpHost=smtp,smtpPort=smtpPort.toIntOrNull()?:0,smtpStartTls=smtpTls,senderName=senderName.trim().ifBlank{name},authKind=authKind)
    fun googleReady(result: AuthorizationResult) {
        googleBusy=false
        if(result.accessToken.isNullOrBlank() || result.grantedScopes.none{it==GoogleMailAuth.SCOPE})error="Google не разрешил доступ к почте. Повторите подключение."
        else onAdd(account(),GoogleMailAuth.MARKER)
    }
    val googleResult=rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()){result->
        googleBusy=false
        if(result.resultCode!=android.app.Activity.RESULT_OK || result.data==null)error="Подключение Google отменено."
        else runCatching{Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(result.data!!)}
            .onSuccess{googleReady(it)}.onFailure{error=GoogleMailAuth.problem(it)}
    }
    Scaffold(topBar={TopAppBar(title={Text(if(initial==null)"Добавить ящик" else "Настройки ящика")},navigationIcon={IconButton(onClick=onBack,enabled=!formBusy){Icon(Icons.AutoMirrored.Outlined.ArrowBack,"Назад")}})}) { padding->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).imePadding().padding(22.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text("Выберите почтовый сервис",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.SemiBold)
            FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {Provider.entries.forEach { p->FilterChip(selected=p==provider,onClick={provider=p;authKind=if(p==Provider.GMAIL)AuthKind.GOOGLE else AuthKind.PASSWORD;imap=p.imap;smtp=p.smtp;imapPort="993";smtpPort="465";imapTls=false;smtpTls=false;advanced=p==Provider.CUSTOM},label={Text(p.label)},enabled=!formBusy)} }
            OutlinedTextField(name,{name=it},label={Text("Название ящика")},placeholder={Text("Например, Рабочая почта")},singleLine=true,modifier=Modifier.fillMaxWidth(),enabled=!formBusy)
            OutlinedTextField(senderName,{senderName=it},label={Text("Имя отправителя")},singleLine=true,modifier=Modifier.fillMaxWidth(),enabled=!formBusy)
            OutlinedTextField(email,{email=it.trim()},label={Text("Адрес почты")},singleLine=true,readOnly=initial!=null,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Email),modifier=Modifier.fillMaxWidth(),enabled=!formBusy)
            if(initial!=null)Text("Для другого адреса добавьте отдельный ящик.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            if(provider==Provider.GMAIL)FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                FilterChip(selected=authKind==AuthKind.GOOGLE,onClick={authKind=AuthKind.GOOGLE;imap="imap.gmail.com";smtp="smtp.gmail.com";user=email;imapPort="993";smtpPort="465";imapTls=false;smtpTls=false},label={Text("Через Google")},enabled=!formBusy)
                FilterChip(selected=authKind==AuthKind.PASSWORD,onClick={authKind=AuthKind.PASSWORD},label={Text("Пароль приложения")},enabled=!formBusy)
            }
            val appPassword=provider in listOf(Provider.MAIL,Provider.YANDEX,Provider.GMAIL)
            if(authKind==AuthKind.PASSWORD) {
            OutlinedTextField(password,{password=it},label={Text(if(initial!=null)"Новый пароль (необязательно)" else if(appPassword)"Пароль приложения" else "Пароль почтового ящика")},singleLine=true,
                visualTransformation=if(showPassword)VisualTransformation.None else PasswordVisualTransformation(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password),
                trailingIcon={IconButton(onClick={showPassword=!showPassword}){Icon(if(showPassword)Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,if(showPassword)"Скрыть пароль" else "Показать пароль")}},modifier=Modifier.fillMaxWidth(),enabled=!formBusy)
            if(initial!=null)Text("Оставьте поле пустым, чтобы сохранить действующий пароль.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            if(appPassword)InfoCard(when(provider){Provider.GMAIL->"Нужен отдельный пароль приложения Google. Обычный пароль аккаунта не подойдёт. Можно выбрать подключение через окно Google.";else->"Создайте отдельный пароль для почтового приложения в настройках безопасности ${provider.label}. Также разрешите доступ по IMAP."})
            } else InfoCard("Google попросит разрешить доступ к почте. Приложение не получает пароль аккаунта. Если разрешение будет отозвано, повторите подключение здесь.")
            TextButton(onClick={advanced=!advanced},enabled=!formBusy){Text(if(advanced)"Скрыть настройки серверов" else "Настройки серверов")}
            if(advanced) {
                OutlinedTextField(user,{user=it},label={Text("Логин (по умолчанию — адрес почты)")},singleLine=true,modifier=Modifier.fillMaxWidth(),enabled=!formBusy)
                OutlinedTextField(imap,{imap=it.trim()},label={Text("Сервер IMAP")},singleLine=true,modifier=Modifier.fillMaxWidth(),enabled=!formBusy)
                OutlinedTextField(imapPort,{imapPort=it.filter(Char::isDigit)},label={Text("Порт IMAP")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),modifier=Modifier.fillMaxWidth(),enabled=!formBusy)
                Row(verticalAlignment=Alignment.CenterVertically){Text("IMAP: STARTTLS",Modifier.weight(1f));Switch(checked=imapTls,onCheckedChange={imapTls=it;imapPort=if(it)"143" else "993"},enabled=!formBusy)}
                OutlinedTextField(smtp,{smtp=it.trim()},label={Text("Сервер SMTP")},singleLine=true,modifier=Modifier.fillMaxWidth(),enabled=!formBusy)
                OutlinedTextField(smtpPort,{smtpPort=it.filter(Char::isDigit)},label={Text("Порт SMTP")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),modifier=Modifier.fillMaxWidth(),enabled=!formBusy)
                Row(verticalAlignment=Alignment.CenterVertically){Text("SMTP: STARTTLS",Modifier.weight(1f));Switch(checked=smtpTls,onCheckedChange={smtpTls=it;smtpPort=if(it)"587" else "465"},enabled=!formBusy)}
                Text("При выключенном STARTTLS используется TLS с начала соединения. Проверка сертификата обязательна.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            error?.let{Text(it,color=MaterialTheme.colorScheme.error)}
            if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
            if(initial!=null && (!initial.imapHost.equals(imap,true) || initial.username!=user.ifBlank{email}.trim() || initial.imapPort.toString()!=imapPort || initial.imapStartTls!=imapTls))InfoCard("При смене параметров IMAP или логина входящие будут загружены заново. Черновики и отправленные сохранятся.")
            Button(onClick={
                val a=account()
                val pw=if(provider==Provider.GMAIL)password.replace(" ","") else password
                error=MailRules.validateAccount(a,pw,passwordRequired=initial==null || initial.authKind!=authKind && authKind==AuthKind.PASSWORD)
                if(error==null) {
                    if(authKind==AuthKind.PASSWORD)onAdd(a,pw)
                    else {
                        googleBusy=true
                        Identity.getAuthorizationClient(context).authorize(GoogleMailAuth.request(a.email)).addOnSuccessListener{result->
                            if(result.hasResolution()) {
                                val sender=result.pendingIntent?.intentSender
                                if(sender==null){googleBusy=false;error="Не удалось открыть окно Google."}
                                else googleResult.launch(IntentSenderRequest.Builder(sender).build())
                            }else googleReady(result)
                        }.addOnFailureListener{googleBusy=false;error=GoogleMailAuth.problem(it)}
                    }
                }
            },enabled=!formBusy,modifier=Modifier.fillMaxWidth().height(52.dp)) {Text(if(formBusy)"Подождите…" else if(authKind==AuthKind.GOOGLE)"Подключить через Google" else if(initial==null)"Проверить и подключить" else "Проверить и сохранить")}
            Text("Проверим входящую и исходящую почту без отправки писем.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(18.dp))
        }
    }
}
