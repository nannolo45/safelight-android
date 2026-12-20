const fs=require('fs');const {chromium}=require('playwright');
const src=fs.readFileSync(process.argv[2],'utf8');const cs=JSON.parse(fs.readFileSync(process.argv[3],'utf8'));
function sh(n){return src.match(new RegExp('private const val '+n+' = """([\\s\\S]*?)"""'))[1].replace(/#extension GL_OES_EGL_image_external_essl3 : require\n/,'').replace(/samplerExternalOES/g,'sampler2D');}
const S={VS:sh('VS'),DIFF:sh('DIFF_FS'),BOX:sh('DBOX_FS')};
(async()=>{const b=await chromium.launch({args:['--use-gl=swiftshader','--enable-unsafe-swiftshader']});const p=await b.newPage();
const res=[];for(const ENC of [0,1]){res.push(await p.evaluate(([S,cs,ENC])=>{
 const cv=document.createElement('canvas');const gl=cv.getContext('webgl2');if(!gl.getExtension('EXT_color_buffer_float'))return 'no float ext';
 function prog(fsrc){const mk=(t,s)=>{const o=gl.createShader(t);gl.shaderSource(o,s);gl.compileShader(o);if(!gl.getShaderParameter(o,gl.COMPILE_STATUS))throw gl.getShaderInfoLog(o);return o;};
  const pr=gl.createProgram();gl.attachShader(pr,mk(gl.VERTEX_SHADER,S.VS));gl.attachShader(pr,mk(gl.FRAGMENT_SHADER,fsrc));gl.linkProgram(pr);if(!gl.getProgramParameter(pr,gl.LINK_STATUS))throw gl.getProgramInfoLog(pr);return pr;}
 const pd=prog(S.DIFF),pb=prog(S.BOX);
 // same quad layout as FilmRenderer: x,y,u,v
 const q=new Float32Array([-1,-1,0,0, 1,-1,1,0, -1,1,0,1, 1,1,1,1]);const vb=gl.createBuffer();gl.bindBuffer(gl.ARRAY_BUFFER,vb);gl.bufferData(gl.ARRAY_BUFFER,q,gl.STATIC_DRAW);
 function quad(pr){const a=gl.getAttribLocation(pr,'aPos'),t=gl.getAttribLocation(pr,'aTex');gl.enableVertexAttribArray(a);gl.vertexAttribPointer(a,2,gl.FLOAT,false,16,0);if(t>=0){gl.enableVertexAttribArray(t);gl.vertexAttribPointer(t,2,gl.FLOAT,false,16,8);}}
 const W=cs.w,H=cs.h;const img=new Uint8Array(W*H*4);
 for(let i=0;i<W*H;i++){const v=cs.px[i];img[i*4]=(v>>16)&255;img[i*4+1]=(v>>8)&255;img[i*4+2]=v&255;img[i*4+3]=255;}
 // image row 0 = top; texture v=0 is row 0 → vRaw.y=0 maps to top row, consistent indexing below
 const cam=gl.createTexture();gl.bindTexture(gl.TEXTURE_2D,cam);gl.texImage2D(gl.TEXTURE_2D,0,gl.RGBA8,W,H,0,gl.RGBA,gl.UNSIGNED_BYTE,img);
 for(const k of [gl.TEXTURE_MIN_FILTER,gl.TEXTURE_MAG_FILTER])gl.texParameteri(gl.TEXTURE_2D,k,gl.LINEAR);
 gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_WRAP_S,gl.CLAMP_TO_EDGE);gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_WRAP_T,gl.CLAMP_TO_EDGE);
 const out=[];
 for(const c of cs.cases){const mw=c.mw,mh=c.mh;
  const tex=[],fbo=[];for(let i=0;i<2;i++){const t=gl.createTexture();gl.bindTexture(gl.TEXTURE_2D,t);if(ENC)gl.texImage2D(gl.TEXTURE_2D,0,gl.RGBA8,mw,mh,0,gl.RGBA,gl.UNSIGNED_BYTE,null);else gl.texImage2D(gl.TEXTURE_2D,0,gl.RGBA16F,mw,mh,0,gl.RGBA,gl.HALF_FLOAT,null);
   for(const k of [gl.TEXTURE_MIN_FILTER,gl.TEXTURE_MAG_FILTER])gl.texParameteri(gl.TEXTURE_2D,k,gl.LINEAR);gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_WRAP_S,gl.CLAMP_TO_EDGE);gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_WRAP_T,gl.CLAMP_TO_EDGE);
   const f=gl.createFramebuffer();gl.bindFramebuffer(gl.FRAMEBUFFER,f);gl.framebufferTexture2D(gl.FRAMEBUFFER,gl.COLOR_ATTACHMENT0,gl.TEXTURE_2D,t,0);tex.push(t);fbo.push(f);}
  const r={};
  for(const [key,rad] of [['a',c.ra],['b',c.rb]]){
   gl.bindFramebuffer(gl.FRAMEBUFFER,fbo[0]);gl.viewport(0,0,mw,mh);gl.useProgram(pd);quad(pd);
   gl.activeTexture(gl.TEXTURE0);gl.bindTexture(gl.TEXTURE_2D,cam);gl.uniform1i(gl.getUniformLocation(pd,'uCam'),0);
   gl.uniformMatrix4fv(gl.getUniformLocation(pd,'uTexMatrix'),false,new Float32Array([1,0,0,0,0,1,0,0,0,0,1,0,0,0,0,1]));
   gl.uniform1fv(gl.getUniformLocation(pd,'uCalCurve'),new Float32Array(17).fill(1));
   gl.uniformMatrix3fv(gl.getUniformLocation(pd,'uCal'),false,new Float32Array([1,0,0,0,1,0,0,0,1]));
   gl.uniform3f(gl.getUniformLocation(pd,'uWb'),cs.wb[0],cs.wb[1],cs.wb[2]);gl.uniform3f(gl.getUniformLocation(pd,'uFloor'),0,0,0);
   gl.uniform1i(gl.getUniformLocation(pd,'uHl'),1);gl.uniform1i(gl.getUniformLocation(pd,'uMist'),c.mist);gl.uniform1i(gl.getUniformLocation(pd,'uDecOn'),0);gl.uniform1i(gl.getUniformLocation(pd,'uEnc'),ENC);
   gl.uniform2f(gl.getUniformLocation(pd,'uCell'),0.25/mw,0.25/mh);gl.drawArrays(gl.TRIANGLE_STRIP,0,4);
   gl.useProgram(pb);quad(pb);gl.uniform1i(gl.getUniformLocation(pb,'uSrc'),0);gl.uniform1i(gl.getUniformLocation(pb,'uR'),rad);gl.uniform1i(gl.getUniformLocation(pb,'uEnc'),ENC);
   for(let it=0;it<3;it++)for(let dir=0;dir<2;dir++){gl.bindFramebuffer(gl.FRAMEBUFFER,fbo[dir==0?1:0]);gl.activeTexture(gl.TEXTURE0);gl.bindTexture(gl.TEXTURE_2D,tex[dir]);
    gl.uniform2f(gl.getUniformLocation(pb,'uStep'),dir==0?1/mw:0,dir==1?1/mh:0);gl.drawArrays(gl.TRIANGLE_STRIP,0,4);}
   gl.bindFramebuffer(gl.FRAMEBUFFER,fbo[0]);let px;if(ENC){px=new Uint8Array(mw*mh*4);gl.readPixels(0,0,mw,mh,gl.RGBA,gl.UNSIGNED_BYTE,px);}else{px=new Float32Array(mw*mh*4);gl.readPixels(0,0,mw,mh,gl.RGBA,gl.FLOAT,px);}
   if(ENC===undefined)return;let maxAbs=0,maxRef=0,sumErr=0,n=0,worst=null;
   for(let y=0;y<mh;y++)for(let x=0;x<mw;x++)for(let ch=0;ch<3;ch++){const g=ENC?16*(px[(y*mw+x)*4+ch]/255)**2:px[(y*mw+x)*4+ch];const ref=c[key][(y*mw+x)*3+ch];
    const d=Math.abs(g-ref);sumErr+=d;n++;maxRef=Math.max(maxRef,ref);const rel=d/Math.max(ref,0.02);if(rel>maxAbs){maxAbs=rel;worst=[x,y,ch,g,ref];}}
   r[key]={maxRel:+maxAbs.toFixed(4),meanAbs:+(sumErr/n).toFixed(5),maxRef,worst:worst.map(v=>+(+v).toFixed(4))};}
  out.push(r);}
 return out;},[S,cs,ENC]));}console.log(JSON.stringify(res));await b.close();})();
