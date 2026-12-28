package tw.edu.pu.voice2melody.io

import android.content.*
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import org.json.JSONObject
import tw.edu.pu.voice2melody.audio.*
import java.io.File
import java.io.IOException
import java.util.UUID

data class Entry(val folder:File,val name:String,val time:Long,val mood:String,val settings:Settings,
                 val levels:Levels,val ext:String,val mime:String,val frames:Int){
    val original get()=File(folder,"original."+ext)
    val mixed get()=File(folder,"mix.wav")
}
class Songbook(private val context:Context) {
    private val base=File(context.filesDir,"songs").apply {mkdirs()}
    private val scratch=File(context.cacheDir,"takes").apply {mkdirs()}
    fun temp(ext:String="wav")=File(scratch,UUID.randomUUID().toString()+"."+ext)
    fun cleanup(){
        val lastDay=System.currentTimeMillis()-86400000
        listOf(scratch,File(context.cacheDir,"share")).forEach{dir->dir.listFiles()?.filter { it.lastModified()<lastDay }?.forEach{it.delete()} }
        base.listFiles()?.filter{it.name.startsWith(".pending-")&&it.lastModified()<lastDay}?.forEach{it.deleteRecursively()}
    }
    fun copyIn(uri:Uri):Triple<File,String,String>{
        val resolver=context.contentResolver
        val name=runCatching{ resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use{
            if(it.moveToFirst())it.getString(0) else null
        } }.getOrNull()?:"我的清唱"
        val mime=resolver.getType(uri)?.takeIf{it.startsWith("audio/")}?: "audio/*"
        val ext=name.substringAfterLast('.',"").lowercase().takeIf{it.matches(Regex("[a-z0-9]{2,5}"))}
            ?:MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?:"audio"
        val file=temp(ext)
        try{
            val input=resolver.openInputStream(uri)?:error("無法讀取這個檔案。")
            input.use{ source->
                file.outputStream().use { out->
                    val buffer=ByteArray(32768)
                    var total=0L
                    while(true){
                        val n=source.read(buffer)
                        if(n<0)break
                        total+=n
                        require(total<=48L*1024*1024){"請選擇 48 MB 內的清唱。"}
                        out.write(buffer,0,n)
                    }
                }
            }
            return Triple(file,mime,name.substringBeforeLast('.').take(40).ifBlank{"我的清唱"})
        }catch(e:Exception){file.delete();throw e}
    }
    fun save(song:Song,levels:Levels,title:String,mood:String) {
        val id=UUID.randomUUID().toString()
        val draft=File(base,".pending-"+id)
        check(draft.mkdir()){"無法建立歌本，請檢查儲存空間。"}
        val t=song.take
        try {
            t.original.copyTo(File(draft,"original."+t.extension))
            File(draft,"mix.wav").outputStream().buffered().use { Wav.write(it,song,levels.copy(part=Part.MIX)) }
            val o=song.settings
            val overrides=JSONObject()
            o.overrides.forEach{(k,v)->overrides.put(k.toString(),v)}
            val meta=JSONObject().put("title",title).put("date",System.currentTimeMillis()).put("mood",mood)
                .put("style",levels.style).put("voice",levels.voice).put("band",levels.band)
                .put("ext",t.extension).put("mime",t.mime).put("frames",song.frames).put("bpm",o.bpm)
                .put("tonic",o.tonic).put("mode",o.mode).put("meter",o.meter).put("pickup",o.pickup)
                .put("offset",o.offset).put("chords",overrides)
            File(draft,"meta.json").writeText(meta.toString())
            check(draft.renameTo(File(base,id))){"無法完成存檔，請確認可用空間。"}
        }finally{if(draft.exists())draft.deleteRecursively()}
    }
    fun entries():List<Entry> = base.listFiles().orEmpty().filter{it.isDirectory&&!it.name.startsWith(".")}.mapNotNull{file->
        runCatching {
            val m=JSONObject(File(file,"meta.json").readText())
            val ch=m.getJSONObject("chords")
            val o=Settings(m.getInt("bpm"),m.getInt("tonic"),m.getString("mode"),m.getInt("meter"),m.getDouble("pickup"),
                m.getDouble("offset"),ch.keys().asSequence().associate{it.toInt() to ch.getInt(it)})
            val l=Levels(m.getString("style"),m.getInt("voice"),m.getInt("band"))
            Entry(file,m.getString("title"),m.getLong("date"),m.getString("mood"),o,l,m.getString("ext"),m.getString("mime"),m.getInt("frames"))
        }.getOrNull()
    }.sortedByDescending{it.time}
    fun share(entry:Entry):Intent{
        val dir=File(context.cacheDir,"share").apply{mkdirs()}
        val f=entry.mixed.copyTo(File(dir,UUID.randomUUID().toString()+".wav"))
        val uri=Uri.Builder().scheme("content").authority(context.packageName+".audio").appendPath(f.name).build()
        val send=Intent(Intent.ACTION_SEND).apply {
            type="audio/wav"
            putExtra(Intent.EXTRA_STREAM,uri)
            putExtra(Intent.EXTRA_TITLE,entry.name)
            clipData=ClipData.newUri(context.contentResolver,entry.name,uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send,"分享合奏版")
    }
}

/** 接收者只可讀取本次選擇分享的合奏快取，無法透過此介面存取歌本或原聲。 */
class ShareProvider:ContentProvider(){
    override fun onCreate()=true
    private fun audio(uri:Uri):File {
        val key=uri.pathSegments.singleOrNull()?:throw java.io.FileNotFoundException()
        if(!key.matches(Regex("[0-9a-f-]{36}[.]wav")))throw java.io.FileNotFoundException()
        return File(requireNotNull(context).cacheDir,"share/"+key).also { if(!it.isFile)throw java.io.FileNotFoundException() }
    }
    override fun getType(uri:Uri)="audio/wav"
    override fun openFile(uri:Uri,mode:String):ParcelFileDescriptor {
        if(mode!="r")throw java.io.FileNotFoundException()
        return ParcelFileDescriptor.open(audio(uri),ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun query(uri:Uri,projection:Array<out String>?,selection:String?,selectionArgs:Array<out String>?,sortOrder:String?):Cursor {
        val f=audio(uri)
        val names=(projection?.toList()?:listOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE)).toTypedArray()
        return MatrixCursor(names).apply{addRow(names.map{when(it){
            OpenableColumns.DISPLAY_NAME->"心聲成曲.wav"
            OpenableColumns.SIZE->f.length()
            else->null
        }})}
    }
    override fun delete(uri:Uri,selection:String?,selectionArgs:Array<out String>?)=0
    override fun insert(uri:Uri,values:ContentValues?):Uri?=null
    override fun update(uri:Uri,values:ContentValues?,selection:String?,selectionArgs:Array<out String>?)=0
}
