package io.pocketusb.app

import android.content.Context
import android.database.MatrixCursor
import android.os.*
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document as D
import android.provider.DocumentsContract.Root as R
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import java.io.*

class DriveDocuments : DocumentsProvider() {
    companion object {
        private const val AUTH = "io.pocketusb.app.drives"
        fun refresh(context: Context) = context.contentResolver.notifyChange(DocumentsContract.buildRootsUri(AUTH), null)
    }
    private val ctx get() = requireNotNull(context)
    private val library get() = File(Environment.getExternalStorageDirectory(), "PocketUSB")
    private val columns = arrayOf(D.COLUMN_DOCUMENT_ID,D.COLUMN_DISPLAY_NAME,D.COLUMN_MIME_TYPE,D.COLUMN_SIZE,D.COLUMN_FLAGS)
    override fun onCreate(): Boolean {
        RootEngine.engine = File(ctx.applicationInfo.nativeLibraryDir,"libpocketusb.so")
        return true
    }
    private fun valid(name: String) = name.isNotBlank() && name != "." && name != ".." &&
        name.none { it.isISOControl() || it in "/\\:*?\"<>|" }
    private fun resolve(id: String): Pair<File,String> {
        val name = id.substringBefore('/')
        val file = File(library,name)
        if (!valid(name) || name.startsWith('.') || !name.endsWith(".img",true) ||
            file.canonicalFile != file.absoluteFile || !file.isFile || ImageBridge.isRaw(ctx, file)) throw FileNotFoundException(id)
        val path = id.removePrefix(name)
        if (!path.startsWith('/') || (path != "/" && !path.drop(1).split('/').all(::valid))) throw FileNotFoundException(id)
        return file to path
    }
    override fun queryRoots(projection: Array<out String>?) = MatrixCursor(projection ?: arrayOf(R.COLUMN_ROOT_ID,R.COLUMN_DOCUMENT_ID,R.COLUMN_TITLE,R.COLUMN_FLAGS,R.COLUMN_ICON)).apply {
        library.listFiles()?.filter { it.isFile && !it.isHidden && valid(it.name) && it.extension.equals("img",true) &&
            it.canonicalFile == it.absoluteFile && !ImageBridge.isRaw(ctx, it) }?.forEach { file ->
            addRow(columnNames.map { when(it) {
                R.COLUMN_ROOT_ID -> file.name
                R.COLUMN_DOCUMENT_ID -> file.name + "/"
                R.COLUMN_TITLE -> file.nameWithoutExtension
                R.COLUMN_FLAGS -> R.FLAG_SUPPORTS_CREATE or R.FLAG_LOCAL_ONLY or R.FLAG_SUPPORTS_IS_CHILD
                R.COLUMN_ICON -> io.pocketusb.app.R.drawable.pu_drive
                else -> null
            } })
        }
        setNotificationUri(ctx.contentResolver,DocumentsContract.buildRootsUri(AUTH))
    }
    private fun MatrixCursor.row(id: String, e: ImageBridge.Entry) {
        addRow(columnNames.map { when(it) {
            D.COLUMN_DOCUMENT_ID -> id
            D.COLUMN_DISPLAY_NAME -> e.name
            D.COLUMN_SIZE -> if(e.directory) null else e.size
            D.COLUMN_MIME_TYPE -> if(e.directory) D.MIME_TYPE_DIR else MimeTypeMap.getSingleton().getMimeTypeFromExtension(e.name.substringAfterLast('.',"").lowercase()) ?: "application/octet-stream"
            D.COLUMN_FLAGS -> (if(e.directory) D.FLAG_DIR_SUPPORTS_CREATE else D.FLAG_SUPPORTS_WRITE) or (if(id.endsWith('/')) 0 else D.FLAG_SUPPORTS_DELETE)
            else -> null
        } })
    }
    private fun entry(file: File,path: String): ImageBridge.Entry =
        if(path == "/") ImageBridge.Entry(file.nameWithoutExtension,true,0) else ImageBridge.list(file,path.substringBeforeLast('/').ifEmpty { "/" }).entries.firstOrNull { it.name == path.substringAfterLast('/') } ?: throw FileNotFoundException(path)
    override fun queryDocument(documentId: String,projection: Array<out String>?) = MatrixCursor(projection ?: columns).apply {
        val (file,path) = resolve(documentId)
        row(documentId,entry(file,path))
    }
    override fun queryChildDocuments(parentDocumentId: String,projection: Array<out String>?,sortOrder: String?) = MatrixCursor(projection ?: columns).apply {
        val (file,path) = resolve(parentDocumentId)
        ImageBridge.list(file,path).entries.forEach { row(parentDocumentId.trimEnd('/')+"/"+it.name,it) }
        setNotificationUri(ctx.contentResolver,DocumentsContract.buildChildDocumentsUri(AUTH,parentDocumentId))
    }
    override fun isChildDocument(parentDocumentId: String,documentId: String) =
        documentId != parentDocumentId && runCatching { resolve(documentId); resolve(parentDocumentId); documentId.startsWith(parentDocumentId.trimEnd('/')+"/") }.getOrDefault(false)
    private fun changed(parent: String) = ctx.contentResolver.notifyChange(DocumentsContract.buildChildDocumentsUri(AUTH,parent),null)
    override fun createDocument(parentDocumentId: String,mimeType: String,displayName: String): String {
        require(valid(displayName))
        val id = parentDocumentId.trimEnd('/')+"/"+displayName
        val (file,path) = resolve(id)
        if(mimeType == D.MIME_TYPE_DIR) ImageBridge.newFolder(file,path) else {
            val empty = File.createTempFile("new-doc-",null,ctx.cacheDir)
            try { ImageBridge.putFile(ctx,file,path,empty,false) } finally { empty.delete() }
        }
        changed(parentDocumentId)
        return id
    }
    override fun deleteDocument(documentId: String) {
        val (file,path) = resolve(documentId)
        require(path != "/")
        ImageBridge.remove(file,path)
        changed(file.name+path.substringBeforeLast('/').ifEmpty { "/" })
    }
    override fun openDocument(documentId: String,mode: String,signal: CancellationSignal?): ParcelFileDescriptor {
        signal?.throwIfCanceled()
        val (file,path) = resolve(documentId)
        val item = entry(file,path)
        require(!item.directory)
        val flags = ParcelFileDescriptor.parseMode(mode)
        val writable = mode.contains('w')
        val tmp = File.createTempFile("drive-doc-",null,ctx.cacheDir)
        try {
            if(flags and ParcelFileDescriptor.MODE_TRUNCATE == 0)
                tmp.outputStream().use { ImageBridge.export(file,path,it,item.size) { _,_ -> signal?.throwIfCanceled() } }
            if(!writable) return ParcelFileDescriptor.open(tmp,flags).also { tmp.delete() }
            return ParcelFileDescriptor.open(tmp,flags,worker) { error ->
                if(error != null) tmp.delete() else try {
                    ImageBridge.putFile(ctx,file,path,tmp,true)
                    tmp.delete()
                    changed(file.name+path.substringBeforeLast('/').ifEmpty { "/" })
                } catch(e: Exception) {
                    android.util.Log.e("PocketUSB","Save failed. Recovery copy: "+tmp.name,e)
                    Handler(Looper.getMainLooper()).post { android.widget.Toast.makeText(ctx,"PocketUSB: "+e.message,android.widget.Toast.LENGTH_LONG).show() }
                }
            }
        } catch(e: Exception) { tmp.delete(); throw e }
    }
    private val worker by lazy { Handler(HandlerThread("PocketUSB documents").apply { start() }.looper) }
}
