package com.samourai.sentinel

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.IdleSecretWatch
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.Bip329Exporter
import com.samourai.sentinel.data.repository.Bip329Importer
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.data.repository.TransactionsRepository
import com.samourai.sentinel.disguise.DisguiseController
import com.samourai.sentinel.disguise.HiddenActivityCallbacks
import com.samourai.sentinel.disguise.HiddenStartup
import com.samourai.sentinel.service.InboundCollectionRefreshCoordinator
import com.samourai.sentinel.service.WebSocketHandler
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.tor.TorForegroundObserver
import com.samourai.sentinel.ui.SentinelActivity
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.home.HomeActivity
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.webview.ExplorerRepository
import com.samourai.sentinel.ui.webview.releaseKeepsExplorerProbe
import com.samourai.sentinel.util.LogRedaction
import com.samourai.sentinel.util.MaskingDebugTree
import com.samourai.sentinel.util.OkHttpLogRedaction
import com.samourai.sentinel.util.MonetaryUtil
import com.samourai.sentinel.util.apiScope
import com.samourai.sentinel.util.dataBaseScope
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.dsl.module
import org.koin.java.KoinJavaComponent
import timber.log.Timber
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy


class SentinelApplication : Application() {

    private val prefsUtil: PrefsUtil by KoinJavaComponent.inject(PrefsUtil::class.java)
    private val labelRepository: LabelRepository by KoinJavaComponent.inject(LabelRepository::class.java)

    override fun onCreate() {
        super.onCreate()

        // #304: before any OkHttpClient. The leak warning is logged
        // later, on the pool thread, but the filter has to be in place
        // first. Client builders install again; this covers paths that
        // never go through them (WebUtil).
        OkHttpLogRedaction.install()

        // Before startup creates any settings, databases, or wallet files.
        com.samourai.sentinel.ui.whatsnew.WhatsNew.initialize(this)

        setUpChannels()
        initializeDI()
        repairLauncherEntries()
        setUpTor()
        registerProcessObservers()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES);


