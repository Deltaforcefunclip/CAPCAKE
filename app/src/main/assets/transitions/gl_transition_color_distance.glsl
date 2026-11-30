precision mediump float;
varying vec2 vTextureCoord;
uniform sampler2D sTexture;
uniform float uProgress;
vec4 fromC(vec2 uv){return texture2D(sTexture,vec2(clamp(uv.x,0.0,1.0)*0.5,clamp(uv.y,0.0,1.0)));}
vec4 toC(vec2 uv){return texture2D(sTexture,vec2(0.5+clamp(uv.x,0.0,1.0)*0.5,clamp(uv.y,0.0,1.0)));}

void main(){vec2 uv=clamp(vTextureCoord,0.0,1.0);float p=clamp(uProgress,0.0,1.0);if(p<=0.001){gl_FragColor=fromC(uv);return;}if(p>=0.999){gl_FragColor=toC(uv);return;}vec4 a=fromC(uv);vec4 b=toC(uv);float d=distance(a.rgb,b.rgb);float mask=step(d,p*1.75);gl_FragColor=mix(mix(a,b,mask),b,pow(p,5.0));}