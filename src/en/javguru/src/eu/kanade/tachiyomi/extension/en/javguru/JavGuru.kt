package eu.kanade.tachiyomi.extension.en.javguru

import eu.kanade.tachiyomi.source.media.MediaAsset
import eu.kanade.tachiyomi.source.media.MediaItem
import eu.kanade.tachiyomi.source.media.MediaItemType
import eu.kanade.tachiyomi.source.media.MediaPage
import eu.kanade.tachiyomi.source.media.MediaSource
import eu.kanade.tachiyomi.source.media.MediaSourceFactory
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.asJsoup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup

private const val JAV_GURU_ID = "913000000007"
private const val POSTS_PER_PAGE = 20

// Exclude entries only when their title or tags contain explicit minor-related indicators.
// "Teen" and "schoolgirls" are not used as automatic exclusion terms because they can
// describe adult performers in school-uniform cosplay.
private val EXPLICIT_MINOR_TERMS = Regex(
    """\b(?:underage|under[\s-]?18|below[\s-]?18|minor|child(?:ren)?|kids?|loli(?:ta)?|shota)\b""",
    RegexOption.IGNORE_CASE,
)

private fun hasExplicitMinorIndicators(text: String): Boolean =
    EXPLICIT_MINOR_TERMS.containsMatchIn(text)

@Source
abstract class JavGuru : KeiSource(), MediaSourceFactory {

    override fun createMediaSources(): List<MediaSource> = listOf(JavGuruMediaSource())

    override suspend fun getPopularMangaList(page: Int): MangasPage = fetchCatalog(page)

    override suspend fun getLatestMangaList(page: Int): MangasPage = fetchCatalog(page)

    override suspend fun getSearchMangaList(
        page: Int,
        query: String,
        filters: FilterList,
    ): MangasPage = fetchCatalog(page, query)

    private suspend fun fetchCatalog(page: Int, query: String = ""): MangasPage {
        val url = catalogUrl(page, query)
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        val entries = parseCards(document).map { entry ->
            SManga.create().apply {
                this.url = entry.url
                title = entry.title
                thumbnailUrl = entry.thumbnailUrl
            }
        }
        return MangasPage(entries, hasNext(document, entries.size))
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val updated = SManga.create().apply {
            url = manga.url
            title = manga.title
            thumbnailUrl = manga.thumbnailUrl
            description = manga.description
            genre = manga.genre
        }
        val chapterList = if (fetchChapters) listOf(
            SChapter.create().apply {
                url = manga.url
                name = "Reproductores"
                chapterNumber = 1f
            },
        ) else emptyList()
        return SMangaUpdate(updated, chapterList)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = emptyList()

    override fun getMangaUrl(manga: SManga): String = manga.url

    override fun getChapterUrl(chapter: SChapter): String = chapter.url

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        val mainText = document.selectFirst("article, .inside-article, .post")?.text().orEmpty()
        if (hasExplicitMinorIndicators(mainText)) return null
        val title = document.selectFirst("h1.entry-title, h1.post-title, h1")
            ?.text()?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val image = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?: document.selectFirst("img")?.absUrl("src")
        return SManga.create().apply {
            this.url = url.toString()
            this.title = title
            thumbnailUrl = image
        }
    }
}

private data class CatalogEntry(
    val url: String,
    val title: String,
    val thumbnailUrl: String?,
)

private fun catalogUrl(page: Int, query: String = "") =
    "https://jav.guru".toHttpUrl().newBuilder().apply {
        if (query.isNotBlank()) {
            addQueryParameter("s", query)
            if (page > 1) addQueryParameter("paged", page.toString())
        } else if (page > 1) {
            addPathSegments("page/$page")
        }
    }.build()

private fun parseCards(document: org.jsoup.nodes.Document): List<CatalogEntry> {
    // JAV.GURU uses numeric post permalinks such as /1087330/post-slug/.
    // Do not depend on the theme's changing card class names: locate post links
    // directly, then walk up to the nearest ancestor containing the thumbnail.
    return document.select("a[href]").mapNotNull { link ->
        val url = link.absUrl("href").takeIf { it.startsWith("http") }
            ?: return@mapNotNull null
        val parsedUrl = runCatching { url.toHttpUrl() }.getOrNull()
            ?: return@mapNotNull null
        if (parsedUrl.host != "jav.guru") return@mapNotNull null
        val segments = parsedUrl.pathSegments
        if (segments.size < 2 || segments[0].toLongOrNull() == null || segments[1].isBlank()) {
            return@mapNotNull null
        }

        val title = link.text().trim().ifBlank { return@mapNotNull null }
        val card = link.parents().take(6).firstOrNull { it.selectFirst("img") != null }
            ?: link.parent()
            ?: link
        if (hasExplicitMinorIndicators(card.text())) return@mapNotNull null

        val image = card.selectFirst("img")
        val thumbnail = image?.let {
            sequenceOf("data-src", "data-lazy-src", "data-original", "src")
                .map { attr -> it.attr(attr) }
                .firstOrNull { value -> value.startsWith("http") || value.startsWith("//") }
                ?.let { value -> if (value.startsWith("//")) "https:$value" else value }
        }
        CatalogEntry(url, title, thumbnail)
    }.distinctBy { it.url }
}

