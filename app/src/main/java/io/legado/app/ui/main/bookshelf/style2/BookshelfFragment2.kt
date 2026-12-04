package io.legado.app.ui.main.bookshelf.style2

import android.annotation.SuppressLint
import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.view.ViewConfiguration
import androidx.appcompat.widget.SearchView
import com.google.android.material.tabs.TabLayout
import androidx.core.view.isGone
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookGroup
import org.json.JSONObject
import io.legado.app.databinding.FragmentBookshelf2Binding
import io.legado.app.help.config.AppConfig
import io.legado.app.lib.dialogs.alert
import kotlinx.coroutines.flow.firstOrNull
import io.legado.app.lib.theme.accentColor
import io.legado.app.lib.theme.primaryColor
import io.legado.app.ui.book.group.GroupEditDialog
import io.legado.app.ui.book.info.BookInfoActivity
import io.legado.app.ui.book.search.SearchActivity
import io.legado.app.ui.main.bookshelf.BaseBookshelfFragment
import io.legado.app.utils.MenuExtensions
import io.legado.app.utils.cnCompare
import io.legado.app.utils.flowWithLifecycleAndDatabaseChangeFirst
import io.legado.app.utils.getCompatDrawable
import io.legado.app.utils.observeEvent
import io.legado.app.utils.setEdgeEffectColor
import io.legado.app.utils.setTintMutate
import io.legado.app.utils.showDialogFragment
import io.legado.app.utils.startActivity
import io.legado.app.utils.startActivityForBook
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max

/**
 * 书架界面
 */
