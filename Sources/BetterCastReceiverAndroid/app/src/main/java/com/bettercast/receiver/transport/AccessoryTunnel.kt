package com.bettercast.receiver.transport

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android end of the CM USB accessory (AOA) tunnel — see docs/cm/AOA.md.
 *
 * The Mac side presents a local TCP socket; this side bridges it to the accessory's
 * bulk endpoints. OPEN/DATA/CLOSE on the USB link map one-to-one onto a socket to the
 * receiver's own port 127.0.0.1:51820, exactly as `adb forward` used to.
 *
 * Everything here is inert while no matching accessory is attached: [start] only
 * registers for attach/detach broadcasts and looks for CMST/BetterCast.
 */
object AccessoryTunnel {

    private const val TAG = "AOA"
    private const val ACTION_USB_PERMISSION = "com.bettercast.receiver.action.USB_PERMISSION"
    private const val MANUFACTURER = "CMST"
    private const val MODEL = "BetterCast"
    private const val SESSION_HOST = "127.0.0.1"
    private const val SESSION_PORT = 51820
    private const val CONNECT_TIMEOUT_MS = 2_000

    /** Accessory reads keep whole frames plus the odd partial one. */
    private const val USB_READ_BUFFER = 16_384

    /** One socket read becomes one DATA frame; the encoder splits anything larger. */
    private const val SOCKET_READ_BUFFER = AccessoryFraming.MAX_PAYLOAD

    private val lock = Any()
    private var appContext: Context? = null
    private var running = false
    private var link: Link? = null
    private var receiversRegistered = false
    private var detachReceiver: BroadcastReceiver? = null
    private var permissionReceiver: BroadcastReceiver? = null
    private var permissionPending = false
    private var pendingAccessory: UsbAccessory? = null

    // ---- public lifecycle ---------------------------------------------------

    /** Begin watching for the accessory. Safe to call repeatedly. */
    fun start(context: Context) {
        val ctx = context.applicationContext ?: return
        synchronized(lock) {
            if (!running) {
                appContext = ctx
                running = true
                Log.i(TAG, "started; looking for accessory $MANUFACTURER/$MODEL")
            } else {
                Log.i(TAG, "start requested while already running")
            }
            registerReceiversLocked(ctx)
            connectIfAttachedLocked(ctx, "start")
        }
    }

    /** Handle an attach intent, whether it arrived at onCreate or onNewIntent. */
    fun onAccessoryIntent(intent: Intent?) {
        if (intent == null || intent.action != UsbManager.ACTION_USB_ACCESSORY_ATTACHED) return
        val fromIntent = IntentCompat.getParcelableExtra(
            intent,
            UsbManager.EXTRA_ACCESSORY,
            UsbAccessory::class.java
        )
        synchronized(lock) {
            if (!running) {
                Log.w(TAG, "attach intent while stopped — ignored")
                return
            }
            val ctx = appContext ?: return
            val target = fromIntent?.takeIf { matches(it) } ?: findAccessory(ctx)
            if (target == null) {
                Log.i(TAG, "attach intent for a different accessory — ignored")
                return
            }
            handleAttachedLocked(ctx, target, "attach intent")
        }
    }

    /** Stop watching, close the session and release the accessory. */
    fun stop() {
        val old = synchronized(lock) {
            if (!running && link == null && !receiversRegistered) return
            running = false
            permissionPending = false
            pendingAccessory = null
            unregisterReceiversLocked()
            appContext = null
            val current = link
            link = null
            Log.i(TAG, "stopped")
            current
        }
        old?.shutdown()
    }

    // ---- attach / permission ------------------------------------------------

    private fun connectIfAttachedLocked(ctx: Context, reason: String) {
        val attached = findAccessory(ctx)
        if (attached == null) {
            Log.i(TAG, "no $MANUFACTURER/$MODEL accessory attached — waiting")
            return
        }
        handleAttachedLocked(ctx, attached, reason)
    }

    private fun handleAttachedLocked(ctx: Context, accessory: UsbAccessory, reason: String) {
        val current = link
        if (current != null && !current.closed && sameAccessory(current.accessory, accessory)) {
            Log.i(TAG, "accessory $MANUFACTURER/$MODEL already open ($reason)")
            return
        }
        val manager = ctx.getSystemService(Context.USB_SERVICE) as? UsbManager
        if (manager == null) {
            Log.w(TAG, "UsbManager unavailable")
            return
        }
        if (!manager.hasPermission(accessory)) {
            requestPermissionLocked(ctx, manager, accessory)
            return
        }
        openLocked(manager, accessory, reason)
    }

