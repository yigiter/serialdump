package com.bytedump.app

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var stateText: TextView
    private lateinit var fileSizeText: TextView
    private lateinit var exactBytesText: TextView
    private lateinit var filePathText: TextView
    private lateinit var baudSpinner: Spinner
    private lateinit var dataBitsSpinner: Spinner
    private lateinit var paritySpinner: Spinner
    private lateinit var stopBitsSpinner: Spinner
    private lateinit var pickFileButton: Button
    private lateinit var actionButton: Button

    private data class SerialParams(
        val baudRate: Int,
        val dataBits: Int,
        val stopBits: Int,
        val parity: Int
    )

    private var selectedUri: Uri? = null
    private var pendingParams: SerialParams? = null
    private val numberFmt = NumberFormat.getIntegerInstance(Locale.US)

    private val baudRates = listOf(
        9600, 19200, 38400, 57600, 115200, 230400,
        460800, 921600, 1000000, 1500000, 2000000, 3000000
    )

    private val dataBitOptions = listOf(
        "8" to UsbSerialPort.DATABITS_8,
        "7" to UsbSerialPort.DATABITS_7,
        "6" to UsbSerialPort.DATABITS_6,
        "5" to UsbSerialPort.DATABITS_5
    )

    private val parityOptions = listOf(
        "None" to UsbSerialPort.PARITY_NONE,
        "Even" to UsbSerialPort.PARITY_EVEN,
        "Odd" to UsbSerialPort.PARITY_ODD,
        "Mark" to UsbSerialPort.PARITY_MARK,
        "Space" to UsbSerialPort.PARITY_SPACE
    )

    private val stopBitOptions = listOf(
        "1" to UsbSerialPort.STOPBITS_1,
        "1.5" to UsbSerialPort.STOPBITS_1_5,
        "2" to UsbSerialPort.STOPBITS_2
    )

    private val createDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            selectedUri = uri
            filePathText.text = uri.lastPathSegment ?: "Selected file"
        }
    }

    private val legacyStoragePermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val params = pendingParams ?: return@registerForActivityResult
        if (granted) {
            requestUsbAndStart(params)
        } else {
            pendingParams = null
            stateText.text = "Storage permission required on Android 8–9"
        }
    }

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            val params = pendingParams ?: return
            pendingParams = null
            if (granted) {
                launchCaptureService(params)
            } else {
                stateText.text = "USB permission denied"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        stateText = findViewById(R.id.stateText)
        fileSizeText = findViewById(R.id.fileSizeText)
        exactBytesText = findViewById(R.id.exactBytesText)
        filePathText = findViewById(R.id.filePathText)
        baudSpinner = findViewById(R.id.baudSpinner)
        dataBitsSpinner = findViewById(R.id.dataBitsSpinner)
        paritySpinner = findViewById(R.id.paritySpinner)
        stopBitsSpinner = findViewById(R.id.stopBitsSpinner)
        pickFileButton = findViewById(R.id.pickFileButton)
        actionButton = findViewById(R.id.actionButton)

        baudSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            baudRates.map { "$it bps" }
        )
        baudSpinner.setSelection(baudRates.indexOf(115200))

        dataBitsSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            dataBitOptions.map { it.first }
        )
        dataBitsSpinner.setSelection(0) // Default: 8 data bits

        paritySpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            parityOptions.map { it.first }
        )
        paritySpinner.setSelection(0) // Default: None

        stopBitsSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            stopBitOptions.map { it.first }
        )
        stopBitsSpinner.setSelection(0) // Default: 1 stop bit

        pickFileButton.setOnClickListener {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            createDocumentLauncher.launch("serial_dump_${stamp}.bin")
        }

        actionButton.setOnClickListener {
            if (CaptureService.latestSnapshot.state == CaptureService.CaptureState.RECORDING) {
                startService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
            } else {
                requestUsbAndStart(readSelectedParams())
            }
        }

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbPermissionReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(usbPermissionReceiver, filter)
        }
    }

    override fun onStart() {
        super.onStart()
        CaptureService.listener = { snap -> runOnUiThread { render(snap) } }
        render(CaptureService.latestSnapshot)
    }

    override fun onStop() {
        CaptureService.listener = null
        super.onStop()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(usbPermissionReceiver)
        } catch (_: IllegalArgumentException) {
        }
        super.onDestroy()
    }

    private fun readSelectedParams(): SerialParams {
        val baudIdx = baudSpinner.selectedItemPosition.coerceIn(0, baudRates.lastIndex)
        val dataIdx = dataBitsSpinner.selectedItemPosition.coerceIn(0, dataBitOptions.lastIndex)
        val stopIdx = stopBitsSpinner.selectedItemPosition.coerceIn(0, stopBitOptions.lastIndex)
        val parityIdx = paritySpinner.selectedItemPosition.coerceIn(0, parityOptions.lastIndex)
        return SerialParams(
            baudRate = baudRates[baudIdx],
            dataBits = dataBitOptions[dataIdx].second,
            stopBits = stopBitOptions[stopIdx].second,
            parity = parityOptions[parityIdx].second
        )
    }

    private fun setControlsEnabled(enabled: Boolean) {
        baudSpinner.isEnabled = enabled
        dataBitsSpinner.isEnabled = enabled
        paritySpinner.isEnabled = enabled
        stopBitsSpinner.isEnabled = enabled
        pickFileButton.isEnabled = enabled
    }

    private fun requestUsbAndStart(params: SerialParams) {
        if (selectedUri == null && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val hasPerm = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasPerm) {
                pendingParams = params
                legacyStoragePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                return
            }
        }

        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        if (drivers.isEmpty()) {
            stateText.text = "No USB serial device detected"
            return
        }
        val device: UsbDevice = drivers[0].device
        if (usbManager.hasPermission(device)) {
            launchCaptureService(params)
        } else {
            pendingParams = params
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            // Explicit package is required on Android 14+ (API 34+) when using FLAG_MUTABLE
            val explicitPermIntent = Intent(ACTION_USB_PERMISSION).apply {
                setPackage(packageName)
            }
            val permIntent = PendingIntent.getBroadcast(
                this,
                0,
                explicitPermIntent,
                flags
            )
            try {
                usbManager.requestPermission(device, permIntent)
            } catch (e: Exception) {
                pendingParams = null
                stateText.text = e.message ?: "Failed to request USB permission"
            }
        }
    }

    private fun launchCaptureService(params: SerialParams) {
        val intent = Intent(this, CaptureService::class.java).apply {
            action = CaptureService.ACTION_START
            putExtra(CaptureService.EXTRA_BAUD_RATE, params.baudRate)
            putExtra(CaptureService.EXTRA_DATA_BITS, params.dataBits)
            putExtra(CaptureService.EXTRA_STOP_BITS, params.stopBits)
            putExtra(CaptureService.EXTRA_PARITY, params.parity)
            putExtra(CaptureService.EXTRA_REPORT_INTERVAL_MS, 500L)
            selectedUri?.let { putExtra(CaptureService.EXTRA_OUTPUT_URI, it.toString()) }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            // Use a chosen file once, so the next capture cannot overwrite it.
            selectedUri = null
        } catch (e: Exception) {
            stateText.text = e.message ?: "Failed to start capture service"
        }
    }

    private fun render(snap: CaptureService.CaptureSnapshot) {
        fileSizeText.text = CaptureService.formatSize(snap.bytesWritten)
        val droppedNote = if (snap.droppedBytes > 0) " · Dropped: ${numberFmt.format(snap.droppedBytes)} B" else ""
        exactBytesText.text = "${numberFmt.format(snap.bytesWritten)} bytes${droppedNote}"
        if (snap.fileLabel.isNotBlank()) {
            filePathText.text = snap.fileLabel
        }

        when (snap.state) {
            CaptureService.CaptureState.IDLE -> {
                stateText.text = "Idle"
                actionButton.text = "Start Capture"
                setControlsEnabled(true)
            }
            CaptureService.CaptureState.RECORDING -> {
                stateText.text = "Recording"
                actionButton.text = "Stop & Flush File"
                setControlsEnabled(false)
            }
            CaptureService.CaptureState.SAVED -> {
                stateText.text = "Saved"
                actionButton.text = "Start Capture"
                setControlsEnabled(true)
            }
            CaptureService.CaptureState.ERROR -> {
                stateText.text = snap.error ?: "Error"
                actionButton.text = "Start Capture"
                setControlsEnabled(true)
            }
        }
    }

    companion object {
        private const val ACTION_USB_PERMISSION = "com.bytedump.app.USB_PERMISSION"
    }
}
