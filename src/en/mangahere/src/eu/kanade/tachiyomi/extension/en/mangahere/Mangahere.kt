package eu.kanade.tachiyomi.extension.en.mangahere

import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.addCookie
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.tryParseDate
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.time.format.DateTimeFormatter
import java.util.Calendar
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Mangahere : KeiSource() {
    private val mobileUrl = "https://m.mangahere.cc"

    override fun OkHttpClient.Builder.configureClient() = apply {
        addCookie("isAdult" to "1")
        addCookie({ mobileUrl.toHttpUrl().host }, "isAdult" to "1")
        rateLimit(1, 2.seconds) {
            it.host == baseUrl.toHttpUrl().host || it.host == mobileUrl.toHttpUrl().host
        }
    }

    private val dateFormat = DateTimeFormatter.ofPattern("MMM dd,yyyy", Locale.ENGLISH)

    // Popular Manga

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        val document = client.get("$baseUrl/directory/$page.htm", Fetch.DOCUMENT).asJsoup()
        val mangas = document.select(popularMangaSelector()).map { popularMangaFromElement(it) }
        val hasNextPage = document.selectFirst(popularMangaNextPageSelector()) != null
        return MangasPage(mangas, hasNextPage)
    }

    private fun popularMangaSelector() = ".manga-list-1-list li"

    private fun popularMangaNextPageSelector() = "div.pager-list-left a:last-child"

    private fun popularMangaFromElement(element: Element): SManga {
        val manga = SManga.create()
        val titleElement = element.selectFirst("a")!!
        manga.title = titleElement.attr("title")
        manga.setUrlWithoutDomain(titleElement.absUrl("href"))
        manga.thumbnailUrl = element.selectFirst("img.manga-list-1-cover")?.absUrl("src")
        return manga
    }

    // Latest Updates

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val document = client.get("$baseUrl/directory/$page.htm?latest", Fetch.DOCUMENT).asJsoup()
        val mangas = document.select(latestUpdatesSelector()).map { popularMangaFromElement(it) }
        val hasNextPage = document.selectFirst(latestUpdatesNextPageSelector()) != null
        return MangasPage(mangas, hasNextPage)
    }

    private fun latestUpdatesSelector() = ".manga-list-1-list li"

    private fun latestUpdatesNextPageSelector() = "div.pager-list-left a:last-child"

    // Search

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = "$baseUrl/search".toHttpUrl().newBuilder()

        filters.forEach { filter ->
            when (filter) {
                is TypeList -> url.addEncodedQueryParameter("type", types[filter.values[filter.state]].toString())

                is CompletionList -> url.addEncodedQueryParameter("st", filter.state.toString())

                is RatingList -> {
                    url.addEncodedQueryParameter("rating_method", "gt")
                    url.addEncodedQueryParameter("rating", filter.state.toString())
                }

                is GenreList -> {
                    val includeGenres = mutableSetOf<Int>()
                    val excludeGenres = mutableSetOf<Int>()
                    filter.state.forEach { genre ->
                        if (genre.isIncluded()) includeGenres.add(genre.id)
                        if (genre.isExcluded()) excludeGenres.add(genre.id)
                    }
                    url.apply {
                        addEncodedQueryParameter("genres", includeGenres.joinToString(","))
                        addEncodedQueryParameter("nogenres", excludeGenres.joinToString(","))
                    }
                }

                is ArtistFilter -> {
                    url.addEncodedQueryParameter("artist_method", "cw")
                    url.addEncodedQueryParameter("artist", filter.state)
                }

                is AuthorFilter -> {
                    url.addEncodedQueryParameter("author_method", "cw")
                    url.addEncodedQueryParameter("author", filter.state)
                }

                is YearFilter -> {
                    url.addEncodedQueryParameter("released_method", "eq")
                    url.addEncodedQueryParameter("released", filter.state)
                }

                else -> {}
            }
        }

        url.apply {
            addEncodedQueryParameter("page", page.toString())
            addEncodedQueryParameter("title", query)
            addEncodedQueryParameter("sort", null)
            addEncodedQueryParameter("stype", 1.toString())
            addEncodedQueryParameter("name", null)
        }

        val document = client.get(url.build(), Fetch.DOCUMENT).asJsoup()
        val mangas = document.select(searchMangaSelector()).map { searchMangaFromElement(it) }
        val hasNextPage = document.selectFirst(searchMangaNextPageSelector()) != null
        return MangasPage(mangas, hasNextPage)
    }

    private fun searchMangaSelector() = ".manga-list-4-list > li"

    private fun searchMangaNextPageSelector() = "div.pager-list-left a:last-child"

    private fun searchMangaFromElement(element: Element): SManga {
        val manga = SManga.create()
        val titleEl = element.selectFirst(".manga-list-4-item-title > a")
        manga.setUrlWithoutDomain(titleEl?.absUrl("href") ?: "")
        manga.title = titleEl?.attr("title") ?: ""
        manga.thumbnailUrl = element
            .selectFirst("img.manga-list-4-cover")
            ?.absUrl("src")
        return manga
    }

    // Manga Details

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        val updatedManga = mangaDetailsFromDocument(document)
        val updatedChapters = chapterListFromDocument(document)

        // Explicitly ignoring `fetchChapters` as we would otherwise provide incomplete data
        // Get a chapter, check if the manga is licensed.
        val aChapterUrl = getChapterUrl(updatedChapters.first())
        val aChapterDocument = client.get(aChapterUrl, Fetch.DOCUMENT).asJsoup()
        if (aChapterDocument.select("p.detail-block-content").hasText()) updatedManga.status = SManga.Status.LICENSED

        return SMangaUpdate(updatedManga, updatedChapters)
    }

    private fun mangaDetailsFromDocument(document: Document): SManga {
        val manga = SManga.create()
        manga.author = document.selectFirst(".detail-info-right-say > a")?.text()
        manga.genre = document.select(".detail-info-right-tag-list > a").joinToString { it.text() }
        manga.description = document.selectFirst(".fullcontent")?.text()
        manga.thumbnailUrl = document.selectFirst("img.detail-info-cover-img")?.absUrl("src")

        document.selectFirst("span.detail-info-right-title-tip")?.text()?.also { statusText ->
            when {
                statusText.contains("ongoing", true) -> manga.status = SManga.Status.ONGOING
                statusText.contains("completed", true) -> manga.status = SManga.Status.COMPLETED
                else -> manga.status = SManga.Status.UNKNOWN
            }
        }

        return manga
    }

    // Chapters

    private fun chapterListSelector() = "ul.detail-main-list > li"

    private fun chapterFromElement(element: Element): SChapter {
        val chapter = SChapter.create()
        chapter.setUrlWithoutDomain(element.selectFirst("a")!!.absUrl("href"))
        chapter.name = element.selectFirst("a p.title3")!!.text()
        chapter.dateUpload = element.selectFirst("a p.title2")?.text()?.let { parseChapterDate(it) } ?: 0
        return chapter
    }

    private fun chapterListFromDocument(document: Document): List<SChapter> = document.select(chapterListSelector()).map { chapterFromElement(it) }

    private fun parseChapterDate(date: String): Long = if ("Today" in date || " ago" in date) {
        Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    } else if ("Yesterday" in date) {
        Calendar.getInstance().apply {
            add(Calendar.DATE, -1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    } else {
        dateFormat.tryParseDate(date)
    }

    // Pages

    // The desktop reader builds image URLs in obfuscated JS; the mobile roll view lists every page as plain HTML.
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterPath = chapter.url.substringBeforeLast("/").replaceFirst("/manga/", "/roll_manga/")
        val pageHeaders = headers.newBuilder().set("Referer", "$mobileUrl/").build()
        val document = client.get("$mobileUrl$chapterPath/", pageHeaders, Fetch.DOCUMENT).asJsoup()

        return document.select("#viewer img").mapIndexed { index, img ->
            Page(index, imageUrl = img.absUrl("data-original"))
        }
    }

    override fun getFilterList(data: JsonElement?) = FilterList(
        TypeList(types.keys.toList().sorted().toTypedArray()),
        ArtistFilter("Artist"),
        AuthorFilter("Author"),
        GenreList(genres()),
        RatingList(ratings),
        YearFilter("Year released"),
        CompletionList(completions),
    )
}
