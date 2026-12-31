package ru.translate.overlay.ui

import android.graphics.Paint as ShadowPaint
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.core.graphics.PathParser

internal val Ink = Color(0xff192332)
internal val Muted = Color(0xff506078)
internal val Orange = Color(0xffff5726)
internal val Accent = Color(0xffb9370d)
internal val SurfaceLight = Color(0xffe6ebf2)
internal val OrangeFill = Brush.linearGradient(listOf(Color(0xffff783c),Color(0xffff4619)))
internal val PageFill = Brush.linearGradient(listOf(Color(0xffedf3f7),Color(0xffd5dce7)))
internal val SoftTheme = lightColorScheme(
    primary=Accent, onPrimary=Color.White, surface=SurfaceLight, background=SurfaceLight,
    onSurface=Ink, onBackground=Ink, onSurfaceVariant=Muted, error=Color(0xffab2f15),
    surfaceContainer=SurfaceLight, surfaceContainerHigh=SurfaceLight,
)
internal enum class Glyph(val data: String) {
    Wave("M3 10V14 M7.5 6V18 M12 3V21 M16.5 7V17 M21 10V14"),
    Clock("M3 4V10H9 M3.5 10A9 9 0 1 1 4.1 16 M12 7V12L15.5 14"),
    Models("M3 7L12 2.5L21 7L12 11.5Z M3 12L12 16.5L21 12 M3 17L12 21.5L21 17"),
    Tune("M3 5H7 M11 5H21 M3 12H14 M18 12H21 M3 19H6 M10 19H21 M7 5A2 2 0 1 0 11 5A2 2 0 1 0 7 5 M14 12A2 2 0 1 0 18 12A2 2 0 1 0 14 12 M6 19A2 2 0 1 0 10 19A2 2 0 1 0 6 19"),
    Down("M6 9L12 15L18 9"),
    Right("M9 6L15 12L9 18"),
    Play("M8 5L19 12L8 19Z"),
    Stop("M6 6H18V18H6Z"),
    Quick("M3 3H10V10H3Z M14 3H21V10H14Z M3 14H10V21H3Z M14 17.5H21 M17.5 14V21"),
    Language("M2 5H14 M8 2V5 M12 5Q11 13 3 16 M5 9Q7 13 11 15 M12 21L17 9L22 21 M14 17H20"),
    Captions("M5 4H19Q22 4 22 7V17Q22 20 19 20H5Q2 20 2 17V7Q2 4 5 4Z M6 10H9 M13 10H18 M6 14H14 M17 14H18"),
    Voice("M3 9H7L12 5V19L7 15H3Z M16 9Q19 12 16 15 M19 6Q25 12 19 18"),
    Search("M17 10.5A6.5 6.5 0 1 1 4 10.5A6.5 6.5 0 1 1 17 10.5 M15.5 15.5L21 21"),
    Check("M4 13L9 18L20 6"),
    Plus("M5 12H19 M12 5V19"),
    Save("M12 3V15 M7 10L12 15L17 10 M4 15V20H20V15"),
    Home("M3 11L12 3L21 11V21H15V15H9V21H3Z"),
}

@Composable
internal fun IconLine(g: Glyph, tint: Color=Muted, size: Dp=21.dp) {
    val path=remember(g){ PathParser.createPathFromPathData(g.data)!!.asComposePath() }
    Canvas(Modifier.size(size)) {
        scale(this.size.width / 24f, this.size.height / 24f, pivot=Offset.Zero) {
            if (g==Glyph.Play || g==Glyph.Stop) drawPath(path,tint)
            else drawPath(path,tint,style=Stroke(if(g==Glyph.Wave) 2.7f else 1.8f,cap=StrokeCap.Round,join=StrokeJoin.Round))
        }
    }
}

