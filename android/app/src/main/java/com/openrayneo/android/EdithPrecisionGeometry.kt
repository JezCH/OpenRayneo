// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import kotlin.math.*

/** Port of the approved-direction Precision Core 03 review geometry.
 * No Android dependencies: render off the UI thread, with bounded resolution.
 * Transparent triangles are sorted; opaque metal is depth tested per pixel.
 */
internal object EdithPrecisionGeometry {
    data class Signal(
        val left: Double = 0.0, val right: Double = 0.0,
        val leftBands: EdithSpectrum.Bands = EdithSpectrum.Bands(),
        val rightBands: EdithSpectrum.Bands = EdithSpectrum.Bands(),
    )
    fun measured(active: Boolean, failed: Boolean, channels: Int, left: Double, right: Double,
                 lastAudio: Long, now: Long): Signal {
        if (!active || failed || lastAudio <= 0L || now < lastAudio || now-lastAudio > 350 || channels !in 1..2) return Signal()
        fun level(v: Double) = if (!v.isFinite() || v <= 0) 0.0 else ((20*log10(v.coerceAtMost(1.0))+54)/42).coerceIn(0.0,1.0)
        val l = level(left)
        return Signal(l, if (channels == 1) l else level(right))
    }
    /** State-driven optical movement, not synthetic audio or model progress.
     * Only real request/playback activity sustains the slow reciprocal sweep. */
    class ActivityMotion {
        data class Frame(val sweep:Double=0.0,val playback:Double=0.0,val active:Boolean=false)
        private var phase=0.0
        private var energy=0.0
        private var playback=0.0
        fun step(requesting:Boolean,playing:Boolean,dtMs:Double,enabled:Boolean):Frame {
            val target=if(requesting||playing)1.0 else 0.0
            val output=if(playing)1.0 else 0.0
            if(!enabled){phase=0.0;energy=0.0;playback=output;return Frame(playback=output)}
            val dt=dtMs.takeIf{it.isFinite()}?.coerceIn(0.0,100.0)?:0.0
            fun approach(value:Double,to:Double,tau:Double):Double {
                val next=to+(value-to)*exp(-dt/tau)
                return if(abs(next-to)<.008)to else next
            }
            energy=approach(energy,target,if(target>energy)240.0 else 180.0)
            playback=approach(playback,output,if(output>playback)220.0 else 190.0)
            val active=target>0||energy>0||playback>0
            if(!active){phase=0.0;return Frame()}
            phase=(phase+dt*2*PI/2800.0)%(2*PI)
            return Frame(sin(phase)*energy,playback,true)
        }
    }
    private const val F = 900.0
    private const val RAD = PI/180
    private data class V(val x: Double, val y: Double, val z: Double) {
        operator fun plus(b: V)=V(x+b.x,y+b.y,z+b.z)
        operator fun minus(b: V)=V(x-b.x,y-b.y,z-b.z)
        operator fun times(k: Double)=V(x*k,y*k,z*k)
        fun dot(b: V)=x*b.x+y*b.y+z*b.z
        fun cross(b: V)=V(y*b.z-z*b.y,z*b.x-x*b.z,x*b.y-y*b.x)
        fun unit()=this*(1.0/sqrt(dot(this)).coerceAtLeast(1e-9))
    }
    private data class C(val r: Double,val g: Double,val b: Double,val a: Double=1.0) {
        fun mix(o: C,t: Double)=C(r+(o.r-r)*t,g+(o.g-g)*t,b+(o.b-b)*t,a+(o.a-a)*t)
        fun alpha(v: Double)=copy(a=v.coerceIn(0.0,1.0))
        fun shade(v: Double)=copy(r=r*v,g=g*v,b=b*v)
    }
    private fun rgb(r: Int,g: Int,b: Int)=C(r/255.0,g/255.0,b/255.0)
    private data class Palette(val ink:C,val silver:C,val edge:C,val shadow:C,val high:C,val glass:C,val deep:C)
    private val dark=Palette(rgb(204,230,247),rgb(220,239,255),rgb(149,201,235),rgb(40,82,116),rgb(245,251,255),rgb(103,159,199),rgb(21,42,62))
    private val day=Palette(rgb(28,61,88),rgb(41,81,112),rgb(30,72,108),rgb(56,95,130),rgb(255,255,255),rgb(104,151,185),rgb(103,132,157))
    private val half=(V(-.52,-.65,.78).unit()+V(0.0,0.0,1.0)).unit()
    private data class Ring(val r:Double,val w:Double,val a:Double,val b:Double,val alpha:Double,val metal:Boolean=false) { val full get()=b-a==360.0 }
    private fun r(r:Number,w:Number,a:Number,b:Number,alpha:Double,metal:Boolean=false)=Ring(r.toDouble(),w.toDouble(),a.toDouble(),b.toDouble(),alpha,metal)
    private val rings=listOf(
        r(55,1,0,360,.75),r(65,1.1,0,360,.42),r(77,1,0,360,.35),r(84,3,188,219,.98),r(84,2,50,114,.7),r(93,2,4,85,.68),r(99,1.3,0,360,.62),r(110,6,25,82,.57),r(110,4,173,231,.58),r(119,11,91,180,.97,true),r(128,1.2,0,360,.65),r(139,2.7,193,250,.87),r(145,1,0,360,.38),r(157,19,180,228,1.0,true),r(157,19,1,68,.94,true),r(157,7,282,300,.9,true),r(154,5,119,132,.85),r(177,1,0,360,.39),r(190,.9,0,360,.20),r(215,.9,196,300,.36),r(215,.9,8,151,.45),r(238,.8,230,292,.31),r(238,.8,24,116,.30))
    private val depths=doubleArrayOf(30.0,24.0,16.0,12.0,11.0,7.0,2.0,-4.0,-4.0,-10.0,-15.0,-19.0,-24.0,-30.0,-30.0,-30.0,-30.0,-39.0,-44.0,-53.0,-53.0,-61.0,-61.0)
    private data class Panel(val id:String,val side:Int,val front:Boolean,val z:Double,val pts:List<V>,val edge:Int,val faces:List<IntArray>)
    private fun panel(id:String,side:Int,front:Boolean,z:Int,edge:Int,vararg xy:Int):Panel {
        val points=xy.toList().chunked(2).map { V(it[0].toDouble(),it[1].toDouble(),0.0) }
        val sign=if(points.indices.sumOf { i -> points[i].x*points[(i+1)%points.size].y-points[i].y*points[(i+1)%points.size].x }>=0) 1 else -1
        fun area(a:Int,b:Int,c:Int)=(points[b]-points[a]).cross(points[c]-points[a]).z*sign
        val ids=points.indices.toMutableList(); val out=mutableListOf<IntArray>()
        while(ids.size>3) {
            val i=ids.indices.firstOrNull { i -> val a=ids[(i+ids.size-1)%ids.size];val b=ids[i];val c=ids[(i+1)%ids.size]
                area(a,b,c)>1e-5 && ids.none { j -> j!=a&&j!=b&&j!=c&&area(a,b,j)>=-1e-5&&area(b,c,j)>=-1e-5&&area(c,a,j)>=-1e-5 } } ?: error("Invalid panel topology: $id")
            out.add(intArrayOf(ids[(i+ids.size-1)%ids.size],ids[i],ids[(i+1)%ids.size]));ids.removeAt(i)
        }
        out.add(ids.toIntArray());return Panel(id,side,front,z.toDouble(),points,edge,out)
    }
    private val panels=listOf(
        panel("rear-top",1,false,-55,0,0,-184,102,-249,102,-106,0,-167),
        panel("rear-left",-1,false,-64,3,-198,-158,-198,17,-80,82,-80,-93),
        panel("rear-bottom",-1,false,-52,1,-92,52,-92,188,0,242,0,113),
        panel("rear-right",1,false,-48,1,80,-89,211,-16,211,100,80,175),
        panel("left-slab",-1,true,16,0,-205,-93,-42,-184,0,-160,0,0,-205,110),
        panel("top-right",1,true,22,2,0,-167,36,-184,229,-73,197,-53,0,-160),
        panel("right-slab",1,true,18,0,229,-73,229,80,0,214,0,174,197,59,197,-53),
        panel("lower-left",-1,true,24,1,-205,0,-205,110,0,224,0,174,-175,75,-175,0),
        panel("lower-left-wing",-1,true,24,0,-242,-26,-205,-46,-205,0,-242,0),
        panel("diagonal-left",-1,true,28,1,-205,-93,0,-210,0,-160,-153,-72,-153,26,-205,55),
        panel("lower-right",1,true,24,0,0,174,197,59,197,99,0,214))
    private fun lift(x:Double,y:Double,z:Double)=V(x*(F-z)/F,y*(F-z)/F,z)
    // A continuous projected coating, independent of the panel triangulation.
    // Reflection lies inside the projected panel face, never on the background.
    // The first reference used clipped 10/4/2-unit edge highlights; smooth
    // their transitions so a small native raster does not turn them into stripes.
    private data class EdgeReflection(val x:Double,val y:Double,val ux:Double,val uy:Double,
                                      val length:Double,val light:Boolean,val color:C,val rim:C) {
        fun alpha(px:Double,py:Double):Double {
            val dx=px-x;val dy=py-y
            val along=(dx*ux+dy*uy)/length
            if(along<0.0||along>1.0)return 0.0
            val distance=abs(dx*uy-dy*ux)
            if(distance>=5.0)return 0.0
            fun fade(width:Double):Double {
                val t=(1-distance/width).coerceIn(0.0,1.0)
                return t*t*(3-2*t)
            }
            val peak=if(along<.45).15+(.88-.15)*along/.45 else .88+(.23-.88)*(along-.45)/.55
            val broad=(if(light).28 else .10)*fade(5.0)
            val shoulder=(if(light).26 else .22)*fade(if(light)2.8 else 2.0)
            val highlight=peak*fade(1.0)
            return 1-(1-broad)*(1-shoulder)*(1-highlight)
        }
        // A white crest alone disappears on a white surface. Pair the narrow
        // specular crest with a darker reflected shoulder inside the same face.
        fun colorAt(px:Double,py:Double):C {
            if(!light)return color
            val distance=abs((px-x)*uy-(py-y)*ux)
            val t=(1-distance/1.25).coerceIn(0.0,1.0)
            return rim.mix(color,t*t*(3-2*t))
        }
    }
    private data class Coating(val x:Double,val y:Double,val dx:Double,val dy:Double,val front:Boolean,
                               val reflection:EdgeReflection?=null, val lightSurface:Boolean=false) {
        fun alpha(px:Double,py:Double):Double {
            val t=((px-x)*dx+(py-y)*dy).coerceIn(0.0,1.0)
            // On white surfaces, the original translucent rear planes nearly
            // disappear. Strengthen only the material coating, not its geometry.
            val start=if(front) (if(lightSurface).40 else .27) else (if(lightSurface).22 else .12)
            val shoulder=if(front) (if(lightSurface).18 else .11) else (if(lightSurface).115 else .06)
            return when {
                t<.16 -> start+(shoulder-start)*t/.16
                t<.68 -> shoulder+(.025-shoulder)*(t-.16)/.52
                else -> .025+(.09-.025)*(t-.68)/.32
            }
        }
    }
    private data class Tri(val a:V,val b:V,val c:V,val ca:C,val cb:C,val cc:C,val solid:Boolean,
                           val coating:Coating?=null) { val depth get()=(a.z+b.z+c.z)/3 }
    private fun scene(light:Boolean, request:Double, signal:Signal, compact:Boolean, sweep:Double, playback:Double):List<Tri> {
        val q=request.takeIf{it.isFinite()}?.coerceIn(0.0,1.0)?:0.0
        val l=signal.left.takeIf{it.isFinite()}?.coerceIn(0.0,1.0)?:0.0
        val r=signal.right.takeIf{it.isFinite()}?.coerceIn(0.0,1.0)?:0.0
        val flow=sweep.takeIf{it.isFinite()}?.coerceIn(-1.0,1.0)?:0.0
        val output=playback.takeIf{it.isFinite()}?.coerceIn(0.0,1.0)?:0.0
        val p=if(light)day else dark;val solid=ArrayList<Tri>();val translucent=ArrayList<Tri>()
        fun tri(a:V,b:V,c:V,ca:C,cb:C=ca,cc:C=ca,opaque:Boolean=false,coating:Coating?=null){(if(opaque)solid else translucent).add(Tri(a,b,c,ca,cb,cc,opaque,coating))}
        fun quad(a:V,b:V,c:V,d:V,ca:C,cb:C=ca,cc:C=ca,cd:C=ca,opaque:Boolean=false){tri(a,b,c,ca,cb,cc,opaque);tri(a,c,d,ca,cc,cd,opaque)}
        fun strip(a:V,b:V,w:Double,c:C){val d=b-a;val h=hypot(d.x,d.y);if(h<1e-8)return;val off=V(-d.y*w/(2*h),d.x*w/(2*h),0.0);quad(a+off,a-off,b-off,b+off,c)}
        // Band-specific movement preserves the same idle geometry. Frequency
        // peaks are not model progress, physical direction or speech detection.
        fun band(v:Double)=if(v.isFinite())v.coerceIn(0.0,1.0)else 0.0
        val lb=if(l>0)signal.leftBands else EdithSpectrum.Bands()
        val rb=if(r>0)signal.rightBands else EdithSpectrum.Bands()
        val low=band(lb.low)+band(rb.low)
        val mid=band(lb.mid)+band(rb.mid)
        val high=band(lb.high)-band(rb.high)
        // Counter-rotation for pending requests; a gentler coherent sweep and
        // outward alignment for actual speech playback. Idle geometry is exact.
        val move=doubleArrayOf(low*1.8+flow*(2.8-1.6*output),
            q*4.8+(l+r)*4.5+mid*2.4+flow*(-4.2+6.6*output),
            -q*7.5+(l-r)*8.2+high*3.0+flow*(5.6-2.4*output))
        fun ring(a:Ring,k:Int,under:Boolean=false) {
            val radius=a.r+(if(a.full)0.0 else sign(a.r-110)*q*1.6+output*1.4)
            val shift=if(a.full)0.0 else move[if(a.r<100)0 else if(a.r<140)1 else 2]
            val start=(a.a+shift)*RAD;val end=(a.b+shift)*RAD;val z=depths[k]
            val w=if(compact)max(a.w,if(a.metal)14.0 else 5.0)else a.w
            val metal=a.metal&&!under;val bev=min(w*.16,1.35)
            val section=if(metal)listOf(radius-w/2 to z-5,radius-w/2 to z-bev,radius-w/2+bev to z,radius+w/2-bev to z,radius+w/2 to z-bev,radius+w/2 to z-5)else if(under)listOf(0.0,.22,.80,1.0).map{radius-w/2+w*it to z}
                else listOf(radius-w/2 to z,radius+w/2 to z)
            val n=max(3,ceil((end-start)/(if(compact).12 else if(under).075 else .035)).toInt())
            fun vertices(t:Double)=section.map{(rr,zz)->lift(rr*cos(t),rr*sin(t),zz)}
            // Directional metal reflection from the first optical reference.
            val ax=cos(start);val ay=sin(start)
            val bx=cos(end)-ax;val by=sin(end)-ay
            val chord=(bx*bx+by*by).coerceAtLeast(1e-9)
            fun base(t:Double):C {
                if(!metal)return if(under)p.deep else p.ink
                val f=(((cos(t)-ax)*bx+(sin(t)-ay)*by)/chord).coerceIn(0.0,1.0)
                val c0=if(light)p.shadow else p.high
                val c1=if(light)p.deep else p.high
                val c2=if(light)p.edge else p.silver
                val c3=if(light)p.shadow else p.glass
                return when{
                    f<.22 -> c0.mix(c1,f/.22)
                    f<.70 -> c1.mix(c2,(f-.22)/.48)
                    else -> c2.mix(c3,(f-.70)/.30)
                }
            }
            val well=if(under) {
                // On the white Home surface the same translucent recess loses depth.
                // Increase only the day-side well contrast; preserve the aperture,
                // geometry, metal highlights and night material recipe.
                val recess = if(light) p.shadow.mix(p.deep,.35) else p.deep
                val opacity = if(light) (a.alpha*1.25).coerceAtMost(1.0) else a.alpha
                listOf(recess.alpha(opacity*.6),recess.alpha(opacity),
                    p.glass.alpha(if(light).12 else .09),recess.alpha(if(light).23 else .18))
            }else emptyList()
            var before=vertices(start)
            for(i in 1..n){val t=start+(end-start)*i/n;val prev=start+(end-start)*(i-1)/n;val next=vertices(t)
                for(j in 0 until section.lastIndex){val spec=abs((before[j+1]-before[j]).cross(next[j+1]-before[j]).unit().dot(half)).pow(16);val bevel=j==1||j==3
                    val fac=if(!metal||j==2)1.0 else if(bevel).83+.17*spec else .36+.20*spec
                    // Day bevels retain a darker base away from the light and a
                    // more directional crest; keep night metal exactly unchanged.
                    val crest=if(metal&&bevel) { if(light).10+.60*spec else .23+.25*spec } else 0.0
                    fun tint(t:Double)=base(t).mix(p.high,crest).shade(fac).alpha(if(metal)1.0 else a.alpha)
                    if(under)quad(before[j],before[j+1],next[j+1],next[j],well[j],well[j+1],well[j+1],well[j])
                    else quad(before[j],before[j+1],next[j+1],next[j],tint(prev),tint(prev),tint(t),tint(t),metal)
                };before=next
            }
            if(metal&&!a.full)for(t in listOf(start,end)){val v=vertices(t);quad(v[0],v[5],v[4],v[1],p.shadow.alpha(.8),opaque=true)}
        }
        if(!compact)listOf(r(149,56,0,360,.28),r(106,25,0,360,.27),r(72,19,0,360,.34)).forEach{ring(it,4,true)}
        rings.forEachIndexed { k,a -> if(!compact||k in setOf(5,9,13,14,17))ring(a,k) }
        panels.forEach { b ->
            if(compact&&b.id !in setOf("left-slab","right-slab","top-right","lower-left"))return@forEach
            val a=if(b.side<0)l else r
            val bands=if(b.side<0)lb else rb
            val spectral=band(when { b.id.contains("top") -> bands.high; b.id.contains("bottom") || b.id.contains("lower") -> bands.low; else -> bands.mid })
            val sx=b.side*(if(b.front).23 else .14);val sy=if(b.id.contains("top"))-.10 else .07
            val h=b.side*(.115*a+.05*q+.065*spectral)*(if(b.front)1.0 else .6);val cs=cos(h);val sn=sin(h);val offset=b.side*(9.5*a-5.2*q+2.5*spectral+output*(3.8+1.2*flow))
            val normal=V(-sx*cs+sn,-sy,sx*sn+cs).unit()
            val pts=b.pts.map { t -> val k=sx*t.x+sy*t.y;val z=(b.z+k)/(1+k/F);val v=lift(t.x,t.y,z);val dx=v.x-b.side*90;V(dx*cs+(z-b.z)*sn+b.side*90+offset,v.y*(1+.012*a-.008*q),-dx*sn+(z-b.z)*cs+b.z+15*a) }
            val back=pts.map{it-normal*3.5};val shine=max(0.0,normal.dot(half)).pow(20)
            fun projected(v:V)=v*(1/(1-v.z/F))
            val A=projected(pts[b.edge]);val B=projected(pts[(b.edge+1)%pts.size])
            val E=projected(pts[(b.edge+2)%pts.size]);val M=(A+B)*.5
            val dx=E.x-M.x;val dy=E.y-M.y;val length=(dx*dx+dy*dy).coerceAtLeast(1.0)
            val ex=B.x-A.x;val ey=B.y-A.y;val edgeLength=hypot(ex,ey)
            val reflection=if(!compact&&(b.front||b.id=="rear-top")&&edgeLength>1e-6)
                EdgeReflection(A.x,A.y,ex/edgeLength,ey/edgeLength,edgeLength,light,if(light)p.high else p.silver,p.shadow)
                else null
            val coating=Coating(M.x,M.y,dx/length,dy/length,b.front,reflection,light)
            b.faces.forEach{ val x=pts[it[0]];val y=pts[it[1]];val z=pts[it[2]];tri(x,y,z,p.glass,coating=coating) }
            pts.indices.forEach { j -> val k=(j+1)%pts.size;quad(pts[j],pts[k],back[k],back[j],(if(j==b.edge)p.silver else p.shadow).alpha(if(j==b.edge).22+.27*shine else .085));strip(pts[j],pts[k],if(compact)5.5 else if(b.front).85 else .65,p.edge.alpha(if(b.front) { if(light).72 else .63 } else { if(light).38 else .26 }));if(j==b.edge&&(b.front||b.id=="rear-top"))strip(pts[j]+V(0.0,0.0,.15),pts[k]+V(0.0,0.0,.15),if(compact)6.0 else 1.05,(if(light)p.edge else p.high).alpha(if(compact).65+.23*shine else if(light).38 else .77)) }
        }
        ring(r(44.6,1.15,0,360,.84),0)
        if(!compact){ring(r(48.8,.8,12,174,.40),0);for(i in 0..71){if(i !in 5..20&&i !in 39..49&&i !in 57..68)continue;val a=i*5*RAD;val endRadius=167+(if(i%6==0)5.0 else 2.1);strip(lift(167*cos(a),167*sin(a),-31.0),lift(endRadius*cos(a),endRadius*sin(a),-31.0),.72,p.edge.alpha(if(light).34 else .26))}}
        translucent.sortBy{it.depth};return solid+translucent
    }
    /** Straight ARGB result; internal blending uses premultiplied channels.
     * The central aperture and background remain transparent on any native surface. */
    fun render(size:Int,light:Boolean,request:Double=0.0,signal:Signal=Signal(),compact:Boolean=false,
               antialiasStatic:Boolean=false,sweep:Double=0.0,playback:Double=0.0):IntArray {
        require(size in 32..480)
        // Only settled artwork uses 2x coverage. Live motion keeps its existing
        // raster budget. Resolve in premultiplied alpha, not straight RGB.
        if(!antialiasStatic || size>384) return raster(size,light,request,signal,compact,sweep,playback)
        val samples=raster(size*2,light,request,signal,compact,sweep,playback,includeGuides=false)
        val out=IntArray(size*size);val stride=size*2
        val u=size/570.0;val ink=if(light)day.ink else dark.ink
        for(y in 0 until size) for(x in 0 until size){
            val i=2*y*stride+2*x
            var a=0;var r=0;var g=0;var b=0
            for(k in 0..3){val c=samples[i+(k/2)*stride+k%2];val alpha=c ushr 24
                a+=alpha;r+=((c ushr 16) and 255)*alpha;g+=((c ushr 8) and 255)*alpha;b+=(c and 255)*alpha}
            if(a>0){val alpha=(a+2)/4
                if(alpha>0)out[y*size+x]=(alpha shl 24) or (((r+a/2)/a) shl 16) or (((g+a/2)/a) shl 8) or ((b+a/2)/a)}
            // Construction guides remain in output-pixel space. Do not make
            // them appear or change weight merely because coverage is sampled.
            if(!compact&&out[y*size+x]==0)out[y*size+x]=constructionGuide(x+.5-size/2.0,y+.5-size/2.0,u,ink)
        }
        return out
    }
    private fun constructionGuide(dx:Double,dy:Double,u:Double,ink:C):Int {
        fun byte(x:Double)=(x*255).roundToInt().coerceIn(0,255)
        return if((abs(dy)<max(.5,.375*u)&&abs(dx) in 48*u..265*u)||(abs(dx)<max(.5,.375*u)&&abs(dy) in 49*u..270*u))
            (92 shl 24) or (byte(ink.r) shl 16) or (byte(ink.g) shl 8) or byte(ink.b) else 0
    }
    private fun raster(size:Int,light:Boolean,request:Double,signal:Signal,compact:Boolean,sweep:Double,playback:Double,includeGuides:Boolean=true):IntArray {
        val tris=scene(light,request,signal,compact,sweep,playback);val u=size/570.0
        val rgba=FloatArray(size*size*4);val depth=FloatArray(size*size){Float.NEGATIVE_INFINITY}
        data class S(val x:Double,val y:Double,val z:Double,val inv:Double)
        fun project(v:V):S {val inv=1/(1-v.z/F);return S(size/2.0+v.x*u*inv,size/2.0+v.y*u*inv,v.z*inv,inv)}
        for(t in tris){val a=project(t.a);val b=project(t.b);val c=project(t.c);val den=(b.y-c.y)*(a.x-c.x)+(c.x-b.x)*(a.y-c.y);if(abs(den)<1e-7)continue
            val x0=max(0,floor(minOf(a.x,b.x,c.x)).toInt());val x1=min(size-1,ceil(maxOf(a.x,b.x,c.x)).toInt());val y0=max(0,floor(minOf(a.y,b.y,c.y)).toInt());val y1=min(size-1,ceil(maxOf(a.y,b.y,c.y)).toInt());val da=(b.y-c.y)/den;val db=(c.y-a.y)/den
            // Half-open edge coverage: adjacent triangles must not both blend
            // a shared sample (or leave a crack through floating-point drift).
            fun owns(p:S,q:S):Boolean {
                val dx=(q.x-p.x)*sign(den);val dy=(q.y-p.y)*sign(den)
                return dy>0 || (dy==0.0&&dx<0)
            }
            val ownL=owns(b,c);val ownM=owns(c,a);val ownN=owns(a,b)
            fun inside(v:Double,owned:Boolean)=v>1e-9||(v>=-1e-9&&owned)
            for(y in y0..y1){var l=((b.y-c.y)*(x0+.5-c.x)+(c.x-b.x)*(y+.5-c.y))/den;var m=((c.y-a.y)*(x0+.5-c.x)+(a.x-c.x)*(y+.5-c.y))/den
                for(x in x0..x1){val n=1-l-m;val k=y*size+x;val z=l*a.z+m*b.z+n*c.z
                    if(inside(l,ownL)&&inside(m,ownM)&&inside(n,ownN)&&z>=depth[k]-1e-5){
                        val inv=1/(l*a.inv+m*b.inv+n*c.inv);val A=l*a.inv*inv;val B=m*b.inv*inv;val C=n*c.inv*inv
                        val coating=t.coating
                        val px=(x+.5-size/2.0)/u;val py=(y+.5-size/2.0)/u
                        val al=if(t.solid)1.0 else (coating?.alpha(px,py) ?: (A*t.ca.a+B*t.cb.a+C*t.cc.a).coerceIn(0.0,1.0))
                        // Composite the reflection over its own glass before the
                        // panel is blended into the scene; it shares panel depth.
                        val reflection=coating?.reflection
                        val reflected=reflection?.alpha(px,py)?:0.0
                        val reflectedColor=if(reflected>0)reflection?.colorAt(px,py) else null
                        val base=al*(1-reflected)
                        val opacity=base+reflected
                        val j=k*4;val rem=(1-opacity).toFloat()
                        rgba[j]=((A*t.ca.r+B*t.cb.r+C*t.cc.r)*base+(reflectedColor?.r?:0.0)*reflected).toFloat()+rgba[j]*rem
                        rgba[j+1]=((A*t.ca.g+B*t.cb.g+C*t.cc.g)*base+(reflectedColor?.g?:0.0)*reflected).toFloat()+rgba[j+1]*rem
                        rgba[j+2]=((A*t.ca.b+B*t.cb.b+C*t.cc.b)*base+(reflectedColor?.b?:0.0)*reflected).toFloat()+rgba[j+2]*rem
                        rgba[j+3]=opacity.toFloat()+rgba[j+3]*rem;if(t.solid)depth[k]=z.toFloat()
                    };l+=da;m+=db
                }
            }
        }
        val out=IntArray(size*size);val hole=43.8*u;val ink=if(light)day.ink else dark.ink
        fun byte(x:Double)=(x*255).roundToInt().coerceIn(0,255)
        for(y in 0 until size)for(x in 0 until size){val k=y*size+x;val dx=x+.5-size/2.0;val dy=y+.5-size/2.0;if(dx*dx+dy*dy<hole*hole)continue;val j=k*4;val a=rgba[j+3].toDouble();if(a>0)out[k]=(byte(a) shl 24) or (byte(rgba[j]/a) shl 16) or (byte(rgba[j+1]/a) shl 8) or byte(rgba[j+2]/a)
            // Same restrained construction guides as the 03 front view, no telemetry.
            if(includeGuides&&!compact&&out[k]==0)out[k]=constructionGuide(dx,dy,u,ink)
        };return out
    }
}