class BookshelfFragment2() : BaseBookshelfFragment(R.layout.fragment_bookshelf2),
    SearchView.OnQueryTextListener,
    BaseBooksAdapter.CallBack {

    constructor(position: Int) : this() {
        val bundle = Bundle()
        bundle.putInt("position", position)
        arguments = bundle
    }

    private val binding by viewBinding(FragmentBookshelf2Binding::bind)
    private val bookshelfLayout by lazy { AppConfig.bookshelfLayout }
    private val booksAdapter: BaseBooksAdapter<*> by lazy {
        if (bookshelfLayout >= 2) {
            BooksAdapterGrid(requireContext(), this)
        } else {
            BooksAdapterList(requireContext(), this)
        }
    }
    private var bookGroups: List<BookGroup> = emptyList()
    private val bookGroupsFlow = MutableStateFlow<List<BookGroup>>(emptyList())
    private var groupItems: List<BookshelfGroupItem> = emptyList()
    private var booksFlowJob: Job? = null
    override var groupId = BookGroup.IdRoot
    override var books: List<Book> = emptyList()
    private var enableRefresh = true
    override var onlyUpdateRead = false
    private val bookshelfMargin by lazy { AppConfig.bookshelfMargin }
    private var itemCount = 0
    private var totalRows = 0
    private val tabLayout: TabLayout by lazy { binding.titleBar.findViewById(R.id.tab_layout) }
    private var suppressTabCallback = false

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        setSupportToolbar(binding.titleBar.toolbar)
        binding.titleBar.setNavigationOnClickListener { back() }
        bindShelfHeader(binding.shelfHeader)
        initChannelTabs()
        initRecyclerView()
        initBookGroupData()
        initBooksData()
    }

    private fun initRecyclerView() {
        binding.rvBookshelf.setEdgeEffectColor(primaryColor)
        binding.rvBookshelf.canHandleHorizontalSwipe = { offset ->
            adjacentBookshelfGroupId(bookGroups, groupId, offset) != null
        }
        binding.rvBookshelf.onHorizontalSwipe = ::switchBookGroup
        binding.fastScroller.attachRecyclerView(binding.rvBookshelf)
        upFastScrollerBar()
        binding.refreshLayout.setColorSchemeColors(accentColor)
        binding.refreshLayout.setOnRefreshListener {
            binding.refreshLayout.isRefreshing = false
            activityViewModel.upToc(books, onlyUpdateRead)
        }
        if (bookshelfLayout >= 2) {
            binding.rvBookshelf.layoutManager = GridLayoutManager(context, bookshelfLayout)
        } else {
            binding.rvBookshelf.layoutManager = LinearLayoutManager(context)
        }
        binding.rvBookshelf.adapter = booksAdapter
        /**
         * 采用 layoutManager?.onRestoreInstanceState(layoutState)
         * 恢复滚动位置
         * **/
        binding.rvBookshelf.itemAnimator =  null
        binding.rvBookshelf.addItemDecoration( object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(
                outRect: Rect,
                view: View,
                parent: RecyclerView,
                state: RecyclerView.State
            ) {
                val position = parent.getChildAdapterPosition(view)
                if (bookshelfLayout >= 2) {
                    val spanCount = bookshelfLayout
                    val rowIndex = position / spanCount
                    when (rowIndex) {
                        0 -> { //第一行加额外上边距
                            outRect.set(bookshelfMargin, bookshelfMargin + 24, bookshelfMargin, bookshelfMargin)
                        }
                        totalRows - 1 -> { //最后一行加额外下边距
                            outRect.set(bookshelfMargin, bookshelfMargin, bookshelfMargin, bookshelfMargin + 24)
                        }
                        else -> {
                            outRect.set(bookshelfMargin, bookshelfMargin, bookshelfMargin, bookshelfMargin)
                        }
                    }
                } else {
                    when (position) {
                        0 -> {
                            outRect.set(0, bookshelfMargin + 24, 0, bookshelfMargin)
                        }
                        itemCount - 1 -> {
                            outRect.set(0, bookshelfMargin, 0, bookshelfMargin + 24)
                        }
                        else -> {
                            outRect.set(0, bookshelfMargin, 0, bookshelfMargin)
                        }
                    }
                }
            }
        })
    }

    private fun upFastScrollerBar() {
        val show = AppConfig.showBookshelfFastScroller
        binding.fastScroller.isEnabled = show
        binding.rvBookshelf.scrollBarSize = if (show) {
            0
        } else {
            ViewConfiguration.get(requireContext()).scaledScrollBarSize
        }
    }

    override fun upGroup(data: List<BookGroup>) {
        if (data != bookGroups) {
            bookGroups = data
            bookGroupsFlow.value = data
        }
        // WB: 顶部频道 Tab = 数据里的「全部 + 频道组」（叶子分类组已被基类过滤）
        suppressTabCallback = true
        try {
            val currentTag = tabLayout.getTabAt(tabLayout.selectedTabPosition)?.tag
            tabLayout.removeAllTabs()
            data.forEach { g ->
                tabLayout.addTab(tabLayout.newTab().setText(g.groupName).setTag(g.groupId))
            }
            val wanted = when {
                currentTag is Long && data.any { it.groupId == currentTag } -> currentTag
                data.any { it.groupId == groupId } -> groupId
                else -> data.firstOrNull()?.groupId
            }
            if (wanted != null) {
                for (i in 0 until tabLayout.tabCount) {
                    if (tabLayout.getTabAt(i)?.tag == wanted) {
                        tabLayout.getTabAt(i)?.select()
                        break
                    }
                }
            }
        } finally {
            suppressTabCallback = false
        }
    }

    /** WB: 顶部频道 Tab 点击切换 */
    private fun initChannelTabs() {
        tabLayout.tabMode = TabLayout.MODE_SCROLLABLE
        tabLayout.isTabIndicatorFullWidth = false
        tabLayout.setSelectedTabIndicatorColor(requireContext().accentColor)
        tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                if (suppressTabCallback) return
                val gid = tab.tag as? Long ?: return
                if (gid != groupId) {
                    groupId = gid
                    initBooksData()
                }
            }
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
    }

    /** WB: groupId 变化时把顶部 Tab 高亮同步到所属频道 */
    private fun syncTabSelection() {
        suppressTabCallback = true
        try {
            val target: Long? = when {
                groupId == BookGroup.IdRoot || groupId == BookGroup.IdAll -> {
                    bookGroups.firstOrNull { it.groupId == BookGroup.IdAll }?.groupId
                        ?: bookGroups.firstOrNull()?.groupId
                }
                bookGroups.any { it.groupId == groupId } -> groupId
                else -> {
                    val cat = appDb.bookGroupDao.all.firstOrNull { it.groupId == groupId }
                    val chName = cat?.groupName?.substringBefore('·')
                    bookGroups.firstOrNull { it.groupName == chName }?.groupId
                }
            }
            if (target != null) {
                for (i in 0 until tabLayout.tabCount) {
                    if (tabLayout.getTabAt(i)?.tag == target) {
                        if (tabLayout.getTabAt(tabLayout.selectedTabPosition)?.tag != target) tabLayout.getTabAt(i)?.select()
                        break
                    }
                }
            }
        } finally {
            suppressTabCallback = false
        }
    }

    override fun upSort() {
        initBooksData()
    }

    private fun initBooksData() {
        upNavigationIcon()
        syncTabSelection()
        if (groupId == BookGroup.IdRoot) {
            if (isAdded) {
                binding.titleBar.title = getString(R.string.bookshelf)
                binding.refreshLayout.isEnabled = true
                enableRefresh = true
            }
        } else {
            bookGroups.firstOrNull {
                groupId == it.groupId
            }?.let {
                binding.titleBar.title = "${getString(R.string.bookshelf)}(${it.groupName})"
                binding.refreshLayout.isEnabled = it.enableRefresh
                enableRefresh = it.enableRefresh
                onlyUpdateRead = it.onlyUpdateRead
            }
        }
        booksFlowJob?.cancel()
        val currentGroupId = groupId
        booksFlowJob = viewLifecycleOwner.lifecycleScope.launch {
            val bookDao = appDb.bookDao
            val sortedBooksFlow = bookDao.flowByGroup(currentGroupId).map { currentBooks ->
                // WB: 置顶书恒在最上（置顶内部按置顶序号稳定），未置顶按原规则
                val sorted = sortBooks(currentBooks, currentGroupId)
                val pinned = sorted.filter {
                    runCatching { JSONObject(it.variable ?: "{}").optBoolean("wbPin", false) }.getOrDefault(false)
                }.sortedBy { it.order }
                val normal = sorted.filterNot {
                    runCatching { JSONObject(it.variable ?: "{}").optBoolean("wbPin", false) }.getOrDefault(false)
                }
                pinned + normal
            }
            // WB 两级导航：全部=频道文件夹卡片；频道=该频道分类文件夹卡片；分类=书
            val isChannel = currentGroupId > 0 && bookGroups.any {
                it.groupId == currentGroupId && !it.groupName.contains('·')
            }
            val channelName = if (isChannel) {
                bookGroups.firstOrNull { it.groupId == currentGroupId }?.groupName
            } else null
            val folderGroupsFlow: Flow<List<BookGroup>> = when {
                currentGroupId == BookGroup.IdRoot || currentGroupId == BookGroup.IdAll -> bookGroupsFlow
                channelName != null -> appDb.bookGroupDao.flowAll().map { all ->
                    all.filter { g -> g.groupId > 0 && g.show && g.groupName.startsWith("$channelName·") }
                }
                else -> flowOf(emptyList())
            }
            val booksFlow = combine(
                sortedBooksFlow,
                bookDao.flowBookshelfBooks(),
                folderGroupsFlow,
            ) { currentBooks, allBooks, folderGroups ->
                val items = buildBookshelfGroupItems(folderGroups, allBooks)
                val folderLevel = currentGroupId == BookGroup.IdRoot ||
                        currentGroupId == BookGroup.IdAll || isChannel
                (if (folderLevel) emptyList<Book>() else currentBooks) to items
            }.flowWithLifecycleAndDatabaseChangeFirst(
                viewLifecycleOwner.lifecycle,
                Lifecycle.State.RESUMED,
                AppDatabase.BOOK_TABLE_NAME,
                AppDatabase.BOOK_GROUP_TABLE_NAME,
            )
            booksFlow.catch {
                AppLog.put("书架更新出错", it)
            }.conflate().flowOn(Dispatchers.Default).collect { (currentBooks, items) ->
                if (groupId != currentGroupId) return@collect
                books = currentBooks
                groupItems = items
                booksAdapter.updateItems(currentGroupId)
                itemCount = getItemCount()
                val spanCount = bookshelfLayout
                if (spanCount >= 2) {
                    totalRows = if (itemCount % spanCount == 0) itemCount / spanCount else itemCount / spanCount + 1
                }
                binding.tvEmptyMsg.isGone = itemCount > 0
                binding.refreshLayout.isEnabled = enableRefresh && itemCount > 0
                delay(100)
            }
        }
    }

    private fun upNavigationIcon() {
        binding.titleBar.toolbar.apply {
            navigationIcon = if (groupId == BookGroup.IdRoot) {
                null
            } else {
                getCompatDrawable(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
            }
            navigationContentDescription = getString(R.string.back)
            navigationIcon?.setTintMutate(
                MenuExtensions.getMenuColor(
                    requireContext(),
                    transparentBar = binding.titleBar.usesTransparentForeground,
                )
            )
        }
    }

    private fun switchBookGroup(offset: Int) {
        val targetGroupId = adjacentBookshelfGroupId(bookGroups, groupId, offset) ?: return
        groupId = targetGroupId
        initBooksData()
    }

    private fun sortBooks(books: List<Book>, groupId: Long): List<Book> {
        return when (AppConfig.getBookSortByGroupId(groupId)) {
            1 -> books.sortedByDescending { it.latestChapterTime }
            2 -> books.sortedWith { first, second -> first.name.cnCompare(second.name) }
            3 -> books.sortedBy { it.order }
            4 -> books.sortedByDescending { max(it.latestChapterTime, it.durChapterTime) }
            else -> books.sortedByDescending { it.durChapterTime }
        }
    }

    fun back(): Boolean {
        if (groupId != BookGroup.IdRoot) {
            groupId = BookGroup.IdRoot
            initBooksData()
            return true
        }
        return false
    }

    override fun onQueryTextSubmit(query: String?): Boolean {
        SearchActivity.start(requireContext(), query)
        return false
    }

    override fun onQueryTextChange(newText: String?): Boolean {
        return false
    }

    override fun gotoTop() {
        if (AppConfig.isEInkMode) {
            binding.rvBookshelf.scrollToPosition(0)
        } else {
            binding.rvBookshelf.smoothScrollToPosition(0)
        }
    }

    override fun onItemClick(item: Any) {
        when (item) {
            is Book -> startActivityForBook(item)

            is BookGroup -> {
                groupId = item.groupId
                initBooksData()
            }
        }
    }

    override fun onItemLongClick(item: Any) {
        when (item) {
            is Book -> showBookActions2(item)

            is BookGroup -> showDialogFragment(GroupEditDialog(item))
        }
    }


    /** WB: 长按书底部气泡，含置顶/文件夹/详情 */
    private fun showBookActions2(book: Book) {
        val ctx = requireContext()
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val dialog = android.app.Dialog(ctx)
        val box = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val bg = android.graphics.drawable.GradientDrawable()
            bg.setColor(androidx.core.content.ContextCompat.getColor(ctx, R.color.background))
            bg.cornerRadii = floatArrayOf(dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat(),
                dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat())
            background = bg
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        fun addItem(label: String, action: () -> Unit) {
            val tv = android.widget.TextView(ctx).apply {
                text = label; textSize = 16f
                setTextColor(androidx.core.content.ContextCompat.getColor(ctx, R.color.primaryText))
                setPadding(dp(16), dp(14), dp(16), dp(14)); minimumHeight = dp(48)
                setOnClickListener { dialog.dismiss(); action() }
            }
            box.addView(tv, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val pinned = runCatching { JSONObject(book.variable ?: "{}").optBoolean("wbPin", false) }.getOrDefault(false)
        addItem("查看详情") { startActivity<BookInfoActivity> { putExtra("name", book.name); putExtra("author", book.author) } }
        addItem("听书") { startActivityForBook(book) { putExtra("readAloud", true) } }
        addItem(if (pinned) "取消置顶" else "置顶") { pinBook2(book) }
        addItem("移到文件夹") { moveToFolder2(book) }
        addItem("新建文件夹并移入") { newFolderAndMove2(book) }
        addItem("移到书架管理") { startActivity<io.legado.app.ui.book.manage.BookshelfManageActivity>() }
        dialog.setContentView(box)
        dialog.window?.apply {
            setGravity(android.view.Gravity.BOTTOM)
            setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.32f)
        }
        dialog.show()
    }

    private fun pinBook2(book: Book) {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val b = appDb.bookDao.getBook(book.bookUrl) ?: book
            val obj = runCatching { JSONObject(b.variable ?: "{}") }.getOrDefault(JSONObject())
            val wasPinned = obj.optBoolean("wbPin", false)
            if (wasPinned) {
                obj.remove("wbPin"); obj.remove("wbPinSeq"); b.order = 0
            } else {
                val maxSeq = appDb.bookDao.all.mapNotNull {
                    runCatching { JSONObject(it.variable ?: "{}").optInt("wbPinSeq", -1) }.getOrNull()
                }.maxOrNull() ?: -1
                val seq = maxSeq + 1
                obj.put("wbPin", true); obj.put("wbPinSeq", seq)
                b.order = -2000000000 + seq
                b.durChapterTime = System.currentTimeMillis()
            }
            b.variable = obj.toString()
            appDb.bookDao.update(b)
            withContext(Dispatchers.Main) { toastOnUi(if (wasPinned) "已取消置顶" else "已置顶") }
        }
    }

    private fun moveToFolder2(book: Book) {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val groups = appDb.bookGroupDao.all.filter { it.groupId > 0 }
            withContext(Dispatchers.Main) {
                if (groups.isEmpty()) { toastOnUi("暂无文件夹，请先新建"); newFolderAndMove2(book); return@withContext }
                val names = groups.map { it.groupName }.toTypedArray()
                alert(title = "移到文件夹") {
                    items(names.toList()) { _, index ->
                        val gid = groups[index].groupId
                        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                            appDb.bookDao.addGroup(listOf(book.bookUrl), gid)
                            withContext(Dispatchers.Main) { toastOnUi("已移到「${groups[index].groupName}」") }
                        }
                    }
                    negativeButton(R.string.cancel)
                }.show()
            }
        }
    }

    private fun newFolderAndMove2(book: Book) {
        val ctx = requireContext()
        val input = android.widget.EditText(ctx).apply { hint = "文件夹名称" }
        alert(title = "新建文件夹") {
            customView { input }
            positiveButton("创建并移入") {
                val name = input.text?.toString()?.trim()
                if (name.isNullOrBlank()) { toastOnUi("名称不能为空"); return@positiveButton }
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                    var g = appDb.bookGroupDao.getByName(name)
                    if (g == null && appDb.bookGroupDao.canAddGroup) {
                        g = io.legado.app.data.entities.BookGroup(
                            groupId = appDb.bookGroupDao.getUnusedId(), groupName = name,
                            order = appDb.bookGroupDao.maxOrder + 1, show = true)
                        appDb.bookGroupDao.insert(g)
                    }
                    g?.let { appDb.bookDao.addGroup(listOf(book.bookUrl), it.groupId) }
                    withContext(Dispatchers.Main) { toastOnUi("已建文件夹「$name」并移入") }
                }
            }
            negativeButton(R.string.cancel)
        }.show()
    }

    override fun isUpdate(bookUrl: String): Boolean {
        return activityViewModel.isUpdate(bookUrl)
    }

    fun getItemCount(): Int {
        return groupItems.size + books.size
    }

    override fun getItems(): List<Any> {
        return groupItems + books
    }

    @SuppressLint("NotifyDataSetChanged")
    override fun observeLiveBus() {
        super.observeLiveBus()
        observeEvent<String>(EventBus.UP_BOOKSHELF) {
            booksAdapter.notification(it)
        }
        observeEvent<String>(EventBus.BOOKSHELF_REFRESH) {
            booksAdapter.notifyDataSetChanged()
            upFastScrollerBar()
        }
    }

    override fun onDestroyView() {
        binding.rvBookshelf.canHandleHorizontalSwipe = null
        binding.rvBookshelf.onHorizontalSwipe = null
        binding.fastScroller.detachRecyclerView()
        super.onDestroyView()
    }
}

internal fun adjacentBookshelfGroupId(
    groups: List<BookGroup>,
    currentGroupId: Long,
    offset: Int,
): Long? {
    val currentIndex = groups.indexOfFirst { it.groupId == currentGroupId }
    if (currentIndex < 0) return null
    return groups.getOrNull(currentIndex + offset)?.groupId
}
