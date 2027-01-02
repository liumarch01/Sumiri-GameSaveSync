package com.sumiri.gss.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// 深色模式==========
val Blue80 = Color(0xFF6098FF)
val BlueGrey80 = Color(0x4D6098FF)//0x4D80BAFF
val Pink80 = Color(0xB3FF9B9B)
// 浅色模式==========
val Blue40 = Color(0xFF4F98FF)
val BlueGrey40 = Color(0x264F98FF)//0x4D66A8FF
val Pink40 = Color(0xCCFFB4B4)

/** SMB（深色模式） */
val SmbColorDark = Color(0xCC6194FF)
/** SMB（浅色模式） */
val SmbColorLight = Color(0xCC6194FF)

/**
 *
 * Material3 的 ColorScheme 没有「自定义颜色」槽位，所以协议标签颜色单独放这里。
 * 用 [LocalIsDarkTheme] 而不是 isSystemInDarkTheme()：
 * 应用内有「强制浅色 / 强制深色」选项，后者会判断错。
 */
@Composable
fun smbBadgeColor(): Color =
    if (LocalIsDarkTheme.current) SmbColorDark else SmbColorLight
