package com.github.avbox.osc.sourcedata

import android.text.TextUtils
import com.github.catvod.crawler.SpiderReaper
import com.github.avbox.osc.api.ApiConfig
import com.github.avbox.osc.bean.AbsXml
import com.github.avbox.osc.bean.SourceBean
import com.github.avbox.osc.util.AppLog
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.UnsupportedEncodingException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class SearchLoader(
    private val gson: Gson,
    private val extendCache: ConcurrentHashMap<String, String>,
    private val searchResult: SourceChannel<AbsXml?>,
    private val resultParser: SourceResultParser,
) {

    suspend fun getSearch(sourceKey: String?, wd: String?) {
        getSearch(sourceKey, wd, "")
    }

    suspend fun getSearch(sourceKey: String?, wd: String?, searchToken: String?) {
        getSearch(sourceKey, wd, searchToken, searchResult)
    }

    private suspend fun getSearch(sourceKey: String?, wd: String?, searchToken: String?, result: SourceChannel<AbsXml?>) {
        com.github.avbox.osc.util.DiagLog.i("SRC", "getSearch key=$sourceKey wd=$wd")
        val sourceBean = ApiConfig.get().getSource(sourceKey)
        if (sourceBean == null) {
            com.github.avbox.osc.util.DiagLog.i("SRC", "sourceBean null key=$sourceKey")
        } else {
            com.github.avbox.osc.util.DiagLog.i("SRC", "type=${sourceBean.type} searchable=${sourceBean.isSearchable()} quick=${sourceBean.isQuickSearch()}")
        }
        if (sourceBean == null) {
            resultParser.postEmptySearchResult(result, sourceKey, searchToken)
            return
        }
        val type = sourceBean.type
        if (type == 3) {
            searchFromSpider(sourceBean, wd, result, searchToken)
        } else if (type == 0 || type == 1) {
            searchFromApi(sourceBean, wd, result, searchToken)
        } else if (type == 4) {
            searchFromExtendedApi(sourceBean, wd, result, searchToken)
        } else {
            resultParser.postEmptySearchResult(result, sourceBean.key, searchToken)
        }
    }

    private suspend fun searchFromSpider(sourceBean: SourceBean, wd: String?, result: SourceChannel<AbsXml?>, searchToken: String?) {
        try {
            val search = withContext(Dispatchers.IO) {
                val spider = ApiConfig.get().getCSP(sourceBean)
                SpiderReaper.track(spider) { spider.searchContent(wd, false) }
            }
            com.github.avbox.osc.util.DiagLog.i("SRC", "spider done key=${sourceBean.key} len=${search?.length ?: 0}")
            withContext(Dispatchers.IO) {
                if (!TextUtils.isEmpty(search)) {
                    val parsed = resultParser.json(result, search, sourceBean.key, searchToken)
                    com.github.avbox.osc.util.DiagLog.i("SRC", "parse key=${sourceBean.key} videos=${parsed?.movie?.videoList?.size ?: 0}")
                } else {
                    resultParser.json(result, "", sourceBean.key, searchToken)
                }
            }
        } catch (e: CancellationException) {
            com.github.avbox.osc.util.DiagLog.i("SRC", "spider cancelled key=${sourceBean.key}")
            throw e
        } catch (th: Throwable) {
            com.github.avbox.osc.util.DiagLog.e("SRC", "spider throw key=${sourceBean.key}", th)
            AppLog.e("SourceViewModel", th)
            withContext(Dispatchers.IO) { resultParser.json(result, "", sourceBean.key, searchToken) }
        }
    }

    private suspend fun searchFromApi(sourceBean: SourceBean, wd: String?, result: SourceChannel<AbsXml?>, searchToken: String?) {
        val type = sourceBean.type

        try {
            val body = SourceHelper.siteGet(sourceBean) {
                params("wd", wd)
                if (type == 1) {
                    params("ac", "detail")
                }
                // 快速搜索：只搜可快速搜索的源，返回更精准
                if (sourceBean.isQuickSearch()) params("quick", "true")
            }
            withContext(Dispatchers.IO) {
                if (type == 0) {
                    resultParser.xml(result, body, sourceBean.key, searchToken)
                } else {
                    resultParser.json(result, body, sourceBean.key, searchToken)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            resultParser.postEmptySearchResult(result, sourceBean.key, searchToken)
        }
    }

    private suspend fun searchFromExtendedApi(sourceBean: SourceBean, wd: String?, result: SourceChannel<AbsXml?>, searchToken: String?) {

        val (extend, queryWd) = withContext(Dispatchers.IO) {
            var queryWd = wd
            try {
                queryWd = URLEncoder.encode(queryWd, "UTF-8")
            } catch (e: UnsupportedEncodingException) {
                AppLog.e("SourceViewModel", e)
            }
            SourceHelper.fixUrlDirect(extendCache, gson, sourceBean.ext) to queryWd
        }

        try {
            val body = SourceHelper.siteGet(sourceBean) {
                params("wd", queryWd)
                params("ac", "detail")
                params("quick", "false")
                if (extend != null && extend.isNotEmpty()) {
                    params("extend", extend)
                }
            }
            withContext(Dispatchers.IO) { resultParser.json(result, body, sourceBean.key, searchToken) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.i("echo-t4 search-onError")
            resultParser.postEmptySearchResult(result, sourceBean.key, searchToken)
        }
    }
}
