package com.kaorios.patcher.data.workspace

import com.kaorios.patcher.data.log.LogSink
import com.kaorios.patcher.domain.model.DexEditedEntry
import com.kaorios.patcher.domain.model.DexEditedMap
import com.kaorios.patcher.util.FileIo
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

object DexEditedStore {
    const val FILE_NAME = "dex_edited.json"

    private val lock = Any()
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    fun file(dexDecompDir: File) = File(dexDecompDir, FILE_NAME)

    fun read(dexDecompDir: File): MutableMap<String, DexEditedEntry> = synchronized(lock) {
        readLocked(dexDecompDir)
    }

    private fun readLocked(dexDecompDir: File): MutableMap<String, DexEditedEntry> {
        val f = file(dexDecompDir)
        if (!f.exists()) return linkedMapOf()
        return try {
            val raw = f.readText(Charsets.UTF_8)
            json.decodeFromString<MutableMap<String, DexEditedEntry>>(raw)
        } catch (e: Exception) {
            LogSink.e("DexEditedStore", "Failed to read ${f.absolutePath}", e)
            throw IllegalStateException("Corrupt or unreadable $FILE_NAME at ${f.absolutePath}: ${e.message}", e)
        }
    }

    fun write(dexDecompDir: File, map: DexEditedMap) = synchronized(lock) {
        writeLocked(dexDecompDir, map)
    }

    private fun writeLocked(dexDecompDir: File, map: DexEditedMap) {
        FileIo.writeTextAtomically(file(dexDecompDir), json.encodeToString(map))
    }

    fun update(
        dexDecompDir: File,
        transform: (MutableMap<String, DexEditedEntry>) -> Unit
    ): MutableMap<String, DexEditedEntry> = synchronized(lock) {
        val map = readLocked(dexDecompDir)
        transform(map)
        writeLocked(dexDecompDir, map)
        map
    }

    fun putEntry(dexDecompDir: File, dexName: String, entry: DexEditedEntry) = synchronized(lock) {
        val map = readLocked(dexDecompDir)
        map[dexName] = entry
        writeLocked(dexDecompDir, map)
    }

    fun setEditedFlag(dexDecompDir: File, dexName: String, value: Int) = synchronized(lock) {
        val map = readLocked(dexDecompDir)
        val existing = map[dexName] ?: DexEditedEntry()
        map[dexName] = existing.copy(value = value)
        writeLocked(dexDecompDir, map)
    }

    /**
     * Xoá entry [dexName] khỏi `dex_edited.json`. Dùng khi classesN bị xoá hoàn toàn
     * (vd remove hook khiến folder rỗng) để build không cố compile lại.
     */
    fun removeEntry(dexDecompDir: File, dexName: String): Boolean = synchronized(lock) {
        val map = readLocked(dexDecompDir)
        if (map.remove(dexName) == null) return@synchronized false
        writeLocked(dexDecompDir, map)
        true
    }
}
