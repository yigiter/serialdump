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
    private lateinit var pickFileButton: Button
    private lateinit var actionButton: Button

    private var selectedUri: Uri? = null
    private var pendingStartBaud: Int? = null
    private val numberFmt = NumberFormat.getIntegerInstance(Locale.US)

    private val baudRates = listOf(
        9600, 19200, 38400, 57600, 115200, 230400,
        460800, 921600, 1000000, 1500000, 2000000, 3000000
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
        val baud = pendingStartBaud ?: return@registerForActivityResult
        if (granted) {
            requestUsbAndStart(baud)
        } else {
            pendingStartBaud = null
            stateText.text = "Storage permission required on Android 8–9"
        }
    }

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            val baud = pendingStartBaud ?: return
            pendingStartBaud = null
            if (granted) {
                launchCaptureService(baud)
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
        pickFileButton = findViewById(R.id.pickFileButton)
        actionButton = findViewById(R.id.actionButton)

        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            baudRates.map { "$it bps" }
        )
        baudSpinner.adapter = adapter
        baudSpinner.setSelection(baudRates.indexOf(115200))

        pickFileButton.setOnClickListener {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            createDocumentLauncher.launch("serial_dump_${stamp}.bin")
        }

        actionButton.setOnClickListener {
            if (CaptureService.latestSnapshot.state == CaptureService.CaptureState.RECORDING) {
                startService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
            } else {
                requestUsbAndStart(baudRates[baudSpinner.selectedItemPosition])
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

    private fun requestUsbAndStart(baudRate: Int) {
        if (selectedUri == null && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val hasPerm = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasPerm) {
                pendingStartBaud = baudRate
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
            launchCaptureService(baudRate)
        } else {
            pendingStartBaud = baudRate
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val permIntent = PendingIntent.getBroadcast(
                this,
                0,
                Intent(ACTION_USB_PERMISSION),
                flags
            )
            usbManager.requestPermission(device, permIntent)
        }
    }

    private fun launchCaptureService(baudRate: Int) {
        val intent = Intent(this, CaptureService::class.java).apply {
            action = CaptureService.ACTION_START
            putExtra(CaptureService.EXTRA_BAUD_RATE, baudRate)
            putExtra(CaptureService.EXTRA_REPORT_INTERVAL_MS, 500L)
            selectedUri?.let { putExtra(CaptureService.EXTRA_OUTPUT_URI, it.toString()) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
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
                baudSpinner.isEnabled = true
                pickFileButton.isEnabled = true
            }
            CaptureService.CaptureState.RECORDING -> {
                stateText.text = "Recording"
                actionButton.text = "Stop & Flush File"
                baudSpinner.isEnabled = false
                pickFileButton.isEnabled = false
            }
            CaptureService.CaptureState.SAVED -> {
                stateText.text = "Saved"
                actionButton.text = "Start Capture"
                baudSpinner.isEnabled = true
                pickFileButton.isEnabled = true
            }
            CaptureService.CaptureState.ERROR -> {
                stateText.text = snap.error ?: "Error"
                actionButton.text = "Start Capture"
                baudSpinner.isEnabled = true
                pickFileButton.isEnabled = true
            }
        }
    }

    companion object {
        private const val ACTION_USB_PERMISSION = "com.bytedump.app.USB_PERMISSION"
    }
}
