package tw.edu.pu.voice2melody

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.*
import android.os.*
import android.text.TextUtils
import android.view.*
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.*
import kotlin.math.*

val paper=Color.rgb(250,248,243)
val ink=Color.rgb(25,44,64)
val soft=Color.rgb(81,97,111)
val line=Color.rgb(211,215,212)
val white=Color.WHITE
val coral=Color.rgb(255,143,112)
val red=Color.rgb(191,56,36)
val navy=Color.rgb(20,40,61)
val dusk=Color.rgb(43,65,85)
val fog=Color.rgb(210,224,235)
const val F=ViewGroup.LayoutParams.MATCH_PARENT
const val W=ViewGroup.LayoutParams.WRAP_CONTENT
fun Context.px(n:Int)=(n*resources.displayMetrics.density).roundToInt()
fun View.pad(x:Int,y:Int=x){setPadding(context.px(x),context.px(y),context.px(x),context.px(y))}
fun Context.shape(color:Int,r:Int=16,stroke:Int=0,border:Int=line)=GradientDrawable().apply {
    setColor(color);cornerRadius=px(r).toFloat()
    if(stroke>0)setStroke(px(stroke),border)
}
fun Context.touch(color:Int,r:Int=15,stroke:Int=0,border:Int=line):Drawable=
    RippleDrawable(ColorStateList.valueOf(if(color==navy||color==dusk)0x32FFFFFF else 0x2015273B),shape(color,r,stroke,border),null)
