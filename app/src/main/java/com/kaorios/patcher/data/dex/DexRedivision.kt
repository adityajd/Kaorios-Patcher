package com.kaorios.patcher.data.dex

import com.kaorios.patcher.data.log.LogSink
import com.kaorios.patcher.util.FileIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Phân phối lại smali đã giải nén vào các thư mục `classes/`, `classes2/`, `classes3/`… theo
 * giới hạn method/field count (mặc định 64000 — giới hạn dex cổ điển).
 *
 * Port logic từ `Dex-Redivision_template/MainActivity.kt`:
 * - Parse mỗi file smali → set hash64 (FNV-1a) của method + field refs (khai báo + sử dụng qua `->`).
 * - Sort theo relative path; ties break bằng size giảm dần.
 * - Bin-packing: thử bucket cuối (locality), rồi các bucket khác, cuối cùng tạo bucket mới.
 * - Sort buckets theo số method giảm dần, đặt tên `classes`, `classes2`, `classes3`, …
 * - Stage toàn bộ vào thư mục tạm trước khi thay thế các thư mục `classesN/` cũ (có rollback).
 */
object DexRedivision {

    private const val TAG = "DexRedivision"
    private const val FNV_OFFSET: Long = -3750763034362895579L
    private const val FNV_PRIME: Long = 1099511628211L
    private val CLASSES_DIR_RE = Regex("^classes(\\d*)$", RegexOption.IGNORE_CASE)

    fun hash64(s: String): Long {
        var h = FNV_OFFSET
        for (c in s) { h = h xor c.code.toLong(); h *= FNV_PRIME }
        return h
    }

    data class SmaliStats(
        val file: File,
        val methods: HashSet<Long> = HashSet(),
        val fields: HashSet<Long> = HashSet()
    ) {
        fun totalSize() = methods.size + fields.size
    }

    data class DexBucket(
        val methods: HashSet<Long> = HashSet(),
        val fields: HashSet<Long> = HashSet(),
        val files: MutableList<SmaliStats> = mutableListOf()
    ) {
        fun addFile(sf: SmaliStats) {
            methods.addAll(sf.methods); fields.addAll(sf.fields); files.add(sf)
        }
    }

