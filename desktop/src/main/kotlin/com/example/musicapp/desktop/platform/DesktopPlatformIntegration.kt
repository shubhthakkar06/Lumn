package com.example.musicapp.desktop.platform

import com.example.musicapp.desktop.data.DesktopPreferences
import java.awt.Color
import java.awt.Graphics2D
import java.awt.Image
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.datatransfer.DataFlavor
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetDropEvent
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.JFileChooser
import javax.swing.SwingUtilities

/**
 * Cross-platform macOS & Windows desktop integrations:
 * - System Tray / Menu bar controls with launcher icon artwork
 * - Native desktop notifications (macOS Notification Center via osascript, Windows Toast / Tray balloon)
 * - Global Window drag-and-drop file receiver (`.mp3`/`.m4a`/`.flac`/`.wav`/`.ogg`/`.csv`/`.json`)
 * - Native folder chooser for custom downloads directory
 */
object DesktopPlatformIntegration {
    private var trayIcon: TrayIcon? = null

    fun setupTray(
        onPlayPause: () -> Unit,
        onNext: () -> Unit,
        onPrev: () -> Unit,
        onShowWindow: () -> Unit,
        onQuit: () -> Unit
    ) {
        if (!SystemTray.isSupported()) return
        runCatching {
            val systemTray = SystemTray.getSystemTray()
            trayIcon?.let { runCatching { systemTray.remove(it) } }
            val popup = PopupMenu()
            val nowPlayingItem = MenuItem("Rivara Music").apply { isEnabled = false }
            val playPauseItem = MenuItem("Play / Pause").apply { addActionListener { onPlayPause() } }
            val nextItem = MenuItem("Next Track").apply { addActionListener { onNext() } }
            val prevItem = MenuItem("Previous Track").apply { addActionListener { onPrev() } }
            val showItem = MenuItem("Show Rivara").apply { addActionListener { onShowWindow() } }
            val quitItem = MenuItem("Quit").apply { addActionListener { onQuit() } }

            popup.add(nowPlayingItem)
            popup.addSeparator()
            popup.add(playPauseItem)
            popup.add(nextItem)
            popup.add(prevItem)
            popup.addSeparator()
            popup.add(showItem)
            popup.add(quitItem)

            val image = loadTrayImage()
            trayIcon = TrayIcon(image, "Rivara Music", popup).apply {
                isImageAutoSize = true
                addActionListener { onShowWindow() }
            }
            systemTray.add(trayIcon)
        }
    }

    fun updateNowPlaying(title: String, artist: String, isPlaying: Boolean) {
        trayIcon?.apply {
            toolTip = "Rivara: $title - $artist"
            runCatching {
                popupMenu?.getItem(0)?.label = "$title • $artist"
                popupMenu?.getItem(2)?.label = if (isPlaying) "Pause" else "Play"
            }
        }
    }

    fun notifyTrackChanged(title: String, artist: String) {
        if (!DesktopPreferences.config.value.showNotifications) return
        Thread {
            runCatching {
                when {
                    DesktopPreferences.isMac -> {
                        val safeTitle = title.replace("\"", "'")
                        val safeArtist = artist.replace("\"", "'")
                        ProcessBuilder(
                            "osascript",
                            "-e",
                            "display notification \"$safeArtist\" with title \"$safeTitle\" subtitle \"Rivara Music\""
                        ).start()
                    }
                    else -> {
                        trayIcon?.displayMessage(title, artist, TrayIcon.MessageType.INFO)
                    }
                }
            }
        }.apply { isDaemon = true }.start()
    }

    fun installDropTarget(window: java.awt.Window, onFilesDropped: (List<File>) -> Unit) {
        runCatching {
            window.dropTarget = DropTarget(window, DnDConstants.ACTION_COPY, object : java.awt.dnd.DropTargetAdapter() {
                override fun drop(dtde: DropTargetDropEvent) {
                    runCatching {
                        dtde.acceptDrop(DnDConstants.ACTION_COPY)
                        val transferable = dtde.transferable
                        if (transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                            @Suppress("UNCHECKED_CAST")
                            val files = transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<File>
                            if (!files.isNullOrEmpty()) onFilesDropped(files)
                        }
                        dtde.dropComplete(true)
                    }
                }
            }, true)
        }
    }

    fun chooseDownloadsFolder(initialDir: File, onSelected: (String) -> Unit) {
        SwingUtilities.invokeLater {
            val chooser = JFileChooser(initialDir).apply {
                dialogTitle = "Select Rivara Downloads Folder"
                fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                isAcceptAllFileFilterUsed = false
            }
            if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                chooser.selectedFile?.absolutePath?.let(onSelected)
            }
        }
    }

    private fun loadTrayImage(): Image {
        val stream = Thread.currentThread().contextClassLoader.getResourceAsStream("assets/rivara_launcher_icon.png")
            ?: object {}.javaClass.getResourceAsStream("/assets/rivara_launcher_icon.png")
        if (stream != null) {
            runCatching { ImageIO.read(stream) }.getOrNull()?.let { return it }
        }
        val size = 22
        val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val g: Graphics2D = image.createGraphics()
        g.color = Color(0x00, 0xF5, 0x9B)
        g.fillOval(3, 3, size - 6, size - 6)
        g.dispose()
        return image
    }
}
