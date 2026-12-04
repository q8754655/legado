package io.legado.app.ui.main.bookshelf

import android.annotation.SuppressLint
import android.app.Dialog
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.content.Intent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.view.indices
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LiveData
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.VMBaseFragment
import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.data.AppDatabase
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookGroup
import io.legado.app.databinding.DialogBookshelfConfigBinding
import io.legado.app.databinding.DialogEditTextBinding
import io.legado.app.databinding.ViewBookshelfHeaderBinding
import io.legado.app.help.DirectLinkUpload
import io.legado.app.help.book.readProgress
import io.legado.app.help.config.AppConfig
import io.legado.app.lib.dialogs.alert
import io.legado.app.ui.about.AppLogDialog
import io.legado.app.ui.book.cache.CacheActivity
import io.legado.app.ui.book.group.GroupManageDialog
import io.legado.app.ui.book.import.local.ImportBookActivity
import io.legado.app.ui.book.import.remote.RemoteBookActivity
import io.legado.app.ui.book.info.BookInfoActivity
import io.legado.app.ui.book.manage.BookshelfManageActivity
import io.legado.app.ui.book.search.SearchActivity
import io.legado.app.ui.file.HandleFileContract
import io.legado.app.ui.main.MainFragmentInterface
import io.legado.app.ui.main.MainViewModel
import io.legado.app.ui.widget.dialog.WaitDialog
import io.legado.app.utils.checkByIndex
import io.legado.app.utils.flowWithLifecycleAndDatabaseChangeFirst
import io.legado.app.utils.getCheckedIndex
import io.legado.app.utils.gone
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.postEvent
import io.legado.app.utils.readText
import io.legado.app.utils.sendToClip
import io.legado.app.utils.showDialogFragment
import io.legado.app.utils.startActivity
import io.legado.app.utils.startActivityForBook
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

