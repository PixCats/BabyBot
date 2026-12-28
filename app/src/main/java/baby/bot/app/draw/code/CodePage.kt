package baby.bot.draw.code

/**
 * The sealed page a drawing program of the AI runs in.
 *
 * The program lives in a worker: it has no page, no network (content policy) and no way into the app, and it is
 * killed when it hangs. It thinks in 1200 x 900 or the [Size] in its first line; the real number of pixels is changed behind its back.
 */
internal object CodePage {
    const val W = 1200; const val H = 900; const val MAX = 120_000

    /** The size a program thinks in. It is written in its first line, so it stays with it through edits, chats and backups. */
    data class Size(val w: Int, val h: Int) {
        val ratio get() = w / h.toFloat()
        /** So wide is a picture of this shape with [area] pixels. */
        fun width(area: Int) = Math.sqrt(area.toDouble() * w / h).toInt()
        override fun toString() = "$w x $h"
    }
    private val MARK = Regex("^//@size (\\d{2,5})x(\\d{2,5})[^\\n]*\\n?")

    /** Any shape from 9:20 to 20:9, always about as many units as 1200 x 900. */
    fun shaped(w: Int, h: Int): Size {
        val r = (w / h.toDouble()).coerceIn(0.45, 2.22)
        fun even(x: Double) = (Math.round(x / 10) * 10).toInt()
        return Size(even(Math.sqrt(W * H * r)), even(Math.sqrt(W * H / r)))
    }
    /** "900x1200", "9:16" and the like, null if it is not a size. */
    fun parse(s: String?): Size? = s?.let { Regex("(\\d{1,5})\\s*[x×:*/]\\s*(\\d{1,5})").find(it) }?.let { val (a, b) = it.destructured; if (a.toInt() > 0 && b.toInt() > 0) shaped(a.toInt(), b.toInt()) else null }
    fun size(code: String): Size = MARK.find(code)?.let { shaped(maxOf(1, it.groupValues[1].toInt()), maxOf(1, it.groupValues[2].toInt())) } ?: Size(W, H)
    fun sized(code: String, s: Size): String { val c = MARK.replaceFirst(code, ""); return if (s == Size(W, H)) c else "//@size ${s.w}x${s.h}\n$c" }

    /** Out of ``` fences and the like. */
    fun clean(raw: String): String {
        val s = raw.trim(); val fence = Regex("```[a-zA-Z]*\\s*\\n([\\s\\S]*?)```").find(s)
        return (fence?.groupValues?.get(1) ?: s).replace("\r\n", "\n").trim()
    }