        if (BuildConfig.DEBUG) {
            // #264/#96: the onion-host class never appears in app-authored
            // text - it rides exception messages that Timber 4.7.1's private
            // prepareLog appends before log() runs, so the only seam that
            // covers every call site at once is the planted Tree.
            Timber.plant(MaskingDebugTree())
        } else {
            val cacheDir = File(this.applicationContext.cacheDir.toURI())
            if (!cacheDir.exists()) {
                cacheDir.mkdir()
            }
            Timber.plant(CrashReportingTree(cacheDir))
        }
        scheduleAutoOriginMigration()
    }

    /**
     * Hide as Tasks: brings the launcher entries back in line with the
     * stored setting after a lost write, a crash mid-switch or cleared
     * app data. Writes nothing when they already agree, which is always
     * the case for a user who never hid. Off the main thread: on API 30+
     * the write is synchronous to disk.
     */
    private fun repairLauncherEntries() {
        apiScope.launch {
            DisguiseController.forApp(this@SentinelApplication)
                .repair(prefsUtil.hideAsTasks == true)
        }
    }

    /**
     * Hand-edited labels left with an auto: origin are marked manual
     * once. IO dispatcher: Room is not touched on the main thread.
     * A label read also runs it, so a sync cannot pass the guard first.
     */
    private fun scheduleAutoOriginMigration() {
        dataBaseScope.launch {
            try {
                labelRepository.migrateHandEditedAutoOrigins()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "label origin migration failed")
            }
        }
    }

    /**
     * Koin
     */
    private fun initializeDI() {

        val appModule = module {
            single { PrefsUtil(applicationContext) }
            single { DojoUtility() }
            single { ApiService() }
            single { AccessFactory.getInstance(null) }
            single { SentinelCollectionStore() }
            single { MonetaryUtil.getInstance() }
            single { CollectionRepository() }
            single { LabelRepository() }
            single { Bip329Importer() }
            single { Bip329Exporter() }
            single { ExchangeRateRepository() }
            single { ExplorerRepository() }
            single { FeeRepository() }
            single { TransactionsRepository() }
            single {
                val api = get<ApiService>()
                val transactions = get<TransactionsRepository>()
                InboundCollectionRefreshCoordinator(
                    scope = apiScope,
                    awaitReady = {
                        val endpoint = try {
                            api.getAPIUrl()?.toHttpUrl()
                        } catch (_: ApiService.ApiNotConfigured) {
                            null
                        }
                        if (endpoint == null) {
                            false
                        } else {
                            val torRequired = SentinelState.isTorRequired() ||
                                endpoint.host.endsWith(".onion")
                            !torRequired || SentinelTorManager.awaitTorLive(60_000L)
                        }
                    },
                    refresh = { id -> transactions.fetchFromServer(id) },
                )
            }
            single { WebSocketHandler() }
            single { SentinelRoomDb.getDatabase(applicationContext) }
            factory { SentinelRoomDb.getDatabase(applicationContext).txDao() }
            factory { SentinelRoomDb.getDatabase(applicationContext).utxoDao() }
            factory { SentinelRoomDb.getDatabase(applicationContext).utxoLabelDao() }
            factory { SentinelRoomDb.getDatabase(applicationContext).labelEntryDao() }
            factory { SentinelRoomDb.getDatabase(applicationContext).txEntropyDao() }
        }

        startKoin {
            androidContext(this@SentinelApplication)
            modules(appModule)
        }
    }


    /**
     * Hide as Tasks: a process started while hidden holds Tor back until
     * a Sentinel screen opens, so a cold tap on the Tasks icon makes no
     * network calls. See [HiddenStartup].
     */
    private lateinit var hiddenStartup: HiddenStartup

    private fun setUpTor() {
        SentinelTorManager.setUp(this)
        hiddenStartup = HiddenStartup(
            hiddenAtStart = prefsUtil.hideAsTasks == true,
            torEnabled = { prefsUtil.enableTor == true },
            startTor = { SentinelTorManager.start() },
        )
        registerActivityLifecycleCallbacks(
            HiddenActivityCallbacks(
                isHidden = { prefsUtil.hideAsTasks == true },
                startup = hiddenStartup,
            )
        )
        hiddenStartup.onProcessStart()
    }


    /**
     * #648: one app-level foreground hook for Tor liveness, instead of a
     * copy in every Activity. See [TorForegroundObserver].
     *
     * #787: the same process lifecycle arms the idle key clear. Background,
     * screen off, and a quiet split-screen session all use that clock, so
     * the key does not wait for the next activity resume.
     */
    private fun registerProcessObservers() {
        val lifecycle = ProcessLifecycleOwner.get().lifecycle
        lifecycle.addObserver(
            TorForegroundObserver(
                torRequired = { SentinelState.isTorRequired() && !hiddenStartup.torDeferred },
                onForeground = { required, gone ->
                    SentinelTorManager.onAppForegrounded(required, gone)
                },
            ),
        )
        registerIdleLock(lifecycle)
    }

    private fun registerIdleLock(lifecycle: Lifecycle) {
        IdleSecretWatch.pinConfigured = { prefsUtil.isPinConfigured() }
        IdleSecretWatch.onLocked = { SentinelActivity.lockResumedFromTimer() }
        val handler = Handler(Looper.getMainLooper())
        IdleSecretWatch.setScheduler { delay, run ->
            val task = Runnable { run() }
            handler.postDelayed(task, delay)
            IdleSecretWatch.Cancel { handler.removeCallbacks(task) }
        }
        lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> IdleSecretWatch.onForeground()
                    Lifecycle.Event.ON_STOP -> IdleSecretWatch.onBackground()
                    else -> Unit
                }
            }
        )
        val screenOff = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                    IdleSecretWatch.onScreenOff()
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenOff, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenOff, filter)
        }
    }

    private fun setUpChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val descriptionText = getString(R.string.import_channel_description)
            val name = getString(R.string.import_channel_name)
            val importance = NotificationManager.IMPORTANCE_DEFAULT
            val mChannel = NotificationChannel("IMPORT_CHANNEL", name, importance)
            mChannel.description = descriptionText
            val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(mChannel)

            val channel = NotificationChannel("PAYMENTS_CHANNEL", "Payments", importance)
            channel.description = "Alerts for new payments"
            channel.enableLights(true)
            channel.importance = NotificationManager.IMPORTANCE_HIGH
            notificationManager.createNotificationChannel(channel)
        }
    }

    override fun onTerminate() {
        dataBaseScope.cancel()
        apiScope.cancel()
        super.onTerminate()
    }

    private class CrashReportingTree(val dir: File) : Timber.Tree() {
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            // #523: one ExplorerProbe result per finished probe reaches
            // logcat on a release build (outcome, status, elapsed time;
            // no host). The crash file stays throwables only, and this
            // line is redacted again before it is written.
            if (releaseKeepsExplorerProbe(priority, tag, message, t)) {
                Log.println(priority, tag, LogRedaction.redact(message))
                return
            }
            if (t == null) {
                return
            }
            if (priority == Log.VERBOSE || priority == Log.DEBUG) {
                return
            }
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val file = File("${dir}/error_dump.log")
                    if (!file.exists()) {
                        file.createNewFile()
                    }
                    //Limit file size to 2 mb
                    if ((file.length() / 1024) > 2048) {
                        file.writeText("")
                    }
                    file.appendText(
                            "\n-Logged at: ${System.currentTimeMillis()}-\n" +
                                    "" +
                                    // #264/#96: the stack carries onion hostnames inside
                                    // exception messages - redact before the write, so the
                                    // shareErrorLog export is masked by construction.
                                    " ${LogRedaction.redact(t.stackTraceToString())}"
                    )
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    // Timber would recurse into this tree. The throwable
                    // itself can carry an onion host, so the message stays
                    // generic. This scope has no handler.
                    Log.e("CrashReportingTree", "error dump write failed")
                }
            }
        }
    }
}
