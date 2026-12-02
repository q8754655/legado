package io.legado.app.help.autoimport

import android.net.Uri
import androidx.core.net.toUri
import io.legado.app.data.appDb
import io.legado.app.model.localBook.LocalBook
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 自动导入: 定时扫描本地小说目录, 把新增的 epub 自动加入书架。
 * 目录来自 Syncthing 同步: /sdcard/小说 与 /sdcard/novels_all(ASCII 回退)。
 * 只导入书架里还没有的 bookUrl, 避免每次全量重解析。
 */
object AutoImport {

    private val scanDirs = listOf(
        "/sdcard/小说",
        "/sdcard/novels_all",
    )

    private const val FIRST_DELAY_MS = 15_000L
    private const val INTERVAL_MS = 10 * 60 * 1000L

    suspend fun startLoop() {
        delay(FIRST_DELAY_MS)
        while (true) {
            runCatching { scanOnce() }
            delay(INTERVAL_MS)
        }
    }

    private suspend fun scanOnce() = withContext(IO) {
        val candidates = ArrayList<Uri>()
        for (dir in scanDirs) {
            val root = File(dir)
            if (!root.exists() || !root.isDirectory) continue
            collectBooks(root, candidates, 0)
        }
        if (candidates.isEmpty()) return@withContext

        // FileDoc.toString() 对 file scheme 用 uri.path 作为 bookUrl
        val keys = candidates.map { uri -> if (uri.scheme == "file") uri.path ?: uri.toString() else uri.toString() }
        val existing = HashSet(appDb.bookDao.findExistingBookUrls(keys))
        val fresh = candidates.filterIndexed { i, _ -> keys[i] !in existing }
        if (fresh.isEmpty()) return@withContext

        runCatching { LocalBook.importFiles(fresh) }
    }

    private fun collectBooks(dir: File, out: MutableList<Uri>, depth: Int) {
        if (depth > 6) return
        val files = dir.listFiles() ?: return
        for (f in files) {
            if (f.isDirectory) {
                collectBooks(f, out, depth + 1)
            } else if (f.name.endsWith(".epub", true)) {
                out.add(f.toUri())
            }
        }
    }
}
