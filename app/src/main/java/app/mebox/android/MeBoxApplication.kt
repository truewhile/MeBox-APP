package app.mebox.android

import android.app.Application
import app.mebox.android.core.log.DiagnosticsLog
import app.mebox.android.core.media.MediaImageLoaders
import app.mebox.android.di.AppContainer

class MeBoxApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        // 先安装日志与崩溃捕获，再创建依赖；启动阶段的异常也能留下记录。
        DiagnosticsLog.install(this)
        container = AppContainer(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // 播放器采样缓冲、字幕解析和图片缓存共用同一块 Java 堆；系统下发
        // 内存告警时先释放已解码的位图，不要等到真正 OOM 才被动回收。
        MediaImageLoaders.trimMemory(level)
        DiagnosticsLog.d("Mem", "onTrimMemory level=$level ${DiagnosticsLog.heapSummary()}")
    }
}
