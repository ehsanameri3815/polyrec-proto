package com.polyrec.proto

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Process-wide status text shown by MainActivity (prototype only; no real state machine yet). */
object RecState {
    private val _status = MutableStateFlow("Idle")
    val status: StateFlow<String> = _status

    fun set(text: String) {
        _status.value = text
    }
}
