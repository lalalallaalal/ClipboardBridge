package com.lala.clipboardbridge.sharing

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit

class SharingPreferences(context: Context) {
    private val store = context.getSharedPreferences("clipboardbridge.sharing", Context.MODE_PRIVATE)
    var immediate by mutableStateOf(store.getBoolean("immediate", false))
        private set
    fun updateImmediate(enabled: Boolean) {
        immediate = enabled
        store.edit { putBoolean("immediate", enabled) }
    }
}
