package app.mebox.android.core.network

import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 缓存策略是「首屏能不能秒开」的关键：读接口按路径给定 TTL，写接口与
 * 实时数据（播放地址、续播、收藏状态）必须永远不缓存。
 */
class HttpCachePolicyTest {

    private fun ttl(path: String, post: Boolean = false): Int? {
        val builder = Request.Builder().url("https://mebox.example.com$path")
        val request = if (post) {
            builder.post(ByteArray(0).toRequestBody()).build()
        } else {
            builder.get().build()
        }
        return HttpCachePolicy.ttlSeconds(request)
    }

    @Test
    fun `read endpoints are cached`() {
        assertEquals(30, ttl("/api/libraries?with_preview=1&include_total=0"))
        assertEquals(30, ttl("/api/media/recent?limit=18"))
        assertEquals(20, ttl("/api/watch-history/continue?limit=12"))
        // 详情页的续播扫描（只带历史行）可以短缓存；带 media 的历史页列表不缓存。
        assertEquals(15, ttl("/api/watch-history?limit=300&include_media=false"))
        assertEquals(120, ttl("/api/media/media-1"))
        assertEquals(3600, ttl("/api/media/media-1/subtitles?include_embedded=false"))
        assertEquals(300, ttl("/api/media/media-1/episodes"))
        assertEquals(300, ttl("/api/libraries/lib-1/facets"))
        assertEquals(300, ttl("/api/libraries/lib-1/series/episodes?key=abc"))
        assertEquals(60, ttl("/api/reader/books"))
    }

    @Test
    fun `realtime endpoints are never cached`() {
        // 播放地址带令牌，续播进度必须实时；收藏状态刚切换就要生效。
        assertNull(ttl("/api/playback/media-1/info"))
        assertNull(ttl("/api/playback/media-1/resume"))
        assertNull(ttl("/api/media/media-1/favorite/status"))
        assertNull(ttl("/api/favourites"))
        assertNull(ttl("/api/watch-history"))
        assertNull(ttl("/api/watch-history?limit=200&include_media=true"))
        assertNull(ttl("/api/history", post = true))
        assertNull(ttl("/api/media"))
    }

    /**
     * 弹幕接口的响应里掺了当前用户的开关与渲染参数，缓存会导致「关掉弹幕后
     * App 再打开无效」：开关写入成功后重拉弹幕，命中旧缓存又拿回关闭状态。
     */
    @Test
    fun `danmaku endpoints are never cached`() {
        assertNull(ttl("/api/danmaku/media-1"))
        assertNull(ttl("/api/danmaku/media-1?episodeId=42"))
        assertNull(ttl("/api/danmaku/media-1?kw=test"))
        assertNull(ttl("/api/danmaku/config"))
    }

    @Test
    fun `explicit refresh bypasses the cache`() {
        assertNull(ttl("/api/media/media-1/subtitles?refresh=1"))
    }
}