abstract class BaseBookshelfFragment(layoutId: Int) : VMBaseFragment<BookshelfViewModel>(layoutId),
    MainFragmentInterface {

    override val position: Int? get() = arguments?.getInt("position")

    val activityViewModel by activityViewModels<MainViewModel>()
    override val viewModel by viewModels<BookshelfViewModel>()

    private val importBookshelf = registerForActivityResult(HandleFileContract()) {
        kotlin.runCatching {
            it.uri?.readText(requireContext())?.let { text ->
                viewModel.importBookshelf(text, groupId)
            }
        }.onFailure {
            toastOnUi(it.localizedMessage ?: "ERROR")
        }
    }
    private val exportResult = registerForActivityResult(HandleFileContract()) {
        it.uri?.let { uri ->
            alert(R.string.export_success) {
                if (uri.toString().isAbsUrl()) {
                    setMessage(DirectLinkUpload.getSummary())
                }
                val alertBinding = DialogEditTextBinding.inflate(layoutInflater).apply {
                    editView.hint = getString(R.string.path)
                    editView.setText(uri.toString())
                }
                customView { alertBinding.root }
                okButton {
                    requireContext().sendToClip(uri.toString())
                }
            }
        }
    }
    abstract val groupId: Long
    abstract val books: List<Book>
    abstract var onlyUpdateRead: Boolean
    private var groupsLiveData: LiveData<List<BookGroup>>? = null
    private val waitDialog by lazy {
        WaitDialog(requireContext()).apply {
            setOnCancelListener {
                viewModel.addBookJob?.cancel()
            }
        }
    }

    private var shelfHeaderBinding: ViewBookshelfHeaderBinding? = null
    private var continueBook: Book? = null
    private var shelfHeaderFlowJob: Job? = null

    override fun onDestroyView() {
        shelfHeaderFlowJob?.cancel()
        shelfHeaderFlowJob = null
        shelfHeaderBinding = null
        continueBook = null
        super.onDestroyView()
    }

    fun bindShelfHeader(header: ViewBookshelfHeaderBinding) {
        shelfHeaderBinding = header
        header.continueReading.setOnClickListener {
            continueBook?.let { startActivityForBook(it) }
        }
        header.continueReading.setOnLongClickListener {
            continueBook?.let { book ->
                startActivity(
                    Intent(requireContext(), BookInfoActivity::class.java).apply {
                        putExtra("name", book.name)
                        putExtra("author", book.author)
                    }
                )
                true
            } ?: false
        }
        subscribeShelfHeaderRefresh()
    }

    private fun subscribeShelfHeaderRefresh() {
        shelfHeaderFlowJob?.cancel()
        shelfHeaderFlowJob = null
        continueBook = null
        val header = shelfHeaderBinding ?: return
        val showRecentReading = AppConfig.showBookshelfRecentReading
        val showBookshelfStats = AppConfig.showBookshelfStats
        header.tvShelfStats.visibility = if (showBookshelfStats) View.VISIBLE else View.GONE
        header.continueReading.gone()
        header.root.visibility = if (showBookshelfStats) View.VISIBLE else View.GONE
        if (!showRecentReading && !showBookshelfStats) return

        shelfHeaderFlowJob = viewLifecycleOwner.lifecycleScope.launch {
            appDb.bookDao.flowShelfBookCount()
                .flowWithLifecycleAndDatabaseChangeFirst(
                    viewLifecycleOwner.lifecycle,
                    Lifecycle.State.RESUMED,
                    AppDatabase.BOOK_TABLE_NAME
                )
                .catch { AppLog.put("书架头部刷新出错", it) }
                .conflate()
                .flowOn(Dispatchers.Default)
                .collect { bookCount ->
                    val currentHeader = shelfHeaderBinding ?: return@collect
                    val (book, readingCount) = withContext(Dispatchers.IO) {
                        val book = if (showRecentReading) {
                            appDb.bookDao.lastReadBookOnShelf
                        } else {
                            null
                        }
                        val readingCount = if (showBookshelfStats) {
                            appDb.bookDao.readingCount
                        } else {
                            0
                        }
                        book to readingCount
                    }
                    if (shelfHeaderBinding !== currentHeader) return@collect
                    continueBook = book
                    if (showBookshelfStats) {
                        currentHeader.tvShelfStats.text =
                            getString(R.string.bookshelf_stats, bookCount, readingCount)
                    }
                    currentHeader.root.visibility =
                        if (showBookshelfStats || book != null) View.VISIBLE else View.GONE
                    if (book == null) {
                        currentHeader.continueReading.gone()
                        return@collect
                    }
                    currentHeader.continueReading.visibility = View.VISIBLE
                    currentHeader.tvContinueName.text = book.name
                    currentHeader.tvContinueChapter.text = book.durChapterTitle
                        .takeIf { it?.isNotBlank() == true }
                        ?: getString(R.string.read_not_started)
                    currentHeader.tvContinuePercent.text =
                        "${((book.readProgress() ?: 0f) * 100).roundToInt().coerceIn(0, 100)}%"
                }
        }
    }

    abstract fun gotoTop()

    override fun onCompatCreateOptionsMenu(menu: Menu) {
        menuInflater.inflate(R.menu.main_bookshelf, menu)
    }

    override fun onCompatOptionsItemSelected(item: MenuItem) {
        super.onCompatOptionsItemSelected(item)
        when (item.itemId) {
            R.id.menu_remote -> startActivity<RemoteBookActivity>()
            R.id.menu_search -> startActivity<SearchActivity>()
            R.id.menu_update_toc -> activityViewModel.upToc(books, onlyUpdateRead)
            R.id.menu_bookshelf_layout -> configBookshelf()
            R.id.menu_group_manage -> showDialogFragment<GroupManageDialog>()
            R.id.menu_add_local -> startActivity<ImportBookActivity>()
            R.id.menu_add_url -> showAddBookByUrlAlert()
            R.id.menu_bookshelf_manage -> startActivity<BookshelfManageActivity> {
                putExtra("groupId", groupId)
            }

            R.id.menu_download -> startActivity<CacheActivity> {
                putExtra("groupId", groupId)
            }

            R.id.menu_export_bookshelf -> viewModel.exportBookshelf(books) { file ->
                exportResult.launch {
                    mode = HandleFileContract.EXPORT
                    fileData =
                        HandleFileContract.FileData("bookshelf.json", file, "application/json")
                }
            }

            R.id.menu_import_bookshelf -> importBookshelfAlert(groupId)
            R.id.menu_log -> showDialogFragment<AppLogDialog>()
        }
    }

    protected fun initBookGroupData() {
        groupsLiveData?.removeObservers(viewLifecycleOwner)
        groupsLiveData = appDb.bookGroupDao.show.apply {
            observe(viewLifecycleOwner) { list ->
                // 顶部分组只显示“全部”和频道组；本地内置组和“频道·分类”叶子组隐藏。
                // 分类展示由底部导航的分类页负责（左侧频道+右侧两列），避免几十个 Tab 横滑。
                val filtered = list.filter { g ->
                    g.groupId != BookGroup.IdLocal && !(g.groupId > 0 && g.groupName.contains('·'))
                }
                upGroup(filtered)
            }
        }
    }


    protected fun showBookActions(book: Book) {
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
        addItem(if (runCatching { org.json.JSONObject(book.variable ?: "{}").optBoolean("wbPin", false) }.getOrDefault(false)) "取消置顶" else "置顶") { pinBook(book) }
        addItem("移到书架管理") {
            startActivity<BookshelfManageActivity>()
        }
        dialog.setContentView(box)
        dialog.window?.apply {
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.32f)
        }
        dialog.show()
    }

    protected fun pinBook(book: Book) {
        lifecycleScope.launch(Dispatchers.IO) {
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
            withContext(Dispatchers.Main) {
                toastOnUi(if (wasPinned) "已取消置顶" else "已置顶")
            }
        }
    }

    abstract fun upGroup(data: List<BookGroup>)

    abstract fun upSort()

    override fun observeLiveBus() {
        viewModel.addBookProgressLiveData.observe(this) { count ->
            if (count < 0) {
                waitDialog.dismiss()
            } else {
                waitDialog.setText("添加中... ($count)")
            }
        }
    }

    @SuppressLint("InflateParams")
    fun showAddBookByUrlAlert() {
        alert(titleResource = R.string.add_book_url) {
            val alertBinding = DialogEditTextBinding.inflate(layoutInflater).apply {
                editView.hint = "url"
            }
            customView { alertBinding.root }
            okButton {
                alertBinding.editView.text?.toString()?.let {
                    waitDialog.setText("添加中...")
                    waitDialog.show()
                    viewModel.addBookByUrl(it, groupId)
                }
            }
            cancelButton()
        }
    }

    @SuppressLint("InflateParams")
    fun configBookshelf() {
        alert(titleResource = R.string.bookshelf_layout) {
            var bookshelfLayout = AppConfig.bookshelfLayout
            var bookshelfSort = AppConfig.bookshelfSort
            var showBookname = AppConfig.showBookname
            var readProgressMode = AppConfig.bookshelfReadProgressMode
            val alertBinding =
                DialogBookshelfConfigBinding.inflate(layoutInflater)
                    .apply {
                        if (AppConfig.bookGroupStyle !in 0..<spGroupStyle.count) {
                            AppConfig.bookGroupStyle = 0
                        }
                        if (bookshelfLayout !in rgLayout.indices) {
                            bookshelfLayout = 0
                            AppConfig.bookshelfLayout = 0
                        }
                        if (bookshelfSort !in rgSort.indices) {
                            bookshelfSort = 0
                            AppConfig.bookshelfSort = 0
                        }
                        if (showBookname !in rgbLayout.indices) {
                            showBookname = 0
                            AppConfig.showBookname = 0
                        }
                        if (readProgressMode !in 0..<spReadProgress.count) {
                            readProgressMode = 1
                            AppConfig.bookshelfReadProgressMode = readProgressMode
                        }
                        spGroupStyle.setSelection(AppConfig.bookGroupStyle)
                        spReadProgress.setSelection(readProgressMode)
                        swShowUnread.isChecked = AppConfig.showUnread
                        swShowLastUpdateTime.isChecked = AppConfig.showLastUpdateTime
                        swShowWaitUpBooks.isChecked = AppConfig.showWaitUpCount
                        swShowBookshelfFastScroller.isChecked = AppConfig.showBookshelfFastScroller
                        swShowRecentReading.isChecked = AppConfig.showBookshelfRecentReading
                        swShowBookshelfStats.isChecked = AppConfig.showBookshelfStats
                        rgLayout.checkByIndex(bookshelfLayout)
                        rgbLayout.checkByIndex(showBookname)
                        if (bookshelfLayout < 2) {
                            bookNameChoice.visibility = View.GONE
                        }
                        rgLayout.setOnCheckedChangeListener { group, checkedId ->
                            val index = group.getCheckedIndex()
                            bookNameChoice.visibility = if (index > 1) View.VISIBLE else View.GONE
                        }
                        rgSort.checkByIndex(bookshelfSort)
                        margin.progress = AppConfig.bookshelfMargin
                    }
            customView { alertBinding.root }
            okButton {
                alertBinding.apply {
                    var notifyMain = false
                    var recreate = false
                    if (AppConfig.bookGroupStyle != spGroupStyle.selectedItemPosition) {
                        AppConfig.bookGroupStyle = spGroupStyle.selectedItemPosition
                        notifyMain = true
                    }
                    if (showBookname != rgbLayout.getCheckedIndex()) {
                        AppConfig.showBookname = rgbLayout.getCheckedIndex()
                        recreate = true
                    }
                    if (AppConfig.bookshelfMargin != margin.progress) {
                        AppConfig.bookshelfMargin = margin.progress
                        recreate = true
                    }
                    if (AppConfig.showUnread != swShowUnread.isChecked) {
                        AppConfig.showUnread = swShowUnread.isChecked
                        postEvent(EventBus.BOOKSHELF_REFRESH, "")
                    }
                    if (AppConfig.showLastUpdateTime != swShowLastUpdateTime.isChecked) {
                        AppConfig.showLastUpdateTime = swShowLastUpdateTime.isChecked
                        postEvent(EventBus.BOOKSHELF_REFRESH, "")
                    }
                    if (readProgressMode != spReadProgress.selectedItemPosition) {
                        AppConfig.bookshelfReadProgressMode = spReadProgress.selectedItemPosition
                        postEvent(EventBus.BOOKSHELF_REFRESH, "")
                    }
                    if (AppConfig.showWaitUpCount != swShowWaitUpBooks.isChecked) {
                        AppConfig.showWaitUpCount = swShowWaitUpBooks.isChecked
                        activityViewModel.postUpBooksLiveData(true)
                    }
                    if (AppConfig.showBookshelfFastScroller != swShowBookshelfFastScroller.isChecked) {
                        AppConfig.showBookshelfFastScroller = swShowBookshelfFastScroller.isChecked
                        postEvent(EventBus.BOOKSHELF_REFRESH, "")
                    }
                    if (AppConfig.showBookshelfRecentReading != swShowRecentReading.isChecked) {
                        AppConfig.showBookshelfRecentReading = swShowRecentReading.isChecked
                        recreate = true
                    }
                    if (AppConfig.showBookshelfStats != swShowBookshelfStats.isChecked) {
                        AppConfig.showBookshelfStats = swShowBookshelfStats.isChecked
                        recreate = true
                    }
                    if (bookshelfSort != rgSort.getCheckedIndex()) {
                        AppConfig.bookshelfSort = rgSort.getCheckedIndex()
                        upSort()
                    }
                    if (bookshelfLayout != rgLayout.getCheckedIndex()) {
                        AppConfig.bookshelfLayout = rgLayout.getCheckedIndex()
                        if (AppConfig.bookshelfLayout < 2) {
                            activityViewModel.booksGridRecycledViewPool.clear()
                        } else {
                            activityViewModel.booksListRecycledViewPool.clear()
                        }
                        recreate = true
                    }
                    if (recreate) {
                        postEvent(EventBus.RECREATE, "")
                    } else if (notifyMain) {
                        postEvent(EventBus.NOTIFY_MAIN, false)
                    }
                }
            }
            cancelButton()
        }
    }


    private fun importBookshelfAlert(groupId: Long) {
        alert(titleResource = R.string.import_bookshelf) {
            val alertBinding = DialogEditTextBinding.inflate(layoutInflater).apply {
                editView.hint = "url/json"
            }
            customView { alertBinding.root }
            okButton {
                alertBinding.editView.text?.toString()?.let {
                    viewModel.importBookshelf(it, groupId)
                }
            }
            cancelButton()
            neutralButton(R.string.select_file) {
                importBookshelf.launch {
                    mode = HandleFileContract.FILE
                    allowExtensions = arrayOf("txt", "json")
                }
            }
        }
    }

}
