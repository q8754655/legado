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
 * 自动导入 + 按飞牛文件夹结构自动建书架分组。
 * 顶层只显示频道组(起点/非起点)，分类叶子组隐藏但保留打标；
 * 分类展示由底部导航“分类”页负责（左频道+右两列）。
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
        val channelPaths = LinkedHashMap<String, MutableList<String>>()
        for (dir in scanDirs) {
            val root = File(dir)
            if (!root.exists() || !root.isDirectory) {
                AppLog.put("AutoImport 目录不存在: $dir")
                continue
            }
            val channels = root.listFiles()?.filter { it.isDirectory } ?: continue
            for (channel in channels) {
                val cats = channel.listFiles()?.filter { it.isDirectory } ?: continue
                for (cat in cats) {
                    val groupName = "${channel.name}·${cat.name}"
                    cat.listFiles()?.forEach { f ->
                        if (f.isFile && f.name.endsWith(".epub", true)) {
                            pathGroup[f.absolutePath] = groupName
                            channelPaths.getOrPut(channel.name) { mutableListOf() }.add(f.absolutePath)
                        }
                    }
                }
            }
        }
        AppLog.put("AutoImport 扫描到 ${pathGroup.size} 本, ${pathGroup.values.distinct().size} 个分类, ${channelPaths.size} 个频道")
        if (pathGroup.isEmpty()) return@withContext

        val keys = pathGroup.keys.toList()
        val existing = HashSet<String>()
        val keyVariants = LinkedHashMap<String, List<String>>()
        for (k in keys) keyVariants[k] = listOf(k, "file://$k", "file:$k")
        for (chunk in keyVariants.values.flatten().chunked(400)) {
            runCatching { existing.addAll(appDb.bookDao.findExistingBookUrls(chunk)) }
        }
        val fresh = keys.filter { k -> keyVariants[k]!!.none { it in existing } }
        AppLog.put("AutoImport 已存在(existing=${existing.size}), 新书=${fresh.size}")
        if (fresh.isNotEmpty()) {
            runCatching { LocalBook.importFiles(fresh.map { File(it).toUri() }) }
                .onFailure { AppLog.put("AutoImport 导入异常: ${it.localizedMessage}") }
        }

        fun realUrls(paths: Collection<String>): List<String> {
            val urls = ArrayList<String>()
            for (chunk in paths.chunked(400)) {
                val variants = chunk.flatMap { listOf(it, "file://$it", "file:$it") }
                runCatching { urls.addAll(appDb.bookDao.findExistingBookUrls(variants)) }
            }
            return urls.distinct()
        }

        runCatching {
            appDb.runInTransaction {
                val groupDao = appDb.bookGroupDao
                // 隐藏内置“本地”组
                groupDao.getByID(BookGroup.IdLocal)?.let { local ->
                    if (local.show) {
                        local.show = false
                        groupDao.update(local)
                    }
                }
                var idx = 0
                for ((channel, paths) in channelPaths) {
                    var group = groupDao.getByName(channel)
                    if (group == null && groupDao.canAddGroup) {
                        val gid = groupDao.getUnusedId()
                        group = BookGroup(
                            groupId = gid,
                            groupName = channel,
                            order = -20 + idx,
                            bookSort = 3,
                            show = true
                        )
                        groupDao.insert(group)
                        AppLog.put("AutoImport 建频道组: $channel id=$gid")
                    }
                    idx++
                    group?.let { g ->
                        g.bookSort = 3
                        g.show = true
                        groupDao.update(g)
                        // 直接按 bookUrl 路径打频道位，导入未完成时也能立即显示 Tab
                        for (rootName in listOf("小说", "novels_all")) {
                            appDb.bookDao.addGroupByPath("%/$rootName/$channel/%", g.groupId)
                        }
                        AppLog.put("AutoImport 频道组打标: $channel id=${g.groupId}")
                    }
                }
                val byGroup = LinkedHashMap<String, MutableList<String>>()
                for ((path, g) in pathGroup) byGroup.getOrPut(g) { mutableListOf() }.add(path)
                for ((name, paths) in byGroup) {
                    var group = groupDao.getByName(name)
                    if (group == null && groupDao.canAddGroup) {
                        val gid = groupDao.getUnusedId()
                        group = BookGroup(groupId = gid, groupName = name, order = groupDao.maxOrder + 1)
                        groupDao.insert(group)
                        AppLog.put("AutoImport 建分类组: $name id=$gid")
                    }
                    group?.let { g ->
                        // 叶子分类组不在顶部 Tab 显示，但保留打标供详情页/管理页使用
                        g.show = false
                        g.bookSort = 3
                        groupDao.update(g)
                        val ch = name.substringBefore('·', "")
                        val cat = name.substringAfter('·', name)
                        if (ch.isNotBlank() && cat.isNotBlank()) {
                            for (rootName in listOf("小说", "novels_all")) {
                                appDb.bookDao.addGroupByPath("%/$rootName/$ch/$cat/%", g.groupId)
                            }
                        }
                    }
                }
            }
        }.onFailure { AppLog.put("AutoImport 打组异常: ${it.javaClass.simpleName} ${it.localizedMessage}") }
        AppLog.put("AutoImport 完成")
    }
}
