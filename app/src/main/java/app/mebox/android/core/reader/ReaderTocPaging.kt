package app.mebox.android.core.reader

/**
 * 超长目录的「按段分组」纯逻辑（与网页端 web/src/utils/chapterGroups.ts 一致）。
 *
 * 书籍动辄上千章，目录面板一屏十几条地滑，想跳到中后段只能长拉滚动条。
 * 这里把条目按固定大小切成若干组，面板顶部给出区间选择（1-100 / 101-200 ...），
 * 选中即整段跳转；滚动时再把选择同步回可见条目所在组。
 */
internal object ReaderTocPaging {
    /** 每组条目数（对应网页端 CHAPTER_GROUP_SIZE）。 */
    const val GROUP_SIZE = 100

    /** 分组总数；total 非正数时返回 0。 */
    fun groupCount(total: Int, size: Int = GROUP_SIZE): Int {
        if (total <= 0 || size <= 0) return 0
        return (total + size - 1) / size
    }

    /** 条目下标所在的组（0 起），越界夹到有效范围。 */
    fun groupIndexOf(index: Int, total: Int, size: Int = GROUP_SIZE): Int {
        val count = groupCount(total, size)
        if (count <= 0) return 0
        val raw = (if (index < 0) 0 else index) / size
        return raw.coerceIn(0, count - 1)
    }

    /** 组的区间文案，如 "1-100"；末组不足一组时自然变短（"1301-1317"）。 */
    fun groupLabel(groupIndex: Int, total: Int, size: Int = GROUP_SIZE): String {
        val count = groupCount(total, size)
        if (count <= 0) return ""
        val idx = groupIndex.coerceIn(0, count - 1)
        val start = idx * size + 1
        val end = minOf(total, (idx + 1) * size)
        return "$start-$end"
    }
}
