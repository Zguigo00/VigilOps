class OnCallConsoleApp {
    constructor() {
        this.apiBaseUrl = '/api';
        this.sessionId = this.generateSessionId();
        this.isBusy = false;
        this.rolesMap = {
            general: '全能运维助手',
            sre: '值班 SRE 专家',
            dba: '数据库诊断专家',
            kb: '知识库架构顾问'
        };
        this.sessions = this.loadSessions();

        this.bindDom();
        this.initMarkdown();
        this.loadRoles();
        this.refreshHealth();
        this.renderHistorySidebar();
    }

    bindDom() {
        this.welcomeEl = document.getElementById('welcomeGreeting');
        this.messagesEl = document.getElementById('chatMessages');
        this.inputEl = document.getElementById('messageInput');
        this.sendBtn = document.getElementById('sendButton');
        this.roleSelect = document.getElementById('roleSelect');
        this.modeSelect = document.getElementById('modeSelect');
        this.aiOpsBtn = document.getElementById('aiOpsBtn');
        this.uploadBtn = document.getElementById('uploadBtn');
        this.fileInput = document.getElementById('fileInput');
        this.newChatBtn = document.getElementById('newChatBtn');
        this.historyListEl = document.getElementById('chatHistoryList');
        this.mcpPill = document.getElementById('mcpStatusPill');
        this.vectorPill = document.getElementById('vectorStatusPill');
        this.modalBackdrop = document.getElementById('modalBackdrop');
        this.modalTitle = document.getElementById('modalTitle');
        this.modalBody = document.getElementById('modalBody');

        this.sendBtn.addEventListener('click', () => this.sendMessage());
        this.inputEl.addEventListener('keydown', (e) => {
            if (e.key === 'Enter' && !e.shiftKey) {
                e.preventDefault();
                this.sendMessage();
            }
        });
        this.aiOpsBtn.addEventListener('click', () => this.triggerAiOps());
        this.uploadBtn.addEventListener('click', () => this.fileInput.click());
        this.fileInput.addEventListener('change', (e) => this.handleFileUpload(e));
        this.newChatBtn.addEventListener('click', () => this.startNewChat());

        document.getElementById('openReportsBtn').addEventListener('click', () => this.openReportsModal());
        document.getElementById('openRagBtn').addEventListener('click', () => this.openRagModal());
        document.getElementById('openTopologyBtn').addEventListener('click', () => this.openTopologyModal());
        document.getElementById('modalCloseBtn').addEventListener('click', () => this.closeModal());
        this.modalBackdrop.addEventListener('click', (e) => {
            if (e.target === this.modalBackdrop) this.closeModal();
        });

        document.querySelectorAll('.quick-prompt').forEach((btn) => {
            btn.addEventListener('click', () => {
                if (this.isBusy) return;
                this.roleSelect.value = btn.dataset.role || 'general';
                this.inputEl.value = btn.dataset.q || '';
                this.sendMessage();
            });
        });
    }

    initMarkdown() {
        if (typeof marked !== 'undefined') {
            marked.setOptions({ breaks: true, gfm: true });
        }
    }

    renderMarkdown(text) {
        if (!text) return '';
        if (typeof marked === 'undefined') return this.escapeHtml(text);
        const rawHtml = marked.parse(text);
        if (typeof DOMPurify !== 'undefined') {
            return DOMPurify.sanitize(rawHtml);
        }
        return this.sanitizeHtmlFallback(rawHtml);
    }

    sanitizeHtmlFallback(html) {
        const doc = new DOMParser().parseFromString(html, 'text/html');
        doc.querySelectorAll('script, iframe, object, embed, link, style').forEach((el) => el.remove());
        doc.querySelectorAll('*').forEach((el) => {
            for (const attr of Array.from(el.attributes)) {
                const name = attr.name.toLowerCase();
                const val = (attr.value || '').trim().toLowerCase();
                if (name.startsWith('on') || val.startsWith('javascript:')) {
                    el.removeAttribute(attr.name);
                }
            }
        });
        return doc.body.innerHTML;
    }

    escapeHtml(s) {
        return String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
    }

    generateSessionId() {
        return 'sess-' + Date.now() + '-' + Math.random().toString(36).slice(2, 7);
    }

    setBusy(busy) {
        this.isBusy = busy;
        this.sendBtn.disabled = busy;
        this.aiOpsBtn.disabled = busy;
        this.roleSelect.disabled = busy;
        this.modeSelect.disabled = busy;
    }

    async loadRoles() {
        try {
            const res = await fetch(`${this.apiBaseUrl}/roles`);
            const json = await res.json();
            if (json.code === 200 && Array.isArray(json.data)) {
                this.roleSelect.innerHTML = '';
                json.data.forEach((r) => {
                    this.rolesMap[r.code] = r.displayName;
                    const opt = document.createElement('option');
                    opt.value = r.code;
                    opt.textContent = r.displayName;
                    opt.title = r.description || '';
                    this.roleSelect.appendChild(opt);
                });
            }
        } catch (e) {
            console.warn('加载角色列表失败，使用默认角色', e);
        }
    }

    async refreshHealth() {
        try {
            const res = await fetch(`${this.apiBaseUrl}/health`);
            const data = await res.json();
            if (data.mcpConnected) {
                this.mcpPill.textContent = `MCP: 已连接 (${data.mcpToolCount} 个工具)`;
                this.mcpPill.className = 'pill pill-ok';
            } else {
                this.mcpPill.textContent = 'MCP: 未连接（仅本地工具）';
                this.mcpPill.className = 'pill pill-warn';
            }
            this.vectorPill.textContent = `向量库: ${data.vectorMode} (${data.chunks} 分片)`;
            this.vectorPill.className = 'pill pill-ok';
        } catch (e) {
            this.mcpPill.textContent = '服务状态获取失败';
            this.mcpPill.className = 'pill pill-warn';
        }
    }

    startNewChat() {
        if (this.isBusy) return;
        this.sessionId = this.generateSessionId();
        this.messagesEl.innerHTML = '';
        this.welcomeEl.style.display = 'block';
    }

    appendMessage(sender, roleCode, initialContent = '', withTimeline = false) {
        this.welcomeEl.style.display = 'none';
        const wrap = document.createElement('div');
        wrap.className = `msg msg-${sender}`;

        const meta = document.createElement('div');
        meta.className = 'msg-meta';
        if (sender === 'assistant') {
            const badge = document.createElement('span');
            badge.className = 'role-badge';
            badge.textContent = this.rolesMap[roleCode] || roleCode || '助手';
            meta.appendChild(badge);
        } else {
            meta.textContent = '我';
        }
        wrap.appendChild(meta);

        const bubble = document.createElement('div');
        bubble.className = 'msg-bubble';

        let timelineEl = null;
        if (withTimeline) {
            timelineEl = document.createElement('div');
            timelineEl.className = 'timeline-box';
            bubble.appendChild(timelineEl);
        }

        const contentEl = document.createElement('div');
        contentEl.innerHTML = sender === 'user' ? this.escapeHtml(initialContent) : this.renderMarkdown(initialContent);
        bubble.appendChild(contentEl);

        wrap.appendChild(bubble);
        this.messagesEl.appendChild(wrap);
        this.messagesEl.scrollTop = this.messagesEl.scrollHeight;
        return { wrap, bubble, timelineEl, contentEl };
    }

    async sendMessage() {
        const question = this.inputEl.value.trim();
        if (!question || this.isBusy) return;

        const role = this.roleSelect.value;
        const mode = this.modeSelect.value;
        this.inputEl.value = '';
        this.appendMessage('user', role, question);
        this.saveSessionTitle(this.sessionId, question);
        this.setBusy(true);

        const { timelineEl, contentEl } = this.appendMessage('assistant', role, '思考中...', mode === 'stream');

        try {
            if (mode === 'quick') {
                const res = await fetch(`${this.apiBaseUrl}/chat`, {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ Id: this.sessionId, Question: question, Role: role })
                });
                const json = await res.json();
                const d = json.data || {};
                contentEl.innerHTML = d.success
                    ? this.renderMarkdown(d.answer || '')
                    : this.escapeHtml('请求失败: ' + (d.errorMessage || json.message));
            } else {
                await this.consumeSse(
                    `${this.apiBaseUrl}/chat_stream`,
                    { Id: this.sessionId, Question: question, Role: role },
                    timelineEl,
                    contentEl
                );
            }
        } catch (e) {
            contentEl.innerHTML = this.escapeHtml('网络或服务异常: ' + e.message);
        } finally {
            this.setBusy(false);
            this.messagesEl.scrollTop = this.messagesEl.scrollHeight;
        }
    }

    async triggerAiOps() {
        if (this.isBusy) return;
        this.appendMessage('user', 'sre', '⚡ 启动端到端 AI Ops 自动化告警排查（Plan-Execute-Replan）');
        this.setBusy(true);
        const { timelineEl, contentEl } = this.appendMessage('assistant', 'sre', '', true);
        try {
            await this.consumeSse(`${this.apiBaseUrl}/ai_ops`, null, timelineEl, contentEl);
        } catch (e) {
            contentEl.innerHTML = this.escapeHtml('AI Ops 执行失败: ' + e.message);
        } finally {
            this.setBusy(false);
            this.refreshHealth();
        }
    }

    async consumeSse(url, payload, timelineEl, contentEl) {
        const res = await fetch(url, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json', 'Accept': 'text/event-stream' },
            body: payload ? JSON.stringify(payload) : undefined
        });
        if (!res.ok) throw new Error('HTTP ' + res.status);

        const reader = res.body.getReader();
        const decoder = new TextDecoder('utf-8');
        let buffer = '';
        let markdownAcc = '';
        if (timelineEl) timelineEl.innerHTML = '';

        while (true) {
            const { value, done } = await reader.read();
            if (done) break;
            buffer += decoder.decode(value, { stream: true });
            const lines = buffer.split('\n');
            buffer = lines.pop() || '';

            for (const rawLine of lines) {
                const line = rawLine.trim();
                if (!line.startsWith('data:')) continue;
                const payloadStr = line.slice(5).trim();
                if (!payloadStr) continue;
                try {
                    const evt = JSON.parse(payloadStr);
                    if (evt.type === 'content') {
                        markdownAcc += (evt.data || '');
                        contentEl.innerHTML = this.renderMarkdown(markdownAcc);
                    } else if ((evt.type === 'stage' || evt.type === 'tool') && timelineEl) {
                        const row = document.createElement('div');
                        row.className = 'timeline-item';
                        row.textContent = evt.data;
                        timelineEl.appendChild(row);
                    } else if (evt.type === 'metrics' && timelineEl) {
                        const m = JSON.parse(evt.data);
                        const row = document.createElement('div');
                        row.className = 'timeline-item';
                        row.innerHTML = `<strong>⏱️ 报告编号 ${this.escapeHtml(m.incidentId)} · 总耗时 ${(m.totalDurationMs / 1000).toFixed(1)}s</strong>`;
                        timelineEl.appendChild(row);
                    } else if (evt.type === 'error') {
                        markdownAcc += `\n\n> ⚠️ ${evt.data}`;
                        contentEl.innerHTML = this.renderMarkdown(markdownAcc);
                    }
                } catch {
                    markdownAcc += payloadStr;
                    contentEl.innerHTML = this.renderMarkdown(markdownAcc);
                }
                this.messagesEl.scrollTop = this.messagesEl.scrollHeight;
            }
        }
        if (timelineEl && timelineEl.children.length === 0) {
            timelineEl.remove();
        }
        if (!markdownAcc) {
            contentEl.innerHTML = this.renderMarkdown('已完成处理。');
        }
    }

    async handleFileUpload(event) {
        const file = event.target.files[0];
        if (!file) return;
        const formData = new FormData();
        formData.append('file', file);
        try {
            const res = await fetch(`${this.apiBaseUrl}/upload`, { method: 'POST', body: formData });
            const json = await res.json();
            if (res.ok && json.code === 200) {
                const chunks = json.data?.indexResult?.chunkCount ?? 0;
                alert(`文档「${file.name}」已通过 KnowledgeIndexAgent 入库成功（共 ${chunks} 个分片）`);
                this.refreshHealth();
            } else {
                alert('上传失败: ' + (json.message || res.status));
            }
        } catch (e) {
            alert('上传出错: ' + e.message);
        } finally {
            this.fileInput.value = '';
        }
    }

    openModal(title, html) {
        this.modalTitle.textContent = title;
        this.modalBody.innerHTML = html;
        this.modalBackdrop.classList.remove('hidden');
    }

    closeModal() {
        this.modalBackdrop.classList.add('hidden');
    }

    async openReportsModal() {
        this.openModal('📋 历史告警排障报告（含 Webhook 自动触发）', '<p>加载中...</p>');
        try {
            const res = await fetch(`${this.apiBaseUrl}/ai_ops/reports`);
            const json = await res.json();
            const stats = json.data?.stats || {};
            const reports = json.data?.reports || [];
            let html = `<p style="margin-bottom:10px">总报告数：<strong>${stats.totalCount || 0}</strong> · 已完成：<strong>${stats.completedCount || 0}</strong> · 平均耗时：<strong>${((stats.avgMs || 0)/1000).toFixed(1)}s</strong> · P95：<strong>${((stats.p95Ms || 0)/1000).toFixed(1)}s</strong></p>`;
            if (reports.length === 0) {
                html += '<p style="color:#64748b">暂无历史报告，点击右上角「一键 AI Ops 排障」或向 <code>POST /api/alerts/webhook</code> 推送告警即可生成。</p>';
            } else {
                reports.forEach((r) => {
                    html += `<div class="report-card" data-id="${this.escapeHtml(r.id)}">
                        <div><strong>${this.escapeHtml(r.id)}</strong> [${this.escapeHtml(r.triggerSource)}] · 状态: ${this.escapeHtml(r.status)} / ${this.escapeHtml(r.alertStatus)} · 耗时: ${((r.totalDurationMs||0)/1000).toFixed(1)}s</div>
                        <div style="font-size:12px;color:#64748b;margin-top:4px">${this.escapeHtml((r.alertNames||[]).join(', ') || '全量巡检')} · ${this.escapeHtml(r.createdAt || '')}</div>
                    </div>`;
                });
            }
            this.modalBody.innerHTML = html;
            this.modalBody.querySelectorAll('.report-card').forEach((card) => {
                card.addEventListener('click', () => {
                    const r = reports.find((x) => x.id === card.dataset.id);
                    if (r) {
                        const bodyHtml = r.markdownReport
                            ? this.renderMarkdown(r.markdownReport)
                            : `<p>${this.escapeHtml(r.errorMessage || '暂无内容')}</p>`;
                        this.openModal(`报告详情 · ${r.id}`, `<div class="msg-bubble">${bodyHtml}</div>`);
                    }
                });
            });
        } catch (e) {
            this.modalBody.innerHTML = `<p>加载失败: ${this.escapeHtml(e.message)}</p>`;
        }
    }

    async openRagModal() {
        this.openModal('📊 知识库管理与 RAG 网格调优评测', `
            <div class="panel-actions">
                <button class="btn-primary" id="importDocsBtn">📥 一键导入 6 篇 Rust 审批 Runbook</button>
                <button class="btn-secondary" id="runEvalAutoBtn">🧪 运行 RAG 网格评测（自动模式）</button>
                <button class="btn-secondary" id="runEvalLexBtn">⚡ 运行离线词法评测</button>
            </div>
            <div id="ragEvalContent">正在读取最新评测报告...</div>
        `);
        document.getElementById('importDocsBtn').addEventListener('click', async () => {
            const box = document.getElementById('ragEvalContent');
            box.innerHTML = '<p>正在通过 KnowledgeIndexAgent 图工作流批量入库...</p>';
            const res = await fetch(`${this.apiBaseUrl}/knowledge/import-docs`, { method: 'POST' });
            const json = await res.json();
            box.innerHTML = `<p>✅ 导入完成：成功 ${json.data?.successCount}/${json.data?.totalFiles} 篇，共写入 <strong>${json.data?.totalChunks}</strong> 个分片。</p>`;
            this.refreshHealth();
        });
        document.getElementById('runEvalAutoBtn').addEventListener('click', () => this.runRagEval('auto'));
        document.getElementById('runEvalLexBtn').addEventListener('click', () => this.runRagEval('lexical'));

        try {
            const res = await fetch(`${this.apiBaseUrl}/rag/evaluate/latest`);
            const json = await res.json();
            const box = document.getElementById('ragEvalContent');
            if (json.code === 200 && json.data) {
                box.innerHTML = this.renderEvalReport(json.data);
            } else {
                box.innerHTML = '<p style="color:#64748b">尚无历史评测报告，点击上方按钮即可运行 24 题网格评测（chunkSize × topK）。</p>';
            }
        } catch (e) {
            document.getElementById('ragEvalContent').innerHTML = `<p>读取失败: ${this.escapeHtml(e.message)}</p>`;
        }
    }

    async runRagEval(mode) {
        const box = document.getElementById('ragEvalContent');
        box.innerHTML = `<p>正在执行 24 题 × 12 组参数网格评测（mode=${mode}），请稍候...</p>`;
        try {
            const res = await fetch(`${this.apiBaseUrl}/rag/evaluate`, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ mode })
            });
            const json = await res.json();
            box.innerHTML = json.code === 200
                ? this.renderEvalReport(json.data)
                : `<p>评测失败: ${this.escapeHtml(json.message)}</p>`;
        } catch (e) {
            box.innerHTML = `<p>评测出错: ${this.escapeHtml(e.message)}</p>`;
        }
    }

    renderEvalReport(r) {
        const best = r.bestConfig || {};
        let rows = (r.gridResults || []).map((g) => `<tr>
            <td>${g.chunkSize}</td><td>${g.topK}</td>
            <td>${(g.docHitRate * 100).toFixed(1)}%</td>
            <td><strong>${(g.strictHitRate * 100).toFixed(1)}%</strong></td>
            <td>${(g.keywordRecall * 100).toFixed(1)}%</td>
            <td>${g.mrr.toFixed(3)}</td>
            <td>${g.compositeScore.toFixed(4)}</td>
        </tr>`).join('');
        return `<p>模式：<strong>${this.escapeHtml(r.embeddingMode)}</strong> · 题目数：${r.totalQueries} · 最优推荐：<strong>chunk=${best.chunkSize}, topK=${best.topK}</strong> · StrictHit@K：<strong>${((best.strictHitRate||0)*100).toFixed(1)}%</strong> (${r.passedTarget85 ? '✅ 达标 ≥85%' : '⚠️ 未达标'})</p>
            <table class="data-table">
                <thead><tr><th>ChunkSize</th><th>TopK</th><th>DocHit@K</th><th>StrictHit@K</th><th>KeywordRecall</th><th>MRR</th><th>综合分</th></tr></thead>
                <tbody>${rows}</tbody>
            </table>`;
    }

    async openTopologyModal() {
        this.openModal('🕸️ Spring AI Alibaba 图编排拓扑', '<p>加载中...</p>');
        try {
            const res = await fetch(`${this.apiBaseUrl}/graph/topology`);
            const json = await res.json();
            this.modalBody.innerHTML = `
                <h4>1. 顶层统一编排图 (UnifiedAgentOrchestrator)</h4>
                <div class="code-box">${this.escapeHtml(json.data?.unifiedOrchestratorMermaid || '')}</div>
                <h4 style="margin-top:14px">2. 知识索引子图 (KnowledgeIndexAgent)</h4>
                <div class="code-box">${this.escapeHtml(json.data?.knowledgeIndexMermaid || '')}</div>
            `;
        } catch (e) {
            this.modalBody.innerHTML = `<p>加载拓扑失败: ${this.escapeHtml(e.message)}</p>`;
        }
    }

    loadSessions() {
        try { return JSON.parse(localStorage.getItem('vigilops_v1_sessions') || localStorage.getItem('oncall_v2_sessions') || '[]'); } catch { return []; }
    }

    saveSessionTitle(id, title) {
        if (!this.sessions.find((s) => s.id === id)) {
            this.sessions.unshift({ id, title: title.slice(0, 22) });
            this.sessions = this.sessions.slice(0, 15);
            localStorage.setItem('vigilops_v1_sessions', JSON.stringify(this.sessions));
            this.renderHistorySidebar();
        }
    }

    renderHistorySidebar() {
        this.historyListEl.innerHTML = '';
        this.sessions.forEach((s) => {
            const div = document.createElement('div');
            div.className = 'history-item' + (s.id === this.sessionId ? ' active' : '');
            div.textContent = s.title;
            div.addEventListener('click', () => {
                if (this.isBusy) return;
                this.sessionId = s.id;
                this.renderHistorySidebar();
            });
            this.historyListEl.appendChild(div);
        });
    }
}

document.addEventListener('DOMContentLoaded', () => {
    window.oncallApp = new OnCallConsoleApp();
});
