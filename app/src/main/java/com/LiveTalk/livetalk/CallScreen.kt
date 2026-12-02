package com.LiveTalk.livetalk

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.delay

private val WaDarkBg = Color(0xFF0B141A)
private val WaCardBg = Color(0xFF1F2C34)
private val WaGreen = Color(0xFF25D366)
private val WaTealBubble = Color(0xFF005C4B)
private val WaRed = Color(0xFFEA4335)
private val WaSubtext = Color(0xFF8696A0)

data class UserProfile(
    val uid: String = "",
    val email: String = ""
)

data class CallDoc(
    val callId: String = "",
    val callerUid: String = "",
    val callerEmail: String = "",
    val calleeUid: String = "",
    val calleeEmail: String = "",
    val status: String = "",
    val createdAt: Long = 0L,
    val ping: Long = 0L,
    val callerLangName: String = "",
    val callerLangCode: String = "",
    val callerLocale: String = "",
    val calleeLangName: String = "",
    val calleeLangCode: String = "",
    val calleeLocale: String = ""
)

data class CallLine(
    val fromUid: String = "",
    val text: String = "",
    val translated: String = "",
    val targetLang: String = "",
    val langCode: String = "",
    val time: Long = 0L
)

data class Subtitle(
    val mine: Boolean,
    val text: String,
    val original: String = ""
)

// Language name to the locale used by speech recognition and voice output
val speechLocales = mapOf(
    "English" to "en-IN",
    "Telugu" to "te-IN",
    "Hindi" to "hi-IN",
    "Tamil" to "ta-IN",
    "Kannada" to "kn-IN",
    "Spanish" to "es-ES",
    "French" to "fr-FR"
)

private fun displayName(email: String): String =
    email.substringBefore("@")
        .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        .ifBlank { email }

private fun formatDuration(seconds: Int): String {
    val mins = seconds / 60
    val secs = seconds % 60
    return "%02d:%02d".format(mins, secs)
}

