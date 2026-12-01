package app.mebox.android.core.media

import coil.ImageLoader
import java.util.Collections
import java.util.WeakHashMap

/**
 * 界面创建的 Coil 图片加载器登记表。
 *
 * 图片加载器绑定了当前账号的访问令牌与服务器来源，不能简单做成全局单例，
 * 所以仍然按页面创建；但内存缓存必须能在系统内存告警时统一回收，否则
 * 海报墙解出来的位图会一直占到进程 OOM 才释放。
 *
 * 只持有弱引用：页面销毁后 `ImageLoader.shutdown()` 会释放缓存，这里不会
 * 阻止它被回收。
 */
object MediaImageLoaders {

    private val loaders =
        Collections.newSetFromMap(WeakHashMap<ImageLoader, Boolean>())

    fun register(loader: ImageLoader) {
        synchronized(loaders) { loaders.add(loader) }
    }

    /** 系统内存告警时丢掉已解码的位图；下次显示由磁盘缓存兜底。 */
    fun trimMemory(level: Int) {
        val snapshot = synchronized(loaders) { loaders.toList() }
        snapshot.forEach { loader ->
            runCatching { loader.memoryCache?.trimMemory(level) }
        }
    }
}
