package ru.liftzip.mail

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.ContactsContract
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale

internal fun hasContactPhotoPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context,Manifest.permission.READ_CONTACTS)==PackageManager.PERMISSION_GRANTED

/** Bounded, session-local cache, including missing photos. No network lookup of addresses. */
internal class ContactPhotoCache(private val context: Context) {
    private data class Entry(val image: ImageBitmap?)
    private val cache=LruCache<String,Entry>(128)
    private val mutex=Mutex()

    suspend fun photo(email: String): ImageBitmap? = withContext(Dispatchers.IO) {
        val address=email.trim().lowercase(Locale.ROOT)
        if(address.isBlank() || !hasContactPhotoPermission(context))return@withContext null
        mutex.withLock {
            cache.get(address)?.let{return@withLock it.image}
            val image=try {
                val columns=ContactsContract.CommonDataKinds.Email.CONTENT_LOOKUP_URI
                val lookup=Uri.withAppendedPath(columns,Uri.encode(address))
                val resolver=context.contentResolver
                val photoUri=resolver.query(lookup,arrayOf(ContactsContract.Contacts.PHOTO_THUMBNAIL_URI),null,null,null)?.use { cursor->
                    var result: String?=null
                    while(result==null && cursor.moveToNext())result=cursor.getString(0)
                    result
                }
                photoUri?.let{resolver.openInputStream(Uri.parse(it))?.use{stream->BitmapFactory.decodeStream(stream)?.asImageBitmap()}}
            } catch(_: Exception) { null }
            cache.put(address,Entry(image))
            image
        }
    }
}

@Composable internal fun rememberContactPhotos(): ContactPhotoCache? {
    val context=LocalContext.current.applicationContext
    var cache by remember(context){mutableStateOf<ContactPhotoCache?>(null)}
    LifecycleStartEffect(context) {
        cache=if(hasContactPhotoPermission(context))ContactPhotoCache(context) else null
        onStopOrDispose { cache=null }
    }
    return cache
}

@Composable internal fun SenderAvatar(sender: String,email: String,unread: Boolean,rowBackground: Color,photos: ContactPhotoCache?) {
    val identity=email.trim().lowercase(Locale.ROOT).ifBlank{sender.trim().lowercase(Locale.ROOT)}
    val hue=remember(identity){(identity.hashCode().toUInt()%360u).toFloat()}
    val dark=rowBackground.luminance()<0.5f
    val background=if(dark)Color.hsv(hue,0.48f,0.34f) else Color.hsv(hue,0.23f,0.91f)
    val ink=if(dark)Color.hsv(hue,0.20f,0.99f) else Color.hsv(hue,0.64f,0.30f)
    val initials=remember(sender){sender.split(Regex("\\s+")).filter{it.isNotBlank()}.take(2).joinToString(""){it.take(1)}.uppercase(Locale.ROOT).ifBlank{"?"}}
    val image by key(photos,email){produceState<ImageBitmap?>(null){value=photos?.photo(email)}}
    Box(Modifier.fillMaxSize().testTag("sender-avatar")) {
        Box(Modifier.fillMaxSize().clip(CircleShape).background(background),contentAlignment=Alignment.Center) {
            val photo=image
            if(photo!=null)Image(photo,null,Modifier.fillMaxSize(),contentScale=ContentScale.Crop)
            else Text(initials,color=ink,fontSize=20.sp,lineHeight=24.sp,fontWeight=FontWeight.SemiBold,maxLines=1)
        }
        if(unread)Box(Modifier.align(Alignment.TopEnd).size(13.dp).background(MaterialTheme.colorScheme.primary,CircleShape)
            .border(2.dp,rowBackground,CircleShape).testTag("unread-avatar-dot"))
    }
}
