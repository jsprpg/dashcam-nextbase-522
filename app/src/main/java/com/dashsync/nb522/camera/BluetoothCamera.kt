package com.dashsync.nb522.camera

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** Appareil Bluetooth proposé dans la liste de sélection. */
data class BtDevice(val address: String, val name: String?, val rssi: Int?, val bonded: Boolean) {
    val looksLikeCamera: Boolean get() = name != null && NAME_HINTS.any { name.contains(it, ignoreCase = true) }

    companion object {
        val NAME_HINTS = listOf("nextbase", "nbdvr", "522", "NB-", "NB_")
    }
}

/** Résultat d'une connexion Bluetooth à la caméra : liaison ouverte + valeurs lues. */
class BtWake(
    val client: GattClient,
    val values: Map<UUID, ByteArray>,
) : AutoCloseable {
    /** Nom de réseau Wi-Fi annoncé par la caméra en Bluetooth, s'il y en a un. */
    val ssidHint: String?
        get() = values.values.map(::asciiOf).firstNotNullOfOrNull { s ->
            Regex("""(?i)(nextbase|nbdvr|522gw)[\w\- ]{0,24}""").find(s)?.value?.trim()
        }

    override fun close() = client.close()
}

internal fun asciiOf(b: ByteArray): String = b.map { if (it in 0x20..0x7e) it.toInt().toChar() else ' ' }.joinToString("").trim()
internal fun hexOf(b: ByteArray?): String = b?.take(64)?.joinToString("") { "%02x".format(it) } ?: "-"

/**
 * Accès Bluetooth LE à la caméra : liste des appareils (appairés + à proximité) pour que l'utilisateur choisisse
 * sa caméra, puis connexion à l'appareil choisi au début de chaque import (comme l'application officielle, qui
 * passe par le Bluetooth avant le Wi-Fi). La liaison reste ouverte pendant l'import.
 */
class BluetoothCamera(private val context: Context) {

    private val adapter: BluetoothAdapter? get() = context.getSystemService(BluetoothManager::class.java)?.adapter