// Две тени на общей плоскости. Кисти создаются только при смене геометрии.
internal fun Modifier.relief(radius: Dp=18.dp, bright: Boolean=false, inset: Boolean=false,
                             depth: Float=1f) = drawWithCache {
    val r=minOf(radius.toPx(),size.minDimension*.5f)
    val d=4.dp.toPx()*depth
    val blur=8.dp.toPx()*depth
    val light=ShadowPaint(ShadowPaint.ANTI_ALIAS_FLAG).apply {
        color=SurfaceLight.toArgb()
        setShadowLayer(blur,-d,-d,Color.White.copy(alpha=.94f).toArgb())
    }
    val dark=ShadowPaint(ShadowPaint.ANTI_ALIAS_FLAG).apply {
        color=SurfaceLight.toArgb()
        setShadowLayer(blur,d,d*1.25f,(if(bright) Orange.copy(alpha=.38f) else Color(0x578492aa)).toArgb())
    }
    val fill=when {
        bright -> OrangeFill
        inset -> Brush.linearGradient(listOf(Color(0xffcbd3df),Color(0xffe5eaf2),Color(0xfff1f5f9)))
        else -> Brush.linearGradient(listOf(Color(0xffebf0f5),Color(0xffdce2eb)))
    }
    val shape=CornerRadius(r,r)
    onDrawBehind {
        if(!inset) {
            drawContext.canvas.nativeCanvas.apply {
                drawRoundRect(0f,0f,size.width,size.height,r,r,light)
                drawRoundRect(0f,0f,size.width,size.height,r,r,dark)
            }
        }
        drawRoundRect(fill,cornerRadius=shape)
        if(inset) {
            val a=2.2.dp.toPx()
            drawRoundRect(Brush.verticalGradient(listOf(Color(0x298190a7),Color.Transparent,Color(0xafffffff))),
                topLeft=Offset(a/2,a/2),size=Size((size.width-a).coerceAtLeast(0f),(size.height-a).coerceAtLeast(0f)),cornerRadius=shape,style=Stroke(a))
        }
    }
}

@Composable
internal fun Panel(content: @Composable ColumnScope.()->Unit) {
    Column(Modifier.fillMaxWidth().relief(21.dp).padding(17.dp),
        verticalArrangement=Arrangement.spacedBy(12.dp),content=content)
}
@Composable
internal fun Kicker(title:String) = Text(title.uppercase(),fontSize=12.sp,lineHeight=16.sp,
    fontWeight=FontWeight.Black,color=Ink,letterSpacing=.75.sp)
@Composable
internal fun Hint(text:String,error:Boolean=false) = Text(text,fontSize=13.sp,lineHeight=18.sp,
    color=if(error) Accent else Muted)

