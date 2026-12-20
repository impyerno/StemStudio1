package com.sofia.stemstudio

import android.Manifest
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.sofia.stemstudio.audio.StemAudioEngine
import com.sofia.stemstudio.model.StemTrack
import java.io.File

class MainActivity : ComponentActivity() {
    private val engine = StemAudioEngine()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val projectDir = File(getExternalFilesDir(null), "project_demo").apply { mkdirs() }

        setContent {
            val permissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) {}

            LaunchedEffect(Unit) {
                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }

            var tracks by remember {
                mutableStateOf(
                    listOf(
                        StemTrack("drums", "Барабани", File(projectDir, "drums.wav")),
                        StemTrack("bass", "Бас китара", File(projectDir, "bass.wav")),
                        StemTrack("guitar", "Китара", File(projectDir, "guitar.wav")),
                        StemTrack("vocals", "Вокал", File(projectDir, "vocals.wav"))
                    )
                )
            }

            var status by remember { mutableStateOf("Готов за репетиция") }
            var offsetMs by remember { mutableStateOf(0f) }

            Surface(modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("StemStudio — Прототип", style = MaterialTheme.typography.headlineSmall)
                    Text(status, style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(12.dp))

                    LazyColumn(modifier = Modifier.weight(1f)) {
                        items(tracks, key = { it.id }) { track ->
                            Card(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Text("${track.name} ${if (track.file.exists()) "✓" else "(липсва файл)"}")
                                    Slider(
                                        value = track.volume,
                                        onValueChange = { v ->
                                            tracks = tracks.map { if (it.id == track.id) it.copy(volume = v) else it }
                                        },
                                        valueRange = 0f..1.5f
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        FilterChip(
                                            selected = track.isMuted,
                                            onClick = {
                                                tracks = tracks.map { if (it.id == track.id) it.copy(isMuted = !it.isMuted) else it }
                                            },
                                            label = { Text("Mute") }
                                        )
                                        FilterChip(
                                            selected = track.isSolo,
                                            onClick = {
                                                tracks = tracks.map { if (it.id == track.id) it.copy(isSolo = !it.isSolo) else it }
                                            },
                                            label = { Text("Solo") }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Text("Offset на солото: ${offsetMs.toInt()} ms")
                    Slider(value = offsetMs, onValueChange = { offsetMs = it }, valueRange = 0f..300f)

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            status = "Възпроизвеждане..."
                            engine.playAndOptionallyRecord(tracks) { status = "Спряно" }
                        }) { Text("Play") }

                        Button(onClick = {
                            val soloFile = File(projectDir, "solo_take.wav")
                            status = "Запис на соло..."
                            engine.playAndOptionallyRecord(tracks, soloFile) {
                                if (tracks.none { it.id == "solo_take" }) {
                                    tracks = tracks + StemTrack("solo_take", "Соло (запис)", soloFile, isRecordedTake = true)
                                }
                                status = "Записът е готов: solo_take.wav"
                            }
                        }) { Text("Rec Solo") }

                        Button(onClick = {
                            engine.stop()
                            status = "Спряно"
                        }) { Text("Stop") }
                    }

                    Spacer(Modifier.height(8.dp))
                    Button(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val mixFile = File(projectDir, "final_mix.wav")
                            engine.exportMix(tracks, mixFile, offsetMs.toInt())
                            status = "Експортиран микс: ${mixFile.name}"
                        }
                    ) { Text("Експорт на WAV микс") }
                }
            }
        }
    }
}
