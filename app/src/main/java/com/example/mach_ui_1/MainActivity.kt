// ------------------------------ Main Ui Packages

package com.example.mach_ui_1

import android.Manifest
import android.bluetooth.BluetoothManager
import android.bluetooth.le.*
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelUuid
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.example.mach_ui_1.ui.theme.DeepBlack
import com.example.mach_ui_1.ui.theme.MACHUI1Theme
import com.example.mach_ui_1.ui.theme.PureWhite
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.nio.charset.Charset
import java.util.*
import kotlin.random.Random

class MainActivity : ComponentActivity() {

    val chatMessages = mutableStateListOf(
        Message("Initializing mesh connection...", false, "10:00"),
        Message("NODE_01 active. Secure channel established.", false, "10:01"),
        Message("Copy that. System ready.", true, "10:02")
    )

    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null

    private val messages = mutableListOf<String>()
    private lateinit var adapter: ArrayAdapter<String>

    private val serviceUuid =
        ParcelUuid(UUID.fromString("0000ffff-0000-1000-8000-00805f9b34fb"))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MACHUI1Theme {
                var showSplash by remember { mutableStateOf(true) }

                if (showSplash) {
                    SplashScreen(onFinish = { showSplash = false })
                } else {
                    MainScreen()
                }
            }
        }

        val bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val bluetoothAdapter = bluetoothManager.adapter

        if (bluetoothAdapter == null) {
            Toast.makeText(this, "Bluetooth not supported", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        advertiser = bluetoothAdapter.bluetoothLeAdvertiser
        scanner = bluetoothAdapter.bluetoothLeScanner

        checkPermissionsAndStart()
    }

    private fun checkPermissionsAndStart() {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_SCAN)
            permissions.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        val missingPermissions = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missingPermissions.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missingPermissions.toTypedArray(), 1)
        } else {
            startScan()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        @Suppress("DEPRECATION")
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1 && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            startScan()
        } else {
            Toast.makeText(this, "Permissions required for BLE", Toast.LENGTH_SHORT).show()
        }
    }

    fun advertise(message: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_ADVERTISE)
            != PackageManager.PERMISSION_GRANTED
        ) return

        val payload = message.toByteArray(Charset.forName("UTF-8"))

        val data = AdvertiseData.Builder()
            .addManufacturerData(0xFFFF, payload)
            .build()

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .build()

        advertiser?.startAdvertising(settings, data, object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                runOnUiThread {
                    messages.add("📤 Sent: $message")
                }
            }
        })
    }

    private fun startScan() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN)
            != PackageManager.PERMISSION_GRANTED
        ) return

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        scanner?.startScan(null, settings, scanCallback)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val data = result.scanRecord?.getManufacturerSpecificData(0xFFFF)
                ?: return

            val message = String(data, Charset.forName("UTF-8"))

            runOnUiThread {
//                if (!messages.contains("📩 $message")) {
//                    messages.add("📩 $message")
//                }

                chatMessages.add(Message("$message", false, "10:05"))
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    fun MainScreen() {
        val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
        val scope = rememberCoroutineScope()
        
        val users = remember {
            listOf(
                User("NODE_01", "Connection stable", "Active"),
                User("GHOST_8", "Signal lost...", "Offline"),
                User("ALPHA_P", "Syncing mesh data", "Active"),
                User("X_RAY", "Packet received", "Active"),
                User(name="Abhiram", lastMessage = "done", status = "Offfline")
            )
        }
        
//        val chatMessages = remember {
//            mutableStateListOf(
//                Message("Initializing mesh connection...", false, "10:00"),
//                Message("NODE_01 active. Secure channel established.", false, "10:01"),
//                Message("Copy that. System ready.", true, "10:02")
//            )
//        }

        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                ModalDrawerSheet(
                    drawerContainerColor = DeepBlack,
                    modifier = Modifier.width(300.dp)
                ) {
                    SidebarContent(users)
                }
            }
        ) {
            Scaffold(
                topBar = {
                    CenterAlignedTopAppBar(
                        title = {
                            Text(
                                "MACH",
                                style = MaterialTheme.typography.headlineMedium.copy(
                                    letterSpacing = 4.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            )
                        },
                        navigationIcon = {
                            IconButton(onClick = { scope.launch { drawerState.open() } }) {
                                Icon(Icons.Default.Menu, contentDescription = "Menu", tint = PureWhite)
                            }
                        },
                        colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                            containerColor = DeepBlack,
                            titleContentColor = PureWhite
                        )
                    )
                },
                containerColor = DeepBlack
            ) { padding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                ) {
                    LazyColumn(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        reverseLayout = false,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        item { Spacer(modifier = Modifier.height(16.dp)) }
                        items(chatMessages) { msg ->
                            MessageBubble(msg)
                        }
                    }

                    MessageInput { text ->
                        chatMessages.add(Message(text, true, "10:05"))
                        advertise(text)
                    }
                }
            }
        }
    }
}

