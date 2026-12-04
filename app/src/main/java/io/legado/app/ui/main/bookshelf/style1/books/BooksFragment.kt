package io.legado.app.ui.main.bookshelf.style1.books

import android.annotation.SuppressLint
import android.app.Dialog
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.view.ViewConfiguration
import androidx.core.content.ContextCompat
import androidx.core.view.isGone
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.RecyclerView.Adapter.StateRestorationPolicy
import io.legado.app.R
import io.legado.app.base.BaseFragment
import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookGroup
import io.legado.app.databinding.FragmentBooksBinding
import io.legado.app.help.config.AppConfig
import io.legado.app.lib.dialogs.alert
import kotlinx.coroutines.flow.firstOrNull
import io.legado.app.lib.theme.accentColor
import io.legado.app.lib.theme.primaryColor
import io.legado.app.ui.book.info.BookInfoActivity
import io.legado.app.ui.book.manage.BookshelfManageActivity
import io.legado.app.ui.main.MainViewModel
import io.legado.app.utils.cnCompare
import io.legado.app.utils.GSON
import org.json.JSONObject
import io.legado.app.utils.flowWithLifecycleAndDatabaseChangeFirst
import io.legado.app.utils.observeEvent
import io.legado.app.utils.setEdgeEffectColor
import io.legado.app.utils.startActivity
import io.legado.app.utils.startActivityForBook
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max

/**
 * 书架界面
 */
/* WB pin helpers: 置顶状态存 variable JSON，避免与 order 冲突（新书 order 天生为负） */
private const val WB_PIN_KEY = "wbPin"
private const val WB_PIN_SEQ = "wbPinSeq"
private const val WB_PIN_ORDER_BASE = -2000000000

private fun Book.wbIsPinned(): Boolean {
    val v = variable ?: return false
    return runCatching { JSONObject(v).optBoolean(WB_PIN_KEY, false) }.getOrDefault(false)
}

private fun Book.wbSetPinned(pinned: Boolean, seq: Int) {
    val obj = runCatching { JSONObject(variable ?: "{}") }.getOrDefault(JSONObject())
    if (pinned) {
        obj.put(WB_PIN_KEY, true)
        obj.put(WB_PIN_SEQ, seq)
        order = WB_PIN_ORDER_BASE + seq
        durChapterTime = System.currentTimeMillis()
    } else {
        obj.remove(WB_PIN_KEY)
        obj.remove(WB_PIN_SEQ)
        order = 0
    }
    variable = obj.toString()
}

