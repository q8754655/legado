package io.legado.app.help.autoimport

import android.net.Uri
import androidx.core.net.toUri
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookGroup
import io.legado.app.model.localBook.LocalBook
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 自动导入 + 按飞牛文件夹结构自动建书架分组。
 *
 * 目录: /sdcard/小说/<频道>/<分类>/xxx.epub  例: /sdcard/小说/起点/都市/a.epub
 * 频道=起点/非起点, 分类=都市/玄幻/仙侠..., 组名="起点·都市"。
 * 只导入书架里还没有的 bookUrl; 导入后按组名 addGroup(幂等, 已打标不会重复)。
 */
object AutoImport {

    private val scanDirs = listOf("/sdcard/小说", "/sdcard/novels_all")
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
        // path -> groupName(频道·分类)
        val pathGroup = LinkedHashMap<String, String>()
        for (dir in scanDirs) {
            val root = File(dir)
            if (!root.exists() || !root.isDirectory) continue
            val channels = root.listFiles()?.filter { it.isDirectory } ?: continue
            for (channel in channels) {
                val cats = channel.listFiles()?.filter { it.isDirectory } ?: continue
                for (cat in cats) {
                    val groupName = "${channel.name}·${cat.name}"
                    cat.listFiles()?.forEach { f ->
                        if (f.isFile && f.name.endsWith(".epub", true)) {
                            pathGroup[f.absolutePath] = groupName
                        }
                    }
                }
            }
        }
        if (pathGroup.isEmpty()) return@withContext

        val uris = pathGroup.keys.map { File(it).toUri() }
        val keys = uris.map { uri -> if (uri.scheme == "file") uri.path ?: uri.toString() else uri.toString() }
        val existing = HashSet(appDb.bookDao.findExistingBookUrls(keys))
        val freshIdx = keys.indices.filter { keys[it] !in existing }
        if (freshIdx.isEmpty()) return@withContext

        val freshUris = freshIdx.map { uris[it] }
        val (_, importedBooks) = LocalBook.importFiles(freshUris)
        if (importedBooks.isEmpty()) return@withContext

        // 按组名聚合新导入的 bookUrl
        val byGroup = LinkedHashMap<String, MutableList<String>>()
        for (book in importedBooks) {
            val key = if (book.bookUrl.startsWith("file://")) book.bookUrl.removePrefix("file://") else book.bookUrl
            val g = pathGroup[key] ?: continue
            byGroup.getOrPut(g) { mutableListOf() }.add(book.bookUrl)
        }

        runCatching {
            appDb.runInTransaction {
                val groupDao = appDb.bookGroupDao
                for ((name, urls) in byGroup) {
                    var group = groupDao.getByName(name)
                    if (group == null && groupDao.canAddGroup) {
                        val gid = groupDao.getUnusedId()
                        group = BookGroup(groupId = gid, groupName = name, order = groupDao.maxOrder + 1)
                        groupDao.insert(group)
                    }
                    group?.let { g ->
                        urls.chunked(900).forEach { chunk -> appDb.bookDao.addGroup(chunk, g.groupId) }
                    }
                }
            }
        }
    }
}
