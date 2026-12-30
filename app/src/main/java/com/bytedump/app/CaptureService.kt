package com.bytedump.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

/**
 * High-speed raw USB serial byte dumper service.
 *
 * Architecture:
 * 1. USB Reader Thread (THREAD_PRIORITY_URGENT_AUDIO)
 *    Reuses a single 64 KiB scratch ByteArray, calling UsbSerialPort.read()
 *    in a tight loop and copying exact untouched bytes into a pre-allocated
 *    16 MiB SPSC ByteRingBuffer. Never touches disk or UI.
 * 2. Disk Writer Thread (THREAD_PRIORITY_DEFAULT)
 *    Drains contiguous spans directly from the circular buffer backing array
 *    into a raw FileOutputStream with zero intermediate copies and zero GC churn.
 * 3. Periodic Reporter (Main Looper Handler, default 500 ms)
 *    Reads AtomicLong counters and notifies the UI and notification shade.
 */
class CaptureService : Service() {

    private val running = AtomicBoolean(false)
    private val bytesWritten = AtomicLong(0L)
    @Volatile
    private var ringBuffer: ByteRingBuffer? = null

    @Volatile
    private var activePort: UsbSerialPort? = null
    @Volatile
    private var activePfd: ParcelFileDescriptor? = null
    @Volatile
    private var activeMediaStoreUri: Uri? = null
    @Volatile
    private var outputFileLabel: String = ""
    @Volatile
    private var writerThreadRef: Thread? = null
    @Volatile
    private var readerThreadRef: Thread? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var reportIntervalMs: Long = 500L
    private val mainHandler = Handler(Looper.getMainLooper())

    private val statusReporter = object : Runnable {
        override fun run() {
            if (!running.get()) return
            val rb = ringBuffer
            val dropped = rb?.droppedBytes() ?: 0L
            val buffered = rb?.usedBytes() ?: 0
            val capturedTotal = bytesWritten.get() + buffered

            updateNotification(capturedTotal, dropped)
            emitSnapshot(
                state = CaptureState.RECORDING,
                bytesWritten = capturedTotal,
                droppedBytes = dropped,
                bufferedBytes = buffered,
                fileLabel = outputFileLabel,
                error = null
            )
            mainHandler.postDelayed(this, reportIntervalMs)
        }
    }

