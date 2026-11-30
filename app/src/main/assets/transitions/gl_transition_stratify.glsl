precision mediump float;
varying vec2 vTextureCoord;
uniform sampler2D sTexture;
uniform float uProgress;
vec4 fromC(vec2 uv){return texture2D(sTexture,vec2(clamp(uv.x,0.0,1.0)*0.5,clamp(uv.y,0.0,1.0)));}
vec4 toC(vec2 uv){return texture2D(sTexture,vec2(0.5+clamp(uv.x,0.0,1.0)*0.5,clamp(uv.y,0.0,1.0)));}

void main(){vec2 uv=clamp(vTextureCoord,0.0,1.0);float p=clamp(uProgress,0.0,1.0);if(p<=0.001){gl_FragColor=fromC(uv);return;}if(p>=0.999){gl_FragColor=toC(uv);return;}float rise=1.08*p*p*(1.6-0.6*p);float sink=1.08*p*p*p*(2.0-p);vec2 up=uv-vec2(0.0,rise);vec2 down=uv+vec2(0.0,sink);vec4 light=fromC(up);vec4 dark=fromC(down);float lum=dot(fromC(uv).rgb,vec3(0.299,0.587,0.114));float mask=smoothstep(0.45,0.55,lum);vec4 layers=mix(dark,light,mask);gl_FragColor=mix(toC(uv),layers,1.0-smoothstep(0.85,1.0,p));}