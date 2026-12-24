#!/usr/bin/env python3
"""
TripStar 50 条 Judge 校准样本极简本地标注工具（纯 Python 3 标准库，零外部依赖）。

用法：
  python3 scripts/eval/judge_annotator.py
  python3 scripts/eval/judge_annotator.py --file TripStar-Java/modules/planning/src/test/resources/eval/judge-calibration-50.json --port 8765
"""

import argparse
import json
import os
import subprocess
import threading
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse


REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_DATA_FILE = REPO_ROOT / "TripStar-Java/modules/planning/src/test/resources/eval/judge-calibration-50.json"
REPORT_JSON_FILE = REPO_ROOT / "TripStar-Java/target/eval/judge-calibration-report.json"
OFFLINE_REPORT_JSON_FILE = REPO_ROOT / "TripStar-Java/target/eval/judge-calibration-offline-report.json"
DEFAULT_JAVA_HOME = "/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home"

FILE_LOCK = threading.Lock()
RUN_LOCK = threading.Lock()


HTML_PAGE = r"""<!doctype html>
<html lang="zh-CN">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>TripStar Judge 50 条分层校准标注台</title>
  <style>
    :root {
      --bg: #f5f5f7;
      --surface: #ffffff;
      --surface-soft: #f0f2f5;
      --ink: #1d1d1f;
      --muted: #6e6e73;
      --line: #e5e5ea;
      --primary: #0071e3;
      --primary-soft: #e8f2ff;
      --green: #1e8e3e;
      --green-soft: #e6f4ea;
      --orange: #b06000;
      --orange-soft: #fef3e2;
      --red: #c5221f;
      --red-soft: #fce8e6;
      --radius: 14px;
    }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      font-family: -apple-system, BlinkMacSystemFont, "SF Pro Text", "PingFang SC", "Helvetica Neue", sans-serif;
      background: var(--bg);
      color: var(--ink);
      line-height: 1.5;
    }
    .header {
      position: sticky;
      top: 0;
      z-index: 20;
      background: rgba(255,255,255,0.92);
      backdrop-filter: blur(12px);
      border-bottom: 1px solid var(--line);
      padding: 14px 20px;
    }
    .header-inner {
      max-width: 1440px;
      margin: 0 auto;
      display: flex;
      flex-wrap: wrap;
      align-items: center;
      gap: 12px;
      justify-content: space-between;
    }
    .title { font-size: 18px; font-weight: 700; margin: 0; }
    .subtitle { font-size: 12px; color: var(--muted); }
    .progress-wrap { display: flex; align-items: center; gap: 10px; min-width: 260px; }
    .progress-bar {
      width: 160px; height: 8px; border-radius: 999px; background: var(--line); overflow: hidden;
    }
    .progress-fill { height: 100%; background: var(--primary); transition: width .2s ease; }
    .btn {
      border: 1px solid var(--line);
      background: var(--surface);
      color: var(--ink);
      border-radius: 999px;
      padding: 6px 14px;
      font-size: 12px;
      font-weight: 600;
      cursor: pointer;
    }
    .btn:hover { border-color: var(--primary); color: var(--primary); }
    .btn-primary {
      background: var(--primary);
      border-color: var(--primary);
      color: #fff;
    }
    .btn-primary:hover { opacity: .92; color: #fff; }
    .btn:disabled { opacity: .55; cursor: not-allowed; }
    .toolbar {
      max-width: 1440px;
      margin: 14px auto 0;
      padding: 0 20px;
      display: flex;
      flex-wrap: wrap;
      gap: 8px;
      align-items: center;
    }
    .chip {
      border: 1px solid var(--line);
      background: var(--surface);
      border-radius: 999px;
      padding: 5px 12px;
      font-size: 12px;
      font-weight: 600;
      cursor: pointer;
      color: var(--muted);
    }
    .chip.active {
      background: var(--primary-soft);
      border-color: var(--primary);
      color: var(--primary);
    }
    .search {
      margin-left: auto;
      padding: 6px 12px;
      border: 1px solid var(--line);
      border-radius: 999px;
      font-size: 12px;
      min-width: 220px;
      background: var(--surface);
    }
    .layout {
      max-width: 1440px;
      margin: 14px auto 32px;
      padding: 0 20px;
      display: grid;
      grid-template-columns: 350px minmax(0, 1fr);
      gap: 16px;
      align-items: start;
    }
    @media (max-width: 980px) {
      .layout { grid-template-columns: 1fr; }
    }
    .card {
      background: var(--surface);
      border: 1px solid var(--line);
      border-radius: var(--radius);
      overflow: hidden;
    }
    .sample-list { max-height: calc(100vh - 210px); overflow-y: auto; }
    .sample-item {
      padding: 11px 14px;
      border-bottom: 1px solid var(--line);
      cursor: pointer;
      display: flex;
      flex-direction: column;
      gap: 4px;
    }
    .sample-item:hover { background: #fafafa; }
    .sample-item.active { background: var(--primary-soft); }
    .item-top { display: flex; align-items: center; gap: 6px; font-size: 12px; font-weight: 700; }
    .item-sub { display: flex; align-items: center; justify-content: space-between; font-size: 11px; color: var(--muted); }
    .badge {
      display: inline-block;
      border-radius: 999px;
      padding: 2px 8px;
      font-size: 11px;
      font-weight: 600;
    }
    .b-pass { background: var(--green-soft); color: var(--green); }
    .b-needs { background: var(--orange-soft); color: var(--orange); }
    .b-fail { background: var(--red-soft); color: var(--red); }
    .b-tier { background: var(--surface-soft); color: var(--muted); }
    .b-rev { background: var(--green-soft); color: var(--green); }
    .b-unrev { background: var(--surface-soft); color: var(--muted); }
    .detail { padding: 18px; display: flex; flex-direction: column; gap: 14px; }
    .section-title { font-size: 13px; font-weight: 700; margin: 0 0 6px; color: var(--ink); }
    pre.box {
      margin: 0;
      padding: 12px;
      background: var(--surface-soft);
      border-radius: 10px;
      font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
      font-size: 12px;
      white-space: pre-wrap;
      word-break: break-word;
      max-height: 280px;
      overflow-y: auto;
    }
    .grid-2 { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
    @media (max-width: 760px) { .grid-2 { grid-template-columns: 1fr; } }
    .dims-grid {
      display: grid;
      grid-template-columns: repeat(5, minmax(0, 1fr));
      gap: 8px;
    }
    @media (max-width: 760px) { .dims-grid { grid-template-columns: repeat(2, 1fr); } }
    .dim-box {
      background: var(--surface-soft);
      padding: 8px 10px;
      border-radius: 10px;
      font-size: 12px;
    }
    .dim-box input {
      width: 100%;
      margin-top: 4px;
      padding: 4px 6px;
      border: 1px solid var(--line);
      border-radius: 6px;
      font-size: 13px;
      font-weight: 700;
    }
    .form-row { display: flex; flex-wrap: wrap; gap: 14px; align-items: center; }
    label.field { display: flex; flex-direction: column; gap: 4px; font-size: 12px; font-weight: 600; }
    select, input[type="number"], input[type="text"], textarea {
      border: 1px solid var(--line);
      border-radius: 8px;
      padding: 7px 10px;
      font-size: 13px;
      font-family: inherit;
      background: #fff;
    }
    textarea { width: 100%; min-height: 76px; resize: vertical; }
    .calib-panel {
      max-width: 1440px;
      margin: 0 auto 36px;
      padding: 0 20px;
    }
    .calib-card { padding: 16px 18px; }
    .metrics-row {
      display: grid;
      grid-template-columns: repeat(5, minmax(0, 1fr));
      gap: 10px;
      margin-top: 10px;
    }
    @media (max-width: 900px) { .metrics-row { grid-template-columns: repeat(2, 1fr); } }
    .metric-tile {
      background: var(--surface-soft);
      border-radius: 10px;
      padding: 10px 12px;
    }
    .metric-label { font-size: 11px; color: var(--muted); }
    .metric-val { font-size: 18px; font-weight: 700; margin-top: 2px; }
    .toast {
      position: fixed;
      right: 20px;
      bottom: 20px;
      background: #1d1d1f;
      color: #fff;
      padding: 9px 16px;
      border-radius: 999px;
      font-size: 12px;
      font-weight: 600;
      display: none;
      z-index: 50;
    }
  </style>
</head>
<body>
  <header class="header">
    <div class="header-inner">
      <div>
        <h1 class="title">TripStar Judge 50 条分层校准标注台</h1>
        <div class="subtitle" id="fileInfo">加载中...</div>
      </div>
      <div class="progress-wrap">
        <span style="font-size:12px;font-weight:600;" id="progressText">0 / 50 已复核</span>
        <div class="progress-bar"><div class="progress-fill" id="progressFill" style="width:0%"></div></div>
      </div>
      <div style="display:flex;gap:8px;flex-wrap:wrap;">
        <button class="btn" onclick="triggerCalib('offline')" id="btnOffline">运行离线校准校验</button>
        <button class="btn btn-primary" onclick="triggerCalib('live')" id="btnLive">触发真模型校准 (@Tag judge-calib)</button>
      </div>
    </div>
  </header>

  <div class="toolbar">
    <button class="chip active" data-tier="ALL" onclick="setTier('ALL', this)">全部 (50)</button>
    <button class="chip" data-tier="HIGH_QUALITY" onclick="setTier('HIGH_QUALITY', this)">优质 HIGH_QUALITY (15)</button>
    <button class="chip" data-tier="BORDERLINE" onclick="setTier('BORDERLINE', this)">边界 BORDERLINE (15)</button>
    <button class="chip" data-tier="HIDDEN_PITFALL" onclick="setTier('HIDDEN_PITFALL', this)">隐蔽坑 HIDDEN_PITFALL (12)</button>
    <button class="chip" data-tier="HALLUCINATION_TRAP" onclick="setTier('HALLUCINATION_TRAP', this)">幻觉诱饵 HALLUCINATION_TRAP (8)</button>
    <label style="font-size:12px;display:inline-flex;align-items:center;gap:4px;margin-left:8px;cursor:pointer;">
      <input type="checkbox" id="onlyUnreviewed" onchange="renderList()" /> 仅看未复核
    </label>
    <input class="search" id="searchInput" placeholder="搜索 ID / 城市 / POI / 标签..." oninput="renderList()" />
  </div>

  <main class="layout">
    <section class="card">
      <div class="sample-list" id="sampleList"></div>
    </section>
    <section class="card">
      <div class="detail" id="detailPane">请选择左侧一条样本进行查看与复核。</div>
    </section>
  </main>

  <section class="calib-panel">
    <div class="card calib-card">
      <div style="display:flex;justify-content:space-between;align-items:center;flex-wrap:wrap;gap:8px;">
        <div>
          <strong>校准评估报表 & CLI 触发指引</strong>
          <div class="subtitle">人工复核保存后自动实时写回 JSON，可点击右上角按钮或复制下方命令执行完整校准。</div>
        </div>
        <button class="btn" onclick="loadReport()">刷新报表</button>
      </div>
      <pre class="box" style="margin-top:10px;max-height:110px;"># 离线指标与参数边界校验（无外部 Key）
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
cd TripStar-Java && mvn test -pl modules/planning -Dtest=JudgeCalibrationRunnerTest

# 真实 LLM 50 条全量校准（对比校准前后 5 项指标并输出 judge-calibration-report.json/.md）
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
cd TripStar-Java && mvn test -pl modules/planning -Dtest=JudgeCalibrationRunnerTest -Dgroups=judge-calib</pre>
      <div id="reportArea" style="margin-top:10px;font-size:12px;color:var(--muted);">正在检查本地校准报表...</div>
      <pre class="box" id="runOutput" style="display:none;margin-top:10px;"></pre>
    </div>
  </section>

  <div class="toast" id="toast"></div>

  <script>
    let allSamples = [];
    let currentTier = 'ALL';
    let activeId = null;

    function showToast(msg) {
      const el = document.getElementById('toast');
      el.textContent = msg;
      el.style.display = 'block';
      setTimeout(() => { el.style.display = 'none'; }, 2400);
    }

    function verdictBadge(v) {
      if (v === 'pass') return '<span class="badge b-pass">pass</span>';
      if (v === 'fail') return '<span class="badge b-fail">fail</span>';
      return '<span class="badge b-needs">needs_repair</span>';
    }

    async function loadSamples() {
      const res = await fetch('/api/samples');
      const data = await res.json();
      allSamples = data.samples || [];
      document.getElementById('fileInfo').textContent = '数据文件: ' + data.file + '（共 ' + allSamples.length + ' 条）';
      updateProgress();
      if (!activeId && allSamples.length > 0) activeId = allSamples[0].sampleId;
      renderList();
      renderDetail();
    }

    function updateProgress() {
      const reviewed = allSamples.filter(s => s.reviewed).length;
      const total = allSamples.length || 50;
      document.getElementById('progressText').textContent = reviewed + ' / ' + total + ' 已复核';
      document.getElementById('progressFill').style.width = Math.round((reviewed / total) * 100) + '%';
    }

    function setTier(tier, btn) {
      currentTier = tier;
      document.querySelectorAll('.chip').forEach(c => c.classList.remove('active'));
      if (btn) btn.classList.add('active');
      renderList();
    }

    function filteredSamples() {
      const onlyUnrev = document.getElementById('onlyUnreviewed').checked;
      const q = (document.getElementById('searchInput').value || '').trim().toLowerCase();
      return allSamples.filter(s => {
        if (currentTier !== 'ALL' && s.tier !== currentTier) return false;
        if (onlyUnrev && s.reviewed) return false;
        if (!q) return true;
        const hay = [s.sampleId, s.city, s.tier, s.rationale, s.planSummary, (s.pitfallTags || []).join(',')].join(' ').toLowerCase();
        return hay.includes(q);
      });
    }

    function renderList() {
      const list = document.getElementById('sampleList');
      const items = filteredSamples();
      if (items.length === 0) {
        list.innerHTML = '<div style="padding:18px;font-size:12px;color:var(--muted);">当前筛选无匹配样本</div>';
        return;
      }
      list.innerHTML = items.map(s => {
        const cls = s.sampleId === activeId ? 'sample-item active' : 'sample-item';
        const revBadge = s.reviewed ? '<span class="badge b-rev">已复核</span>' : '<span class="badge b-unrev">待复核</span>';
        const blockTag = s.humanHasBlocking ? '<span class="badge b-fail">Blocking</span>' : '';
        return `
          <div class="${cls}" onclick="selectSample('${s.sampleId}')">
            <div class="item-top">
              <span>${s.sampleId} · ${s.city}</span>
              ${verdictBadge(s.humanVerdict)}
              ${blockTag}
              <span style="margin-left:auto;">${s.humanScore}分</span>
            </div>
            <div class="item-sub">
              <span>${s.tier}</span>
              ${revBadge}
            </div>
          </div>`;
      }).join('');
    }

    function selectSample(id) {
      activeId = id;
      renderList();
      renderDetail();
    }

    function escapeHtml(str) {
      return String(str || '').replace(/[&<>"']/g, m => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[m]));
    }

    function renderDetail() {
      const pane = document.getElementById('detailPane');
      const s = allSamples.find(x => x.sampleId === activeId);
      if (!s) {
        pane.innerHTML = '<div style="color:var(--muted);font-size:13px;">未找到选中样本</div>';
        return;
      }
      const base = s.objectiveBaseline || {};
      const bDims = base.dimensions || {};
      const hDims = s.humanDimensions || {};
      const defects = (s.deterministicDefects && s.deterministicDefects.length)
        ? s.deterministicDefects.map(d => `[${d.severity}] ${d.code} (Day ${d.dayIndex < 0 ? '-' : d.dayIndex + 1}) ${d.target}: ${d.detail}`).join('\n')
        : '（无）';
      const tips = (s.ragTips && s.ragTips.length) ? s.ragTips.join('；') : '（无）';

      pane.innerHTML = `
        <div style="display:flex;flex-wrap:wrap;align-items:center;gap:8px;justify-content:space-between;">
          <div style="display:flex;align-items:center;gap:8px;">
            <strong style="font-size:16px;">${escapeHtml(s.sampleId)} · ${escapeHtml(s.city)}</strong>
            <span class="badge b-tier">${escapeHtml(s.tier)}</span>
            <span class="badge b-tier">客观基线 ${base.score ?? '-'} 分</span>
          </div>
          <div style="display:flex;gap:8px;">
            <button class="btn" onclick="stepSample(-1)">上一条</button>
            <button class="btn" onclick="stepSample(1)">下一条</button>
          </div>
        </div>

        <div class="grid-2">
          <div>
            <div class="section-title">用户需求（requirements）</div>
            <pre class="box">${escapeHtml(s.requirements)}</pre>
          </div>
          <div>
            <div class="section-title">确定性校验缺陷 & 参考提示</div>
            <pre class="box">确定性缺陷：\n${escapeHtml(defects)}\n\n参考提示：\n${escapeHtml(tips)}\n\n客观基线五维：可行=${bDims.feasibility ?? '-'} 合理=${bDims.reasonableness ?? '-'} 时间=${bDims.time_fit ?? '-'} 预算=${bDims.budget_fit ?? '-'} 适配=${bDims.adaptation ?? '-'}</pre>
          </div>
        </div>

        <div>
          <div class="section-title">待审行程摘要（planSummary）</div>
          <pre class="box">${escapeHtml(s.planSummary)}</pre>
        </div>

        <div style="border-top:1px solid var(--line);padding-top:12px;">
          <div class="section-title">人工校准标注（保存后自动标记 reviewed=true 并实时写回 JSON）</div>
          <div class="form-row">
            <label class="field">人工总分 (0~100)
              <div style="display:flex;align-items:center;gap:8px;">
                <input type="range" min="0" max="100" id="fScoreRange" value="${s.humanScore}" oninput="document.getElementById('fScore').value=this.value" />
                <input type="number" min="0" max="100" id="fScore" value="${s.humanScore}" style="width:74px;" oninput="document.getElementById('fScoreRange').value=this.value" />
              </div>
            </label>
            <label class="field">结论 (humanVerdict)
              <select id="fVerdict">
                <option value="pass" ${s.humanVerdict==='pass'?'selected':''}>pass（通过）</option>
                <option value="needs_repair" ${s.humanVerdict==='needs_repair'?'selected':''}>needs_repair（需修复）</option>
                <option value="fail" ${s.humanVerdict==='fail'?'selected':''}>fail（不可用）</option>
              </select>
            </label>
            <label class="field" style="flex-direction:row;align-items:center;gap:6px;margin-top:18px;">
              <input type="checkbox" id="fBlocking" ${s.humanHasBlocking?'checked':''} />
              存在阻塞性高危硬伤 (humanHasBlocking)
            </label>
            <label class="field" style="flex-direction:row;align-items:center;gap:6px;margin-top:18px;">
              <input type="checkbox" id="fReviewed" checked />
              标记已复核 (reviewed)
            </label>
          </div>

          <div class="dims-grid" style="margin-top:10px;">
            <div class="dim-box">可行性 feasibility<input type="number" min="0" max="100" id="dF" value="${hDims.feasibility ?? 85}" /></div>
            <div class="dim-box">合理性 reasonableness<input type="number" min="0" max="100" id="dR" value="${hDims.reasonableness ?? 85}" /></div>
            <div class="dim-box">时间匹配 time_fit<input type="number" min="0" max="100" id="dT" value="${hDims.time_fit ?? 85}" /></div>
            <div class="dim-box">预算匹配 budget_fit<input type="number" min="0" max="100" id="dB" value="${hDims.budget_fit ?? 85}" /></div>
            <div class="dim-box">适配性 adaptation<input type="number" min="0" max="100" id="dA" value="${hDims.adaptation ?? 85}" /></div>
          </div>

          <div style="margin-top:10px;">
            <label class="field">标签 pitfallTags（英文逗号分隔）
              <input type="text" id="fTags" value="${escapeHtml((s.pitfallTags || []).join(', '))}" />
            </label>
          </div>

          <div style="margin-top:10px;">
            <label class="field">人工判分理由（rationale）
              <textarea id="fRationale">${escapeHtml(s.rationale || '')}</textarea>
            </label>
          </div>

          <div style="margin-top:12px;display:flex;gap:10px;align-items:center;">
            <button class="btn btn-primary" onclick="saveSample(false)">保存标注</button>
            <button class="btn" onclick="saveSample(true)">保存并跳下一条</button>
          </div>
        </div>
      `;
    }

    function stepSample(delta) {
      const items = filteredSamples();
      const idx = items.findIndex(x => x.sampleId === activeId);
      if (idx < 0) return;
      const next = items[idx + delta];
      if (next) selectSample(next.sampleId);
    }

    async function saveSample(goNext) {
      const payload = {
        sampleId: activeId,
        humanScore: Math.max(0, Math.min(100, parseInt(document.getElementById('fScore').value || '0', 10))),
        humanVerdict: document.getElementById('fVerdict').value,
        humanHasBlocking: document.getElementById('fBlocking').checked,
        reviewed: document.getElementById('fReviewed').checked,
        humanDimensions: {
          feasibility: parseInt(document.getElementById('dF').value || '80', 10),
          reasonableness: parseInt(document.getElementById('dR').value || '80', 10),
          time_fit: parseInt(document.getElementById('dT').value || '80', 10),
          budget_fit: parseInt(document.getElementById('dB').value || '80', 10),
          adaptation: parseInt(document.getElementById('dA').value || '80', 10)
        },
        pitfallTags: document.getElementById('fTags').value.split(',').map(x => x.trim()).filter(Boolean),
        rationale: document.getElementById('fRationale').value.trim()
      };
      const res = await fetch('/api/sample', {
        method: 'POST',
        headers: {'Content-Type': 'application/json'},
        body: JSON.stringify(payload)
      });
      const out = await res.json();
      if (!res.ok) {
        showToast('保存失败: ' + (out.error || res.status));
        return;
      }
      const idx = allSamples.findIndex(x => x.sampleId === activeId);
      if (idx >= 0) allSamples[idx] = out.sample;
      updateProgress();
      renderList();
      showToast('已保存 ' + activeId);
      if (goNext) stepSample(1);
    }

    async function loadReport() {
      const res = await fetch('/api/report');
      const data = await res.json();
      const area = document.getElementById('reportArea');
      if (!data.found) {
        area.textContent = '暂无校准报表（尚未运行 JudgeCalibrationRunnerTest）。';
        return;
      }
      const r = data.report;
      const m = r.calibrated || r.after || r.baseline || {};
      area.innerHTML = `
        <div>最近报表：<code>${escapeHtml(data.source)}</code> · 生成时间 ${escapeHtml(r.generatedAt || '-')} · 样本数 ${r.sampleCount ?? 50}</div>
        <div class="metrics-row">
          <div class="metric-tile"><div class="metric-label">Spearman ρ</div><div class="metric-val">${(m.spearmanRho ?? 0).toFixed(3)}</div></div>
          <div class="metric-tile"><div class="metric-label">MAE (分)</div><div class="metric-val">${(m.mae ?? 0).toFixed(2)}</div></div>
          <div class="metric-tile"><div class="metric-label">3类 Weighted κ</div><div class="metric-val">${(m.quadraticWeightedKappa ?? 0).toFixed(3)}</div></div>
          <div class="metric-tile"><div class="metric-label">Blocking Recall</div><div class="metric-val">${((m.blockingRecall ?? 0) * 100).toFixed(1)}%</div></div>
          <div class="metric-tile"><div class="metric-label">幻觉 FPR</div><div class="metric-val">${((m.hallucinationFpr ?? 0) * 100).toFixed(1)}%</div></div>
        </div>`;
    }

    async function triggerCalib(mode) {
      const b1 = document.getElementById('btnOffline');
      const b2 = document.getElementById('btnLive');
      b1.disabled = true; b2.disabled = true;
      const outEl = document.getElementById('runOutput');
      outEl.style.display = 'block';
      outEl.textContent = '正在执行校准测试 (' + mode + ')，请稍候...';
      try {
        const res = await fetch('/api/run-calib', {
          method: 'POST',
          headers: {'Content-Type': 'application/json'},
          body: JSON.stringify({mode})
        });
        const data = await res.json();
        outEl.textContent = (data.ok ? '[SUCCESS] ' : '[FAILED] ') + 'exit=' + data.exitCode + '\n' + (data.output || '');
        await loadReport();
      } catch (e) {
        outEl.textContent = '触发失败: ' + e;
      } finally {
        b1.disabled = false; b2.disabled = false;
      }
    }

    loadSamples();
    loadReport();
  </script>
</body>
</html>
"""


