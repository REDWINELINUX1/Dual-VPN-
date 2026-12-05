package com.vpn.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.IntentFilter
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.TorPluggableTransportController
import io.nekohasekai.libbox.TorTransportEvents
import org.torproject.jni.TorService
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal class TorBridgeRuntime(private val context: Context) {
    private var ptController: TorPluggableTransportController? = null
    private val activeTransports = mutableSetOf<String>()
    private var torService: TorService? = null
    private var serviceBound = false
    private var receiverRegistered = false
    private var statusReceiver: android.content.BroadcastReceiver? = null
    private var serviceConnection: ServiceConnection? = null

    val socksPort: Int
        get() = torService?.socksPort
            ?: throw IllegalStateException("Tor SOCKS listener is not available.")

    @Synchronized
    fun start(profile: TorBridgeProfile, shouldContinue: () -> Boolean) {
        stop()
        try {
            startTransports(profile)
            prepareTorrc(profile)
            startTorService(shouldContinue)
        } catch (error: Throwable) {
            stop()
            throw error
        }
    }

    private fun startTransports(profile: TorBridgeProfile) {
        if (profile.transports.isEmpty()) return
        val controller = Libbox.newTorPluggableTransportController(
            File(context.filesDir, "tor-pt-state").absolutePath,
            true,
            false,
            "WARN",
            object : TorTransportEvents {
                override fun connected(name: String?) {
                    Log.i(TAG, "${name.orEmpty()} pluggable transport started.")
                }

                override fun error(name: String?, message: String?) {
                    Log.e(TAG, "${name.orEmpty()} pluggable transport error: ${message.orEmpty()}")
                }

                override fun stopped(name: String?, message: String?) {
                    if (message.isNullOrBlank()) {
                        Log.i(TAG, "${name.orEmpty()} pluggable transport connection stopped.")
                    } else {
                        Log.e(
                            TAG,
                            "${name.orEmpty()} pluggable transport connection stopped with an error: $message"
                        )
                    }
                }
            }
        ) ?: throw IllegalStateException("Could not initialize Tor pluggable transports.")
        ptController = controller
        profile.transports.forEach { transport ->
            controller.start(transport, "")
            activeTransports += transport
        }
    }

    private fun prepareTorrc(profile: TorBridgeProfile) {
        val torrc = TorService.getTorrc(context)
        require(torrc.parentFile?.let { it.exists() || it.mkdirs() } == true) {
            "Could not create Tor's configuration directory."
        }
        val lines = mutableListOf("UseBridges 1")
        profile.transports.forEach { transport ->
            val address = ptController
                ?.localAddress(transport)
                ?.takeIf(String::isNotBlank)
                ?: throw IllegalStateException("The $transport pluggable transport did not start.")
            lines += "ClientTransportPlugin $transport socks5 $address"
        }
        lines += profile.lines
        torrc.writeText(lines.joinToString("\n", postfix = "\n"))
    }

    private fun startTorService(shouldContinue: () -> Boolean) {
        val ready = CountDownLatch(1)
        val startupError = AtomicReference<String?>(null)
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    TorService.ACTION_STATUS -> {
                        if (intent.getStringExtra(TorService.EXTRA_STATUS) == TorService.STATUS_ON) {
                            ready.countDown()
                        }
                    }

                    TorService.ACTION_ERROR -> {
                        startupError.set(
                            intent.getStringExtra(Intent.EXTRA_TEXT)
                                ?.takeIf(String::isNotBlank)
                                ?: "Tor failed to start."
                        )
                        ready.countDown()
                    }
                }
            }
        }
        statusReceiver = receiver
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter().apply {
                addAction(TorService.ACTION_STATUS)
                addAction(TorService.ACTION_ERROR)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        receiverRegistered = true

        val connected = CountDownLatch(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                torService = (binder as? TorService.LocalBinder)?.service
                connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                torService = null
                startupError.compareAndSet(null, "Tor service disconnected during startup.")
                ready.countDown()
            }
        }
        serviceConnection = connection
        serviceBound = context.bindService(
            Intent(context, TorService::class.java),
            connection,
            Context.BIND_AUTO_CREATE
        )
        check(serviceBound) { "Could not bind to the embedded Tor service." }

        await(connected, SERVICE_BIND_TIMEOUT_SECONDS, shouldContinue) {
            "Timed out waiting for the embedded Tor service."
        }
        await(ready, TOR_START_TIMEOUT_SECONDS, shouldContinue) {
            startupError.get() ?: "Tor did not establish a circuit before the startup timeout."
        }
        startupError.get()?.let { throw IllegalStateException(it) }
        check(socksPort in 1..65535) { "Tor did not expose a valid SOCKS port." }
    }

    private fun await(
        latch: CountDownLatch,
        timeoutSeconds: Long,
        shouldContinue: () -> Boolean,
        timeoutMessage: () -> String
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (latch.count > 0) {
            if (!shouldContinue()) throw InterruptedException("Tor startup was cancelled.")
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) throw IllegalStateException(timeoutMessage())
            latch.await(minOf(TimeUnit.NANOSECONDS.toMillis(remaining), POLL_INTERVAL_MILLIS), TimeUnit.MILLISECONDS)
        }
    }

    @Synchronized
    fun stop() {
        if (serviceBound) {
            serviceConnection?.let {
                try {
                    context.unbindService(it)
                } catch (error: IllegalArgumentException) {
                    Log.w(TAG, "Tor service binding was already released.", error)
                }
            }
            serviceBound = false
        }
        torService = null
        serviceConnection = null

        if (receiverRegistered) {
            statusReceiver?.let {
                try {
                    context.unregisterReceiver(it)
                } catch (error: IllegalArgumentException) {
                    Log.w(TAG, "Tor status receiver was already unregistered.", error)
                }
            }
            receiverRegistered = false
        }
        statusReceiver = null

        context.stopService(Intent(context, TorService::class.java))
        val controller = ptController
        ptController = null
        activeTransports.forEach { transport ->
            controller?.stop(transport)
        }
        activeTransports.clear()
        TorService.getTorrc(context).delete()
    }

    private companion object {
        const val TAG = "TorBridgeRuntime"
        const val SERVICE_BIND_TIMEOUT_SECONDS = 15L
        const val TOR_START_TIMEOUT_SECONDS = 180L
        const val POLL_INTERVAL_MILLIS = 500L
    }
}
