package com.example.bluetooth_server

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.ParcelUuid
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresPermission
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.Button
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.bluetooth_server.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.net.URLEncoder
import java.util.UUID

class MainActivity : ComponentActivity() {

    private val tag = "MainActivity"

    // Bluetooth
    private var bluetoothManager: BluetoothManager? = null
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var bluetoothLeAdvertiser: android.bluetooth.le.BluetoothLeAdvertiser? = null
    private var gattServer: BluetoothGattServer? = null

    // One stable UUID for this run (you can make it constant if you want)
    private val serviceUUID = UUID.randomUUID()
    private var device: BluetoothDevice? = null

    // advertising objects kept to start from onServiceAdded
    private var pendingAdvertiseSettings: AdvertiseSettings? = null
    private var pendingAdvertiseData: AdvertiseData? = null
    private var pendingAdvertiseCallback: AdvertiseCallback? = null
    private var isAdvertising = false

    // Request to enable Bluetooth if disabled
    private val enableBtLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        // If user enabled Bluetooth, run permission check flow again (user might click server button)
        if (bluetoothAdapter?.isEnabled == true) {
            Log.d(tag, "Bluetooth enabled by user")
        } else {
            Toast.makeText(this, "Bluetooth is required for advertising", Toast.LENGTH_SHORT).show()
        }
    }

    // Single permission launcher for whichever permissions we need
    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { perms ->
            val granted = perms.values.all { it }
            if (granted) {
                Log.d(tag, "All requested permissions granted")
                onPermissionsGrantedStartServer()
            } else {
                Log.e(tag, "Required permissions not granted: $perms")
                Toast.makeText(this, "Bluetooth permissions are required", Toast.LENGTH_SHORT).show()
            }
        }

    // GATT server callbacks
    private val gattCallbacks = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(d: BluetoothDevice?, status: Int, newState: Int) {
            super.onConnectionStateChange(d, status, newState)
            when (newState) {
                BluetoothGatt.STATE_CONNECTED -> {
                    device = d
                    Log.d(tag, "Connected to $d")
                }
                BluetoothGatt.STATE_DISCONNECTED -> {
                    Log.d(tag, "Disconnected from $d")
                    device = null
                }
            }
        }

        @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
        override fun onCharacteristicReadRequest(
            device: BluetoothDevice?,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic?
        ) {
            super.onCharacteristicReadRequest(device, requestId, offset, characteristic)
            Log.d(tag, "onCharacteristicReadRequest requestId=$requestId")
            gattServer?.sendResponse(
                device,
                requestId,
                BluetoothGatt.GATT_SUCCESS,
                0,
                characteristic?.value
            )
        }

        @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
        override fun onCharacteristicWriteRequest(
            d: BluetoothDevice?,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic?,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            super.onCharacteristicWriteRequest(
                d,
                requestId,
                characteristic,
                preparedWrite,
                responseNeeded,
                offset,
                value
            )

            val str = value?.let { String(it) } ?: ""
            characteristic?.setValue(str)
            Log.d(tag, "write request: $str")

            if (responseNeeded) {
                gattServer?.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, 0, characteristic?.value)
            }

            // example notify
            CoroutineScope(Dispatchers.IO).launch {
                Thread.sleep(3000)
                characteristic?.setValue("Got your message")
                // Requires BLUETOOTH_CONNECT for notifyCharacteristicChanged
                gattServer?.notifyCharacteristicChanged(d, characteristic, true)
            }
        }

        override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
            super.onServiceAdded(status, service)
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.d(tag, "onServiceAdded success for ${service?.uuid}")
                // Now that service is added, start advertising (if prepared)
                pendingAdvertiseSettings?.let { settings ->
                    pendingAdvertiseData?.let { data ->
                        pendingAdvertiseCallback?.let { callback ->
                            startAdvertisingInternal(settings, data, callback)
                        }
                    }
                }
            } else {
                Log.e(tag, "onServiceAdded failed with status: $status")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        bluetoothManager = getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager
        bluetoothAdapter = bluetoothManager?.adapter
        bluetoothLeAdvertiser = bluetoothAdapter?.bluetoothLeAdvertiser

        setContent {
            var serverString = remember { mutableStateOf("Start Server") }
            var clientString = remember { mutableStateOf("Start Client") }
            var stringUUID = remember { mutableStateOf("") }
            val encodedUUID = remember(stringUUID.value) { URLEncoder.encode(stringUUID.value, "UTF-8") }

            Scaffold(
                modifier = Modifier.fillMaxSize(),
                bottomBar = {
                    BottomAppBar(
                        modifier = Modifier.fillMaxWidth(),
                        actions = {
                            TextButton(
                                modifier = Modifier.weight(1.0f),
                                onClick = {
                                    // Single entry point to request permissions and start server
                                    requestRuntimePermissionsAndStart()
                                }
                            ) {
                                Text(serverString.value)
                            }
                            Spacer(modifier = Modifier.weight(1f, true))
                            TextButton(
                                modifier = Modifier.weight(1.0f),
                                onClick = { /* do something */ }
                            ) {
                                Text(clientString.value)
                            }
                        },
                    )
                },
            ) { innerPadding ->
                Column(modifier = Modifier.padding(innerPadding)) {

                    Button(onClick = {
                        // show current run UUID
                        stringUUID.value = serviceUUID.toString()
                    }) { Text("Click Me") }

                    if (stringUUID.value.isNotEmpty()) {
                        Text(stringUUID.value)
                        Spacer(modifier = Modifier.padding(2.dp))
                        AsyncImage(
                            model = "http://api.qrserver.com/v1/create-qr-code/?data=$encodedUUID&size=512x512",
                            contentDescription = "A QR code",
                            placeholder = painterResource(R.drawable.placeholder),
                            error = painterResource(R.drawable.error)
                        )
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAdvertisingIfNeeded()
        closeGattServer()
    }

    private fun requestRuntimePermissionsAndStart() {
        // Check Bluetooth state
        if (bluetoothAdapter?.isEnabled != true) {
            // Ask user to enable Bluetooth
            val enableBtIntent = Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)
            enableBtLauncher.launch(enableBtIntent)
            return
        }

        // Build list of required permissions depending on API level
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Android 12+
            perms += Manifest.permission.BLUETOOTH_CONNECT
            perms += Manifest.permission.BLUETOOTH_ADVERTISE
            perms += Manifest.permission.BLUETOOTH_SCAN
            perms += Manifest.permission.ACCESS_FINE_LOCATION
            perms += Manifest.permission.ACCESS_COARSE_LOCATION
            perms += Manifest.permission.INTERNET
        } else {
            // before Android 12, the BLUETOOTH and BLUETOOTH_ADMIN in manifest are enough at install time
            // But for older devices where location was required for BLE scanning, you might need ACCESS_FINE_LOCATION.
            // We'll still request BLUETOOTH (no-op on older) to be safe.
            perms += Manifest.permission.BLUETOOTH
        }

        requestPermissionLauncher.launch(perms.toTypedArray())
    }

    // Called after permissions approved
    @SuppressLint("MissingPermission") // we explicitly check/request permissions above
    private fun onPermissionsGrantedStartServer() {
        // Create/open GATT server and add service
        createGattServerAndAddService()
    }

    @SuppressLint("MissingPermission")
    private fun createGattServerAndAddService() {
        // open server
        if (gattServer == null) {
            gattServer = bluetoothManager?.openGattServer(this, gattCallbacks)
            if (gattServer == null) {
                Log.e(tag, "openGattServer returned null")
                Toast.makeText(this, "Unable to open GATT server", Toast.LENGTH_SHORT).show()
                return
            }
        }

        // Build service & characteristic
        val service = BluetoothGattService(serviceUUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val myCharacteristic = BluetoothGattCharacteristic(
            serviceUUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                    BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        myCharacteristic.value = "Hello world!".toByteArray(Charsets.UTF_8)
        service.addCharacteristic(myCharacteristic)

        // Add service (async) — we will start advertising from onServiceAdded
        val added = gattServer?.addService(service)
        Log.d(tag, "addService called, returned $added — advertising will start from onServiceAdded")

        // Prepare advertising objects (they will be used once onServiceAdded succeeds)
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            // <-- CORRECT Tx power value here (was incorrect in original)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .build()

        // Include device name and service UUID
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(serviceUUID))
            .setIncludeDeviceName(false) // PATCH was true
            .build()

        // create callback
        val advertiseCallback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                super.onStartSuccess(settingsInEffect)
                isAdvertising = true
                Log.d(tag, "Advertising started successfully: $settingsInEffect")
            }

            override fun onStartFailure(errorCode: Int) {
                super.onStartFailure(errorCode)
                isAdvertising = false
                Log.e(tag, "Advertising failed with error code $errorCode")
                Toast.makeText(
                    this@MainActivity,
                    "Advertising failed, code $errorCode",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        // Store pending advertise data, will start when service is added
        pendingAdvertiseSettings = settings
        pendingAdvertiseData = data
        pendingAdvertiseCallback = advertiseCallback
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertisingInternal(settings: AdvertiseSettings, data: AdvertiseData, callback: AdvertiseCallback) {
        // Double-check advertiser availability
        if (bluetoothLeAdvertiser == null) {
            Log.e(tag, "BluetoothLeAdvertiser is null — device may not support peripheral mode")
            Toast.makeText(this, "Device does not support BLE advertising", Toast.LENGTH_SHORT).show()
            return
        }

        if (!isAdvertising) {
            try {
                bluetoothLeAdvertiser?.startAdvertising(settings, data, callback)
                Log.d(tag, "startAdvertising() called")
            } catch (ex: Exception) {
                Log.e(tag, "startAdvertising threw: ${ex.message}", ex)
                Toast.makeText(this, "Failed to start advertising: ${ex.message}", Toast.LENGTH_LONG).show()
            }
        } else {
            Log.d(tag, "Already advertising, skipping startAdvertising")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopAdvertisingIfNeeded() {
        pendingAdvertiseCallback?.let {
            try {
                bluetoothLeAdvertiser?.stopAdvertising(it)
            } catch (ex: Exception) {
                Log.e(tag, "stopAdvertising threw: ${ex.message}", ex)
            }
        }
        isAdvertising = false
        pendingAdvertiseCallback = null
    }

    private fun closeGattServer() {
        try {
            gattServer?.close()
        } catch (ex: Exception) {
            Log.e(tag, "closeGattServer threw: ${ex.message}", ex)
        } finally {
            gattServer = null
        }
    }
}