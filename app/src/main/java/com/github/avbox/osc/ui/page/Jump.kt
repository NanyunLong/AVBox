package com.github.avbox.osc.ui.page

import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.github.avbox.osc.ui.DetailActivity
import com.github.avbox.osc.ui.SearchActivity

/** 详情页收到此标记时，进入后立即开始播放（历史页播放按钮用）。 */
const val EXTRA_AUTO_PLAY = "taobox.autoPlay"

fun Context.jumpToDetail(
    id: String?,
    sourceKey: String?,
    title: String?,
    picture: String?,
    collect: Boolean = false,
    autoPlay: Boolean = false,
) {
    val bundle = Bundle()
    bundle.putString("id", id.orEmpty())
    bundle.putString("sourceKey", sourceKey.orEmpty())
    bundle.putString("title", title)
    bundle.putString("picture", picture)
    bundle.putBoolean("collect", collect)
    bundle.putBoolean(EXTRA_AUTO_PLAY, autoPlay)
    startActivity(Intent(this, DetailActivity::class.java).putExtras(bundle))
}

fun Context.jumpToSearch(title: String) {
    val bundle = Bundle()
    bundle.putString("title", title)
    startActivity(Intent(this, SearchActivity::class.java).putExtras(bundle))
}
