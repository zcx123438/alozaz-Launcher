/* ============ Aloxaz Launcher · 前端逻辑 ============ */
const S = {
  state: null,
  versions: [],
  kind: "release",
  selected: null,
  search: "",
  installTimer: null,
  logTimer: null,
  logNext: 0,
  msTimer: null,
  installing: null,
};

const $ = (sel) => document.querySelector(sel);
const $$ = (sel) => [...document.querySelectorAll(sel)];

async function api(path, options) {
  const res = await fetch(path, options);
  let data = {};
  try { data = await res.json(); } catch (e) { data = {}; }
  if (!res.ok || data.ok === false) {
    throw new Error(data.error || `请求失败（${res.status}）`);
  }
  return data;
}

function post(path, body) {
  return api(path, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body || {}),
  });
}

function toast(message, kind = "") {
  const el = document.createElement("div");
  el.className = "toast " + kind;
  el.textContent = message;
  $("#toasts").appendChild(el);
  setTimeout(() => {
    el.style.transition = "opacity .4s, transform .4s";
    el.style.opacity = "0";
    el.style.transform = "translateX(20px)";
    setTimeout(() => el.remove(), 420);
  }, 3600);
}

const fmtBytes = (n) => {
  if (!n) return "0 MB";
  const mb = n / 1048576;
  return mb >= 1024 ? (mb / 1024).toFixed(2) + " GB" : mb.toFixed(0) + " MB";
};

const fmtDate = (iso) => {
  if (!iso) return "";
  const d = new Date(iso);
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;
};

/* ---------------- 视图切换 ---------------- */
const VIEW_META = {
  home: ["首页", "选择一个版本，点击开始游戏"],
  versions: ["版本库", "下载与管理 Minecraft 各版本"],
  account: ["账号", "微软正版登录，或直接用离线账号"],
  logs: ["运行日志", "游戏输出会实时显示在这里"],
  settings: ["设置", "内存、Java、目录与高级选项"],
};

function switchView(name) {
  $$(".rail-btn").forEach((b) => b.classList.toggle("active", b.dataset.view === name));
  $$(".view").forEach((v) => v.classList.toggle("active", v.id === "view-" + name));
  const meta = VIEW_META[name] || ["", ""];
  $("#viewTitle").textContent = meta[0];
  $("#viewSub").textContent = meta[1];
  if (name === "logs") startLogPolling();
  if (location.hash.slice(1) !== name) history.replaceState(null, "", "#" + name);
}

$$(".rail-btn").forEach((btn) =>
  btn.addEventListener("click", () => switchView(btn.dataset.view))
);

/* ---------------- 状态刷新 ---------------- */
async function refreshState() {
  try {
    const data = await api("/api/state");
    S.state = data;
    renderState(data);
  } catch (e) {
    console.error(e);
  }
}

