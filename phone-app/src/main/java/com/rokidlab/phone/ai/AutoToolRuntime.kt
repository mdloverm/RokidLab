package com.rokidlab.phone.ai

import android.content.Context
import android.util.Base64
import android.util.Log
import com.rokidlab.phone.ai.tools.AutoToolProvider
import com.rokidlab.phone.ai.tools.ToolEntry
import com.rokidlab.phone.platform.ProotInstaller
import com.rokidlab.phone.platform.ProotShell
import org.json.JSONObject

/**
 * 自动工具的运行时中枢：发布（→ ToolRegistry）、调用、执行。
 *
 * ## 职责
 * - [publish]：把 [AutoToolStore] 的快照包装成动态 ToolEntry 发布到 DYNAMIC_SOURCE_AUTO 槽。
 *   每次注册/删除新工具后调用；写时复制保证读者看到一致快照。
 * - [call]：按 wire 名找到脚本 → 跑 proot 容器 → 回填结果；记一次命中。
 * - [Snapshot]：给 [AutoToolProvider] 构造 ToolEntry 用的不可变视图。
 *
 * ## 为什么单独一层而不是塞进 provider
 * provider 只做"声明 + 分派"（与其余 provider 同构），发布时机与执行细节放这里 ——
 * 启动时/注册后由 [CapabilityForge] 与 [com.rokidlab.phone.app.LabApplication] 调 publish。
 */
internal object AutoToolRuntime {
    private const val TAG = "AutoToolRuntime"

    /** 给 provider 用的不可变快照（动态 getter 每次现取，绝不缓存成属性） */
    data class Snapshot(
        val name: String,
        val description: String,
        val language: String,
        val content: String,
        val params: List<String>,
    )

    @Volatile
    private var entries: List<ToolEntry> = emptyList()

    /** 供 provider 的动态 getter 读（每次返回当下快照） */
    fun activeNames(): Set<String> = entries.map { it.name }.toSet()
    fun activeEntries(): List<ToolEntry> = entries

    /**
     * 从存储重新构建并发布到 ToolRegistry。传空库 ⇒ 该来源下线（等价注销）。
     * 必须在主线程之外的初始化或注册后调用一次；内部已 refreshTools，调用方不必再调。
     */
    fun publish(context: Context) {
        val tools = AutoToolStore.list(context.applicationContext)
        val provider = AutoToolProvider
        entries = tools.map { t ->
            provider.entryFor(
                Snapshot(t.name, t.description, t.language, t.content, t.params),
            )
        }
        ToolRegistry.setDynamicProviders(ToolRegistry.DYNAMIC_SOURCE_AUTO, listOf(provider))
        Log.i(TAG, "published ${entries.size} auto tools")
    }

    /** 执行一个自动工具：脚本跑 proot 容器，参数以环境变量注入 */
    fun call(context: Context, name: String, args: JSONObject): String {
        val tool = AutoToolStore.find(context, name)
            ?: return "自动工具「$name」不存在，没有执行。请先用 list_tools 确认可用工具名。"
        AutoToolStore.recordHit(context, name)
        if (!ProotInstaller.isInstalled(context)) {
            return "本机执行环境还没安装（缺少 Ubuntu 容器），自动工具「$name」没有执行。" +
                "请如实告诉用户：需到「设置 → 本机执行环境」安装后再试。"
        }
        val code = wrapScript(tool, args)
        val result = runCatching {
            ProotShell.runCommand(context, code, timeoutSec = 120L)
        }.getOrElse { e ->
            Log.w(TAG, "auto tool $name failed: ${e.javaClass.simpleName}: ${e.message}")
            return "自动工具「$name」执行出错：${e.javaClass.simpleName}: ${e.message}"
        }
        return "自动工具「$name」执行结果：\n" + com.rokidlab.phone.ai.tools.ShellToolProvider.format(result)
    }

    /**
     * 参数注入：把 args 编成 base64，shell 侧解码成 JSON 写到环境变量 LAB_ARGS，
     * 再把用户参数逐个导出为环境变量（脚本可直接 $FOO 读）。避免 JSON 引号/换行破坏 shell。
     * python 脚本走 base64 管道（与 ScriptToolProvider.toShellCode 同一防截断做法）。
     */
    private fun wrapScript(tool: AutoToolStore.AutoTool, args: JSONObject): String {
        val argJson = Base64.encodeToString(args.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val exportArgs = buildString {
            append("export LAB_ARGS=\"$(echo '$argJson' | base64 -d)\"\n")
            tool.params.forEach { p ->
                val v = args.optString(p)
                if (v.isNotEmpty()) {
                    val vb = Base64.encodeToString(v.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                    append("export $p=\"$(echo '$vb' | base64 -d)\"\n")
                }
            }
        }
        val body = if (tool.language == ScriptStore.LANG_PYTHON) {
            val b64 = Base64.encodeToString(tool.content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            "echo '$b64' | base64 -d | python3 -"
        } else {
            tool.content
        }
        return exportArgs + body
    }
}
