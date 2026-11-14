package com.cicerocole.xgrab.nativeapp

import android.content.Context
import android.os.Environment
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object SelectionZip {
    fun export(context: Context, items: List<NativeMedia>): File {
        val root = File(Environment.getExternalStorageDirectory(), "Download/xgrab")
        root.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val zip = File(root, "xgrab-selection-" + stamp + ".zip")
        val used = HashSet<String>()
        ZipOutputStream(FileOutputStream(zip)).use { zos ->
            for (item in items) {
                for (path in item.gallery.ifEmpty { listOf(item.path) }) {
                val file = File(path)
                if (!file.isFile) continue
                var name = file.name
                var n = 1
                while (!used.add(name)) {
                    val dot = file.name.lastIndexOf('.')
                    name = if (dot > 0) file.name.substring(0, dot) + "_" + n + file.name.substring(dot) else file.name + "_" + n
                    n++
                }
                zos.putNextEntry(ZipEntry(name))
                file.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
                }
            }
        }
        return zip
    }
}
