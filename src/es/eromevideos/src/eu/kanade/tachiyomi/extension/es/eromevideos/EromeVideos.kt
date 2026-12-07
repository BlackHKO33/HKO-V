package eu.kanade.tachiyomi.extension.es.eromevideos

import eu.kanade.tachiyomi.source.media.MediaSourceFactory
import eu.kanade.tachiyomi.source.media.MediaSource

import eu.kanade.tachiyomi.source.media.MediaAsset
import eu.kanade.tachiyomi.source.media.MediaItem
import eu.kanade.tachiyomi.source.media.MediaItemType
import eu.kanade.tachiyomi.source.media.MediaPage
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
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

private const val EROME_ALBUMS_PER_PAGE = 36

@Source
abstract class EromeVideos : KeiSource(), MediaSourceFactory {

    override fun createMediaSources(): List<MediaSource> = listOf(EromeMediaSource())


    private val blockedTitleTerms: List<String> = listOf(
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

        val mangas = links.mapNotNull { link ->
            val albumUrl = link.absUrl("href")
                .ifBlank { link.attr("href") }
                .let(::resolveUrl)
                ?: return@mapNotNull null

            if (!albumUrl.contains("/a/")) {
                return@mapNotNull null
            }

            // Keep each album's title and thumbnail associated with its own card.
            // EroMe may omit one of these elements on individual cards, so do not
            // align three independent selector lists by index or discard the album.
            val card = link.parent()
            val title = link.selectFirst("a.album-title")?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: card?.selectFirst("a.album-title")?.text()?.trim()
                    ?.takeIf { it.isNotBlank() }
                ?: link.attr("title").takeIf { it.isNotBlank() }
                ?: link.text().trim().takeIf { it.isNotBlank() }
                ?: link.selectFirst("img")?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: card?.selectFirst("img.album-thumbnail")?.attr("alt")
                    ?.takeIf { it.isNotBlank() }
                ?: albumUrl.substringAfterLast('/').ifBlank { "Álbum" }

            if (isClearlyFlagged(title)) {
                return@mapNotNull null
            }

            val image = link.selectFirst("img.album-thumbnail")
                ?: card?.selectFirst("img.album-thumbnail")
                ?: link.selectFirst("img")
            val thumbnail = image?.let {
                firstUrl(
                    it.absUrl("data-src"),
                    it.absUrl("src"),
                    it.absUrl("data-original"),
                    it.attr("data-src"),
                    it.attr("src"),
                )
            }

            SManga.create().apply {
                this.url = albumUrl
                this.title = title
                thumbnail_url = thumbnail
            }
        }.distinctBy { it.url }

        // EroMe can render numbered pagination outside the albums container
        // and without a .pagination wrapper. Inspect every page link in the document.
        val hasNumberedNextPage = document.select("a[href]").any { anchor ->
            val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            val nextPage = Regex("[?&]page=(\\d+)")
                .find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()
            anchor.attr("rel").equals("next", ignoreCase = true) ||
                (nextPage != null && nextPage > page)
        }
        // EroMe sometimes omits pagination links from the HTML returned to extensions.
        // Its search/catalog pages contain 36 albums per page; a full page is a safe
        // fallback signal to let KeiSource request the next page.
        val hasNextPage = hasNumberedNextPage || links.size >= EROME_ALBUMS_PER_PAGE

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


private class EromeMediaSource : MediaSource {
    override val id: String = "913000000006"
    override val name: String = "EroMe Videos"
    override val lang: String = "es"
    override val baseUrl: String = "https://www.erome.com"

    private val blockedTitleTerms: List<String> = listOf(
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

    override suspend fun getPopularEntries(page: Int): MediaPage =
        fetchAlbums("$baseUrl/explore?page=$page")

    override suspend fun getLatestEntries(page: Int): MediaPage =
        fetchAlbums("$baseUrl/explore/new?page=$page")

    override suspend fun getSearchEntries(page: Int, query: String): MediaPage {
        val encoded = URLEncoder.encode(query, Charsets.UTF_8.name())
        return fetchAlbums("$baseUrl/search?q=$encoded&page=$page")
    }

    override suspend fun getContent(item: MediaItem, page: Int): MediaPage {
        val document = request(item.url)
        val title = document.selectFirst(".album-title, .page-content h1, h1")
            ?.text()?.trim().orEmpty()
        if (isClearlyFlagged(title)) return MediaPage(emptyList(), false)

        val media = mutableListOf<MediaItem>()
        val seen = mutableSetOf<String>()

        // Read images and native video elements first, preserving their document order.
        for (element in document.select("div.img img, video, video source")) {
            val videoElement = when (element.tagName()) {
                "video" -> element
                "source" -> element.parent()
                else -> null
            }
            val isVideo = videoElement != null
            val url = if (isVideo) {
                firstNonBlank(
                    element.absUrl("src"),
                    element.attr("src"),
                    element.absUrl("data-src"),
                    element.attr("data-src"),
                    videoElement?.absUrl("src"),
                    videoElement?.attr("src"),
                    videoElement?.absUrl("data-src"),
                    videoElement?.attr("data-src"),
                )
            } else {
                firstNonBlank(
                    element.absUrl("data-src"),
                    element.absUrl("src"),
                    element.absUrl("data-original"),
                    element.attr("data-src"),
                    element.attr("src"),
                    element.attr("data-original"),
                )
            } ?: continue

            if (!isMediaUrl(url) || !seen.add(url)) continue

            val poster = videoElement?.let {
                firstNonBlank(it.absUrl("poster"), it.attr("poster"))
            }

            media += MediaItem(
                id = "$page-${media.size}",
                url = url,
                type = if (isVideo) MediaItemType.VIDEO else MediaItemType.IMAGE,
                title = if (isVideo) "Vídeo ${media.size + 1}" else "Imagen ${media.size + 1}",
                thumbnailUrl = poster,
            )
        }

        // EroMe can keep the actual MP4 URL inside player JSON/configuration instead
        // of exposing it as a <video><source>. Search the complete returned HTML as
        // a fallback and normalize JSON-escaped slashes before extracting URLs.
        val html = document.html().replace("\\\\/", "/").replace("\\/", "/")
        val configuredUrls = document.select("[data-setup], [data-video], [data-src], [data-url], [data-poster]")
            .flatMap { element ->
                sequenceOf(
                    element.attr("data-setup"),
                    element.attr("data-video"),
                    element.attr("data-src"),
                    element.attr("data-url"),
                ).flatMap { value -> VIDEO_URL_REGEX.findAll(value).map { it.value } }.toList()
            }
        val fallbackUrls = (
            VIDEO_URL_REGEX.findAll(html).map { it.value } + configuredUrls.asSequence()
        ).mapNotNull(::resolveUrl)
            .distinct()
            .filter { seen.add(it) }

        fallbackUrls.forEach { videoUrl ->
            media += MediaItem(
                id = "$page-${media.size}",
                url = videoUrl,
                type = MediaItemType.VIDEO,
                title = "Vídeo ${media.count { it.type == MediaItemType.VIDEO } + 1}",
                thumbnailUrl = null,
            )
        }

        return MediaPage(media, false)
    }

    override suspend fun getMedia(item: MediaItem): MediaAsset {
        val mime = when (item.type) {
            MediaItemType.VIDEO -> "video/mp4"
            MediaItemType.IMAGE -> imageMime(item.url)
            MediaItemType.COLLECTION -> null
        }
        return MediaAsset(
            url = item.url,
            mimeType = mime,
            headers = mapOf(
                "Referer" to baseUrl + "/",
                "User-Agent" to USER_AGENT,
            ),
        )
    }

    private fun fetchAlbums(url: String): MediaPage {
        val document = request(url)
        val links = document.select("#albums a.album-link")
        val titles = document.select("#albums a.album-title")
        val thumbnails = document.select("#albums img.album-thumbnail")
        val fallbackLinks = if (links.isEmpty()) {
            document.select("a[href*=/a/]")
        } else {
            links
        }

        val entries = fallbackLinks.mapIndexedNotNull { index, link ->
            val albumUrl = resolveUrl(link.absUrl("href").ifBlank { link.attr("href") })
                ?: return@mapIndexedNotNull null
            if (!albumUrl.contains("/a/")) return@mapIndexedNotNull null

            val title = titles.getOrNull(index)?.text()?.trim()
                ?.takeIf(String::isNotBlank)
                ?: link.attr("title").takeIf(String::isNotBlank)
                ?: thumbnails.getOrNull(index)?.attr("alt")?.takeIf(String::isNotBlank)
                ?: link.text().trim().takeIf(String::isNotBlank)
                ?: return@mapIndexedNotNull null

            if (isClearlyFlagged(title)) return@mapIndexedNotNull null

            val image = thumbnails.getOrNull(index)
            val thumbnail = image?.let {
                firstNonBlank(
                    it.absUrl("data-src"), it.absUrl("src"),
                    it.absUrl("data-original"), it.attr("data-src"), it.attr("src"),
                )
            }

            MediaItem(
                id = albumUrl.substringAfter("/a/").trimEnd('/'),
                url = albumUrl,
                type = MediaItemType.COLLECTION,
                title = title,
                thumbnailUrl = thumbnail,
            )
        }.distinctBy { it.url }

        // EroMe's pagination markup is not always wrapped in a .pagination
        // element. Search all page links so numbered pagination is detected too.
        // Ignore links that point to the current or an earlier page.
        val currentPage = pageNumber(url)
        val hasNumberedNextPage = document.select("a[href]").any { anchor ->
            val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            val next = Regex("[?&]page=(\\d+)")
                .find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()
            anchor.attr("rel").equals("next", ignoreCase = true) ||
                (next != null && next > currentPage)
        }
        // Fallback for EroMe responses where pagination controls are not included.
        val hasNext = hasNumberedNextPage || fallbackLinks.size >= EROME_ALBUMS_PER_PAGE
        return MediaPage(entries, hasNext)
    }

    private fun request(url: String): Document {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 20_000
        connection.readTimeout = 30_000
        connection.setRequestProperty("User-Agent", USER_AGENT)
        connection.setRequestProperty("Accept-Language", "es,en;q=0.8")
        connection.setRequestProperty("Referer", "$baseUrl/")
        return try {
            connection.inputStream.bufferedReader(Charsets.UTF_8).use {
                Jsoup.parse(it.readText(), url)
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun isClearlyFlagged(title: String): Boolean {
        val normalized = title.lowercase().replace('_', ' ').replace('-', ' ')
        return blockedTitleTerms.any(normalized::contains)
    }

    private fun resolveUrl(value: String): String? {
        val cleaned = value.trim().replace("\\\\/", "/").replace("\\/", "/")
        if (cleaned.isBlank()) return null
        return when {
            cleaned.startsWith("https://") || cleaned.startsWith("http://") -> cleaned
            cleaned.startsWith("//") -> "https:$cleaned"
            cleaned.startsWith("/") -> "$baseUrl$cleaned"
            else -> null
        }
    }

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() }?.let(::resolveUrl)

    private fun isMediaUrl(url: String): Boolean =
        url.startsWith("https://") || url.startsWith("http://")

    private fun imageMime(url: String): String? = when {
        url.contains(".webp", true) -> "image/webp"
        url.contains(".png", true) -> "image/png"
        url.contains(".gif", true) -> "image/gif"
        url.contains(".avif", true) -> "image/avif"
        else -> "image/jpeg"
    }

    private fun pageNumber(url: String): Int =
        Regex("[?&]page=(\\d+)").find(url)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1

    companion object {
        private val VIDEO_URL_REGEX = Regex(
            """https?:\\?/\\?/v\d+\.erome\.com\\?/[^\s"'<>\\]]+""",
            RegexOption.IGNORE_CASE,
        )

        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36"
    }
}
