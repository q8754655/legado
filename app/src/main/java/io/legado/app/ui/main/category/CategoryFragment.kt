package io.legado.app.ui.main.category

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.core.view.doOnLayout
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.legado.app.R
import io.legado.app.base.BaseFragment
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.help.glide.ImageLoader
import io.legado.app.lib.theme.accentColor
import android.graphics.Color
import io.legado.app.model.localBook.LocalBook
import io.legado.app.ui.book.category.CategoryBooksActivity
import io.legado.app.ui.main.MainFragmentInterface
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 分类页: 左侧频道栏(起点/非起点/其它, 数据来自书路径自动发现) + 右侧两列分类网格。
 * 分类从本地书的 bookUrl 路径解析( .../小说/起点/都市/xxx.epub ), 不依赖 EPUB 元数据,
 * 因此书后续刮削/改名/补封面都不影响分类归属。
 */
class CategoryFragment() : BaseFragment(R.layout.fragment_category), MainFragmentInterface {

    constructor(position: Int) : this() {
        arguments = Bundle().apply { putInt("position", position) }
    }

    override val position: Int? get() = arguments?.getInt("position")

    private lateinit var rvChannel: RecyclerView
    private lateinit var rvCategory: RecyclerView
    private lateinit var tvCategoryTotal: TextView

    private var channelOrder = listOf("起点", "非起点")
    private var allGroups = linkedMapOf<String, LinkedHashMap<String, MutableList<Book>>>()
    private var currentChannel = ""
    // 竖屏按列宽动态算封面高度, 保持约 3:4 竖版海报比例(避免固定 230dp 在宽列时变正方形)
    private var coverHeightPx = 0

    private val channelAdapter by lazy { ChannelAdapter() }
    private val categoryAdapter by lazy { CategoryAdapter() }

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        rvChannel = view.findViewById(R.id.rv_channel)
        rvCategory = view.findViewById(R.id.rv_category)
        tvCategoryTotal = view.findViewById(R.id.tv_category_total)
        view.findViewById<View>(R.id.tv_category_back).setOnClickListener { requireActivity().onBackPressed() }
        view.findViewById<View>(R.id.tv_category_all).setOnClickListener {
            CategoryBooksActivity.start(requireContext(), currentChannel, "")
        }
        rvChannel.layoutManager = LinearLayoutManager(requireContext())
        rvChannel.adapter = channelAdapter
        // 竖屏固定 2 列(真实手机场景: 每列约占半屏, 封面正常竖版);
        // 横屏/平板才按宽度自适应。旧逻辑单看 widthPixels/density, 在低 density 的窄窗口里
        // 会算出 5-6 列, 每列被压成约 70px 窄条, 封面显示不全。
        val isLandscape = resources.displayMetrics.widthPixels > resources.displayMetrics.heightPixels
        val columns = if (!isLandscape) {
            2
        } else {
            val density = resources.displayMetrics.density
            val availableDp = (resources.displayMetrics.widthPixels / density - 96).coerceAtLeast(300f)
            (availableDp / 150f).toInt().coerceIn(2, 6)
        }
        rvCategory.layoutManager = GridLayoutManager(requireContext(), columns)
        rvCategory.adapter = categoryAdapter
        rvCategory.doOnLayout {
            val colW = ((it.width - it.paddingStart - it.paddingEnd) / columns).coerceAtLeast(120)
            val h = (colW * 1.33f).toInt()
            if (h != coverHeightPx) { coverHeightPx = h; categoryAdapter.notifyDataSetChanged() }
        }