@Composable
fun SplashScreen(onFinish: () -> Unit) {
    val scale = remember { Animatable(0.9f) }
    val alpha = remember { Animatable(0f) }

    val glowPulse by rememberInfiniteTransition(label = "glow").animateFloat(
        initialValue = 0.4f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1600, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "glowPulse"
    )

    LaunchedEffect(Unit) {
        launch {
            scale.animateTo(1.05f, tween(1800, easing = FastOutSlowInEasing))
        }
        launch {
            alpha.animateTo(1f, tween(800))
            delay(1200)
            alpha.animateTo(0f, tween(500))
            onFinish()
        }
    }

    // Particle data
    val particles = remember {
        List(30) {
            Triple(
                Random.nextFloat(), // x
                Random.nextFloat(), // y
                Random.nextFloat() * 2f + 1f // size
            )
        }
    }

    val particleProgress by rememberInfiniteTransition(label = "particles")
        .animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(12_000, easing = LinearEasing)
            ),
            label = "particleMove"
        )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center
    ) {
        // Floating particles
        Canvas(modifier = Modifier.fillMaxSize()) {
            particles.forEachIndexed { index, p ->
                val x = p.first * size.width
                val y = (p.second * size.height + particleProgress * size.height * (0.05f + index * 0.002f)) % size.height

                drawCircle(
                    color = Color.White.copy(alpha = 0.35f),
                    radius = p.third,
                    center = Offset(x, size.height - y)
                )
            }
        }

        // Ambient glow halo
        Box(
            modifier = Modifier
                .size(260.dp)
                .blur(60.dp)
                .background(
                    Brush.radialGradient(
                        listOf(
                            Color.White.copy(alpha = 0.15f * glowPulse),
                            Color.Transparent
                        )
                    )
                )
        )

        // Logo + glow
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.alpha(alpha.value)
        ) {
            // Glow text
            Text(
                text = "MACH",
                style = MaterialTheme.typography.displayLarge.copy(
                    fontWeight = FontWeight.Black,
                    letterSpacing = 10.sp,
                    color = Color.White.copy(alpha = 0.6f)
                ),
                modifier = Modifier
                    .scale(scale.value)
                    .blur(10.dp * glowPulse)
            )

            // Sharp text
            Text(
                text = "MACH",
                style = MaterialTheme.typography.displayLarge.copy(
                    fontWeight = FontWeight.Black,
                    letterSpacing = 10.sp,
                    color = Color.White
                ),
                modifier = Modifier.scale(scale.value)
            )
        }
    }
}

data class Message(val text: String, val isFromMe: Boolean, val timestamp: String)
data class User(val name: String, val lastMessage: String, val status: String)

@Composable
fun SidebarContent(users: List<User>) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp)
    ) {
        Text(
            "NEARBY NODES",
            style = MaterialTheme.typography.labelLarge.copy(
                color = PureWhite.copy(alpha = 0.5f),
                letterSpacing = 2.sp
            )
        )
        Spacer(modifier = Modifier.height(24.dp))
        users.forEach { user ->
            var isSelected by remember { mutableStateOf(false) }
            val glowAlpha by animateFloatAsState(if (isSelected) 0.6f else 0.1f, label = "selection_glow")
            
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .border(1.dp, PureWhite.copy(alpha = glowAlpha), RoundedCornerShape(8.dp))
                    .clickable { isSelected = !isSelected }
                    .background(DeepBlack)
                    .padding(16.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (user.status == "Active") PureWhite else Color.Gray)
                            .blur(if (user.status == "Active") 4.dp else 0.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        user.name,
                        style = MaterialTheme.typography.bodyLarge.copy(
                            color = PureWhite,
                            fontWeight = FontWeight.Medium
                        )
                    )
                }
            }
        }
    }
}

@Composable
fun MessageBubble(message: Message) {
    val alignment = if (message.isFromMe) Alignment.End else Alignment.Start
    val shape = RoundedCornerShape(
        topStart = 12.dp,
        topEnd = 12.dp,
        bottomStart = if (message.isFromMe) 12.dp else 2.dp,
        bottomEnd = if (message.isFromMe) 2.dp else 12.dp
    )

    Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = alignment) {
        Box(
            modifier = Modifier
                .widthIn(max = 280.dp)
                .clip(shape)
                .border(1.dp, PureWhite.copy(alpha = 0.2f), shape)
                .background(DeepBlack)
                .padding(12.dp)
        ) {
            Text(
                message.text,
                style = MaterialTheme.typography.bodyMedium.copy(color = PureWhite)
            )
        }
        Text(
            message.timestamp,
            style = MaterialTheme.typography.labelSmall.copy(
                color = PureWhite.copy(alpha = 0.4f),
                fontSize = 10.sp
            ),
            modifier = Modifier.padding(top = 4.dp, start = 4.dp, end = 4.dp)
        )
    }
}

@Composable
fun MessageInput(onSendMessage: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(24.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .border(1.dp, PureWhite.copy(alpha = 0.3f), RoundedCornerShape(24.dp))
                .background(DeepBlack)
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.weight(1f),
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = PureWhite),
                cursorBrush = SolidColor(PureWhite),
                decorationBox = { innerTextField ->
                    if (text.isEmpty()) {
                        Text(
                            "Type message...",
                            style = MaterialTheme.typography.bodyMedium.copy(color = PureWhite.copy(alpha = 0.3f))
                        )
                    }
                    innerTextField()
                }
            )
            
            IconButton(
                onClick = {
                    if (text.isNotBlank()) {
                        onSendMessage(text)
                        text = ""
                    }
                },
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.Send,
                    contentDescription = "Send",
                    tint = PureWhite,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}