function renderState(st) {
  $("#appVer").textContent = st.app.version;
  $("#aboutVer").textContent = st.app.version;

  // 账号
  const cur = (st.account.list || []).find((a) => a.id === st.account.current);
  if (cur) {
    $("#accName").textContent = cur.name;
    $("#accType").textContent = cur.type === "microsoft" ? "微软账号" : "离线账号";
    $("#avatarLetter").textContent = (cur.name || "?").slice(0, 1).toUpperCase();
    $("#statAccount").textContent = cur.name;
    $("#statAccountHint").textContent = cur.type === "microsoft" ? "微软正版账号" : "离线账号";
  } else {
    $("#accName").textContent = "未登录";
    $("#accType").textContent = "点击添加账号";
    $("#avatarLetter").textContent = "A";
    $("#statAccount").textContent = "未登录";
    $("#statAccountHint").textContent = "支持微软 / 离线";
  }

  // Java
  const j = st.java || {};
  const jp = $("#javaPill");
  if (j.major) {
    jp.className = "pill ok";
    jp.querySelector("span").textContent = `Java ${j.major}`;
    jp.title = j.path;
    $("#statJava").textContent = "Java " + j.major;
    $("#statJavaHint").textContent = j.desc || j.path;
  } else {
    jp.className = "pill warn";
    jp.querySelector("span").textContent = "未找到 Java";
    $("#statJava").textContent = "缺少";
    $("#statJavaHint").textContent = "启动时会自动下载";
  }

  // 已安装
  const installed = st.installed || [];
  $("#statInstalled").textContent = installed.length;
  $("#statInstalledHint").textContent = installed.length ? installed.slice(0, 3).join(" · ") : "去版本库下载一个";

  // 版本下拉
  const sel = $("#versionSelect");
  const prev = S.selected || st.config.last_version || installed[0];
  sel.innerHTML = "";
  if (!installed.length) {
    sel.innerHTML = `<option value="">还没有已安装的版本</option>`;
    S.selected = null;
  } else {
    installed.forEach((v) => {
      const o = document.createElement("option");
      o.value = v;
      o.textContent = v;
      sel.appendChild(o);
    });
    S.selected = installed.includes(prev) ? prev : installed[0];
    sel.value = S.selected;
  }

  // 运行状态
  const run = st.running || {};
  const playBtn = $("#playBtn");
  if (run.preparing) {
    playBtn.querySelector("span").textContent = "正在启动…";
  } else if (run.running) {
    playBtn.querySelector("span").textContent = "游戏运行中";
    $("#runState").classList.add("live");
    $("#runState").querySelector("span").textContent = `运行中 · ${run.version} · ${run.uptime}s`;
  } else {
    playBtn.querySelector("span").textContent = "开始游戏";
    $("#runState").classList.remove("live");
    $("#runState").querySelector("span").textContent = "未运行";
  }

  // 设置项（只在不聚焦时回填，避免打断输入）
  const cfg = st.config || {};
  const fill = (id, val) => {
    const el = $(id);
    if (el && document.activeElement !== el) el.value = val == null ? "" : val;
  };
  fill("#memRange", cfg.memory_mb);
  paintRange($("#memRange"));
  $("#memVal").textContent = `${cfg.memory_mb || 4096} MB`;
  fill("#threadsInput", cfg.threads);
  fill("#javaPath", cfg.java_path);
  fill("#gameDir", cfg.game_dir);
  fill("#clientId", cfg.ms_client_id);
  fill("#jvmArgs", cfg.jvm_args);
  $("#autoJava").checked = !!cfg.auto_java;
  $("#offlineName").value = $("#offlineName").value || cfg.player_name || "";
  $("#javaHintText").textContent = j.path ? `当前：${j.path}` : "当前：未找到，启动时自动下载官方 Java";

  $("#dataDir").textContent = st.data_dir;
  $("#osInfo").textContent = st.app.platform;
  $("#lanUrl").textContent = st.lan_url;

  renderAccounts(st.account.list || [], st.account.current);
}

function renderAccounts(list, currentId) {
  $("#accCount").textContent = `${list.length} 个`;
  const box = $("#accountList");
  if (!list.length) {
    box.innerHTML = `<div class="empty">还没有账号，先用离线或微软登录</div>`;
    return;
  }
  box.innerHTML = "";
  list.forEach((a) => {
    const row = document.createElement("div");
    row.className = "row acc-row" + (a.id === currentId ? " installed" : "");
    row.innerHTML = `
      <div class="avatar" style="background:${a.type === "microsoft"
        ? "linear-gradient(150deg,#7c5cff,#22d3ee)"
        : "linear-gradient(150deg,#37e2a0,#22d3ee)"}">${(a.name || "?")[0].toUpperCase()}</div>
      <div class="vname"><b>${a.name}</b>
        <span class="badge ${a.type === "microsoft" ? "release" : "snapshot"}">${a.type === "microsoft" ? "微软" : "离线"}</span>
        <span class="meta">${a.uuid || ""}</span>
      </div>
      <div class="row-actions">
        ${a.id === currentId
          ? `<button class="mini" disabled>当前使用</button>`
          : `<button class="mini primary" data-use="${a.id}">切换</button>`}
        <button class="mini" data-del="${a.id}">删除</button>
      </div>`;
    box.appendChild(row);
  });
  box.querySelectorAll("[data-use]").forEach((b) =>
    b.addEventListener("click", async () => {
      try {
        await post("/api/account/select", { id: b.dataset.use });
        await refreshState();
        toast("已切换账号", "ok");
      } catch (e) { toast(e.message, "err"); }
    })
  );
  box.querySelectorAll("[data-del]").forEach((b) =>
    b.addEventListener("click", async () => {
      try {
        await post("/api/account/remove", { id: b.dataset.del });
        await refreshState();
        toast("已删除账号");
      } catch (e) { toast(e.message, "err"); }
    })
  );
}

