package app.mebox.android.core.reader

import app.mebox.android.core.network.ReaderBookDto

/** 同书普通预加载与本地软解文件合并展示；不重复计算 file: 直读资源。 */
fun mergeReaderBookStorage(vararg groups: List<ReaderBookStorage>): List<ReaderBookStorage> =
    groups.flatMap { it }.groupBy { it.bookId }.map { (id, rows) ->
        ReaderBookStorage(
            bookId = id,
            name = rows.firstOrNull { it.name.isNotBlank() && it.name != id }?.name ?: rows.first().name,
            automaticBytes = rows.sumOf { it.automaticBytes },
            downloadBytes = rows.sumOf { it.downloadBytes },
            automaticChapters = rows.sumOf { it.automaticChapters },
            downloadChapters = rows.sumOf { it.downloadChapters },
            author = rows.firstOrNull { it.author.isNotBlank() }?.author.orEmpty(),
            coverUrl = rows.firstOrNull { it.coverUrl.isNotBlank() }?.coverUrl.orEmpty(),
            bookType = rows.firstOrNull { it.bookType >= 0 }?.bookType ?: -1,
        )
    }.filter { it.totalBytes > 0 }.sortedWith(compareByDescending<ReaderBookStorage> { it.totalBytes }.thenBy { it.bookId })

/**
 * 用本机书架快照补充封面、作者、类型与书名。
 *
 * 书架快照只是展示元数据，不参与占用统计；找不到的书保留缓存目录里的身份信息。
 */
fun enrichReaderBookStorage(
    books: List<ReaderBookStorage>,
    catalog: List<ReaderBookDto>,
): List<ReaderBookStorage> {
    if (books.isEmpty() || catalog.isEmpty()) return books
    val byId = catalog.associateBy { it.id }
    return books.map { book ->
        val meta = byId[book.bookId] ?: return@map book
        book.copy(
            name = book.name.takeUnless { it.isBlank() || it == book.bookId } ?: meta.name.ifBlank { book.name },
            author = book.author.ifBlank { meta.author },
            coverUrl = book.coverUrl.ifBlank { meta.coverUrl },
            bookType = meta.type,
        )
    }
}
