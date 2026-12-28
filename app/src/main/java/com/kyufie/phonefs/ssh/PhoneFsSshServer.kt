package com.kyufie.phonefs.ssh

import android.content.Context
import com.kyufie.phonefs.commands.CommandRunner
import org.apache.sshd.common.compression.BuiltinCompressions
import org.apache.sshd.common.io.IoAcceptor
import org.apache.sshd.common.util.OsUtils
import org.apache.sshd.core.CoreModuleProperties
import org.apache.sshd.server.ServerBuilder
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.forward.RejectAllForwardingFilter
import java.net.InetAddress
import java.net.InetSocketAddress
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
    private var server: DynamicSshServer? = null
    private var executor: ExecutorService? = null
    private var activeHost: String = defaultHost
    private var activePort: Int = defaultPort
    private var activeAddresses: List<InetSocketAddress> = emptyList()

    @Synchronized
    fun start(host: String = defaultHost, port: Int = defaultPort) {
        val addresses = ListenAddressValidator.resolveAddresses(host)
        require(addresses.isNotEmpty()) { "No active addresses resolved for $host" }
        start(addresses, port)
    }

    @Synchronized
    fun start(addresses: List<InetAddress>, port: Int) {
        if (server != null) {
            reconcileAddresses(addresses)
            return
        }
        require(addresses.isNotEmpty()) { "At least one bind address is required" }

        System.setProperty("user.home", context.filesDir.absolutePath)
        System.setProperty(OsUtils.ANDROID_MODE_OVERRIDE_PROP, "true")
        System.setProperty("org.apache.sshd.registerBouncyCastle", "false")
        OsUtils.setAndroid(true)

        val exec = createWorkerExecutor()
        val hostList = addresses.mapNotNull { it.hostAddress }.joinToString(",")
        val sshd = (ServerBuilder.builder().factory { DynamicSshServer() }.build() as DynamicSshServer).apply {
            this.host = hostList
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

        try {
            sshd.start()
        } catch (e: Exception) {
            try {
                sshd.stop(true)
            } catch (_: Exception) {
                // Best-effort cleanup after failed start.
            }
            exec.shutdownNow()
            throw e
        }

        executor = exec
        server = sshd
        activePort = port
        activeAddresses = sshd.activeAcceptor
            ?.boundAddresses
            ?.filterIsInstance<InetSocketAddress>()
            .orEmpty()
        activeHost = formatBoundHosts(activeAddresses)
    }

    @Synchronized
    fun reconcileAddresses(addresses: List<InetAddress>): List<InetSocketAddress> {
        val sshd = server ?: return emptyList()
        val acceptor = sshd.activeAcceptor ?: return emptyList()
        val desired = addresses.map { InetSocketAddress(it, activePort) }.toSet()
        val current = acceptor.boundAddresses
            .filterIsInstance<InetSocketAddress>()
            .toSet()

        val toUnbind = current - desired
        if (toUnbind.isNotEmpty()) {
            acceptor.unbind(toUnbind)
        }

        val toBind = desired - current
        for (addr in toBind) {
            acceptor.bind(addr)
        }

        val bound = acceptor.boundAddresses.filterIsInstance<InetSocketAddress>()
        activeAddresses = bound
        activeHost = formatBoundHosts(bound)
        return bound
    }

    @Synchronized
    fun stop() {
        try {
            server?.stop(true)
        } finally {
            server = null
            activeAddresses = emptyList()
            executor?.shutdownNow()
            executor = null
        }
    }

    fun isRunning(): Boolean = server?.isStarted == true

    fun getListenHost(): String = activeHost

    fun getListenPort(): Int = activePort

    fun getBoundAddresses(): List<InetSocketAddress> = activeAddresses

    private fun formatBoundHosts(addresses: List<InetSocketAddress>): String =
        addresses.joinToString(", ") { it.address.hostAddress?.substringBefore('%').orEmpty() }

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

    private class DynamicSshServer : SshServer() {
        var activeAcceptor: IoAcceptor? = null
            private set

        override fun createAcceptor(): IoAcceptor {
            return super.createAcceptor().also { activeAcceptor = it }
        }
    }

    companion object {
        const val DEFAULT_HOST = ListenAddressValidator.DEFAULT_HOST
        const val DEFAULT_PORT = ListenAddressValidator.DEFAULT_PORT
        private const val NIO_WORKER_COUNT = 1
        private const val MAX_WORKER_THREADS = 16
        private const val WORKER_KEEP_ALIVE_SECONDS = 30L
    }
}