        lifecycleScope.launch {
            appDb.bookDao.flowAll()
                .flowOn(IO)
                .collect { books ->
                    val groups = withContext(IO) { parseGroups(books) }
                    withContext(Main) {
                        allGroups = groups
                        val channels = orderedChannels(groups)
                        if (currentChannel !in channels) currentChannel = channels.firstOrNull() ?: ""
                        channelAdapter.submit(channels)
                        updateTotal()
                    }
                }
        }
    }

    private fun parseGroups(books: List<Book>): LinkedHashMap<String, LinkedHashMap<String, MutableList<Book>>> {
        val out = linkedMapOf<String, LinkedHashMap<String, MutableList<Book>>>()
        for (book in books) {
            val segs = book.bookUrl.replace('\\', '/').split('/').filter { it.isNotBlank() }
            if (segs.size < 4) continue
            val file = segs.last()
            val category = segs[segs.size - 2]
            val channel = segs[segs.size - 3]
            if (!file.contains('.') || category.isBlank() || channel.isBlank()) continue
            if (category.contains('.') || channel.contains(':') || channel.contains('.')) continue
            // 过滤误解析频道: 纯数字/过短(如路径里的 "0")不是有效分类
            if (channel.length < 2 || channel.all { it.isDigit() }) continue
            if (file.contains(':')) continue
            out.getOrPut(channel) { linkedMapOf() }
                .getOrPut(category) { mutableListOf() }.add(book)
        }
        return out
    }

    private fun orderedChannels(groups: Map<String, Any>): List<String> {
        val known = channelOrder.filter { groups.containsKey(it) }
        val others = groups.keys.filter { it !in channelOrder }.sorted()
        return known + others
    }

    private fun updateTotal() {
        if (!::tvCategoryTotal.isInitialized) return
        val n = allGroups[currentChannel]?.values?.sumOf { it.size } ?: 0
        tvCategoryTotal.text = "共 ${n} 部"
    }

    private fun currentCategories(): List<Pair<String, List<Book>>> {
        val cats = allGroups[currentChannel] ?: return emptyList()
        return cats.toList().sortedByDescending { it.second.size }
    }

    private inner class ChannelAdapter : RecyclerView.Adapter<ChannelVH>() {
        private var items = listOf<String>()
        fun submit(list: List<String>) {
            items = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelVH {
            return ChannelVH(
                LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_category_channel, parent, false)
            )
        }

        override fun onBindViewHolder(holder: ChannelVH, position: Int) {
            val ch = items[position]
            holder.tv.text = ch
            val selected = ch == currentChannel
            holder.tv.setTextColor(if (selected) accentColor else Color.GRAY)
            holder.itemView.setOnClickListener {
                if (currentChannel != ch) {
                    currentChannel = ch
                    channelAdapter.notifyDataSetChanged()
                    categoryAdapter.notifyDataSetChanged()
                    updateTotal()
                }
            }
        }

        override fun getItemCount() = items.size
    }

    private class ChannelVH(view: View) : RecyclerView.ViewHolder(view) {
        val tv: TextView = view.findViewById(R.id.tv_channel)
    }

    private inner class CategoryAdapter : RecyclerView.Adapter<CategoryVH>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CategoryVH {
            return CategoryVH(
                LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_category_card, parent, false)
            )
        }

        override fun onBindViewHolder(holder: CategoryVH, position: Int) {
            if (coverHeightPx > 0) {
                val lp = holder.cover.layoutParams
                if (lp.height != coverHeightPx) { lp.height = coverHeightPx; holder.cover.layoutParams = lp }
            }
            val (name, books) = currentCategories()[position]
            holder.name.text = name
            holder.count.text = getString(R.string.author_book_count, books.size.toString())
            val cover = books.firstNotNullOfOrNull { it.getDisplayCover()?.takeIf { s -> s.isNotBlank() } }
                ?: books.firstOrNull()?.let { LocalBook.getCoverPath(it) }
            runCatching {
                ImageLoader.load(requireContext(), cover)
                    .placeholder(R.drawable.image_cover_default)
                    .error(R.drawable.image_cover_default)
                    .into(holder.cover)
            }
            holder.itemView.setOnClickListener {
                CategoryBooksActivity.start(requireContext(), currentChannel, name)
            }
        }

        override fun getItemCount() = currentCategories().size
    }

    private class CategoryVH(view: View) : RecyclerView.ViewHolder(view) {
        val cover: ImageView = view.findViewById(R.id.iv_cover)
        val name: TextView = view.findViewById(R.id.tv_name)
        val count: TextView = view.findViewById(R.id.tv_count)
    }
}
