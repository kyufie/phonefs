package com.kyufie.phonefs.ssh

import android.content.Context
import com.kyufie.phonefs.commands.CommandRunner
import org.apache.sshd.common.compression.BuiltinCompressions
import org.apache.sshd.common.util.OsUtils
import org.apache.sshd.core.CoreModuleProperties
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.forward.RejectAllForwardingFilter
import java.util.concurrent.ExecutorService
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PhoneFsSshServer(
    private val context: Context,
    private val commandRunner: CommandRunner,
    private val authorizedKeyStore: AuthorizedKeyStore,
    private val defaultHost: String = DEFAULT_HOST,
    private val defaultPort: Int = DEFAULT_PORT
) {
    private var server: SshServer? = null
    private var executor: ExecutorService? = null
    private var activeHost: String = defaultHost
    private var activePort: Int = defaultPort

    @Synchronized
    fun start(host: String = defaultHost, port: Int = defaultPort) {
        if (server != null) return

        System.setProperty("user.home", context.filesDir.absolutePath)
        System.setProperty(OsUtils.ANDROID_MODE_OVERRIDE_PROP, "true")
        System.setProperty("org.apache.sshd.registerBouncyCastle", "false")
        OsUtils.setAndroid(true)

        val exec = createWorkerExecutor()
        val sshd = SshServer.setUpDefaultServer().apply {
            this.host = host
            this.port = port
            CoreModuleProperties.NIO_WORKERS.set(this, NIO_WORKER_COUNT)
            compressionFactories = listOf(BuiltinCompressions.none)
            keyPairProvider = HostKeyManager(context).getKeyPairProvider()
            publickeyAuthenticator = authorizedKeyStore
            passwordAuthenticator = null
            keyboardInteractiveAuthenticator = null
            forwardingFilter = RejectAllForwardingFilter.INSTANCE
            commandFactory = ExecCommandFactory(commandRunner, exec)
            shellFactory = RestrictedShellFactory(commandRunner, exec)
        }

        sshd.start()
        executor = exec
        server = sshd
        activeHost = host
        activePort = port
    }

    @Synchronized
    fun stop() {
        try {
            server?.stop(true)
        } finally {
            server = null
            executor?.shutdownNow()
            executor = null
        }
    }

    fun isRunning(): Boolean = server?.isStarted == true

    fun getListenHost(): String = activeHost

    fun getListenPort(): Int = activePort

    private fun createWorkerExecutor(): ExecutorService {
        val threadIndex = AtomicInteger(1)
        val factory = ThreadFactory { runnable ->
            Thread(runnable, "phonefs-ssh-worker-${threadIndex.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
        return ThreadPoolExecutor(
            0,
            MAX_WORKER_THREADS,
            WORKER_KEEP_ALIVE_SECONDS,
            TimeUnit.SECONDS,
            SynchronousQueue(),
            factory
        )
    }

    companion object {
        const val DEFAULT_HOST = ListenAddressValidator.DEFAULT_HOST
        const val DEFAULT_PORT = ListenAddressValidator.DEFAULT_PORT
        private const val NIO_WORKER_COUNT = 1
        private const val MAX_WORKER_THREADS = 16
        private const val WORKER_KEEP_ALIVE_SECONDS = 30L
    }
}
