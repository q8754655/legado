package io.legado.app.ui.book.author

import android.content.Context
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.help.http.BackstageWebView
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.utils.GSON
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale

data class AuthorProfile(
    val author: String = "",
    val avatar: String = "",
    val bio: String = "",
    val authorId: String = "",
    val source: String = "",
    val fetchedAt: Long = 0L
)

object AuthorProfileRepository {

    private const val PREFS_NAME = "author_profile_cache_v1"
    private const val CACHE_MS = 7L * 24L * 60L * 60L * 1000L
    private const val FAIL_BACKOFF_MS = 24L * 60L * 60L * 1000L
    private const val WEB_TIMEOUT_MS = 20000L

    suspend fun load(context: Context, author: String, books: List<Book>): AuthorProfile =
        withContext(IO) {
            if (author.isBlank()) return@withContext AuthorProfile()

            val appContext = context.applicationContext
            val key = cacheKey(author)
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val cached = readCache(prefs, key, author)
            val now = System.currentTimeMillis()

            if (cached != null && now - cached.fetchedAt < CACHE_MS) {
                return@withContext cached
            }

            val lastFail = prefs.getLong("fail_$key", 0L)
            if (now - lastFail < FAIL_BACKOFF_MS) {
                return@withContext cached ?: localProfile(author, books)
            }

            try {
                val fresh = fetchFresh(author, books)
                if (fresh.bio.isBlank() && cached != null && cached.bio.isNotBlank()) {
                    fresh.copy(bio = cached.bio)
                } else {
                    fresh
                }.also {
                    prefs.edit()
                        .putString("profile_$key", GSON.toJson(it.copy(fetchedAt = now)))
                        .putLong("fail_$key", 0L)
                        .apply()
                }
            } catch (e: Exception) {
                prefs.edit().putLong("fail_$key", now).apply()
                cached ?: localProfile(author, books)
            }
        }

    private suspend fun fetchFresh(author: String, books: List<Book>): AuthorProfile {
        var avatar = ""
        var bio = ""
        var authorId = ""
        var source = ""

        val sourceProfile = fetchFromBookSource(author, books)
        avatar = cleanUrl(sourceProfile.avatar)
        bio = cleanText(sourceProfile.bio, 300)
        source = sourceProfile.source

        fetchQidian(author)?.let { q ->
            authorId = q.authorId
            if (avatar.isBlank()) avatar = cleanUrl(q.avatar)
            if (bio.length < 12) bio = cleanText(q.bio, 300)
            if (bio.length >= 12 && source.isBlank()) source = "qidian"
        }

        if (bio.length < 12) {
            fetchBaike(author)?.let { b ->
                val bv = cleanText(b.bio, 300)
                if (bv.length > bio.length) {
                    bio = bv
                    source = "baike"
                }
                if (avatar.isBlank()) avatar = cleanUrl(b.avatar)
            }
        }

        if (bio.length < 12) {
            fetchBing(author)?.let { bv ->
                val cleaned = cleanText(bv, 300)
                if (cleaned.length > bio.length) {
                    bio = cleaned
                    source = "search"
                }
            }
        }

        if (bio.length < 12) {
            val local = localIntro(books)
            if (local.length > bio.length) {
                bio = local
                source = "local"
            }
        }

        return AuthorProfile(
            author = author,
            avatar = avatar,
            bio = bio,
            authorId = authorId,
            source = source,
            fetchedAt = System.currentTimeMillis()
        )
    }

