precision mediump float;
varying vec2 vTextureCoord;
uniform sampler2D sTexture;
uniform float uProgress;
vec4 fromC(vec2 uv){return texture2D(sTexture,vec2(clamp(uv.x,0.0,1.0)*0.5,clamp(uv.y,0.0,1.0)));}
vec4 toC(vec2 uv){return texture2D(sTexture,vec2(0.5+clamp(uv.x,0.0,1.0)*0.5,clamp(uv.y,0.0,1.0)));}

void main(){vec2 uv=clamp(vTextureCoord,0.0,1.0);float p=clamp(uProgress,0.0,1.0);if(p<=0.001){gl_FragColor=fromC(uv);return;}if(p>=0.999){gl_FragColor=toC(uv);return;}float edge=0.5+0.12*sin(uv.x*18.0)+0.025*sin(uv.x*73.0);float move=1.15*p*p;vec2 a=vec2(uv.x,uv.y-move);vec2 b=vec2(uv.x,uv.y+move);vec4 bg=toC(uv);float top=step(edge,a.y);float bot=1.0-step(edge,b.y);vec4 paper=mix(fromC(vec2(uv.x,clamp(a.y,0.0,1.0))),fromC(vec2(uv.x,clamp(b.y,0.0,1.0))),bot);float fiber=1.0-smoothstep(0.0,0.012,abs(uv.y-edge));gl_FragColor=mix(bg,paper,max(top,bot));gl_FragColor=mix(gl_FragColor,vec4(1.0,0.97,0.9,1.0),fiber*(1.0-p));}