    fun hasPermissions(): Boolean {
        val perms = if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        return perms.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    val isEnabled: Boolean get() = adapter?.isEnabled == true

    /** Appareils appairés puis découverts en BLE, mis à jour en continu tant que le flux est collecté. */
    @SuppressLint("MissingPermission")
    fun scan(): Flow<List<BtDevice>> = callbackFlow {
        val a = adapter
        if (a == null || !a.isEnabled) {
            trySend(emptyList()); close(); return@callbackFlow
        }
        val devices = LinkedHashMap<String, BtDevice>()
        runCatching { a.bondedDevices }.getOrNull()?.forEach { d -> devices[d.address] = BtDevice(d.address, d.name, null, true) }
        fun emit() = trySend(devices.values.sortedWith(compareByDescending<BtDevice> { it.looksLikeCamera }
            .thenByDescending { it.bonded }.thenByDescending { it.rssi ?: -200 }))
        emit()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) {
                val old = devices[r.device.address]
                val name = r.scanRecord?.deviceName ?: r.device.name ?: old?.name
                devices[r.device.address] = BtDevice(r.device.address, name, r.rssi, old?.bonded == true)
                emit()
            }
        }
        val scanner = a.bluetoothLeScanner
        scanner?.startScan(cb)
        awaitClose { runCatching { scanner?.stopScan(cb) } }
    }

    /**
     * Se connecte à la caméra choisie, lit les caractéristiques lisibles et s'abonne aux notifications.
     * Renvoie null si la caméra est hors de portée ou refuse la connexion.
     */
    @SuppressLint("MissingPermission")
    suspend fun wake(address: String, log: (String) -> Unit = {}): BtWake? {
        val a = adapter ?: return null.also { log("Pas de Bluetooth sur ce téléphone.") }
        if (!a.isEnabled) return null.also { log("Bluetooth désactivé.") }
        val device = runCatching { a.getRemoteDevice(address) }.getOrNull() ?: return null.also { log("Adresse Bluetooth invalide.") }
        val type = when (device.type) {
            BluetoothDevice.DEVICE_TYPE_LE -> "BLE"; BluetoothDevice.DEVICE_TYPE_CLASSIC -> "classique"
            BluetoothDevice.DEVICE_TYPE_DUAL -> "double (classique + BLE)"; else -> "inconnu"
        }
        val bond = when (device.bondState) { BluetoothDevice.BOND_BONDED -> "appairé"; BluetoothDevice.BOND_BONDING -> "appairage en cours"; else -> "non appairé" }
        log("Connexion Bluetooth à ${device.name ?: address} (type $type, $bond)…")
        // Si l'application officielle est déjà connectée à la caméra depuis ce téléphone, Android partage la même
        // liaison Bluetooth entre les deux applications : les deux restent connectées en même temps.
        val alreadyLinked = runCatching {
            context.getSystemService(BluetoothManager::class.java).getConnectedDevices(BluetoothProfile.GATT).any { it.address == device.address }
        }.getOrDefault(false)
        if (alreadyLinked) log("  Caméra déjà connectée à ce téléphone (application officielle ?) : liaison partagée.")
        var client: GattClient? = null
        val attempts = listOf(
            Triple(BluetoothDevice.TRANSPORT_LE, false, "BLE"),
            Triple(BluetoothDevice.TRANSPORT_AUTO, false, "auto"),
            Triple(BluetoothDevice.TRANSPORT_LE, true, "attente de la caméra"),
        )
        for ((transport, auto, label) in attempts) {
            client = GattClient.connect(context, device, timeoutMs = if (auto) 30_000 else 20_000, transport = transport, autoConnect = auto) { status ->
                log("  tentative $label : échec (statut GATT $status${gattStatusHint(status)})")
            }
            if (client != null) break
        }
        if (client == null) {
            log("Caméra Bluetooth injoignable : vérifiez qu'elle est allumée et à proximité. Si elle est connectée à un autre " +
                "téléphone, déconnectez-la de celui-ci (l'application officielle sur CE téléphone peut, elle, rester connectée).")
            return null
        }
        val services = client.discover()
        if (services == null) {
            log("Découverte des services Bluetooth échouée.")
            client.close()
            return null
        }
        val values = LinkedHashMap<UUID, ByteArray>()
        for (s in services) {
            log("Service ${s.uuid}")
            for (c in s.characteristics) {
                var line = "  Caract. ${c.uuid} [${props(c.properties)}]"
                if (c.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) {
                    val r = client.read(c)
                    line += when {
                        r == null -> " lecture: sans réponse"
                        r.status != BluetoothGatt.GATT_SUCCESS -> " lecture: statut ${r.status}"
                        else -> {
                            r.value?.let { values[c.uuid] = it }
                            " = ${hexOf(r.value)} \"${r.value?.let(::asciiOf).orEmpty()}\""
                        }
                    }
                }
                if (c.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
                    line += if (client.enableNotify(c)) " (notifications activées)" else " (abonnement refusé)"
                }
                log(line)
            }
        }
        return BtWake(client, values)
    }

    private fun gattStatusHint(status: Int) = when (status) {
        -1 -> " : délai dépassé, la caméra ne répond pas"
        8 -> " : délai de liaison dépassé"
        19 -> " : déconnecté par la caméra"
        133 -> " : erreur générique Android, caméra hors de portée ou occupée"
        else -> ""
    }

    private fun props(p: Int) = buildList {
        if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0) add("read")
        if (p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) add("write")
        if (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) add("writeNoResp")
        if (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) add("notify")
        if (p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) add("indicate")
    }.joinToString("|")
}

