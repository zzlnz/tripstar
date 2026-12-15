#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Generate 3 frontend-slides style previews for TripStar defense deck."""
import pathlib

ROOT = pathlib.Path("/Users/zhanshuihua/Desktop/travel")
OUT = ROOT / ".frontend-slides" / "slide-previews"
OUT.mkdir(parents=True, exist_ok=True)
BASE_CSS = (ROOT / ".frontend-slides/build/img").parent  # placeholder
VIEWPORT = pathlib.Path(
    "/Users/zhanshuihua/Library/Application Support/Doubao/Default/.doubao/agent_mode/workspace/.user_skills/frontend-slides/viewport-base.css"
).read_text(encoding="utf-8")

COMMON_JS = """
<script>
(function(){
  var stage=document.getElementById('deckStage');
  function fit(){
    var f=Math.min(window.innerWidth/1920,window.innerHeight/1080);
    var x=(window.innerWidth-1920*f)/2, y=(window.innerHeight-1080*f)/2;
    stage.style.transform='translate('+x+'px,'+y+'px) scale('+f+')';
  }
  window.addEventListener('resize',fit); fit();
})();
</script>
"""

def page(name, title, fonts, body):
    html = f"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>{title}</title>
<link rel="preconnect" href="https://fonts.googleapis.com">
<link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
<link href="{fonts}" rel="stylesheet">
<style>
{VIEWPORT}
* {{ margin:0; padding:0; box-sizing:border-box; }}
:root {{ --slide-bg:#fff; }}
.slide {{ font-family:'Noto Sans SC',sans-serif; }}
.reveal {{ opacity:0; transform:translateY(26px); transition:opacity .7s cubic-bezier(.16,1,.3,1),transform .7s cubic-bezier(.16,1,.3,1); }}
.slide.active .reveal {{ opacity:1; transform:none; }}
.slide.active .d1{{transition-delay:.08s}} .slide.active .d2{{transition-delay:.18s}}
.slide.active .d3{{transition-delay:.28s}} .slide.active .d4{{transition-delay:.38s}}
.slide.active .d5{{transition-delay:.5s}}
</style>
</head>
<body>
<div class="deck-viewport"><main class="deck-stage" id="deckStage">
<section class="slide active">
{body}
</section>
</main></div>
{COMMON_JS}
</body></html>"""
    (OUT / name).write_text(html, encoding="utf-8")
    print("wrote", name)

# ---------- A: Swiss Modern ----------
fonts_a = ("https://fonts.googleapis.com/css2?family=Archivo:wght@500;700;800;900&family="
           "Noto+Sans+SC:wght@400;500;700;900&display=swap")
body_a = """
<div style="position:absolute;inset:0;background:#F7F5F0;color:#141414;">
  <div style="position:absolute;top:0;left:0;right:0;height:14px;background:#E8361C;"></div>
  <div style="position:absolute;top:58px;left:80px;right:80px;display:flex;justify-content:space-between;
       font-family:'Archivo',sans-serif;font-weight:700;font-size:22px;letter-spacing:.14em;">
    <span>JAVAEE 编程基础 · 期末大作业答辩</span><span>2026.12</span>
  </div>
  <div style="position:absolute;top:210px;left:80px;right:80px;">
    <div class="reveal d1" style="font-family:'Archivo',sans-serif;font-weight:800;font-size:30px;letter-spacing:.22em;color:#E8361C;">TRIPSTAR / 织途</div>
    <h1 class="reveal d2" style="margin-top:26px;font-size:148px;line-height:1.02;font-weight:900;letter-spacing:.01em;">
      把灵感<span style="background:#E8361C;color:#fff;padding:0 18px;">织成</span><br>顺路的好行程
    </h1>
    <p class="reveal d3" style="margin-top:34px;font-size:34px;font-weight:500;color:#3a3a3a;">
      智能行程规划与预订系统 · SSM 业务底座 + 工程化 AI 编排
    </p>
  </div>
  <div class="reveal d4" style="position:absolute;left:80px;right:80px;bottom:96px;display:flex;gap:0;border-top:3px solid #141414;padding-top:30px;">
    <div style="flex:1;"><div style="font-family:'Archivo';font-weight:900;font-size:64px;line-height:1;">17</div><div style="margin-top:10px;font-size:22px;color:#555;">Maven 模块</div></div>
    <div style="flex:1;border-left:2px solid #d8d4c9;padding-left:36px;"><div style="font-family:'Archivo';font-weight:900;font-size:64px;line-height:1;">7</div><div style="margin-top:10px;font-size:22px;color:#555;">核心数据表</div></div>
    <div style="flex:1;border-left:2px solid #d8d4c9;padding-left:36px;"><div style="font-family:'Archivo';font-weight:900;font-size:64px;line-height:1;">6<span style="font-size:34px;">/6</span></div><div style="margin-top:10px;font-size:22px;color:#555;">实测场景通过</div></div>
    <div style="flex:1;border-left:2px solid #d8d4c9;padding-left:36px;"><div style="font-family:'Archivo';font-weight:900;font-size:64px;line-height:1;">99.8<span style="font-size:34px;">%</span></div><div style="margin-top:10px;font-size:22px;color:#555;">首包延迟下降</div></div>
  </div>
</div>
"""
page("style-a.html", "织途 TripStar · Swiss", fonts_a, body_a)

# ---------- B: Cobalt Grid ----------
fonts_b = ("https://fonts.googleapis.com/css2?family=Newsreader:ital,opsz,wght@0,6..72,500;0,6..72,600;1,6..72,500&family="
           "Hanken+Grotesk:wght@400;500;700&family=DM+Mono:wght@400;500&family="
           "Noto+Serif+SC:wght@600;700;900&display=swap")
body_b = """
<div style="position:absolute;inset:0;background:#F0EBDE;color:#1F2BE0;
  background-image:linear-gradient(rgba(31,43,224,.07) 1px,transparent 1px),linear-gradient(90deg,rgba(31,43,224,.07) 1px,transparent 1px);
  background-size:48px 48px;">
  <div style="position:absolute;inset:34px;border:1.5px solid #1F2BE0;"></div>
  <div style="position:absolute;top:58px;left:72px;right:72px;display:flex;justify-content:space-between;
       font-family:'DM Mono',monospace;font-size:20px;letter-spacing:.18em;">
    <span>TRIPSTAR — DEFENSE REPORT</span><span>2026 / 12</span>
  </div>
  <!-- stair-step pixel column -->
  <svg width="120" height="300" viewBox="0 0 120 300" style="position:absolute;right:72px;top:180px;opacity:.9;">
    <g fill="#1F2BE0">
      <rect x="86" y="0" width="34" height="14"/><rect x="70" y="26" width="50" height="14"/>
      <rect x="54" y="52" width="66" height="14"/><rect x="38" y="78" width="82" height="14"/>
      <rect x="22" y="104" width="98" height="14"/><rect x="6" y="130" width="114" height="14"/>
      <rect x="22" y="156" width="98" height="14"/><rect x="38" y="182" width="82" height="14"/>
      <rect x="54" y="208" width="66" height="14"/><rect x="70" y="234" width="50" height="14"/>
      <rect x="86" y="260" width="34" height="14"/>
    </g>
  </svg>
  <div style="position:absolute;top:238px;left:72px;max-width:1200px;">
    <div class="reveal d1" style="font-family:'DM Mono',monospace;font-size:22px;letter-spacing:.2em;">JAVAEE · SSM × ENGINEERED AI</div>
    <h1 class="reveal d2" style="margin-top:24px;font-family:'Noto Serif SC',serif;font-weight:900;font-size:150px;line-height:1.04;letter-spacing:0;">
      织途<span style="font-family:'Newsreader',serif;font-style:italic;font-weight:600;"> TripStar</span>
    </h1>
    <p class="reveal d3" style="margin-top:30px;font-family:'Noto Serif SC',serif;font-weight:600;font-size:38px;line-height:1.5;color:#2b35c9;">
      智能行程规划与预订系统<br>把灵感织成顺路的好行程
    </p>
  </div>
  <div class="reveal d4" style="position:absolute;left:72px;right:72px;bottom:88px;display:flex;
       border-top:1.5px solid #1F2BE0;padding-top:26px;font-family:'DM Mono',monospace;">
    <div style="flex:1;"><span style="font-size:52px;font-weight:500;">17</span> <span style="font-size:20px;opacity:.75;">MODULES</span></div>
    <div style="flex:1;border-left:1px solid rgba(31,43,224,.35);padding-left:34px;"><span style="font-size:52px;">7</span> <span style="font-size:20px;opacity:.75;">TABLES</span></div>
    <div style="flex:1;border-left:1px solid rgba(31,43,224,.35);padding-left:34px;"><span style="font-size:52px;">99.8%</span> <span style="font-size:20px;opacity:.75;">TTFB ↓</span></div>
    <div style="flex:1;border-left:1px solid rgba(31,43,224,.35);padding-left:34px;"><span style="font-size:52px;">¥0.009</span> <span style="font-size:20px;opacity:.75;">/ 2-DAY PLAN</span></div>
  </div>
</div>
"""
page("style-b.html", "织途 TripStar · Cobalt", fonts_b, body_b)

# ---------- C: Night Command ----------
fonts_c = ("https://fonts.googleapis.com/css2?family=Bricolage+Grotesque:opsz,wght@12..96,600;12..96,800&family="
           "IBM+Plex+Mono:wght@400;500;600&family=Noto+Sans+SC:wght@400;500;700;900&display=swap")
body_c = """
<div style="position:absolute;inset:0;background:radial-gradient(1200px 700px at 78% -10%,#16324a 0%,#0B1622 55%,#08111b 100%);color:#E9F0F7;">
  <svg width="1920" height="1080" viewBox="0 0 1920 1080" style="position:absolute;inset:0;opacity:.5;">
    <path d="M-40 880 C 360 760, 520 980, 880 820 S 1480 560, 1980 640" fill="none" stroke="#58C7E8" stroke-width="2" stroke-dasharray="2 14" opacity=".55"/>
    <circle cx="240" cy="842" r="7" fill="#F0B45C"/><circle cx="880" cy="820" r="7" fill="#58C7E8"/>
    <circle cx="1420" cy="612" r="7" fill="#F0B45C"/><circle cx="1760" cy="628" r="7" fill="#58C7E8"/>
  </svg>
  <div style="position:absolute;top:60px;left:80px;right:80px;display:flex;justify-content:space-between;
       font-family:'IBM Plex Mono',monospace;font-size:20px;letter-spacing:.16em;color:#8AA0B8;">
    <span style="display:flex;align-items:center;gap:12px;"><i style="width:11px;height:11px;border-radius:50%;background:#46D39A;box-shadow:0 0 12px #46D39A;display:inline-block;"></i>SYSTEM ONLINE · 答辩演示</span>
    <span>TRIPSTAR / v1.0 · 2026.12</span>
  </div>
  <div style="position:absolute;top:236px;left:80px;max-width:1280px;">
    <div class="reveal d1" style="font-family:'IBM Plex Mono',monospace;color:#58C7E8;font-size:22px;letter-spacing:.24em;">JAVAEE · SSM + REACT + REACT AGENT</div>
    <h1 class="reveal d2" style="margin-top:28px;font-family:'Bricolage Grotesque','Noto Sans SC',sans-serif;font-weight:800;font-size:142px;line-height:1.02;letter-spacing:.01em;">
      织途 <span style="color:#F0B45C;">TripStar</span>
    </h1>
    <p class="reveal d3" style="margin-top:30px;font-size:36px;font-weight:500;color:#C6D4E2;">
      智能行程规划与预订系统 —— 把灵感织成顺路的好行程
    </p>
  </div>
  <div class="reveal d4" style="position:absolute;left:80px;bottom:92px;display:flex;gap:22px;">
    <div style="border:1px solid rgba(138,160,184,.35);border-radius:14px;padding:24px 34px;background:rgba(255,255,255,.03);">
      <div style="font-family:'Bricolage Grotesque';font-weight:800;font-size:56px;color:#fff;">56<span style="font-size:26px;color:#58C7E8;">ms</span></div>
      <div style="margin-top:6px;font-family:'IBM Plex Mono';font-size:18px;color:#8AA0B8;">SSE 首包 TTFB</div></div>
    <div style="border:1px solid rgba(138,160,184,.35);border-radius:14px;padding:24px 34px;background:rgba(255,255,255,.03);">
      <div style="font-family:'Bricolage Grotesque';font-weight:800;font-size:56px;color:#fff;">64.3<span style="font-size:26px;color:#F0B45C;">%</span></div>
      <div style="margin-top:6px;font-family:'IBM Plex Mono';font-size:18px;color:#8AA0B8;">双模型路由省费</div></div>
    <div style="border:1px solid rgba(138,160,184,.35);border-radius:14px;padding:24px 34px;background:rgba(255,255,255,.03);">
      <div style="font-family:'Bricolage Grotesque';font-weight:800;font-size:56px;color:#fff;">4<span style="font-size:26px;color:#58C7E8;">步</span></div>
      <div style="margin-top:6px;font-family:'IBM Plex Mono';font-size:18px;color:#8AA0B8;">ReAct 工具链 / 19s</div></div>
    <div style="border:1px solid rgba(138,160,184,.35);border-radius:14px;padding:24px 34px;background:rgba(255,255,255,.03);">
      <div style="font-family:'Bricolage Grotesque';font-weight:800;font-size:56px;color:#fff;">6/6</div>
      <div style="margin-top:6px;font-family:'IBM Plex Mono';font-size:18px;color:#8AA0B8;">实测场景通过</div></div>
  </div>
</div>
"""
page("style-c.html", "织途 TripStar · Night", fonts_c, body_c)
print("done")
