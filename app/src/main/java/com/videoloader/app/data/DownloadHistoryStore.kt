package com.videoloader.app.data

import android.content.Context
import com.videoloader.app.model.DownloadedItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class DownloadHistoryStore(context: Context) {

    private val file = File(context.filesDir, "download_history.json")
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private val lock = Any()
    private val _items = MutableStateFlow<List<DownloadedItem>>(loadFromDisk())
    val items: StateFlow<List<DownloadedItem>> = _items.asStateFlow()

    fun add(item: DownloadedItem) {
        synchronized(lock) {
            val updated = listOf(item) + _items.value.filterNot { it.id == item.id }
            _items.value = updated.take(100)
            saveToDisk(_items.value)
        }
    }

    fun remove(id: String) {
        synchronized(lock) {
            val updated = _items.value.filterNot { it.id == id }
            _items.value = updated
            saveToDisk(updated)
        }
    }

    fun clearAll() {
        synchronized(lock) {
            _items.value = emptyList()
            saveToDisk(emptyList())
        }
    }

    private fun loadFromDisk(): List<DownloadedItem> {
        return try {
            if (!file.exists()) return emptyList()
            json.decodeFromString<List<DownloadedItem>>(file.readText())
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveToDisk(items: List<DownloadedItem>) {
        try {
            file.writeText(json.encodeToString(items))
        } catch (_: Exception) {
            // Ignore write errors
        }
    }
}