@Composable
fun CallScreen(
    modifier: Modifier = Modifier,
    pendingAcceptCallId: String? = null,
    onPendingAcceptHandled: () -> Unit = {},
    minimized: Boolean = false,
    onMinimizedChange: (Boolean) -> Unit = {},
    onCallOverlayChanged: (isFullscreen: Boolean, bannerText: String?) -> Unit = { _, _ -> },
    onRinging: () -> Unit = {}
) {
    val db = FirebaseFirestore.getInstance()
    val me = FirebaseAuth.getInstance().currentUser
    val myUid = me?.uid ?: ""
    val myEmail = me?.email ?: "unknown"
    val context = LocalContext.current
    val prefs = context.getSharedPreferences("livetalk", Context.MODE_PRIVATE)

    var speakLang by remember {
        val savedName = prefs.getString("speakLang", "English")
        mutableStateOf(
            ChatTranslator.languages.firstOrNull { it.first == savedName }
                ?: ChatTranslator.languages[0]
        )
    }
    var menuOpen by remember { mutableStateOf(false) }
    var contacts by remember { mutableStateOf(listOf<UserProfile>()) }
    var incomingRaw by remember { mutableStateOf<CallDoc?>(null) }
    var incoming by remember { mutableStateOf<CallDoc?>(null) }
    var activeCallId by remember { mutableStateOf("") }
    var activeBanner by remember { mutableStateOf<String?>(null) }

    val ring = remember { RingHelper(context) }

    // Microphone permission
    var micOk by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted: Boolean ->
        micOk = granted
        if (granted) {
            pending?.invoke()
        } else {
            Toast.makeText(
                context,
                "Microphone permission is needed for calls.",
                Toast.LENGTH_LONG
            ).show()
        }
        pending = null
    }

    fun withMic(action: () -> Unit) {
        if (micOk) action()
        else {
            pending = action
            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // Clean up calls of mine that were left ringing when the app was closed
    LaunchedEffect(Unit) {
        db.collection("calls")
            .whereEqualTo("callerUid", myUid)
            .whereEqualTo("status", "ringing")
            .get()
            .addOnSuccessListener { s ->
                s.documents.forEach { it.reference.update("status", "missed") }
            }
    }

    // Contacts: everyone who has signed up, except me
    DisposableEffect(Unit) {
        val reg = db.collection("users").addSnapshotListener { snap, err ->
            if (err != null) {
                Toast.makeText(context, "Contacts error: ${err.message}", Toast.LENGTH_LONG).show()
                return@addSnapshotListener
            }
            if (snap != null) {
                contacts = snap.toObjects(UserProfile::class.java)
                    .filter { it.uid != myUid && it.uid.isNotEmpty() }
                    .sortedBy { it.email }
            }
        }
        onDispose { reg.remove() }
    }

    // Incoming calls
    DisposableEffect(Unit) {
        val reg = db.collection("calls")
            .whereEqualTo("calleeUid", myUid)
            .whereEqualTo("status", "ringing")
            .addSnapshotListener { snap, err ->
                if (err != null) {
                    Toast.makeText(
                        context,
                        "Call listener error: ${err.message}",
                        Toast.LENGTH_LONG
                    ).show()
                    return@addSnapshotListener
                }
                if (snap != null) {
                    incomingRaw = snap.documents
                        .mapNotNull { d -> d.toObject(CallDoc::class.java)?.copy(callId = d.id) }
                        .maxByOrNull { it.createdAt }
                }
            }
        onDispose { reg.remove() }
    }

    // The caller sends a "ping" every 4 seconds while ringing.
    // If pings stop for 15 seconds, the call is treated as dead and hidden.
    LaunchedEffect(incomingRaw?.callId, incomingRaw?.ping) {
        incoming = incomingRaw
        if (incomingRaw != null) {
            delay(15_000)
            incoming = null
        }
    }

    LaunchedEffect(incoming?.callId) {
        if (incoming != null) {
            onMinimizedChange(false)
            onRinging()
        }
    }

    // Ringtone and vibration while a call is coming in
    DisposableEffect(incoming?.callId) {
        if (incoming != null) {
            ring.startIncoming()
        }
        onDispose {
            if (activeCallId.isEmpty()) {
                ring.stop()
                CallService.dismissIncomingNotification(context)
            }
        }
    }

    val myLocale = speechLocales[speakLang.first] ?: "en-IN"

    fun startCall(target: UserProfile) {
        onMinimizedChange(false)
        val ref = db.collection("calls").document()
        activeCallId = ref.id
        ref.set(
            CallDoc(
                callId = ref.id,
                callerUid = myUid,
                callerEmail = myEmail,
                calleeUid = target.uid,
                calleeEmail = target.email,
                status = "ringing",
                createdAt = System.currentTimeMillis(),
                callerLangName = speakLang.first,
                callerLangCode = speakLang.second,
                callerLocale = myLocale
            )
        ).addOnFailureListener { e ->
            Toast.makeText(context, "Call failed: ${e.message}", Toast.LENGTH_LONG).show()
            activeCallId = ""
        }
    }

    fun acceptCall(c: CallDoc) {
        ring.stop()
        CallService.dismissIncomingNotification(context)
        onMinimizedChange(false)
        db.collection("calls").document(c.callId).update(
            mapOf(
                "status" to "accepted",
                "calleeLangName" to speakLang.first,
                "calleeLangCode" to speakLang.second,
                "calleeLocale" to myLocale
            )
        ).addOnFailureListener { e ->
            Toast.makeText(context, "Could not accept: ${e.message}", Toast.LENGTH_LONG).show()
        }
        incoming = null
        incomingRaw = null
        activeCallId = c.callId
    }

    fun declineCall(c: CallDoc) {
        ring.stop()
        CallService.dismissIncomingNotification(context)
        db.collection("calls").document(c.callId).update("status", "declined")
        incoming = null
        incomingRaw = null
    }

    // Handle Accept tapped directly from the incoming call notification
    LaunchedEffect(pendingAcceptCallId, incoming?.callId) {
        if (!pendingAcceptCallId.isNullOrBlank()) {
            val match = incoming?.takeIf { it.callId == pendingAcceptCallId }
            if (match != null) {
                onPendingAcceptHandled()
                withMic { acceptCall(match) }
            } else if (activeCallId.isEmpty()) {
                // Accept directly by callId even before snapshot settles
                onPendingAcceptHandled()
                withMic {
                    acceptCall(CallDoc(callId = pendingAcceptCallId))
                }
            }
        }
    }

    // Tell MainActivity whether we need full-screen call overlay or a minimized banner
    val hasActiveCall = activeCallId.isNotEmpty()
    val hasIncomingCall = !hasActiveCall && incoming != null
    val isFullscreen = hasIncomingCall || (hasActiveCall && !minimized)

    LaunchedEffect(isFullscreen, hasActiveCall, minimized, activeBanner) {
        onCallOverlayChanged(
            isFullscreen,
            if (hasActiveCall && minimized) (activeBanner ?: "Tap to return to call") else null
        )
    }

    if (hasActiveCall) {
        ActiveCallView(
            modifier = modifier,
            callId = activeCallId,
            myUid = myUid,
            myLang = speakLang,
            minimized = minimized,
            onMinimize = { onMinimizedChange(true) },
            onBannerUpdate = { activeBanner = it },
            onEnd = {
                activeCallId = ""
                activeBanner = null
                onMinimizedChange(false)
            }
        )
    } else if (incoming != null) {
        IncomingCallView(
            modifier = modifier,
            call = incoming!!,
            myLang = speakLang,
            onSelectLang = { lang ->
                speakLang = lang
                prefs.edit().putString("speakLang", lang.first).apply()
            },
            onAccept = { withMic { acceptCall(incoming!!) } },
            onDecline = { declineCall(incoming!!) }
        )
    } else {
        Column(
            modifier = modifier
                .fillMaxSize()
                .padding(16.dp)
        ) {
            Text("Calls", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))

            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("I speak:", style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.width(10.dp))
                    Box {
                        OutlinedButton(onClick = { menuOpen = true }) { Text(speakLang.first) }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            ChatTranslator.languages.forEach { lang ->
                                DropdownMenuItem(
                                    text = { Text(lang.first) },
                                    onClick = {
                                        speakLang = lang
                                        prefs.edit().putString("speakLang", lang.first).apply()
                                        menuOpen = false
                                    }
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(18.dp))
            Text(
                "Contacts",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(8.dp))

            if (contacts.isEmpty()) {
                Text(
                    "No one else has signed up yet. Log in on a second phone with another account and open the app once.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                contacts.forEach { u ->
                    val name = displayName(u.email)
                    val initial = name.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 5.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(WaGreen.copy(alpha = 0.2f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = initial,
                                    color = WaGreen,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 18.sp
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = name,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = u.email,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            FilledIconButton(
                                onClick = { withMic { startCall(u) } },
                                colors = IconButtonDefaults.filledIconButtonColors(
                                    containerColor = WaGreen,
                                    contentColor = Color.White
                                )
                            ) {
                                Text("📞", fontSize = 18.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PulsingAvatar(initial: String, pulsing: Boolean) {
    val transition = rememberInfiniteTransition(label = "pulse")
    val scale by transition.animateFloat(
        initialValue = 1f,
        targetValue = if (pulsing) 1.18f else 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(900),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseScale"
    )
    Box(contentAlignment = Alignment.Center) {
        if (pulsing) {
            Box(
                modifier = Modifier
                    .size(136.dp)
                    .scale(scale)
                    .clip(CircleShape)
                    .background(WaGreen.copy(alpha = 0.18f))
            )
        }
        Box(
            modifier = Modifier
                .size(112.dp)
                .clip(CircleShape)
                .background(WaCardBg),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = initial,
                color = WaGreen,
                fontSize = 44.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun IncomingCallView(
    modifier: Modifier,
    call: CallDoc,
    myLang: Pair<String, String>,
    onSelectLang: (Pair<String, String>) -> Unit,
    onAccept: () -> Unit,
    onDecline: () -> Unit
) {
    val callerName = displayName(call.callerEmail)
    val initial = callerName.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
    var langMenu by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(WaDarkBg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "LiveTalk Voice Call",
                color = WaSubtext,
                fontSize = 14.sp
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Incoming call",
                color = WaGreen,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium
            )
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            PulsingAvatar(initial = initial, pulsing = true)
            Spacer(Modifier.height(24.dp))
            Text(
                text = callerName,
                color = Color.White,
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = call.callerEmail,
                color = WaSubtext,
                fontSize = 14.sp
            )
            Spacer(Modifier.height(14.dp))
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = WaCardBg
            ) {
                Text(
                    text = "Speaks: ${call.callerLangName}  •  You: ${myLang.first}",
                    color = Color.White,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                )
            }
            Spacer(Modifier.height(8.dp))
            Box {
                TextButton(onClick = { langMenu = true }) {
                    Text("Change my language", color = WaGreen, fontSize = 13.sp)
                }
                DropdownMenu(expanded = langMenu, onDismissRequest = { langMenu = false }) {
                    ChatTranslator.languages.forEach { lang ->
                        DropdownMenuItem(
                            text = { Text(lang.first) },
                            onClick = {
                                onSelectLang(lang)
                                langMenu = false
                            }
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(WaRed)
                        .clickable { onDecline() },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "✕",
                        color = Color.White,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text("Decline", color = Color.White, fontSize = 14.sp)
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(WaGreen)
                        .clickable { onAccept() },
                    contentAlignment = Alignment.Center
                ) {
                    Text("📞", fontSize = 28.sp)
                }
                Spacer(Modifier.height(8.dp))
                Text("Accept", color = Color.White, fontSize = 14.sp)
            }
        }
    }
}

@Composable
fun ActiveCallView(
    modifier: Modifier,
    callId: String,
    myUid: String,
    myLang: Pair<String, String>,
    minimized: Boolean = false,
    onMinimize: () -> Unit = {},
    onBannerUpdate: (String) -> Unit = {},
    onEnd: () -> Unit
) {
    val context = LocalContext.current
    val db = FirebaseFirestore.getInstance()
    val view = LocalView.current
    val myLocale = speechLocales[myLang.first] ?: "en-IN"

    var call by remember { mutableStateOf<CallDoc?>(null) }
    val subtitles = remember { mutableStateListOf<Subtitle>() }
    var voiceStatus by remember { mutableStateOf("Connecting...") }
    var speechStatus by remember { mutableStateOf("Listening...") }
    var remoteVoiceOnline by remember { mutableStateOf(false) }
    var speakTranslations by remember { mutableStateOf(true) }
    var isMuted by remember { mutableStateOf(false) }
    var isSpeaker by remember { mutableStateOf(false) }
    var elapsedSeconds by remember { mutableIntStateOf(0) }

    fun addSubtitle(s: Subtitle) {
        subtitles.add(s)
        while (subtitles.size > 12) subtitles.removeAt(0)
    }

    val c = call
    val iAmCaller = c == null || c.callerUid == myUid
    val ringing = c?.status == "ringing"
    val accepted = c?.status == "accepted"

    val otherEmail = when {
        c == null -> ""
        iAmCaller -> c.calleeEmail
        else -> c.callerEmail
    }
    val otherName = if (otherEmail.isNotBlank()) displayName(otherEmail) else "Connecting"
    val otherLang = when {
        c == null -> ""
        iAmCaller -> c.calleeLangName
        else -> c.callerLangName
    }
    val sameLanguage = otherLang.isNotBlank() && otherLang.equals(myLang.first, ignoreCase = true)
    val activeTtsMode = speakTranslations && !sameLanguage

    // Keep the screen on during the call
    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }

    // Ringback tone for the caller while waiting
    val ring = remember { RingHelper(context) }
    DisposableEffect(ringing, iAmCaller) {
        if (ringing && iAmCaller) ring.startOutgoing()
        onDispose { ring.stop() }
    }

    // TTS engine for speaking incoming translations
    val ttsHelper = remember(callId) {
        SpeechHelper(
            context,
            onHeard = {},
            onStatus = { speechStatus = it }
        )
    }
    DisposableEffect(callId) {
        onDispose { ttsHelper.release() }
    }

    // Keep latest target language and TTS state accessible from async callbacks
    val targetLangRef = remember { mutableStateOf(myLang.first) }
    SideEffect {
        if (otherLang.isNotBlank()) targetLangRef.value = otherLang
    }
    val currentActiveTtsMode by rememberUpdatedState(activeTtsMode)
    val currentMyLocale by rememberUpdatedState(myLocale)
    var activeTtsCount by remember { mutableIntStateOf(0) }

    // Real-time Agora voice channel + direct PCM capture for Gemini translation
    val agora = remember(callId) {
        AgoraHelper(
            context = context,
            onState = { voiceStatus = it },
            onRemoteJoined = { remoteVoiceOnline = it },
            onSpeakingChange = { speakingNow ->
                speechStatus = if (speakingNow) "Hearing you..." else "Listening..."
            },
            onSpeechChunk = { wavBytes ->
                speechStatus = "Translating..."
                val targetLang = targetLangRef.value
                GeminiTranslator.transcribeAndTranslate(
                    wavBytes = wavBytes,
                    sourceLang = myLang.first,
                    targetLang = targetLang,
                    onResult = { res ->
                        if (res != null) {
                            speechStatus = "Listening..."
                            db.collection("calls").document(callId).collection("lines").add(
                                CallLine(
                                    fromUid = myUid,
                                    text = res.original,
                                    translated = res.translated,
                                    targetLang = targetLang,
                                    langCode = myLang.second,
                                    time = System.currentTimeMillis()
                                )
                            )
                            val preview = if (!res.translated.equals(res.original, ignoreCase = true)) {
                                "→ ${res.translated}"
                            } else {
                                ""
                            }
                            addSubtitle(Subtitle(mine = true, text = res.original, original = preview))
                        } else {
                            speechStatus = "Listening..."
                        }
                    },
                    onError = { err ->
                        speechStatus = err
                    }
                )
            },
            onError = { err ->
                voiceStatus = err
                Toast.makeText(context, err, Toast.LENGTH_LONG).show()
            }
        )
    }
    DisposableEffect(callId) {
        onDispose { agora.leave() }
    }

    // Join Agora live voice as soon as the call is accepted
    LaunchedEffect(accepted) {
        if (accepted) {
            ring.stop()
            agora.join(callId)
            agora.setSpeaker(isSpeaker)
            agora.setMuted(isMuted)
            agora.setRemoteAudioMuted(activeTtsMode)
        }
    }

    LaunchedEffect(isSpeaker, accepted) {
        if (accepted) agora.setSpeaker(isSpeaker)
    }

    LaunchedEffect(activeTtsMode, accepted) {
        if (accepted) {
            agora.setRemoteAudioMuted(activeTtsMode)
            if (!activeTtsMode) {
                ttsHelper.stopSpeaking()
                activeTtsCount = 0
                agora.setTtsDucking(false)
            }
        }
    }

    // Live call duration timer
    LaunchedEffect(accepted) {
        if (accepted) {
            elapsedSeconds = 0
            while (true) {
                delay(1000)
                elapsedSeconds++
            }
        }
    }

    LaunchedEffect(accepted, elapsedSeconds, otherName) {
        val text = if (accepted) {
            "📞 $otherName • ${formatDuration(elapsedSeconds)} — Tap to return"
        } else {
            "📞 Calling $otherName... — Tap to return"
        }
        onBannerUpdate(text)
    }

    // Caller: send a ping every 4 seconds. After about 40 seconds, mark as missed.
    LaunchedEffect(callId, ringing, iAmCaller) {
        if (ringing && iAmCaller) {
            repeat(10) {
                db.collection("calls").document(callId).update("ping", FieldValue.increment(1))
                delay(4000)
            }
            db.collection("calls").document(callId).update("status", "missed")
            Toast.makeText(context, "No answer.", Toast.LENGTH_SHORT).show()
            onEnd()
        }
    }

    LaunchedEffect(isMuted, accepted) {
        if (accepted) agora.setMuted(isMuted)
        if (isMuted) speechStatus = "Muted" else if (accepted) speechStatus = "Listening..."
    }

    // Watch the call document (status and languages)
    DisposableEffect(callId) {
        val reg = db.collection("calls").document(callId).addSnapshotListener { snap, _ ->
            val d = snap?.toObject(CallDoc::class.java)
            if (d != null) call = d.copy(callId = callId)
        }
        onDispose { reg.remove() }
    }

    // Download the ML Kit fallback model as soon as we know the other language
    val otherCode = if (iAmCaller) c?.calleeLangCode else c?.callerLangCode
    LaunchedEffect(otherCode) {
        if (!otherCode.isNullOrBlank()) ChatTranslator.prepare(otherCode, myLang.second)
    }

    // Receive what the other person said, display translated subtitle, and speak via TTS if enabled
    DisposableEffect(callId) {
        val reg = db.collection("calls").document(callId).collection("lines")
            .addSnapshotListener { snap, _ ->
                if (snap != null) {
                    for (change in snap.documentChanges) {
                        if (change.type == DocumentChange.Type.ADDED) {
                            val line = change.document.toObject(CallLine::class.java)
                            if (line.fromUid != myUid && line.text.isNotBlank()) {
                                fun speakIfActive(phrase: String) {
                                    if (!currentActiveTtsMode) return
                                    activeTtsCount++
                                    agora.setTtsDucking(true)
                                    ttsHelper.speak(phrase, currentMyLocale) {
                                        activeTtsCount = (activeTtsCount - 1).coerceAtLeast(0)
                                        if (activeTtsCount == 0) {
                                            agora.setTtsDucking(false)
                                        }
                                    }
                                }

                                val ready = line.translated.isNotBlank() &&
                                    line.targetLang.equals(myLang.first, ignoreCase = true)
                                if (ready) {
                                    addSubtitle(Subtitle(false, line.translated, line.text))
                                    speakIfActive(line.translated)
                                } else {
                                    ChatTranslator.translateFrom(
                                        line.text,
                                        line.langCode,
                                        myLang.second
                                    ) { translated ->
                                        addSubtitle(Subtitle(false, translated, line.text))
                                        speakIfActive(translated)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        onDispose { reg.remove() }
    }

    // Leave when the call is declined, missed or ended
    LaunchedEffect(call?.status) {
        val s = call?.status
        if (s == "declined" || s == "ended" || s == "missed") {
            val msg = when (s) {
                "declined" -> "The call was declined."
                "missed" -> "No answer."
                else -> "The call ended."
            }
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            onEnd()
        }
    }

    if (minimized) return

    val subtitleScroll = rememberScrollState()
    LaunchedEffect(subtitles.size) {
        subtitleScroll.animateScrollTo(subtitleScroll.maxValue)
    }

    val initial = otherName.firstOrNull()?.uppercaseChar()?.toString() ?: "?"

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(WaDarkBg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Top header bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            TextButton(onClick = onMinimize) {
                Text("↓ Minimize", color = WaSubtext, fontSize = 14.sp)
            }
            Text(
                text = "LiveTalk Encrypted",
                color = WaSubtext,
                fontSize = 12.sp
            )
            Spacer(Modifier.width(72.dp))
        }

        if (!accepted) {
            // WhatsApp-style Outgoing Call ("Calling..." / "Ringing...")
            Spacer(Modifier.weight(1f))
            PulsingAvatar(initial = initial, pulsing = true)
            Spacer(Modifier.height(24.dp))
            Text(
                text = otherName,
                color = Color.White,
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold
            )
            if (otherEmail.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(otherEmail, color = WaSubtext, fontSize = 14.sp)
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = if ((c?.ping ?: 0L) > 0L) "Ringing..." else "Calling...",
                color = WaGreen,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.height(12.dp))
            Surface(shape = RoundedCornerShape(20.dp), color = WaCardBg) {
                Text(
                    text = "You speak: ${myLang.first}",
                    color = Color.White,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                )
            }
            Spacer(Modifier.weight(1f))
        } else {
            // WhatsApp-style Active In-Call Header + Live Subtitles
            Spacer(Modifier.height(6.dp))
            Text(
                text = otherName,
                color = Color.White,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = formatDuration(elapsedSeconds),
                color = WaGreen,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.height(6.dp))
            Surface(shape = RoundedCornerShape(16.dp), color = WaCardBg) {
                val statusLabel = buildString {
                    if (otherLang.isNotEmpty()) append("$otherLang ⇄ ${myLang.first}  •  ")
                    append(if (remoteVoiceOnline) "Live voice" else voiceStatus)
                    if (speechStatus.isNotBlank()) append("  •  $speechStatus")
                }
                Text(
                    text = statusLabel,
                    color = WaSubtext,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                FilterChip(
                    selected = activeTtsMode,
                    onClick = { speakTranslations = !speakTranslations },
                    label = {
                        Text(
                            if (activeTtsMode) "🔊 Translated Voice" else "🎙 Original Voice + Subtitles",
                            fontSize = 11.sp
                        )
                    }
                )
            }
            Spacer(Modifier.height(14.dp))

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(subtitleScroll)
            ) {
                if (subtitles.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Speak naturally — live subtitles appear here.",
                            color = WaSubtext,
                            fontSize = 14.sp
                        )
                    }
                }
                subtitles.forEach { s ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        horizontalArrangement = if (s.mine) Arrangement.End else Arrangement.Start
                    ) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (s.mine) WaTealBubble else WaCardBg,
                            modifier = Modifier.widthIn(max = 300.dp)
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                if (s.mine) {
                                    Text(
                                        "You",
                                        color = WaGreen,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(s.text, color = Color.White, fontSize = 15.sp)
                                    if (s.original.isNotEmpty()) {
                                        Spacer(Modifier.height(2.dp))
                                        Text(s.original, color = WaSubtext, fontSize = 12.sp)
                                    }
                                } else {
                                    Text(
                                        otherName,
                                        color = WaGreen,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        s.text,
                                        color = Color.White,
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                    if (s.original != s.text) {
                                        Spacer(Modifier.height(2.dp))
                                        Text(s.original, color = WaSubtext, fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Bottom WhatsApp-style call control bar
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = WaCardBg,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        modifier = Modifier
                            .size(54.dp)
                            .clip(CircleShape)
                            .background(if (isSpeaker) Color.White else Color(0xFF2A3942))
                            .clickable { isSpeaker = !isSpeaker },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(if (isSpeaker) "🔊" else "🔈", fontSize = 22.sp)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text("Speaker", color = WaSubtext, fontSize = 11.sp)
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        modifier = Modifier
                            .size(54.dp)
                            .clip(CircleShape)
                            .background(if (isMuted) Color.White else Color(0xFF2A3942))
                            .clickable { isMuted = !isMuted },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(if (isMuted) "🔇" else "🎤", fontSize = 22.sp)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(if (isMuted) "Unmute" else "Mute", color = WaSubtext, fontSize = 11.sp)
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        modifier = Modifier
                            .size(60.dp)
                            .clip(CircleShape)
                            .background(WaRed)
                            .clickable {
                                db.collection("calls").document(callId).update("status", "ended")
                                onEnd()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "✕",
                            color = Color.White,
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text("End", color = WaSubtext, fontSize = 11.sp)
                }
            }
        }
    }
}
