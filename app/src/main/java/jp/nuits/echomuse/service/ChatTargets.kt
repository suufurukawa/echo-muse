package jp.nuits.echomuse.service

import org.json.JSONObject
import java.io.File
import java.util.UUID

// Build #14: voice-call chat destinations (side chats), minimal port of the
// upstream ChatTargets idea without migrating to the SDK. The device keeps
// a map of spoken names to thread UUIDs; "Main" means no thread_id.
// A corrupted file must never silently fall back to the main chat, so load
// reports corruption separately and call start is blocked in that case.

data class ChatTargets(
    val selected: String = MAIN,
    val threads: Map<String, String> = emptyMap(),
) {
    val threadId: String?
        get() = if (selected == MAIN) null else threads[selected]

    companion object {
        const val MAIN = "Main"
    }
}

class ChatTargetsStore(private val file: File) {
    sealed interface LoadResult {
        data class Ok(val targets: ChatTargets) : LoadResult
        data object Corrupted : LoadResult
    }

    @Synchronized
    fun load(ownerKey: String): LoadResult {
        if (!file.exists()) return LoadResult.Ok(ChatTargets())
        return try {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            if (json.optString("owner_key", "") != ownerKey) {
                // Pairing changed: old destinations must not be reused.
                return LoadResult.Ok(ChatTargets())
            }
            val threadsJson = json.optJSONObject("threads") ?: JSONObject()
            val threads = mutableMapOf<String, String>()
            val keys = threadsJson.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                val id = threadsJson.optString(name, "")
                // Validate UUID shape; anything else is corruption.
                UUID.fromString(id)
                threads[name] = id
            }
            val selected = json.optString("selected", ChatTargets.MAIN)
            if (selected != ChatTargets.MAIN && selected !in threads) {
                return LoadResult.Corrupted
            }
            LoadResult.Ok(ChatTargets(selected = selected, threads = threads))
        } catch (_: Exception) {
            LoadResult.Corrupted
        }
    }

    @Synchronized
    fun save(ownerKey: String, targets: ChatTargets) {
        val threadsJson = JSONObject()
        for ((name, id) in targets.threads) threadsJson.put(name, id)
        val json = JSONObject()
            .put("owner_key", ownerKey)
            .put("selected", targets.selected)
            .put("threads", threadsJson)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(json.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(json.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }
}
