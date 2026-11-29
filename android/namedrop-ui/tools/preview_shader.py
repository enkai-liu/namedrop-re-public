# Numpy port of NameDropShader + the frame() timeline, to preview the look without an emulator.
import numpy as np, sys
from PIL import Image, ImageDraw
src=Image.open(sys.argv[1]).convert('RGB'); W,H=src.size
S=np.asarray(src,dtype=np.float32)/255
def lvl(n):
    im=src
    for _ in range(n): im=im.resize((max(1,im.width//2),max(1,im.height//2)),Image.BILINEAR)
    return np.asarray(im.resize((W,H),Image.BILINEAR),dtype=np.float32)/255
A=lvl(3); B=lvl(5)
yy,xx=np.mgrid[0:H,0:W].astype(np.float32)
def samp(img,px,py):
    px=np.clip(px,0,W-1).astype(int); py=np.clip(py,0,H-1).astype(int); return img[py,px]
def pick(px,py,blur):
    k1=np.clip(blur,0,1); k2=np.clip(blur-1,0,1)
    c=samp(S,px,py)*(1-k1)+samp(A,px,py)*k1
    return c*(1-k2)+samp(B,px,py)*k2
cl=lambda v:max(0.,min(1.,v)); ease=lambda t:t*t*(3-2*t); eo=lambda t:1-(1-t)**3
st=lambda x,a,b:ease(cl((x-a)/(b-a))); lerp=lambda a,b,t:a+(b-a)*t
def sm(e0,e1,x):
    t=np.clip((x-e0)/(e1-e0),0,1); return t*t*(3-2*t)
def frame(tc,tp):
    charge=ease(cl(tc/1.3)); blur=charge; dim=.22*charge; glow=.75*charge; domeR=domeA=push=ringR=ringA=0
    if tp>=0:
        blur=lerp(lerp(blur,.5,st(tp,0,.12)),2,st(tp,.25,.6)); dim=lerp(dim,.5,st(tp,.25,.6))
        glow=lerp(glow,1,st(tp,0,.1))*(1-st(tp,.15,.45)); dm=.36*W
        domeR=dm*eo(st(tp,0,.13)); domeA=st(tp,0,.04)*(1-st(tp,.12,.30)); push=st(tp,0,.13)*(1-st(tp,.13,.32))
        ringR=dm*.8+(.55*H-dm*.8)*eo(st(tp,.10,.45)); ringA=st(tp,.08,.14)*(1-st(tp,.22,.42))
    ox,oy=W/2,-0.02*H; dx=xx-ox; dy=yy-oy; dist=np.sqrt((dx*.62)**2+dy**2); l=np.maximum(np.sqrt(dx*dx+dy*dy),1); ux,uy=dx/l,dy/l
    w=H*.085; pu=push*domeR*.35*np.exp(-np.maximum(dist-domeR,0)/(H*.12)); x=(dist-ringR)/w; prof=np.exp(-x*x)*ringA
    off=pu+prof*w*1.1; ca=prof*w*.15
    g=pick(xx-ux*off,yy-uy*off,blur); r=pick(xx-ux*(off+ca),yy-uy*(off+ca),blur); b=pick(xx-ux*(off-ca),yy-uy*(off-ca),blur)
    col=np.stack([r[...,0],g[...,1],b[...,2]],-1)*(1-dim)
    rim=.5+.5*np.cos(6.2832*(x[...,None]*.35+np.array([0,.33,.67],dtype=np.float32))); col+=rim*prof[...,None]*.18
    inside=1-sm(ringR-3*w,ringR,dist); col+=np.array([1,.97,.92])*ringA*.22*inside[...,None]
    col+=np.array([1,.95,.85])*(glow*np.exp(-dist/(H*.20)))[...,None]*.9
    dr=max(domeR,1); dome=domeA*(1-sm(dr*.72,dr,dist)); col=col*(1-dome[...,None])+dome[...,None]
    return Image.fromarray((np.clip(col,0,1)*255).astype(np.uint8))
times=[(0.4,-1),(0.9,-1),(1.3,-1),(1.35,.05),(1.4,.10),(1.45,.15),(1.5,.20),(1.55,.25),(1.6,.30),(1.7,.40),(1.8,.50),(1.95,.65)]
sheet=Image.new('RGB',(W*6,H*2))
for i,(tc,tp) in enumerate(times):
    f=frame(tc,tp); ImageDraw.Draw(f).text((6,6),f"tc={tc} tp={tp}",fill=(255,255,0)); sheet.paste(f,((i%6)*W,(i//6)*H))
sheet.resize((W*6*2//3,H*2*2//3)).save(sys.argv[2],quality=85)
