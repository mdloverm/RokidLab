package com.rokidlab.rokidlink

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.util.Log
import org.json.JSONArray

/**
 * 眼镜端 Lab 工具 Provider —— 同设备第三方 APK 经 ContentResolver 调**手机端** Lab 的 AI 工具。
 *
 * 链路：APK → 本 Provider → [LabLinkServer.callLabTool]（RFCOMM 复用流）→ 手机 LabLinkClient
 * → ToolRegistry。本类只做 URI ↔ 工具调用的翻译，不建任何新连接、不做 UI。
 *
 * 暴露两个 path（authority = [AUTHORITY]）：
 * - `content://$AUTHORITY/run?name=TOOL&args=JSON` → 单行单列 [COLUMN_RESULT]
 * - `content://$AUTHORITY/list`                  → 多行单列 [COLUMN_NAME]
 *
 * ## 为什么不加 android:permission
 * 眼镜是单用户设备，调用方是用户自己 side-load 的 APK；真正的危险操作二次确认在手机端
 * ToolRegistry 内部，Provider 再加一道权限只会让生成的 APK 模板被迫声明权限而更容易失败。
 *
 * ## 返回值约定
 * 成功 = 工具结果文本；失败 = 以 "ERROR: " 开头（机器可读的接口契约，故不走 strings.xml）。
 */
class LabToolProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.rokidlab.rokidlink.tool"

        const val COLUMN_RESULT = "result"
        const val COLUMN_NAME = "name"

        /** 「列出全部工具」伪工具名（手机端 LabLinkClient 同值；非真实工具） */
        const val TOOL_LIST = "__list__"

        private const val TAG = "LabToolProvider"
        private const val CODE_RUN = 1
        private const val CODE_LIST = 2

        private val matcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(AUTHORITY, "run", CODE_RUN)
            addURI(AUTHORITY, "list", CODE_LIST)
        }
    }

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        return try {
            when (matcher.match(uri)) {
                CODE_RUN -> runTool(uri)
                CODE_LIST -> listTools()
                else -> resultCursor("ERROR: unknown path ${uri.path}")
            }
        } catch (e: Throwable) {
            Log.e(TAG, "query failed for $uri", e)
            resultCursor("ERROR: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun runTool(uri: Uri): Cursor {
        val name = uri.getQueryParameter("name").orEmpty().trim()
        if (name.isEmpty()) return resultCursor("ERROR: missing 'name' query parameter")
        val args = uri.getQueryParameter("args").orEmpty().ifBlank { "{}" }
        val server = LabLinkServer.active ?: return resultCursor("ERROR: LabLink server not running")
        val result = server.callLabTool(name, args) ?: LabLinkServer.NO_SESSION_ERROR
        Log.i(TAG, "run $name -> ${result.length} chars")
        return resultCursor(result)
    }

    private fun listTools(): Cursor {
        val cursor = MatrixCursor(arrayOf(COLUMN_NAME))
        val server = LabLinkServer.active ?: return cursor
        val raw = server.callLabTool(TOOL_LIST, "{}") ?: return cursor
        // 手机端回的是 JSON 数组字符串；解析失败按空列表处理（链路异常不该把 Provider 打崩）
        val names = try {
            JSONArray(raw)
        } catch (e: Throwable) {
            Log.w(TAG, "listTools: peer returned non-array payload (${raw.length} chars)")
            return cursor
        }
        for (i in 0 until names.length()) {
            val n = names.optString(i)
            if (n.isNotEmpty()) cursor.addRow(arrayOf(n))
        }
        return cursor
    }

    private fun resultCursor(value: String): Cursor =
        MatrixCursor(arrayOf(COLUMN_RESULT)).apply { addRow(arrayOf(value)) }

    override fun getType(uri: Uri): String = "vnd.android.cursor.item/vnd.rokidlab.toolbridge.result"

    // 只读桥：写入操作一律拒绝，避免被当成存储型 Provider 误用
    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("LabToolProvider is read-only")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("LabToolProvider is read-only")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException("LabToolProvider is read-only")
}
