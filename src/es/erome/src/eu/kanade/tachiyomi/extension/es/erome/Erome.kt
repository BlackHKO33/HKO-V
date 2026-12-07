package eu.kanade.tachiyomi.extension.es.erome

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.source.SMangaUpdate
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.utils.asJsoup
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

@Source
abstract class Erome : KeiSource() {

    private val blockedTitleTerms = listOf(
        "leaked",
        "leak",
        "stolen",
        "revenge porn",
        "non consensual",
        "non-consensual",
        "without consent",
        "private dump",
        "hacked",
    )

    override suspend fun getPopularManga(page: Int): MangasPage {
        return fetchAlbums(page, "explore")
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        return fetchAlbums(page, "explore/new")
    }

    override suspend fun getSearchMangaList(
        page: Int,
        query: String,
        filters: FilterList,
    ): MangasPage {
        return fetchAlbums(page, "search", query)
    }

    private suspend fun fetchAlbums(
        page: Int,
        path: String,
        query: String? = null,
    ): MangasPage {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegments(path)
            .addQueryParameter("page", page.toString())
            .apply {
                if (!query.isNullOrBlank()) {
                    addQueryParameter("q", query)
                }
            }
            .build()

        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        val albums = document.select("#albums")
        val links = albums.select("a.album-link")
        val titles = albums.select("a.album-title")
        val thumbnails = albums.select("img.album-thumbnail")

        val mangas = links.mapIndexedNotNull { index, link ->
            val albumUrl = link.absUrl("href")
                .ifBlank { link.attr("href") }
                .let(::resolveUrl)
                ?: return@mapIndexedNotNull null

            if (!albumUrl.contains("/a/")) {
                return@mapIndexedNotNull null
            }

            val title = titles.getOrNull(index)?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: link.attr("title").takeIf { it.isNotBlank() }
                ?: thumbnails.getOrNull(index)?.attr("alt")
                    ?.takeIf { it.isNotBlank() }
                ?: return@mapIndexedNotNull null

            if (isClearlyFlagged(title)) {
                return@mapIndexedNotNull null
            }

            val thumbnail = thumbnails.getOrNull(index)?.let { image ->
                firstUrl(
                    image.absUrl("data-src"),
                    image.absUrl("src"),
                    image.absUrl("data-original"),
                    image.attr("data-src"),
                    image.attr("src"),
                )
            }

            SManga.create().apply {
                this.url = albumUrl
                this.title = title
                thumbnail_url = thumbnail
            }
        }

        val hasNextPage = document.select(
            "#albums a[rel=next], .pagination a[rel=next], .pagination a[href*='page=']",
        ).any { anchor ->
            val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            val nextPage = Regex("[?&]page=(\\d+)")
                .find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()
            nextPage == null || nextPage > page
        }

        return MangasPage(mangas, hasNextPage)
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        val title = document.selectFirst(
            ".album-title, .page-content h1, h1",
        )?.text()?.trim()?.takeIf { it.isNotBlank() } ?: manga.title

        val description = document.selectFirst(
            ".album-description, #description, .description",
        )?.text()?.trim().orEmpty()

        val updatedManga = SManga.create().apply {
            url = manga.url
            this.title = title
            thumbnail_url = manga.thumbnail_url
            this.description = description
        }

        return SMangaUpdate(
            updatedManga,
            if (fetchChapters) {
                listOf(
                    SChapter.create().apply {
                        url = manga.url
                        name = "Álbum"
                        chapter_number = 1f
                    },
                )
            } else {
                emptyList()
            },
        )
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        val title = document.selectFirst(
            ".album-title, .page-content h1, h1",
        )?.text().orEmpty()

        if (isClearlyFlagged(title)) {
            return emptyList()
        }

        return document.select("div.img img")
            .mapNotNull { image ->
                firstUrl(
                    image.absUrl("data-src"),
                    image.absUrl("src"),
                    image.absUrl("data-original"),
                    image.attr("data-src"),
                    image.attr("src"),
                )
            }
            .distinct()
            .mapIndexed { index, imageUrl ->
                Page(index, imageUrl = imageUrl)
            }
    }

    override fun getMangaUrl(manga: SManga): String {
        return resolveUrl(manga.url) ?: manga.url
    }

    override fun getChapterUrl(chapter: SChapter): String {
        return resolveUrl(chapter.url) ?: chapter.url
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (!isEromeHost(url.host) || !url.encodedPath.startsWith("/a/")) {
            return null
        }

        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        val title = document.selectFirst(
            ".album-title, .page-content h1, h1",
        )?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.title().substringBefore(" - ").takeIf { it.isNotBlank() }
            ?: return null

        if (isClearlyFlagged(title)) {
            return null
        }

        val firstImage = document.selectFirst("div.img img")
        val firstVideo = document.selectFirst("video[poster], video source")
        val thumbnail = firstImage?.let { image ->
            firstUrl(
                image.absUrl("data-src"),
                image.absUrl("src"),
                image.attr("data-src"),
                image.attr("src"),
            )
        } ?: firstVideo?.let { video ->
            firstUrl(
                video.absUrl("poster"),
                video.attr("poster"),
            )
        }

        return SManga.create().apply {
            this.url = url.toString()
            this.title = title
            thumbnail_url = thumbnail
        }
    }

    private fun isClearlyFlagged(title: String): Boolean {
        val normalized = title.lowercase()
            .replace('_', ' ')
            .replace('-', ' ')
        return blockedTitleTerms.any { term ->
            normalized.contains(term)
        }
    }

    private fun firstUrl(vararg values: String): String? {
        values.forEach { value ->
            resolveUrl(value)?.let { return it }
        }
        return null
    }

    private fun resolveUrl(value: String): String? {
        val cleaned = value.trim()
        if (cleaned.isBlank()) return null
        return when {
            cleaned.startsWith("https://") || cleaned.startsWith("http://") -> cleaned
            cleaned.startsWith("//") -> "https:$cleaned"
            cleaned.startsWith("/") -> baseUrl + cleaned
            else -> null
        }
    }

    private fun isEromeHost(host: String): Boolean {
        return host == "erome.com" || host.endsWith(".erome.com")
    }
}