    private val usbDetachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                stopCaptureAndFinish("USB device detached")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbDetachReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(usbDetachReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (running.get()) return START_NOT_STICKY
                val baudRate = intent.getIntExtra(EXTRA_BAUD_RATE, 115200)
                val dataBits = intent.getIntExtra(EXTRA_DATA_BITS, UsbSerialPort.DATABITS_8)
                val stopBits = intent.getIntExtra(EXTRA_STOP_BITS, UsbSerialPort.STOPBITS_1)
                val parity = intent.getIntExtra(EXTRA_PARITY, UsbSerialPort.PARITY_NONE)
                reportIntervalMs = intent.getLongExtra(EXTRA_REPORT_INTERVAL_MS, 500L).coerceIn(200L, 5000L)
                val targetUriString = intent.getStringExtra(EXTRA_OUTPUT_URI)
                val targetUri = targetUriString?.let { Uri.parse(it) }

                if (!startForegroundWithCompat("Opening USB serial port...")) {
                    failAndStop("Android blocked foreground USB service. Ensure the USB device is connected and permitted.")
                    return START_NOT_STICKY
                }
                startCapture(baudRate, dataBits, stopBits, parity, targetUri)
            }
            ACTION_STOP -> {
                stopCaptureAndFinish(null)
            }
            else -> {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startCapture(
        baudRate: Int,
        dataBits: Int,
        stopBits: Int,
        parity: Int,
        targetUri: Uri?
    ) {
        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        if (drivers.isEmpty()) {
            failAndStop("No supported USB serial adapter found.")
            return
        }

        val driver = drivers[0]
        if (driver.ports.isEmpty()) {
            failAndStop("USB serial adapter exposes no serial ports.")
            return
        }
        val device: UsbDevice = driver.device
        if (!usbManager.hasPermission(device)) {
            failAndStop("USB permission not granted.")
            return
        }

        val connection = usbManager.openDevice(device)
        if (connection == null) {
            failAndStop("Failed to open USB device connection.")
            return
        }

        // 1. Pre-allocate ring buffer and open destination file BEFORE opening USB port
        //    so zero bytes are lost in the adapter's ~512-byte FIFO when DTR/RTS go high.
        val rb = allocateRingBuffer()
        if (rb == null) {
            failAndStop("Out of memory allocating capture ring buffer.")
            return
        }

        val fos: FileOutputStream
        try {
            if (targetUri != null) {
                val pfd = openWritableDescriptor(targetUri, "wt")
                    ?: throw IOException("Unable to open destination file descriptor.")
                activePfd = pfd
                activeMediaStoreUri = null
                fos = FileOutputStream(pfd.fileDescriptor)
                outputFileLabel = targetUri.lastPathSegment ?: "selected_file.bin"
            } else {
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val fileName = "serial_dump_${stamp}.bin"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                        put(
                            MediaStore.Downloads.RELATIVE_PATH,
                            "${Environment.DIRECTORY_DOWNLOADS}/ByteDump"
                        )
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val mediaUri = contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        values
                    ) ?: throw IOException("Unable to create file in Downloads/ByteDump/.")
                    val pfd = openWritableDescriptor(mediaUri, "w")
                        ?: run {
                            try {
                                contentResolver.delete(mediaUri, null, null)
                            } catch (_: Exception) {
                            }
                            throw IOException("Unable to open MediaStore file descriptor.")
                        }
                    activeMediaStoreUri = mediaUri
                    activePfd = pfd
                    fos = FileOutputStream(pfd.fileDescriptor)
                    outputFileLabel = "Downloads/ByteDump/${fileName}"
                } else {
                    @Suppress("DEPRECATION")
                    val downloadsDir = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS
                    )
                    val dir = File(downloadsDir, "ByteDump")
                    if (!dir.exists() && !dir.mkdirs()) {
                        throw IOException("Unable to create Downloads/ByteDump/ directory.")
                    }
                    val file = File(dir, fileName)
                    activeMediaStoreUri = null
                    fos = FileOutputStream(file, false)
                    outputFileLabel = "Downloads/ByteDump/${fileName}"
                }
            }
        } catch (e: Exception) {
            cleanupFailedFileOpen()
            failAndStop(e.message ?: "Failed to open output file.")
            return
        }

        val port = driver.ports[0]
        try {
            port.open(connection)
            port.setParameters(baudRate, dataBits, stopBits, parity)
            try {
                port.dtr = true
            } catch (_: Exception) {
            }
            try {
                port.rts = true
            } catch (_: Exception) {
            }
        } catch (e: Exception) {
            try {
                fos.close()
            } catch (_: IOException) {
            }
            cleanupFailedFileOpen()
            safeClosePort(port)
            failAndStop(e.message ?: "Failed to open serial port.")
            return
        }

        ringBuffer = rb
        activePort = port
        rb.reset()
        bytesWritten.set(0L)
        running.set(true)
        acquireWakeLock()

        // 1. Dedicated Disk Writer Thread: drains ring buffer directly into FileOutputStream.
        val writerThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
            } catch (_: Throwable) {
            }
            try {
                while (running.get() || rb.usedBytes() > 0) {
                    val flushed = rb.drainTo(fos)
                    if (flushed > 0) {
                        bytesWritten.addAndGet(flushed.toLong())
                    } else if (running.get()) {
                        // Brief park avoids busy-spinning while keeping wake latency low.
                        LockSupport.parkNanos(1_000_000L) // 1 ms
                    }
                }
                fos.flush()
                try {
                    fos.fd.sync()
                } catch (_: IOException) {
                    // Some virtual SAF descriptors do not support fsync
                }
            } catch (e: Exception) {
                if (running.getAndSet(false)) {
                    emitSnapshot(
                        state = CaptureState.ERROR,
                        bytesWritten = bytesWritten.get(),
                        droppedBytes = rb.droppedBytes(),
                        bufferedBytes = rb.usedBytes(),
                        fileLabel = outputFileLabel,
                        error = e.message ?: "Disk write failure"
                    )
                }
            } finally {
                try {
                    fos.close()
                } catch (_: IOException) {
                }
                try {
                    activePfd?.close()
                } catch (_: IOException) {
                }
                activePfd = null
                publishMediaStoreEntry()
            }
        }, "ByteDump-DiskWriter").apply {
            isDaemon = false
            start()
        }
        writerThreadRef = writerThread

        // 2. High-Priority USB Reader Thread: uses timeout = 0 (UsbRequest path in
        //    usb-serial-for-android) to avoid bulkTransfer short-timeout data loss, with
        //    a single reused endpoint-aligned scratch buffer <= 16 KiB.
        val readBufferSize = computeReadBufferSize(port, baudRate)
        val readerThread = Thread({
            // URGENT_AUDIO gives deterministic scheduling priority without requiring root.
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Throwable) {
            }
            val scratch = ByteArray(readBufferSize)

            try {
                while (running.get()) {
                    // timeout = 0 switches CommonUsbSerialPort.read() to UsbRequest/requestWait(),
                    // eliminating the Android bulkTransfer() timeout packet-loss bug.
                    val count = port.read(scratch, READ_TIMEOUT_MS)
                    if (count > 0) {
                        rb.write(scratch, 0, count)
                        LockSupport.unpark(writerThread)
                    }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    emitSnapshot(
                        state = CaptureState.ERROR,
                        bytesWritten = bytesWritten.get(),
                        droppedBytes = rb.droppedBytes(),
                        bufferedBytes = rb.usedBytes(),
                        fileLabel = outputFileLabel,
                        error = e.message ?: "USB read error"
                    )
                }
            } finally {
                running.set(false)
                LockSupport.unpark(writerThread)
                safeClosePort(port)
                activePort = null
                // Wait for writer thread to flush remaining ring buffer bytes cleanly.
                try {
                    writerThread.join(10000L)
                } catch (_: InterruptedException) {
                }
                mainHandler.post {
                    mainHandler.removeCallbacks(statusReporter)
                    releaseWakeLock()
                    emitSnapshot(
                        state = CaptureState.SAVED,
                        bytesWritten = bytesWritten.get(),
                        droppedBytes = rb.droppedBytes(),
                        bufferedBytes = 0,
                        fileLabel = outputFileLabel,
                        error = null
                    )
                    ringBuffer = null
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }, "ByteDump-UsbReader").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        readerThreadRef = readerThread

        mainHandler.removeCallbacks(statusReporter)
        mainHandler.postDelayed(statusReporter, reportIntervalMs)
        emitSnapshot(
            state = CaptureState.RECORDING,
            bytesWritten = 0L,
            droppedBytes = 0L,
            bufferedBytes = 0,
            fileLabel = outputFileLabel,
            error = null
        )
    }

    private fun allocateRingBuffer(): ByteRingBuffer? {
        val candidates = intArrayOf(
            ByteRingBuffer.DEFAULT_CAPACITY_BYTES, // 16 MiB
            8 * 1024 * 1024,                       // 8 MiB
            4 * 1024 * 1024,                       // 4 MiB
            1 * 1024 * 1024                        // 1 MiB
        )
        for (size in candidates) {
            try {
                return ByteRingBuffer(size)
            } catch (_: OutOfMemoryError) {
                // Retry with a smaller flat buffer on memory-constrained devices
            }
        }
        return null
    }

    private fun computeReadBufferSize(port: UsbSerialPort, baudRate: Int): Int {
        val maxPkt = try {
            port.readEndpoint?.maxPacketSize?.takeIf { it > 0 } ?: 64
        } catch (_: Exception) {
            64
        }
        val multiplier = if (baudRate >= 460800) 16 else 1
        val aligned = maxPkt * multiplier
        return minOf(MAX_USB_READ_BYTES, aligned)
    }

    private fun cleanupFailedFileOpen() {
        activeMediaStoreUri?.let {
            try {
                contentResolver.delete(it, null, null)
            } catch (_: Exception) {
            }
            activeMediaStoreUri = null
        }
        try {
            activePfd?.close()
        } catch (_: IOException) {
        }
        activePfd = null
    }

    private fun openWritableDescriptor(uri: Uri, preferredMode: String): ParcelFileDescriptor? {
        val fallbackMode = if (preferredMode == "w") "wt" else "w"
        return try {
            contentResolver.openFileDescriptor(uri, preferredMode)
                ?: contentResolver.openFileDescriptor(uri, fallbackMode)
        } catch (_: Exception) {
            try {
                contentResolver.openFileDescriptor(uri, fallbackMode)
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun stopCaptureAndFinish(reason: String?) {
        if (!running.getAndSet(false)) {
            if (reason != null) {
                emitSnapshot(
                    state = CaptureState.IDLE,
                    bytesWritten = bytesWritten.get(),
                    droppedBytes = ringBuffer?.droppedBytes() ?: 0L,
                    bufferedBytes = 0,
                    fileLabel = outputFileLabel,
                    error = reason
                )
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        // Closing the port immediately unblocks port.read(scratch, 0) / requestWait().
        safeClosePort(activePort)
        writerThreadRef?.let { LockSupport.unpark(it) }
    }

    private fun failAndStop(message: String) {
        emitSnapshot(
            state = CaptureState.ERROR,
            bytesWritten = 0L,
            droppedBytes = 0L,
            bufferedBytes = 0,
            fileLabel = outputFileLabel,
            error = message
        )
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    private fun safeClosePort(port: UsbSerialPort?) {
        try {
            port?.close()
        } catch (_: IOException) {
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ByteDump::CaptureWakeLock").apply {
            setReferenceCounted(false)
            acquire(12 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null
    }

    private fun startForegroundWithCompat(text: String): Boolean {
        val notification = buildNotification(text)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalStateException) {
            false
        }
    }

    private fun updateNotification(bytes: Long, dropped: Long) {
        try {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val suffix = if (dropped > 0) " · Dropped: ${formatSize(dropped)}" else ""
            mgr.notify(NOTIFICATION_ID, buildNotification("Captured: ${formatSize(bytes)}${suffix}"))
        } catch (_: SecurityException) {
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("ByteDump Recording")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "USB Serial Capture",
                NotificationManager.IMPORTANCE_LOW
            )
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.createNotificationChannel(channel)
        }
    }

    private fun emitSnapshot(
        state: CaptureState,
        bytesWritten: Long,
        droppedBytes: Long,
        bufferedBytes: Int,
        fileLabel: String,
        error: String?
    ) {
        latestSnapshot = CaptureSnapshot(
            state = state,
            bytesWritten = bytesWritten,
            droppedBytes = droppedBytes,
            bufferedBytes = bufferedBytes,
            bufferCapacityBytes = ringBuffer?.capacity ?: ByteRingBuffer.DEFAULT_CAPACITY_BYTES,
            fileLabel = fileLabel,
            error = error
        )
        listener?.invoke(latestSnapshot)
    }

    private fun publishMediaStoreEntry() {
        val uri = activeMediaStoreUri ?: return
        activeMediaStoreUri = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val publish = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                contentResolver.update(uri, publish, null, null)
            } catch (_: Exception) {
            }
        }
    }

    override fun onDestroy() {
        running.set(false)
        writerThreadRef?.let { LockSupport.unpark(it) }
        safeClosePort(activePort)
        mainHandler.removeCallbacks(statusReporter)
        releaseWakeLock()
        try {
            unregisterReceiver(usbDetachReceiver)
        } catch (_: IllegalArgumentException) {
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    enum class CaptureState { IDLE, RECORDING, SAVED, ERROR }

    data class CaptureSnapshot(
        val state: CaptureState = CaptureState.IDLE,
        val bytesWritten: Long = 0L,
        val droppedBytes: Long = 0L,
        val bufferedBytes: Int = 0,
        val bufferCapacityBytes: Int = ByteRingBuffer.DEFAULT_CAPACITY_BYTES,
        val fileLabel: String = "",
        val error: String? = null
    )

    companion object {
        const val ACTION_START = "com.bytedump.app.ACTION_START"
        const val ACTION_STOP = "com.bytedump.app.ACTION_STOP"
        const val EXTRA_BAUD_RATE = "baud_rate"
        const val EXTRA_DATA_BITS = "data_bits"
        const val EXTRA_STOP_BITS = "stop_bits"
        const val EXTRA_PARITY = "parity"
        const val EXTRA_REPORT_INTERVAL_MS = "report_interval_ms"
        const val EXTRA_OUTPUT_URI = "output_uri"

        private const val CHANNEL_ID = "bytedump_capture"
        private const val NOTIFICATION_ID = 42
        // Cap USB read request size to Android usbdevfs 16 KiB limit.
        private const val MAX_USB_READ_BYTES = 16 * 1024
        // 0 = infinite wait using UsbRequest/requestWait() in usb-serial-for-android
        // to prevent bulkTransfer() short-timeout packet loss.
        private const val READ_TIMEOUT_MS = 0

        @Volatile
        var latestSnapshot: CaptureSnapshot = CaptureSnapshot()
            private set

        @Volatile
        var listener: ((CaptureSnapshot) -> Unit)? = null

        fun formatSize(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            val units = arrayOf("KiB", "MiB", "GiB", "TiB")
            var v = bytes.toDouble() / 1024.0
            var idx = 0
            while (v >= 1024.0 && idx < units.lastIndex) {
                v /= 1024.0
                idx++
            }
            return String.format(Locale.US, "%.2f %s", v, units[idx])
        }
    }
}
