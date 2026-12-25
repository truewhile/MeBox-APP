package app.mebox.android.core.reader

import app.mebox.android.core.network.ReaderBookDto
import org.junit.Assert.*
import org.junit.Test

class ReaderStorageSummaryTest {
    @Test fun `merges main and local decoder bytes without hiding manual downloads`() {
        val main = ReaderBookStorage("book", "一本书", 100, 200, 2, 3)
        val decoder = ReaderBookStorage("book", "book", 50, 0, 1, 0)
        val merged = mergeReaderBookStorage(listOf(main), listOf(decoder)).single()
        assertEquals("一本书", merged.name)
        assertEquals(150L, merged.automaticBytes)
        assertEquals(200L, merged.downloadBytes)
        assertEquals(350L, merged.totalBytes)
        assertEquals(3, merged.automaticChapters)
        assertEquals(3, merged.downloadChapters)
    }

    @Test fun `empty metadata is omitted and largest books are listed first`() {
        val books = mergeReaderBookStorage(listOf(
            ReaderBookStorage("empty", "空", 0, 0, 0, 0),
            ReaderBookStorage("small", "小", 1, 2, 1, 1),
            ReaderBookStorage("big", "大", 100, 0, 1, 0),
        ))
        assertEquals(listOf("big", "small"), books.map { it.bookId })
    }

    @Test fun `merge keeps display metadata from whichever source has it`() {
        val main = ReaderBookStorage("book", "book", 100, 0, 1, 0)
        val decoder = ReaderBookStorage(
            "book", "一本有声书", 50, 0, 1, 0,
            author = "作者", coverUrl = "https://example.com/cover.jpg", bookType = 1,
        )
        val merged = mergeReaderBookStorage(listOf(main), listOf(decoder)).single()
        assertEquals("一本有声书", merged.name)
        assertEquals("作者", merged.author)
        assertEquals("https://example.com/cover.jpg", merged.coverUrl)
        assertEquals(1, merged.bookType)
        assertEquals(150L, merged.totalBytes)
    }

    @Test fun `catalog enriches cover author name and type without changing usage`() {
        val cached = listOf(
            ReaderBookStorage("book-1", "book-1", 100, 200, 1, 2),
            ReaderBookStorage("removed", "已下架", 1, 0, 1, 0),
        )
        val catalog = listOf(
            ReaderBookDto(
                id = "book-1",
                name = "斗破苍穹",
                author = "天蚕土豆",
                coverUrl = "/api/reader/media?path=cover.jpg",
                type = 2,
            ),
        )
        val enriched = enrichReaderBookStorage(cached, catalog)
        val matched = enriched[0]
        assertEquals("斗破苍穹", matched.name)
        assertEquals("天蚕土豆", matched.author)
        assertEquals("/api/reader/media?path=cover.jpg", matched.coverUrl)
        assertEquals(2, matched.bookType)
        assertEquals(100L, matched.automaticBytes)
        assertEquals(200L, matched.downloadBytes)
        assertEquals(2, matched.downloadChapters)
        assertEquals("已下架", enriched[1].name)
        assertEquals("", enriched[1].author)
        assertEquals("", enriched[1].coverUrl)
        assertEquals(-1, enriched[1].bookType)
    }
}
