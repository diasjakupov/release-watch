# Renders docs/demo.gif and docs/social-preview.png from build/benchmark/demo.txt (./gradlew demoTranscript).
# Usage: python3 docs/tools/render_demo.py build/benchmark/demo.txt docs/demo.gif docs/social-preview.png
import sys
from PIL import Image, ImageDraw, ImageFont
MONO="/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf"
MONOB="/usr/share/fonts/truetype/dejavu/DejaVuSansMono-Bold.ttf"
SANS="/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"
SANSB="/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf"
BG=(13,17,23); FG=(201,209,217); DIM=(125,133,144); GREEN=(63,185,80); AMBER=(210,153,34); RED=(248,81,73); BLUE=(88,166,255)
transcript, gif_out, png_out = sys.argv[1:4]

# ---- demo gif ----
lines=[l.rstrip("\n") for l in open(transcript) if l.strip()]
lines=[l for l in lines if "Could not read" not in l]
lines=[l.replace("Sim iOS","MyApp iOS") for l in lines]
W,H=1000,560; f=ImageFont.truetype(MONO,17); fb=ImageFont.truetype(MONOB,17); ft=ImageFont.truetype(SANSB,18); fs=ImageFont.truetype(SANS,14)
def color(kind,text):
    if kind=="ALERT": return RED if text.startswith("HALT") else FG
    if "HALT" in text: return RED
    if "waiting" in text: return DIM
    if "HOLD" in text: return AMBER
    return GREEN
def frame(shown, cursor=True):
    im=Image.new("RGB",(W,H),BG); d=ImageDraw.Draw(im)
    d.rounded_rectangle((0,0,W,40),0,fill=(22,27,34))
    for i,c in enumerate([(255,95,86),(255,189,46),(39,201,63)]): d.ellipse((16+i*22,13,30+i*22,27),fill=c)
    d.text((90,10),"release-watch  ·  hourly checks of a bad build (simulated replay)",font=fs,fill=DIM)
    y=58
    alert_started=False
    for kind,text in shown:
        if kind=="ALERT" and not alert_started:
            alert_started=True; y+=8
            d.text((24,y),"Alert sent to Slack / Telegram:",font=fs,fill=BLUE); y+=24
        if kind=="CHECK":
            d.text((24,y),text,font=f,fill=color(kind,text)); y+=26
        else:
            d.text((44,y),text[:92],font=fb if text.startswith("HALT") else f,fill=color(kind,text)); y+=26
    d.text((24,H-30),"Simulated data from ./gradlew benchmark scenarios. Not a real app.",font=fs,fill=DIM)
    return im
items=[(l.split("|",1)[0],l.split("|",1)[1]) for l in lines]
# keep the screen readable: show at most the last 9 check lines before the alert
frames=[];durs=[]
shown=[]
for k,t in items:
    shown.append((k,t))
    checks=[x for x in shown if x[0]=="CHECK"]
    if len(checks)>9:
        drop=checks[0]; shown.remove(drop)
    frames.append(frame(list(shown))); durs.append(900 if k=="CHECK" else 450)
durs[-1]=9000
# final card
im=Image.new("RGB",(W,H),BG); d=ImageDraw.Draw(im)
big=ImageFont.truetype(SANSB,40); med=ImageFont.truetype(SANS,22)
d.text((60,150),"Caught at hour 7, with 221 users on the build.",font=big,fill=FG)
d.text((60,230),"In the benchmark, a once-a-day check needed 16 more hours (median).",font=med,fill=DIM)
d.text((60,300),"release-watch",font=ImageFont.truetype(MONOB,30),fill=GREEN)
d.text((60,345),"self-hosted MCP server for iOS and Android release health",font=med,fill=FG)
frames.append(im); durs.append(5000)
frames[0].save(gif_out,save_all=True,append_images=frames[1:],duration=durs,loop=0,optimize=True)
print("gif frames",len(frames),"seconds",sum(durs)/1000)

# ---- social preview 1280x640 ----
W2,H2=1280,640
im=Image.new("RGB",(W2,H2),BG); d=ImageDraw.Draw(im)
d.text((80,110),"release-watch",font=ImageFont.truetype(MONOB,78),fill=FG)
d.text((84,225),"Your AI agent watches every iOS and Android rollout.",font=ImageFont.truetype(SANS,36),fill=FG)
x=84
for label,c in [("GO",GREEN),("HOLD",AMBER),("HALT",RED)]:
    fnt=ImageFont.truetype(SANSB,34); w=d.textlength(label,font=fnt)+56
    d.rounded_rectangle((x,320,x+w,384),18,outline=c,width=4); d.text((x+28,329),label,font=fnt,fill=c); x+=w+24
d.text((84,450),"Self-hosted MCP server  ·  Crashlytics  ·  Google Play  ·  App Store Connect",font=ImageFont.truetype(SANS,28),fill=DIM)
d.text((84,500),"Hourly checks, Slack/Telegram alerts, writes off by default",font=ImageFont.truetype(SANS,28),fill=DIM)
im.save(png_out); print("png ok")
