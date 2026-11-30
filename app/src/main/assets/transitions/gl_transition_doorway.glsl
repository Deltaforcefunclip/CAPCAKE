precision mediump float;
varying vec2 vTextureCoord;
uniform sampler2D sTexture;
uniform float uProgress;
vec4 fromC(vec2 uv){return texture2D(sTexture,vec2(clamp(uv.x,0.0,1.0)*0.5,clamp(uv.y,0.0,1.0)));}
vec4 toC(vec2 uv){return texture2D(sTexture,vec2(0.5+clamp(uv.x,0.0,1.0)*0.5,clamp(uv.y,0.0,1.0)));}

void main(){vec2 uv=clamp(vTextureCoord,0.0,1.0);float p=clamp(uProgress,0.0,1.0);if(p<=0.001){gl_FragColor=fromC(uv);return;}if(p>=0.999){gl_FragColor=toC(uv);return;}float x=abs(uv.x-0.5);float opening=smoothstep(0.0,0.5,p);float doorX=uv.x+(uv.x<0.5? -1.0:1.0)*opening*0.5;vec4 door=fromC(vec2(clamp(doorX,0.0,1.0),uv.y));float visible=step(x,0.5*(1.0-opening));vec2 zoom=(uv-0.5)*(1.0+0.7*(1.0-p))+0.5;vec4 incoming=toC(zoom);gl_FragColor=mix(incoming,door,visible);}