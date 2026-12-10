package com.minitv.live.web

import com.minitv.live.data.Net
import com.minitv.live.data.ThemeColor

/** 配置页的 HTML（手机浏览器里打开）。单文件、无外部依赖，断网也能打开。 */
internal object ConfigPage {

    val DENIED_PAGE: String = """<!DOCTYPE html>
<html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>MiniTV 配置</title>
<style>
body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;
background:#0b0c0e;color:#e4e8ec;font:16px/1.7 -apple-system,"PingFang SC","Noto Sans SC",sans-serif;padding:24px}
div{max-width:420px;text-align:center}p{color:#98a1ab;font-size:14px}
</style></head><body><div>
<div>请扫描电视上「设置」页左下角的二维码</div>
<p>MiniTV 的配置页带配对码，地址需要从电视上的二维码获取。</p>
</div></body></html>
"""

    private val themeOptions = ThemeColor.entries.joinToString("\n") {
        """<option value="${it.id}" data-color="${it.hex}">${it.label}</option>"""
    }

    val PAGE: String = """<!DOCTYPE html>
<html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
<meta name="robots" content="noindex">
<title>MiniTV 配置</title>
<style>
:root{color-scheme:dark;--bg:#0b0c0e;--card:#14171a;--line:#30353b;--text:#eef1f5;--dim:#aab3bf;--accent:${ThemeColor.DEFAULT.hex}}
*{box-sizing:border-box}
[hidden]{display:none!important}
body{margin:0 auto;max-width:760px;padding:24px 16px 92px;background:var(--bg);color:var(--text);
font:15px/1.5 system-ui,"Microsoft YaHei","PingFang SC",sans-serif}
h1{margin:0;font-size:24px}h2{margin:0;font-size:16px}
p{margin:0}.sub{margin:4px 0 20px}
.tabs{display:grid;grid-template-columns:repeat(7,minmax(0,1fr));gap:6px;margin-bottom:16px}
@media(max-width:540px){.tabs{grid-template-columns:repeat(4,minmax(0,1fr))}}
button,input,select{font:inherit;color:inherit}
button,.download{min-height:42px;padding:8px 12px;background:#1e2329;border:1px solid var(--line);border-radius:9px;cursor:pointer}
.download{display:inline-flex;align-items:center;color:inherit;text-decoration:none;white-space:nowrap}
button:disabled{opacity:.55;cursor:default}
button:focus-visible,input:focus-visible,select:focus-visible,.download:focus-visible{outline:2px solid var(--accent);outline-offset:2px}
.tabs button{padding-inline:4px;color:var(--dim)}
.tabs [aria-current="page"],.primary{background:var(--accent);border-color:transparent;color:#111820;font-weight:650}
.danger{color:#ff9da6}
fieldset{border:0;margin:0;padding:0;min-width:0}
.card{background:var(--card);border:1px solid var(--line);border-radius:12px;padding:14px;margin-bottom:12px}
.row{display:flex;align-items:center;justify-content:space-between;gap:10px;padding:12px 0;border-bottom:1px solid var(--line)}
.row:first-child{padding-top:0}.row:last-child{border-bottom:0;padding-bottom:0}
.source{align-items:flex-start;flex-wrap:wrap}.source .grow{flex-basis:225px}
.grow{flex:1;min-width:0}.name{font-weight:600}.wrap{overflow-wrap:anywhere}
.meta,.sub{color:var(--dim);font-size:13px}.meta{margin-top:3px}
.active{margin-left:8px;color:var(--accent);white-space:nowrap}
.actions,.add{display:flex;gap:8px;align-items:center}.actions{flex-wrap:wrap}.add button{flex:none}
input:not(.switch),select{width:100%;min-width:0;min-height:42px;padding:8px 10px;border-radius:9px;border:1px solid var(--line);background:#0f1114}
form label,.field-label{display:block;font-weight:600;margin-bottom:6px}
form .field{margin-bottom:12px}form .field:last-child{margin-bottom:0}
.switch{appearance:none;-webkit-appearance:none;position:relative;width:46px;height:26px;flex:none;margin:8px 0;
background:#3b414a;border:1px solid var(--line);border-radius:99px;cursor:pointer}
.switch::after{content:"";position:absolute;top:2px;left:2px;width:20px;height:20px;border-radius:50%;background:#fff}
.switch:checked{background:var(--accent)}.switch:checked::after{left:22px;background:var(--bg)}
#themeColor{width:auto}
.switch:disabled{opacity:.55}
.detail{margin:0}.detail dt{font-weight:600}.detail dd{margin:0;text-align:right;min-width:0;overflow-wrap:anywhere}
pre{white-space:pre-wrap;overflow-wrap:anywhere;font:inherit;margin:0}h2+pre{margin-top:8px}
.empty{color:var(--dim);text-align:center;padding:12px}
.channel-number{min-width:3ch;color:var(--dim);font-variant-numeric:tabular-nums}
#toast{position:fixed;left:50%;bottom:max(20px,env(safe-area-inset-bottom));transform:translateX(-50%);width:max-content;max-width:calc(100% - 32px);
background:#eef1f5;color:#111820;padding:10px 14px;border-radius:10px;pointer-events:none;z-index:1}
#toast:empty{display:none}
</style></head><body>
<h1>MiniTV 配置</h1>
<p class="sub" id="summary" role="status">正在读取设备设置…</p>
<nav class="tabs" aria-label="配置分类" id="tabs" hidden>
<button type="button" data-tab="live" aria-controls="live" aria-current="page">直播</button>
<button type="button" data-tab="programmes" aria-controls="programmes">节目</button>
<button type="button" data-tab="playback" aria-controls="playback">播放</button>
<button type="button" data-tab="network" aria-controls="network">网络</button>
<button type="button" data-tab="device" aria-controls="device">设备</button>
<button type="button" data-tab="about" aria-controls="about">关于</button>
<button type="button" data-tab="channels" aria-controls="channels">频道</button>
</nav>
<main id="settings" hidden><fieldset id="controls" aria-label="设备设置">
<section id="live" aria-label="直播">
  <form id="sourceForm" class="card">
    <div class="field"><label for="newUrl">导入直播源</label>
      <div class="add"><input id="newUrl" inputmode="url" spellcheck="false" autocapitalize="off" placeholder="M3U / M3U8 / TXT 列表地址" required>
        <button class="primary">导入</button></div></div>
    <div class="field">
      <input id="sourceFile" type="file" accept=".m3u,.m3u8,.txt" hidden>
      <button id="chooseSourceFile" type="button">从文件导入</button>
    </div>
  </form>
  <div class="card" id="sources"></div>
  <div class="card"><div class="row"><div class="grow"><div class="name">频道台标缓存</div><div class="meta" id="logoCache"></div></div>
    <button type="button" id="clearLogos" class="danger">清理台标缓存</button></div></div>
</section>
<section id="programmes" aria-label="节目" hidden>
  <form id="epgForm" class="card">
    <label for="epgUrl">节目单地址</label>
    <div class="add"><input id="epgUrl" inputmode="url" spellcheck="false" autocapitalize="off" aria-describedby="epgHint" placeholder="XMLTV（.xml / .xml.gz）">
      <button class="primary">保存</button></div>
    <p class="meta" id="epgHint">留空时使用直播列表自带的地址</p>
    <p class="meta wrap" id="epgAddress"></p>
  </form>
  <div class="card"><label class="row"><span class="grow"><span class="name">优先按频道名称匹配</span><span class="meta" style="display:block">按名称找不到时再使用节目单频道 ID</span></span>
    <input class="switch" type="checkbox" role="switch" data-setting="preferEpgChannelName"></label></div>
  <div class="card">
    <dl class="detail">
      <div class="row"><dt>更新状态</dt><dd id="epgStatus"></dd></div>
      <div class="row"><dt>覆盖范围</dt><dd id="epgCoverage"></dd></div>
      <div class="row"><dt>数据时间</dt><dd id="epgTimes"></dd></div>
      <div class="row"><dt>节目单缓存</dt><dd id="epgCache"></dd></div>
    </dl>
    <div class="actions" style="margin-top:12px"><button type="button" id="updateEpg">立即更新</button>
      <button type="button" id="clearEpg" class="danger">清理节目单缓存</button></div>
  </div>
</section>
<section id="playback" aria-label="播放" hidden>
  <div class="card">
    <label class="row"><span class="name">主题色</span><select id="themeColor">$themeOptions</select></label>
    <label class="row"><span class="grow"><span class="name">帧率匹配</span><span class="meta" style="display:block">按直播帧率选择设备支持的刷新率</span></span>
      <input class="switch" type="checkbox" role="switch" data-setting="fpsMatch"></label>
    <label class="row"><span class="grow"><span class="name">去隔行</span><span class="meta" style="display:block">隔行画面由 GPU 补齐扫描线，处理失败时恢复普通硬解</span></span>
      <input class="switch" type="checkbox" role="switch" data-setting="deinterlace"></label>
  </div>
</section>
<section id="network" aria-label="网络" hidden>
  <form id="networkForm" class="card">
    <div class="field"><label for="ua">User-Agent</label><input id="ua" spellcheck="false" autocapitalize="off" placeholder="留空时使用默认 User-Agent"></div>
    <div class="field"><label for="referer">Referer</label><input id="referer" inputmode="url" spellcheck="false" autocapitalize="off" placeholder="留空时省略 Referer"></div>
    <button class="primary">保存网络设置</button>
  </form>
</section>
<section id="device" aria-label="设备" hidden>
  <div class="card"><h2>本机解码能力</h2><pre id="caps"></pre></div>
  <div class="card"><div class="actions"><button type="button" id="selfCheck">运行设备自检</button>
    <button type="button" id="diagnose">诊断当前源</button></div></div>
  <div class="card" id="report" hidden><h2 id="reportTitle"></h2><pre id="reportText" aria-live="polite"></pre></div>
  <div class="card"><div class="row"><div class="grow"><h2>问题反馈</h2>
    <p class="meta">在设备的「设置 → 设备 → 问题反馈」开启记录。</p></div>
    <a class="download" id="downloadFeedback" href="/api/feedback?k=__KEY__" download hidden>下载最近报告</a></div></div>
</section>
<section id="about" aria-label="关于" hidden>
  <dl class="card detail">
    <div class="row"><dt>版本</dt><dd id="version"></dd></div>
    <div class="row"><dt>机型</dt><dd id="model"></dd></div>
    <div class="row"><dt>播放内核</dt><dd id="player"></dd></div>
    <div class="row"><dt>源数量</dt><dd id="counts"></dd></div>
  </dl>
</section>
<section id="channels" aria-label="频道" hidden>
  <div class="card"><div class="field"><label class="field-label" for="channelGroup">频道分组</label><select id="channelGroup"></select></div>
    <div style="margin-top:12px"><label class="field-label" for="channelQuery">搜索频道</label><input id="channelQuery" type="search" placeholder="频道名或分组"></div></div>
  <div class="card" id="channelList"></div>
  <button type="button" id="more" hidden>加载更多</button>
</section>
</fieldset></main>
<div id="toast" role="status"></div>
<script>
const KEY = "__KEY__";
const id = name => document.getElementById(name);
const tabs = [...document.querySelectorAll("[data-tab]")];
const switches = [...document.querySelectorAll("[data-setting]")];
const controls = id("controls");
let state;
let activeTab = "live";
let channelRequest = 0;
let channelOffset = 0;
let searchTimer;
let toastTimer;

function escapeHtml(value) {
  return String(value).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");
}

function stamp(time) {
  return new Date(time).toLocaleString("zh-CN", {month:"numeric", day:"numeric", hour:"2-digit", minute:"2-digit"});
}

function size(bytes) {
  if (bytes >= 1048576) return (bytes / 1048576).toFixed(1) + " MB";
  if (bytes >= 1024) return (bytes / 1024).toFixed(0) + " KB";
  return bytes + " B";
}

function toast(message, keep = false) {
  clearTimeout(toastTimer);
  id("toast").textContent = message;
  if (!keep) toastTimer = setTimeout(() => { id("toast").textContent = ""; }, 4000);
}

async function api(path, body = null, params = {}) {
  const query = new URLSearchParams(params);
  query.set("k", KEY);
  try {
    const upload = body instanceof File;
    const response = await fetch(path + "?" + query, body && {
      method: "POST", headers: {"Content-Type": upload ? "application/octet-stream" : "application/json"},
      body: upload ? body : JSON.stringify(body)
    } || undefined);
    return await response.json();
  } catch {
    return {ok: false, error: "连接失败，请确认设备仍打开设置页，且与浏览器处于同一局域网"};
  }
}

async function run(pendingMessage, action) {
  if (controls.disabled) return;
  controls.disabled = true;
  toast(pendingMessage, true);
  try {
    const result = await action();
    toast(result.ok ? result.message || "已保存" : result.error || "操作失败");
  } finally {
    controls.disabled = false;
  }
}

function renderSources() {
  id("sources").innerHTML = state.sources.map(source => {
    const sourceId = escapeHtml(source.id);
    return '<div class="row source"><div class="grow">' +
      '<div class="name wrap">' + escapeHtml(source.name) + (source.active ? '<span class="active">使用中</span>' : '') + '</div>' +
      '<div class="meta wrap">' + escapeHtml(source.url || "本地文件") + '</div>' +
      '<div class="meta">' + source.count + ' 个频道' + (source.updatedAt ? ' · ' + stamp(source.updatedAt) : '') + '</div></div>' +
      '<div class="actions" data-source="' + sourceId + '">' +
      (source.active ? '' : '<button type="button" data-source-action="activate">启用</button>') +
      (source.canRefresh ? '<button type="button" data-source-action="refresh">刷新</button>' : '') +
      '<button type="button" data-source-action="remove" class="danger">删除</button></div></div>';
  }).join("") || '<p class="empty">还没有导入直播源</p>';
  const cache = state.logoCache;
  id("logoCache").textContent = cache.count ? cache.count + " 张 · " + size(cache.bytes) : "无缓存";
}

function renderEpg() {
  const epg = state.epg;
  id("epgAddress").textContent = epg.url ? (state.settings.epgUrlOverride ? "手动指定 · " : "列表自带 · ") + epg.url : "未提供节目单地址";
  id("epgStatus").textContent = epg.updatedAt ? "上次更新 " + stamp(epg.updatedAt) + (epg.stale ? " · 数据已过期" : "") : "暂无节目单数据";
  id("epgCoverage").textContent = epg.programmeCount ? epg.channelCount + " 个频道 · " + epg.programmeCount + " 档节目" : "—";
  id("epgTimes").textContent = epg.start && epg.end ? stamp(epg.start) + " 至 " + stamp(epg.end) : "—";
  id("epgCache").textContent = epg.cacheBytes ? size(epg.cacheBytes) : "无缓存";
  id("updateEpg").disabled = !epg.url;
  id("clearEpg").disabled = !epg.cacheBytes && !epg.programmeCount;
}

function renderSettings() {
  switches.forEach(input => { input.checked = state.settings[input.dataset.setting]; });
  const theme = id("themeColor");
  theme.value = state.settings.themeColor;
  if (theme.selectedIndex < 0) theme.selectedIndex = 0;
  document.documentElement.style.setProperty("--accent", theme.selectedOptions[0].dataset.color);
}

async function loadStatus() {
  const result = await api("/api/status");
  if (!result.ok) return result;
  state = result;
  const device = state.device;
  id("summary").textContent = device.model + " · MiniTV " + device.version + " · " + state.channels.count + " 个频道";
  id("version").textContent = device.version;
  id("model").textContent = device.model;
  id("player").textContent = device.player;
  id("caps").textContent = device.caps;
  id("counts").textContent = state.sources.length + " 个列表 / " + state.channels.count + " 个频道";
  id("diagnose").disabled = !state.channels.count;
  id("downloadFeedback").hidden = !state.hasFeedbackReport;
  renderSources();
  renderEpg();
  renderSettings();
  const group = id("channelGroup");
  const selected = group.value;
  group.replaceChildren(new Option("全部分组", ""), ...state.channels.groups
    .filter(name => name !== "全部频道").map(name => new Option(name, name)));
  group.value = state.channels.groups.includes(selected) ? selected : "";
  if (activeTab === "channels") loadChannels(true);
  return result;
}

async function loadChannels(reset) {
  const request = ++channelRequest;
  const list = id("channelList");
  const more = id("more");
  if (reset) {
    channelOffset = 0;
    list.innerHTML = '<p class="empty">正在读取频道…</p>';
    more.hidden = true;
  }
  more.disabled = true;
  const result = await api("/api/channels", null, {
    start: channelOffset, limit: 120, q: id("channelQuery").value.trim(), g: id("channelGroup").value
  });
  if (request !== channelRequest) return;
  more.disabled = false;
  if (!result.ok) {
    if (reset) list.textContent = result.error;
    else toast(result.error);
    return;
  }
  const rows = result.items.map(channel => '<div class="row"><span class="channel-number">' + channel.num +
    '</span><div class="grow"><div class="name wrap">' + escapeHtml(channel.name) +
    '</div><div class="meta wrap">' + escapeHtml(channel.group) + ' · ' + escapeHtml(channel.url) + '</div></div></div>').join("");
  if (reset) list.innerHTML = rows || '<p class="empty">没有匹配的频道</p>';
  else list.insertAdjacentHTML("beforeend", rows);
  channelOffset += result.items.length;
  more.hidden = channelOffset >= result.total;
  more.textContent = "加载更多（" + channelOffset + " / " + result.total + "）";
}

async function saveSettings(fields) {
  const result = await api("/api/settings", fields);
  if (result.ok) {
    state.settings = result.settings;
    if (result.epg) {
      state.epg = result.epg;
      renderEpg();
    }
  }
  renderSettings();
  return result;
}

async function sourceAction(body) {
  const result = await api("/api/source", body);
  if (result.ok) {
    if (body.act === "add") id("newUrl").value = "";
    await loadStatus();
  }
  return result;
}

async function epgAction(act) {
  const result = await api("/api/epg", {act});
  if (result.epg) {
    state.epg = result.epg;
    renderEpg();
  }
  return result;
}

tabs.forEach(button => {
  button.onclick = () => {
    activeTab = button.dataset.tab;
    tabs.forEach(tab => {
      const selected = tab === button;
      id(tab.dataset.tab).hidden = !selected;
      if (selected) tab.setAttribute("aria-current", "page");
      else tab.removeAttribute("aria-current");
    });
    if (activeTab === "channels") loadChannels(true);
  };
});

id("sourceForm").onsubmit = event => {
  event.preventDefault();
  const url = id("newUrl").value.trim();
  if (url) run("正在导入直播源…", () => sourceAction({act: "add", url}));
};
id("chooseSourceFile").onclick = () => id("sourceFile").click();
id("sourceFile").onchange = event => {
  const file = event.target.files[0];
  event.target.value = "";
  if (!file) return;
  run("正在导入文件…", async () => {
    if (file.size > ${Net.MAX_PLAYLIST_BYTES}) return {ok: false, error: "文件过大"};
    const result = await api("/api/source-file", file, {name: file.name});
    if (result.ok) await loadStatus();
    return result;
  });
};
id("sources").onclick = event => {
  const button = event.target.closest("[data-source-action]");
  if (!button) return;
  const act = button.dataset.sourceAction;
  const source = state.sources.find(item => String(item.id) === button.parentElement.dataset.source);
  if (!source || (act === "remove" && !confirm("删除「" + source.name + "」？"))) return;
  const message = {activate: "正在切换直播源…", refresh: "正在刷新直播源…", remove: "正在删除直播源…"};
  run(message[act], () => sourceAction({act, id: source.id}));
};
id("clearLogos").onclick = () => {
  if (confirm("清理频道台标缓存？")) run("正在清理…", () => sourceAction({act: "clearLogos"}));
};

switches.forEach(input => {
  input.onchange = () => run("正在保存…", () => saveSettings({[input.dataset.setting]: input.checked}));
});
id("themeColor").onchange = event => run("正在保存…", () => saveSettings({themeColor: event.target.value}));
id("epgForm").onsubmit = event => {
  event.preventDefault();
  run("正在保存节目单地址…", async () => {
    const url = id("epgUrl").value.trim();
    const previousUrl = state.epg.url;
    const result = await saveSettings({epgUrlOverride: url});
    if (!result.ok) return result;
    id("epgUrl").value = state.settings.epgUrlOverride;
    if (state.epg.url && (url || state.epg.url !== previousUrl)) {
      toast("正在更新节目单…", true);
      const update = await epgAction("update");
      if (update.ok) return update;
      return {ok: false, error: "地址已保存，" + update.error};
    }
    result.message = url ? "已保存节目单地址" : "已清除手动指定的地址";
    return result;
  });
};
id("updateEpg").onclick = () => run("正在更新节目单…", () => epgAction("update"));
id("clearEpg").onclick = () => {
  if (confirm("清理节目单缓存？")) run("正在清理…", () => epgAction("clear"));
};
id("networkForm").onsubmit = event => {
  event.preventDefault();
  run("正在保存…", async () => {
    const result = await saveSettings({ua: id("ua").value.trim(), referer: id("referer").value.trim()});
    if (result.ok) {
      id("ua").value = state.settings.ua;
      id("referer").value = state.settings.referer;
    }
    return result;
  });
};

async function deviceAction(act, title) {
  id("report").hidden = true;
  const result = await api("/api/device", {act});
  if (result.ok) {
    id("reportTitle").textContent = title;
    id("reportText").textContent = result.report;
    id("report").hidden = false;
    result.message = title + "完成";
  }
  return result;
}

id("selfCheck").onclick = () => run("正在运行设备自检…", () => deviceAction("selfCheck", "设备自检"));
id("diagnose").onclick = () => run("正在诊断当前源…", () => deviceAction("diagnose", "直播源诊断"));
id("channelGroup").onchange = () => {
  clearTimeout(searchTimer);
  loadChannels(true);
};
id("channelQuery").oninput = () => {
  clearTimeout(searchTimer);
  searchTimer = setTimeout(() => loadChannels(true), 250);
};
id("more").onclick = () => loadChannels(false);

loadStatus().then(result => {
  if (!result.ok) {
    id("summary").textContent = result.error;
    return;
  }
  id("epgUrl").value = state.settings.epgUrlOverride;
  id("ua").value = state.settings.ua;
  id("referer").value = state.settings.referer;
  id("tabs").hidden = false;
  id("settings").hidden = false;
});
</script>
</body></html>
"""
}
