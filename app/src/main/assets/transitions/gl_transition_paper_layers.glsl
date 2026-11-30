precision mediump float;
varying vec2 vTextureCoord;
uniform sampler2D sTexture;
uniform float uProgress;
vec4 fromC(vec2 uv){return texture2D(sTexture,vec2(clamp(uv.x,0.0,1.0)*0.5,clamp(uv.y,0.0,1.0)));}
vec4 toC(vec2 uv){return texture2D(sTexture,vec2(0.5+clamp(uv.x,0.0,1.0)*0.5,clamp(uv.y,0.0,1.0)));}

void main(){vec2 uv=clamp(vTextureCoord,0.0,1.0);float p=clamp(uProgress,0.0,1.0);if(p<=0.001){gl_FragColor=fromC(uv);return;}if(p>=0.999){gl_FragColor=toC(uv);return;}vec4 f=fromC(uv);vec4 t=toC(uv);float l=dot(t.rgb,vec3(0.299,0.587,0.114));float bands=floor(l*5.0)/5.0;float stagger=clamp(p*1.55-bands*0.72,0.0,1.0);float lift=(1.0-stagger)*(0.18+0.22*bands);vec2 q=vec2(uv.x,clamp(uv.y-lift,0.0,1.0));vec4 sheet=toC(q);vec3 paper=mix(vec3(0.22+0.78*bands),sheet.rgb,0.68);float shade=(1.0-stagger)*0.24*smoothstep(0.0,0.08,uv.y);vec4 result=mix(f,vec4(paper,1.0),smoothstep(bands-0.12,bands+0.12,p));result.rgb*=1.0-shade;gl_FragColor=mix(result,t,smoothstep(0.72,1.0,p));}