    private suspend fun fetchFromBookSource(author: String, books: List<Book>): AuthorProfile {
        for (book in books) {
            val origin = book.origin
            if (origin.isBlank() || !book.bookUrl.contains("://")) continue
            val bookSource = runCatching { appDb.bookSourceDao.getBookSource(origin) }.getOrNull()
                ?: continue

            val html = runCatching {
                AnalyzeUrl(
                    mUrl = book.bookUrl,
                    baseUrl = bookSource.bookSourceUrl,
                    source = bookSource,
                    ruleData = book,
                    coroutineContext = currentCoroutineContext()
                ).getStrResponseAwait(useWebView = false).body
            }.getOrNull() ?: continue

            runCatching {
                val doc = Jsoup.parse(html)
                val exact = author.trim()
                var avatar = ""
                val nodes = doc.select("a[href], span, div, h1, h2, h3, h4")
                for (node in nodes) {
                    val text = node.text().trim()
                    val title = node.attr("title").trim()
                    if (text != exact && title != exact) continue
                    var scope = node
                    repeat(3) {
                        if (avatar.isBlank()) {
                            val images = scope.select("img[src], img[data-src]")
                            for (img in images) {
                                val raw = img.attr("data-src").ifBlank { img.attr("src") }
                                val lower = (raw + " " + img.attr("alt") + " " + img.className()).lowercase(Locale.ROOT)
                                if ((lower.contains("avatar") || lower.contains("author") ||
                                            lower.contains("head") || lower.contains("photo") ||
                                            lower.contains("portrait") || lower.contains("user")) &&
                                    !lower.contains("cover") && !lower.contains("default")
                                ) {
                                    avatar = absoluteUrl(book.bookUrl, raw)
                                    break
                                }
                            }
                        }
                        scope = scope.parent() ?: return@repeat
                    }
                    if (avatar.isNotBlank()) break
                }
                AuthorProfile(
                    avatar = avatar,
                    bio = "",
                    source = if (avatar.isNotBlank()) "source" else ""
                )
            }.getOrDefault(AuthorProfile())
        }
        return AuthorProfile()
    }

    private fun absoluteUrl(base: String, raw: String): String {
        if (raw.isBlank()) return ""
        return runCatching {
            if (raw.contains("://")) raw else URL(URL(base), raw).toString()
        }.getOrDefault(raw)
    }

    private suspend fun fetchQidian(author: String): AuthorProfile? {
        val encoded = URLEncoder.encode(author, "UTF-8")
        val searchJs = """
            (function() {
              var name = ${GSON.toJson(author)};
              var links = Array.prototype.slice.call(document.querySelectorAll('a[href*="author/"]'));
              var hit = null;
              for (var i = 0; i < links.length; i++) {
                var a = links[i];
                var text = ((a.innerText || a.textContent || '') + '').trim();
                var title = a.getAttribute('title') || '';
                if ((text === name || title === name) && /author\/(\d+)/.test(a.href)) {
                  hit = a;
                  break;
                }
              }
              if (!hit) return JSON.stringify({authorId:'', avatar:'', bio:''});
              var m = hit.href.match(/author\/(\d+)/);
              var card = hit.closest('li, div');
              var avatar = '';
              if (card) {
                var imgs = Array.prototype.slice.call(card.querySelectorAll('img'));
                for (var j = 0; j < imgs.length; j++) {
                  var src = imgs[j].src || imgs[j].getAttribute('data-src') || '';
                  if (src && /author|avatar|user|head/i.test(src)) { avatar = src; break; }
                }
              }
              return JSON.stringify({authorId: m ? m[1] : '', avatar: avatar, bio: ''});
            })()
        """.trimIndent()
        val searchJson = fetchJson("https://www.qidian.com/search?kw=$encoded", searchJs)
        val authorId = searchJson?.stringMember("authorId").orEmpty()
        var avatar = searchJson?.stringMember("avatar").orEmpty()
        var bio = ""

        if (authorId.isNotBlank()) {
            val authorJs = """
                (function() {
                  var avatar = '';
                  var imgs = Array.prototype.slice.call(document.querySelectorAll('img'));
                  for (var i = 0; i < imgs.length; i++) {
                    var src = imgs[i].src || imgs[i].getAttribute('data-src') || '';
                    if (src && /avatar|head|photo|portrait|user/i.test(src)) { avatar = src; break; }
                  }
                  var bio = '';
                  var nodes = Array.prototype.slice.call(document.querySelectorAll('p, span, div'));
                  for (var j = 0; j < nodes.length; j++) {
                    var el = nodes[j];
                    var text = ((el.innerText || el.textContent || '') + '').trim();
                    if (text.length >= 10 && text.length <= 180 && /作家|白金|大神|代表|题材|作品/.test(text) && el.children.length < 3) {
                      bio = text;
                      break;
                    }
                  }
                  return JSON.stringify({avatar: avatar, bio: bio});
                })()
            """.trimIndent()
            fetchJson("https://my.qidian.com/author/$authorId/", authorJs)?.let { detail ->
                if (avatar.isBlank()) avatar = detail.stringMember("avatar").orEmpty()
                bio = detail.stringMember("bio").orEmpty()
            }
        }

        if (authorId.isBlank() && avatar.isBlank() && bio.isBlank()) return null
        return AuthorProfile(avatar = avatar, bio = bio, authorId = authorId, source = "qidian")
    }

