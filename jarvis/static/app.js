/* J.A.R.V.I.S. Autonomous Command Center — Zero secrets in frontend! */
(() => {
  'use strict';

  const el = (id) => document.getElementById(id);
  const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
  const safeHref = (u) => /^https?:\/\//i.test(String(u || '')) ? String(u) : '#';

  let sessionToken = sessionStorage.getItem('jarvis_session_token') || '';
  let wakeEnabled = false;
  let followUpUntil = 0;
  let isSpeaking = false;
  let activeRec = null;
  let restartTimer = null;
  let orbState = 'idle'; // idle | wake | listening | thinking | speaking | locked

  // --- Authenticated API Helper ---
  async function api(path, opts = {}) {
    const headers = { 'Content-Type': 'application/json', ...(opts.headers || {}) };
    if (sessionToken) headers.Authorization = `Bearer ${sessionToken}`;
    const res = await fetch(path, { ...opts, headers, credentials: 'same-origin' });
    let data = {};
    try { data = await res.json(); } catch {}
    if (res.status === 401 && path !== '/api/auth/login') {
      showLogin();
      throw new Error(data.detail || 'Authentication required.');
    }
    if (res.status === 423) {
      showLock();
      throw new Error(data.error || 'Emergency lock active.');
    }
    if (!res.ok) {
      throw new Error(data.detail || data.error || `HTTP ${res.status}`);
    }
    return data;
  }

  function showLogin() {
    el('loginOverlay').classList.remove('hidden');
  }
  function hideLogin() {
    el('loginOverlay').classList.add('hidden');
  }
  function showLock() {
    orbState = 'locked';
    el('globalDot').className = 'status-dot locked';
    el('globalStatus').textContent = 'EMERGENCY LOCK ACTIVE';
    el('lockOverlay').classList.remove('hidden');
    stopWake();
  }
  function hideLock() {
    orbState = 'idle';
    el('globalDot').className = 'status-dot';
    el('lockOverlay').classList.add('hidden');
  }

  // --- Arc Reactor Holographic Canvas ---
  const canvas = el('reactorCanvas');
  const ctx = canvas.getContext('2d');
  let angle = 0;
  function drawReactor(ts) {
    const w = canvas.width, h = canvas.height, cx = w / 2, cy = h / 2;
    ctx.clearRect(0, 0, w, h);
    angle += orbState === 'thinking' ? 0.055 : orbState === 'listening' ? 0.036 : orbState === 'speaking' ? 0.044 : orbState === 'wake' ? 0.018 : 0.011;
    const pulse = orbState === 'listening' ? 1 + Math.sin(ts * 0.014) * 0.075 : orbState === 'speaking' ? 1 + Math.sin(ts * 0.018) * 0.055 : 1 + Math.sin(ts * 0.003) * 0.025;
    const col = orbState === 'locked' ? '#ef4444' : orbState === 'listening' ? '#f59e0b' : orbState === 'speaking' ? '#22d3ee' : orbState === 'wake' ? '#22c55e' : '#38bdf8';

    const g = ctx.createRadialGradient(cx, cy, 24, cx, cy, 178 * pulse);
    g.addColorStop(0, orbState === 'locked' ? 'rgba(239,68,68,0.3)' : orbState === 'listening' ? 'rgba(245,158,11,0.3)' : orbState === 'wake' ? 'rgba(34,197,94,0.24)' : 'rgba(34,211,238,0.26)');
    g.addColorStop(1, 'rgba(0,0,0,0)');
    ctx.fillStyle = g;
    ctx.beginPath(); ctx.arc(cx, cy, 178 * pulse, 0, Math.PI * 2); ctx.fill();

    ctx.strokeStyle = 'rgba(148,163,184,0.22)'; ctx.lineWidth = 2;
    ctx.beginPath(); ctx.arc(cx, cy, 156, 0, Math.PI * 2); ctx.stroke();

    ctx.save(); ctx.translate(cx, cy); ctx.rotate(angle);
    ctx.strokeStyle = col; ctx.lineWidth = 5; ctx.lineCap = 'round';
    for (let i = 0; i < 3; i++) {
      const s = i * ((Math.PI * 2) / 3) + 0.18;
      ctx.beginPath(); ctx.arc(0, 0, 120 * pulse, s, s + 1.15); ctx.stroke();
    }
    ctx.restore();

    ctx.save(); ctx.translate(cx, cy); ctx.rotate(-angle * 1.45);
    ctx.strokeStyle = col; ctx.globalAlpha = 0.65; ctx.lineWidth = 3;
    for (let i = 0; i < 4; i++) {
      const s = i * (Math.PI / 2) + 0.25;
      ctx.beginPath(); ctx.arc(0, 0, 92, s, s + 0.72); ctx.stroke();
    }
    ctx.restore();

    ctx.beginPath(); ctx.arc(cx, cy, 62 * pulse, 0, Math.PI * 2);
    ctx.strokeStyle = col; ctx.lineWidth = 2.5; ctx.stroke();
    requestAnimationFrame(drawReactor);
  }
  requestAnimationFrame(drawReactor);

  function setOrb(state, text) {
    orbState = state;
    el('orbState').textContent = state === 'idle' ? 'TAP' : state === 'wake' ? 'READY' : state.toUpperCase();
    el('orbSub').textContent = state === 'wake' ? 'HEY JARVIS' : state === 'speaking' ? 'STOP' : 'VOICE';
    if (text !== undefined) el('liveTranscript').textContent = text;
  }

  // --- Voice Synthesis (ElevenLabs Deep Male Backend + Deep British Male Fallback) ---
  let voiceCfg = { elevenlabs_configured: false, voice_id: 'onwK4e9ZLuTAKqWW03F9', fallback_pitch: 0.76, fallback_rate: 0.92 };
  let activeAudio = null;

  async function loadVoiceConfig() {
    try {
      voiceCfg = await api('/api/voice/config');
      const sel = el('voicePresetSelect');
      if (sel && Array.isArray(voiceCfg.presets)) {
        sel.innerHTML = voiceCfg.presets.map((p) => `<option value="${esc(p.id)}">${esc(p.name)} — ${esc(p.accent)} (${esc(p.description)})</option>`).join('');
        sel.value = voiceCfg.voice_id;
      }
      const pill = el('voiceEnginePill');
      if (pill) {
        pill.textContent = voiceCfg.elevenlabs_configured ? 'ElevenLabs' : 'Deep Fallback';
        pill.className = `pill ${voiceCfg.elevenlabs_configured ? 'ok' : 'warn'}`;
      }
    } catch {}
  }

  function stopSpeaking() {
    if (activeAudio) {
      try { activeAudio.pause(); activeAudio.src = ''; } catch {}
      activeAudio = null;
    }
    if ('speechSynthesis' in window) {
      try { speechSynthesis.cancel(); } catch {}
    }
    isSpeaking = false;
  }

  function pickJarvisVoice() {
    if (!('speechSynthesis' in window)) return null;
    const vs = speechSynthesis.getVoices();
    const excludeFemale = /female|zira|hazel|susan|samantha|victoria|kate|serena|libby|sonia|heera|veena|tessa|karen|moira|fiona|aria|jenny|cortana|emma|amy/i;
    return vs.find((v) => /en-GB/i.test(v.lang) && /daniel|george|arthur|oliver|ryan|brian|alfie|uk english male|male/i.test(v.name) && !excludeFemale.test(v.name))
      || vs.find((v) => /en-GB/i.test(v.lang) && !excludeFemale.test(v.name))
      || vs.find((v) => /^en/i.test(v.lang) && /daniel|george|adam|brian|david|mark|alex|rishi|prabhat|guy|andrew|christopher|eric|male/i.test(v.name) && !excludeFemale.test(v.name))
      || vs.find((v) => /^en/i.test(v.lang) && !excludeFemale.test(v.name))
      || vs[0] || null;
  }

  function finishSpeaking() {
    isSpeaking = false;
    activeAudio = null;
    if (wakeEnabled) {
      setOrb(Date.now() < followUpUntil ? 'listening' : 'wake', 'Listening for "Hey Jarvis"...');
      scheduleRestart(250);
    } else if (orbState === 'speaking') {
      setOrb('idle');
    }
  }

  function speakFallback(text) {
    if (!('speechSynthesis' in window)) { finishSpeaking(); return; }
    try {
      const u = new SpeechSynthesisUtterance(String(text).replace(/[*_`#•]/g, '').replace(/https?:\/\/\S+/g, 'the link'));
      const v = pickJarvisVoice();
      if (v) u.voice = v;
      u.rate = voiceCfg.fallback_rate || 0.92;
      u.pitch = voiceCfg.fallback_pitch || 0.76; // Deep baritone pitch
      isSpeaking = true;
      u.onstart = () => setOrb('speaking');
      u.onend = finishSpeaking;
      u.onerror = finishSpeaking;
      speechSynthesis.speak(u);
    } catch { finishSpeaking(); }
  }

  async function speak(text) {
    stopRec();
    stopSpeaking();
    isSpeaking = true;
    setOrb('speaking');
    if (voiceCfg.elevenlabs_configured && sessionToken) {
      try {
        const res = await fetch('/api/voice/speak', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${sessionToken}` },
          credentials: 'same-origin',
          body: JSON.stringify({ text: String(text), voice_id: voiceCfg.voice_id }),
        });
        if (!res.ok) throw new Error(`TTS HTTP ${res.status}`);
        const blob = await res.blob();
        const url = URL.createObjectURL(blob);
        const audio = new Audio(url);
        activeAudio = audio;
        audio.onended = () => { URL.revokeObjectURL(url); finishSpeaking(); };
        audio.onerror = () => { URL.revokeObjectURL(url); speakFallback(text); };
        await audio.play();
        return;
      } catch {
        // Fall through cleanly to deep male local voice
      }
    }
    speakFallback(text);
  }

  function stopRec() {
    if (restartTimer) { clearTimeout(restartTimer); restartTimer = null; }
    if (activeRec) { try { activeRec.onend = null; activeRec.onerror = null; activeRec.stop(); } catch {} activeRec = null; }
  }
  function scheduleRestart(ms = 350) {
    if (!wakeEnabled || isSpeaking) return;
    if (restartTimer) clearTimeout(restartTimer);
    restartTimer = setTimeout(() => { if (wakeEnabled && !isSpeaking) startWakeLoop(); }, ms);
  }
  function extractAfterWake(t) {
    const m = t.match(/\b(?:hey|hi|hello|ok|okay)?\s*(?:j\.?a\.?r\.?v\.?i\.?s\.?|jaarvis|jarves)\b[,.\s!?]*(.*)/i);
    return m ? (m[1] || '').trim() : null;
  }

  function startWakeLoop() {
    const SR = window.SpeechRecognition || window.webkitSpeechRecognition;
    if (!SR) {
      wakeEnabled = false;
      el('wakeToggleBtn').textContent = 'Hey Jarvis: N/A';
      el('liveTranscript').textContent = 'Use Chrome (Android) or Safari (iOS) for wake-word voice.';
      return;
    }
    stopRec();
    try {
      const rec = new SR();
      activeRec = rec;
      rec.lang = 'en-IN';
      rec.continuous = true;
      rec.interimResults = true;
      rec.onstart = () => { if (!isSpeaking) setOrb('wake', 'Live · Say "Hey Jarvis" anytime'); };
      rec.onresult = (e) => {
        if (isSpeaking) return;
        for (let i = e.resultIndex; i < e.results.length; i++) {
          const r = e.results[i];
          const text = (r[0]?.transcript || '').trim();
          if (!text) continue;
          const after = extractAfterWake(text);
          if (!r.isFinal) {
            if (after !== null || Date.now() < followUpUntil) el('liveTranscript').textContent = `Heard: "${text}"`;
            continue;
          }
          if (after !== null) {
            if (after.length >= 2) {
              followUpUntil = Date.now() + 10000;
              sendMessage(after, true);
            } else {
              followUpUntil = Date.now() + 12000;
              speak('At your service, sir.');
            }
            return;
          }
          if (Date.now() < followUpUntil) {
            followUpUntil = Date.now() + 10000;
            sendMessage(text, true);
            return;
          }
        }
      };
      rec.onend = () => { activeRec = null; if (wakeEnabled && !isSpeaking) scheduleRestart(320); };
      rec.start();
    } catch { scheduleRestart(700); }
  }

  function stopWake() {
    wakeEnabled = false;
    el('wakeToggleBtn').textContent = 'Hey Jarvis: OFF';
    el('wakeToggleBtn').classList.remove('active-wake');
    stopRec();
  }

  // --- Chat ---
  function formatRichText(raw) {
    const blocks = [];
    const tokenized = String(raw ?? '').replace(/```([a-zA-Z0-9_+-]*)\n?([\s\S]*?)```/g, (_, _lang, code) => {
      const idx = blocks.length;
      blocks.push(`<pre style="margin:8px 0;padding:10px;border-radius:8px;background:#030712;border:1px solid rgba(56,189,248,0.28);overflow-x:auto;font-family:ui-monospace,monospace;font-size:12px;color:#e2e8f0;white-space:pre;"><code>${esc(code.replace(/\n$/, ''))}</code></pre>`);
      return `\u0000CODE_${idx}\u0000`;
    });
    let html = esc(tokenized)
      .replace(/`([^`\n]+)`/g, (_, c) => `<code style="background:rgba(15,23,42,0.8);padding:1px 4px;border-radius:4px;color:#7dd3fc;">${c}</code>`)
      .replace(/\*\*([^*\n]+)\*\*/g, '<strong>$1</strong>')
      .replace(/\n/g, '<br/>');
    blocks.forEach((b, i) => { html = html.replace(`\u0000CODE_${i}\u0000`, b); });
    return html;
  }

  function appendMsg(role, text, meta = '') {
    const div = document.createElement('div');
    div.className = `msg ${role}`;
    div.innerHTML = `<div>${role === 'assistant' ? formatRichText(text) : esc(text).replace(/\n/g, '<br/>')}</div>${meta ? `<div class="meta">${esc(meta)}</div>` : ''}`;
    el('chatLog').appendChild(div);
    el('chatLog').scrollTop = el('chatLog').scrollHeight;
  }

  async function sendMessage(text, spoken = false) {
    if (!text.trim()) return;
    appendMsg('user', text);
    el('chatInput').value = '';
    setOrb('thinking', `Processing: "${text}"`);
    try {
      const res = await api('/api/chat', { method: 'POST', body: JSON.stringify({ message: text }) });
      const steps = res.plan?.steps?.length || 0;
      const parts = [];
      if (res.confidence_label) parts.push(res.confidence_label);
      if (res.route) parts.push(res.route.replace('_', ' '));
      if (steps) parts.push(`${steps} step(s)`);
      if (res.sources?.length) parts.push(`Sources: ${res.sources.map((s) => s.source).filter(Boolean).join(', ')}`);
      if (res.warnings?.length) parts.push(`⚠ ${res.warnings[0]}`);
      appendMsg('assistant', res.reply, parts.join(' · '));
      if (spoken) speak(res.reply);
      else setOrb(wakeEnabled ? 'wake' : 'idle', 'Standing by.');
      loadStatus();
      loadTasks();
    } catch (err) {
      appendMsg('assistant', `Error: ${err.message}`);
      setOrb(wakeEnabled ? 'wake' : 'idle');
    }
  }

  // --- Data Loaders ---
  async function loadStatus() {
    try {
      const st = await api('/api/status');
      if (st.failsafe?.locked) return showLock();
      el('globalDot').className = 'status-dot';
      el('globalStatus').textContent = `Operational · ${st.config.llm_provider.toUpperCase()} Core`;
      el('mSecurity').textContent = st.audit_integrity.ok ? 'Verified' : 'TAMPERED';
      el('mSecurity').className = `v ${st.audit_integrity.ok ? 'ok' : 'danger'}`;
      const activeAi = st.active_ai || st.config.llm_provider || 'autonomous_local';
      el('mProvider').textContent = activeAi === 'autonomous_local' ? 'Auto Local' : activeAi.toUpperCase();
      el('mNetwork').textContent = st.network.isolated ? 'Isolated' : 'Guarded';
      el('mNetwork').className = `v ${st.network.isolated ? 'danger' : 'ok'}`;
      el('mMemory').textContent = `${st.memory.total} items`;
      el('browserModePill').textContent = st.browser.playwright_package ? 'Playwright Ready' : 'Safe Fallback';
    } catch {}
  }

  async function loadTasks() {
    try {
      const d = await api('/api/tasks');
      el('tasksList').innerHTML = (d.tasks || []).length
        ? d.tasks.map((t) => `
          <div class="item">
            <div class="item-top"><strong>${esc(t.goal)}</strong><span class="pill ${t.status === 'done' ? 'ok' : t.status === 'cancelled' || t.status === 'failed' ? 'danger' : 'warn'}">${esc(t.status)}</span></div>
            ${t.steps.map((s) => `<div class="muted mono">${s.index}. [${esc(s.status)}] ${esc(s.description)} ${s.error ? '— ' + esc(s.error) : ''}</div>`).join('')}
          </div>`).join('')
        : '<div class="muted">No tasks executed yet.</div>';
    } catch {}
  }

  async function loadIntel() {
    try {
      const d = await api('/api/intel');
      el('intelMeta').textContent = d.last_date ? `Last sync: ${d.last_date} · ${d.sources_ok} sources · ${d.count} screened stories` : 'No news synced yet. Click Sync Now.';
      el('intelList').innerHTML = (d.items || []).length
        ? d.items.map((it) => `
          <div class="item">
            <div class="item-top"><span class="pill">${esc(it.source)} · ${esc(it.category)}</span><a href="${esc(safeHref(it.url))}" target="_blank" rel="noopener noreferrer" style="color:var(--blue-bright);text-decoration:none;font-size:12px;">Read ↗</a></div>
            <div>${esc(it.title)}</div>
          </div>`).join('')
        : '<div class="muted">No cached headlines yet.</div>';
    } catch {}
  }

  async function loadApps() {
    try {
      const d = await api('/api/apps');
      el('appsList').innerHTML = d.apps.map((a) => `
        <div class="item">
          <div class="item-top"><strong>${esc(a.name)}</strong><span class="pill ${a.allowed ? 'ok' : 'warn'}">${a.allowed ? 'Allowed' : 'Restricted'}</span></div>
          <div class="muted">${esc(a.description)}</div>
        </div>`).join('') + (d.timers || []).map((t) => `<div class="item"><div class="item-top"><strong>Timer: ${esc(t.label)}</strong><span class="pill ok">${t.remaining_seconds}s left</span></div></div>`).join('');
      el('activityList').innerHTML = (d.activity || []).length
        ? d.activity.map((x) => `<div class="item mono">${esc(x.app)}.${esc(x.action)} — ${esc(x.status)} (${esc(x.detail)})</div>`).join('')
        : '<div class="muted">No application activity recorded yet.</div>';
    } catch {}
  }

  async function loadMemory(q = '') {
    try {
      const d = await api(`/api/memory${q ? `?q=${encodeURIComponent(q)}` : ''}`);
      el('memoryList').innerHTML = (d.items || []).length
        ? d.items.map((m) => `
          <div class="item">
            <div class="item-top"><span class="pill">${esc(m.scope)} · ${m.encrypted ? 'Encrypted' : 'Plain'}</span><button class="btn danger" data-del-mem="${esc(m.id)}" style="padding:3px 8px;font-size:11px;">Delete</button></div>
            <div>${esc(m.content)}</div>
          </div>`).join('')
        : '<div class="muted">No memory entries found.</div>';
      el('memoryList').querySelectorAll('[data-del-mem]').forEach((b) => {
        b.onclick = async () => {
          const pin = prompt('Enter Owner Step-Up PIN to delete memory:');
          if (pin === null) return;
          try { await api(`/api/memory/${b.dataset.delMem}?pin=${encodeURIComponent(pin)}`, { method: 'DELETE' }); loadMemory(q); loadStatus(); }
          catch (err) { alert(err.message); }
        };
      });
    } catch {}
  }

  async function loadSecurity() {
    try {
      const [p, a] = await Promise.all([api('/api/security/permissions'), api('/api/security/audit?limit=30')]);
      const perms = p.permissions || {};
      el('permsList').innerHTML = Object.entries(perms).map(([app, scopes]) =>
        Object.entries(scopes).map(([act, allowed]) => `
          <div class="item"><div class="item-top">
            <span class="mono">${esc(app)}.${esc(act)}</span>
            <button class="btn ${allowed ? 'ok' : ''}" data-perm-app="${esc(app)}" data-perm-act="${esc(act)}" data-perm-val="${allowed ? '0' : '1'}" style="padding:4px 10px;font-size:11px;">
              ${allowed ? 'Enabled (Click to Revoke)' : 'Denied (PIN to Enable)'}
            </button>
          </div></div>`).join('')
      ).join('');
      el('permsList').querySelectorAll('[data-perm-app]').forEach((b) => {
        b.onclick = async () => {
          const enable = b.dataset.permVal === '1';
          const pin = enable ? (prompt('Enter Owner Step-Up PIN to enable this permission:') || '') : '';
          if (enable && !pin) return;
          try {
            await api('/api/security/permissions', { method: 'POST', body: JSON.stringify({ app: b.dataset.permApp, action: b.dataset.permAct, allowed: enable, pin }) });
            loadSecurity();
          } catch (err) { alert(err.message); }
        };
      });

      el('auditIntegrityPill').textContent = a.integrity.ok ? `Verified (${a.integrity.entries})` : 'TAMPERED';
      el('auditIntegrityPill').className = `pill ${a.integrity.ok ? 'ok' : 'danger'}`;
      el('alertsList').innerHTML = (a.alerts || []).length
        ? a.alerts.map((al) => `<div class="item"><span class="pill ${al.severity === 'critical' ? 'danger' : 'warn'}">${esc(al.severity)}</span> ${esc(al.message)}</div>`).join('')
        : '<div class="muted">No suspicious activity alerts.</div>';
      el('quarantineList').innerHTML = (a.quarantine || []).length
        ? a.quarantine.map((q) => `<div class="item mono">${esc(q.name)} (${q.size_bytes} B)</div>`).join('')
        : '<div class="muted">Quarantine empty.</div>';
      el('auditTableBody').innerHTML = (a.entries || []).map((e) => `
        <tr><td class="mono">${esc((e.iso || '').slice(11, 19))}</td><td class="mono">${esc(e.event)}</td><td>${esc(e.actor)}</td><td><span class="pill ${e.severity === 'critical' ? 'danger' : e.severity === 'warning' ? 'warn' : 'ok'}">${esc(e.severity)}</span></td><td class="mono muted">${esc((e.hash || '').slice(0, 10))}</td></tr>`).join('');
    } catch {}
  }

  async function loadUpgrades() {
    try {
      const u = await api('/api/upgrades');
      el('upgradesList').innerHTML = (u.proposals || []).length
        ? u.proposals.map((p) => `
          <div class="item">
            <div class="item-top"><strong>${esc(p.title)}</strong><span class="pill ${p.status === 'applied' || p.status === 'tested_pass' ? 'ok' : p.status === 'tested_fail' ? 'danger' : 'warn'}">${esc(p.status)}</span></div>
            <div class="muted mono" style="margin-bottom:8px;">${esc(p.target_path)} · sha256:${esc((p.sha256 || '').slice(0, 12))}</div>
            <div class="row wrap">
              <button class="btn" data-utest="${esc(p.id)}">Test in Sandbox</button>
              <button class="btn ok" data-uapply="${esc(p.id)}">Approve &amp; Apply (PIN)</button>
              <button class="btn danger" data-uroll="${esc(p.id)}">Rollback (PIN)</button>
            </div>
          </div>`).join('')
        : '<div class="muted">No upgrade proposals yet.</div>';
      el('upgradesList').querySelectorAll('[data-utest]').forEach((b) => b.onclick = async () => {
        try { const r = await api(`/api/upgrades/proposals/${b.dataset.utest}/test`, { method: 'POST' }); alert(r.passed ? 'Sandbox test PASSED!' : `Sandbox test FAILED:\n${r.stderr}`); loadUpgrades(); }
        catch (err) { alert(err.message); }
      });
      el('upgradesList').querySelectorAll('[data-uapply]').forEach((b) => b.onclick = async () => {
        const pin = prompt('Enter Owner Step-Up PIN to approve & deploy:');
        if (!pin) return;
        try { await api(`/api/upgrades/proposals/${b.dataset.uapply}/apply`, { method: 'POST', body: JSON.stringify({ pin, owner_approved: true }) }); alert('Upgrade deployed with backup.'); loadUpgrades(); }
        catch (err) { alert(err.message); }
      });
      el('upgradesList').querySelectorAll('[data-uroll]').forEach((b) => b.onclick = async () => {
        const pin = prompt('Enter Owner Step-Up PIN to rollback:');
        if (!pin) return;
        try { await api(`/api/upgrades/proposals/${b.dataset.uroll}/rollback`, { method: 'POST', body: JSON.stringify({ pin }) }); alert('Rolled back.'); loadUpgrades(); }
        catch (err) { alert(err.message); }
      });
      el('backupsList').innerHTML = (u.backups || []).length
        ? u.backups.map((b) => `<div class="item mono">${esc(b.id)} · ${esc(b.label)} · ${b.files} files</div>`).join('')
        : '<div class="muted">No backups yet.</div>';
    } catch {}
  }

  // --- Wire Events ---
  document.querySelectorAll('.nav-btn').forEach((btn) => {
    btn.onclick = () => {
      document.querySelectorAll('.nav-btn').forEach((b) => b.classList.remove('active'));
      btn.classList.add('active');
      document.querySelectorAll('.tab-panel').forEach((p) => p.classList.add('hidden'));
      el(`tab-${btn.dataset.tab}`).classList.remove('hidden');
      if (btn.dataset.tab === 'tasks') loadTasks();
      if (btn.dataset.tab === 'intel') loadIntel();
      if (btn.dataset.tab === 'browser') loadApps();
      if (btn.dataset.tab === 'memory') loadMemory();
      if (btn.dataset.tab === 'security') loadSecurity();
      if (btn.dataset.tab === 'upgrades') loadUpgrades();
    };
  });

  el('loginForm').onsubmit = async (e) => {
    e.preventDefault();
    el('loginError').textContent = '';
    try {
      const d = await api('/api/auth/login', { method: 'POST', body: JSON.stringify({ password: el('loginPassword').value }) });
      sessionToken = d.token;
      sessionStorage.setItem('jarvis_session_token', sessionToken);
      el('loginPassword').value = '';
      hideLogin();
      if (d.failsafe?.locked) showLock();
      else {
        loadStatus();
        loadVoiceConfig();
        if (!el('chatLog').children.length) appendMsg('assistant', `Welcome back, ${d.owner_name}. All subsystems are guarded and ready.`, 'security verified');
      }
    } catch (err) {
      el('loginError').textContent = err.message;
    }
  };

  el('logoutBtn').onclick = async () => {
    try { await api('/api/auth/logout', { method: 'POST' }); } catch {}
    sessionToken = '';
    sessionStorage.removeItem('jarvis_session_token');
    stopWake();
    stopSpeaking();
    showLogin();
  };

  el('emergencyStopBtn').onclick = async () => {
    if (!confirm('Engage EMERGENCY STOP? This immediately terminates tasks, revokes sessions, and isolates outbound network.')) return;
    try { await api('/api/failsafe/emergency-stop', { method: 'POST', body: JSON.stringify({ reason: 'Owner pressed HUD Emergency Stop button' }) }); } catch {}
    sessionToken = '';
    sessionStorage.removeItem('jarvis_session_token');
    stopSpeaking();
    showLock();
  };

  el('recoverForm').onsubmit = async (e) => {
    e.preventDefault();
    el('recoverError').textContent = '';
    try {
      await api('/api/failsafe/recover', { method: 'POST', body: JSON.stringify({ password: el('recoverPassword').value, pin: el('recoverPin').value }) });
      el('recoverPassword').value = ''; el('recoverPin').value = '';
      hideLock();
      showLogin();
    } catch (err) {
      el('recoverError').textContent = err.message;
    }
  };

  el('chatForm').onsubmit = (e) => { e.preventDefault(); sendMessage(el('chatInput').value, false); };
  el('orbBtn').onclick = () => {
    if (isSpeaking) { stopSpeaking(); setOrb(wakeEnabled ? 'wake' : 'idle'); return; }
    if (wakeEnabled) { followUpUntil = Date.now() + 12000; setOrb('listening', 'Listening...'); return; }
    const SR = window.SpeechRecognition || window.webkitSpeechRecognition;
    if (!SR) return appendMsg('assistant', 'Voice recognition is not supported in this browser.');
    const rec = new SR(); rec.lang = 'en-IN';
    rec.onstart = () => setOrb('listening', 'Speak now...');
    rec.onresult = (e) => { const t = e.results[0]?.[0]?.transcript || ''; if (t) sendMessage(t, true); };
    rec.onerror = () => setOrb('idle');
    rec.onend = () => { if (orbState === 'listening') setOrb('idle'); };
    rec.start();
  };
  el('wakeToggleBtn').onclick = () => {
    wakeEnabled = !wakeEnabled;
    el('wakeToggleBtn').textContent = wakeEnabled ? 'Hey Jarvis: ON' : 'Hey Jarvis: OFF';
    el('wakeToggleBtn').classList.toggle('active-wake', wakeEnabled);
    if (wakeEnabled) startWakeLoop();
    else { stopWake(); setOrb('idle', 'Wake-word paused.'); }
  };
  el('voicePresetSelect').onchange = async (e) => {
    const vid = e.target.value;
    try { voiceCfg = await api('/api/voice/select', { method: 'POST', body: JSON.stringify({ voice_id: vid }) }); }
    catch { voiceCfg.voice_id = vid; }
  };
  el('testVoiceBtn').onclick = () => speak('Good day, sir. Deep voice systems are online and all security boundaries remain nominal.');

  el('refreshTasksBtn').onclick = loadTasks;
  el('syncIntelBtn').onclick = async () => { el('intelMeta').textContent = 'Syncing global sources...'; try { await api('/api/intel/sync', { method: 'POST' }); } catch (err) { alert(err.message); } loadIntel(); };
  el('speakNewsBtn').onclick = async () => { try { const d = await api('/api/intel'); const top = (d.items || []).slice(0, 5); speak(top.length ? top.map((x, i) => `Story ${i + 1}: ${x.title}`).join('. ') : 'No news cached yet.'); } catch {} };

  el('browserSearchForm').onsubmit = async (e) => {
    e.preventDefault();
    try {
      const r = await api('/api/browser/search', { method: 'POST', body: JSON.stringify({ query: el('browserQuery').value }) });
      el('browserResults').innerHTML = (r.results || []).map((x) => `<div class="item"><a href="${esc(safeHref(x.url))}" target="_blank" rel="noopener noreferrer" style="color:var(--blue-bright);text-decoration:none;">${esc(x.title)}</a></div>`).join('') || '<div class="muted">No results.</div>';
    } catch (err) { alert(err.message); }
  };
  el('browserReadForm').onsubmit = async (e) => {
    e.preventDefault();
    try {
      const r = await api('/api/browser/read', { method: 'POST', body: JSON.stringify({ url: el('browserUrl').value }) });
      el('browserResults').innerHTML = `<div class="item"><div class="item-top"><strong>${esc(r.title)}</strong><span class="pill ${r.injection_flagged ? 'danger' : 'ok'}">${r.injection_flagged ? 'Injection Flagged' : 'Screened'}</span></div><div class="muted">${esc(r.excerpt)}</div></div>`;
    } catch (err) { alert(err.message); }
  };
  el('timerForm').onsubmit = async (e) => {
    e.preventDefault();
    try { await api('/api/apps/timers', { method: 'POST', body: JSON.stringify({ label: el('timerLabel').value, seconds: parseInt(el('timerSeconds').value, 10) || 60 }) }); loadApps(); }
    catch (err) { alert(err.message); }
  };

  el('memoryForm').onsubmit = async (e) => {
    e.preventDefault();
    try { await api('/api/memory', { method: 'POST', body: JSON.stringify({ scope: el('memScope').value, content: el('memContent').value }) }); el('memContent').value = ''; loadMemory(); loadStatus(); }
    catch (err) { alert(err.message); }
  };
  el('memSearchBtn').onclick = () => loadMemory(el('memSearch').value);
  el('refreshSecBtn').onclick = () => { loadSecurity(); loadStatus(); };

  el('upgradeForm').onsubmit = async (e) => {
    e.preventDefault();
    try {
      await api('/api/upgrades/proposals', { method: 'POST', body: JSON.stringify({ title: el('upgTitle').value, target_path: el('upgPath').value, code: el('upgCode').value }) });
      el('upgTitle').value = ''; el('upgPath').value = ''; el('upgCode').value = '';
      loadUpgrades();
    } catch (err) { alert(err.message); }
  };
  el('backupBtn').onclick = async () => { try { await api('/api/upgrades/backup', { method: 'POST' }); loadUpgrades(); } catch (err) { alert(err.message); } };

  // --- Boot ---
  fetch('/api/health').then((r) => r.json()).then((h) => {
    if (h.failsafe?.locked) { hideLogin(); showLock(); }
    else if (sessionToken) { hideLogin(); loadStatus(); }
    else showLogin();
  }).catch(() => showLogin());
})();
