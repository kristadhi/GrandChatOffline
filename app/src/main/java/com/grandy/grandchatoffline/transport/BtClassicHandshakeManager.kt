package com.grandy.grandchatoffline.transport

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.grandy.grandchatoffline.model.MeshConst
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class BtClassicHandshakeManager(
    private val ctx: Context,
    private val buildPayloadJson: () -> String,
    private val onHandshakeReceived: (json: String) -> Unit
) {
    private val uuid = UUID.fromString(MeshConst.UUID_SERVICE)
    private val btManager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val running = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool()
    private var serverSocket: BluetoothServerSocket? = null

    fun hasConnectPerm(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    else true

    @SuppressLint("MissingPermission")
    fun getBondedDevices(): List<BluetoothDevice> {
        val adapter = btManager?.adapter ?: return emptyList()
        return if (adapter.isEnabled && hasConnectPerm()) adapter.bondedDevices?.toList() ?: emptyList() else emptyList()
    }

    @SuppressLint("MissingPermission")
    fun startServer() {
        val adapter = btManager?.adapter ?: return
        if (!adapter.isEnabled || !hasConnectPerm() || !running.compareAndSet(false, true)) return
        pool.execute {
            while (running.get()) {
                try {
                    val srv = adapter.listenUsingRfcommWithServiceRecord("GrandChatOffline", uuid)
                    serverSocket = srv
                    val sock = srv.accept()
                    runCatching { srv.close() }
                    sock.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.inputStream))
                        PrintWriter(s.outputStream, true).println(buildPayloadJson())
                        reader.readLine()?.takeIf { it.isNotBlank() }?.let(onHandshakeReceived)
                    }
                } catch (_: Exception) { try { Thread.sleep(3000) } catch (_: InterruptedException) { break } }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun sendHandshakeTo(device: BluetoothDevice, onDone: (Boolean, String) -> Unit) {
        if (!hasConnectPerm()) { onDone(false, "Izin BLUETOOTH_CONNECT belum diberikan"); return }
        pool.execute {
            try {
                runCatching { btManager?.adapter?.cancelDiscovery() }
                device.createRfcommSocketToServiceRecord(uuid).use { s ->
                    s.connect()
                    val reader = BufferedReader(InputStreamReader(s.inputStream))
                    PrintWriter(s.outputStream, true).println(buildPayloadJson())
                    val reply = reader.readLine()
                    if (!reply.isNullOrBlank()) { onHandshakeReceived(reply); onDone(true, "Handshake Bluetooth sukses — beralih ke Wi-Fi") }
                    else onDone(false, "Perangkat tidak membalas handshake")
                }
            } catch (e: Exception) { onDone(false, "Gagal konek BT: ${e.message}") }
        }
    }

    fun stop() { running.set(false); runCatching { serverSocket?.close() }; pool.shutdownNow() }
}