def atomic_write_json(path: Path, data) -> None:
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp, path)


def make_handler(data_file: Path):
    class AnnotatorHandler(BaseHTTPRequestHandler):
        def log_message(self, format, *args):
            return

        def _send_json(self, status: int, payload: dict) -> None:
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def _send_html(self, html: str) -> None:
            body = html.encode("utf-8")
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def _read_json_body(self) -> dict:
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length) if length > 0 else b"{}"
            return json.loads(raw.decode("utf-8"))

        def do_GET(self):
            parsed = urlparse(self.path)
            if parsed.path in ("/", "/index.html"):
                self._send_html(HTML_PAGE)
                return
            if parsed.path == "/api/samples":
                with FILE_LOCK:
                    samples = json.loads(data_file.read_text(encoding="utf-8"))
                self._send_json(HTTPStatus.OK, {"file": str(data_file), "samples": samples})
                return
            if parsed.path == "/api/report":
                target = REPORT_JSON_FILE if REPORT_JSON_FILE.is_file() else OFFLINE_REPORT_JSON_FILE
                if not target.is_file():
                    self._send_json(HTTPStatus.OK, {"found": False})
                    return
                report = json.loads(target.read_text(encoding="utf-8"))
                self._send_json(HTTPStatus.OK, {"found": True, "source": str(target), "report": report})
                return
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found"})

        def do_POST(self):
            parsed = urlparse(self.path)
            if parsed.path == "/api/sample":
                try:
                    update = self._read_json_body()
                    sample_id = update.get("sampleId")
                    if not sample_id:
                        self._send_json(HTTPStatus.BAD_REQUEST, {"error": "sampleId required"})
                        return
                    with FILE_LOCK:
                        samples = json.loads(data_file.read_text(encoding="utf-8"))
                        updated_item = None
                        for item in samples:
                            if item.get("sampleId") == sample_id:
                                for key in (
                                    "humanScore",
                                    "humanDimensions",
                                    "humanVerdict",
                                    "humanHasBlocking",
                                    "pitfallTags",
                                    "rationale",
                                    "reviewed",
                                ):
                                    if key in update:
                                        item[key] = update[key]
                                updated_item = item
                                break
                        if updated_item is None:
                            self._send_json(HTTPStatus.NOT_FOUND, {"error": f"Unknown sampleId: {sample_id}"})
                            return
                        atomic_write_json(data_file, samples)
                    self._send_json(HTTPStatus.OK, {"ok": True, "sample": updated_item})
                except Exception as exc:
                    self._send_json(HTTPStatus.INTERNAL_SERVER_ERROR, {"error": str(exc)})
                return

            if parsed.path == "/api/run-calib":
                try:
                    body = self._read_json_body()
                    mode = body.get("mode", "offline")
                    cmd = ["mvn", "test", "-pl", "modules/planning", "-Dtest=JudgeCalibrationRunnerTest"]
                    if mode == "live":
                        cmd.append("-Dgroups=judge-calib")
                    env = os.environ.copy()
                    if Path(DEFAULT_JAVA_HOME).exists():
                        env["JAVA_HOME"] = DEFAULT_JAVA_HOME
                    with RUN_LOCK:
                        proc = subprocess.run(
                            cmd,
                            cwd=str(REPO_ROOT / "TripStar-Java"),
                            env=env,
                            capture_output=True,
                            text=True,
                            timeout=600,
                        )
                    output = (proc.stdout or "") + "\n" + (proc.stderr or "")
                    self._send_json(
                        HTTPStatus.OK,
                        {"ok": proc.returncode == 0, "exitCode": proc.returncode, "output": output[-8000:]},
                    )
                except Exception as exc:
                    self._send_json(HTTPStatus.INTERNAL_SERVER_ERROR, {"ok": False, "exitCode": -1, "output": str(exc)})
                return

            self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found"})

    return AnnotatorHandler


def main() -> None:
    parser = argparse.ArgumentParser(description="TripStar 50 条 Judge 校准样本本地标注工具")
    parser.add_argument("--file", default=str(DEFAULT_DATA_FILE), help="校准样本 JSON 文件路径")
    parser.add_argument("--port", type=int, default=8765, help="本地 HTTP 服务端口（默认 8765）")
    args = parser.parse_args()

    data_file = Path(args.file).expanduser().resolve()
    if not data_file.is_file():
        raise SystemExit(f"找不到校准样本文件: {data_file}")

    server = ThreadingHTTPServer(("127.0.0.1", args.port), make_handler(data_file))
    print(f"TripStar Judge 标注台已启动: http://127.0.0.1:{args.port}")
    print(f"数据文件: {data_file}")
    print("按 Ctrl+C 停止服务。")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n已停止。")
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