    private suspend fun fetchBaike(author: String): AuthorProfile? {
        val encoded = URLEncoder.encode(author, "UTF-8")
        val js = """
            (function() {
              var summary = '';
              var el = document.querySelector('.lemma-summary');
              if (el) summary = ((el.innerText || el.textContent || '') + '').trim();
              var meta = document.querySelector('meta[name="description"]');
              if (!summary && meta) summary = (meta.content || '').trim();
              var avatar = '';
              var og = document.querySelector('meta[property="og:image"]');
              if (og) avatar = og.content || '';
              if (!avatar) {
                var img = document.querySelector('.summary-pic img, .logo img');
                if (img) avatar = img.src || img.getAttribute('data-src') || '';
              }
              return JSON.stringify({bio: summary.slice(0, 600), avatar: avatar});
            })()
        """.trimIndent()
        val json = fetchJson("https://baike.baidu.com/item/$encoded", js) ?: return null
        return AuthorProfile(
            avatar = json.stringMember("avatar").orEmpty(),
            bio = json.stringMember("bio").orEmpty(),
            source = "baike"
        )
    }

    private suspend fun fetchBing(author: String): String? {
        val query = URLEncoder.encode("$author 作家 简介", "UTF-8")
        val html = webBody("https://www.bing.com/search?q=$query", null) ?: return null
        val doc = Jsoup.parse(html)
        for (li in doc.select("li.b_algo")) {
            val p = li.selectFirst("p")?.text().orEmpty()
            val text = p.ifBlank { li.text() }
            if (text.contains(author) && text.length >= 12) return text
        }
        return null
    }

    private suspend fun fetchJson(url: String, javaScript: String?): JsonObject? {
        val body = webBody(url, javaScript) ?: return null
        val text = body.trim()
        if (text.isBlank() || text == "null") return null
        return runCatching { GSON.fromJson(text, JsonObject::class.java) }.getOrNull()
    }

    private suspend fun webBody(url: String, javaScript: String?): String? {
        return runCatching {
            val webView = if (javaScript.isNullOrBlank()) {
                BackstageWebView(url = url, timeout = WEB_TIMEOUT_MS)
            } else {
                BackstageWebView(url = url, javaScript = javaScript, timeout = WEB_TIMEOUT_MS)
            }
            webView.getStrResponse().body
        }.getOrNull()
    }

    private fun localProfile(author: String, books: List<Book>): AuthorProfile =
        AuthorProfile(
            author = author,
            bio = localIntro(books),
            source = "local",
            fetchedAt = System.currentTimeMillis()
        )

    private fun localIntro(books: List<Book>): String {
        val texts = books.mapNotNull { book ->
            book.getDisplayIntro()?.takeIf { it.length >= 12 }
        }.distinct().take(2)
        return cleanText(texts.joinToString("  "), 300)
    }

    private fun readCache(
        prefs: android.content.SharedPreferences,
        key: String,
        author: String
    ): AuthorProfile? {
        val json = prefs.getString("profile_$key", null) ?: return null
        return runCatching {
            val p = GSON.fromJson(json, AuthorProfile::class.java)
            if (p.author == author) p else p.copy(author = author)
        }.getOrNull()
    }

    private fun cacheKey(author: String): String {
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest(author.trim().lowercase(Locale.ROOT).toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun cleanText(value: String?, max: Int): String =
        value.orEmpty()
            .replace(Regex("[\\u00a0\\s]+"), " ")
            .trim()
            .take(max)

    private fun cleanUrl(value: String?): String =
        value.orEmpty().trim().replace("&amp;", "&")

    private fun JsonObject.stringMember(name: String): String? =
        this.get(name)?.takeIf { it.isJsonPrimitive }?.asString
}
