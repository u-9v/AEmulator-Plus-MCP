/* Added for AEmulator Plus, 2026-12-19: Ubuntu Touch (Halium) firmware. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import app.aemu.importer.ChannelSource
import app.aemu.importer.Ext4Reader
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardOpenOption

/**
 * Unpacks the Android container's image (var/lib/lxc/android/system.img of the rootfs: an ext4 of the Halium Android system, 158 MB for the
 * Fairphone 2) with the importer's own ext4 reader. libhybris loads Android's bionic libraries, libhardware and the HAL modules from it.
 */
object UbuntuTouchContainer {
    /** Unpacks [image] into [dest]. Symlinks are kept as they are (the container's are relative or point inside /system, where they stay). */
    fun extract(image: File, dest: File, cancelled: () -> Boolean = { false }) {
        dest.mkdirs()
        FileChannel.open(image.toPath(), StandardOpenOption.READ).use { ch ->
            val fs = Ext4Reader(ChannelSource(ch)) { if (cancelled()) throw java.io.IOException("cancelled") }
            val files = ArrayList<Pair<File, Ext4Reader.Node>>()
            fs.walk { path, node ->
                val f = File(dest, path)
                when {
                    node.isDir -> f.mkdirs()
                    node.isLink -> {
                        f.parentFile?.mkdirs()
                        Files.deleteIfExists(f.toPath())
                        Files.createSymbolicLink(f.toPath(), Paths.get(fs.linkTarget(node)))
                    }
                    node.isFile -> files.add(f to node)
                }
            }
            for ((f, node) in files) {
                f.parentFile?.mkdirs()
                f.outputStream().buffered(1 shl 20).use { fs.copy(node, it) }
                if (node.perm and 0b001_001_001 != 0) f.setExecutable(true, false)
            }
        }
    }
}
