package com.opencode.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject

class Draft(raw: JSONObject = JSONObject()) {
    var text by mutableStateOf(raw.str("text").orEmpty())
    val files = mutableStateListOf<String>().apply { addAll(raw.optJSONArray("files").strings()) }
    val skills = mutableStateListOf<String>().apply { addAll(raw.optJSONArray("skills").strings()) }
    val agents = mutableStateListOf<String>().apply { addAll(raw.optJSONArray("agents").strings()) }
    var folder by mutableStateOf(raw.str("folder").orEmpty())
    fun receiveShare(value: String, paths: List<String>) {
        if (value.isNotBlank()) text = if (text.isBlank()) value else "$text\n$value"
        files.addAll(paths)
    }

    fun json() = jsonOf("text" to text, "files" to JSONArray(files), "skills" to JSONArray(skills), "agents" to JSONArray(agents), "folder" to folder)
}

internal fun savedDraftFiles(values: Collection<*>): Set<String> = values.filterIsInstance<String>()
    .flatMap { runCatching { JSONObject(it).optJSONArray("files").strings() }.getOrDefault(emptyList()) }
    .toSet()
