package ru.liftzip.mail

import android.app.NotificationManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.work.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import java.util.concurrent.TimeUnit

internal object ArchiveNetwork {
    const val MOBILE = "search-archive-mobile"

    fun mobile(context: Context) =
        context.getSharedPreferences("mail-settings", Context.MODE_PRIVATE).getBoolean(MOBILE, false)

    fun allowed(mobile: Boolean, internet: Boolean, wifi: Boolean) = internet && (mobile || wifi)

    fun allowed(context: Context): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val caps = manager.getNetworkCapabilities(manager.activeNetwork)
        return allowed(mobile(context), caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true && !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
    }

    fun constraints(mobile: Boolean): Constraints {
        val builder = Constraints.Builder()
        if (mobile) {
            builder.setRequiredNetworkType(NetworkType.CONNECTED)
        } else {
            val wifi = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
            builder.setRequiredNetworkRequest(wifi, NetworkType.CONNECTED)
        }
        return builder.setRequiresStorageNotLow(true).build()
    }
}

class ArchiveWorker(context: Context, params: WorkerParameters): CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = supervisorScope {
        val context = applicationContext
        val repo = (context as MailApplication).repository
        try {
            repo.load()
            if (!repo.archiveEnabled) return@supervisorScope Result.success()
            if (inputData.getBoolean(PERIODIC_TICK, false)) {
                enqueue(context)
                return@supervisorScope Result.success()
            }
            if (!ArchiveNetwork.allowed(context)) return@supervisorScope Result.retry()
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val operation = async(start = CoroutineStart.LAZY) {
                ArchivePriority.download {
                    if (repo.archiveEnabled) repo.syncSearchArchive() else ArchiveWork.DONE
                }
            }
            val networkCallback = object : ConnectivityManager.NetworkCallback() {
                fun checkNetwork() {
                    if (!ArchiveNetwork.allowed(context)) operation.cancel(CancellationException("Сеть для загрузки изменилась"))
                }
                override fun onAvailable(network: Network) = checkNetwork()
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = checkNetwork()
                override fun onLost(network: Network) = checkNetwork()
            }
            var registered = false
            val outcome = try {
                manager.registerDefaultNetworkCallback(networkCallback)
                registered = true
                networkCallback.checkNetwork()
                operation.await()
            } finally {
                operation.cancel()
                if (registered) manager.unregisterNetworkCallback(networkCallback)
            }
            when (outcome) {
                ArchiveWork.MORE -> {
                    enqueue(context, ExistingWorkPolicy.APPEND_OR_REPLACE)
                    Result.success()
                }
                ArchiveWork.RETRY -> Result.retry()
                ArchiveWork.DONE -> Result.success()
            }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            Result.retry()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        const val NAME = "mail-search-archive"
        private const val PERIODIC_TICK = "archive-maintenance"

        private fun enabled(context: Context) = (context.applicationContext as MailApplication).repository.archiveEnabled

        fun enqueue(context: Context, policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
            if (!enabled(context)) return
            val work = OneTimeWorkRequestBuilder<ArchiveWorker>()
                .setConstraints(ArchiveNetwork.constraints(ArchiveNetwork.mobile(context)))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, policy, work)
        }

        fun schedule(context: Context, replace: Boolean = false) {
            val manager = WorkManager.getInstance(context)
            // Upgrades may have a queued inbox-only worker and its old progress notification.
            manager.cancelUniqueWork("mail-history")
            context.getSystemService(NotificationManager::class.java).cancel(101)
            if (!enabled(context)) {
                cancel(context)
                return
            }
            val periodic = PeriodicWorkRequestBuilder<ArchiveWorker>(30, TimeUnit.MINUTES)
                .setInputData(workDataOf(PERIODIC_TICK to true))
                .setConstraints(ArchiveNetwork.constraints(ArchiveNetwork.mobile(context))).build()
            manager.enqueueUniquePeriodicWork("$NAME-periodic", ExistingPeriodicWorkPolicy.UPDATE, periodic)
            enqueue(context, if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP)
        }

        fun cancel(context: Context) {
            val manager = WorkManager.getInstance(context)
            manager.cancelUniqueWork(NAME)
            manager.cancelUniqueWork("$NAME-periodic")
        }
    }
}

internal enum class ArchiveWork { DONE, MORE, RETRY }
