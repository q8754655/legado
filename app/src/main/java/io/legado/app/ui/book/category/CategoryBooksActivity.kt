package io.legado.app.ui.book.category

import android.content.Context
import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import io.legado.app.R
import io.legado.app.base.BaseActivity
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.databinding.ActivityCategoryBooksBinding
import io.legado.app.ui.book.info.BookInfoActivity
import io.legado.app.ui.main.bookshelf.style1.books.BaseBooksAdapter
import io.legado.app.ui.main.bookshelf.style1.books.BooksAdapterGrid
import io.legado.app.utils.startActivity
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max

/**
 * 分类书库页: 展示某频道下某分类的全部书, 复用作者页的封面网格组件。
 */
class CategoryBooksActivity : BaseActivity<ActivityCategoryBooksBinding>() {

    override val binding by viewBinding(ActivityCategoryBooksBinding::inflate)

    private val channel: String by lazy { intent.getStringExtra("channel") ?: "" }
    private val category: String by lazy { intent.getStringExtra("category") ?: "" }

    private val adapter by lazy {
        BooksAdapterGrid(this, object : BaseBooksAdapter.CallBack {
            override fun open(book: Book) {
                startActivity<BookInfoActivity> {
                    putExtra("name", book.name)
                    putExtra("author", book.author)
                }
            }

            override fun openBookInfo(book: Book) = open(book)

            override fun isUpdate(bookUrl: String): Boolean = false
        })
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        binding.titleBar.title = if (category.isBlank()) channel else "$channel · $category"
        val columns = max(3, resources.displayMetrics.widthPixels / 260)
        binding.recyclerView.layoutManager = GridLayoutManager(this, columns)
        binding.recyclerView.adapter = adapter

        lifecycleScope.launch {
            appDb.bookDao.flowAll()
                .flowOn(IO)
                .collect { books ->
                    val matched = withContext(IO) { books.filter { inCategory(it) } }
                    withContext(Main) {
                        binding.tvCategoryCount.text =
                            getString(R.string.author_book_count, matched.size.toString())
                        adapter.setItems(matched)
                    }
                }
        }
    }

    private fun inCategory(book: Book): Boolean {
        val segs = book.bookUrl.replace('\\', '/').split('/').filter { it.isNotBlank() }
        if (segs.size < 4) return false
        val cat = segs[segs.size - 2]
        val ch = segs[segs.size - 3]
        if (ch != channel) return false
        if (category.isBlank()) return true
        return cat == category
    }

    companion object {
        fun start(context: Context, channel: String, category: String) {
            context.startActivity<CategoryBooksActivity> {
                putExtra("channel", channel)
                putExtra("category", category)
            }
        }
    }
}