    /** A JavaScript string that may stand inside a script tag. */
    fun quote(s: String) = buildString {
        append('"')
        for (c in s) when {
            c == '"' || c == '\\' -> { append('\\'); append(c) }
            c == '\n' -> append("\\n")
            c < ' ' || c == '<' || c == '>' || c == '&' || c.code == 0x2028 || c.code == 0x2029 -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
        append('"')
    }

    // one line, so that line numbers of the program are easy: its first line is line 2
    private val BEFORE = """
        let __c=null,__k=1,__n=0,__seed=1,__t0=0,__from=0,__rest=false;
        Math.random=()=>{__seed=(__seed*1664525+1013904223)>>>0;return __seed/4294967296};
        self.window=self;self.document={createElement:()=>new OffscreenCanvas(300,150)};
        self.fetch=self.XMLHttpRequest=self.WebSocket=self.EventSource=self.WebTransport=self.importScripts=self.indexedDB=self.caches=self.Worker=self.BroadcastChannel=undefined;
        const __gl=[],__R=__H/__W;let __q=1,__pw=1200,__still=false,__heavy=1;
        function shader(src,o){return __shade(String(src),o||{})}
        const __draw=(function(){const postMessage=undefined,self=undefined;
    """.lines().joinToString("") { it.trim() } + "\n"

    // GLSL of the program, written like on Shadertoy; every shader has its own small GPU canvas and is compiled once
    private val AFTER = "\n;return typeof draw==='function'?draw:null})();const __end=+(/:(\\d+):\\d+/.exec(new Error().stack)||[0,1e9])[1];\n" + """
        function __make(src){if(__gl.length>=6)throw new Error('at most 6 different shaders (keep the GLSL text the same in every frame, pass numbers as uniforms)');
          const cv=new OffscreenCanvas(16,16),g=cv.getContext('webgl2',{alpha:true,premultipliedAlpha:false,antialias:false,depth:false,powerPreference:'high-performance'});if(!g)throw new Error('this phone cannot run shaders, use only the 2D context');
          const own=src.split('\n').map(l=>/^\s*(#version|precision\s)/.test(l)?'':l).join('\n'),toy=/\bmainImage\s*\(/.test(own);
          const has=n=>(new RegExp('\\buniform\\s+(?:(?:highp|mediump|lowp)\\s+)?(\\w+)[^;]*\\b'+n+'\\b').exec(own)||[])[1];
          const head='#version 300 es\nprecision highp float;precision highp int;uniform float bbAlpha;'+[['vec3','iResolution'],['float','iTime'],['float','iTimeDelta'],['int','iFrame'],['vec4','iMouse']].map(([k,n])=>has(n)?'':'uniform '+k+' '+n+';').join('')+(/\bout\s+vec4\s+\w+\s*;/.test(own)?'':'out vec4 fragColor;')+'\n';
          const tail=toy&&!/\bvoid\s+main\s*\(/.test(own)?'\nvoid main(){vec4 o=vec4(0,0,0,1);mainImage(o,gl_FragCoord.xy);fragColor=vec4(o.rgb,bbAlpha>.5?clamp(o.a,0.,1.):1.);}':'';
          const sh=(k,s)=>{const x=g.createShader(k);g.shaderSource(x,s);g.compileShader(x);if(!g.getShaderParameter(x,g.COMPILE_STATUS)){const m=(g.getShaderInfoLog(x)||'does not compile').split('\n').filter(l=>l.trim()).slice(0,3).map(l=>{const n=/ERROR: \d+:(\d+):\s*(.*)/.exec(l);return n?'GLSL line '+(n[1]-2)+' ['+(own.split('\n')[n[1]-3]||'').trim().slice(0,110)+'] '+n[2]:l}).join(' | ');throw new Error('shader: '+m)}return x};
          const p=g.createProgram();g.attachShader(p,sh(g.VERTEX_SHADER,'#version 300 es\nvoid main(){gl_Position=vec4(gl_VertexID==1?3.:-1.,gl_VertexID==2?3.:-1.,0,1);}'));g.attachShader(p,sh(g.FRAGMENT_SHADER,head+own+tail));g.linkProgram(p);
          if(!g.getProgramParameter(p,g.LINK_STATUS))throw new Error('shader: '+(g.getProgramInfoLog(p)||'does not link'));g.useProgram(p);
          const e={src,cv,g,p,u:{},cost:0,flat:has('iResolution')==='vec2',ff:has('iFrame')==='float'};return e}
        function __run(e,w,h,o,t,sync){const g=e.g,cv=e.cv;if(cv.width!==w||cv.height!==h){cv.width=w;cv.height=h}g.viewport(0,0,w,h);
          const at=n=>n in e.u?e.u[n]:(e.u[n]=g.getUniformLocation(e.p,n));
          if(e.flat)g.uniform2f(at('iResolution'),w,h);else g.uniform3f(at('iResolution'),w,h,1);g.uniform1f(at('iTime'),t);g.uniform1f(at('iTimeDelta'),1/30);if(e.ff)g.uniform1f(at('iFrame'),Math.round(t*30));else g.uniform1i(at('iFrame'),Math.round(t*30));g.uniform1f(at('bbAlpha'),o.alpha?1:0);
          for(const n in o){if(n==='alpha'||n==='scale')continue;const v=o[n],l=at(n);if(l===null)continue;const a=Array.isArray(v)||ArrayBuffer.isView(v)?Array.from(v):null;
            if(!a)g.uniform1f(l,+v);else if(a.length===2)g.uniform2fv(l,a);else if(a.length===3)g.uniform3fv(l,a);else if(a.length===4)g.uniform4fv(l,a);else g.uniform1fv(l,a)}
          if(sync&&h>160){g.enable(g.SCISSOR_TEST);const px=new Uint8Array(4);for(let y=0;y<h;y+=128){g.scissor(0,y,w,128);g.drawArrays(g.TRIANGLES,0,3);g.readPixels(0,y,1,1,g.RGBA,g.UNSIGNED_BYTE,px)}g.disable(g.SCISSOR_TEST)}
          else{g.drawArrays(g.TRIANGLES,0,3);if(sync)g.readPixels(0,0,1,1,g.RGBA,g.UNSIGNED_BYTE,new Uint8Array(4))}}
        function __shade(src,o){let e=__gl.find(x=>x.src===src);const t=globalThis.t,s=Math.min(1,Math.max(.05,o.scale||1));
          if(!e){e=__make(src);const time=(w,h)=>{let b=1e9;for(let i=0;i<3;i++){const n=performance.now();__run(e,w,h,o,t,true);b=Math.min(b,performance.now()-n)}return b};
            time(16,12);const idle=time(16,12);let ms=time(80,60)-idle,n=4800;if(ms<12){ms=time(320,240)-idle;n=76800}e.cost=Math.max(.02,ms)/n;__gl.push(e)}
          // as sharp as this GPU can do in about 24 ms a frame for all shaders together; a picture may take longer
          const full=__pw*s*__pw*__R*s,all=Math.max(e.cost*full,__gl.reduce((a,x)=>a+x.cost*(x.full||0),0)),want=Math.min(1,Math.sqrt((__still?3500:24)/all));e.full=full;
          if(!__still&&e.cost*320*240*s*s>__slow)throw new Error('the shader is too slow for this phone: about '+Math.round(e.cost*full)+' ms a frame. Far fewer raymarch steps and noise octaves, no loops inside loops, or draw it with a smaller scale');
          const q=__still?want:Math.max(.25,want*__q);if(!__still)__heavy=q;const w=Math.max(16,Math.round(__pw*s*q)),h=Math.max(12,Math.round(__pw*__R*s*q));
          __run(e,w,h,o,t,__still);if(e.g.isContextLost())throw new Error('the shader was too heavy and the GPU gave up');return e.cv}
        function __wrap(x,k){const o={k,n:0},s=x.save.bind(x),r=x.restore.bind(x),st=x.setTransform.bind(x);
          x.save=()=>{o.n++;s()};x.restore=()=>{if(o.n>0){o.n--;r()}};
          x.setTransform=(a,b,c,d,e,f)=>{if(a===undefined)st(o.k,0,0,o.k,0,0);else if(typeof a==='object')st(a);else st(a*o.k,b*o.k,c*o.k,d*o.k,e*o.k,f*o.k)};
          x.resetTransform=()=>st(o.k,0,0,o.k,0,0);
          o.paint=t=>{globalThis.t=globalThis.T=t;__seed=12345;s();st(1,0,0,1,0,0);x.clearRect(0,0,x.canvas.width,x.canvas.height);st(o.k,0,0,o.k,0,0);
            try{__draw(x,__W,__H,t)}finally{while(o.n>0){o.n--;r()}r()}};return o}
        function __err(e){const l=[...String(e&&e.stack||'').matchAll(/:(\d+):\d+\)?\s*$/gm)].map(m=>+m[1]).find(n=>n>1&&n<__end);postMessage({err:String(e&&e.message||e),line:l?l-1:0})}
        function __time(){return __from+(__rest?0:(performance.now()-__t0)/1000)}
        async function __pic(px,t){const v=new OffscreenCanvas(px,Math.round(px*__R)),x=v.getContext('2d'),b0=__pw;__still=true;__pw=px;try{__wrap(x,px/__W).paint(t)}finally{__still=false;__pw=b0}
          const b=await v.convertToBlob({type:'image/jpeg',quality:0.93});return new FileReaderSync().readAsDataURL(b)}
        function __small(v){const s=new OffscreenCanvas(40,30),x=s.getContext('2d');x.drawImage(v,0,0,40,30);return x.getImageData(0,0,40,30).data}
        onmessage=async m=>{const d=m.data;try{
          if(d.ping){postMessage({pong:1});return}
          if(!__draw)throw new Error('there is no function draw(c, W, H, t)');
          if(d.px){if(!__c){__from=d.from;__t0=performance.now()}const x=new OffscreenCanvas(d.px,Math.round(d.px*__R)).getContext('2d');__c=__wrap(x,d.px/__W);__c.v=x.canvas;__pw=d.px}
          if(d.slower){if(__gl.length&&__heavy>.3&&__q>.3){__q*=.75;postMessage({q:Math.round(__q*100)})}else if(__c&&__c.v.width*__c.v.height>2e5){const n=Math.round(__c.v.width*.75),x=new OffscreenCanvas(n,Math.round(n*__R)).getContext('2d'),v=x.canvas;__c=__wrap(x,n/__W);__c.v=v;__pw=n;postMessage({px:n})}}
          if(d.frame&&__c){__c.paint(__time());const b=__c.v.transferToImageBitmap();postMessage({bmp:b},[b])}
          if(d.pause!==undefined&&d.pause!==__rest){if(d.pause){__from=__time();__rest=true}else{__rest=false;__t0=performance.now()}}
          if(d.shot)postMessage({shot:await __pic(d.shot,__c?__time():d.t===undefined?2:d.t)});
          if(d.check){const cw=Math.round(Math.sqrt(48e4/__R)),v=new OffscreenCanvas(cw,Math.round(cw*__R)),x=v.getContext('2d'),w=__wrap(x,cw/__W);__pw=cw;let first=null,moves=false,blank=true,ms=0;
            for(const t of [0,0.7,2.5,6.1]){const s=performance.now();w.paint(t);x.getImageData(0,0,1,1);ms=performance.now()-s;const p=__small(v);
              for(let i=4;i<p.length;i++)if(Math.abs(p[i]-p[i%4])>6){blank=false;break}
              if(!first)first=p;else for(let i=0;i<p.length;i++)if(Math.abs(p[i]-first[i])>3){moves=true;break}}
            postMessage({done:1,blank,moves,ms:Math.round(ms),shaders:__gl.length,sharp:__gl.length?Math.round(100*Math.min(1,Math.sqrt(24/__gl.reduce((a,x)=>a+x.cost*x.full*2.5,0)))):100})}
        }catch(e){__err(e)}};
    """.trimIndent()

    /** Why a program did not get ready. A shader is mostly slow to BUILD, not to paint: without this models search for an endless loop that is not there. */
    fun tooLong(code: String): String = if ("shader(" !in code) "it takes too long: a loop that never ends, or far too many strokes"
        else "it takes too long, most likely to build the shader: the phone copies every function into every place that calls it, again and again inside loops. " +
            "Call heavy functions (terrain, noise, map) from fewer places, above all inside loops: work it out once, keep the result and pass it on"

    /** [calm]: only a still or a video is made of it, so every frame may take long. */
    fun html(code: String, px: Int, live: Boolean, from: Float = 0f, calm: Boolean = false): String = """<!doctype html><html><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline' blob:; worker-src blob:; style-src 'unsafe-inline'">
<meta name="viewport" content="width=device-width,initial-scale=1"><style>html,body{margin:0;height:100%;background:transparent;overflow:hidden}canvas{display:block;width:100%;height:100%}</style></head><body><canvas id="a"></canvas><script>
let s={frames:0,fps:0,px:0,err:'',line:0,done:0},shot='',asked=0,w=null,run=true,busy=false,last=0,sum=0,cnt=0,slow=0,out=null;
function end(e,l){if(!s.err){s.err=e;s.line=l||0}if(w)w.terminate();w=null}
function state(){return JSON.stringify(s)}
function rest(p){run=!p;if(w)w.postMessage({pause:p})}
function ask(px,t){shot='';if(w)w.postMessage({shot:px,t})}
// the page asks for every frame itself: an Android web view repaints for its own page, not for a worker
function tick(n){if(!w)return;requestAnimationFrame(tick);const gap=n-last;if(!run||busy||gap<30)return;last=n;busy=true;w.postMessage({frame:1});
if(gap<1000&&s.frames>12){sum+=gap;if(++cnt>=25){s.fps=Math.round(1000*cnt/sum);sum=cnt=0;slow=s.fps<17?slow+1:0;if(slow>1){slow=0;w.postMessage({slower:1})}}}}
function take(){const r=shot;shot='';return r}
try{w=new Worker(URL.createObjectURL(new Blob([${quote("const __W=${size(code).w},__H=${size(code).h},__slow=${if (calm) 2500 else 90};" + BEFORE + code + AFTER)}],{type:'text/javascript'})));
w.onerror=e=>{e.preventDefault();end(e.message||'it does not start',(e.lineno||1)-1)};
w.onmessage=m=>{const d=m.data;asked=0;if(d.err){end(d.err,d.line);return}if(d.bmp){out.transferFromImageBitmap(d.bmp);busy=false;s.frames++;return}if(d.shot)shot=d.shot;else for(const k in d)if(k!=='pong')s[k]=d[k]};
${if (live) "out=document.getElementById('a').getContext('bitmaprenderer');s.px=$px;w.postMessage({px:$px,from:$from});requestAnimationFrame(tick);" else "w.postMessage({check:1});"}
setInterval(()=>{if(!w)return;const n=performance.now();if(asked&&n-asked>${if (calm) 45000 else 7000})end('${tooLong(code)}');else if(!asked){asked=n;w.postMessage({ping:1})}},700)
}catch(e){end(String(e))}
</script></body></html>"""
}