/* ---------------- 版本库 ---------------- */
async function loadVersions(force = false) {
  const box = $("#versionList");
  box.innerHTML = `<div class="empty">正在加载版本清单…</div>`;
  try {
    const kind = S.kind === "installed" ? "all" : S.kind;
    const data = await api(`/api/versions?kind=${kind}${force ? "&force=1" : ""}`);
    S.versions = data.versions || [];
    renderVersions();
  } catch (e) {
    box.innerHTML = `<div class="empty">版本清单加载失败：${e.message}</div>`;
  }
}

function renderVersions() {
  const box = $("#versionList");
  const q = S.search.trim().toLowerCase();
  let list = S.versions.filter((v) => !q || v.id.toLowerCase().includes(q));
  if (S.kind === "installed") list = list.filter((v) => v.installed);
  if (!list.length) {
    box.innerHTML = `<div class="empty">${S.kind === "installed" ? "还没有安装任何版本" : "没有匹配的版本"}</div>`;
    return;
  }
  box.innerHTML = "";
  list.slice(0, 200).forEach((v) => {
    const row = document.createElement("div");
    row.className = "row" + (v.installed ? " installed" : "");
    row.dataset.version = v.id;
    row.innerHTML = `
      <div class="vname">
        <b>${v.id}</b>
        <span class="badge ${v.type}">${v.type === "release" ? "正式版" : v.type === "snapshot" ? "快照" : v.type}</span>
        <span class="meta">${fmtDate(v.releaseTime)}</span>
      </div>
      <div class="meta">${v.installed ? "已安装" : "未安装"}</div>
      <div class="row-actions">
        ${v.installed
          ? `<button class="mini" data-install="${v.id}">修复</button>
             <button class="mini primary" data-launch="${v.id}">启动</button>`
          : `<button class="mini primary" data-install="${v.id}">安装</button>`}
      </div>`;
    box.appendChild(row);
  });

  box.querySelectorAll("[data-install]").forEach((b) =>
    b.addEventListener("click", () => startInstall(b.dataset.install, b))
  );
  box.querySelectorAll("[data-launch]").forEach((b) =>
    b.addEventListener("click", () => launch(b.dataset.launch))
  );
}

async function startInstall(vid, btn) {
  try {
    btn.disabled = true;
    btn.textContent = "准备中";
    await post("/api/install", { version: vid });
    S.installing = vid;
    showDock(`正在安装 ${vid}`, "准备中…", 0);
    watchInstall();
  } catch (e) {
    btn.disabled = false;
    btn.textContent = "安装";
    toast(e.message, "err");
  }
}

function watchInstall() {
  clearInterval(S.installTimer);
  S.installTimer = setInterval(async () => {
    try {
      const data = await api("/api/install/status");
      const it = data.install || {};
      if (!it || it.active === false && it.finished === undefined) {
        clearInterval(S.installTimer);
        return;
      }
      const pct = it.percent || 0;
      const sub = `${pct}% · ${fmtBytes(it.done)} / ${fmtBytes(it.total)}${it.speed ? ` · ${it.speed} MB/s` : ""}`;
      showDock(`正在安装 ${it.version || S.installing || ""}`, `${it.stage || ""} ${sub}`, pct);

      const row = document.querySelector(`.row[data-version="${it.version || S.installing}"]`);
      if (row) {
        let bar = row.querySelector(".row-progress");
        if (!bar && it.active) {
          bar = document.createElement("div");
          bar.className = "row-progress";
          bar.innerHTML = "<i></i>";
          row.appendChild(bar);
        }
        if (bar) bar.querySelector("i").style.width = pct + "%";
      }

      if (it.finished) {
        clearInterval(S.installTimer);
        if (it.error) {
          toast("安装失败：" + it.error, "err");
          hideDock();
        } else {
          toast(`${it.version} 安装完成`, "ok");
          hideDock();
        }
        await loadVersions();
        await refreshState();
      }
    } catch (e) {
      clearInterval(S.installTimer);
    }
  }, 600);
}

