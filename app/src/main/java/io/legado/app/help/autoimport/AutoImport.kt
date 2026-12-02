package io.legado.app.help.autoimport

import androidx.core.net.toUri
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookGroup
import io.legado.app.model.localBook.LocalBook
import io.legado.app.constant.AppLog
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 自动导入 + 按飞牛文件夹结构自动建书架分组。带详细日志(确诊用)。
 */
object AutoImport {

    private val scanDirs = listOf("/sdcard/小说", "/sdcard/novels_all")
    private const val FIRST_DELAY_MS = 15_000L
    private const val INTERVAL_MS = 10 * 60 * 1000L

    suspend fun startLoop() {
        delay(FIRST_DELAY_MS)
        while (true) {
            runCatching { scanOnce() }.onFailure { AppLog.put("AutoImport scanOnce异常: ${it.localizedMessage}") }
            delay(INTERVAL_MS)
        }
    }

    private suspend fun scanOnce() = withContext(IO) {
        val pathGroup = LinkedHashMap<String, String>()
        for (dir in scanDirs) {
            val root = File(dir)
            if (!root.exists() || !root.isDirectory) {
                AppLog.put("AutoImport 目录不存在: $dir"); continue
            }
            val channels = root.listFiles()?.filter { it.isDirectory } ?: continue
            for (channel in channels) {
                val cats = channel.listFiles()?.filter { it.isDirectory } ?: continue
                for (cat in cats) {
                    val groupName = "${channel.name}·${cat.name}"
                    cat.listFiles()?.forEach { f ->
                        if (f.isFile && f.name.endsWith(".epub", true)) pathGroup[f.absolutePath] = groupName
                    }
                }
            }
        }
        AppLog.put("AutoImport 扫描到 ${pathGroup.size} 本, ${pathGroup.values.distinct().size} 个组")
        if (pathGroup.isEmpty()) return@withContext

        val keys = pathGroup.keys.toList()
        // DB里bookUrl可能是 file:// 前缀, 两种key都查
        val existing = HashSet<String>()
        val keyVariants = LinkedHashMap<String, List<String>>()
        for (k in keys) keyVariants[k] = listOf(k, "file://$k", "file:$k")
        val allVariants = keyVariants.values.flatten()
        for (chunk in allVariants.chunked(400)) {
            runCatching { existing.addAll(appDb.bookDao.findExistingBookUrls(chunk)) }
        }
        val fresh = keys.filter { k -> keyVariants[k]!!.none { it in existing } }
        AppLog.put("AutoImport 已存在(existing=${existing.size}), 新书=${fresh.size}")
        if (fresh.isNotEmpty()) {
            runCatching { LocalBook.importFiles(fresh.map { File(it).toUri() }) }
                .onFailure { AppLog.put("AutoImport 导入异常: ${it.localizedMessage}") }
        }

        // 全量打组: 用两种key查books表拿真实bookUrl
        val byGroup = LinkedHashMap<String, MutableList<String>>()
        for ((path, g) in pathGroup) byGroup.getOrPut(g) { mutableListOf() }.add(path)
        AppLog.put("AutoImport 开始打组, 组数=${byGroup.size}, canAddGroup=${appDb.bookGroupDao.canAddGroup}")
        var totalTagged = 0
        runCatching {
            appDb.runInTransaction {
                val groupDao = appDb.bookGroupDao
                for ((name, paths) in byGroup) {
                    var group = groupDao.getByName(name)
                    if (group == null && groupDao.canAddGroup) {
                        val gid = groupDao.getUnusedId()
                        group = BookGroup(groupId = gid, groupName = name, order = groupDao.maxOrder + 1)
                        groupDao.insert(group)
                        AppLog.put("AutoImport 建组: $name id=$gid")
                    }
                    group ?: continue
                    val realUrls = ArrayList<String>()
                    for (chunk in paths.chunked(400)) {
                        val variants = chunk.flatMap { listOf(it, "file://$it", "file:$it") }
                        runCatching { realUrls.addAll(appDb.bookDao.findExistingBookUrls(variants)) }
                    }
                    realUrls.chunked(300).forEach { part -> appDb.bookDao.addGroup(part, group.groupId) }
                    totalTagged += realUrls.size
                    if (realUrls.isNotEmpty()) AppLog.put("AutoImport 组 $name 打标 ${realUrls.size} 本")
                }
            }
        }.onFailure { AppLog.put("AutoImport 打组异常: ${it.javaClass.simpleName} ${it.localizedMessage}") }
        AppLog.put("AutoImport 完成, 累计打标 $totalTagged 本")
    }
}
