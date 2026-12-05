package ru.liftzip.mail

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.work.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.TimeUnit

internal object ArchiveNetwork {
    const val MOBILE="search-archive-mobile"
    fun mobile(context: Context)=context.getSharedPreferences("mail-settings",Context.MODE_PRIVATE).getBoolean(MOBILE,false)
    fun allowed(mobile: Boolean, internet: Boolean, wifi: Boolean)=internet && (mobile || wifi)
    fun allowed(context: Context): Boolean {
        val manager=context.getSystemService(ConnectivityManager::class.java)
        val network=manager.getNetworkCapabilities(manager.activeNetwork)
        return allowed(mobile(context),network?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)==true,
            network?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)==true && !network.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
    }
    fun constraints(mobile: Boolean): Constraints {
        val builder=Constraints.Builder()
        if(mobile)builder.setRequiredNetworkType(NetworkType.CONNECTED)
        else builder.setRequiredNetworkRequest(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),NetworkType.CONNECTED)
        return builder.setRequiresStorageNotLow(true).build()
    }
}

class ArchiveWorker(context: Context, params: WorkerParameters): CoroutineWorker(context,params) {
    override suspend fun doWork(): Result = coroutineScope {
        val context=applicationContext
        if(!ArchiveNetwork.allowed(context))return@coroutineScope Result.retry()
        val repo=(context as MailApplication).repository
        val manager=context.getSystemService(ConnectivityManager::class.java)
        val operation=async {
            repo.load()
            repo.syncSearchArchive()
        }
        val networkCallback=object: ConnectivityManager.NetworkCallback() {
            private fun verify(){if(!ArchiveNetwork.allowed(context))operation.cancel(CancellationException("Сеть для загрузки изменилась"))}
            override fun onCapabilitiesChanged(network: Network,caps: NetworkCapabilities)=verify()
            override fun onLost(network: Network)=verify()
        }
        val settings=context.getSharedPreferences("mail-settings",Context.MODE_PRIVATE)
        val preferenceListener=SharedPreferences.OnSharedPreferenceChangeListener { _,key ->
            if(key==ArchiveNetwork.MOBILE && !ArchiveNetwork.allowed(context))operation.cancel(CancellationException("Загрузка по мобильной сети выключена"))
        }
        settings.registerOnSharedPreferenceChangeListener(preferenceListener)
        manager.registerDefaultNetworkCallback(networkCallback)
        try {
            if(!ArchiveNetwork.allowed(context)){operation.cancel();return@coroutineScope Result.retry()}
            when(operation.await()) {
                ArchiveWork.MORE -> { enqueue(context,ExistingWorkPolicy.APPEND_OR_REPLACE); Result.success() }
                ArchiveWork.RETRY -> Result.retry()
                ArchiveWork.DONE -> Result.success()
            }
        }catch(e: CancellationException){currentCoroutineContext().ensureActive();Result.retry()}
        catch(_: Exception){Result.retry()}
        finally{manager.unregisterNetworkCallback(networkCallback);settings.unregisterOnSharedPreferenceChangeListener(preferenceListener)}
    }

    companion object {
        private const val NAME="mail-search-archive"
        fun enqueue(context: Context, policy: ExistingWorkPolicy=ExistingWorkPolicy.KEEP) {
            val work=OneTimeWorkRequestBuilder<ArchiveWorker>().setConstraints(ArchiveNetwork.constraints(ArchiveNetwork.mobile(context)))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS).build()
            WorkManager.getInstance(context).enqueueUniqueWork(NAME,policy,work)
        }
        fun schedule(context: Context,replace: Boolean=false) {
            val periodic=PeriodicWorkRequestBuilder<ArchiveWorker>(30,TimeUnit.MINUTES)
                .setConstraints(ArchiveNetwork.constraints(ArchiveNetwork.mobile(context))).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork("$NAME-periodic",ExistingPeriodicWorkPolicy.UPDATE,periodic)
            enqueue(context,if(replace)ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP)
        }
    }
}

internal enum class ArchiveWork { DONE, MORE, RETRY }