/* ---------------- 启动 ---------------- */
async function launch(vid) {
  if (!vid) {
    switchView("versions");
    toast("先安装一个版本吧");
    return;
  }
  const btn = $("#playBtn");
  btn.disabled = true;
  try {
    await post("/api/launch", { version: vid });
    showDock(`正在启动 ${vid}`, "检查 Java 与游戏文件…", 6);
    watchLaunch(vid);
  } catch (e) {
    toast(e.message, "err");
    btn.disabled = false;
  }
}

function watchLaunch(vid) {
  let ticks = 0;
  const timer = setInterval(async () => {
    ticks += 1;
    try {
      const st = await api("/api/status");
      const run = st.running || {};
      if (run.error) {
        clearInterval(timer);
        hideDock();
        $("#playBtn").disabled = false;
        toast("启动失败：" + run.error, "err");
        switchView("logs");
        startLogPolling();
        refreshState();
        return;
      }
      if (run.running) {
        clearInterval(timer);
        hideDock();
        $("#playBtn").disabled = false;
        S.logNext = 0;
        $("#console").textContent = "";
        switchView("logs");
        startLogPolling();
        toast("已启动 " + run.version, "ok");
        refreshState();
        return;
      }
      const ins = (st.install || {});
      if (ins.total) {
        showDock(`正在启动 ${vid}`, `${ins.stage || "准备中"} ${ins.percent || 0}%`, ins.percent || 5);
      } else if (!run.preparing && ticks > 3) {
        clearInterval(timer);
        hideDock();
        $("#playBtn").disabled = false;
        refreshState();
      }
      if (ticks > 300) { clearInterval(timer); hideDock(); $("#playBtn").disabled = false; }
    } catch (e) { /* 忽略瞬时错误 */ }
  }, 900);
}

/* ---------------- 日志 ---------------- */
function startLogPolling() {
  clearInterval(S.logTimer);
  const tick = async () => {
    try {
      const data = await api(`/api/logs?after=${S.logNext}`);
      if (data.lines && data.lines.length) {
        const pre = $("#console");
        if (pre.textContent === "等待启动游戏…") pre.textContent = "";
        pre.textContent += data.lines.join("\n") + "\n";
        const lines = pre.textContent.split("\n");
        if (lines.length > 3000) pre.textContent = lines.slice(-2000).join("\n");
        S.logNext = data.next;
        if ($("#autoScroll").checked) pre.scrollTop = pre.scrollHeight;
      }
      if (data.status) {
        const run = data.status.running;
        const rs = $("#runState");
        rs.classList.toggle("live", !!run);
        rs.querySelector("span").textContent = run
          ? `运行中 · ${data.status.version} · ${data.status.uptime}s`
          : "未运行";
      }
    } catch (e) { /* ignore */ }
  };
  tick();
  S.logTimer = setInterval(tick, 900);
}

/* ---------------- 账号 ---------------- */
$("#offlineLogin").addEventListener("click", async () => {
  const name = $("#offlineName").value.trim();
  if (!name) return toast("请输入游戏内名字", "err");
  try {
    await post("/api/account/offline", { name });
    await refreshState();
    toast(`已添加离线账号 ${name}`, "ok");
  } catch (e) { toast(e.message, "err"); }
});