    /**
     * Phân phối toàn bộ smali trong `<dexDecompDir>/<mergedSubdirName>/` thành nhiều thư mục
     * `<dexDecompDir>/classes[N]/`. Sau khi swap thành công, thư mục merged gốc và các thư mục
     * `classesN/` cũ bị xoá.
     *
     * @return tên các thư mục đã tạo (theo thứ tự — `classes` nhiều method nhất ở đầu).
     */
    suspend fun redivide(
        dexDecompDir: File,
        mergedSubdirName: String,
        limit: Int,
        onProgress: (stage: String, current: Int, total: Int) -> Unit = { _, _, _ -> }
    ): List<String> = withContext(Dispatchers.IO) {
        require(limit > 0) { "Redivision limit must be positive: $limit" }
        val mergedRoot = File(dexDecompDir, mergedSubdirName)
        require(mergedRoot.isDirectory) { "Merged dir does not exist: $mergedRoot" }

        // 1) List all smali (fail closed on unreadable directories)
        val allFiles = mergedRoot.walkTopDown()
            .onFail { _, ex -> throw ex }
            .filter { it.isFile && it.name.endsWith(".smali", ignoreCase = true) }
            .toList()
        val total = allFiles.size
        LogSink.i(TAG, "Parsing $total smali files, limit=$limit")
        if (total == 0) error("No smali files found in $mergedRoot")
        onProgress("Parse smali", 0, total)

        // 2) Parse method + field refs
        val stats = ArrayList<SmaliStats>(total)
        allFiles.forEachIndexed { i, f ->
            stats.add(parseSmali(f))
            val done = i + 1
            if (done % 500 == 0 || done == total) onProgress("Parse smali", done, total)
        }

        // 3) Sort: rel path, ties break by size desc
        stats.sortWith(Comparator { a, b ->
            val pa = a.file.relativeTo(mergedRoot).path
            val pb = b.file.relativeTo(mergedRoot).path
            val c = pa.compareTo(pb)
            if (c != 0) c else b.totalSize().compareTo(a.totalSize())
        })

        // 4) Bin-packing
        onProgress("Allocate dex buckets", 0, total)
        val buckets = ArrayList<DexBucket>()
        for ((idx, sf) in stats.withIndex()) {
            var added = false
            if (buckets.isNotEmpty()) {
                val last = buckets.last()
                if (canFit(last, sf, limit)) { last.addFile(sf); added = true }
            }
            if (!added) {
                for (b in buckets) {
                    if (canFit(b, sf, limit)) { b.addFile(sf); added = true; break }
                }
            }
            if (!added) {
                val nb = DexBucket()
                nb.addFile(sf); buckets.add(nb)
            }
            if ((idx + 1) % 1000 == 0) onProgress("Allocate dex buckets", idx + 1, total)
        }
        // Sort bucket by method count desc — bucket lớn nhất = classes.
        buckets.sortByDescending { it.methods.size }

        val names = (1..buckets.size).map { i -> if (i == 1) "classes" else "classes$i" }
        LogSink.i(
            TAG,
            "Created ${buckets.size} bucket(s): " +
                buckets.mapIndexed { i, b -> "${names[i]}(m=${b.methods.size},f=${b.fields.size})" }
                    .joinToString()
        )

        // 5) Stage full output into tempRoot by copying so mergedRoot & existing classesN remain intact on failure.
        val tempRoot = File(dexDecompDir, ".rediv_tmp")
        val backupRoot = File(dexDecompDir, ".rediv_bak")
        FileIo.deleteRecursively(tempRoot)
        FileIo.deleteRecursively(backupRoot)
        FileIo.ensureDir(tempRoot)
        var keepBackup = false
        try {
            val totalMove = buckets.sumOf { it.files.size }
            var stagedCount = 0
            onProgress("Move smali", 0, totalMove)

            buckets.forEachIndexed { i, b ->
                val dexDir = FileIo.ensureDir(File(tempRoot, names[i]))
                val dexCanonical = dexDir.canonicalFile.toPath().normalize()
                for (sf in b.files) {
                    val rel = sf.file.relativeTo(mergedRoot).path
                    val dest = File(dexDir, rel)
                    val destCanonical = dest.canonicalFile.toPath().normalize()
                    require(destCanonical.startsWith(dexCanonical) && destCanonical != dexCanonical) {
                        "Unsafe smali destination during redivision: $rel"
                    }
                    dest.parentFile?.let(FileIo::ensureDir)
                    sf.file.copyTo(dest, overwrite = true)
                    stagedCount++
                    if (stagedCount % 500 == 0 || stagedCount == totalMove) {
                        onProgress("Move smali", stagedCount, totalMove)
                    }
                }
            }

            // 6) Verify staged directories before touching originals.
            val stagedDirs = tempRoot.listFiles()
                ?: throw IOException("Failed to list staging directory: ${tempRoot.absolutePath}")
            val stagedNames = stagedDirs.map { it.name }.toSet()
            check(stagedDirs.size == names.size && stagedNames == names.toSet()) {
                "Staging mismatch: expected=${names.sorted()}, actual=${stagedNames.sorted()}"
            }

            val existingClassesDirs = (dexDecompDir.listFiles()
                ?: throw IOException("Failed to list directory: ${dexDecompDir.absolutePath}"))
                .filter { it.isDirectory && CLASSES_DIR_RE.matches(it.name) }

            // Swap existing classesN -> backupRoot, then tempRoot/classesN -> dexDecompDir/classesN (rollback on failure).
            val movedToBackup = mutableListOf<Pair<File, File>>()
            val movedToTarget = mutableListOf<File>()
            try {
                if (existingClassesDirs.isNotEmpty()) {
                    FileIo.ensureDir(backupRoot)
                    for (oldDir in existingClassesDirs) {
                        val bak = File(backupRoot, oldDir.name)
                        FileIo.moveAtomically(oldDir, bak)
                        movedToBackup.add(oldDir to bak)
                    }
                }
                for (sub in stagedDirs.sortedBy { it.name }) {
                    val target = File(dexDecompDir, sub.name)
                    FileIo.moveAtomically(sub, target)
                    movedToTarget.add(target)
                }
            } catch (t: Throwable) {
                for (target in movedToTarget.asReversed()) {
                    runCatching { FileIo.deleteRecursively(target) }
                }
                for ((oldDir, bak) in movedToBackup.asReversed()) {
                    runCatching { FileIo.moveAtomically(bak, oldDir) }
                        .onFailure { keepBackup = true }
                }
                throw t
            }

            // Commit succeeded: remove backup and original mergedRoot (if it was outside existingClassesDirs).
            runCatching { FileIo.deleteRecursively(backupRoot) }
                .onFailure { LogSink.w(TAG, "Failed to remove backup dir ${backupRoot.absolutePath}: ${it.message}") }
            if (mergedRoot.exists()) {
                FileIo.deleteRecursively(mergedRoot)
            }
        } finally {
            runCatching { FileIo.deleteRecursively(tempRoot) }
                .onFailure { LogSink.w(TAG, "Failed to clean staging dir ${tempRoot.absolutePath}: ${it.message}") }
            if (!keepBackup && backupRoot.exists()) {
                runCatching { FileIo.deleteRecursively(backupRoot) }
                    .onFailure { LogSink.w(TAG, "Failed to clean backup dir ${backupRoot.absolutePath}: ${it.message}") }
            }
        }

        LogSink.i(TAG, "Redivide complete — ${names.size} dex folder(s)")
        names
    }

