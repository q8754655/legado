package io.legado.app.ui.book.author

import android.content.Context
import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import io.legado.app.R
import io.legado.app.base.BaseActivity
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.databinding.ActivityAuthorBooksBinding
import io.legado.app.ui.book.info.BookInfoActivity
import io.legado.app.ui.main.bookshelf.style1.books.BaseBooksAdapter
import io.legado.app.ui.main.bookshelf.style1.books.BooksAdapterGrid
import io.legado.app.utils.startActivity
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlin.math.max

/**
 * 作者作品页: 顶部作者信息 + 封面网格, 展示该作者全部书架书籍。
 * 复用 BooksAdapterGrid 以获得封面/阅读进度/点击行为。
 */
class AuthorBooksActivity : BaseActivity<ActivityAuthorBooksBinding>() {

    override val binding by viewBinding(ActivityAuthorBooksBinding::inflate)

    private val author: String by lazy { intent.getStringExtra("author") ?: "" }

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
        super.onActivityCreated(savedInstanceState)
        binding.titleBar.title = author
        binding.tvAuthorName.text = author.ifBlank { getString(R.string.author) }
        binding.tvAuthorAvatar.text = author.take(1).ifBlank { getString(R.string.author).take(1) }

        val columns = max(3, resources.displayMetrics.widthPixels / 260)
        binding.recyclerView.layoutManager = GridLayoutManager(this, columns)
        binding.recyclerView.adapter = adapter

        lifecycleScope.launch {
            appDb.bookDao.flowByAuthor(author)
                .flowOn(IO)
                .catch { }
                .collect { list ->
                    val sorted = list.sortedByDescending { it.durChapterTime }
                    binding.tvAuthorCount.text =
                        getString(R.string.author_book_count, sorted.size.toString())
                    adapter.setItems(sorted)
                }
        }
    }

    companion object {
        fun start(context: Context, author: String) {
            context.startActivity<AuthorBooksActivity> {
                putExtra("author", author)
            }
        }
    }
}