private fun hasNext(document: org.jsoup.nodes.Document, count: Int): Boolean =
    document.select("a.next, a.next.page-numbers, .pagination a, a[rel=next]").isNotEmpty() ||
        document.select("a").any {
            it.text().trim().equals("Older posts", ignoreCase = true) ||
                it.text().trim().equals("Next", ignoreCase = true)
        } || count >= POSTS_PER_PAGE

private class JavGuruMediaSource : MediaSource {
    override val id: String = JAV_GURU_ID
    override val name: String = "JAV.GURU"
    override val lang: String = "en"
    override val baseUrl: String = "https://jav.guru"

    private val http = OkHttpClient.Builder().followRedirects(true).build()

    override suspend fun getPopularEntries(page: Int): MediaPage = fetchEntries(page)

    override suspend fun getLatestEntries(page: Int): MediaPage = fetchEntries(page)

    override suspend fun getSearchEntries(page: Int, query: String): MediaPage =
        fetchEntries(page, query)

    private suspend fun fetchEntries(page: Int, query: String = ""): MediaPage {
        val document = request(catalogUrl(page, query).toString())
        val entries = parseCards(document).map { entry ->
            MediaItem(
                id = entry.url,
                url = entry.url,
                type = MediaItemType.COLLECTION,
                title = entry.title,
                thumbnailUrl = entry.thumbnailUrl,
            )
        }
        return MediaPage(entries, hasNext(document, entries.size))
    }

    override suspend fun getContent(item: MediaItem, page: Int): MediaPage {
        if (page > 1) return MediaPage(emptyList(), false)
        val document = request(item.url)
        val results = linkedMapOf<String, MediaItem>()
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.startsWith("http") } ?: item.thumbnailUrl

        document.select("a[href], iframe[src], video[src], video source[src], source[src], meta[property=og:video], meta[property=og:video:url]")
            .forEachIndexed { index, element ->
                val raw = when (element.tagName()) {
                    "iframe", "video", "source" -> element.attr("src")
                    "meta" -> element.attr("content")
                    else -> element.attr("href")
                }
                val resolved = resolve(raw, item.url) ?: return@forEachIndexed
                if (resolved == item.url || resolved.startsWith("javascript:")) return@forEachIndexed
                val host = runCatching { resolved.toHttpUrl().host }.getOrNull() ?: return@forEachIndexed
                if (host == "jav.guru" && !resolved.contains(".mp4") &&
                    !resolved.contains(".m3u8") && !resolved.contains("/embed")
                ) return@forEachIndexed
                val label = element.text().trim().ifBlank { "Reproductor " + (index + 1) }
                results.putIfAbsent(
                    resolved,
                    MediaItem(
                        id = resolved,
                        url = resolved,
                        type = MediaItemType.VIDEO,
                        title = label,
                        thumbnailUrl = poster,
                        description = item.url,
                    ),
                )
            }

        document.select("video").forEachIndexed { index, video ->
            val videoPoster = video.absUrl("poster").takeIf { it.isNotBlank() } ?: poster
            val urls = sequenceOf(video.attr("src"), video.attr("data-src")) +
                video.select("source").eachAttr("src").asSequence()
            urls.forEach { raw ->
                val resolved = resolve(raw, item.url) ?: return@forEach
                results.putIfAbsent(
                    resolved,
                    MediaItem(
                        id = resolved,
                        url = resolved,
                        type = MediaItemType.VIDEO,
                        title = "Video " + (index + 1),
                        thumbnailUrl = videoPoster,
                        description = item.url,
                    ),
                )
            }
        }
        return MediaPage(results.values.toList(), false)
    }

    override suspend fun getMedia(item: MediaItem): MediaAsset {
        val finalUrl = runCatching {
            val document = request(item.url)
            sequenceOf(
                document.selectFirst("video source[src]")?.absUrl("src"),
                document.selectFirst("video[src]")?.absUrl("src"),
                document.selectFirst("meta[property=og:video]")?.attr("content"),
                document.selectFirst("meta[property=og:video:url]")?.attr("content"),
            ).filterNotNull().firstOrNull { it.startsWith("http") }
                ?.let { resolve(it, item.url) }
        }.getOrNull() ?: item.url

        val cleanUrl = finalUrl.substringBefore("?")
        val mime = when {
            cleanUrl.endsWith(".m3u8", true) -> "application/x-mpegURL"
            cleanUrl.endsWith(".webm", true) -> "video/webm"
            cleanUrl.endsWith(".mp4", true) -> "video/mp4"
            else -> null
        }
        return MediaAsset(
            url = finalUrl,
            mimeType = mime,
            headers = mapOf("Referer" to (item.description ?: baseUrl)),
        )
    }

    private suspend fun request(url: String): org.jsoup.nodes.Document =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(url)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 12; Mobile) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36",
                )
                .header("Referer", baseUrl)
                .get()
                .build()
            http.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "JAV.GURU respondió HTTP " + response.code }
                Jsoup.parse(response.body?.string().orEmpty(), url)
            }
        }

    private fun resolve(raw: String, pageUrl: String): String? {
        val value = raw.trim()
        if (value.isBlank()) return null
        return runCatching { pageUrl.toHttpUrl().resolve(value)?.toString() }.getOrNull()
            ?: value.takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }
}