    // -------- Parsers & bin-packing helpers (port 1:1 từ template) --------

    fun parseSmali(file: File): SmaliStats {
        val sf = SmaliStats(file)
        var currentClass: String? = null
        file.bufferedReader().useLines { lines ->
            for (rawLine in lines) {
                var t = rawLine.trim()
                val hashIdx = t.indexOf('#')
                if (hashIdx >= 0) t = t.substring(0, hashIdx).trim()
                if (t.isEmpty()) continue

                if (t.startsWith(".class ")) {
                    val idx = t.lastIndexOf(' ')
                    if (idx > 0) currentClass = t.substring(idx + 1)
                } else if (currentClass != null) {
                    if (t.startsWith(".field ")) {
                        val colonIdx = t.indexOf(':')
                        if (colonIdx > 0) {
                            var start = t.substring(0, colonIdx).lastIndexOf(' ')
                            if (start < 0) start = 0
                            var end = t.indexOf(' ', colonIdx)
                            if (end == -1) end = t.length
                            if (start >= 0 && start < end) {
                                val name = t.substring(start + 1, end)
                                sf.fields.add(hash64("$currentClass->$name"))
                            }
                        }
                    } else if (t.startsWith(".method ")) {
                        val parenIdx = t.indexOf('(')
                        if (parenIdx > 0) {
                            val start = t.substring(0, parenIdx).lastIndexOf(' ')
                            var end = t.indexOf(' ', parenIdx)
                            if (end == -1) end = t.length
                            if (start >= 0 && start < end) {
                                val name = t.substring(start + 1, end)
                                sf.methods.add(hash64("$currentClass->$name"))
                            }
                        }
                    }
                }

                // External references via `->`
                var arrow = t.indexOf("->")
                while (arrow > 0) {
                    var start = arrow
                    while (start > 0 && " ,{}(\"".indexOf(t[start - 1]) == -1) start--
                    var end = arrow + 2
                    while (end < t.length && " ,{}\"'".indexOf(t[end]) == -1) end++
                    if (start < arrow) {
                        val ref = t.substring(start, end)
                        if (ref.indexOf('(') > 0) sf.methods.add(hash64(ref))
                        else sf.fields.add(hash64(ref))
                    }
                    arrow = t.indexOf("->", end)
                }
            }
        }
        return sf
    }

    private fun canFit(target: DexBucket, sf: SmaliStats, limit: Int): Boolean {
        val curM = target.methods.size
        var newM = 0
        for (m in sf.methods) {
            if (!target.methods.contains(m)) {
                newM++
                if (curM + newM > limit) return false
            }
        }
        val curF = target.fields.size
        var newF = 0
        for (f in sf.fields) {
            if (!target.fields.contains(f)) {
                newF++
                if (curF + newF > limit) return false
            }
        }
        return true
    }
}
