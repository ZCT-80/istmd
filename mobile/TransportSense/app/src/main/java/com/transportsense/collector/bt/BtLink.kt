package com.transportsense.collector.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothSocket
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.atomic.AtomicBoolean

/** One RFCOMM connection: a blocking reader loop and a queued writer. */
@SuppressLint("MissingPermission")
class BtLink(
    private val socket: BluetoothSocket,
    private val scope: CoroutineScope,
    private val onMessage: (BtLink, JSONObject) -> Unit,
    private val onClosed: (BtLink) -> Unit,
) {
    val address: String = socket.remoteDevice.address
    val name: String = runCatching { socket.remoteDevice.name }.getOrNull() ?: address

    @Volatile
    var lastRxElapsed: Long = SystemClock.elapsedRealtime()
        private set

    private val closed = AtomicBoolean(false)
    private val outbox = Channel<String>(Channel.UNLIMITED)

    val isOpen: Boolean get() = !closed.get()

    fun start() {
        scope.launch(Dispatchers.IO) {
            val writer = launch { writerLoop() }
            try {
                readerLoop()
            } finally {
                writer.cancel()
                close()
            }
        }
    }

    private fun readerLoop() {
        try {
            val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
            while (true) {
                val line = reader.readLine() ?: break
                lastRxElapsed = SystemClock.elapsedRealtime()
                if (line.isBlank()) continue
                val obj = try {
                    JSONObject(line)
                } catch (e: JSONException) {
                    Log.w(TAG, "bad message from $address: $line")
                    continue
                }
                try {
                    onMessage(this, obj)
                } catch (e: Exception) {
                    Log.w(TAG, "message handler failed", e)
                }
            }
        } catch (e: IOException) {
            Log.i(TAG, "link $address closed: ${e.message}")
        }
    }

    private suspend fun writerLoop() {
        try {
            val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))
            for (line in outbox) {
                writer.write(line)
                writer.write("\n")
                writer.flush()
            }
        } catch (e: IOException) {
            Log.i(TAG, "write to $address failed: ${e.message}")
            close()
        }
    }

    fun send(message: JSONObject) {
        if (!closed.get()) outbox.trySend(message.toString())
    }

    fun close() {
        if (closed.compareAndSet(false, true)) {
            outbox.close()
            runCatching { socket.close() }
            onClosed(this)
        }
    }

    private companion object {
        const val TAG = "BtLink"
    }
}
