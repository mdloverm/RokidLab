package com.rokidlab.phone.design

import android.content.Context
import androidx.annotation.StringRes
import com.rokidlab.phone.R
import com.rokidlab.phone.app.*
import com.rokidlab.phone.adb.*
import com.rokidlab.phone.design.*
import com.rokidlab.phone.filemanager.*
import com.rokidlab.phone.glasses.*
import com.rokidlab.phone.mirror.*
import com.rokidlab.phone.model.*
import com.rokidlab.phone.network.*
import com.rokidlab.phone.settings.*
import com.rokidlab.phone.store.*
import com.rokidlab.phone.util.*
enum class RokidHostApp(
    val id: String,
    @StringRes val displayNameRes: Int,
    val packageName: String,
) {
    GLOBAL(
        id = "global",
        displayNameRes = R.string.host_app_global,
        packageName = "com.rokid.sprite.global.aiapp",
    ),
    CHINA(
        id = "china",
        displayNameRes = R.string.host_app_china,
        packageName = "com.rokid.sprite.aiapp",
    );

    companion object {
        val DEFAULT = GLOBAL

        fun fromId(id: String?): RokidHostApp {
            return values().firstOrNull { it.id == id } ?: DEFAULT
        }
    }
}

/** 主机应用显示名（Rokid AI 国际版 / Rokid AI 中国版） */
internal fun RokidHostApp.displayName(ctx: Context): String = ctx.getString(displayNameRes)
