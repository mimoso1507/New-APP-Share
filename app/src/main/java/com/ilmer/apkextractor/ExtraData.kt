package com.ilmer.apkextractor

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.InputStream

/** Un archivo de datos extra que va dentro del ZIP. */
class ExtraFile(val zipPath: String, val size: Long, val open: () -> InputStream)

/**
 * Carpeta de datos que se agrega al ZIP bajo "datos/...".
 * Se guarda como texto ("file:..." o "tree:...") para sobrevivir a una rotación de pantalla.
 */
sealed class ExtraSource {
    abstract val label: String
    abstract fun serialize(): String
    abstract fun list(context: Context): List<ExtraFile>

    /** Lectura directa del sistema de archivos (Android 10 o anterior). */
    class Folder(val dir: File, val prefix: String) : ExtraSource() {
        override val label get() = dir.absolutePath
        override fun serialize() = "file:$prefix|${dir.absolutePath}"
        override fun list(context: Context): List<ExtraFile> {
            val out = mutableListOf<ExtraFile>()
            fun walk(f: File, rel: String) {
                val children = f.listFiles() ?: return
                for (c in children) {
                    if (c.isDirectory) walk(c, "$rel${c.name}/")
                    else if (c.canRead()) out += ExtraFile("$prefix$rel${c.name}", c.length()) { c.inputStream() }
                }
            }
            walk(dir, "")
            return out
        }
    }

    /** Carpeta elegida con el selector del sistema (Storage Access Framework). */
    class Tree(val uri: Uri) : ExtraSource() {
        private val rootId get() = DocumentsContract.getTreeDocumentId(uri)
        val prefix: String
            get() {
                val path = rootId.substringAfter(':', rootId).trim('/')
                return "datos/${path.ifEmpty { "carpeta" }}/"
            }
        override val label get() = rootId
        override fun serialize() = "tree:$uri"
        override fun list(context: Context): List<ExtraFile> {
            val cr = context.contentResolver
            val out = mutableListOf<ExtraFile>()
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
            )
            fun walk(docId: String, rel: String) {
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, docId)
                cr.query(children, cols, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0) ?: continue
                        val name = c.getString(1) ?: id.substringAfterLast('/')
                        val mime = c.getString(2)
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            walk(id, "$rel$name/")
                        } else {
                            val size = if (c.isNull(3)) 0L else c.getLong(3)
                            val docUri = DocumentsContract.buildDocumentUriUsingTree(uri, id)
                            out += ExtraFile("$prefix$rel$name", size) {
                                cr.openInputStream(docUri) ?: error("No se pudo leer $name")
                            }
                        }
                    }
                }
            }
            walk(rootId, "")
            return out
        }
    }

    companion object {
        fun deserialize(s: String): ExtraSource? = when {
            s.startsWith("file:") -> {
                val rest = s.removePrefix("file:")
                Folder(File(rest.substringAfter('|')), rest.substringBefore('|'))
            }
            s.startsWith("tree:") -> Tree(Uri.parse(s.removePrefix("tree:")))
            else -> null
        }
    }
}
