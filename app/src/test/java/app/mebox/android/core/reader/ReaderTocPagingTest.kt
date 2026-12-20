package app.mebox.android.core.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderTocPagingTest {

    @Test
    fun `empty or single chapter toc groups`() {
        assertEquals(0, ReaderTocPaging.groupCount(0))
        assertEquals(1, ReaderTocPaging.groupCount(1))
        assertEquals(1, ReaderTocPaging.groupCount(100))
        assertEquals(2, ReaderTocPaging.groupCount(101))
        assertEquals(78, ReaderTocPaging.groupCount(7770))
        assertEquals("", ReaderTocPaging.groupLabel(0, 0))
    }

    @Test
    fun `chapter index maps to its group and clamps out of range`() {
        assertEquals(0, ReaderTocPaging.groupIndexOf(0, 1317))
        assertEquals(0, ReaderTocPaging.groupIndexOf(99, 1317))
        assertEquals(1, ReaderTocPaging.groupIndexOf(100, 1317))
        assertEquals(13, ReaderTocPaging.groupIndexOf(1301, 1317))
        assertEquals(13, ReaderTocPaging.groupIndexOf(99999, 1317))
        assertEquals(0, ReaderTocPaging.groupIndexOf(-5, 1317))
        assertEquals(0, ReaderTocPaging.groupIndexOf(3, 0))
    }

    @Test
    fun `group labels show inclusive ranges and short last group`() {
        assertEquals("1-100", ReaderTocPaging.groupLabel(0, 1317))
        assertEquals("101-200", ReaderTocPaging.groupLabel(1, 1317))
        assertEquals("1201-1300", ReaderTocPaging.groupLabel(12, 1317))
        assertEquals("1301-1317", ReaderTocPaging.groupLabel(13, 1317))
        assertEquals("1301-1317", ReaderTocPaging.groupLabel(99, 1317))
    }
}
