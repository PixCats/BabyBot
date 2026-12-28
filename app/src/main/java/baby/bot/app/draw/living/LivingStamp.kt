package baby.bot.draw.living

import android.opengl.GLES30
import baby.bot.draw.three.Compiler
import java.nio.ByteBuffer
import java.nio.ByteOrder

// ============================================================
// LivingEngine.stamp() as a GPU program: runs ONCE per drawing, straight
// into the number texture, so nothing is copied and it takes a moment
// instead of seconds. Same rules as stampRow() in LivingEngine - change
// both together (LivingView can compare them, see selfCheck there).
// ============================================================

internal object LivingStamp {

    /** Fills texture `tex` (R32UI, e.w x e.h) with the scene's numbers. Throws if this GPU can't. */
    fun draw(e: LivingEngine, tex: Int, compile: (String) -> Int) {
        val prog = compile(source(e)); val fb = IntArray(1); GLES30.glGenFramebuffers(1, fb, 0); val tab = IntArray(1); val made = e.skins.any { it != null }
        try {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fb[0])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
            check(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE) { "no R32UI target" }
            GLES30.glUseProgram(prog)
            val t = e.scene.things; val n = t.size
            if (n > 0) {
                fun v4(name: String, f: (Int) -> List<Float>) = GLES30.glUniform4fv(GLES30.glGetUniformLocation(prog, name), n, FloatArray(n * 4) { f(it / 4)[it % 4] }, 0)
                v4("A") { listOf(t[it].x, t[it].y, t[it].z, t[it].reach) }
                v4("B") { listOf(t[it].hw, t[it].hh, t[it].hd, t[it].shape.ordinal.toFloat()) }
                v4("C") { listOf(t[it].cy, t[it].sy, t[it].pattern.ordinal.toFloat(), e.blocks[it].n.toFloat()) }
                v4("R") { val a = e.axes[it]; listOf(a[3], a[4], a[5], e.blocks[it].at.toFloat()) }
                v4("U") { val a = e.axes[it]; listOf(a[6], a[7], a[8], 0f) }
            }
            val tr = e.scene.trees
            if (tr.isNotEmpty()) GLES30.glUniform4fv(GLES30.glGetUniformLocation(prog, "T"), tr.size, FloatArray(tr.size * 4) { val t1 = tr[it / 4]; when (it % 4) { 0 -> t1.x; 1 -> t1.z; 2 -> t1.h; else -> t1.r } }, 0)
            if (made) tables(e, prog, tab)
            GLES30.glViewport(0, 0, e.w, e.h)
            if (!made) { GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3); GLES30.glFinish() }
            else {
                // rays that walk take longer: small pieces, so Android never thinks the GPU hangs
                GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
                for (y in 0 until e.h step TILE) for (x in 0 until e.w step TILE) { GLES30.glScissor(x, y, TILE, TILE); GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3); GLES30.glFinish() }
                GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
            }
            val err = GLES30.glGetError(); check(err == GLES30.GL_NO_ERROR) { "GL error $err" }
        } finally {
            GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0); GLES30.glDeleteFramebuffers(1, fb, 0); GLES30.glDeleteProgram(prog)
            if (tab[0] != 0) GLES30.glDeleteTextures(1, tab, 0)
        }
    }
    private const val TILE = 1024
    private const val NEAR = "0.0004"      // Made.NEAR, written so that GLSL can read it
    private const val FAR = "0.004"
    private const val TW = 2048

    // the tables of all things the AI made, one after the other in one texture (only needed while stamping)
    private fun tables(e: LivingEngine, prog: Int, tab: IntArray) {
        val n = e.skins.size; val m0 = FloatArray(n * 4); val m1 = FloatArray(n * 4); val q = ArrayList<Float>(); var at = 0
        e.skins.forEachIndexed { i, s -> if (s != null) {
            m0[i * 4] = s.x0; m0[i * 4 + 1] = s.y0; m0[i * 4 + 2] = s.su; m0[i * 4 + 3] = s.sv
            m1[i * 4] = at.toFloat(); m1[i * 4 + 1] = s.gu.toFloat(); m1[i * 4 + 2] = s.gv.toFloat(); m1[i * 4 + 3] = (q.size / 2).toFloat(); at += s.table.size
            for (p in e.scene.things[i].made!!.paints) { q += p.weave.ordinal.toFloat(); q += p.scale }
        } }
        val rows = (at + TW - 1) / TW; val b = ByteBuffer.allocateDirect(rows * TW * 4).order(ByteOrder.nativeOrder()); val ints = b.asIntBuffer(); for (s in e.skins) if (s != null) ints.put(s.table)
        GLES30.glGenTextures(1, tab, 0); GLES30.glActiveTexture(GLES30.GL_TEXTURE2); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tab[0])
        for (k in intArrayOf(GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_TEXTURE_MAG_FILTER)) GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, k, GLES30.GL_NEAREST)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R32UI, TW, rows, 0, GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_INT, b)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "TAB"), 2)
        GLES30.glUniform4fv(GLES30.glGetUniformLocation(prog, "M0"), n, m0, 0); GLES30.glUniform4fv(GLES30.glGetUniformLocation(prog, "M1"), n, m1, 0)
        GLES30.glUniform2fv(GLES30.glGetUniformLocation(prog, "Q"), q.size / 2, q.toFloatArray(), 0)
    }

    private fun source(e: LivingEngine): String {
        val s = e.scene
        val ground = when (s.ground) {
            Ground.GRASS -> "fbm(vec2(px*34.*near,pz*9.*near),4)"
            Ground.STONE -> "fbm(vec2(px,pz)*3.,5)"
            Ground.SNOW -> "fbm(vec2(px,pz)*1.5,3)"
            else -> "fbm(vec2(px,pz)*7.,4)"
        }
        fun arr(a: FloatArray) = "float[${a.size}](${a.joinToString(",")})"
        val rock = s.hills == Hills.MOUNTAINS
        val tree = when (s.treeKind) {
            TreeKind.PINE -> "float tier=fract(v*6.5),half_=t.w*(1.03-v)*(1.05-.5*tier)*(.75+.5*g);if(v>.1&&v<1.&&abs(x)<half_){leaf=1;nx=x/half_;ny=.65-.6*tier;}else if(v<.14&&abs(x)<t.z*.022)nx=x/(t.z*.022);else return -1;"
            TreeKind.ROUND -> "float ry=t.z*.34,u=x/t.w,w=(y-t.z*.66)/ry,q=sqrt(u*u+w*w);if(q<.72+.42*fbm(vec2(x*3.4/t.z*3.+t.x*7.,y*3.4/t.z*3.+t.y),3)){leaf=1;nx=u*.75+(g-.5)*.9;ny=.5+w*.45+(g-.5)*.5;}else if(v<.5&&abs(x)<t.z*.03)nx=x/(t.z*.03);else return -1;"
            TreeKind.PALM -> "float P[16]=${arr(LivingEngine.PALM)};float lean=t.w*.35*(hash(ivec2(int(t.x*100.),5))>.5?1.:-1.),cx=x-lean*v*v,th=t.z*(.026-.01*v),qx=x-lean*.76,qy=y-t.z*.87;" +
                "for(int i=0;i<8;i++){float c=P[i*2]*t.w,s=qx/c;if(s<=0.||s>=1.)continue;float yc=t.w*(P[i*2+1]*s-1.15*s*s),th2=t.w*.30*(1.-s)*(.35+.65*min(s,.3)/.3)*(.35+.65*fract(s*11.+float(i)*.37));" +
                "if(qy<yc+t.w*.015&&qy>yc-th2){leaf=1;nx=(c>0.?.6:-.6)*s;ny=.75-.6*(yc-qy)/max(1e-4,th2);break;}}if(leaf==0){if(v<.87&&abs(cx)<th)nx=cx/th;else return -1;}"
            TreeKind.DEAD -> "float P[${LivingEngine.DEAD.size}]=${arr(LivingEngine.DEAD)};float m=hash(ivec2(int(t.x*100.),5))>.5?1.:-1.,qx=(x*m+t.z*.018*sin(v*9.+t.x*7.))/t.z,near=1.;" +
                "for(int i=0;i<${LivingEngine.DEAD.size / 6};i++){vec2 a=vec2(P[i*6],P[i*6+1]),b=vec2(P[i*6+2],P[i*6+3])-a,q=vec2(qx,v)-a;float s=clamp(dot(q,b)/dot(b,b),0.,1.);vec2 e=q-b*s;float d=length(e)/mix(P[i*6+4],P[i*6+5],s);" +
                "if(d<near){near=d;nx=(e.x*b.y-e.y*b.x>0.?d:-d)*m;}}if(near>=1.)return -1;"
        }
        // things the AI made: its shapes come from the 3D engine's compiler, as GPU code
        val own = s.things.indices.filter { s.things[it].made != null }; val paints = own.sumOf { s.things[it].made!!.paints.size }
        val shapes = if (own.isEmpty()) "" else Compiler.shapes(own.map { s.things[it].made!!.sdf }, "own")
        val madeHit = if (own.isEmpty()) "" else "else if(shape==${Shape.MADE.ordinal}){vec3 m=vec3(l.xy,-l.z),v=vec3(e.xy,-e.z);t=1e-3;float t1=1e9;for(int j=0;j<3;j++){float w=abs(v[j])<1e-9?1e-9:v[j],a=(-h[j]-m[j])/w,b=(h[j]-m[j])/w;t=max(t,min(a,b));t1=min(t1,max(a,b));}" +
            "if(t1<=t)return -1.;float len=length(v),g=1.;bool ok=false;for(int j=0;j<${Made.STEPS};j++){g=made(i,m+v*t).x;if(g<${NEAR}*t){ok=true;break;}t+=g/len;if(t>t1)return -1.;}if(!ok&&g>=${FAR}*t)return -1.;}"
        val madeCode = if (own.isEmpty()) "" else """
uniform highp usampler2D TAB; uniform vec4 M0[N],M1[N]; uniform vec2 Q[$paints];
vec2 made(int i,vec3 p){${own.mapIndexed { j, i -> "if(i==$i)return own$j(p);" }.joinToString("")}return vec2(1e9,0);}
"""
        val madeId = if (own.isEmpty()) "" else """
int weave(int w,vec3 p,vec3 n,float sc,float d3){
  if(w==0)return 0;vec3 a=abs(n);bool top=a.y>max(a.x,a.z),side=!top&&a.x>a.z;float u=(side?p.z:p.x)/sc,v=(top?p.z:p.y)/sc;bool r;
  if(w==1)r=fract(v)<.5;
  else if(w==2)r=fract((floor(u)+floor(v))*.5)<.25;
  else if(w==3){vec2 q=fract(vec2(u,v))-.5;r=dot(q,q)>.08;}
  else if(w==4){float k=v*2.;r=fract(u+.5*fract(floor(k)*.5)*2.)>.05&&fract(k)>.1;}
  else if(w==5){float k=v*1.6,x=fract(u+fract(floor(k)*.5))-.5,y=1.-fract(k);r=sqrt(x*x*2.2+y*y*.62)<.74;}
  else if(w==6)r=fract(u)>.05&&fbm(vec2(u*6.,v*.7+floor(u)*7.),3)>.26+.2*d3;
  else r=fbm(vec2(u*1.6+20.,v*1.6+20.),4)>.36+.16*d3;
  return r?1:0;
}
int madeId(ivec2 px,int i,float t,vec3 d,float d1,float d2,float d3){
  vec3 r=vec3(0,CY,CZ)+d*t-A[i].xyz;float cy=C[i].x,sy=C[i].y,e=${"%.6f".format(java.util.Locale.US, Made.SLOPE)}*t;vec3 m=vec3(r.x*cy-r.z*sy,r.y,-(r.x*sy+r.z*cy));const vec2 k=vec2(1,-1);
  int pa=max(0,int(made(i,m).y+.5));vec3 n=normalize(k.xyy*made(i,m+k.xyy*e).x+k.yyx*made(i,m+k.yyx*e).x+k.yxy*made(i,m+k.yxy*e).x+k.xxx*made(i,m+k.xxx*e).x),w=vec3(n.x*cy-n.z*sy,n.y,-n.x*sy-n.z*cy);
  ivec4 M=ivec4(M1[i]);vec2 c=(d.xy-M0[i].xy)*M0[i].zw,z=vec2(dot(w,R[i].xyz),dot(w,U[i].xyz))*.5+.5;
  int at=M.x+((pa*M.z+cell(c.y,M.z,d2))*M.y+cell(c.x,M.y,d1))*${Made.NN}+cell(z.y,${Made.N},ign(vec2(px)+vec2(71.9,5.3)))*${Made.N}+cell(z.x,${Made.N},ign(vec2(px)+vec2(12.7,33.1)));
  vec2 q=Q[M.w+pa];return int(R[i].w)+int(texelFetch(TAB,ivec2(at%$TW,at/$TW),0).r)+weave(int(q.x),m+B[i].xyz,n,q.y,d3);
}
"""
        return """#version 300 es
precision highp float; precision highp int; precision highp usampler2D;
out uint o;
$shapes
#define N ${s.things.size}
#define TAU 6.2831855
#define NT ${s.trees.size}
uniform vec4 T[${maxOf(1, s.trees.size)}];
uniform vec4 A[${maxOf(1, s.things.size)}],B[${maxOf(1, s.things.size)}],C[${maxOf(1, s.things.size)}],R[${maxOf(1, s.things.size)}],U[${maxOf(1, s.things.size)}];
const float W=${e.w}.,H=${e.h}.,F=${e.f},HZ=${e.hz},CY=${e.camY},CZ=${e.camZ},SEED=${s.seed}.,CLOUDS=${s.clouds};
float hash(ivec2 p){uint k=uint(p.x)*374761393u+uint(p.y)*668265263u+uint(${s.seed})*1442695041u;k=(k^(k>>13u))*1274126177u;return float((k^(k>>16u))>>8u)/16777216.;}
float noise(vec2 p){vec2 q=floor(p),u=p-q;ivec2 i=ivec2(q);u=u*u*(3.-2.*u);float a=hash(i),b=hash(i+ivec2(1,0)),c=hash(i+ivec2(0,1)),d=hash(i+ivec2(1,1));return a+(b-a)*u.x+(c-a)*u.y+(a-b-c+d)*u.x*u.y;}
float fbm(vec2 p,int n){float s=0.,a=.5;for(int i=0;i<n;i++){s+=a*noise(p);p=p*2.03+vec2(17,9);a*=.5;}return s;}
float ign(vec2 p){return fract(52.9829189*fract(.06711056*p.x+.00583715*p.y));}
int cell(float v,int n,float d){return clamp(int(floor(v*float(n)+d-.5)),0,n-1);}
float n3(vec3 q,float s,vec2 o){return (noise(q.xy*s+o)+noise(q.yz*s+o+9.)+noise(q.zx*s+o+5.))/3.;}
float bumps(vec3 q,vec3 h,float s,vec2 o){return length(q)-1.+.9*(n3(q*h,s,o)-.5)+.35*(n3(q*h,s*2.7,o)-.5);}
float window(int i,int axis,vec3 q){
  if(axis==1)return -1.;vec3 h=B[i].xyz;float hf=axis==0?h.z:h.x,g=axis==0?q.z:q.x,a=(g/hf*.5+.5)*max(2.,floor(hf*2.5+.5)),b=(q.y/h.y*.5+.5)*max(2.,floor(h.y*2.+.5)),fu=fract(a),fv=fract(b);
  return fu<.24||fu>.76||fv<.28||fv>.8?-1.:hash(ivec2(int(floor(a))+axis*31+int(A[i].x*10.),int(floor(b))+int(A[i].z*10.)));
}
bool gap(int i,int axis,vec3 q){
  if(axis==1)return true;vec2 b=floor(q.xz*4.537)/4.537;
  float top=.34+.8*noise(b*.55+vec2(A[i].x*3.7+50.,A[i].z*2.9+50.))+.2*(noise(b*3.+vec2(70,90))-.5);if(q.y/B[i].y*.5+.5>top)return true;
  float g=axis==0?q.z:q.x;return noise(vec2(g*.9+A[i].x*5.+float(axis*7)+30.,q.y*.9+A[i].z+30.))>.76||window(i,axis,q)>.62;
}
${madeCode}float hit(int i,vec3 p,vec3 d,out int face,out vec3 q){
  face=0;q=vec3(0);vec3 r=p-A[i].xyz;float b0=dot(r,d),c0=dot(r,r),a0=dot(d,d),rc=A[i].w;
  if(b0*b0-a0*(c0-rc*rc)<0.)return -1.;
  float cy=C[i].x,sy=C[i].y;vec3 l=vec3(r.x*cy-r.z*sy,r.y,r.x*sy+r.z*cy),e=vec3(d.x*cy-d.z*sy,d.y,d.x*sy+d.z*cy),h=B[i].xyz;int shape=int(B[i].w);float t;
  if(shape==0){float k=b0*b0-a0*(c0-h.x*h.x);if(k<0.)return -1.;t=(-b0-sqrt(k))/a0;if(t<1e-3)return -1.;}
  else if(shape==1){
    int back=0;float t0=-1e9,t1=1e9;for(int j=0;j<3;j++){float v=e[j];if(abs(v)<1e-7)v=1e-7;float a=(-h[j]-l[j])/v,b=(h[j]-l[j])/v;if(min(a,b)>t0){t0=min(a,b);face=j;}if(max(a,b)<t1){t1=max(a,b);back=j;}}
    if(t1<=t0)return -1.;
    if(int(C[i].z)==${Pattern.RUIN.ordinal}){if(t0>=1e-3&&!gap(i,face,l+e*t0))t=t0;else if(t1>=1e-3&&!gap(i,back,l+e*t1)){t=t1;face=back==0?3:4;}else return -1.;}
    else{if(t0<1e-3)return -1.;t=t0;}
  }else if(shape==4){
    vec3 u=l/h,v=e/h;float a=dot(v,v),b=dot(u,v),k=b*b-a*(dot(u,u)-1.96);if(k<0.)return -1.;
    float end=(-b+sqrt(k))/a,st=.6/sqrt(a),s=h.y<h.x*.7?1.5/h.y:2.2/h.x;vec2 o2=vec2(A[i].x*3.+40.,A[i].z*3.+40.);t=max((-b-sqrt(k))/a,1e-3);bool ok=false;
    for(int j=0;j<72;j++){if(t>end)break;float g=bumps(u+v*t,h,s,o2);if(g<.004){ok=true;break;}t+=g*st;}
    if(!ok)return -1.;vec3 w=u+v*t;float g=bumps(w,h,s,o2);vec3 n=vec3(bumps(w+vec3(.02,0,0),h,s,o2)-g,bumps(w+vec3(0,.02,0),h,s,o2)-g,bumps(w+vec3(0,0,.02),h,s,o2)-g)/h;n/=max(1e-6,length(n));
    q=vec3(n.x*cy+n.z*sy,n.y,-n.x*sy+n.z*cy);return t;
  }$madeHit else{
    bool cone=shape==3;float best=1e9,k=cone?h.x/(2.*h.y):0.,r0=cone?(h.y-l.y)*k:h.x,rd=-e.y*k;
    float a=e.x*e.x+e.z*e.z-rd*rd,b=l.x*e.x+l.z*e.z-r0*rd,c=l.x*l.x+l.z*l.z-r0*r0,g=b*b-a*c;
    if(g>=0.&&abs(a)>1e-9)for(int s=0;s<2;s++){float v=(-b+(s==0?-1.:1.)*sqrt(g))/a,y=l.y+e.y*v;if(v>1e-3&&v<best&&abs(y)<=h.y){best=v;face=0;}}
    if(abs(e.y)>1e-7)for(int s=cone?1:0;s<2;s++){float v=((s==0?h.y:-h.y)-l.y)/e.y;vec2 z=l.xz+e.xz*v;if(v>1e-3&&v<best&&dot(z,z)<=h.x*h.x){best=v;face=1;}}
    if(best>1e8)return -1.;t=best;
  }
  q=l+e*t;return t;
}
${madeId}int thing(int i,float t,int face,vec3 p,vec3 d,float d1,float d2,float d3){
  vec3 h=B[i].xyz;int shape=int(B[i].w),n=int(C[i].w),at=int(R[i].w),pat=int(C[i].z);
  if(shape==0||shape==4){vec3 m=shape==4?p:(vec3(0,CY,CZ)+d*t-A[i].xyz)/h.x;return at+cell(dot(m,U[i].xyz)*.5+.5,n,d2)*n+cell(dot(m,R[i].xyz)*.5+.5,n,d1);}
  float u,v;vec2 g;int ax=face<3?face:(face-3)*2,mats=pat>=${Pattern.BUILDING.ordinal}?4:2;
  if(shape==1){u=ax==0?p.z/h.z:p.x/h.x;v=ax==1?p.z/h.z:p.y/h.y;g=vec2(ax==0?p.z:p.x,ax==1?p.z:p.y);}
  else if(face==1){u=p.x/h.x;v=p.z/h.x;g=p.xz;}
  else{u=atan(p.x,p.z)/3.14159265;v=p.y/h.y;g=vec2(u*3.*h.x,p.y);}
  float f9=float(face*9);int s=1;
  if(pat==${Pattern.WOOD.ordinal})s=fbm(vec2(g.x*2.5+f9,g.y*22.),3)>.32+.24*d3?1:0;
  else if(pat==${Pattern.STONE.ordinal})s=fbm(vec2(g.x*6.+f9,g.y*6.),4)>.30+.32*d3?1:0;
  else if(mats==4){float w=window(i,ax,p);s=w>=0.?(w>.5&&pat==${Pattern.BUILDING.ordinal}?3:2):fbm(vec2(g.x*1.7+f9,g.y*.8),4)>.26+.3*d3?1:0;}
  return at+((face*n+cell(v*.5+.5,n,d2))*n+cell(u*.5+.5,n,d1))*mats+s;
}
float ridged(vec2 p,int n){float s=0.,a=.5;for(int i=0;i<n;i++){s+=a*(1.-abs(2.*noise(p)-1.));p=p*2.03+vec2(17,9);a*=.5;}return s;}
float relief(float l,float x,float y){return ${if (rock) "ridged(vec2(x*7.+l*11.,y*9.),4)" else "fbm(vec2(x*9.+l*11.,y*16.),3)"};}
int hillId(vec3 d,float d1,float d2,float d3){
  float A1[3]=${arr(if (rock) LivingEngine.MA else LivingEngine.HA)};float F1[3]=${arr(if (rock) LivingEngine.MF else LivingEngine.HF)};
  for(int i=0;i<3;i++){
    float l=float(i),top=A1[i]*${if (rock) "max(.12,ridged(vec2(d.x*F1[i]+l*37.,l*5.3),5)*2.1-.75)" else "(.35+1.1*fbm(vec2(d.x*F1[i]+l*37.,l*5.3),2))"};
    if(d.y>=top)continue;
    float k=${if (rock) "11." else "6."},r0=relief(l,d.x,d.y),nx=clamp((r0-relief(l,d.x+.01,d.y))*k,-.9,.9),ny=clamp(${if (rock) ".4" else ".62"}+(r0-relief(l,d.x,d.y+.01))*k*.6,0.,1.);
    float line=${if (s.ground == Ground.SNOW) ".02" else ".11+.09*(r0-.5)"};
    int snow=${if (rock) "i>0&&d.y+.03*(d3-.5)+.03*(ny-.5)>line?1:0" else "0"};
    return ${e.oHill}+(((i*2+snow)*${e.hilH}+cell(d.y/top,${e.hilH},d3))*${e.hilV}+cell(ny,${e.hilV},d2))*${e.hilU}+cell(nx*.5+.5,${e.hilU},d1);
  }
  return -1;
}
int treeId(vec4 t,vec3 d,float d1,float d2,float d3){
  float far=t.y-CZ,x=d.x*far-t.x,y=CY+d.y*far;if(y<0.||y>t.z*1.12||abs(x)>t.w*1.35)return -1;
  float v=y/t.z,g=fbm(vec2(x*13.+t.x*5.,y*17.+t.y),3)*1.15,nx=0.,ny=.3;int leaf=0;
  $tree
  float dd=clamp(log(far/6.)/log(6.),0.,1.);int sh=g>.3+.4*d3?1:0;
  return ${e.oTree}+(((leaf*2+sh)*${e.treD}+cell(dd,${e.treD},d3))*${e.treV}+cell(clamp(ny,0.,1.),${e.treV},d2))*${e.treU}+cell(clamp(nx,-1.,1.)*.5+.5,${e.treU},d1);
}
int skyId(ivec2 p,vec3 d,float d1,float d2,float d3){
  float su=(float(p.x)+.5)/W,sv=1.-(float(p.y)+.5)/HZ,cl=0.;
  if(CLOUDS>0.){float n=fbm(vec2(d.x*3.2/(d.y+.22)+3.+SEED,1.6/(d.y+.22)),5);cl=smoothstep(.66-.44*CLOUDS,.94-.44*CLOUDS,n)*smoothstep(.02,.2,d.y)*2.;}
  ivec2 s=p/${e.k};
  if(cl<.3&&d.y>.05&&hash(s+ivec2(0,7777))>.9991)return ${e.oStar}+(cell(sv,${e.starV},.5)*${e.starU}+cell(su,${e.starU},.5))*${e.starP}+int(hash(s)*${e.starP}.);
  return ${e.oSky}+(min(2,int(floor(cl+d3)))*${e.skyV}+cell(sv,${e.skyV},d2))*${e.skyU}+cell(su,${e.skyU},d1);
}
int groundId(ivec2 p,vec3 d,float d1,float d2,float d3){
  float t=-CY/d.y,px=t*d.x,pz=CZ+t,off=-9.;
  ${if (s.water) "off=pz-${e.shore}-.5*sin(px*.45+.6)-.5*(fbm(vec2(px*.9,pz*.5),3)-.45);" else ""}
  if(off<-1.1){float near=1./(1.+t*.05),s=$ground;int g=s*.7+hash(p+ivec2(5,3))*.3>.36+.24*d3?1:0;
    return ${e.oGnd}+(cell(sqrt(clamp((float(p.y)+.5-HZ)/(H-HZ),0.,1.)),${e.gndV},d2)*${e.gndU}+cell((float(p.x)+.5)/W,${e.gndU},d1))*2+g;}
  if(off<1.5)return ${e.oFoam}+cell((off+1.1)/2.6,${e.foamD},d1)*${e.foamK}+clamp(int(floor((fbm(vec2(px*5.,pz*9.),4)-.25)*2.*${e.foamK}.+d2-.5)),0,${e.foamK - 1});
  float lt=log(t),a=fbm(vec2(px*.35,lt*7.),3),b=fbm(vec2(px*.8+40.,lt*15.),3),xs=px/sqrt(t);
  float pa=fract((lt*30.+xs*1.3+a*13.)/TAU),pb=fract((lt*47.-xs*3.1+b*15.)/TAU);
  float D[4]=float[4](${e.dist.joinToString(",")});int k=0;for(int j=0;j<3;j++)if(k==j&&t>D[j+1])k++;
  if(k<3&&(lt-log(D[k]))/(log(D[k+1])-log(D[k]))>d3)k++;
  return ${e.oWater}+((k*${e.watX}+cell((float(p.x)+.5)/W,${e.watX},d1))*${e.watB}+int(floor(pb*${e.watB}.+d2))%${e.watB})*${e.watA}+int(floor(pa*${e.watA}.+d1))%${e.watA};
}
void main(){
  ivec2 p=ivec2(gl_FragCoord.xy);vec3 d=vec3((float(p.x)+.5-W/2.)/F,(HZ-float(p.y)-.5)/F,1);
  float d1=ign(vec2(p)),d2=ign(vec2(p)+vec2(47.3,91.7)),d3=hash(p),best=d.y<0.?-CY/d.y:1e9;int which=-1,bf=0;vec3 bq=vec3(0);
  for(int i=0;i<N;i++){int fc;vec3 q;float t=hit(i,vec3(0,CY,CZ),d,fc,q);if(t>0.&&t<best){best=t;which=i;bf=fc;bq=q;}}
  int id=-1;for(int i=0;i<NT;i++){float far=T[i].y-CZ;if(far<best){int k=treeId(T[i],d,d1,d2,d3);if(k>=0){id=k;best=far;}}}
  ${if (s.hills != Hills.NONE) "if(id<0&&which<0&&d.y>=0.)id=hillId(d,d1,d2,d3);" else ""}
  ${if (own.isEmpty()) "" else "if(id<0&&which>=0&&int(B[which].w)==${Shape.MADE.ordinal})id=madeId(p,which,best,d,d1,d2,d3);"}
  if(id<0)id=which>=0?thing(which,best,bf,bq,d,d1,d2,d3):d.y>=0.?skyId(p,d,d1,d2,d3):groundId(p,d,d1,d2,d3);
  o=uint(clamp(id,0,${e.total - 1}));
}"""
    }
}