fun LinearLayout.put(v:View,w:Int=F,h:Int=W,weight:Float=0f,top:Int=0,left:Int=0) {
    addView(v,LinearLayout.LayoutParams(if(w>0)context.px(w) else w,if(h>0)context.px(h) else h,weight).also{
        it.topMargin=context.px(top);it.marginStart=context.px(left)
    })
}
fun LinearLayout.cell(v:View,gap:Int=8,weight:Float=1f){put(v,0,W,weight,left=if(childCount>0)gap else 0)}
fun TextView.single(){maxLines=1;ellipsize=TextUtils.TruncateAt.END}
fun TextView.fit(min:Int,max:Int){setAutoSizeTextTypeUniformWithConfiguration(min,max,1,android.util.TypedValue.COMPLEX_UNIT_SP)}
fun TextView.mark(selected:Boolean){
    isSelected=selected
    background=context.touch(if(selected)white else 0x00000000,11)
    setTextColor(if(selected)ink else fog)
}
open class Ui:Activity(){
    lateinit var page:LinearLayout
    lateinit var scroll:ScrollView
    private lateinit var root:FrameLayout
    val compact get()=resources.configuration.screenWidthDp<370
    val wide get()=resources.configuration.screenWidthDp>=640
    fun initUi(){
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if(Build.VERSION.SDK_INT>=30)window.setDecorFitsSystemWindows(false)
        else @Suppress("DEPRECATION") run{ window.decorView.systemUiVisibility=View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION }
        root=FrameLayout(this).apply{
            setBackgroundColor(paper)
            setOnApplyWindowInsetsListener { v,wi->
                if(Build.VERSION.SDK_INT>=30){
                    val a=wi.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                    v.setPadding(a.left,a.top,a.right,a.bottom)
                }else @Suppress("DEPRECATION") run{
                    v.setPadding(wi.systemWindowInsetLeft,wi.systemWindowInsetTop,wi.systemWindowInsetRight,wi.systemWindowInsetBottom)
                }
                wi
            }
        }
        setContentView(root)
        if(Build.VERSION.SDK_INT>=30) window.insetsController?.setSystemBarsAppearance(
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
    }
    fun pageStart(){
        root.removeAllViews()
        page=column().apply {setPadding(px(if(compact)12 else 18),px(9),px(if(compact)12 else 18),px(34))}
        val frame=FrameLayout(this)
        frame.addView(page,FrameLayout.LayoutParams(if(resources.configuration.screenWidthDp>720)px(706) else F,W,Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        scroll=ScrollView(this).apply{isFillViewport=true;isVerticalScrollBarEnabled=false;addView(frame,FrameLayout.LayoutParams(F,W))}
        root.addView(scroll,FrameLayout.LayoutParams(F,F))
    }
    fun column()=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
    fun row()=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
    fun text(s:String,sp:Int=16,color:Int=ink,bold:Boolean=false,center:Boolean=false)=TextView(this).apply{
        text=s;textSize=sp.toFloat();setTextColor(color);includeFontPadding=false
        if(bold)setTypeface(Typeface.DEFAULT,Typeface.BOLD)
        gravity=if(center)Gravity.CENTER else Gravity.CENTER_VERTICAL or Gravity.START
        setLineSpacing(px(2).toFloat(),1f)
    }
    fun button(s:String,bg:Int=white,fg:Int=ink,sp:Int=16,stroke:Int=if(bg==white)1 else 0,action:()->Unit)=
        Button(this).apply{
            isAllCaps=false;gravity=Gravity.CENTER;stateListAnimator=null;minWidth=0;minimumWidth=0
            minHeight=px(48);minimumHeight=px(48);text=s;textSize=sp.toFloat()
            typeface=Typeface.DEFAULT_BOLD;setTextColor(fg);background=touch(bg,14,stroke)
            pad(8,8);setOnClickListener{action()}
        }
    fun header(end:View){
        val h=row()
        h.put(ImageView(this).apply{setImageResource(R.drawable.ic_sound);background=shape(Color.rgb(233,84,57),12)},38,38)
        h.cell(text("心聲成曲",if(compact)20 else 22,ink,true).apply{single()},10)
        if(wide)h.put(text("Voice2Melody",15,soft,true).apply{pad(12,0)},W)
        h.put(end,W)
        page.put(h);page.put(Space(this),F,12)
    }
    fun subHeader(title:String,back:()->Unit) {
        val h=row();h.cell(text(title,24,ink,true))
        h.put(button("返回",sp=15,action=back),80)
        page.put(h);page.put(Space(this),F,12)
    }
    fun slider(label:String,value:Int,fn:(Int)->Unit):LinearLayout{
        val r=row()
        val result=text("$value%",15,ink,true).apply{gravity=Gravity.END or Gravity.CENTER_VERTICAL}
        r.put(text(label,16,ink,true),55)
        r.put(SeekBar(this).apply{
            min=0;max=150;progress=value;contentDescription=label+"音量"
            progressTintList=ColorStateList.valueOf(ink)
            thumbTintList=ColorStateList.valueOf(ink)
            minimumHeight=px(48)
            setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{
                override fun onProgressChanged(v:SeekBar,x:Int,user:Boolean){result.text="$x%";fn(x)}
                override fun onStartTrackingTouch(v:SeekBar){}
                override fun onStopTrackingTouch(v:SeekBar){}
            })
        },0,48,1f,left=2)
        r.put(result,53)
        return r
    }
    fun toast(s:String)=Toast.makeText(this,s,Toast.LENGTH_LONG).show()
}

class Wave(context:Context):View(context){
    private val brush=Paint(Paint.ANTI_ALIAS_FLAG).apply{strokeCap=Paint.Cap.ROUND}
    private var gradient:Shader?=null
    var peaks:FloatArray?=null
    var ratio=0f
    var jump:((Float)->Unit)?=null
    private var captured=FloatArray(160)
    private var ptr=0
    fun feed(amp:Float){captured[ptr++%captured.size]=amp;invalidate()}
    var recording=false
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int){
        if(w>0)gradient=LinearGradient(0f,0f,w.toFloat(),0f,intArrayOf(0xffffc17f.toInt(),0xffff896e.toInt(),0xffffac78.toInt()),null,Shader.TileMode.CLAMP)
    }
    override fun onDraw(c:Canvas){
        val w=width.toFloat();val h=height.toFloat()
        brush.shader=null;brush.color=0x38b3d2e1;brush.strokeWidth=context.resources.displayMetrics.density
        for(i in 0..40){
            val x=w*i/40f;val a=h*if(i%5==0).075f else .035f
            c.drawLine(x,0f,x,a,brush);c.drawLine(x,h,x,h-a,brush)
        }
        val n=(w/context.px(4)).toInt().coerceIn(45,158)
        brush.strokeWidth=w/n*.64f
        val pts=peaks
        for(i in 0 until n){
            val u=(i+.5)/n
            val x=(w*u).toFloat()
            var v=0f
            if(pts!=null){
                val begin=i*pts.size/n;val end=(i+1)*pts.size/n
                for(j in begin until end)v=max(v,pts[j])
            }else if(recording){
                v=captured[(ptr+captured.size-n+i)%captured.size]
            }else{
                fun bell(a:Double,b:Double)=exp(-((u-a)/b).pow(2))
                v=((.08+.42*bell(.105,.056)+.77*bell(.23,.046)+.44*bell(.35,.067)+.97*bell(.49,.065)+.47*bell(.6,.04)+.81*bell(.75,.069)+.38*bell(.875,.056))*(.47+.53*abs(sin(i*1.8+.63*cos(i*2.7))))).toFloat()
            }
            brush.color=0xff879fb5.toInt()
            brush.shader=if(pts==null||u<ratio)gradient else null
            val y=(h*.38f*v).coerceIn(1f,h*.44f)
            c.drawLine(x,h/2-y,x,h/2+y,brush)
        }
        if(pts!=null){brush.shader=null;brush.color=white;brush.strokeWidth=context.px(2).toFloat();c.drawLine(w*ratio,3f,w*ratio,h-3,brush)}
    }
    override fun onTouchEvent(event:MotionEvent):Boolean{
        if(jump==null)return false
        when(event.actionMasked){
            MotionEvent.ACTION_DOWN -> parent.requestDisallowInterceptTouchEvent(true)
            MotionEvent.ACTION_UP -> {ratio=(event.x/width.coerceAtLeast(1)).coerceIn(0f,1f);performClick();invalidate()}
        }
        return true
    }
    override fun performClick():Boolean { super.performClick();jump?.invoke(ratio);return true }
    override fun onInitializeAccessibilityNodeInfo(info:AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if(jump==null)return
        info.className=SeekBar::class.java.name;info.isScrollable=true
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        info.rangeInfo=AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT,0f,100f,ratio*100f)
    }
    override fun performAccessibilityAction(action:Int,args:Bundle?):Boolean{
        val f=when(action){AccessibilityNodeInfo.ACTION_SCROLL_FORWARD->.1f;AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD->-.1f
            else->return super.performAccessibilityAction(action,args)}
        jump?.invoke((ratio+f).coerceIn(0f,1f));return true
    }
}
