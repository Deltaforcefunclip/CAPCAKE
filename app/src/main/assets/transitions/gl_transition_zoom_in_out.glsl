precision mediump float;
varying vec2 vTextureCoord;
uniform sampler2D sTexture;
uniform float uProgress;
vec4 fromC(vec2 uv){return texture2D(sTexture,vec2(clamp(uv.x,0.0,1.0)*0.5,clamp(uv.y,0.0,1.0)));}
vec4 toC(vec2 uv){return texture2D(sTexture,vec2(0.5+clamp(uv.x,0.0,1.0)*0.5,clamp(uv.y,0.0,1.0)));}

void main(){vec2 uv=clamp(vTextureCoord,0.0,1.0);float p=clamp(uProgress,0.0,1.0);if(p<=0.001){gl_FragColor=fromC(uv);return;}if(p>=0.999){gl_FragColor=toC(uv);return;}float zf=smoothstep(0.0,1.0,p*2.0);float zt=smoothstep(0.0,1.0,(1.0-p)*2.0);vec2 a=(uv-0.5)*(1.0-zf)+0.5;vec2 b=(uv-0.5)*(1.0-zt)+0.5;gl_FragColor=mix(fromC(a),toC(b),smoothstep(0.4,0.6,p));}