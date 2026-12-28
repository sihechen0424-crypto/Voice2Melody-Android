package tw.edu.pu.voice2melody

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.graphics.*
import android.media.*
import android.net.Uri
import android.os.*
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.*
import android.widget.*
import tw.edu.pu.voice2melody.audio.*
import tw.edu.pu.voice2melody.io.*
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import kotlin.math.*

enum class Screen { START, RECORD, MIX, ADVANCED, TUNE, BOOK, WAIT }
const val MIC_PERMISSION=301
const val PICK_AUDIO=302
const val CREATE_AUDIO=303
fun time(sec:Double):String {
    val t=sec.coerceAtLeast(0.0).toInt()
    return "%02d:%02d".format(Locale.US,t/60,t%60)
}
fun dateTitle()=SimpleDateFormat("M 月 d 日 HH:mm",Locale.TAIWAN).format(Date())

class MainActivity:Ui(){
    val ui=Handler(Looper.getMainLooper())
    private val work=Executors.newSingleThreadExecutor()
    lateinit var shelf:Songbook
    var screen=Screen.START
    var song:Song?=null
    var title=""
    var mood="😊"
    var levels=Levels()
        set(value){field=value;player.levels=value}
    var count=false
    var guide=96
    var guideMeter=4
    private var voicePrompt=false
    private var speech:TextToSpeech?=null
    private var speechOK=false
    private var capture:Capture?=null
    private var cue:ToneGenerator?=null
    private var token=0
    private var active=false
    private var backup:File?=null
    private var backupMime="audio/wav"
    private var waitingText:TextView?=null
    private var errorText=""
    private var lastLevelTime=0L
    private var sidePlayer:MediaPlayer?=null
    private var detailButton:Button?=null
    private val audioManager by lazy {getSystemService(AudioManager::class.java)}
    private val focus by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setOnAudioFocusChangeListener({change->
                if(change<0 && !isDestroyed){
                    if(screen==Screen.RECORD){
                        if(capture==null){
                            errorText="音訊受到其他程式中斷，請稍後再錄。"
                            cancelRecording()
                        }else{
                            // 已唱的部分照常交給配樂流程，避免其他 App 的聲音被錄入。
                            capture?.finish()
                            toast("錄音因其他音訊中斷，正在整理已錄的部分。")
                        }
                    }else pauseAll()
                }
            },ui).build()
    }
    val player:Transport=Transport { error->ui.post{
        if(!isDestroyed&&!playerRunning()&&hasPlayer()){updatePlayer();dropFocus();if(error!=null)toast(error)}
    }}
    private fun playerRunning()=player.playing
    private var clock:TextView?=null
    private var hint:TextView?=null
    private var wave:Wave?=null
    private var playBtn:Button?=null
    private var guideBtn:CheckBox?=null
    private val cards=mutableListOf<LinearLayout>()
    private val modeButtons=mutableListOf<Button>()
    private val indicators=mutableListOf<TextView>()
    private var savedLevels:Levels?=null
    private var saveButton:Button?=null
    private var advancedFrom=Screen.START
    private var bookFrom=Screen.START
    private fun hasPlayer()=screen==Screen.MIX || (screen==Screen.ADVANCED&&advancedFrom==Screen.MIX)
    private var export:Pair<Screen,(OutputStream)->Unit>?=null
    private var waitingForMic=false
    private val tick=object:Runnable{
        override fun run(){if(active&&hasPlayer()){updatePlayer();if(player.playing)ui.postDelayed(this,50)}}
    }

    override fun onCreate(state:Bundle?){
        super.onCreate(state)
        initUi()
        getSharedPreferences("guidance",MODE_PRIVATE).let{prefs->
            count=prefs.getBoolean("count",false)
            guide=prefs.getInt("guide",96).coerceIn(45,190)
            guideMeter=prefs.getInt("meter",4).coerceIn(3,4)
            voicePrompt=prefs.getBoolean("voicePrompt",false)
        }
        shelf=Songbook(this)
        work.execute{runCatching{shelf.cleanup()}}
        if(Build.VERSION.SDK_INT>=33)onBackInvokedDispatcher.registerOnBackInvokedCallback(0){back()}
        home()
        // 只使用已安裝在裝置上的繁中語音，不傳送歌聲。
        speech=runCatching {TextToSpeech(this){code->ui.post{
            if(code==TextToSpeech.SUCCESS&&!isDestroyed)runCatching{
                val v=speech?.voices?.firstOrNull{ it.locale.language=="zh"&&it.locale.country=="TW"&&!it.isNetworkConnectionRequired }
                if(v!=null){speech?.voice=v;speechOK=true;guideBtn?.visibility=View.VISIBLE}
            }
        }}}.getOrNull()
    }
    override fun onStart(){super.onStart();active=true}
    override fun onStop(){
        active=false
        if(screen==Screen.RECORD)cancelRecording()
        pauseAll()
        super.onStop()
    }
    override fun onDestroy(){
        ++token
        capture?.finish(true);cue?.release();speech?.shutdown()
        player.close();sidePlayer?.release();work.shutdownNow()
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
    @Deprecated("Android 12 and older")
    override fun onBackPressed(){back()}
    private fun back(){
        when(screen){
            Screen.WAIT->toast("正在處理，請稍候。")
            Screen.RECORD->confirm("取消這次錄音？","取消錄音"){cancelRecording()}
            Screen.BOOK->returnFromBook()
            Screen.ADVANCED->finishAdvanced()
            Screen.TUNE->advanced()
            Screen.MIX->{pauseAll();home()}
            Screen.START->if(song!=null&&savedLevels!=levels)confirm("要離開心聲成曲嗎？未存入歌本的錄音將不會保留。","離開"){finish()}else finish()
        }
    }
    fun confirm(message:String,ok:String,action:()->Unit){
        AlertDialog.Builder(this).setMessage(message).setNegativeButton("返回",null).setPositiveButton(ok){_,_->action()}.show()
    }
    fun returnToSong(){pauseAll();if(song==null)home()else studio()}
    fun begin(s:Screen){
        screen=s
        ui.removeCallbacks(tick)
        cards.clear();indicators.clear();modeButtons.clear()
        saveButton=null;playBtn=null;clock=null;wave=null;hint=null;guideBtn=null;waitingText=null
        pageStart()
    }
    fun focusAudio():Boolean{
        if(!active)return false
        if(audioManager.requestAudioFocus(focus)==AudioManager.AUDIOFOCUS_REQUEST_GRANTED)return true
        toast("現在無法使用音訊，請先結束其他通話或播放。")
        return false
    }
    private fun dropFocus(){runCatching{audioManager.abandonAudioFocusRequest(focus)}}
    fun pauseAll(){
        player.pause()
        sidePlayer?.release();sidePlayer=null
        detailButton?.text=detailButton?.tag?.toString()?:"播放";detailButton=null
        dropFocus()
        updatePlayer()
    }
    private fun togglePlay(){
        if(player.playing){pauseAll();return}
        val s=song?:return
        if(focusAudio()){player.start(s);ui.removeCallbacks(tick);ui.post(tick)}
    }
    fun preview(f:File,btn:Button){
        val same=btn==detailButton
        pauseAll()
        if(same||!focusAudio())return
        btn.tag=btn.text.toString();detailButton=btn
        try{
            val p=MediaPlayer();sidePlayer=p
            p.setDataSource(f.absolutePath)
            p.setOnPreparedListener{if(it==sidePlayer){it.start();btn.text="停止"}}
            p.setOnErrorListener{_,_,_->pauseAll();toast("這個格式無法直接播放，請試試重新配樂。");true}
            p.setOnCompletionListener{pauseAll()}
            p.prepareAsync()
            btn.text="讀取中"
        }catch(_:Exception){pauseAll();toast("無法播放這個檔案。")}
    }
    private fun updatePlayer(){
        if(!hasPlayer())return
        val s=song?:return
        val t=player.position.toDouble()/RATE
        val label=if(player.playing)"暫停" else "播放"
        if(playBtn?.text?.toString()!=label)playBtn?.text=label
        clock?.text=time(t)+" / "+time(ceil(s.seconds))
        wave?.apply{ratio=t.toFloat()/s.seconds.toFloat();invalidate()}
        val now=if(screen==Screen.ADVANCED){
            val b=s.plan.bars.firstOrNull{t>=it.start&&t<it.start+it.dur}
            if(b==null)"點波形可跳到指定位置" else "和弦  "+b.chord.name+"   ·   "+styleLabels[levels.style]
        }else styleLabels[levels.style]
        if(hint?.text?.toString()!=now)hint?.text=now
    }
    private fun console(heading:String,sub:String,duration:Double=60.0):LinearLayout{
        val box=column().apply{background=shape(navy,24);pad(if(compact)15 else 18,18)}
        val h=row()
        h.cell(text(heading,if(compact)20 else 22,white,true).apply{single()})
        val timer=text("00:00 / "+time(ceil(duration)),if(compact)13 else 15,fog,true).apply{
            typeface=Typeface.MONOSPACE
            importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        h.put(timer,W,left=4);clock=timer;box.put(h)
        hint=text(sub,if(screen==Screen.RECORD)18 else 16,fog).also{box.put(it,top=6)}
        val graph=Wave(this);wave=graph
        box.put(graph,F,when(screen){Screen.ADVANCED->54;Screen.RECORD->128;else->if(compact)62 else 86},top=8)
        return box
    }
    private fun mainAction(label:String,action:()->Unit)=button(label,coral,ink,22,action=action).apply{
        minimumHeight=px(66);pad(10,13)
    }
    private fun advancedLink(){
        val r=row().apply{gravity=Gravity.CENTER}
        val link=button("進階設定",paper,soft,16){advanced()}.apply{
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_controls,0,0,0)
            compoundDrawablePadding=px(7);pad(15,8)
        }
        r.put(link,W)
        page.put(r,top=if(compact)12 else 18)
    }
    private fun libraryLink()=button("我的歌本",sp=16){openBook()}.apply{pad(13,8)}
    fun home(){
        begin(Screen.START)
        header(libraryLink())
        val box=column().apply{background=shape(navy,26);pad(if(compact)16 else 20,21)}
        box.put(MicArt(this),F,if(compact)157 else if(wide)220 else 196)
        box.put(text("今天想唱什麼？",if(compact)25 else 29,white,true,true),top=9)
        box.put(text(if(count)"聽完提示音，再開始唱。" else "唱一小段，就有音樂陪你。",17,fog,center=true),top=9)
        box.put(mainAction("開始唱歌"){requestMic()},top=23)
        page.put(box,top=if(compact)2 else 10)
        if(errorText.isNotEmpty()){
            page.put(text(errorText,16,red,true).apply{accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE},top=14)
            backup?.let{f->page.put(button("保留這次的錄音"){saveAs("我的清唱."+f.extension,backupMime){f.inputStream().use{src->src.copyTo(it)}}},top=5)}
        }
        if(song!=null)page.put(button("回到剛才的歌",navy,white,18){studio()}.apply{minimumHeight=px(54)},top=13)
        page.put(button("試聽範例",white,ink,19){demo()}.apply{minimumHeight=px(58)},top=14)
        advancedLink()
    }
    private fun playerPanel(s:Song,detailed:Boolean){
        val box=console(if(detailed)title else "聽聽這首歌",styleLabels[levels.style].orEmpty(),s.seconds)
        wave?.apply{
            peaks=s.peaks;contentDescription="播放進度";isFocusable=true;isClickable=true
            jump={v->player.seek(s,((s.frames-1)*v).roundToInt());updatePlayer()}
        }
        if(!detailed){
            playBtn=mainAction("播放"){togglePlay()}
            box.put(playBtn!!,top=13)
        }else{
            val segment=row().apply{pad(4);background=shape(0xff0b1b2e.toInt(),14)}
            listOf("清唱","合奏","伴奏").forEachIndexed{i,str->
                val btn=button(str,dusk,white,16){levels=levels.copy(part=Part.values()[i]);markSelection()}
                modeButtons.add(btn);segment.cell(btn,3)
            }
            box.put(segment,top=9)
            val control=row()
            control.cell(button("回開頭",dusk,white,15){player.seek(s,0);updatePlayer()})
            playBtn=button("播放",coral,ink,18){togglePlay()}
            control.cell(playBtn!!,weight=1.24f)
            val loopBtn=button(if(player.loop)"循環開" else "循環關",dusk,white,15){}
            loopBtn.setOnClickListener{
                player.loop=!player.loop;loopBtn.text=if(player.loop)"循環開" else "循環關"
                loopBtn.setTextColor(if(player.loop)coral else white)
            }
            loopBtn.setTextColor(if(player.loop)coral else white)
            control.cell(loopBtn)
            box.put(control,top=10)
            markSelection()
        }
        page.put(box,top=4);updatePlayer()
    }
    private fun simpleMix(){
        // 試聽單獨聲部與循環只在設定頁生效，回到簡易頁要聽得到歌聲和伴奏。
        player.loop=false
        if(levels.voice==0||levels.band==0)toast("已恢復合奏音量，讓歌聲和伴奏都聽得到。")
        levels=levels.copy(part=Part.MIX,voice=if(levels.voice==0)100 else levels.voice,band=if(levels.band==0)82 else levels.band)
    }
    fun studio(){
        val s=song?:return home()
        simpleMix()
        begin(Screen.MIX)
        header(libraryLink())
        playerPanel(s,false)
        styleSection()
        val actions=row()
        actions.cell(button("再唱一次",white,ink,18){
            pauseAll();home();requestMic()
        }.apply{minimumHeight=px(58)})
        saveButton=button("存進歌本",red,white,18){saveNow(title,mood)}.apply{minimumHeight=px(58)}
        actions.cell(saveButton!!,10)
        page.put(actions,top=21)
        showSaved()
        advancedLink()
    }
    private fun showSaved(){
        val saved=savedLevels==levels
        saveButton?.apply{
            text=if(saved)"已存進歌本" else "存進歌本"
            isEnabled=!saved
            background=if(saved)shape(0xffd4ede6.toInt(),14) else touch(red,14)
            setTextColor(if(saved)ink else white)
            accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
    }
    private fun styleSection(){
        page.put(text("換個伴奏",21,ink,true),top=20)
        val r=row()
        styleLabels.entries.forEachIndexed{i,(key,label)->
            val card=column().apply{
                pad(1,6);gravity=Gravity.CENTER;contentDescription=label;isFocusable=true
                importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_YES
                setOnClickListener{
                    levels=levels.copy(style=key,part=Part.MIX)
                    markSelection();showSaved();updatePlayer()
                }
            }
            val art=FrameLayout(this).apply{importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS}
            val img=ImageView(this).apply{
                setImageResource(intArrayOf(R.drawable.piano,R.drawable.guitar,R.drawable.band)[i])
                scaleType=ImageView.ScaleType.FIT_CENTER;pad(5,1)
            }
            art.addView(img,FrameLayout.LayoutParams(F,F))
            val badge=text("✓",13,white,true,true).apply{background=shape(ink,20)}
            art.addView(badge,FrameLayout.LayoutParams(px(20),px(20),Gravity.TOP or Gravity.END).apply{marginEnd=px(4)})
            indicators.add(badge)
            card.put(art,F,if(wide)105 else if(compact)60 else 81)
            card.put(text(label,if(compact)15 else 17,ink,true,true).apply{
                minimumHeight=px(32);importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            cards.add(card);r.cell(card,if(compact)6 else 9)
        }
        page.put(r,top=11);markSelection()
    }
    private fun markSelection(){
        val i=styleLabels.keys.indexOf(levels.style)
        val bg=intArrayOf(0xfffce2d8.toInt(),0xfff9eac5.toInt(),0xffd4ede6.toInt())
        cards.forEachIndexed{k,v->
            v.isSelected=i==k;v.background=touch(bg[k],17,if(i==k)3 else 0,ink)
            indicators[k].visibility=if(i==k)View.VISIBLE else View.INVISIBLE
        }
        modeButtons.forEachIndexed{k,b->b.mark(k==levels.part.ordinal)}
    }
    fun rememberGuide(){
        getSharedPreferences("guidance",MODE_PRIVATE).edit()
            .putBoolean("count",count).putInt("guide",guide).putInt("meter",guideMeter)
            .putBoolean("voicePrompt",voicePrompt).apply()
    }
    private fun heading(label:String){page.put(text(label,19,ink,true),top=18)}
    private fun finishAdvanced(){
        pauseAll();simpleMix()
        if(advancedFrom==Screen.MIX&&song!=null)studio() else home()
    }
    fun advanced(){
        if(screen==Screen.START||screen==Screen.MIX)advancedFrom=screen
        pauseAll();begin(Screen.ADVANCED)
        subHeader("進階設定"){finishAdvanced()}
        val s=song.takeIf{advancedFrom==Screen.MIX}
        if(s==null){
            page.put(text("可由陪伴者協助設定。按「返回」就能開始唱歌。",16,soft))
            heading("使用現有的錄音")
            page.put(button("匯入錄音",navy,white,18){pick()}.apply{minimumHeight=px(55)},top=9)
            page.put(text("選擇 60 秒內的清唱，例如 M4A、MP3 或 WAV。",14,soft),top=7)
            heading("錄音前的提示")
            val opts=column().apply{pad(12,8);background=shape(white,18,1)}
            val metronome=CheckBox(this).apply{
                text="錄音預備拍";textSize=17f;isChecked=count;setTextColor(ink);minimumHeight=px(52)
            }
            val speed=button("$guideMeter/4  ·  $guide BPM",paper,red,17){metronomeDialog()}
            val guideHint=text("點上方按鈕選三拍或四拍、調速度。等提示音結束再唱。",15,soft).apply{pad(4,6)}
            speed.visibility=if(count)View.VISIBLE else View.GONE;guideHint.visibility=speed.visibility
            metronome.setOnCheckedChangeListener{_,on->
                count=on;rememberGuide()
                speed.visibility=if(on)View.VISIBLE else View.GONE
                guideHint.visibility=speed.visibility
            }
            opts.put(metronome);opts.put(speed);opts.put(guideHint)
            guideBtn=CheckBox(this).apply{
                text="錄音前語音提示";textSize=17f;minimumHeight=px(52);setTextColor(ink)
                isChecked=voicePrompt;visibility=if(speechOK)View.VISIBLE else View.GONE
                setOnCheckedChangeListener{_,on->voicePrompt=on;rememberGuide()}
            }
            opts.put(guideBtn!!);page.put(opts,top=10)
            page.put(text("錄音提示會保留到下次開啟。錄完後，可在作品的進階設定調整拍號與和弦。",15,soft),top=10)
        }else{
            playerPanel(s,true)
            val o=s.settings
            val line=row()
            line.cell(text(o.key.name+"  ·  "+o.bpm+" BPM  ·  "+o.meter+"/4",15,ink,true))
            line.put(button("調整配樂",white,red,16){tune()},W,left=6)
            page.put(line,top=12)
            page.put(text("調整速度、拍號、弱起、調性或每小節的和弦。",14,soft),top=6)
            if(s.take.analysis.confidence<.35&&o==Settings.from(s.take.analysis))page.put(text("拍點不明顯，可以到「調整配樂」跟著點拍。",14,red),top=4)
        }
        val line=row()
        line.cell(text("合奏音量",19,ink,true))
        line.put(button("恢復預設",paper,red,15){
            levels=levels.copy(voice=100,band=82);advanced()
        },W)
        page.put(line,top=13)
        page.put(slider("人聲",levels.voice){levels=levels.copy(voice=it)})
        page.put(slider("伴奏",levels.band){levels=levels.copy(band=it)})
        page.put(text("音量調整本次有效。回到作品時會恢復合奏，靜音的聲部會回到預設音量。",14,soft),top=5)
        if(s!=null){
            heading("保留作品")
            val options=row()
            options.cell(button("下載音檔"){exportMenu()})
            options.cell(button("命名並儲存",red,white){saveDialog()})
            page.put(options,top=8)
        }
        page.put(button(if(s!=null)"回到作品" else "回到首頁",navy,white,17){finishAdvanced()},top=17)
    }

    fun <T> task(message:String,body:()->T,done:(T)->Unit) {
        pauseAll()
        begin(Screen.WAIT)
        page.put(Space(this),F,84)
        page.put(ProgressBar(this),F,54)
        waitingText=text(message,20,ink,true,true).also{page.put(it,top=20)}
        page.put(text("只在這台裝置上處理",15,soft,center=true),top=9)
        work.execute {
            try {
                val answer=body()
                ui.post { if(!isDestroyed&&!isFinishing)done(answer) }
            }catch(e:Throwable){
                val reason=when(e){
                    is IllegalArgumentException,is IllegalStateException->e.message?:"請換一段錄音再試。"
                    is OutOfMemoryError->"可用記憶體不足，請改用較短的清唱。"
                    is java.io.IOException->"無法讀寫檔案，請確認可用空間或換個儲存位置。"
                    else->"暫時無法處理，請重試或改用 WAV 檔。"
                }
                ui.post{if(!isDestroyed&&!isFinishing){errorText=reason;home()}}
            }
        }
    }
    fun arrange(t:Take,o:Settings)=Song.arrange(t,o){name->
        ui.post{waitingText?.text="正在配樂 · "+name}
    }
    private fun load(name:String,source:()->Pair<File,String>,preset:Entry?=null,tempo:Int?=null,auto:Boolean=false){
        errorText="";backup=null
        task("正在聽你的歌…",{
            val (f,mime)=source()
            backup=f;backupMime=mime
            val samples=AudioImport.decode(this,Uri.fromFile(f))
            require(samples.size>=RATE*1.2){"清唱太短，請至少唱兩秒再試。"}
            val a=Harmony.analyze(samples,RATE)
            val take=Take(samples,f,mime,f.extension,a,name)
            val o=preset?.settings?:Settings.from(a).let{if(tempo==null)it else it.copy(bpm=tempo,meter=guideMeter)}
            arrange(take,o)
        }) {result->
            backup=null;title=name;player.pause(true);song=result
            levels=preset?.levels?:levels.copy(part=Part.MIX)
            savedLevels=preset?.levels
            mood=preset?.mood?:"😊"
            studio()
            if(auto&&active)togglePlay()
            if(result.take.soft<.45)toast("收音偏小，已降低合奏的樂器音量。")
        }
    }
    fun remix(o:Settings){
        val old=song?:return
        task("正在套用設定…",{arrange(old.take,o)}){s->
            song=s;savedLevels=null;player.pause(true);levels=levels.copy(part=Part.MIX);studio()
            if(active)togglePlay()
        }
    }
    private fun demo(){
        load("範例 · 小星星",{
            val raw=resources.openRawResource(R.raw.demo).use{it.readBytes()}
            val pcm=ShortArray(raw.size/2)
            ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
            val f=shelf.temp();f.outputStream().buffered().use{Wav.mono(it,pcm,pcm.size,RATE)}
            f to "audio/wav"
        },auto=true)
    }
    private fun requestMic(){
        if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)startRecording()
        else if(!waitingForMic){
            waitingForMic=true;requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO),MIC_PERMISSION)
        }
    }
    override fun onRequestPermissionsResult(code:Int,permissions:Array<out String>,results:IntArray){
        super.onRequestPermissionsResult(code,permissions,results)
        if(code!=MIC_PERMISSION)return
        waitingForMic=false
        if(results.firstOrNull()==PackageManager.PERMISSION_GRANTED){
            if(screen==Screen.START)startRecording()
        }else{
            errorText="錄音需要允許使用麥克風。你也可以先試聽範例，或從「進階設定」匯入錄音。"
            home()
        }
    }
    private fun startRecording(){
        if(capture!=null||screen!=Screen.START)return
        pauseAll();begin(Screen.RECORD)
        val id=++token
        errorText="";backup=null
        page.put(text("心聲成曲",23,ink,true),top=12)
        val box=console("準備錄音","準備好就開始唱。")
        val main=box.getChildAt(0) as LinearLayout
        val head=main.getChildAt(0) as TextView
        wave?.recording=true
        val end=mainAction("唱好了"){
            if(capture!=null){capture?.finish();hint?.text="正在整理錄音…"}
        }
        end.isEnabled=false;end.alpha=.58f
        box.put(end,top=15)
        box.put(button("取消錄音",dusk,white){confirm("要取消這次錄音嗎？","取消錄音"){cancelRecording()}},top=14)
        page.put(box,top=23)
        page.put(text("錄音最多 60 秒。為保護隱私，切換 App 會取消錄音。",15,soft,center=true),top=20)
        fun startCapture(downbeat:Long=0L){
            if(token!=id||isDestroyed||screen!=Screen.RECORD)return
            cue?.release();cue=null
            fun showRecording(){
                if(token!=id||screen!=Screen.RECORD)return
                head.text="正在錄音";hint?.text="唱完請按「唱好了」。"
                end.isEnabled=true;end.alpha=1f
            }
            if(downbeat==0L)showRecording() else ui.postAtTime({showRecording()},downbeat)
            lastLevelTime=0L
            val file=shelf.temp()
            val recorder=Capture(file,{v,t->
                val tick=SystemClock.elapsedRealtime()
                if(tick-lastLevelTime>=32){
                    lastLevelTime=tick
                    ui.post{if(id==token&&screen==Screen.RECORD){
                        wave?.feed(v);clock?.text=time(t)+" / 01:00"
                        val elapsed=SystemClock.uptimeMillis()-downbeat
                        if(count&&elapsed>=0){
                            val b=(elapsed*guide/60000).toInt()
                            hint?.text="跟著唱    "+(0 until guideMeter).joinToString("  "){if(it==b%guideMeter)"●" else "○"}
                        }
                    }}
                }
            },{out,ex->ui.post{
                if(token==id&&!isDestroyed){
                    capture=null
                    dropFocus()
                    if(out==null){errorText=ex?.message?:"錄音已取消";home()}
                    else load(dateTitle(),{out to "audio/wav"},tempo=if(count)guide else null)
                }
            }})
            capture=recorder
            Thread({recorder.run()},"v2m-microphone").start()
        }
        var queued=false
        fun preRoll(){
            if(id!=token||queued)return
            queued=true
            // 語音提示完成後再取得暫時音訊焦點，保留到收音完成或取消。
            if(!focusAudio()){cancelRecording();return}
            if(!count){startCapture();return}
            cue=runCatching{ToneGenerator(AudioManager.STREAM_MUSIC,55)}.getOrNull()
            head.text="準備唱歌"
            val start=SystemClock.uptimeMillis()+80
            for(i in 0 until guideMeter)ui.postAtTime({
                if(token==id){
                    hint?.text="準備  "+(guideMeter-i)
                    cue?.startTone(if(i==0)ToneGenerator.TONE_PROP_ACK else ToneGenerator.TONE_PROP_BEEP,70)
                }
            }, start+i*60000L/guide)
            // 留一點收音餘裕，避免 AudioRecord 啟動時切掉第一個字的子音。
            val downbeat=start+guideMeter*60000L/guide
            ui.postAtTime({startCapture(downbeat)},downbeat-120)
        }
        if(voicePrompt&&speechOK){
            hint?.text="提示結束後再唱。"
            speech?.setOnUtteranceProgressListener(object:UtteranceProgressListener(){
                override fun onStart(utteranceId:String?)=Unit
                override fun onDone(utteranceId:String?){ui.postDelayed({preRoll()},160)}
                @Deprecated("Platform callback")
                override fun onError(utteranceId:String?){ui.post{preRoll()}}
            })
            speech?.speak(if(count)"準備數拍囉" else "開始錄音囉",TextToSpeech.QUEUE_FLUSH,null,id.toString())
            ui.postDelayed({if(!queued&&id==token){speech?.stop();preRoll()}},3800)
        }else preRoll()
    }
    private fun cancelRecording(){
        ++token;capture?.finish(true);capture=null
        speech?.stop();cue?.release();cue=null;dropFocus();home()
    }
    private fun pick(){
        try{
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("audio/*").addCategory(Intent.CATEGORY_OPENABLE),PICK_AUDIO)
        }catch(_:ActivityNotFoundException){toast("裝置沒有檔案選擇器，請改用錄音。")}
    }
    fun saveAs(label:String,mime:String,write:(OutputStream)->Unit){
        pauseAll()
        export=screen to write
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).setType(if(mime.endsWith("/*"))"application/octet-stream" else mime)
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE,label.replace(Regex("[/\\\\:*?\"<>|]"),"_")),CREATE_AUDIO)
        }catch(_:Exception){export=null;toast("無法開啟選擇器，請改存歌本。")}
    }
    @Deprecated("Framework result")
    override fun onActivityResult(code:Int,result:Int,data:Intent?){
        super.onActivityResult(code,result,data)
        val target=data?.data
        if(result!=RESULT_OK||target==null){if(code==CREATE_AUDIO)export=null;return}
        if(code==PICK_AUDIO){
            task("正在讀取清唱…",{shelf.copyIn(target)}){(file,mime,name)->load(name,{file to mime})}
        }else if(code==CREATE_AUDIO){
            val info=export?:return toast("請重新選擇要匯出的歌。")
            export=null
            task("正在下載音檔…",{
                val output=contentResolver.openOutputStream(target,"w")?:error("無法寫入所選位置。")
                output.buffered().use{info.second(it)}
            }){
                when(info.first){Screen.BOOK->openBook();Screen.ADVANCED->advanced();Screen.START->home();else->returnToSong()}
                toast("已儲存音檔")
            }
        }
    }
    private fun exportMenu(){
        val s=song?:return
        val l=levels
        val options=arrayOf("合奏版 WAV","純伴奏 WAV","原始清唱 · "+s.take.extension.uppercase())
        AlertDialog.Builder(this).setTitle("下載音檔").setItems(options){_,i->
            if(i==2)saveAs(title+"-清唱."+s.take.extension,s.take.mime){o->s.take.original.inputStream().use{it.copyTo(o)}}
            else saveAs(title+"-"+styleLabels[l.style]+(if(i==0)"-合奏.wav" else "-伴奏.wav"),"audio/wav"){o->
                Wav.write(o,s,l.copy(part=if(i==0)Part.MIX else Part.BACKING))
            }
        }.show()
    }
    private fun saveDialog(){
        if(song==null)return
        pauseAll()
        val box=column().apply{pad(22,6)}
        val input=EditText(this).apply{
            setText(title);setSelection(length());hint="這首歌的名字";setSingleLine()
            filters=arrayOf(android.text.InputFilter.LengthFilter(40));setTextColor(ink)
        }
        box.put(input)
        val buttons=row()
        val list=mutableListOf<Button>()
        var selectedMood=mood
        val labels=listOf("微笑","喜歡","開心","感動","慶祝")
        listOf("😊","🥰","😎","🥹","🎉").forEachIndexed{i,x->
            val b=button(x,white,ink,21,0){
                selectedMood=x
                list.forEach{it.isSelected=it.text==x;it.background=touch(if(it.isSelected)coral else white)}
            }.apply{contentDescription=labels[i];isSelected=x==mood;background=touch(if(isSelected)coral else white);pad(0,3)}
            buttons.cell(b,3);list.add(b)
        }
        box.put(buttons,top=8)
        box.put(text("原始清唱與「"+styleLabels[levels.style]+"」合奏版都會保留。",14,soft),top=13)
        AlertDialog.Builder(this).setTitle("命名並儲存").setView(ScrollView(this).apply{addView(box)}).setNegativeButton("取消",null)
            .setPositiveButton("儲存"){_,_->
                saveNow(input.text.toString().trim().ifBlank{dateTitle()},selectedMood)
            }.show()
    }
    private fun saveNow(name:String,emotion:String){
        val s=song?:return
        simpleMix()
        val l=levels
        task("放進歌本中…",{shelf.save(s,l,name,emotion)}){
            title=name;mood=emotion;savedLevels=l;studio();toast("已存進我的歌本")
        }
    }
    private fun returnFromBook(){
        pauseAll()
        if(bookFrom==Screen.MIX&&song!=null)studio()else home()
    }
    fun openBook(){
        if(screen==Screen.MIX||screen==Screen.START)bookFrom=screen
        task("讀取歌本…",{shelf.entries()}){entries->
            begin(Screen.BOOK);subHeader("我的歌本"){returnFromBook()}
            if(entries.isEmpty()){
                page.put(text("這裡會收藏你唱的歌。",21,ink,true,true),top=54)
                page.put(text("唱完按「存進歌本」，下次就能再聽。",17,soft,center=true),top=12)
                page.put(button("回去唱歌",navy,white,18){home()},top=24)
            }
            for(e in entries){
                val box=column().apply{pad(15);background=shape(white,18,1)}
                box.put(text(e.mood+"  "+e.name,20,ink,true).apply{maxLines=2;ellipsize=android.text.TextUtils.TruncateAt.END})
                box.put(text(SimpleDateFormat("M/d HH:mm",Locale.TAIWAN).format(Date(e.time))+"  ·  "+styleLabels[e.levels.style]+"  ·  "+time(ceil(e.frames.toDouble()/RATE)),15,soft),top=7)
                val row=row()
                val play=button("播放",navy,white,18){}.apply{
                    minimumHeight=px(54)
                    addTextChangedListener(object:android.text.TextWatcher{
                        override fun afterTextChanged(t:android.text.Editable?) {contentDescription=t.toString()+"，"+e.name}
                        override fun beforeTextChanged(t:CharSequence?,a:Int,b:Int,c:Int){}
                        override fun onTextChanged(t:CharSequence?,a:Int,b:Int,c:Int){}
                    })
                    contentDescription="播放，"+e.name
                }
                play.setOnClickListener{preview(e.mixed,play)}
                row.cell(play,weight=1.5f)
                row.cell(button("更多",white,ink,16){bookOptions(e,play)}.apply{contentDescription="更多選項，"+e.name;minimumHeight=px(54)})
                box.put(row,top=12);page.put(box,top=13)
            }
        }
    }
    private fun bookOptions(e:Entry,play:Button){
        pauseAll()
        AlertDialog.Builder(this).setTitle(e.name)
            .setItems(arrayOf("聽清唱","換伴奏","下載音檔","分享合奏","刪除這首歌")){_,which->
                when(which){
                    0->preview(e.original,play)
                    1->load(e.name,{
                        val copy=shelf.temp(e.ext);e.original.copyTo(copy);copy to e.mime
                    },e)
                    2->AlertDialog.Builder(this).setTitle("下載音檔").setItems(arrayOf("合奏版 WAV","原始清唱")){_,i->
                        if(i==0)saveAs(e.name+"-合奏.wav","audio/wav"){o->e.mixed.inputStream().use{it.copyTo(o)}}
                        else saveAs(e.name+"-清唱."+e.ext,e.mime){o->e.original.inputStream().use{it.copyTo(o)}}
                    }.show()
                    3->task("準備分享…",{shelf.share(e)}){chooser->
                        openBook();runCatching{startActivity(chooser)}.onFailure{toast("目前沒有可用的分享程式。")}
                    }
                    4->confirm("從歌本刪除「"+e.name+"」的原聲與合奏版？","刪除"){
                        task("刪除中…",{check(e.folder.deleteRecursively()){"刪除失敗，請稍後重試。"}}){
                            if(title==e.name)savedLevels=null
                            openBook()
                        }
                    }
                }
            }.setNegativeButton("返回",null).show()
    }
}
