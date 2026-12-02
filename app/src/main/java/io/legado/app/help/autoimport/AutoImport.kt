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
 * 目录: /sdcard/小说/<频道>/<分类>/xxx.epub  例: /sdcard/小说/起点/都市/a.epub
 * 组名 = "频道·分类"(如 起点·都市)。
 * ①新书自动导入; ②全部本地书(含已导入)按路径打组, 幂等。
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
        // bookUrl(path) -> 组名(频道·分类)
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

        val keys = pathGroup.keys.toList()
        // ① 分批查已存在(避免 SQLite IN 变量超限); 只导入真正没有的
        val existing = HashSet<String>()
        for (chunk in keys.chunked(500)) {
            existing.addAll(appDb.bookDao.findExistingBookUrls(chunk))
        }
        val fresh = keys.filter { it !in existing }
        if (fresh.isNotEmpty()) {
            runCatching { LocalBook.importFiles(fresh.map { File(it).toUri() }) }
        }

        // ② 全量打组: 每个 path 对应的 book(无论新旧)都打上组(幂等, addGroup 只补位)
        val byGroup = LinkedHashMap<String, MutableList<String>>()
        for ((path, g) in pathGroup) byGroup.getOrPut(g) { mutableListOf() }.add(path)
        runCatching {
            appDb.runInTransaction {
                val groupDao = appDb.bookGroupDao
                for ((name, paths) in byGroup) {
                    var group = groupDao.getByName(name)
                    if (group == null && groupDao.canAddGroup) {
                        val gid = groupDao.getUnusedId()
                        group = BookGroup(groupId = gid, groupName = name, order = groupDao.maxOrder + 1)
                        groupDao.insert(group)
                    }
                    group ?: continue
                    // 只给书架上真实存在的 bookUrl 打标; chunked 避免 IN 超限
                    for (chunk in paths.chunked(500)) {
                        val present = appDb.bookDao.findExistingBookUrls(chunk)
                        present.chunked(300).forEach { part ->
                            appDb.bookDao.addGroup(part, group.groupId)
                        }
                    }
                }
            }
        }
    }
}