@Composable
internal fun SoftAction(label:String,modifier:Modifier=Modifier,active:Boolean=false,enabled:Boolean=true,
    icon:Glyph?=null,iconOnly:Boolean=false,compact:Boolean=false,onClick:()->Unit) {
    val src=remember{MutableInteractionSource()}
    val down by src.collectIsPressedAsState()
    val scale by animateFloatAsState(if(down) .955f else 1f,tween(95),label="Нажатие")
    val fg=if(active) Color.White else Ink
    val radius=if(iconOnly) 15.dp else 26.dp
    Row(modifier.heightIn(min=if(compact) 42.dp else 48.dp)
        .graphicsLayer { scaleX=scale;scaleY=scale }
        .then(if(!enabled) Modifier.alpha(.58f) else Modifier)
        .relief(radius,active,down && !active,if(compact).65f else .88f)
        .clip(RoundedCornerShape(radius))
        .semantics{if(iconOnly) contentDescription=label; if(active) selected=true}
        .clickable(interactionSource=src,indication=null,enabled=enabled,role=Role.Button,onClick=onClick)
        .padding(horizontal=if(iconOnly) 0.dp else 10.dp,vertical=7.dp),
        horizontalArrangement=Arrangement.Center,verticalAlignment=Alignment.CenterVertically) {
        if(icon!=null) IconLine(icon,if(active) fg else Muted,if(iconOnly)22.dp else 17.dp)
        if(!iconOnly) {
            if(icon!=null) Spacer(Modifier.width(6.dp))
            Text(label,textAlign=TextAlign.Center,fontSize=if(compact)13.sp else 14.sp,lineHeight=18.sp,
                fontWeight=FontWeight.Bold,color=fg)
        }
    }
}
@Composable
internal fun CheckRow(title:String,checked:Boolean,hint:String?=null,icon:Glyph?=null,onChange:(Boolean)->Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min=48.dp).toggleable(checked,role=Role.Switch,onValueChange=onChange),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        if(icon!=null) IconLine(icon)
        Column(Modifier.weight(1f)) {
            Text(title,color=Ink,fontWeight=FontWeight.SemiBold,fontSize=15.sp,lineHeight=19.sp)
            if(hint!=null) Hint(hint)
        }
        val x by animateFloatAsState(if(checked) 1f else 0f,tween(165),label="Переключатель")
        Box(Modifier.size(62.dp,33.dp).relief(18.dp,checked,!checked,.65f),contentAlignment=Alignment.CenterStart) {
            Box(Modifier.offset(x=(3+29*x).dp).size(27.dp).relief(16.dp,depth=.46f))
        }
    }
}
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun <T> Chips(options: List<T>,selected:T,label:(T)->String,onSelect:(T)->Unit) {
    FlowRow(horizontalArrangement=Arrangement.spacedBy(10.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        options.forEach { v -> SoftAction(label(v),active=selected==v,compact=true){onSelect(v)} }
    }
}

@Composable
internal fun SoftSlider(title:String,display:String,value:Float,range:ClosedFloatingPointRange<Float>,steps:Int=0,
                        change:(Float)->Unit) {
    Column {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            Text(title,Modifier.weight(1f),fontWeight=FontWeight.SemiBold,fontSize=14.sp,lineHeight=19.sp,color=Ink)
            Text(display,fontWeight=FontWeight.Bold,color=Accent,fontSize=14.sp)
        }
        val f=((value-range.start)/(range.endInclusive-range.start)).coerceIn(0f,1f)
        BoxWithConstraints(Modifier.fillMaxWidth().height(48.dp),contentAlignment=Alignment.CenterStart) {
            val width=maxWidth
            Box(Modifier.fillMaxWidth().height(9.dp).relief(5.dp,inset=true))
            Box(Modifier.width(10.dp+(width-20.dp)*f).height(8.dp).background(OrangeFill,RoundedCornerShape(6.dp)))
            Box(Modifier.offset(x=(width-27.dp)*f).size(27.dp).relief(14.dp,depth=.65f),contentAlignment=Alignment.Center) {
                Box(Modifier.size(8.dp).background(OrangeFill,RoundedCornerShape(8.dp)))
            }
            // Сохраняем системное управление с клавиатуры и через TalkBack.
            Slider(value=value.coerceIn(range),valueRange=range,onValueChange=change,steps=steps,
                modifier=Modifier.fillMaxWidth().drawWithContent { }.semantics {
                    contentDescription=title
                    stateDescription=display
                })
        }
    }
}
@Composable
internal fun SectionMenu(label:String,entries:List<String>,modifier:Modifier=Modifier,onSelect:(Int)->Unit) {
    var expanded by remember{ mutableStateOf(false) }
    Box(modifier) {
        Row(Modifier.fillMaxWidth().heightIn(min=48.dp).relief(15.dp).clip(RoundedCornerShape(15.dp))
            .clickable(role=Role.Button){expanded=true}.padding(horizontal=13.dp,vertical=10.dp),
            verticalAlignment=Alignment.CenterVertically) {
            Text(label,Modifier.weight(1f),fontWeight=FontWeight.ExtraBold,color=Ink,fontSize=14.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
            IconLine(Glyph.Down,size=17.dp)
        }
        DropdownMenu(expanded=expanded,onDismissRequest={expanded=false},shape=RoundedCornerShape(18.dp),containerColor=SurfaceLight) {
            entries.forEachIndexed { index,title ->
                DropdownMenuItem(text={Text(title,fontWeight=FontWeight.Bold,color=if(title==label)Accent else Ink)},
                    modifier=Modifier.padding(horizontal=7.dp).background(if(title==label) Color(0x21ff5924) else Color.Transparent,RoundedCornerShape(12.dp)),
                    onClick={expanded=false;onSelect(index)})
            }
        }
    }
}
@Composable
internal fun Gauge(value:Int,label:String,icon:Glyph,modifier:Modifier=Modifier) {
    val progress by animateFloatAsState(value.coerceIn(0,100)/100f,tween(220),label="Уровень")
    Box(modifier.aspectRatio(1f).relief(150.dp,depth=1.35f),contentAlignment=Alignment.Center) {
        Box(Modifier.fillMaxSize(.88f).relief(150.dp,inset=true))
        Canvas(Modifier.fillMaxSize(.795f)) {
            if(progress>0) drawArc(OrangeFill,-90f,360f*progress,false,style=Stroke(9.dp.toPx(),cap=StrokeCap.Round))
        }
        Column(Modifier.fillMaxSize(.68f).relief(150.dp,depth=.8f),
            verticalArrangement=Arrangement.Center,horizontalAlignment=Alignment.CenterHorizontally) {
            Text("$value%",fontSize=25.sp,lineHeight=28.sp,fontWeight=FontWeight.Black,color=Ink,maxLines=1)
            Text(label.uppercase(),fontSize=9.sp,lineHeight=13.sp,fontWeight=FontWeight.Bold,color=Muted,maxLines=1)
            Spacer(Modifier.height(3.dp))
            IconLine(icon,Orange,17.dp)
        }
    }
}
