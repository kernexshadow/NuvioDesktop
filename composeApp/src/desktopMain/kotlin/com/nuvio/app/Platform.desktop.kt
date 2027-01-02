package com.nuvio.app

import com.nuvio.app.features.player.desktop.DesktopHostOs

class DesktopPlatform : Platform {
    override val name: String = "Desktop ${System.getProperty("os.name").orEmpty()}".trim()
}

actual fun getPlatform(): Platform = DesktopPlatform()

internal actual val isIos: Boolean = false
internal actual val isDesktop: Boolean = true
internal actual val isWindows: Boolean = System.getProperty("os.name").orEmpty().lowercase().contains("win")

// mpv draws the background box with square corners on Windows and Linux. macOS keeps the option.
internal actual val supportsSubtitleBackgroundRoundness: Boolean = DesktopHostOs.current == DesktopHostOs.MACOS
internal actual val supportsPosterNavigationMotion: Boolean = false
