package com.yanyu.remote

import android.content.Context
import android.util.Log

/**
 * 轻量日志封装：与 android.util.Log 用法一致（内部调用 Log.d / Log.w / Log.e）。
 */
object AppLog {
    fun init(ctx: Context?) {
    }

    fun d(tag: String, msg: String) {
        Log.d(tag, msg)
    }

    fun w(tag: String, msg: String, tr: Throwable? = null) {
        if (tr != null) Log.w(tag, msg, tr) else Log.w(tag, msg)
    }

    fun e(tag: String, msg: String, tr: Throwable? = null) {
        if (tr != null) Log.e(tag, msg, tr) else Log.e(tag, msg)
    }
}