"""Developer-only synthetic component board. Run with python3 tests/aurora_catalog.py.
Open next/build/aurora.html in a browser. No network or Android device required.
This exercises token combinations, not Compose measurement or device rendering.
"""
import re
from pathlib import Path
from html import escape

root = Path(__file__).resolve().parents[1]
src = root / 'next/src/main/kotlin/com/paras/tailbridge'
theme = (src/'BridgeTheme.kt').read_text()
paths = dict(re.findall(r'^\s*([A-Z]+)\("([^"]+)"', (src/'Aurora.kt').read_text(), re.M))
out = root/'next/build/aurora.html'
out.parent.mkdir(exist_ok=True)
css = """
@font-face{font-family:Outfit;src:url(../src/main/res/font/outfit_semibold.ttf)}
*{box-sizing:border-box}body{margin:0;background:#353947;color:#e9edf7;font:15px sans-serif;padding:20px}
main{display:flex;gap:16px;align-items:flex-start;flex-wrap:wrap}
article{width:360px;max-width:100%;background:var(--background);color:var(--onSurface);padding:16px;border-radius:28px;overflow-wrap:anywhere}
h1,h2,b{font-family:Outfit}h2{font-size:1.53em;margin:9px 0 18px}h1{font-size:1.86em;margin:12px 0}
section{border-radius:21px;background:var(--surfaceContainer);margin:12px 0;overflow:hidden}
.hero{border-radius:28px;background:linear-gradient(132deg,color-mix(in srgb,var(--primary) 14%,var(--surfaceContainer)),var(--surfaceContainer));padding:16px}
.row,.between{display:flex;align-items:center;gap:12px}.row{padding:12px 16px}.between{justify-content:space-between;flex-wrap:wrap}
i{display:grid;place-items:center;width:38px;height:38px;flex:none;border-radius:12px;background:color-mix(in srgb,currentColor 12%,transparent)}
small{display:block;color:var(--onSurfaceVariant);font-size:.87em;line-height:1.45}em{font-style:normal;color:var(--primary)}
meter,progress{display:block;width:100%}.track{height:9px;border-radius:8px;background:var(--surfaceContainerHighest);margin:14px 0}
.track div{width:46%;height:100%;border-radius:8px;background:linear-gradient(90deg,var(--secondary),var(--primary))}
img{width:100%;border-radius:16px}p{line-height:1.45}strong{display:inline-block;padding:13px 18px;background:var(--primary);color:var(--onPrimary);border-radius:16px}
.grid{display:grid;grid-template-columns:1fr 1fr;gap:12px}.grid section{margin:0;padding:16px}.grid i{margin-bottom:12px}
pre{white-space:pre-wrap;background:var(--surfaceContainerHigh);border-radius:18px;padding:12px;color:var(--secondary);font-size:.87em}
@media(prefers-color-scheme:light){.system{color-scheme:light}}
"""
for name in ['day','night']:
    raw = theme.split('private val '+name+' = ')[1].split('\n)')[0]
    tokens = dict(re.findall(r'(\w+) = Color\(0xFF(\w+)\)',raw.replace('Color.White','Color(0xFFFFFFFF)')))
    css += '.'+name+'{'+''.join('--'+k+':#'+v+';' for k,v in tokens.items())+'}'
    def lum(token):
        rgb = bytes.fromhex(tokens[token])
        def linear(v):
            return v/12.92 if v<=.04045 else ((v+.055)/1.055)**2.4
        return sum(c*linear(v/255) for c,v in zip((.2126,.7152,.0722),rgb))
    for fg,bg in [('onSurface','background'),('onSurfaceVariant','surfaceContainer'),
                  ('onPrimary','primary'),('primary','surfaceContainer'),('secondary','surfaceContainerHigh')]:
        x,y = sorted([lum(fg),lum(bg)])
        assert (y+.05)/(x+.05)>=4.5,(name,fg,bg)
css += '.black{--background:#000;--surface:#000}'
def icon(k,t='var(--primary)'):
    return f'<i style="color:{t}"><svg width="24" height="24" viewBox="0 0 24 24"><path d="{escape(paths[k])}" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/></svg></i>'
def row(k,label,info,t='var(--primary)'):
    return f'<div class="row">{icon(k,t)}<div>{label}<small>{info}</small></div></div>'
pages=[]
def add(skin,title,body,style=''):
    pages.append(f'<article class="{skin}" style="{style}"><h2>{title}</h2>{body}</article>')
cyan='#65D7E8'
violet='var(--secondary)'
mint='#49D6A3'
share='<div class="between"><em>Send</em> Received <span>Activity</span></div><section class="hero"><div class="row">'+icon('SEND',cyan)+'<div><b>Sending to Studio</b><small>Holiday photos.zip</small></div></div><div class="between"><h1>46%</h1>3.1 MiB/s</div><div class="track"><div></div></div><div class="between"><small>41.8 MiB of 89 MiB</small><small>~16 s</small></div></section><div class="grid">'
for k,title,t in [('FILE','Files','var(--primary)'),('MEDIA','Photos',cyan),('FOLDER','Folder','#F5BD62'),('TEXT','Text',violet)]:
    share+='<section>'+icon(k,t)+title+'</section>'
add('night','Share',share+'</div>')
add('day','DNS','<section>'+row('DNS','Tailscale DNS is off','Existing DNS settings preserved','#006776')+'</section>On this phone<section>'+''.join('<div class="row between">'+k+'<em>'+v+'</em></div>' for k,v in [('Android VPN','On'),('Private DNS','Off'),('Provider & filtering','Not verified')])+'</section><strong>Change phone DNS</strong><section>'+row('SHIELD','Your VPN may handle DNS','Check filtering in your VPN app.',violet)+'</section>')
add('night black','Drive','<section class="hero"><div class="between">☷ 4 / 10 <em>↗　 ×</em></div><p><img src="../src/main/res/drawable-nodpi/drive_step_2.webp"></p><small>Access controls · Tap to enlarge</small><h2>Open the JSON editor</h2><p>Choose JSON editor, then Edit file. Keep a private backup of your current policy.</p><div class="between">←　 ···━······ <strong>Next</strong></div></section>')
add('night','System','<section>'+row('UPDATE','Tailscale engine','Check for updates',mint)+row('MOON','Appearance','Graphite',violet)+row('SHIELD','Permissions & alerts','Review access',violet)+'</section>'+row('FOLDER','No received files yet','Files sent to this phone with Taildrop will appear here.','#F5BD62')+'<pre>tailscale drive list</pre><em>Copy command</em>')
add('day','Devices',row('SHELL','Studio • Linux','Online')+row('WORKSTATION','Design-workstation-west-03','Offline')+row('FILE','A-very-long-file-name-from-a-remote-folder.pdf','89 MiB')+'<strong>Send files</strong>','font-size:200%;width:320px')
add('night','Access','<section>'+row('SHIELD','Root access needed','Allow access in your root manager, then try again.',violet)+'</section><strong>Check again</strong>','width:640px')
out.write_text('<!doctype html><meta charset="utf-8"><style>'+css+'</style><b>TAILBRIDGE　/　Synthetic layout studies · offline · not Android captures</b><p></p><main>'+''.join(pages)+'</main>')
