package com.wuwa.helper.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

/**
 * 鸣潮助手全局主题。
 *
 * 使用 Miuix（HyperOS/澎湃风格）UI 库的动态取色（Monet）主题，
 * 在系统支持时跟随壁纸取色，呈现与澎湃 OS 一致的视觉风格。
 */
@Composable
fun ComposeEmptyActivityTheme(
    content: @Composable () -> Unit
) {
    val controller = remember {
        ThemeController(
            colorSchemeMode = ColorSchemeMode.MonetSystem
        )
    }
    MiuixTheme(
        controller = controller,
        content = content
    )
}
