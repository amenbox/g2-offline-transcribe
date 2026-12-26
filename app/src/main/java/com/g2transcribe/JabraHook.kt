package com.g2transcribe

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat

/**
 * Investigation build: a Jabra speakerphone keeps its microphones off (white ring) until the
 * host says a call has started, which meeting apps do over USB HID by setting the "Off-Hook"
 * LED. This does the same, so no button press is needed. It reads the device's HID report
 * descriptor to find where the Off-Hook and Mute fields are, then sends one output report.
 */
class JabraHook(private val context: Context) {

    private val usb = context.getSystemService(UsbManager::class.java)
    private var connection: UsbDeviceConnection? = null
    private var hidInterface: UsbInterface? = null
    private var receiver: BroadcastReceiver? = null
    private var wantOffHook = false

    private data class Field(val reportId: Int, val bitOffset: Int, val bits: Int, val page: Int, val usage: Int)

    /** Asks for USB access the first time, then tells the Jabra a call has started. */
    fun startCall() {
        wantOffHook = true
        val device = findJabra() ?: run { MicTrace.event("HID: JabraのUSB機器が見つからない"); return }
        if (usb.hasPermission(device)) { send(device, offHook = true); return }
        MicTrace.event("HID: USBの使用許可を求める")
        val action = "${context.packageName}.USB_PERMISSION"
        if (receiver == null) {
            receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    MicTrace.event("HID: 使用許可 ${if (granted) "OK" else "拒否"}")
                    if (granted && wantOffHook) findJabra()?.let { send(it, offHook = true) }
                }
            }
            ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        val intent = Intent(action).setPackage(context.packageName)
        usb.requestPermission(device, PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_MUTABLE))
    }

    /** Ends the call so the ring goes back to white, and lets go of the device. */
    fun endCall() {
        wantOffHook = false
        receiver?.let { try { context.unregisterReceiver(it) } catch (_: Exception) {} }
        receiver = null
        findJabra()?.takeIf { usb.hasPermission(it) && connection != null }?.let { send(it, offHook = false) }
        try { hidInterface?.let { connection?.releaseInterface(it) } } catch (_: Exception) {}
        connection?.close()
        connection = null
        hidInterface = null
    }

    private fun findJabra(): UsbDevice? = usb.deviceList.values.firstOrNull { it.vendorId == JABRA_VENDOR }

    private fun send(device: UsbDevice, offHook: Boolean) {
        try {
            val iface = (0 until device.interfaceCount).map { device.getInterface(it) }
                .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_HID }
                ?: run { MicTrace.event("HID: HIDの口がない"); return }
            val conn = connection ?: usb.openDevice(device)?.also { connection = it }
                ?: run { MicTrace.event("HID: 開けない"); return }
            if (hidInterface == null) {
                // The kernel's HID driver holds the interface; take it over to talk to it.
                if (!conn.claimInterface(iface, true)) { MicTrace.event("HID: 口を確保できない"); return }
                hidInterface = iface
            }
            val desc = ByteArray(1024)
            val n = conn.controlTransfer(0x81, 0x06, 0x2200, iface.id, desc, desc.size, 1000)
            if (n <= 0) { MicTrace.event("HID: 記述子を読めない ($n)"); return }
            val fields = parseOutputs(desc.copyOf(n))
            MicTrace.event("HID: 記述子 ${n}バイト、出力 ${fields.size}項目: " +
                fields.joinToString { "id${it.reportId}@${it.bitOffset} ${"%02x".format(it.page)}:${"%02x".format(it.usage)}" })
            val hook = fields.firstOrNull { it.page == 0x08 && it.usage == 0x17 }   // LED: Off-Hook
                ?: fields.firstOrNull { it.page == 0x0B && it.usage == 0x20 }      // Telephony: Hook Switch
                ?: run { MicTrace.event("HID: 通話の項目が見つからない"); return }
            val reportBits = fields.filter { it.reportId == hook.reportId }.maxOf { it.bitOffset + it.bits }
            val prefix = if (hook.reportId != 0) 1 else 0
            val report = ByteArray(prefix + (reportBits + 7) / 8)
            if (prefix == 1) report[0] = hook.reportId.toByte()
            if (offHook) setBit(report, prefix, hook.bitOffset)
            // Mute LED stays 0: unmuted.
            val sent = conn.controlTransfer(0x21, 0x09, (2 shl 8) or hook.reportId, iface.id, report, report.size, 1000)
            MicTrace.event("HID: ${if (offHook) "通話開始" else "通話終了"}を送信 ${report.joinToString(" ") { "%02x".format(it) }} → $sent")
            if (sent < 0) {
                val out = (0 until iface.endpointCount).map { iface.getEndpoint(it) }
                    .firstOrNull { it.direction == UsbConstants.USB_DIR_OUT }
                if (out != null) MicTrace.event("HID: 別経路で送信 → ${conn.bulkTransfer(out, report, report.size, 1000)}")
            }
        } catch (e: Exception) {
            MicTrace.event("HID: 失敗 ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun setBit(buf: ByteArray, start: Int, bit: Int) {
        val i = start + bit / 8
        buf[i] = (buf[i].toInt() or (1 shl (bit % 8))).toByte()
    }

    /** The output fields of a HID report descriptor, one per usage. */
    private fun parseOutputs(d: ByteArray): List<Field> {
        val out = mutableListOf<Field>()
        val offsets = mutableMapOf<Int, Int>()
        var page = 0; var size = 0; var count = 0; var reportId = 0
        val stack = ArrayDeque<IntArray>()
        val usages = mutableListOf<Int>()
        var usageMin = -1; var usageMax = -1
        var i = 0
        while (i < d.size) {
            val prefix = d[i].toInt() and 0xff
            if (prefix == 0xfe) { i += 3 + (d.getOrNull(i + 1)?.toInt()?.and(0xff) ?: 0); continue }
            val len = when (prefix and 3) { 3 -> 4; else -> prefix and 3 }
            var v = 0
            for (k in 0 until len) v = v or ((d.getOrNull(i + 1 + k)?.toInt()?.and(0xff) ?: 0) shl (8 * k))
            val type = (prefix shr 2) and 3
            val tag = prefix shr 4
            when (type) {
                1 -> when (tag) { // global
                    0 -> page = v
                    7 -> size = v
                    8 -> reportId = v
                    9 -> count = v
                    10 -> stack.addLast(intArrayOf(page, size, count, reportId))
                    11 -> stack.removeLastOrNull()?.let { page = it[0]; size = it[1]; count = it[2]; reportId = it[3] }
                }
                2 -> when (tag) { // local
                    0 -> usages.add(v)
                    1 -> usageMin = v
                    2 -> usageMax = v
                }
                0 -> { // main
                    if (tag == 9 || tag == 8 || tag == 11) {
                        val list = usages.toMutableList()
                        if (usageMin >= 0 && usageMax >= usageMin) for (u in usageMin..usageMax) list.add(u)
                        val key = tag * 1000 + reportId
                        var off = offsets[key] ?: 0
                        for (f in 0 until count) {
                            val u = if (list.isEmpty()) 0 else list[minOf(f, list.size - 1)]
                            val p = if (len == 4 && u > 0xffff) u shr 16 else page
                            val isConst = (v and 1) != 0
                            if (tag == 9 && !isConst && list.isNotEmpty()) out.add(Field(reportId, off, size, p, u and 0xffff))
                            off += size
                        }
                        offsets[key] = off
                    }
                    usages.clear(); usageMin = -1; usageMax = -1
                }
            }
            i += 1 + len
        }
        return out
    }

    companion object { private const val JABRA_VENDOR = 0x0B0E }
}
