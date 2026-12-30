package org.bakasu.bakasu.data.companion

import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.bakasu.bakasu.BuildConfig

object VmTransport {
    val enabled = BuildConfig.APPLICATION_ID == "org.bakasu.wirelab"
    internal const val ADDRESS = "LOCAL-VM-1"

    @Volatile private var wire: VmWire? = null

    @Volatile private var listener: ((BridgeSocket, Boolean) -> Unit)? = null

    private fun attach(link: VmWire, watch: Boolean): VmWire {
        wire = link
        link.start { port, spawn ->
            val callback = listener
            if (callback == null || link !== wire || (!watch && spawn)) {
                port.close()
            } else {
                callback(LocalBridgeSocket(port, watch), spawn)
            }
        }
        return link
    }

    @Synchronized
    private fun guest(): VmWire {
        wire?.takeIf { it.alive() }?.let { return it }
        val tty = RandomAccessFile("/dev/ttyS1", "rw")
        return try {
            attach(VmWire(FileInputStream(tty.fd), FileOutputStream(tty.fd), tty, true), true)
        } catch (error: Exception) {
            tty.close()
            throw error
        }
    }

    private fun phone(): VmWire {
        val socket = LocalSocket(LocalSocket.SOCKET_STREAM)
        return try {
            socket.connect(LocalSocketAddress("local.bakasu.vm.v1", LocalSocketAddress.Namespace.ABSTRACT))
            if (socket.peerCredentials.uid != 0) throw IOException("Untrusted launcher")
            attach(VmWire(socket.inputStream, socket.outputStream, socket, false), false)
        } catch (error: Exception) {
            socket.close()
            throw error
        }
    }

    internal fun open(watch: Boolean, spawn: Boolean): BridgeSocket {
        check(enabled)
        val link = if (watch) guest() else wire ?: throw IOException("No phone link")
        return LocalBridgeSocket(link.open(spawn), watch)
    }

    internal suspend fun listen(watch: Boolean, ready: (Boolean) -> Unit, accept: (BridgeSocket, Boolean) -> Unit) {
        check(enabled)
        listener = accept
        try {
            while (currentCoroutineContext().isActive) {
                try {
                    val link = if (watch) guest() else phone()
                    try {
                        ready(true)
                        while (link.alive()) delay(500)
                    } finally {
                        if (!watch) link.close()
                        ready(false)
                    }
                } catch (_: IOException) {
                    ready(false)
                }
                delay(1000)
            }
        } finally {
            if (listener === accept) listener = null
        }
    }
}

internal class LocalBridgeSocket(private val port: VmWire.Port, watch: Boolean) : BridgeSocket {
    override val peerAddress = VmTransport.ADDRESS
    override val peerName = if (watch) "Local phone" else "Local watch"
    override val isConnected get() = port.connected()
    override val inputStream get() = port.input
    override val outputStream get() = port.output
    override fun connect() {
        if (!isConnected) throw IOException("Disconnected")
    }
    override fun close() = port.close()
}
