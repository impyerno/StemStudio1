package com.sofia.stemstudio.model

import java.io.File

data class StemTrack(
    val id: String,
    val name: String,
    val file: File,
    var volume: Float = 1.0f,
    var isMuted: Boolean = false,
    var isSolo: Boolean = false,
    var isRecordedTake: Boolean = false
)
