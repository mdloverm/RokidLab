package com.rokidlab.phone.store

import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.rokidlab.phone.R
import com.rokidlab.phone.ai.dsh.Wallpaper
import com.rokidlab.phone.ai.dsh.WallpaperStore
import com.rokidlab.phone.design.BrewBg
import com.rokidlab.phone.design.BrewBorder
import com.rokidlab.phone.design.BrewChat
import com.rokidlab.phone.design.BrewCoral
import com.rokidlab.phone.design.BrewMuted
import com.rokidlab.phone.design.BrewPanelHi
import com.rokidlab.phone.design.BrewTextBright
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 聊天背景管理页（2026-11-23 壁纸通道 P0）：列出插件中心提取的壁纸，点击切换激活，
 * 「恢复默认」回到纯色背景。缩略图降采样解码（128px 足够），失败占位纯色。
 * 纯展示页——壁纸是纯展示数据，不参与任何工具判定（见 WallpaperStore）。
 */
@Composable
internal fun WallpaperManagePage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var reloadTick by remember { mutableStateOf(0) }
    // 文件读取走 IO：列表快照随 reloadTick 重算（激活状态在 WallpaperStore.activeWallpaper 上，自动重组）
    val walls = remember(reloadTick) { WallpaperStore.list(ctx) }

    Dialog(
        onDismissRequest = onBack,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(BrewBg)
                .padding(20.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) {
                    Text(
                        stringResource(R.string.plugin_center_detail_back),
                        color = BrewChat,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Text(
                    stringResource(R.string.wallpaper_manage_title),
                    color = BrewTextBright,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                // 恢复默认：activeWallpaper 置 null（prefs 同步清），背景层自动回落纯色
                if (WallpaperStore.activeWallpaper != null) {
                    TextButton(onClick = {
                        WallpaperStore.setActive(ctx, null)
                        Toast.makeText(ctx, R.string.wallpaper_manage_reset_done, Toast.LENGTH_SHORT).show()
                    }) {
                        Text(
                            stringResource(R.string.wallpaper_manage_default),
                            color = BrewCoral,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(R.string.wallpaper_manage_desc),
                color = BrewMuted,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(10.dp))
            if (walls.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(
                        stringResource(R.string.wallpaper_manage_empty),
                        color = BrewMuted,
                        fontSize = 13.sp,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(walls, key = { it.id }) { wall ->
                        WallpaperRow(
                            wall = wall,
                            active = WallpaperStore.activeWallpaper?.id == wall.id,
                            onClick = {
                                WallpaperStore.setActive(ctx, wall.id)
                                Toast.makeText(ctx, R.string.wallpaper_manage_applied, Toast.LENGTH_SHORT).show()
                            },
                            onDelete = {
                                WallpaperStore.remove(ctx, wall.id)
                                reloadTick++ // 列表快照重读（remove 内部已处理激活回退）
                            },
                        )
                    }
                }
            }
        }
    }
}

/** 壁纸行：缩略图（128px 降采样，IO 线程）+ 名称 + 来源 + 当前徽标 + 删除。侧栏美化页签与设置页共用。 */
@Composable
internal fun WallpaperRow(
    wall: Wallpaper,
    active: Boolean,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    var thumb by remember(wall.id) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(wall.id) {
        thumb = withContext(Dispatchers.IO) {
            runCatching {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(wall.imagePath, opts)
                var sample = 1
                while (opts.outWidth / (sample * 2) >= 128 && opts.outHeight / (sample * 2) >= 128) sample *= 2
                BitmapFactory.decodeFile(wall.imagePath, BitmapFactory.Options().apply { inSampleSize = sample })
            }.getOrNull()
        }
    }
    val rowShape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(rowShape)
            .background(BrewBg)
            .drawBehind {
                if (active) {
                    drawRect(color = BrewChat, size = Size(3.dp.toPx(), size.height))
                }
            }
            .border(1.dp, if (active) BrewChat else BrewBorder, rowShape)
            .clickable(onClick = onClick)
            .padding(start = 10.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(BrewPanelHi)
                .border(1.dp, BrewBorder, RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) {
            val t = thumb
            if (t != null) {
                Image(
                    bitmap = t.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            }
        }
        Spacer(Modifier.width(9.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = wall.name,
                    color = BrewTextBright,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (active) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.wallpaper_manage_active).uppercase(),
                        color = BrewChat,
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 1.5.sp,
                        maxLines = 1,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .border(1.dp, BrewChat.copy(alpha = 0.5f), RoundedCornerShape(999.dp))
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                }
            }
            Text(
                text = wall.source,
                color = BrewMuted,
                fontSize = 10.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 1.dp),
            )
        }
        Spacer(Modifier.width(5.dp))
        SideIconActionButton(
            icon = Icons.Filled.Close,
            contentDescription = stringResource(R.string.wallpaper_manage_delete),
            tint = BrewCoral,
            borderColor = BrewBorder,
            onClick = onDelete,
        )
    }
}
