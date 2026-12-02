package com.LiveTalk.livetalk

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

@Composable
fun ImageTranslateScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val prefs = context.getSharedPreferences("livetalk", Context.MODE_PRIVATE)
    val savedName = prefs.getString("readLang", "English")
    val target = ChatTranslator.languages.firstOrNull { it.first == savedName }
        ?: ChatTranslator.languages[0]

    var status by remember { mutableStateOf("Pick a photo that contains text.") }
    var found by remember { mutableStateOf("") }
    var translated by remember { mutableStateOf("") }

    fun readImage(uri: Uri) {
        status = "Reading text..."
        found = ""
        translated = ""
        val image = try {
            InputImage.fromFilePath(context, uri)
        } catch (e: Exception) {
            status = "Could not open the image."
            return
        }

        val latin = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val devanagari = TextRecognition.getClient(
            DevanagariTextRecognizerOptions.Builder().build()
        )

        latin.process(image)
            .addOnSuccessListener { r1 ->
                devanagari.process(image)
                    .addOnSuccessListener { r2 ->
                        val text = if (r2.text.length > r1.text.length) r2.text else r1.text
                        if (text.isBlank()) {
                            status = "No text found in this image."
                        } else {
                            found = text
                            status = "Translating to ${target.first}..."
                            ChatTranslator.translate(text, target.second) {
                                translated = it
                                status = "Done."
                            }
                        }
                    }
                    .addOnFailureListener {
                        // Latin result only
                        if (r1.text.isBlank()) {
                            status = "No text found in this image."
                        } else {
                            found = r1.text
                            status = "Translating to ${target.first}..."
                            ChatTranslator.translate(r1.text, target.second) {
                                translated = it
                                status = "Done."
                            }
                        }
                    }
            }
            .addOnFailureListener { status = "Could not read the image." }
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) readImage(uri)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Text("Image text translation", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(4.dp))
        Text("Translating into: ${target.first} (change it in the Chat tab)")
        Spacer(Modifier.height(12.dp))

        Button(onClick = { picker.launch("image/*") }) { Text("Pick a photo") }
        Spacer(Modifier.height(8.dp))
        Text(status, style = MaterialTheme.typography.labelMedium)

        if (found.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            Text("Text in the photo:", style = MaterialTheme.typography.titleSmall)
            Text(found)
        }
        if (translated.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            Text("Translation:", style = MaterialTheme.typography.titleSmall)
            Text(translated)
        }
    }
}
