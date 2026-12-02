package com.LiveTalk.livetalk

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query

data class ChatMessage(
    val sender: String = "",
    val text: String = "",
    val time: Long = 0L,
    val audio: String = ""
)

@Composable
fun ChatScreen(modifier: Modifier = Modifier) {
    val db = FirebaseFirestore.getInstance()
    val myEmail = FirebaseAuth.getInstance().currentUser?.email ?: "unknown"
    val context = LocalContext.current

    var messages by remember { mutableStateOf(listOf<ChatMessage>()) }
    var input by remember { mutableStateOf("") }

    val prefs = context.getSharedPreferences("livetalk", Context.MODE_PRIVATE)
    var targetLang by remember {
        val savedName = prefs.getString("readLang", "English")
        mutableStateOf(
            ChatTranslator.languages.firstOrNull { it.first == savedName }
                ?: ChatTranslator.languages[0]
        )
    }

    var menuOpen by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    // Voice
    val voice = remember { VoiceHelper(context) }
    var recording by remember { mutableStateOf(false) }
    var playingTime by remember { mutableStateOf(-1L) }
    val micPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted: Boolean ->
        if (granted) {
            Toast.makeText(
                context,
                "Microphone allowed. Hold the mic button to record.",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            Toast.makeText(
                context,
                "Microphone permission is needed for voice messages.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // Listen for messages live
    DisposableEffect(Unit) {
        val registration = db.collection("messages")
            .orderBy("time", Query.Direction.ASCENDING)
            .addSnapshotListener { snapshot, _ ->
                if (snapshot != null) {
                    messages = snapshot.toObjects(ChatMessage::class.java)
                }
            }
        onDispose {
            registration.remove()
            voice.stopPlaying()
        }
    }

    // Scroll to the newest message
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
    }

    Column(modifier = modifier.fillMaxSize()) {

        // Language picker
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("I read in:")
            Spacer(Modifier.width(8.dp))
            Box {
                OutlinedButton(onClick = { menuOpen = true }) { Text(targetLang.first) }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    ChatTranslator.languages.forEach { lang ->
                        DropdownMenuItem(
                            text = { Text(lang.first) },
                            onClick = {
                                targetLang = lang
                                prefs.edit().putString("readLang", lang.first).apply()
                                menuOpen = false
                            }
                        )
                    }
                }
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
        ) {
            items(messages) { m ->
                val mine = m.sender == myEmail

                // Translate this message whenever the chosen language changes
                var shown by remember(m.time, m.text, targetLang) { mutableStateOf(m.text) }
                LaunchedEffect(m.time, m.text, targetLang) {
                    if (m.text.isNotEmpty()) {
                        ChatTranslator.translate(m.text, targetLang.second) { shown = it }
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    horizontalAlignment = if (mine) Alignment.End else Alignment.Start
                ) {
                    Text(
                        text = if (mine) "You" else m.sender,
                        style = MaterialTheme.typography.labelSmall
                    )
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = if (mine) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            if (m.audio.isNotEmpty()) {
                                val isPlaying = playingTime == m.time
                                OutlinedButton(onClick = {
                                    if (isPlaying) {
                                        voice.stopPlaying()
                                        playingTime = -1L
                                    } else {
                                        playingTime = m.time
                                        voice.play(m.audio) { playingTime = -1L }
                                    }
                                }) {
                                    Text(if (isPlaying) "⏹ Stop" else "▶ Play voice message")
                                }
                            } else {
                                Text(shown)
                                if (shown != m.text) {
                                    Text(
                                        text = m.text,
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                placeholder = { Text(if (recording) "Recording... release to send" else "Type a message") },
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))

            // Hold to record, release to send
            Surface(
                shape = CircleShape,
                color = if (recording) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier
                    .size(48.dp)
                    .pointerInput(Unit) {
                        detectTapGestures(onPress = {
                            val granted = ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.RECORD_AUDIO
                            ) == PackageManager.PERMISSION_GRANTED

                            if (!granted) {
                                micPermission.launch(Manifest.permission.RECORD_AUDIO)
                            } else if (voice.startRecording()) {
                                recording = true
                                tryAwaitRelease()
                                recording = false
                                val audio = voice.stopRecording()
                                if (audio != null) {
                                    db.collection("messages").add(
                                        ChatMessage(
                                            sender = myEmail,
                                            text = "",
                                            time = System.currentTimeMillis(),
                                            audio = audio
                                        )
                                    )
                                } else {
                                    Toast.makeText(
                                        context,
                                        "Too short. Hold the button while you speak.",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            } else {
                                Toast.makeText(
                                    context,
                                    "Could not start recording.",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        })
                    }
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                    Text("🎤")
                }
            }

            Spacer(Modifier.width(8.dp))
            Button(onClick = {
                val text = input.trim()
                if (text.isNotEmpty()) {
                    db.collection("messages").add(
                        ChatMessage(myEmail, text, System.currentTimeMillis())
                    )
                    input = ""
                }
            }) { Text("Send") }
        }
    }
}
