package com.github.avbox.osc.ui.page

import android.content.Context
import com.github.avbox.osc.download.DownloadManager
import com.github.avbox.osc.download.OfflineEpisode
import com.github.avbox.osc.ui.OfflinePlayActivity
import com.github.avbox.osc.util.AppLog

/**
 * 离线播放入口：从缓存索引取本地文件，交给独立播放页。
 */
object OfflinePlayer {

    fun play(context: Context, ep: OfflineEpisode) {
        val path = DownloadManager.localPathOf(ep.key)
        if (path == null) {
            AppLog.i("OfflinePlayer missing file for ${ep.key}")
            return
        }
        OfflinePlayActivity.start(context, path, "${ep.vodName} · ${ep.episodeName}")
    }
}