$("#msLogin").addEventListener("click", async () => {
  const btn = $("#msLogin");
  btn.disabled = true;
  btn.textContent = "正在获取…";
  try {
    const data = await post("/api/account/ms/start", {});
    $("#codeBox").classList.remove("hidden");
    $("#userCode").textContent = data.user_code;
    $("#verifyLink").href = data.verification_uri;
    $("#verifyLink").textContent = "打开 " + data.verification_uri.replace(/^https?:\/\//, "") + " ↗";
    $("#msHint").textContent = "在浏览器打开下面的页面，输入上面的代码并登录微软账号，完成后这里会自动继续。";
    btn.textContent = "等待授权…";
    pollMs(data.device_code, data.interval || 5, data.expires_in || 900);
  } catch (e) {
    btn.disabled = false;
    btn.textContent = "获取登录码";
    toast(e.message, "err");
  }
});

function pollMs(deviceCode, interval, expiresIn) {
  clearInterval(S.msTimer);
  const deadline = Date.now() + expiresIn * 1000;
  let wait = interval * 1000;
  const tick = async () => {
    if (Date.now() > deadline) {
      clearInterval(S.msTimer);
      $("#msLogin").disabled = false;
      $("#msLogin").textContent = "重新获取登录码";
      toast("登录码已过期，请重新获取", "err");
      return;
    }
    try {
      const r = await post("/api/account/ms/poll", { device_code: deviceCode });
      if (r.status === "ok") {
        clearInterval(S.msTimer);
        $("#msLogin").disabled = false;
        $("#msLogin").textContent = "获取登录码";
        $("#msHint").textContent = "登录成功！";
        $("#codeBox").classList.add("hidden");
        toast("微软账号登录成功", "ok");
        await refreshState();
      } else if (r.status === "pending") {
        if (r.slow_down) wait += 5000;
      }
    } catch (e) {
      clearInterval(S.msTimer);
      $("#msLogin").disabled = false;
      $("#msLogin").textContent = "重新获取登录码";
      toast(e.message, "err");
    }
  };
  S.msTimer = setInterval(tick, wait);
}

/* ---------------- 设置 ---------------- */
function paintRange(el) {
  const min = Number(el.min), max = Number(el.max);
  const pct = ((Number(el.value) - min) / (max - min)) * 100;
  el.style.background = `linear-gradient(90deg, #7c5cff 0%, #22d3ee ${pct}%, rgba(255,255,255,.12) ${pct}%)`;
}

$("#memRange").addEventListener("input", (e) => {
  $("#memVal").textContent = `${e.target.value} MB`;
  paintRange(e.target);
});

$("#saveSettings").addEventListener("click", async () => {
  try {
    await post("/api/settings", {
      config: {
        memory_mb: Number($("#memRange").value),
        threads: Number($("#threadsInput").value) || 16,
        java_path: $("#javaPath").value.trim(),
        game_dir: $("#gameDir").value.trim(),
        ms_client_id: $("#clientId").value.trim(),
        jvm_args: $("#jvmArgs").value.trim(),
        auto_java: $("#autoJava").checked,
        player_name: $("#offlineName").value.trim() || "Aloxaz",
      },
    });
    toast("设置已保存", "ok");
    await refreshState();
  } catch (e) { toast(e.message, "err"); }
});

/* ---------------- 任务条 ---------------- */
function showDock(title, sub, pct) {
  $("#dock").classList.remove("hidden");
  $("#dockTitle").textContent = title;
  $("#dockSub").textContent = sub;
  $("#dockBar").style.width = Math.max(2, pct) + "%";
}
function hideDock() { $("#dock").classList.add("hidden"); }
$("#dockClose").addEventListener("click", hideDock);

/* ---------------- 事件绑定 ---------------- */
$("#playBtn").addEventListener("click", () => {
  if (S.state && S.state.running && S.state.running.running) return switchView("logs");
  launch(S.selected);
});
$("#versionSelect").addEventListener("change", (e) => { S.selected = e.target.value; });

$("#typeChips").addEventListener("click", (e) => {
  const btn = e.target.closest(".chip");
  if (!btn) return;
  $$("#typeChips .chip").forEach((c) => c.classList.toggle("active", c === btn));
  S.kind = btn.dataset.kind;
  loadVersions();
});
$("#versionSearch").addEventListener("input", (e) => { S.search = e.target.value; renderVersions(); });
$("#refreshVersions").addEventListener("click", () => loadVersions(true));

$("#clearLogs").addEventListener("click", () => {
  $("#console").textContent = "";
  S.logNext = 0;
});
$("#stopGame").addEventListener("click", async () => {
  try {
    const r = await post("/api/stop", {});
    toast(r.message || "已发送结束指令");
    await refreshState();
  } catch (e) { toast(e.message, "err"); }
});
$("#accountChip").addEventListener("click", () => switchView("account"));

/* ---------------- 启动 ---------------- */
window.addEventListener("hashchange", () => {
  const name = location.hash.slice(1);
  if (VIEW_META[name]) {
    $$(".rail-btn").forEach((b) => b.classList.toggle("active", b.dataset.view === name));
    $$(".view").forEach((v) => v.classList.toggle("active", v.id === "view-" + name));
    const meta = VIEW_META[name];
    $("#viewTitle").textContent = meta[0];
    $("#viewSub").textContent = meta[1];
    if (name === "logs") startLogPolling();
  }
});

(async function init() {
  await refreshState();
  await loadVersions();
  const start = location.hash.slice(1);
  if (VIEW_META[start]) switchView(start);
  setInterval(refreshState, 4000);
})();