package tw.edu.pu.voice2melody

import android.app.AlertDialog
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.*
import tw.edu.pu.voice2melody.audio.*
import kotlin.math.*

/** 連續點拍：保留最近八段間隔，點得夠多時捨去最快與最慢各一次。 */
class Tapper {
    private val times=ArrayList<Long>()
    fun next(ms:Long):Int? {
        if(times.isNotEmpty()&&ms-times.last() !in 270L..1480L)times.clear()
        times.add(ms)
        if(times.size>9)times.removeAt(0)
        if(times.size<2)return null
        val gaps=times.zipWithNext{a,b->b-a}.sorted()
        val clean=if(gaps.size>=5)gaps.subList(1,gaps.lastIndex) else gaps
        return (60000/clean.average()).roundToInt().coerceIn(45,190)
    }
}
fun Ui.tempoControls(start:Int,change:(Int)->Unit):LinearLayout{
    val panel=column()
    val r=row()
    var tempo=start
    val value=button("$tempo BPM",white,ink,19){}
    fun update(v:Int){tempo=v.coerceIn(45,190);value.text="$tempo BPM";change(tempo)}
    value.setOnClickListener{
        val entry=EditText(this).apply{inputType=InputType.TYPE_CLASS_NUMBER;setText(tempo.toString());selectAll();gravity=Gravity.CENTER;imeOptions=EditorInfo.IME_ACTION_DONE}
        AlertDialog.Builder(this).setTitle("輸入速度（45～190 BPM）").setView(entry).setNegativeButton("取消",null)
            .setPositiveButton("套用"){_,_->update(entry.text.toString().toIntOrNull()?:tempo)}.show()
    }
    r.put(button("−",white,ink,23){update(tempo-1)}.apply{contentDescription="減少 1 BPM"},52)
    r.cell(value)
    r.put(button("＋",white,ink,21){update(tempo+1)}.apply{contentDescription="增加 1 BPM"},52,left=8)
    panel.put(r)
    val tapper=Tapper()
    val t=row()
    t.cell(button("減半",white,ink,15){update((tempo/2.0).roundToInt())})
    val tap=button("點拍測速",dusk,white,16){}
    tap.setOnClickListener{
        val estimate=tapper.next(SystemClock.elapsedRealtime())
        if(estimate!=null){update(estimate);tap.text="繼續點拍"}else tap.text="再點一下"
    }
    t.cell(tap,6,1.55f)
    t.cell(button("加倍",white,ink,15){update(tempo*2)},6)
    panel.put(t,top=6)
    return panel
}
fun MainActivity.metronomeDialog(){
    var selected=guide
    var meter=guideMeter
    val group=tempoControls(selected){selected=it}.apply{pad(16,12)}
    val choices=RadioGroup(this).apply{orientation=RadioGroup.HORIZONTAL}
    for(m in 3..4){
        choices.cell(RadioButton(this).apply{
            id=android.view.View.generateViewId()
            text=if(m==3)"3/4 三拍" else "4/4 四拍"
            minimumHeight=px(48)
            isChecked=meter==m
            setOnCheckedChangeListener{_,on->if(on)meter=m}
        },4)
    }
    group.put(choices,top=8)
    group.put(text("數完一小節後再唱。伴奏會沿用這個速度與拍號。",14,soft),top=4)
    AlertDialog.Builder(this).setTitle("錄音預備拍").setView(ScrollView(this).apply{addView(group)}).setNegativeButton("取消",null)
        .setPositiveButton("確定"){_,_->guide=selected;guideMeter=meter;rememberGuide();advanced()}.show()
}
fun MainActivity.tune(){
    pauseAll()
    val s=song?:return
    begin(Screen.TUNE)
    subHeader("調整配樂"){advanced()}
    page.put(text("只移動伴奏，保留原本唱法。跟著清唱連點四次以上，或點 BPM 輸入速度。",15,soft))
    var current=s.settings
    var plan=Harmony.plan(s.take.analysis,current)
    val chords=column()
    val key=button("",white,ink,16){}
    val meter=button("",white,ink,16){}
    val pickup=button("",white,ink,16){}
    val offset=text("",16,ink,true,true)
    val offsetSeek=SeekBar(this).apply{max=240;minimumHeight=px(48);contentDescription="伴奏提早或延後"}
    val named=(0..23).map{Chord.from(it).name}.toTypedArray()
    val modeNames=(0..23).map{Key(it%12,if(it<12)"major" else "minor").name}.toTypedArray()
    fun pick(name:String,items:Array<String>,index:Int,change:(Int)->Unit){
        AlertDialog.Builder(this).setTitle(name).setSingleChoiceItems(items,index){d,i->change(i);d.dismiss()}.setNegativeButton("取消",null).show()
    }
    fun showChords(){
        chords.removeAllViews()
        plan=Harmony.plan(s.take.analysis,current)
        val cols=if(wide)7 else if(compact)3 else 4
        val buttons=mutableListOf<Button>()
        for(i in plan.bars.indices step cols){
            val group=row()
            for(j in 0 until cols){
                val n=i+j
                if(n>=plan.bars.size){group.cell(Space(this),6);continue}
                val chord=plan.bars[n].chord
                val x=column()
                x.put(text("第 "+(n+1)+" 小節",13,soft,center=true))
                val btn=button(chord.name,if(n in current.overrides)0xfffce2d8.toInt() else white,ink,17){
                    pick("第 "+(n+1)+" 小節",named,plan.bars[n].chord.id){id->
                        current=current.copy(overrides=current.overrides+(n to id))
                        plan=Harmony.plan(s.take.analysis,current)
                        val b=buttons[n];b.text=named[id];b.background=touch(0xfffce2d8.toInt(),13)
                        b.contentDescription="第 "+(n+1)+" 小節 "+named[id]
                    }
                }
                btn.contentDescription="第 "+(n+1)+" 小節 "+chord.name
                buttons.add(btn);x.put(btn,top=4)
                group.cell(x,6)
            }
            chords.put(group,top=9)
        }
    }
    fun showOffset(){
        val ms=(current.offset*1000).roundToInt()
        offset.text=when{ms==0->"與拍點對齊";ms<0->"提早 "+abs(ms)+" ms";else->"延後 $ms ms"}
    }
    fun labels(){
        key.text=current.key.name;meter.text=if(current.meter==4)"4/4 四拍子" else "3/4 三拍子"
        pickup.text=if(current.pickup==0.0)"第一拍開始唱" else "提前 "+current.pickup+" 拍開始唱"
        showOffset()
        offsetSeek.progress=(current.offset*100).roundToInt()+120
    }
    fun change(o:Settings){
        current=o.copy(overrides=emptyMap());labels();showChords()
    }
    fun apply(){
        if(plan.start>=s.take.analysis.last-.1){toast("請縮短弱起或延後的時間。");return}
        pauseAll();remix(current)
    }
    val top=row();val listen=button("聽清唱",dusk,white){}
    listen.setOnClickListener{preview(s.take.original,listen)}
    top.cell(listen)
    top.cell(button("套用並試聽",red,white){apply()})
    page.put(top,top=12)
    val tempoBox=column()
    fun tempoView(){
        tempoBox.removeAllViews()
        tempoBox.put(tempoControls(current.bpm){if(it!=current.bpm)change(current.copy(bpm=it))})
    }
    tempoView();page.put(tempoBox,top=12)
    val titles=row();titles.cell(text("調性",15,soft,true));titles.cell(text("拍號",15,soft,true))
    page.put(titles,top=15)
    val row=row();row.cell(key);row.cell(meter);page.put(row,top=6)
    key.setOnClickListener{pick("調性",modeNames,current.tonic+if(current.mode=="minor")12 else 0){
        change(current.copy(tonic=it%12,mode=if(it<12)"major" else "minor"))
    }}
    meter.setOnClickListener{pick("拍號",arrayOf("4/4 四拍子","3/4 三拍子"),4-current.meter){
        change(current.copy(meter=4-it,pickup=min(current.pickup,3.5-it)))
    }}
    page.put(text("弱起",15,soft,true),top=12);page.put(pickup,top=5)
    pickup.setOnClickListener{
        val choices=Array(current.meter*2){if(it==0)"第一拍開始唱" else "提前 "+it*.5+" 拍開始唱"}
        pick("第一個字比重拍早多久？",choices,(current.pickup*2).roundToInt()){change(current.copy(pickup=it*.5))}
    }
    page.put(text("伴奏微調",15,soft,true),top=15)
    val fine=row();fine.put(button("−10",white,ink,15){change(current.copy(offset=(current.offset-.01).coerceAtLeast(-1.2)))},60)
    fine.cell(offset)
    fine.put(button("＋10",white,ink,15){change(current.copy(offset=(current.offset+.01).coerceAtMost(1.2)))},60)
    page.put(fine,top=5);page.put(offsetSeek,F,48)
    offsetSeek.setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{
        override fun onStartTrackingTouch(v:SeekBar){}
        override fun onStopTrackingTouch(v:SeekBar){showChords()}
        override fun onProgressChanged(v:SeekBar,p:Int,user:Boolean){
            if(user){
                current=current.copy(offset=(p-120)/100.0,overrides=emptyMap());showOffset()
                v.removeCallbacks(refresh);v.postDelayed(refresh,80)
            }
        }
        private val refresh=Runnable{showChords()}
    })
    val heading=row();heading.cell(text("每小節和弦",18,ink,true));heading.put(button("還原自動分析",paper,red,14){
        change(Settings.from(s.take.analysis));tempoView()
    },W)
    page.put(heading,top=7)
    page.put(text("先調整上方參數，再點和弦更換。改動上方參數會重算和弦。",14,soft))
    page.put(chords)
    labels();showChords()
    page.put(button("套用並試聽",red,white,17){apply()},top=18)
}
