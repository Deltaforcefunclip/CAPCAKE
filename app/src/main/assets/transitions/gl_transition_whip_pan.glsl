precision mediump float;
varying vec2 vTextureCoord;
uniform sampler2D sTexture;
uniform float uProgress;
vec4 fromC(vec2 uv){return texture2D(sTexture,vec2(clamp(uv.x,0.0,1.0)*0.5,clamp(uv.y,0.0,1.0)));}
vec4 toC(vec2 uv){return texture2D(sTexture,vec2(0.5+clamp(uv.x,0.0,1.0)*0.5,clamp(uv.y,0.0,1.0)));}

void main(){vec2 uv=clamp(vTextureCoord,0.0,1.0);float p=clamp(uProgress,0.0,1.0);if(p<=0.001){gl_FragColor=fromC(uv);return;}if(p>=0.999){gl_FragColor=toC(uv);return;}float h=1.0-abs(2.0*p-1.0);float shift=p<0.5?h*0.48:-h*0.48;float blur=0.015+0.12*h;vec4 sum=vec4(0.0);for(int i=0;i<12;i++){float x=(float(i)/11.0-0.5)*blur;vec2 q=uv+vec2(shift+x,0.0);float side=step(0.5,p);vec4 c=mix(fromC(q),toC(q),side);sum+=c;}gl_FragColor=sum/12.0;}