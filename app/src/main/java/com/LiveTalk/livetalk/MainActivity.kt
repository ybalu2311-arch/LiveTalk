package com.LiveTalk.livetalk

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.LiveTalk.livetalk.ui.theme.LiveTalkTheme
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore

class MainActivity : ComponentActivity() {

    private var pendingAcceptCallId by mutableStateOf<String?>(null)
    private var switchToCallTabTrigger by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleCallIntent(intent)

        setContent {
            LiveTalkTheme {
                var loggedIn by remember {
                    mutableStateOf(FirebaseAuth.getInstance().currentUser != null)
                }
                var tab by remember { mutableIntStateOf(0) }
                var isCallFullscreen by remember { mutableStateOf(false) }
                var callMinimized by remember { mutableStateOf(false) }
                var callBannerText by remember { mutableStateOf<String?>(null) }

                val notifPermission = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) { }

                LaunchedEffect(switchToCallTabTrigger) {
                    if (switchToCallTabTrigger > 0) tab = 1
                }

                // Save profile, start CallService, and request notification permission on Android 13+
                LaunchedEffect(loggedIn) {
                    val u = FirebaseAuth.getInstance().currentUser
                    if (loggedIn && u != null) {
                        FirebaseFirestore.getInstance().collection("users").document(u.uid)
                            .set(mapOf("uid" to u.uid, "email" to (u.email ?: "")))
                        CallService.start(this@MainActivity)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            val granted = ContextCompat.checkSelfPermission(
                                this@MainActivity,
                                Manifest.permission.POST_NOTIFICATIONS
                            ) == PackageManager.PERMISSION_GRANTED
                            if (!granted) {
                                notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        }
                    } else {
                        CallService.stop(this@MainActivity)
                    }
                }

                if (loggedIn) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        Scaffold(
                            modifier = Modifier.fillMaxSize(),
                            bottomBar = {
                                if (!isCallFullscreen) {
                                    NavigationBar {
                                        NavigationBarItem(
                                            selected = tab == 0,
                                            onClick = { tab = 0 },
                                            icon = { Text("💬") },
                                            label = { Text("Chat") }
                                        )
                                        NavigationBarItem(
                                            selected = tab == 1,
                                            onClick = { tab = 1 },
                                            icon = { Text("📞") },
                                            label = { Text("Call") }
                                        )
                                        NavigationBarItem(
                                            selected = tab == 2,
                                            onClick = { tab = 2 },
                                            icon = { Text("📷") },
                                            label = { Text("Image") }
                                        )
                                    }
                                }
                            }
                        ) { innerPadding ->
                            Column(
                                modifier = if (isCallFullscreen) {
                                    Modifier.fillMaxSize()
                                } else {
                                    Modifier
                                        .padding(innerPadding)
                                        .consumeWindowInsets(innerPadding)
                                        .fillMaxSize()
                                }
                            ) {
                                callBannerText?.let { banner ->
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(Color(0xFF00A884))
                                            .clickable {
                                                callMinimized = false
                                                tab = 1
                                            }
                                            .padding(horizontal = 16.dp, vertical = 10.dp)
                                    ) {
                                        Text(
                                            text = banner,
                                            color = Color.White,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                    }
                                }

                                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                                    if (tab == 0 && !isCallFullscreen) {
                                        ChatScreen(modifier = Modifier.imePadding())
                                    }
                                    if (tab == 2 && !isCallFullscreen) {
                                        ImageTranslateScreen()
                                    }

                                    // Keep CallScreen alive across tabs and render full-screen when ringing/active
                                    Box(
                                        modifier = if (tab == 1 || isCallFullscreen) {
                                            Modifier.fillMaxSize()
                                        } else {
                                            Modifier.size(0.dp)
                                        }
                                    ) {
                                        CallScreen(
                                            pendingAcceptCallId = pendingAcceptCallId,
                                            onPendingAcceptHandled = { pendingAcceptCallId = null },
                                            minimized = callMinimized,
                                            onMinimizedChange = { callMinimized = it },
                                            onCallOverlayChanged = { fullscreen, banner ->
                                                isCallFullscreen = fullscreen
                                                callBannerText = banner
                                            },
                                            onRinging = {
                                                callMinimized = false
                                                tab = 1
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    LoginScreen(onLoggedIn = { loggedIn = true })
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        CallService.isAppForeground = true
        if (FirebaseAuth.getInstance().currentUser != null) {
            CallService.start(this)
        }
    }

    override fun onStop() {
        super.onStop()
        CallService.isAppForeground = false
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleCallIntent(intent)
    }

    private fun handleCallIntent(intent: Intent?) {
        val action = intent?.getStringExtra(CallService.EXTRA_CALL_ACTION)
        val callId = intent?.getStringExtra(CallService.EXTRA_CALL_ID)
        if (!callId.isNullOrBlank()) {
            CallService.dismissIncomingNotification(this)
            switchToCallTabTrigger++
            if (action == CallService.ACTION_ACCEPT) {
                pendingAcceptCallId = callId
            }
        }
    }
}
