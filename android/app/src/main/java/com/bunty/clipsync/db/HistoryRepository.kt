package com.bunty.clipsync.db

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class HistoryRepository private constructor(context: Context) {
    private val prefs = context.getSharedPreferences("clipsync_history", Context.MODE_PRIVATE)
    private val gson = Gson()
    private val historyKey = "history_list"

    private val _allHistory = MutableStateFlow<List<HistoryEntity>>(loadHistory())
    val allHistory: StateFlow<List<HistoryEntity>> = _allHistory

    private fun loadHistory(): List<HistoryEntity> {
        val json = prefs.getString(historyKey, null) ?: return emptyList()
        return try {
            val type = object : TypeToken<List<HistoryEntity>>() {}.type
            val parsed: List<HistoryEntity> = gson.fromJson(json, type) ?: emptyList()
            @Suppress("SENSELESS_COMPARISON")
            val valid = parsed.filter { entry ->
                entry != null &&
                    entry.id != null &&
                    entry.content != null &&
                    entry.direction != null &&
                    entry.type != null
            }
            if (valid.size != parsed.size) {
                prefs.edit().putString(historyKey, gson.toJson(valid)).apply()
            }
            valid
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun saveHistory(list: List<HistoryEntity>) {
        val json = gson.toJson(list)
        prefs.edit().putString(historyKey, json).apply()
        _allHistory.value = list
    }

    private val historyLock = Any()

    fun insert(entity: HistoryEntity) {
        synchronized(historyLock) {
            val currentList = _allHistory.value.toMutableList()
            // Add to the top
            currentList.add(0, entity)
            // Keep max 100 items
            while (currentList.size > 100) {
                currentList.removeAt(currentList.lastIndex)
            }
            saveHistory(currentList)
        }
    }

    fun clearAll() {
        synchronized(historyLock) {
            saveHistory(emptyList())
        }
    }

    fun addSent(content: String, type: String = "Text", isSuccess: Boolean = true) {
        insert(HistoryEntity(
            content = content,
            direction = "Sent to Mac",
            timestamp = System.currentTimeMillis(),
            isSuccess = isSuccess,
            type = type
        ))
    }

    fun addReceived(content: String, type: String = "Text", isSuccess: Boolean = true) {
        insert(HistoryEntity(
            content = content,
            direction = "Received from Mac",
            timestamp = System.currentTimeMillis(),
            isSuccess = isSuccess,
            type = type
        ))
    }

    companion object {
        @Volatile
        private var instance: HistoryRepository? = null

        fun getInstance(context: Context): HistoryRepository {
            return instance ?: synchronized(this) {
                instance ?: HistoryRepository(context).also { instance = it }
            }
        }
    }
}