class BooksFragment() : BaseFragment(R.layout.fragment_books),
    BaseBooksAdapter.CallBack {

    constructor(position: Int, group: BookGroup) : this() {
        val bundle = Bundle()
        bundle.putInt("position", position)
        bundle.putLong("groupId", group.groupId)
        bundle.putInt("bookSort", group.getRealBookSort())
        bundle.putBoolean("enableRefresh", group.enableRefresh)
        bundle.putBoolean("onlyUpdateRead", group.onlyUpdateRead)
        arguments = bundle
    }

    private val binding by viewBinding(FragmentBooksBinding::bind)
    private val activityViewModel by activityViewModels<MainViewModel>()
    private val bookshelfLayout by lazy { AppConfig.bookshelfLayout }
    private val booksAdapter: BaseBooksAdapter<*> by lazy {
        when (bookshelfLayout) {
            0 -> {
                BooksAdapterList(requireContext(), this, this, viewLifecycleOwner.lifecycle)
            }
            1 -> {
                BooksAdapterList2(requireContext(), this, this, viewLifecycleOwner.lifecycle)
            }
            else -> {
                BooksAdapterGrid(requireContext(), this)
            }
        }
    }
    private var booksFlowJob: Job? = null
    var position = 0
        private set
    var groupId = -1L
        private set
    var bookSort = 0
        private set
    private var upLastUpdateTimeJob: Job? = null
    private var enableRefresh = true
    private var onlyUpdateRead = false
    private val bookshelfMargin by lazy { AppConfig.bookshelfMargin }
    private var itemCount = 0
    private var totalRows = 0

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        arguments?.let {
            position = it.getInt("position", 0)
            groupId = it.getLong("groupId", -1)
            bookSort = it.getInt("bookSort", 0)
            enableRefresh = it.getBoolean("enableRefresh", true)
            onlyUpdateRead = it.getBoolean("onlyUpdateRead", false)
            binding.refreshLayout.isEnabled = enableRefresh
        }
        initRecyclerView()
        upRecyclerData()
    }

    private fun initRecyclerView() {
        binding.rvBookshelf.setEdgeEffectColor(primaryColor)
        upFastScrollerBar()
        binding.refreshLayout.setColorSchemeColors(accentColor)
        binding.refreshLayout.setOnRefreshListener {
            binding.refreshLayout.isRefreshing = false
            activityViewModel.upToc(booksAdapter.getItems(), onlyUpdateRead)
        }
        if (bookshelfLayout >= 2) {
            binding.rvBookshelf.layoutManager = GridLayoutManager(context, bookshelfLayout)
            binding.rvBookshelf.setRecycledViewPool(activityViewModel.booksGridRecycledViewPool)
        } else {
            binding.rvBookshelf.layoutManager = LinearLayoutManager(context)
            binding.rvBookshelf.setRecycledViewPool(activityViewModel.booksListRecycledViewPool)
        }
        booksAdapter.stateRestorationPolicy = StateRestorationPolicy.PREVENT_WHEN_EMPTY
        binding.rvBookshelf.itemAnimator = null
        binding.rvBookshelf.adapter = booksAdapter
        /**
         * 应该是当初没有使用override val keepScrollPosition = true 加的代码
         * 最近阅读插入顶部时会造成滚动
         * 但是采用keepScrollPosition = true复原滚动后,代码就多余了
         * 采用下面代码反而会向上多滚动一个行
         * 再加上2025/12/19代码,因为下面的代码会出现很奇怪的自动滚动到顶部现象,没理出原因,注释掉下面代码
         * **/
//        booksAdapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
//            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
//                val layoutManager = binding.rvBookshelf.layoutManager
//                if (positionStart == 0 && itemCount == 1 && layoutManager is LinearLayoutManager) {
//                    val scrollTo = layoutManager.findFirstVisibleItemPosition() - itemCount
//                    binding.rvBookshelf.scrollToPosition(max(0, scrollTo))
//                }
//            }
//
//            override fun onItemRangeMoved(fromPosition: Int, toPosition: Int, itemCount: Int) {
//                val layoutManager = binding.rvBookshelf.layoutManager
//                if (toPosition == 0 && itemCount == 1 && layoutManager is LinearLayoutManager) {
//                    val scrollTo = layoutManager.findFirstVisibleItemPosition() - itemCount
//                    binding.rvBookshelf.scrollToPosition(max(0, scrollTo))
//                }
//            }
//        })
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
        startLastUpdateTimeJob()
    }

    private fun upFastScrollerBar() {
        val showBookshelfFastScroller = AppConfig.showBookshelfFastScroller
        binding.rvBookshelf.setFastScrollEnabled(showBookshelfFastScroller)
        if (showBookshelfFastScroller) {
            binding.rvBookshelf.scrollBarSize = 0
        } else {
            binding.rvBookshelf.scrollBarSize =
                ViewConfiguration.get(requireContext()).scaledScrollBarSize
        }
    }

    fun upBookSort(sort: Int) {
        binding.root.post {
            arguments?.putInt("bookSort", sort)
            bookSort = sort
            upRecyclerData()
        }
    }

    fun setEnableRefresh(enable: Boolean) {
        enableRefresh = enable
        binding.refreshLayout.isEnabled = enable
    }

    /**
     * 更新书籍列表信息
     */
    private fun upRecyclerData() {
        booksFlowJob?.cancel()
        booksFlowJob = viewLifecycleOwner.lifecycleScope.launch {
            appDb.bookDao.flowByGroup(groupId).map { raw ->
                // WB: 置顶书恒在最上，置顶内部按置顶序号(order)升序稳定排序，未置顶按原规则
                val pinned = raw.filter { it.wbIsPinned() }.sortedBy { it.order }
                val normal = raw.filterNot { it.wbIsPinned() }.let { list ->
                    when (bookSort) {
                    1 -> list.sortedByDescending { it.latestChapterTime }
                    2 -> list.sortedWith { o1, o2 ->
                        o1.name.cnCompare(o2.name)
                    }

                    3 -> list.sortedBy { it.order }

                    // 综合排序 issue #3192
                    4 -> list.sortedByDescending {
                        max(it.latestChapterTime, it.durChapterTime)
                    }
                    // 按作者排序
                    5 -> list.sortedWith { o1, o2 ->
                        o1.author.cnCompare(o2.author)
                    }

                        else -> list.sortedByDescending { it.durChapterTime }
                    }
                }
                pinned + normal
            }.flowWithLifecycleAndDatabaseChangeFirst(
                viewLifecycleOwner.lifecycle,
                Lifecycle.State.RESUMED,
                AppDatabase.BOOK_TABLE_NAME
            ).catch {
                AppLog.put("书架更新出错", it)
            }.conflate().flowOn(Dispatchers.Default).collect { list ->
                itemCount = list.size
                val spanCount = bookshelfLayout
                if (spanCount >= 2) {
                    totalRows = if (itemCount % spanCount == 0) itemCount / spanCount else itemCount / spanCount + 1
                }
                binding.tvEmptyMsg.isGone = itemCount > 0
                binding.refreshLayout.isEnabled = enableRefresh && itemCount > 0
                booksAdapter.setItems(list)
                delay(100)
            }
        }
    }

    private fun startLastUpdateTimeJob() {
        upLastUpdateTimeJob?.cancel()
        if (!AppConfig.showLastUpdateTime || bookshelfLayout >= 2) {
            return
        }
        upLastUpdateTimeJob = viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (isActive) {
                    booksAdapter.upLastUpdateTime()
                    delay(30 * 1000)
                }
            }
        }
    }

    fun getBooks(): List<Book> {
        return booksAdapter.getItems()
    }

    fun gotoTop() {
        if (AppConfig.isEInkMode) {
            binding.rvBookshelf.scrollToPosition(0)
        } else {
            binding.rvBookshelf.smoothScrollToPosition(0)
        }
    }

    fun getBooksCount(): Int {
        return booksAdapter.itemCount
    }

    override fun onDestroyView() {
        super.onDestroyView()
        /**
         * 将 RecyclerView 中的视图全部回收到 RecycledViewPool 中
         */
        binding.rvBookshelf.setItemViewCacheSize(0)
        binding.rvBookshelf.adapter = null
    }

    override fun open(book: Book) {
        startActivityForBook(book)
    }

    override fun openBookInfo(book: Book) {
        showBookActions(book)
    }


    private fun showBookActions(book: Book) {
        val ctx = requireContext()
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val dialog = Dialog(ctx)
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val bg = GradientDrawable()
            bg.setColor(ContextCompat.getColor(ctx, R.color.background))
            bg.cornerRadii = floatArrayOf(
                dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat(),
                dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat()
            )
            background = bg
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        fun addItem(label: String, action: () -> Unit) {
            val tv = TextView(ctx).apply {
                text = label
                textSize = 16f
                setTextColor(ContextCompat.getColor(ctx, R.color.primaryText))
                setPadding(dp(16), dp(14), dp(16), dp(14))
                minimumHeight = dp(48)
                setOnClickListener { dialog.dismiss(); action() }
            }
            box.addView(tv, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        addItem("查看详情") {
            startActivity<BookInfoActivity> {
                putExtra("name", book.name)
                putExtra("author", book.author)
            }
        }
        addItem(if (book.wbIsPinned()) "取消置顶" else "置顶") { pinBook(book) }
        addItem("听书") { startActivity<io.legado.app.ui.book.audio.AudioPlayActivity> { putExtra("bookUrl", book.bookUrl) } }
        addItem("移到文件夹") { showMoveToFolder(book) }
        addItem("新建文件夹并移入") { showNewFolderAndMove(book) }
        addItem("移到书架管理") { startActivity<BookshelfManageActivity>() }
        dialog.setContentView(box)
        dialog.window?.apply {
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.32f)
        }
        dialog.show()
    }

    private fun pinBook(book: Book) {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val b = appDb.bookDao.getBook(book.bookUrl) ?: book
            val wasPinned = b.wbIsPinned()
            val seq = if (wasPinned) 0 else {
                val maxSeq = appDb.bookDao.all
                    .filter { it.wbIsPinned() }
                    .mapNotNull { runCatching { JSONObject(it.variable ?: "{}").optInt(WB_PIN_SEQ, 0) }.getOrNull() }
                    .maxOrNull() ?: -1
                maxSeq + 1
            }
            b.wbSetPinned(!wasPinned, seq)
            appDb.bookDao.update(b)
            withContext(Dispatchers.Main) {
                toastOnUi(if (wasPinned) "已取消置顶" else "已置顶")
            }
        }
    }

    /** 长按书 → 移到已有文件夹（用 AlertDialog 单选） */
    private fun showMoveToFolder(book: Book) {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val groups = appDb.bookGroupDao.flowSelect().firstOrNull { it.isNotEmpty() }
                ?: appDb.bookGroupDao.all.filter { it.groupId > 0 }
            withContext(Dispatchers.Main) {
                if (groups.isEmpty()) {
                    toastOnUi("暂无文件夹，请先新建")
                    showNewFolderAndMove(book)
                    return@withContext
                }
                val names = groups.map { it.groupName }.toTypedArray()
                alert(title = "移到文件夹") {
                    items(names) { _, index ->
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

    /** 长按书 → 新建文件夹并移入 */
    private fun showNewFolderAndMove(book: Book) {
        val ctx = requireContext()
        val input = android.widget.EditText(ctx).apply { hint = "文件夹名称" }
        alert(title = "新建文件夹") {
            setView(input)
            positiveButton("创建并移入") {
                val name = input.text?.toString()?.trim()
                if (name.isNullOrBlank()) { toastOnUi("名称不能为空"); return@positiveButton }
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                    var g = appDb.bookGroupDao.getByName(name)
                    if (g == null && appDb.bookGroupDao.canAddGroup) {
                        g = io.legado.app.data.entities.BookGroup(
                            groupId = appDb.bookGroupDao.getUnusedId(),
                            groupName = name,
                            order = appDb.bookGroupDao.maxOrder + 1,
                            show = true,
                        )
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

    @SuppressLint("NotifyDataSetChanged")
    override fun observeLiveBus() {
        super.observeLiveBus()
        observeEvent<String>(EventBus.UP_BOOKSHELF) {
            booksAdapter.notification(it)
        }
        observeEvent<String>(EventBus.BOOKSHELF_REFRESH) {
            booksAdapter.notifyDataSetChanged()
            startLastUpdateTimeJob()
            upFastScrollerBar()
        }
    }
}