    private fun requestPermissionLocked(ctx: Context, manager: UsbManager, accessory: UsbAccessory) {
        if (permissionPending) {
            Log.i(TAG, "USB permission already requested — waiting for the user")
            return
        }
        permissionPending = true
        pendingAccessory = accessory
        val pendingIntent = PendingIntent.getBroadcast(
            ctx,
            0,
            Intent(ACTION_USB_PERMISSION).setPackage(ctx.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        try {
            Log.i(TAG, "requesting USB permission for $MANUFACTURER/$MODEL")
            manager.requestPermission(accessory, pendingIntent)
        } catch (e: Exception) {
            permissionPending = false
            pendingAccessory = null
            Log.w(TAG, "USB permission request failed", e)
        }
    }

    private fun openLocked(
        manager: UsbManager,
        accessory: UsbAccessory,
        reason: String
    ) {
        // A stale link from an earlier attach must not keep the accessory claimed.
        closeLinkLocked("replacing previous link")

        val descriptor = try {
            manager.openAccessory(accessory)
        } catch (e: Exception) {
            Log.w(TAG, "openAccessory failed", e)
            null
        }
        if (descriptor == null) {
            Log.w(TAG, "openAccessory returned null")
            return
        }
        try {
            val input = FileInputStream(descriptor.fileDescriptor)
            val output = FileOutputStream(descriptor.fileDescriptor)
            val opened = Link(accessory, descriptor, input, output)
            link = opened
            permissionPending = false
            pendingAccessory = null
            Log.i(TAG, "opened accessory $MANUFACTURER/$MODEL ($reason)")
            opened.start()
        } catch (e: Exception) {
            Log.w(TAG, "could not open accessory streams", e)
            runCatching { descriptor.close() }
        }
    }

    private fun closeLinkLocked(reason: String) {
        val old = link ?: return
        link = null
        Log.i(TAG, "closing link ($reason)")
        old.shutdown()
    }

    /** Called by a [Link] when its reader or writer can no longer use the accessory. */
    private fun linkFailed(failed: Link, reason: String) {
        val old = synchronized(lock) {
            if (link !== failed) return
            link = null
            permissionPending = false
            pendingAccessory = null
            Log.i(TAG, "link lost ($reason) — waiting for the next attach")
            failed
        }
        old.shutdown()
    }

    private fun onAccessoryDetached(detached: UsbAccessory?) {
        val old = synchronized(lock) {
            if (!running) return
            val current = link ?: return
            if (detached != null && !sameAccessory(current.accessory, detached)) return
            link = null
            permissionPending = false
            pendingAccessory = null
            Log.i(TAG, "accessory detached")
            current
        }
        old.shutdown()
    }

    private fun onPermissionResult(granted: Boolean, accessory: UsbAccessory?) {
        synchronized(lock) {
            if (!running) return
            permissionPending = false
            val target = accessory?.takeIf { matches(it) }
                ?: pendingAccessory
                ?: appContext?.let { findAccessory(it) }
            pendingAccessory = null
            if (target == null) {
                Log.w(TAG, "USB permission result without a matching accessory — ignored")
                return
            }
            val ctx = appContext ?: return
            val manager = ctx.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
            // The broadcast normally carries EXTRA_PERMISSION_GRANTED; querying the
            // manager as well keeps this working if that extra is ever absent.
            if (!granted && !manager.hasPermission(target)) {
                Log.w(TAG, "USB permission denied for $MANUFACTURER/$MODEL")
                return
            }
            Log.i(TAG, "USB permission granted")
            if (link != null) {
                Log.i(TAG, "accessory already open")
                return
            }
            openLocked(manager, target, "permission granted")
        }
    }

    // ---- receivers ----------------------------------------------------------

    private fun registerReceiversLocked(ctx: Context) {
        if (receiversRegistered) return

        val detach = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == UsbManager.ACTION_USB_ACCESSORY_DETACHED) {
                    onAccessoryDetached(
                        IntentCompat.getParcelableExtra(
                            intent,
                            UsbManager.EXTRA_ACCESSORY,
                            UsbAccessory::class.java
                        )
                    )
                }
            }
        }
        val permission = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != ACTION_USB_PERMISSION) return
                onPermissionResult(
                    intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false),
                    IntentCompat.getParcelableExtra(
                        intent,
                        UsbManager.EXTRA_ACCESSORY,
                        UsbAccessory::class.java
                    )
                )
            }
        }

        try {
            ContextCompat.registerReceiver(
                ctx,
                detach,
                IntentFilter(UsbManager.ACTION_USB_ACCESSORY_DETACHED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            ContextCompat.registerReceiver(
                ctx,
                permission,
                IntentFilter(ACTION_USB_PERMISSION),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (e: Exception) {
            Log.w(TAG, "could not register USB receivers", e)
            runCatching { ctx.unregisterReceiver(detach) }
            runCatching { ctx.unregisterReceiver(permission) }
            return
        }
        detachReceiver = detach
        permissionReceiver = permission
        receiversRegistered = true
    }

    private fun unregisterReceiversLocked() {
        if (!receiversRegistered) return
        val ctx = appContext
        if (ctx != null) {
            detachReceiver?.let { runCatching { ctx.unregisterReceiver(it) } }
            permissionReceiver?.let { runCatching { ctx.unregisterReceiver(it) } }
        }
        detachReceiver = null
        permissionReceiver = null
        receiversRegistered = false
    }

    // ---- helpers ------------------------------------------------------------

    private fun findAccessory(ctx: Context): UsbAccessory? {
        val manager = ctx.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
        return manager.accessoryList?.firstOrNull { matches(it) }
    }

    private fun matches(accessory: UsbAccessory): Boolean =
        accessory.manufacturer == MANUFACTURER && accessory.model == MODEL

    private fun sameAccessory(a: UsbAccessory, b: UsbAccessory): Boolean =
        a.manufacturer == b.manufacturer && a.model == b.model && a.serial == b.serial

    // ---- one open accessory -------------------------------------------------

    private class Link(
        val accessory: UsbAccessory,
        private val descriptor: ParcelFileDescriptor,
        private val inputStream: FileInputStream,
        private val outputStream: FileOutputStream
    ) {
        private val closedFlag = AtomicBoolean(false)
        private val writeLock = Any()
        private val sessionLock = Any()

        private var session: Socket? = null
        private var sessionOutput: OutputStream? = null

        val closed: Boolean get() = closedFlag.get()

        fun start() {
            val thread = Thread({ readerLoop() }, "aoa-usb-reader")
            thread.isDaemon = true
            thread.start()
        }

        // ---- USB -> sockets ---------------------------------------------

        private fun readerLoop() {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            } catch (e: Exception) {
                Log.w(TAG, "could not raise reader thread priority", e)
            }
            val decoder = AccessoryDecoder()
            val buffer = ByteArray(USB_READ_BUFFER)
            var reason = "accessory read ended"
            try {
                while (!closed) {
                    val count = inputStream.read(buffer)
                    if (count < 0) {
                        reason = "accessory closed the stream"
                        break
                    }
                    if (count == 0) continue
                    for (message in decoder.feed(buffer, 0, count)) {
                        if (closed) break
                        handleMessage(message)
                    }
                }
            } catch (e: IOException) {
                reason = "USB read failed: ${e.message}"
            } catch (e: Exception) {
                reason = "USB reader failed: ${e.message}"
            } finally {
                if (!closed) Log.w(TAG, reason)
                linkFailed(this, reason)
            }
        }

        private fun handleMessage(message: AccessoryMessage) {
            when (message.type) {
                AccessoryFraming.TYPE_OPEN -> {
                    Log.i(TAG, "OPEN — session to $SESSION_HOST:$SESSION_PORT")
                    openSession()
                }
                AccessoryFraming.TYPE_DATA -> writeToSession(message.payload)
                AccessoryFraming.TYPE_CLOSE -> {
                    Log.i(TAG, "CLOSE from Mac")
                    closeSession()
                }
                AccessoryFraming.TYPE_PING ->
                    writeAccessory(AccessoryFraming.encode(AccessoryFraming.TYPE_PONG, message.payload))
                AccessoryFraming.TYPE_PONG -> Unit // RTT probe reply; nothing to do
                else -> Log.w(
                    TAG,
                    "ignoring unknown frame type 0x%02x (%d bytes)".format(
                        message.type,
                        message.payload.size
                    )
                )
            }
        }

        private fun writeToSession(payload: ByteArray) {
            val target = synchronized(sessionLock) {
                session?.let { it to sessionOutput }
            }
            val socket = target?.first ?: return // DATA with no session is dropped
            val output = target.second ?: return
            try {
                output.write(payload)
                output.flush()
            } catch (e: IOException) {
                if (!closed) Log.w(TAG, "DATA write to receiver failed: ${e.message}")
                closeSessionIfCurrent(socket)
            }
        }

        private fun openSession() {
            // Only one session at a time: an OPEN replaces any existing one.
            closeSession()

            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(SESSION_HOST, SESSION_PORT), CONNECT_TIMEOUT_MS)
            } catch (e: IOException) {
                Log.w(TAG, "session connect to $SESSION_HOST:$SESSION_PORT failed: ${e.message}")
                runCatching { socket.close() }
                // Tell the Mac, or its stream connection waits on a session that never opened.
                writeAccessory(AccessoryFraming.encode(AccessoryFraming.TYPE_CLOSE))
                return
            }
            val output = try {
                socket.getOutputStream()
            } catch (e: IOException) {
                Log.w(TAG, "session output unavailable: ${e.message}")
                runCatching { socket.close() }
                return
            }

            val thread = Thread({ socketToUsb(socket) }, "aoa-socket-usb")
            thread.isDaemon = true
            synchronized(sessionLock) {
                if (closed) {
                    runCatching { socket.close() }
                    return
                }
                session = socket
                sessionOutput = output
            }
            thread.start()
            Log.i(TAG, "session open to $SESSION_HOST:$SESSION_PORT")
        }

        // ---- socket -> USB ---------------------------------------------

        private fun socketToUsb(socket: Socket) {
            val buffer = ByteArray(SOCKET_READ_BUFFER)
            var reason = "receiver closed the session"
            try {
                val input = socket.getInputStream()
                while (!closed && isCurrentSession(socket)) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    val chunk = if (count == buffer.size) buffer.copyOf() else buffer.copyOf(count)
                    for (write in AccessoryFraming.encodeDataWrites(chunk)) {
                        writeAccessory(write)
                        if (closed) break
                    }
                }
            } catch (e: IOException) {
                reason = "session read failed: ${e.message}"
            } finally {
                if (isCurrentSession(socket)) {
                    closeSessionIfCurrent(socket)
                    if (!closed) {
                        writeAccessory(AccessoryFraming.encode(AccessoryFraming.TYPE_CLOSE))
                        Log.i(TAG, "sent CLOSE to Mac ($reason)")
                    }
                }
            }
        }

        /** Every write to the accessory goes through [writeLock], so frames never interleave. */
        fun writeAccessory(encoded: ByteArray) {
            if (closed) return
            val error = synchronized(writeLock) {
                if (closed) return
                try {
                    outputStream.write(encoded)
                    outputStream.flush()
                    null
                } catch (e: IOException) {
                    e
                }
            }
            if (error != null) {
                Log.w(TAG, "USB write failed: ${error.message}")
                linkFailed(this, "USB write failed")
            }
        }

        // ---- session bookkeeping ---------------------------------------

        private fun isCurrentSession(socket: Socket): Boolean =
            synchronized(sessionLock) { session === socket }

        private fun closeSession() {
            val socket = synchronized(sessionLock) {
                val current = session
                session = null
                sessionOutput = null
                current
            } ?: return
            runCatching { socket.close() }
            Log.i(TAG, "session closed")
        }

        private fun closeSessionIfCurrent(socket: Socket) {
            val wasCurrent = synchronized(sessionLock) {
                if (session !== socket) return
                session = null
                sessionOutput = null
                true
            }
            if (wasCurrent) {
                runCatching { socket.close() }
                Log.i(TAG, "session closed")
            }
        }

        fun shutdown() {
            if (!closedFlag.compareAndSet(false, true)) return
            closeSession()
            runCatching { outputStream.close() }
                .onFailure { Log.w(TAG, "closing accessory output failed", it) }
            runCatching { inputStream.close() }
                .onFailure { Log.w(TAG, "closing accessory input failed", it) }
            runCatching { descriptor.close() }
                .onFailure { Log.w(TAG, "closing accessory descriptor failed", it) }
        }
    }
}