/** Client GATT minimal à base de coroutines (une opération à la fois, comme l'exige Android). */
@SuppressLint("MissingPermission")
class GattClient private constructor(
    private val gatt: BluetoothGatt,
    private val events: Channel<Event>,
    /** Notifications reçues de la caméra : (caractéristique, valeur). */
    val notifications: Channel<Pair<UUID, ByteArray>>,
) : AutoCloseable {

    sealed interface Event {
        data class State(val status: Int, val state: Int) : Event
        data class Services(val status: Int) : Event
        data class Read(val uuid: UUID, val value: ByteArray?, val status: Int) : Event
        data class DescriptorWrite(val uuid: UUID, val status: Int) : Event
    }

    private suspend fun <T : Event> await(cls: Class<T>, timeoutMs: Long, match: (T) -> Boolean = { true }): T? =
        withTimeoutOrNull(timeoutMs) {
            var found: T? = null
            while (found == null) {
                val e = events.receive()
                if (cls.isInstance(e) && match(cls.cast(e)!!)) found = cls.cast(e)
            }
            found
        }

    suspend fun discover(): List<BluetoothGattService>? {
        if (!gatt.discoverServices()) return null
        val e = await(Event.Services::class.java, 15_000) ?: return null
        return if (e.status == BluetoothGatt.GATT_SUCCESS) gatt.services else null
    }

    @Suppress("DEPRECATION")
    suspend fun read(c: BluetoothGattCharacteristic): Event.Read? {
        if (!gatt.readCharacteristic(c)) return null
        return await(Event.Read::class.java, 4_000) { it.uuid == c.uuid }
    }

    @Suppress("DEPRECATION")
    suspend fun enableNotify(c: BluetoothGattCharacteristic): Boolean {
        if (!gatt.setCharacteristicNotification(c, true)) return false
        val cccd = c.getDescriptor(CCCD) ?: return true
        val value = if (c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        val started = if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeDescriptor(cccd, value) == BluetoothGatt.GATT_SUCCESS
        } else {
            cccd.value = value
            gatt.writeDescriptor(cccd)
        }
        if (!started) return false
        return await(Event.DescriptorWrite::class.java, 4_000) { it.uuid == CCCD }?.status == BluetoothGatt.GATT_SUCCESS
    }

    override fun close() {
        runCatching { gatt.disconnect() }
        runCatching { gatt.close() }
    }

    companion object {
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        suspend fun connect(
            context: Context,
            device: BluetoothDevice,
            timeoutMs: Long = 20_000,
            transport: Int = BluetoothDevice.TRANSPORT_LE,
            autoConnect: Boolean = false,
            onFailure: (status: Int) -> Unit = {},
        ): GattClient? {
            val events = Channel<Event>(Channel.UNLIMITED)
            val notes = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)
            val cb = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                    events.trySend(Event.State(status, newState))
                }
                override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                    events.trySend(Event.Services(status))
                }
                @Deprecated("API < 33")
                @Suppress("DEPRECATION")
                override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                    events.trySend(Event.Read(c.uuid, c.value, status))
                }
                override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                    events.trySend(Event.Read(c.uuid, value, status))
                }
                override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                    events.trySend(Event.DescriptorWrite(d.uuid, status))
                }
                @Deprecated("API < 33")
                @Suppress("DEPRECATION")
                override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                    c.value?.let { notes.trySend(c.uuid to it) }
                }
                override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
                    notes.trySend(c.uuid to value)
                }
            }
            val gatt = device.connectGatt(context, autoConnect, cb, transport) ?: return null.also { onFailure(-2) }
            val client = GattClient(gatt, events, notes)
            val state = client.await(Event.State::class.java, timeoutMs) {
                it.state == BluetoothProfile.STATE_CONNECTED || it.state == BluetoothProfile.STATE_DISCONNECTED
            }
            if (state?.state != BluetoothProfile.STATE_CONNECTED) {
                onFailure(state?.status ?: -1)
                client.close()
                return null
            }
            return client
        }
    }
}
