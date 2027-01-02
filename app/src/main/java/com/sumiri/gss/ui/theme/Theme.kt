package com.sumiri.gss.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// 深色配色
private val DarkColorScheme = darkColorScheme(
    primary = Blue80,
    secondary = BlueGrey80,
    tertiary = Pink80,
    background = Color(0xFF151515),
    surface = Color(0xFF2F2F2F),
    surfaceVariant = Color(0xFF262626),
    surfaceContainer = Color(0xFF242424),
    surfaceContainerHigh = Color(0xFF2E2E2E),
    surfaceBright = Color(0xFF141414), // 亮调表面：文件管理页「激活」那一侧
    surfaceDim = Color(0xFF1F1F1F), // 暗调表面：文件管理页「未激活」那一侧
    surfaceContainerLowest = Color(0xFF3A3A3A), // 最低层容器：任务管理弹窗里的任务卡片（比对话框底 #2E2E2E 更亮）
    surfaceTint = Color.Transparent, // 禁用系统色彩强行偏色
    onPrimary = Color.Black,
    onBackground = Color(0xFFE6E1E5),
    onSurface = Color(0xFFE6E1E5),
    onSurfaceVariant = Color(0xFFCAC4D0),
    outlineVariant = Color(0xFF4C4E57)
)

// 浅色配色
private val LightColorScheme = lightColorScheme(
    primary = Blue40, // 主色：主按钮底色、顶栏标题、开关开启态、刷新图标、进度条
    onPrimary = Color.White, // 主色上的文字/图标色（浅色下主色偏深，用白字）
    secondary = BlueGrey40, // 次色：次要强调元素
    tertiary = Pink40, // 第三色：点缀色
    background = Color(0xFFEFEFEF), // 页面背景：最底层画布（设置页列表行也用它）
    onBackground = Color(0xFF1C1B1F), // 背景上的主要文字色：正文、任务名称、对话框说明
    surface = Color(0xFFF6F6F6), // 表面色：卡片底色；顶栏/Tab栏未指定时也回退到它
    onSurface = Color(0xFF1C1B1F), // 表面上的主要文字色：卡片内任务名、对话框标题
    surfaceVariant = Color(0xFFE4E4E8), // 旧版表面变体：部分 Material 组件回退使用
    onSurfaceVariant = Color(0xFF49454F), // 次要文字：本地/远端目录行、副标题、占位提示
    surfaceContainer = Color(0xFFF3F3F3), // 低层级容器：顶部标题栏、底部 Tab 栏、列表项背景
    surfaceContainerHigh = Color(0xFFF1F1F1), // 高层级容器：对话框、下拉菜单
    surfaceBright = Color(0xFFFFFFFF), // 亮调表面：文件管理页中「激活」那一侧的面板
    surfaceDim = Color(0xFFF8F8F8), // 暗调表面：文件管理页中「未激活」那一侧的面板
    surfaceContainerLowest = Color(0xFFE8E8EA), // 最低层容器：任务管理弹窗里的任务卡片（比对话框底 #ECECEC 略深）
    surfaceTint = Color.Transparent, // 表面着色：保持透明，填色会让所有容器整体偏色
    outlineVariant = Color(0xFFB5B5BE)//描边颜色
)

/**
 * 当前是否深色主题（跟随 [GameSSTheme] 的 darkTheme 参数，而不是系统设置）。
 *
 * 应用内有「强制浅色 / 强制深色」选项，用 isSystemInDarkTheme() 会判断错，
 * 所以通过 CompositionLocal 传递实际生效的模式。
 */
val LocalIsDarkTheme = androidx.compose.runtime.staticCompositionLocalOf { false }

@Composable
fun GameSSTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme

    androidx.compose.runtime.CompositionLocalProvider(
        LocalIsDarkTheme provides darkTheme
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = Typography,
            content = content
        )
    }
}
