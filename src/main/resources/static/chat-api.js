const $ = id => document.getElementById(id);

/**
 * 统一识别 401：token 未配置、过期或无效时，在页头提示更新 Token。
 * 数据接口被拦截后返回 401，页面各模块按空数据展示。
 */
const nativeFetch = window.fetch.bind(window);
window.fetch = async (...args) => {
    const response = await nativeFetch(...args);
    if (response.status === 401) {
        const tip = $('auth-warning');
        const open = $('auth-open');
        if (tip) {
            tip.hidden = false;
            tip.textContent = '认证失败：Token 未配置或已过期，请更新';
        }
        if (open) open.classList.add('auth-invalid');
    }
    return response;
};

let sessionId = crypto.randomUUID();
const DEFAULT_USER_ID = 'default';
let userId = DEFAULT_USER_ID;

/**
 * 解析 JWT payload 中的 user_name；token 缺失、格式错误或没有该字段时返回空串。
 */
function userNameFromToken(token) {
    if (!token) return '';
    const parts = String(token).split('.');
    if (parts.length !== 3) return '';
    try {
        const base64 = parts[1].replace(/-/g, '+').replace(/_/g, '/');
        const padded = base64.padEnd(base64.length + (4 - base64.length % 4) % 4, '=');
        const bytes = Uint8Array.from(atob(padded), char => char.charCodeAt(0));
        const payload = JSON.parse(new TextDecoder().decode(bytes));
        const name = payload.user_name ?? payload.username;
        return typeof name === 'string' ? name.trim() : '';
    } catch (error) {
        return '';
    }
}

/**
 * 优先使用 auth_config 中「一线通」Token 解析出的 user_name 作为 userId，
 * 取不到时回退默认值 default。
 */
async function resolveUserId() {
    userId = DEFAULT_USER_ID;
    try {
        const response = await fetch('/api/auth-config');
        if (!response.ok) return;
        const configs = await response.json();
        const preferred = configs.find(item => item?.category === '一线通');
        const ordered = preferred ? [preferred, ...configs.filter(item => item !== preferred)] : configs;
        for (const config of ordered) {
            const name = userNameFromToken(config?.token);
            if (name) {
                userId = name;
                return;
            }
        }
    } catch (error) {
        console.error('从 Token 解析 userId 失败', error);
    }
}
let streaming = false;
let interruptRequested = false;
let eventCount = 0;
let toolCount = 0;
// 由 /api/getTools 返回的危险工具集合，用于列表标识与工具卡片标识
const dangerousTools = new Set();

function setStatus(text, error = false) {
    $('status').textContent = text;
    $('status').classList.toggle('error', error);
    $('state').textContent = text;
}

function setSession() {
    $('session-label').textContent = sessionId.slice(0, 8);
    $('session-desc').textContent = `session ${sessionId.slice(0, 8)} · POST /api/chat`;
}

setSession();

let sessions = [];

async function fetchSessions() {
    try {
        const response = await fetch(`/api/session/sessionList?userId=${encodeURIComponent(userId)}`);
        if (!response.ok) return [];
        return await response.json();
    } catch (error) {
        console.error('会话列表加载失败', error);
        return [];
    }
}

async function refreshSessions() {
    sessions = await fetchSessions();
    renderHistory();
}

let notificationSource = null;
let pendingNotifySessionId = null;

/**
 * 定时任务推送会话后自动切换：正在流式输出时先记下，结束后再切换。
 */
function switchToNotifiedSession(id) {
    if (!id) return;
    if (streaming) {
        pendingNotifySessionId = id;
        return;
    }
    pendingNotifySessionId = null;
    if (id !== sessionId) {
        openConversation(id);
    }
}

/**
 * 订阅定时任务通知：任务执行完成后刷新会话列表，并自动切换到推送会话。
 */
function connectNotifications() {
    if (notificationSource) {
        notificationSource.close();
    }
    notificationSource = new EventSource(
        `/api/notifications/stream?userId=${encodeURIComponent(userId)}`);
    notificationSource.addEventListener('scheduled-task', event => {
        let payload = null;
        try {
            payload = JSON.parse(event.data);
        } catch (error) {
            console.error('定时任务通知解析失败', error);
        }
        if (payload) {
            setStatus(`定时任务「${payload.taskName}」执行完成${payload.delivered ? '，已切换到推送会话' : ''}`);
        }
        refreshSessions().then(() => {
            if (payload && payload.delivered && payload.sessionId) {
                switchToNotifiedSession(payload.sessionId);
            }
        });
    });
    // EventSource 断开后会自动重连，这里无需额外处理
    notificationSource.onerror = () => {};
}

function renderHistory() {
    const select = $('history');
    select.replaceChildren();
    if (!sessions.length) {
        const option = document.createElement('option');
        option.textContent = '暂无历史会话';
        option.disabled = true;
        select.appendChild(option);
        select.selectedIndex = -1;
        return;
    }
    for (const conversation of sessions) {
        const option = document.createElement('option');
        const time = conversation.updatedAt
            ? new Date(conversation.updatedAt).toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' })
            : '—';
        option.value = conversation.sessionId;
        option.textContent = `${conversation.title || '新对话'} · ${conversation.messages} 条 · ${time}`;
        select.appendChild(option);
    }
    if (sessions.some(item => item.sessionId === sessionId)) {
        select.value = sessionId;
    } else {
        select.selectedIndex = -1;
    }
}

async function fetchSessionHistory(id) {
    try {
        const response = await fetch(`/api/session/sessionHistory?userId=${encodeURIComponent(userId)}&sessionId=${encodeURIComponent(id)}`);
        if (!response.ok) return [];
        return await response.json();
    } catch (error) {
        console.error('会话历史加载失败', error);
        return [];
    }
}

async function openConversation(id) {
    if (!id || streaming) return;
    sessionId = id;
    setSession();
    $('messages').replaceChildren();
    $('trace').replaceChildren();
    eventCount = 0;
    toolCount = 0;
    $('count').textContent = '0';
    $('tools').textContent = '0';
    // 历史只从服务端会话存储读取
    const items = await fetchSessionHistory(id);
    for (const item of items) {
        const user = item.role === 'user' || item.role === '你';
        const bubble = message(user ? '你' : '助手', user ? 'user' : 'assistant');
        mdSet(bubble, user ? item.text : sanitizeTimelineAnswer(item.text));
        applyHistoryTime(bubble, item);
    }
    if (!items.length) {
        $('messages').appendChild(emptyState());
    }
    // 页面刷新后恢复等待确认的危险工具卡片
    let hasPending = false;
    try {
        const pendingResponse = await fetch(
            `/api/chat/pending?userId=${encodeURIComponent(userId)}&sessionId=${encodeURIComponent(id)}`);
        if (pendingResponse.ok) {
            const pending = await pendingResponse.json();
            if (pending.length) {
                confirmCard(pending);
                hasPending = true;
            }
        }
    } catch (error) {
        console.error('待确认工具加载失败', error);
    }
    $('history').value = id;
    setStatus(hasPending ? '等待危险工具确认…'
        : (items.length ? '已载入服务端历史' : '该会话暂无消息'));
    $('messages').scrollTop = $('messages').scrollHeight;
}

$('history').onchange = event => openConversation(event.target.value);
resolveUserId().finally(() => {
    refreshSessions();
    connectNotifications();
});

$('model-select').onchange = () => localStorage.setItem('chat-api.model', $('model-select').value);
const savedModel = localStorage.getItem('chat-api.model');
if (savedModel) {
    $('model-select').value = savedModel;
}

function toolItem(text, placeholder = false) {
    const item = document.createElement('li');
    if (placeholder) item.className = 'placeholder';
    item.textContent = text;
    return item;
}

function toolRow(tool) {
    const item = document.createElement('li');
    item.className = 'tool-row';
    if (tool.dangerous) item.classList.add('dangerous');
    // 危险勾选框放在工具名前面；勾选后整张卡片切换为红色主题
    const checkbox = document.createElement('input');
    checkbox.type = 'checkbox';
    checkbox.className = 'danger-checkbox';
    checkbox.checked = Boolean(tool.dangerous);
    checkbox.dataset.toolName = tool.name;
    checkbox.title = '勾选后，调用该工具前需要用户确认';
    checkbox.setAttribute('aria-label', `将 ${tool.name} 标记为危险工具`);
    checkbox.onchange = () => toggleDangerous(checkbox);
    item.appendChild(checkbox);

    const title = document.createElement('div');
    title.className = 'tool-row-title';
    const name = document.createElement('span');
    name.className = 'tool-row-name';
    name.textContent = tool.name;
    name.title = tool.name;
    title.appendChild(name);
    const sourceBadge = document.createElement('span');
    sourceBadge.className = 'tool-source-badge';
    sourceBadge.textContent = toolSourceLabel(tool.name, tool.sourceType);
    title.appendChild(sourceBadge);
    if (tool.dangerous) {
        const badge = document.createElement('span');
        badge.className = 'danger-badge';
        badge.textContent = '危险';
        title.appendChild(badge);
    }
    item.appendChild(title);
    if (tool.description) {
        const desc = document.createElement('span');
        desc.className = 'tool-row-desc';
        desc.textContent = tool.description;
        desc.title = tool.description;
        item.appendChild(desc);
    }
    return item;
}

/**
 * 勾选/取消勾选危险工具并保存到服务端；失败时回滚勾选与卡片主题。
 */
async function toggleDangerous(checkbox) {
    const toolName = checkbox.dataset.toolName;
    const dangerous = checkbox.checked;
    const row = checkbox.closest('.tool-row');
    // 立即反馈卡片主题，保存成功后再以服务端清单重新渲染
    row?.classList.toggle('dangerous', dangerous);
    checkbox.disabled = true;
    try {
        const response = await fetch('/api/tools/dangerous', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ toolName, dangerous })
        });
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        await loadTools();
        setStatus(`已将 ${toolName} 标记为${dangerous ? '危险' : '普通'}工具`);
    } catch (error) {
        checkbox.checked = !dangerous;
        row?.classList.toggle('dangerous', !dangerous);
        console.error('危险工具设置失败', error);
        setStatus(`危险工具设置失败：${error.message}`, true);
    } finally {
        checkbox.disabled = false;
    }
}

/* 工具来源索引：MCP 工具按所属服务名、本地 API 工具按配置名归类，用于排序 */
async function loadToolSources() {
    const sources = new Map();
    try {
        const response = await fetch('/api/mcp');
        if (response.ok) {
            for (const server of await response.json()) {
                for (const toolName of server.tools || []) {
                    sources.set(toolName, { rank: 0, source: server.name });
                }
            }
        }
    } catch (error) {
        console.error('MCP 工具来源加载失败', error);
    }
    try {
        const response = await fetch('/api/local-tools');
        if (response.ok) {
            for (const tool of await response.json()) {
                sources.set(tool.name, { rank: 1, source: tool.name });
            }
        }
    } catch (error) {
        console.error('本地 API 工具来源加载失败', error);
    }
    return sources;
}

/* 排序规则：MCP 服务名 → 本地 API 名 → 内置工具，同级按工具名 */
function compareTools(a, b, sources) {
    const sourceA = sources.get(a.name) || { rank: 2, source: '' };
    const sourceB = sources.get(b.name) || { rank: 2, source: '' };
    if (sourceA.rank !== sourceB.rank) return sourceA.rank - sourceB.rank;
    const bySource = sourceA.source.localeCompare(sourceB.source, 'zh-CN');
    if (bySource !== 0) return bySource;
    return a.name.localeCompare(b.name, 'en');
}

/* 可用工具的分组、搜索与筛选状态 */
let toolQuery = '';
let toolFilter = 'all';
// 工具来源多选：默认选中业务工具、MCP、本地 API；空集合表示全部来源
let toolSourceFilters = new Set(['business', 'mcp', 'local']);
let toolSort = 'source';
let toolCache = { tools: [], sources: new Map() };
const collapsedToolGroups = new Set(
    JSON.parse(localStorage.getItem('chat-api.collapsedToolGroups') || '[]')
);

/* 让工具抽屉里的筛选按钮与当前状态保持一致 */
function syncToolFilterButtons() {
    $('tool-filters').querySelectorAll('.tool-filter').forEach(item => {
        item.classList.toggle('active', item.dataset.filter === toolFilter);
    });
    $('tool-source-filters').querySelectorAll('.tool-filter').forEach(item => {
        const isAll = item.dataset.source === 'all';
        item.classList.toggle('active', isAll
            ? toolSourceFilters.size === 0
            : toolSourceFilters.has(item.dataset.source));
    });
    $('tool-sort').value = toolSort;
}

/* 点击侧栏工具卡片：打开抽屉并展示该卡片对应的数据 */
function openToolPanelPreset(preset) {
    toolQuery = '';
    $('tool-search').value = '';
    toolFilter = preset === 'dangerous' ? 'dangerous' : 'all';
    // 卡片统计的是全部工具，因此清空来源限制，避免内置工具被默认隐藏
    toolSourceFilters.clear();
    if (preset === 'source') toolSort = 'source';
    syncToolFilterButtons();
    renderToolGroups();
    $('tool-dialog').showModal();
}

/* 内置工具按名称前缀再分一层，避免全部堆在一个分组里 */
function builtinGroupOf(name) {
    if (name.startsWith('memory')) return { key: 'builtin:memory', label: '内置 · 记忆' };
    if (name.startsWith('task') || name.startsWith('todo')) {
        return { key: 'builtin:todo', label: '内置 · 待办' };
    }
    if (name.startsWith('agent') || name.startsWith('subagent') || name.includes('skill')) {
        return { key: 'builtin:agent', label: '内置 · 智能体' };
    }
    if (/^(session|workspace|file|shell|web)/.test(name)) {
        return { key: 'builtin:runtime', label: '内置 · 运行时' };
    }
    return { key: 'builtin:other', label: '内置 · 其它' };
}

function toolGroupOf(tool, sources) {
    const source = sources.get(tool.name);
    if (source && source.rank === 0) {
        return { key: `mcp:${source.source}`, label: `MCP · ${source.source}` };
    }
    if (source && source.rank === 1) {
        return { key: 'local', label: '本地 API' };
    }
    if (tool.sourceType === 'business') {
        return { key: 'business', label: '业务工具' };
    }
    return builtinGroupOf(tool.name);
}

function toolSourceKey(tool) {
    const source = toolCache.sources.get(tool.name);
    if (!source) return tool.sourceType === 'business' ? 'business' : 'builtin';
    return source.rank === 0 ? 'mcp' : 'local';
}

function toolSourceLabel(name, sourceType) {
    const source = toolCache.sources.get(name);
    if (!source) return sourceType === 'business' ? '业务' : '内置';
    return source.rank === 0 ? source.source : '本地 API';
}

function toolMatches(tool) {
    if (toolFilter === 'dangerous' && !tool.dangerous) return false;
    if (toolFilter === 'normal' && tool.dangerous) return false;
    if (toolSourceFilters.size && !toolSourceFilters.has(toolSourceKey(tool))) return false;
    if (!toolQuery) return true;
    return `${tool.name} ${tool.description || ''}`.toLowerCase().includes(toolQuery);
}

function toolPlaceholder(text) {
    const item = document.createElement('div');
    item.className = 'tool-placeholder';
    item.textContent = text;
    return item;
}

function toolGroupHeader(group, visibleCount) {
    const section = document.createElement('section');
    const collapsed = collapsedToolGroups.has(group.key);
    section.className = collapsed ? 'tool-group collapsed' : 'tool-group';

    const head = document.createElement('div');
    head.className = 'tool-group-head';
    head.setAttribute('role', 'button');
    head.setAttribute('tabindex', '0');
    head.setAttribute('aria-expanded', String(!collapsed));

    const title = document.createElement('span');
    title.className = 'tool-group-title';
    title.textContent = group.label;
    head.appendChild(title);

    // 本组批量标注：可见工具全部已标危险时，按钮改为取消
    const allDangerous = group.visible.every(tool => Boolean(tool.dangerous));
    const batch = document.createElement('button');
    batch.type = 'button';
    batch.className = 'tool-group-batch';
    batch.textContent = allDangerous ? '本组取消' : '本组标危险';
    batch.title = allDangerous
        ? `取消本组 ${group.visible.length} 个工具的危险标记`
        : `将本组 ${group.visible.length} 个工具标记为危险`;
    batch.onclick = (event) => {
        event.stopPropagation();
        batchSetDangerous(group.visible, !allDangerous);
    };
    head.appendChild(batch);

    const count = document.createElement('span');
    count.className = 'tool-group-count';
    count.textContent = visibleCount === group.total
        ? String(group.total)
        : `${visibleCount}/${group.total}`;
    head.appendChild(count);

    const chevron = document.createElement('span');
    chevron.className = 'tool-group-chevron';
    chevron.textContent = '▾';
    head.appendChild(chevron);

    const toggle = () => {
        const nextCollapsed = !section.classList.contains('collapsed');
        section.classList.toggle('collapsed', nextCollapsed);
        head.setAttribute('aria-expanded', String(!nextCollapsed));
        if (nextCollapsed) collapsedToolGroups.add(group.key);
        else collapsedToolGroups.delete(group.key);
        localStorage.setItem('chat-api.collapsedToolGroups', JSON.stringify([...collapsedToolGroups]));
    };
    head.onclick = toggle;
    head.onkeydown = (event) => {
        if (event.key === 'Enter' || event.key === ' ') {
            event.preventDefault();
            toggle();
        }
    };
    section.appendChild(head);
    return section;
}

function sortTools(tools) {
    const ordered = [...tools];
    if (toolSort === 'name') {
        ordered.sort((a, b) => a.name.localeCompare(b.name, 'en'));
    } else if (toolSort === 'dangerous') {
        ordered.sort((a, b) => Number(Boolean(b.dangerous)) - Number(Boolean(a.dangerous))
            || a.name.localeCompare(b.name, 'en'));
    } else {
        ordered.sort((a, b) => compareTools(a, b, toolCache.sources));
    }
    return ordered;
}

function updateToolSummary() {
    const tools = toolCache.tools;
    const sourceKeys = new Set(tools.map(toolSourceKey));
    const dangerousCount = tools.filter(tool => tool.dangerous).length;
    $('tool-total').textContent = String(tools.length);
    $('tool-danger-count').textContent = String(dangerousCount);
    $('tool-source-count').textContent = String(sourceKeys.size);
    $('tool-batch-info').textContent = `共 ${tools.length} 个工具 · 已标记危险 ${dangerousCount} 个`;
    $('tool-panel-summary').textContent =
        `共 ${tools.length} 个工具 · 危险 ${dangerousCount} 个 · ${sourceKeys.size} 个来源`;
}

async function batchSetDangerous(tools, dangerous) {
    const targets = tools.filter(tool => Boolean(tool.dangerous) !== dangerous);
    if (!targets.length) return;
    try {
        await Promise.all(targets.map(async tool => {
            const response = await fetch('/api/tools/dangerous', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ toolName: tool.name, dangerous })
            });
            if (!response.ok) throw new Error(`HTTP ${response.status}`);
        }));
        await loadTools();
        setStatus(`已批量将 ${targets.length} 个工具标记为${dangerous ? '危险' : '普通'}工具`);
    } catch (error) {
        console.error('批量标注失败', error);
        setStatus(`批量标注失败：${error.message}`, true);
        await loadTools();
    }
}

function renderToolGroups() {
    const list = $('tool-list');
    const { sources } = toolCache;
    if (!toolCache.tools.length) {
        list.replaceChildren(toolPlaceholder('暂无可用工具'));
        return;
    }
    const groups = new Map();
    for (const tool of sortTools(toolCache.tools)) {
        const group = toolGroupOf(tool, sources);
        if (!groups.has(group.key)) groups.set(group.key, { ...group, total: 0, visible: [] });
        const entry = groups.get(group.key);
        entry.total += 1;
        if (toolMatches(tool)) entry.visible.push(tool);
    }
    const sections = [];
    for (const group of groups.values()) {
        if (!group.visible.length) continue;
        const section = toolGroupHeader(group, group.visible.length);
        const rows = document.createElement('ul');
        rows.className = 'tool-group-list';
        rows.append(...group.visible.map(toolRow));
        section.appendChild(rows);
        sections.push(section);
    }
    list.replaceChildren(...(sections.length ? sections : [toolPlaceholder('没有匹配的工具')]));
}

async function loadTools() {
    try {
        const [response, sources] = await Promise.all([
            fetch('/api/getTools'),
            loadToolSources()
        ]);
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        const tools = await response.json();
        dangerousTools.clear();
        tools.filter(tool => tool.dangerous).forEach(tool => dangerousTools.add(tool.name));
        toolCache = {
            tools: tools.sort((a, b) => compareTools(a, b, sources)),
            sources
        };
        updateToolSummary();
        renderToolGroups();
    } catch (error) {
        console.error('getTools 加载失败', error);
        toolCache = { tools: [], sources: new Map() };
        $('tool-total').textContent = '—';
        $('tool-danger-count').textContent = '0';
        $('tool-source-count').textContent = '—';
        $('tool-batch-info').textContent = '—';
        $('tool-list').replaceChildren(toolPlaceholder(`工具加载失败：${error.message}`));
    }
}

/* ==================== MCP 服务管理 ==================== */
const MCP_TRANSPORT_LABEL = { stdio: 'STDIO', sse: 'SSE', http: 'HTTP' };

function parseLines(text) {
    return text.split(/\r?\n/).map(line => line.trim()).filter(Boolean);
}

// 每行 KEY=VALUE，解析为对象
function parsePairs(text) {
    const result = {};
    for (const line of parseLines(text)) {
        const index = line.indexOf('=');
        if (index <= 0) continue;
        result[line.slice(0, index).trim()] = line.slice(index + 1).trim();
    }
    return result;
}

function mcpRow(server) {
    const item = document.createElement('li');
    item.className = 'mcp-row';

    const title = document.createElement('div');
    title.className = 'mcp-title';
    const name = document.createElement('span');
    name.className = 'mcp-name';
    name.textContent = server.name;
    name.title = server.name;
    const badge = document.createElement('span');
    badge.className = 'mcp-transport';
    badge.textContent = (MCP_TRANSPORT_LABEL[server.transport] || server.transport)
        + (server.category ? ` · ${server.category}` : '');
    const state = document.createElement('span');
    state.className = `mcp-state ${server.enabled ? 'on' : 'off'}`;
    state.textContent = server.enabled ? '启用' : '停用';
    title.append(name, badge, state);

    const detail = document.createElement('span');
    detail.className = 'mcp-detail';
    detail.textContent = server.transport === 'stdio'
        ? [server.command, ...(server.args || [])].filter(Boolean).join(' ')
        : (server.url || '');
    detail.title = detail.textContent;

    const tools = [...(server.tools || [])].sort((a, b) => a.localeCompare(b, 'en'));
    const meta = document.createElement('span');
    meta.className = 'mcp-meta';
    meta.textContent = !server.enabled
        ? '未启用'
        : (tools.length ? `${tools.length} 个工具` : '暂无已注册工具');

    // 链接与工具个数同一行展示，链接过长时省略
    const line = document.createElement('div');
    line.className = 'mcp-line';
    line.append(detail, meta);

    const toolList = document.createElement('div');
    toolList.className = 'mcp-tools';
    toolList.hidden = true;
    if (tools.length) {
        for (const toolName of tools) {
            const chip = document.createElement('code');
            chip.textContent = toolName;
            toolList.appendChild(chip);
        }
    } else {
        const empty = document.createElement('span');
        empty.className = 'mcp-tools-empty';
        empty.textContent = server.enabled ? '该 MCP 当前没有可用工具' : 'MCP 已停用';
        toolList.appendChild(empty);
    }

    const actions = document.createElement('div');
    actions.className = 'mcp-row-actions';
    const toggle = document.createElement('button');
    toggle.type = 'button';
    toggle.className = 'mcp-toggle';
    toggle.textContent = '查看工具';
    toggle.setAttribute('aria-expanded', 'false');
    toggle.onclick = () => {
        const expand = toolList.hidden;
        toolList.hidden = !expand;
        toggle.textContent = expand ? '收起工具' : '查看工具';
        toggle.setAttribute('aria-expanded', String(expand));
    };
    const edit = document.createElement('button');
    edit.type = 'button';
    edit.className = 'mcp-edit';
    edit.textContent = '编辑';
    edit.onclick = () => openMcpDialog(server);
    const remove = document.createElement('button');
    remove.type = 'button';
    remove.className = 'mcp-delete';
    remove.textContent = '删除';
    remove.title = '删除此 MCP 服务';
    remove.onclick = () => deleteMcp(server);
    actions.append(toggle, edit, remove);

    item.append(title, line, runMetaLine(server, '该 MCP 尚未被调用'), toolList, actions);
    return item;
}

/* 认证类别卡片：侧栏与抽屉共用，点击后按类别打开抽屉筛选 */
function categoryCard(label, count, value, activeValue, onSelect) {
    const card = document.createElement('button');
    card.type = 'button';
    card.className = 'task-summary-card';
    if (activeValue === value) card.classList.add('active');
    const number = document.createElement('b');
    number.textContent = count;
    const text = document.createElement('span');
    text.textContent = label;
    text.title = label;
    card.append(number, text);
    card.onclick = () => onSelect(value);
    return card;
}

function categoryPlaceholderCard(text) {
    const card = document.createElement('div');
    card.className = 'task-summary-card';
    const number = document.createElement('b');
    number.textContent = '—';
    const label = document.createElement('span');
    label.textContent = text;
    card.append(number, label);
    return card;
}

/* MCP 服务：按认证类别生成卡片，点击卡片打开抽屉并筛选 */
const CATEGORY_KEYS = ['一线通', '其它', '__none__'];

let mcpCache = [];
let mcpFilter = 'all';
let mcpTimeRange = { createdStart: null, createdEnd: null, lastStart: null, lastEnd: null };

function mcpCategoryKey(server) {
    return server.category || '__none__';
}

function mcpCategoryLabel(key) {
    return key === '__none__' ? '无需认证' : key;
}

function mcpMatchesFilter(server) {
    const { createdStart, createdEnd, lastStart, lastEnd } = mcpTimeRange;
    return (mcpFilter === 'all' || mcpCategoryKey(server) === mcpFilter)
        && inTimeRange(server.createdAt, createdStart, createdEnd)
        && inTimeRange(server.lastRunAt, lastStart, lastEnd);
}

/* 同时刷新侧栏与抽屉里的类别卡片，保持高亮状态一致 */
function renderMcpCards() {
    const categories = new Map();
    for (const server of mcpCache) {
        const key = mcpCategoryKey(server);
        categories.set(key, (categories.get(key) || 0) + 1);
    }
    const items = [['全部', mcpCache.length, 'all']];
    for (const key of CATEGORY_KEYS) {
        items.push([mcpCategoryLabel(key), categories.get(key) || 0, key]);
    }
    for (const id of ['mcp-side-cards', 'mcp-panel-cards']) {
        const container = $(id);
        if (!container) continue;
        container.replaceChildren(...items.map(([label, count, value]) =>
            categoryCard(label, count, value, mcpFilter, openMcpPanel)));
    }
}

function renderMcpPanel() {
    const list = $('mcp-panel-list');
    if (!list) return;
    const categoryCount = new Set(mcpCache.map(mcpCategoryKey)).size;
    $('mcp-panel-summary').textContent = mcpCache.length
        ? `共 ${mcpCache.length} 个 MCP · ${categoryCount} 个类别`
        : '暂无 MCP 服务';
    if (!mcpCache.length) {
        setPanelFilterHint('mcp-filter-hint', '');
        list.replaceChildren(toolItem('暂无 MCP 服务', true));
        return;
    }
    const servers = mcpCache.filter(mcpMatchesFilter);
    const rangeActive = Object.values(mcpTimeRange).some(value => value != null);
    setPanelFilterHint('mcp-filter-hint',
        servers.length === mcpCache.length && !rangeActive && mcpFilter === 'all'
            ? ''
            : `筛选结果：${servers.length} / ${mcpCache.length} 个 MCP`);
    list.replaceChildren(...(servers.length
        ? servers.map(mcpRow)
        : [toolItem('没有符合条件的 MCP 服务', true)]));
}

/* 应用 MCP 抽屉的时间段筛选 */
function applyMcpFilters() {
    const range = readPanelTimeRange('mcp', 'mcp-filter-hint');
    if (!range) return false;
    mcpTimeRange = range;
    renderMcpPanel();
    return true;
}

/* 打开 MCP 抽屉；传入类别卡片对应的筛选值 */
function openMcpPanel(filter = 'all') {
    mcpFilter = filter;
    clearPanelTimeFields('mcp');
    mcpTimeRange = { createdStart: null, createdEnd: null, lastStart: null, lastEnd: null };
    setPanelFilterHint('mcp-filter-hint', '');
    renderMcpCards();
    renderMcpPanel();
    $('mcp-panel').showModal();
    loadMcps();
}

async function loadMcps() {
    try {
        const response = await fetch('/api/mcp');
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        mcpCache = await response.json();
        renderMcpCards();
        renderMcpPanel();
    } catch (error) {
        console.error('MCP 列表加载失败', error);
        mcpCache = [];
        const sideCards = $('mcp-side-cards');
        if (sideCards) {
            sideCards.replaceChildren(categoryPlaceholderCard(`MCP 加载失败：${error.message}`));
        }
        $('mcp-panel-cards')?.replaceChildren(categoryPlaceholderCard('MCP 加载失败'));
        $('mcp-panel-summary').textContent = 'MCP 加载失败';
        $('mcp-panel-list')?.replaceChildren(toolItem(`MCP 加载失败：${error.message}`, true));
    }
}

function syncMcpFields() {
    const stdio = $('mcp-transport').value === 'stdio';
    for (const field of document.querySelectorAll('.mcp-fields')) {
        field.hidden = (field.dataset.transport === 'stdio') !== stdio;
    }
}

let editingMcpId = null;

function pairsToText(pairs) {
    return Object.entries(pairs || {}).map(([key, value]) => `${key}=${value}`).join('\n');
}

function openMcpDialog(server) {
    $('mcp-form').reset();
    $('mcp-error').hidden = true;
    $('mcp-error').textContent = '';
    editingMcpId = server && server.id != null ? server.id : null;
    $('mcp-dialog-title').textContent = server ? '编辑 MCP 服务' : '添加 MCP 服务';
    $('mcp-submit').textContent = server ? '保存修改' : '保存';
    if (server) {
        $('mcp-name').value = server.name || '';
        $('mcp-transport').value = server.transport || 'stdio';
        $('mcp-enabled').checked = server.enabled !== false;
        $('mcp-retry').value = server.retryCount == null ? 3 : server.retryCount;
        $('mcp-command').value = server.command || '';
        $('mcp-args').value = (server.args || []).join('\n');
        $('mcp-env').value = pairsToText(server.env);
        $('mcp-url').value = server.url || '';
        $('mcp-category').value = server.category || '';
        $('mcp-query').value = pairsToText(server.queryParams);
    } else {
        $('mcp-transport').value = 'stdio';
        $('mcp-enabled').checked = true;
    }
    syncMcpFields();
    $('mcp-dialog').showModal();
}

async function submitMcp(event) {
    event.preventDefault();
    const errorBox = $('mcp-error');
    errorBox.hidden = true;
    const transport = $('mcp-transport').value;
    const payload = {
        name: $('mcp-name').value.trim(),
        transport,
        enabled: $('mcp-enabled').checked,
        retryCount: Number($('mcp-retry').value)
    };
    if (transport === 'stdio') {
        payload.command = $('mcp-command').value.trim();
        payload.args = parseLines($('mcp-args').value);
        payload.env = parsePairs($('mcp-env').value);
    } else {
        payload.url = $('mcp-url').value.trim();
        payload.category = $('mcp-category').value;
        payload.queryParams = parsePairs($('mcp-query').value);
    }

    $('mcp-submit').disabled = true;
    const editing = editingMcpId !== null;
    try {
        const response = await fetch(editing ? `/api/mcp/${editingMcpId}` : '/api/mcp', {
            method: editing ? 'PUT' : 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload)
        });
        if (!response.ok) {
            const body = await response.json().catch(() => ({}));
            throw new Error(body.error || `HTTP ${response.status}`);
        }
        $('mcp-dialog').close();
        editingMcpId = null;
        await Promise.all([loadMcps(), loadTools()]);
        setStatus(editing ? `MCP ${payload.name} 已更新` : `MCP ${payload.name} 已添加`);
    } catch (error) {
        errorBox.textContent = `${editing ? '更新' : '添加'}失败：${error.message}`;
        errorBox.hidden = false;
    } finally {
        $('mcp-submit').disabled = false;
    }
}

async function deleteMcp(server) {
    if (!confirm('是否删除此MCP服务？')) return;
    try {
        const response = await fetch(`/api/mcp/${server.id}`, { method: 'DELETE' });
        if (!response.ok) {
            const body = await response.json().catch(() => ({}));
            throw new Error(body.error || `HTTP ${response.status}`);
        }
        await Promise.all([loadMcps(), loadTools()]);
        setStatus(`MCP ${server.name} 已删除`);
    } catch (error) {
        console.error('删除 MCP 失败', error);
        setStatus(`删除 MCP 失败：${error.message}`, true);
    }
}

/* ==================== 本地 API 工具管理 ==================== */

function parseApiParams(text) {
    const trimmed = String(text || '').trim();
    if (!trimmed) return [];
    let parsed;
    try {
        parsed = JSON.parse(trimmed);
    } catch (error) {
        throw new Error(`参数定义不是合法的 JSON：${error.message}`);
    }
    if (!Array.isArray(parsed)) {
        throw new Error('参数定义必须是 JSON 数组');
    }
    return parsed;
}

function apiParamsToText(params) {
    return params && params.length ? JSON.stringify(params, null, 2) : '';
}

/* 本地 API：按认证类别生成卡片，点击卡片打开抽屉并筛选 */
let apiCache = [];
let apiFilter = 'all';
let apiTimeRange = { createdStart: null, createdEnd: null, lastStart: null, lastEnd: null };

function apiCategoryKey(tool) {
    return tool.category || '__none__';
}

function apiCategoryLabel(key) {
    return key === '__none__' ? '无需认证' : key;
}

function apiMatchesFilter(tool) {
    const { createdStart, createdEnd, lastStart, lastEnd } = apiTimeRange;
    return (apiFilter === 'all' || apiCategoryKey(tool) === apiFilter)
        && inTimeRange(tool.createdAt, createdStart, createdEnd)
        && inTimeRange(tool.lastRunAt, lastStart, lastEnd);
}

function apiSummaryCard(label, count, value) {
    return categoryCard(label, count, value, apiFilter, openApiPanel);
}

function apiPlaceholderCard(text) {
    return categoryPlaceholderCard(text);
}

/* 同时刷新侧栏与抽屉里的类别卡片，保持高亮状态一致 */
function renderApiCards() {
    const categories = new Map();
    for (const tool of apiCache) {
        const key = apiCategoryKey(tool);
        categories.set(key, (categories.get(key) || 0) + 1);
    }
    const items = [['全部', apiCache.length, 'all']];
    for (const key of CATEGORY_KEYS) {
        items.push([apiCategoryLabel(key), categories.get(key) || 0, key]);
    }
    for (const id of ['api-side-cards', 'api-panel-cards']) {
        const container = $(id);
        if (!container) continue;
        container.replaceChildren(...items.map(([label, count, value]) => apiSummaryCard(label, count, value)));
    }
}

function renderApiPanel() {
    const list = $('api-panel-list');
    if (!list) return;
    const categoryCount = new Set(apiCache.map(apiCategoryKey)).size;
    $('api-panel-summary').textContent = apiCache.length
        ? `共 ${apiCache.length} 个 API · ${categoryCount} 个类别`
        : '暂无本地 API';
    if (!apiCache.length) {
        setPanelFilterHint('api-filter-hint', '');
        list.replaceChildren(toolItem('暂无本地 API 工具', true));
        return;
    }
    const tools = apiCache.filter(apiMatchesFilter);
    const rangeActive = Object.values(apiTimeRange).some(value => value != null);
    setPanelFilterHint('api-filter-hint',
        tools.length === apiCache.length && !rangeActive && apiFilter === 'all'
            ? ''
            : `筛选结果：${tools.length} / ${apiCache.length} 个 API`);
    list.replaceChildren(...(tools.length
        ? tools.map(apiRow)
        : [toolItem('没有符合条件的本地 API', true)]));
}

/* 应用本地 API 抽屉的时间段筛选 */
function applyApiFilters() {
    const range = readPanelTimeRange('api', 'api-filter-hint');
    if (!range) return false;
    apiTimeRange = range;
    renderApiPanel();
    return true;
}

/* 打开本地 API 抽屉；传入类别卡片对应的筛选值 */
function openApiPanel(filter = 'all') {
    apiFilter = filter;
    clearPanelTimeFields('api');
    apiTimeRange = { createdStart: null, createdEnd: null, lastStart: null, lastEnd: null };
    setPanelFilterHint('api-filter-hint', '');
    renderApiCards();
    renderApiPanel();
    $('api-panel').showModal();
    loadApiTools();
}

function apiRow(tool) {
    const item = document.createElement('li');
    item.className = 'mcp-row';

    const title = document.createElement('div');
    title.className = 'mcp-title';
    const name = document.createElement('span');
    name.className = 'mcp-name';
    name.textContent = tool.name;
    name.title = tool.name;
    const badge = document.createElement('span');
    badge.className = 'mcp-transport';
    badge.textContent = (tool.method || 'GET') + (tool.category ? ` · ${tool.category}` : '');
    const state = document.createElement('span');
    state.className = `mcp-state ${tool.enabled ? 'on' : 'off'}`;
    state.textContent = tool.enabled ? '启用' : '停用';
    title.append(name, badge, state);

    const detail = document.createElement('span');
    detail.className = 'mcp-detail';
    detail.textContent = tool.url || '';
    detail.title = detail.textContent;

    const params = tool.params || [];
    const meta = document.createElement('span');
    meta.className = 'mcp-meta';
    meta.textContent = !tool.enabled
        ? '未启用'
        : (params.length ? `${params.length} 个参数` : '无参数');

    const paramList = document.createElement('div');
    paramList.className = 'mcp-tools';
    paramList.hidden = true;
    if (tool.description) {
        const description = document.createElement('span');
        description.className = 'mcp-api-desc';
        description.textContent = tool.description;
        paramList.appendChild(description);
    }
    for (const param of params) {
        const chip = document.createElement('code');
        chip.textContent = `${param.name}: ${param.type || 'string'}${param.required ? ' *' : ''}`;
        chip.title = `${param.in || 'query'}${param.description ? ' · ' + param.description : ''}`;
        paramList.appendChild(chip);
    }

    const actions = document.createElement('div');
    actions.className = 'mcp-row-actions';
    const toggle = document.createElement('button');
    toggle.type = 'button';
    toggle.className = 'mcp-toggle';
    toggle.textContent = '查看参数';
    toggle.setAttribute('aria-expanded', 'false');
    toggle.onclick = () => {
        const expand = paramList.hidden;
        paramList.hidden = !expand;
        toggle.textContent = expand ? '收起参数' : '查看参数';
        toggle.setAttribute('aria-expanded', String(expand));
    };
    const edit = document.createElement('button');
    edit.type = 'button';
    edit.className = 'mcp-edit';
    edit.textContent = '编辑';
    edit.onclick = () => openApiDialog(tool);
    const remove = document.createElement('button');
    remove.type = 'button';
    remove.className = 'mcp-delete';
    remove.textContent = '删除';
    remove.title = '删除此 API 工具';
    remove.onclick = () => deleteApiTool(tool);
    actions.append(toggle, edit, remove);

    // 参数个数与操作按钮合并为一行，减少纵向占用
    const line = document.createElement('div');
    line.className = 'mcp-line api-line';
    line.append(meta, actions);

    item.append(title, detail, runMetaLine(tool, '该 API 尚未被调用'), paramList, line);
    return item;
}

async function loadApiTools() {
    try {
        const response = await fetch('/api/local-tools');
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        apiCache = await response.json();
        renderApiCards();
        renderApiPanel();
    } catch (error) {
        console.error('本地 API 列表加载失败', error);
        apiCache = [];
        $('api-side-cards').replaceChildren(apiPlaceholderCard('加载失败'));
        $('api-panel-cards').replaceChildren();
        $('api-panel-summary').textContent = '本地 API 加载失败';
        $('api-panel-list').replaceChildren(toolItem(`本地 API 加载失败：${error.message}`, true));
    }
}

let editingApiId = null;

function openApiDialog(tool) {
    $('api-form').reset();
    $('api-error').hidden = true;
    $('api-error').textContent = '';
    editingApiId = tool ? tool.id : null;
    $('api-dialog-title').textContent = tool ? '编辑本地 API' : '添加本地 API';
    $('api-submit').textContent = tool ? '保存修改' : '保存';
    if (tool) {
        $('api-name').value = tool.name || '';
        $('api-description').value = tool.description || '';
        $('api-method').value = tool.method || 'GET';
        $('api-url').value = tool.url || '';
        $('api-category').value = tool.category || '';
        $('api-params').value = apiParamsToText(tool.params);
        $('api-enabled').checked = tool.enabled !== false;
    } else {
        $('api-method').value = 'GET';
        $('api-category').value = '一线通';
        $('api-enabled').checked = true;
    }
    $('api-dialog').showModal();
}

async function submitApi(event) {
    event.preventDefault();
    const errorBox = $('api-error');
    errorBox.hidden = true;
    let params;
    try {
        params = parseApiParams($('api-params').value);
    } catch (error) {
        errorBox.textContent = error.message;
        errorBox.hidden = false;
        return;
    }
    const payload = {
        name: $('api-name').value.trim(),
        description: $('api-description').value.trim(),
        method: $('api-method').value,
        url: $('api-url').value.trim(),
        category: $('api-category').value,
        params,
        enabled: $('api-enabled').checked
    };

    $('api-submit').disabled = true;
    const editing = editingApiId !== null;
    try {
        const response = await fetch(editing ? `/api/local-tools/${editingApiId}` : '/api/local-tools', {
            method: editing ? 'PUT' : 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload)
        });
        if (!response.ok) {
            const body = await response.json().catch(() => ({}));
            throw new Error(body.error || `HTTP ${response.status}`);
        }
        $('api-dialog').close();
        editingApiId = null;
        await Promise.all([loadApiTools(), loadTools()]);
        setStatus(editing ? `API 工具 ${payload.name} 已更新` : `API 工具 ${payload.name} 已添加`);
    } catch (error) {
        errorBox.textContent = `${editing ? '更新' : '添加'}失败：${error.message}`;
        errorBox.hidden = false;
    } finally {
        $('api-submit').disabled = false;
    }
}

async function deleteApiTool(tool) {
    if (!confirm('是否删除此 API 工具？')) return;
    try {
        const response = await fetch(`/api/local-tools/${tool.id}`, { method: 'DELETE' });
        if (!response.ok) {
            const body = await response.json().catch(() => ({}));
            throw new Error(body.error || `HTTP ${response.status}`);
        }
        await Promise.all([loadApiTools(), loadTools()]);
        setStatus(`API 工具 ${tool.name} 已删除`);
    } catch (error) {
        console.error('删除 API 工具失败', error);
        setStatus(`删除 API 工具失败：${error.message}`, true);
    }
}

/* ==================== 定时任务管理 ==================== */

const TASK_STATUS_LABEL = { RUNNING: '执行中', SUCCESS: '成功', FAILED: '失败' };

function formatTaskTime(value, withSeconds = false) {
    if (!value) return '—';
    const date = new Date(String(value).replace(' ', 'T'));
    if (Number.isNaN(date.getTime())) return value;
    return date.toLocaleString('zh-CN', withSeconds
        ? {
            month: '2-digit', day: '2-digit', hour: '2-digit',
            minute: '2-digit', second: '2-digit', hour12: false
        }
        : { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false });
}

function taskStatusText(status) {
    return TASK_STATUS_LABEL[status] || status || '未执行';
}

/* MCP / 本地 API 最近执行状态 */
const RUN_STATUS_LABEL = { SUCCESS: '成功', ERROR: '失败', DENIED: '已拒绝', INTERRUPTED: '已中断' };

function runStatusText(status) {
    return RUN_STATUS_LABEL[status] || status || '未执行';
}

/* 列表中的「最近执行」信息行：时间、状态与结果摘要 */
function runMetaLine(entity, emptyText = '尚未执行') {
    const wrap = document.createElement('div');
    wrap.className = 'run-meta';
    if (!entity.lastRunAt) {
        wrap.classList.add('empty');
        wrap.textContent = emptyText;
        return wrap;
    }
    const time = document.createElement('span');
    time.className = 'run-time';
    time.textContent = `最近执行 ${formatTaskTime(entity.lastRunAt, true)}`;
    const status = document.createElement('span');
    status.className = `run-status ${String(entity.lastStatus || '').toLowerCase()}`;
    status.textContent = runStatusText(entity.lastStatus);
    wrap.append(time, status);
    if (entity.lastMessage) {
        const message = document.createElement('span');
        message.className = 'run-message';
        message.textContent = entity.lastMessage;
        message.title = entity.lastMessage;
        wrap.append(message);
    }
    return wrap;
}

function taskScheduleText(task) {
    return task.scheduleText || task.cron || '未设置';
}

function taskTargetText(task) {
    const type = task.targetType === 'TOOL' ? '工具' : '处理器';
    return `[${type}] ${task.handler || ''}`;
}

function taskRow(task) {
    const item = document.createElement('li');
    item.className = 'mcp-row';

    const title = document.createElement('div');
    title.className = 'mcp-title';
    const name = document.createElement('span');
    name.className = 'mcp-name';
    name.textContent = task.name;
    name.title = task.name;
    const schedule = document.createElement('span');
    schedule.className = 'mcp-transport';
    schedule.textContent = taskScheduleText(task);
    schedule.title = `执行时间：${taskScheduleText(task)} · cron：${task.cron || '—'} · 时区：${task.zone || 'Asia/Shanghai'}`;
    const state = document.createElement('span');
    state.className = `mcp-state ${task.enabled ? 'on' : 'off'}`;
    state.textContent = task.enabled ? '启用' : '停用';
    title.append(name, schedule, state);

    const targetLine = document.createElement('div');
    targetLine.className = 'mcp-line';
    const target = document.createElement('span');
    target.className = 'mcp-detail';
    target.textContent = `${taskTargetText(task)} · ${task.purpose || '未填写用途'}`;
    target.title = target.textContent;
    targetLine.appendChild(target);

    const metaLine = document.createElement('div');
    metaLine.className = 'mcp-line';
    const next = document.createElement('span');
    next.className = 'mcp-meta';
    const notify = task.targetType === 'TOOL'
        ? `任务会话 task-${task.id}`
        : task.notifySessionId
            ? `推送 ${task.notifyUserId || '默认用户'} / ${String(task.notifySessionId).slice(0, 8)}`
            : '不推送';
    const retry = task.retryEnabled
        ? ` · 失败重试 ${task.retryMaxTimes || 0} 次 / 每 ${task.retryIntervalMinutes || 0} 分钟`
        : '';
    next.textContent = task.enabled
        ? `${notify} · ${task.nextRunAt ? `下次 ${formatTaskTime(task.nextRunAt)}` : '待排期'}${retry}`
        : `已停用 · ${notify}${retry}`;
    metaLine.appendChild(next);

    const lastLine = document.createElement('div');
    lastLine.className = 'mcp-line';
    const last = document.createElement('span');
    last.className = 'mcp-detail';
    const time = task.lastRunAt ? ` · ${formatTaskTime(task.lastRunAt, true)}` : '';
    const message = task.lastMessage ? ` · ${task.lastMessage}` : '';
    last.textContent = `最近：${taskStatusText(task.lastStatus)}${time}${message}`;
    last.title = last.textContent;
    lastLine.appendChild(last);

    const actions = document.createElement('div');
    actions.className = 'mcp-row-actions';
    const toggle = document.createElement('button');
    toggle.type = 'button';
    toggle.className = 'mcp-toggle';
    toggle.textContent = task.enabled ? '停用' : '启用';
    toggle.onclick = () => toggleTask(task);
    const run = document.createElement('button');
    run.type = 'button';
    run.className = 'mcp-toggle';
    run.textContent = '立即执行';
    run.onclick = () => runTask(task);
    const logs = document.createElement('button');
    logs.type = 'button';
    logs.className = 'mcp-edit';
    logs.textContent = '日志';
    logs.onclick = () => openTaskLogs(task);
    const edit = document.createElement('button');
    edit.type = 'button';
    edit.className = 'mcp-edit';
    edit.textContent = '编辑';
    edit.onclick = () => openTaskDialog(task);
    const remove = document.createElement('button');
    remove.type = 'button';
    remove.className = 'mcp-delete';
    remove.textContent = '删除';
    remove.title = '删除此定时任务及其执行日志';
    remove.onclick = () => deleteTask(task);
    actions.append(toggle, run, logs, edit, remove);

    item.append(title, targetLine, metaLine, lastLine, actions);
    return item;
}

function renderTaskSummary(tasks) {
    const countByFrequency = frequency => tasks.filter(
        task => String(task.frequency || '').toUpperCase() === frequency).length;
    const daily = countByFrequency('DAILY');
    const weekly = countByFrequency('WEEKLY');
    const monthly = countByFrequency('MONTHLY');
    $('task-side-total').textContent = tasks.length;
    $('task-side-daily').textContent = daily;
    $('task-side-weekly').textContent = weekly;
    $('task-side-monthly').textContent = monthly;
    $('task-count-total').textContent = tasks.length;
    $('task-count-daily').textContent = daily;
    $('task-count-weekly').textContent = weekly;
    $('task-count-monthly').textContent = monthly;
    $('task-panel-summary').textContent = tasks.length
        ? `共 ${tasks.length} 个任务 · 每日 ${daily} · 每周 ${weekly} · 每月 ${monthly}`
        : '暂无定时任务';
}

/* 定时任务筛选状态：频率卡片 + 创建时间段 + 最近执行时间段 */
let taskCache = [];
let taskFilter = 'all';
let taskTimeRange = { createdStart: null, createdEnd: null, lastStart: null, lastEnd: null };

function pad2(value) {
    return String(value).padStart(2, '0');
}

/* ===== 时间选择控件：日期输入 + 时/分/秒下拉 ===== */

function fillTimeSelect(select, max) {
    const options = [];
    for (let index = 0; index <= max; index += 1) {
        const option = document.createElement('option');
        option.value = String(index);
        option.textContent = pad2(index);
        options.push(option);
    }
    select.replaceChildren(...options);
    select.value = '0';
}

/* 把一个 .datetime-field 容器渲染为日期输入与时分秒下拉 */
function setupDateTimeField(container) {
    const id = container.dataset.datetime;
    const date = document.createElement('input');
    date.type = 'date';
    date.className = 'datetime-date';
    date.id = `${id}-date`;
    date.setAttribute('aria-label', '日期');
    const colon = () => {
        const span = document.createElement('span');
        span.className = 'datetime-colon';
        span.textContent = ':';
        return span;
    };
    const createSelect = (suffix, label, max) => {
        const select = document.createElement('select');
        select.className = 'datetime-select';
        select.id = `${id}-${suffix}`;
        select.setAttribute('aria-label', label);
        fillTimeSelect(select, max);
        select.onchange = () => container.classList.add('filled');
        return select;
    };
    container.replaceChildren(
        date, colon(),
        createSelect('hour', '时', 23), colon(),
        createSelect('minute', '分', 59), colon(),
        createSelect('second', '秒', 59));
    date.oninput = () => container.classList.toggle('filled', Boolean(date.value));
    date.onkeydown = event => {
        if (event.key !== 'Enter') return;
        event.preventDefault();
        if (container.closest('.task-log-range')) {
            refreshTaskLogs();
        } else if (id.startsWith('mcp-filter-')) {
            applyMcpFilters();
        } else if (id.startsWith('api-filter-')) {
            applyApiFilters();
        } else {
            applyTaskFilters();
        }
    };
}

function setupDateTimeFields() {
    for (const container of document.querySelectorAll('.datetime-field[data-datetime]')) {
        setupDateTimeField(container);
    }
}

/* 读取时间控件，返回 yyyy-MM-ddTHH:mm:ss；未选日期返回空串 */
function dateTimeFieldValue(id) {
    const date = $(`${id}-date`);
    if (!date || !date.value) return '';
    const hour = $(`${id}-hour`).value;
    const minute = $(`${id}-minute`).value;
    const second = $(`${id}-second`).value;
    return `${date.value}T${pad2(hour)}:${pad2(minute)}:${pad2(second)}`;
}

/* 回填时间控件；value 为空或不合法时清空日期并复位时分秒 */
function setDateTimeFieldValue(id, value) {
    const date = $(`${id}-date`);
    if (!date) return;
    const match = /^(\d{4}-\d{2}-\d{2})(?:[T ](\d{1,2}):(\d{1,2})(?::(\d{1,2}))?)?$/
        .exec(String(value || '').trim());
    if (!match) {
        date.value = '';
        $(`${id}-hour`).value = '0';
        $(`${id}-minute`).value = '0';
        $(`${id}-second`).value = '0';
        date.closest('.datetime-field')?.classList.remove('filled');
        return;
    }
    date.value = match[1];
    $(`${id}-hour`).value = String(Number(match[2] || 0));
    $(`${id}-minute`).value = String(Number(match[3] || 0));
    $(`${id}-second`).value = String(Number(match[4] || 0));
    date.closest('.datetime-field')?.classList.add('filled');
}

function syncTaskFilterCards() {
    for (const card of document.querySelectorAll('[data-task-filter]')) {
        card.classList.toggle('active', card.dataset.taskFilter === taskFilter);
    }
}

function setTaskFilterHint(text, error = false) {
    const hint = $('task-filter-hint');
    hint.hidden = !text;
    hint.textContent = text || '';
    hint.classList.toggle('error', error);
}

function setPanelFilterHint(hintId, text, error = false) {
    const hint = $(hintId);
    if (!hint) return;
    hint.hidden = !text;
    hint.textContent = text || '';
    hint.classList.toggle('error', error);
}

/* 清空 MCP / 本地 API 抽屉的时间段控件 */
function clearPanelTimeFields(prefix) {
    for (const suffix of ['created-start', 'created-end', 'last-start', 'last-end']) {
        setDateTimeFieldValue(`${prefix}-filter-${suffix}`, '');
    }
}

/* 读取 MCP / 本地 API 抽屉的时间段控件，区间非法时返回 null */
function readPanelTimeRange(prefix, hintId) {
    const createdStartText = dateTimeFieldValue(`${prefix}-filter-created-start`);
    const createdEndText = dateTimeFieldValue(`${prefix}-filter-created-end`);
    const lastStartText = dateTimeFieldValue(`${prefix}-filter-last-start`);
    const lastEndText = dateTimeFieldValue(`${prefix}-filter-last-end`);
    if (createdStartText && createdEndText && createdStartText > createdEndText) {
        setPanelFilterHint(hintId, '创建时间段：开始时间不能晚于结束时间', true);
        return null;
    }
    if (lastStartText && lastEndText && lastStartText > lastEndText) {
        setPanelFilterHint(hintId, '最近执行时间段：开始时间不能晚于结束时间', true);
        return null;
    }
    const toMillis = text => (text ? new Date(text).getTime() : null);
    setPanelFilterHint(hintId, '');
    return {
        createdStart: toMillis(createdStartText),
        createdEnd: toMillis(createdEndText),
        lastStart: toMillis(lastStartText),
        lastEnd: toMillis(lastEndText)
    };
}

/* 判断时间是否落在闭区间内；未设置区间时始终匹配 */
function inTimeRange(value, start, end) {
    if (start == null && end == null) return true;
    if (!value) return false;
    const time = new Date(value).getTime();
    if (Number.isNaN(time)) return false;
    if (start != null && time < start) return false;
    if (end != null && time > end) return false;
    return true;
}

function taskMatchesFilters(task) {
    if (taskFilter !== 'all'
        && String(task.frequency || '').toUpperCase() !== taskFilter.toUpperCase()) {
        return false;
    }
    const { createdStart, createdEnd, lastStart, lastEnd } = taskTimeRange;
    return inTimeRange(task.createdAt, createdStart, createdEnd)
        && inTimeRange(task.lastRunAt, lastStart, lastEnd);
}

/* 按频率卡片与时间段重新渲染任务列表 */
function renderTaskList() {
    const list = $('task-list');
    if (!taskCache.length) {
        list.replaceChildren(toolItem('暂无定时任务', true));
        return;
    }
    const tasks = taskCache.filter(taskMatchesFilters);
    list.replaceChildren(...(tasks.length
        ? tasks.map(taskRow)
        : [toolItem('没有符合条件的任务', true)]));
    const rangeActive = Object.values(taskTimeRange).some(value => value != null);
    setTaskFilterHint(rangeActive ? `筛选结果：${tasks.length} / ${taskCache.length} 个任务` : '');
}

/* 读取时间段控件并校验，返回是否成功应用 */
function applyTaskFilters() {
    const createdStartText = dateTimeFieldValue('task-filter-created-start');
    const createdEndText = dateTimeFieldValue('task-filter-created-end');
    const lastStartText = dateTimeFieldValue('task-filter-last-start');
    const lastEndText = dateTimeFieldValue('task-filter-last-end');
    if (createdStartText && createdEndText && createdStartText > createdEndText) {
        setTaskFilterHint('创建时间段：开始时间不能晚于结束时间', true);
        return false;
    }
    if (lastStartText && lastEndText && lastStartText > lastEndText) {
        setTaskFilterHint('最近执行时间段：开始时间不能晚于结束时间', true);
        return false;
    }
    const toMillis = text => (text ? new Date(text).getTime() : null);
    taskTimeRange = {
        createdStart: toMillis(createdStartText),
        createdEnd: toMillis(createdEndText),
        lastStart: toMillis(lastStartText),
        lastEnd: toMillis(lastEndText)
    };
    setTaskFilterHint('');
    renderTaskList();
    return true;
}

/* 打开任务抽屉；点击统计卡片时传入对应频率筛选 */
function openTaskPanel(filter = 'all', resetTime = true) {
    taskFilter = filter;
    if (resetTime) {
        for (const id of ['task-filter-created-start', 'task-filter-created-end',
            'task-filter-last-start', 'task-filter-last-end']) {
            setDateTimeFieldValue(id, '');
        }
        taskTimeRange = { createdStart: null, createdEnd: null, lastStart: null, lastEnd: null };
        setTaskFilterHint('');
    }
    syncTaskFilterCards();
    $('task-panel').showModal();
    loadTasks();
}

async function loadTasks() {
    const list = $('task-list');
    try {
        const response = await fetch('/api/scheduled-tasks');
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        const tasks = await response.json();
        taskCache = tasks;
        renderTaskSummary(tasks);
        renderTaskList();
    } catch (error) {
        console.error('定时任务列表加载失败', error);
        taskCache = [];
        for (const id of ['task-side-total', 'task-side-daily', 'task-side-weekly', 'task-side-monthly',
            'task-count-total', 'task-count-daily', 'task-count-weekly', 'task-count-monthly']) {
            $(id).textContent = '—';
        }
        list.replaceChildren(toolItem(`定时任务加载失败：${error.message}`, true));
    }
}

let editingTaskId = null;

const taskTargets = { loaded: false, handlers: {}, tools: [] };

async function loadTaskTargets(force = false) {
    if (taskTargets.loaded && !force) return taskTargets;
    try {
        const response = await fetch('/api/scheduled-tasks/targets');
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        const data = await response.json();
        taskTargets.loaded = true;
        taskTargets.handlers = data.handlers || {};
        taskTargets.tools = Array.isArray(data.tools) ? data.tools : [];
    } catch (error) {
        console.error('执行目标加载失败', error);
    }
    return taskTargets;
}

function briefText(value, maxLength = 22) {
    const text = String(value || '').replace(/\s+/g, ' ').trim();
    if (!text) return '';
    return text.length > maxLength ? `${text.slice(0, maxLength)}…` : text;
}

function toolSourceName(sourceType) {
    if (sourceType === 'mcp') return 'MCP';
    if (sourceType === 'localApi') return '本地 API';
    return '业务工具';
}

function taskTargetDescription(type, name) {
    if (!name) return '';
    if (type === 'HANDLER') return taskTargets.handlers[name] || '';
    const tool = taskTargets.tools.find(item => item.name === name);
    return tool ? (tool.description || '') : '';
}

function renderTaskTargetOptions(selected) {
    const type = $('task-target-type').value;
    const select = $('task-target');
    select.replaceChildren();
    const placeholder = document.createElement('option');
    placeholder.value = '';
    placeholder.textContent = '请选择';
    select.appendChild(placeholder);
    if (type === 'HANDLER') {
        for (const [name, description] of Object.entries(taskTargets.handlers)) {
            const option = document.createElement('option');
            option.value = name;
            option.title = description || name;
            const brief = briefText(description);
            option.textContent = brief ? `${name} · ${brief}` : name;
            select.appendChild(option);
        }
    } else {
        const groups = [
            { key: 'mcp', label: 'MCP 工具' },
            { key: 'localApi', label: '本地 API' },
            { key: 'business', label: '业务工具' }
        ];
        for (const group of groups) {
            const tools = taskTargets.tools
                .filter(tool => (tool.sourceType || 'business') === group.key)
                .sort((a, b) => String(a.name).localeCompare(String(b.name)));
            if (!tools.length) continue;
            const optgroup = document.createElement('optgroup');
            optgroup.label = group.label;
            for (const tool of tools) {
                const option = document.createElement('option');
                option.value = tool.name;
                option.title = tool.description || tool.name;
                const brief = briefText(tool.description, 20);
                option.textContent = brief ? `${tool.name} · ${brief}` : tool.name;
                optgroup.appendChild(option);
            }
            select.appendChild(optgroup);
        }
    }
    if (selected && [...select.options].some(item => item.value === selected)) {
        select.value = selected;
    }
    updateTaskTargetDescription();
}

function updateTaskTargetDescription() {
    const type = $('task-target-type').value;
    const name = $('task-target').value;
    const description = taskTargetDescription(type, name);
    const tool = type === 'TOOL' && name
        ? taskTargets.tools.find(item => item.name === name)
        : null;
    const badge = $('task-target-source');
    if (type === 'HANDLER') {
        badge.textContent = name ? '内置处理器' : '处理器';
    } else {
        badge.textContent = tool ? toolSourceName(tool.sourceType) : '工具';
    }
    const text = $('task-target-text');
    text.textContent = description || '选择工具或处理器后显示说明';
    text.title = description || '';
    // 工具任务的结果统一写入任务会话 task-<id>-<任务名>，无需选择推送会话
    const toolTask = type === 'TOOL';
    $('task-notify-row').hidden = toolTask;
    $('task-notify-hint').textContent = toolTask
        ? '工具任务的结果统一写入该任务自己的会话 task-<任务ID>-<任务名>，无需选择推送会话。'
        : '任务结果会写入当前登录用户的所选会话并实时推送；选择「不推送」则只执行并记录日志。';
}

function fillNotifySessionOptions(task) {
    const select = $('task-notify-session');
    select.replaceChildren();
    const add = (value, text) => {
        const option = document.createElement('option');
        option.value = value;
        option.textContent = text;
        select.appendChild(option);
    };
    add('__current__', `当前会话（${sessionId.slice(0, 8)}）`);
    add('__new__', '新建会话');
    add('__none__', '不推送');
    for (const conversation of sessions) {
        if (conversation.sessionId === sessionId) continue;
        add(conversation.sessionId,
            `${conversation.title || '未命名'} · ${conversation.sessionId.slice(0, 8)}`);
    }
    const notifySessionId = task ? (task.notifySessionId || '') : '';
    if (!task) {
        select.value = '__current__';
    } else if (!notifySessionId) {
        select.value = '__none__';
    } else if (notifySessionId === sessionId) {
        select.value = '__current__';
    } else {
        if (!sessions.some(item => item.sessionId === notifySessionId)) {
            add(notifySessionId, `已推送会话 · ${notifySessionId.slice(0, 8)}`);
        }
        select.value = notifySessionId;
    }
}

function updateTaskScheduleRows() {
    const frequency = $('task-frequency').value;
    const intervalUnit = $('task-interval-unit').value;
    const timeVisible = frequency === 'DAILY' || frequency === 'WEEKLY' || frequency === 'MONTHLY';
    $('task-hour-row').hidden = !timeVisible;
    $('task-minute-row').hidden = !timeVisible;
    $('task-weekday-row').hidden = frequency !== 'WEEKLY';
    $('task-day-row').hidden = frequency !== 'MONTHLY';
    $('task-interval-row').hidden = frequency === 'CUSTOM' || intervalUnit === 'NONE';
    $('task-cron-row').hidden = frequency !== 'CUSTOM';
    $('task-interval-label').textContent =
        intervalUnit === 'HOURS' ? '间隔（小时）' : '间隔（分钟）';
    const intervalInput = $('task-interval');
    intervalInput.max = intervalUnit === 'HOURS' ? '23' : '59';
    if (Number(intervalInput.value) > Number(intervalInput.max)) {
        intervalInput.value = intervalInput.max;
    }
    updateTaskSchedulePreview();
}

function buildCronPreview() {
    const frequency = $('task-frequency').value;
    const intervalUnit = $('task-interval-unit').value;
    const minute = Number($('task-minute').value);
    const hour = Number($('task-hour').value);
    let minuteField = String(minute);
    let hourField = String(hour);
    if (frequency !== 'CUSTOM' && intervalUnit === 'MINUTES') {
        // 分钟间隔按整点对齐，保证每 N 分钟连续执行
        minuteField = `*/${Number($('task-interval').value)}`;
        hourField = `${hour}-23`;
    } else if (frequency !== 'CUSTOM' && intervalUnit === 'HOURS') {
        hourField = `${hour}-23/${Number($('task-interval').value)}`;
    }
    switch (frequency) {
        case 'DAILY':
            return `0 ${minuteField} ${hourField} * * *`;
        case 'WEEKLY':
            return `0 ${minuteField} ${hourField} * * ${Number($('task-weekday').value)}`;
        case 'MONTHLY':
            return `0 ${minuteField} ${hourField} ${Number($('task-day-of-month').value)} * *`;
        default:
            return $('task-cron').value.trim();
    }
}

function taskSchedulePreviewText(frequency) {
    const pad = value => String(value).padStart(2, '0');
    const hour = pad(Number($('task-hour').value));
    const minuteAligned = $('task-interval-unit').value === 'MINUTES';
    const minute = minuteAligned ? '00' : pad(Number($('task-minute').value));
    switch (frequency) {
        case 'DAILY':
            return `每日 ${hour}:${minute}`;
        case 'WEEKLY': {
            const label = $('task-weekday').selectedOptions[0]?.textContent || '每周';
            return `${label} ${hour}:${minute}`;
        }
        case 'MONTHLY':
            return `每月 ${Number($('task-day-of-month').value)} 日 ${hour}:${minute}`;
        default:
            return '自定义 cron';
    }
}

function updateTaskSchedulePreview() {
    const frequency = $('task-frequency').value;
    const preview = $('task-schedule-preview');
    if (frequency === 'CUSTOM') {
        const cron = $('task-cron').value.trim();
        preview.textContent = cron ? `cron：${cron}` : '请填写 cron 表达式';
        return;
    }
    const intervalUnit = $('task-interval-unit').value;
    let text = taskSchedulePreviewText(frequency);
    if (intervalUnit !== 'NONE') {
        const unit = intervalUnit === 'HOURS' ? '小时' : '分钟';
        text += ` 起每隔 ${Number($('task-interval').value)} ${unit}（至 23:59）`;
    }
    preview.textContent = `执行时间：${text}（cron：${buildCronPreview()}）`;
}

async function openTaskDialog(task) {
    $('task-form').reset();
    $('task-error').hidden = true;
    $('task-error').textContent = '';
    editingTaskId = task && task.id != null ? task.id : null;
    $('task-dialog-title').textContent = task ? '编辑定时任务' : '添加定时任务';
    $('task-submit').textContent = task ? '保存修改' : '保存';
    $('task-name').value = task ? (task.name || '') : '';
    $('task-purpose').value = task ? (task.purpose || '') : '';
    $('task-params').value = task && task.params ? task.params : '';
    $('task-hour').value = String(task && task.hour != null ? task.hour : 8);
    $('task-minute').value = String(task && task.minute != null ? task.minute : 0);
    $('task-weekday').value = task && task.weekday != null ? String(task.weekday) : '1';
    $('task-day-of-month').value = task && task.dayOfMonth != null ? task.dayOfMonth : 1;
    $('task-interval').value = task && task.interval != null ? task.interval : 30;
    $('task-frequency').value = task && ['DAILY', 'WEEKLY', 'MONTHLY', 'CUSTOM'].includes(task.frequency)
        ? task.frequency
        : 'DAILY';
    $('task-interval-unit').value = task && task.intervalUnit ? task.intervalUnit : 'NONE';
    $('task-cron').value = task && task.cron ? task.cron : '';
    $('task-enabled').checked = !task || task.enabled !== false;
    $('task-retry-enabled').checked = !!(task && task.retryEnabled);
    $('task-retry-interval').value = task && task.retryIntervalMinutes != null ? task.retryIntervalMinutes : 5;
    $('task-retry-max').value = task && task.retryMaxTimes != null ? task.retryMaxTimes : 3;
    $('task-target-type').value =
        task && task.targetType === 'HANDLER' ? 'HANDLER' : 'TOOL';
    fillNotifySessionOptions(task);
    $('task-dialog').showModal();

    await loadTaskTargets();
    renderTaskTargetOptions(task ? task.handler : '');
    updateTaskTargetDescription();
    updateTaskScheduleRows();
}

async function submitTask(event) {
    event.preventDefault();
    const errorBox = $('task-error');
    errorBox.hidden = true;
    const frequency = $('task-frequency').value;
    const intervalUnit = $('task-interval-unit').value;
    const params = $('task-params').value.trim();
    if (params) {
        try {
            const parsed = JSON.parse(params);
            if ($('task-target-type').value === 'TOOL'
                && (parsed === null || Array.isArray(parsed) || typeof parsed !== 'object')) {
                throw new Error('工具参数必须是 JSON 对象');
            }
        } catch (error) {
            errorBox.textContent = `参数不是合法的 JSON：${error.message}`;
            errorBox.hidden = false;
            return;
        }
    }
    const isToolTask = $('task-target-type').value === 'TOOL';
    const notifyChoice = $('task-notify-session').value;
    let notifySessionId = null;
    // 工具任务固定写入任务会话，仅处理器任务需要单独选择推送会话
    if (!isToolTask) {
        if (notifyChoice === '__current__') {
            notifySessionId = sessionId;
        } else if (notifyChoice === '__new__') {
            notifySessionId = crypto.randomUUID();
        } else if (notifyChoice !== '__none__') {
            notifySessionId = notifyChoice;
        }
    }
    const payload = {
        name: $('task-name').value.trim(),
        targetType: $('task-target-type').value,
        handler: $('task-target').value,
        purpose: $('task-purpose').value.trim(),
        params: params || null,
        frequency,
        intervalUnit: frequency === 'CUSTOM' ? 'NONE' : intervalUnit,
        cron: frequency === 'CUSTOM' ? $('task-cron').value.trim() : null,
        zone: 'Asia/Shanghai',
        notifyUserId: userId,
        notifySessionId,
        retryEnabled: $('task-retry-enabled').checked,
        retryIntervalMinutes: Number($('task-retry-interval').value),
        retryMaxTimes: Number($('task-retry-max').value),
        enabled: $('task-enabled').checked
    };
    if (!payload.handler) {
        errorBox.textContent = '请选择要执行的工具或处理器';
        errorBox.hidden = false;
        return;
    }
    if (!payload.purpose) {
        errorBox.textContent = '请填写用途说明，说明该任务要完成什么';
        errorBox.hidden = false;
        return;
    }
    if (!Number.isInteger(payload.retryIntervalMinutes)
        || payload.retryIntervalMinutes < 1 || payload.retryIntervalMinutes > 1440) {
        errorBox.textContent = '失败重试间隔应为 1-1440 分钟';
        errorBox.hidden = false;
        return;
    }
    if (!Number.isInteger(payload.retryMaxTimes)
        || payload.retryMaxTimes < 1 || payload.retryMaxTimes > 10) {
        errorBox.textContent = '最多重试次数应为 1-10 次';
        errorBox.hidden = false;
        return;
    }
    if (frequency === 'DAILY' || frequency === 'WEEKLY' || frequency === 'MONTHLY') {
        payload.hour = Number($('task-hour').value);
        payload.minute = Number($('task-minute').value);
    }
    if (frequency === 'WEEKLY') {
        payload.weekday = Number($('task-weekday').value);
    }
    if (frequency === 'MONTHLY') {
        payload.dayOfMonth = Number($('task-day-of-month').value);
    }
    if (frequency !== 'CUSTOM' && intervalUnit !== 'NONE') {
        payload.interval = Number($('task-interval').value);
    }
    if (frequency === 'CUSTOM' && !payload.cron) {
        errorBox.textContent = '请填写 cron 表达式';
        errorBox.hidden = false;
        return;
    }

    $('task-submit').disabled = true;
    const editing = editingTaskId !== null;
    try {
        const response = await fetch(editing ? `/api/scheduled-tasks/${editingTaskId}` : '/api/scheduled-tasks', {
            method: editing ? 'PUT' : 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload)
        });
        if (!response.ok) {
            const body = await response.json().catch(() => ({}));
            throw new Error(body.error || `HTTP ${response.status}`);
        }
        $('task-dialog').close();
        editingTaskId = null;
        await loadTasks();
        setStatus(editing ? `任务 ${payload.name} 已更新` : `任务 ${payload.name} 已添加`);
    } catch (error) {
        errorBox.textContent = `${editing ? '更新' : '添加'}失败：${error.message}`;
        errorBox.hidden = false;
    } finally {
        $('task-submit').disabled = false;
    }
}

async function deleteTask(task) {
    if (!confirm(`是否删除定时任务“${task.name}”及其执行日志？`)) return;
    try {
        const response = await fetch(`/api/scheduled-tasks/${task.id}`, { method: 'DELETE' });
        if (!response.ok) {
            const body = await response.json().catch(() => ({}));
            throw new Error(body.error || `HTTP ${response.status}`);
        }
        await loadTasks();
        setStatus(`定时任务 ${task.name} 已删除`);
    } catch (error) {
        console.error('删除定时任务失败', error);
        setStatus(`删除定时任务失败：${error.message}`, true);
    }
}

async function toggleTask(task) {
    const action = task.enabled ? 'disable' : 'enable';
    try {
        const response = await fetch(`/api/scheduled-tasks/${task.id}/${action}`, { method: 'POST' });
        if (!response.ok) {
            const body = await response.json().catch(() => ({}));
            throw new Error(body.error || `HTTP ${response.status}`);
        }
        await loadTasks();
        setStatus(`任务 ${task.name} 已${task.enabled ? '停用' : '启用'}`);
    } catch (error) {
        console.error('切换定时任务状态失败', error);
        setStatus(`切换任务状态失败：${error.message}`, true);
    }
}

async function runTask(task) {
    try {
        const response = await fetch(`/api/scheduled-tasks/${task.id}/run`, { method: 'POST' });
        if (!response.ok) {
            const body = await response.json().catch(() => ({}));
            throw new Error(body.error || `HTTP ${response.status}`);
        }
        setStatus(`任务 ${task.name} 已提交执行`);
        setTimeout(loadTasks, 1200);
    } catch (error) {
        console.error('立即执行定时任务失败', error);
        setStatus(`立即执行失败：${error.message}`, true);
    }
}

let taskLogTaskId = null;

function taskLogPlaceholder(text) {
    const item = document.createElement('p');
    item.className = 'placeholder';
    item.textContent = text;
    return item;
}

function taskLogRow(log) {
    // 使用 details 支持展开/收起，标题展示开始时间、结束时间与状态
    const row = document.createElement('details');
    const statusClass = String(log.status || '').toLowerCase();
    row.className = `task-log-row ${statusClass}`;
    const head = document.createElement('summary');
    head.className = 'task-log-head';
    const started = formatTaskTime(log.startedAt, true);
    const finished = log.finishedAt ? formatTaskTime(log.finishedAt, true) : '进行中';
    const title = document.createElement('span');
    title.className = 'task-log-title';
    const retrySuffix = Number(log.retryAttempt) > 0
        ? `·（重试第 ${log.retryAttempt}/${log.retryMaxTimes || log.retryAttempt} 次）`
        : '';
    title.textContent = `${started} → ${finished} · ${taskStatusText(log.status)}${retrySuffix}`;
    head.append(title);
    const message = document.createElement('div');
    message.className = 'task-log-message';
    // 日志内容按 Markdown 渲染，表格、列表与代码块更易读
    mdSet(message, log.message || '（无输出）');
    row.append(head, message);
    return row;
}

async function refreshTaskLogs() {
    const list = $('task-log-list');
    if (taskLogTaskId == null) {
        list.replaceChildren(taskLogPlaceholder('请选择任务'));
        return;
    }
    const start = dateTimeFieldValue('task-log-start');
    const end = dateTimeFieldValue('task-log-end');
    try {
        const params = new URLSearchParams({ limit: '200' });
        if (start) params.set('start', start);
        if (end) params.set('end', end);
        const response = await fetch(
            `/api/scheduled-tasks/${taskLogTaskId}/logs?${params.toString()}`);
        if (!response.ok) {
            const body = await response.json().catch(() => ({}));
            throw new Error(body.error || `HTTP ${response.status}`);
        }
        const logs = await response.json();
        if (!logs.length) {
            list.replaceChildren(taskLogPlaceholder('该时间段内暂无执行日志'));
            return;
        }
        list.replaceChildren(...logs.map(taskLogRow));
    } catch (error) {
        console.error('任务日志加载失败', error);
        list.replaceChildren(taskLogPlaceholder(`日志加载失败：${error.message}`));
    }
}

function openTaskLogs(task) {
    taskLogTaskId = task.id;
    $('task-log-title').textContent = `执行日志 · ${task.name}`;
    setDateTimeFieldValue('task-log-start', '');
    setDateTimeFieldValue('task-log-end', '');
    $('task-log-list').replaceChildren(taskLogPlaceholder('加载中…'));
    $('task-log-dialog').showModal();
    refreshTaskLogs();
}

/* ==================== 管理 Token ==================== */

function formatAuthExpiry(expiresAt) {
    if (expiresAt == null) return '未知';
    const date = new Date(expiresAt);
    return Number.isNaN(date.getTime()) ? '未知' : date.toLocaleString('zh-CN', { hour12: false });
}

function maskToken(token) {
    if (!token) return '未设置';
    return token.length <= 16 ? token : `${token.slice(0, 12)}...${token.slice(-6)}`;
}

function showAuthMessage(element, text, error) {
    element.hidden = !text;
    element.textContent = text || '';
    element.className = error ? 'auth-message error' : 'auth-message success';
}

function authActionButton(text, onClick) {
    const button = document.createElement('button');
    button.type = 'button';
    button.className = 'auth-row-action';
    button.textContent = text;
    button.onclick = onClick;
    return button;
}

const AUTH_STATUS_LABEL = { VALID: '有效', EXPIRED: '已过期', INVALID: '无效', EMPTY: '未设置' };

function authStatusOf(item) {
    if (item && item.tokenStatus) return item.tokenStatus;
    if (!item || !item.token) return 'EMPTY';
    if (item.tokenExpiresAt == null) return 'INVALID';
    return item.tokenExpiresAt <= Date.now() ? 'EXPIRED' : 'VALID';
}

function authExpiryText(item, status) {
    if (status === 'EMPTY') return '未设置';
    if (status === 'INVALID') return '无法解析有效期';
    return formatAuthExpiry(item?.tokenExpiresAt);
}

/* 主界面“管理token”旁的状态提示：存在过期或无效 Token 时红色高亮 */
async function refreshAuthWarning() {
    const warning = $('auth-warning');
    const link = $('auth-open');
    warning.onclick = () => openAuthDialog();
    try {
        const response = await fetch('/api/auth-config', { cache: 'no-store' });
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        const configs = await response.json();
        const invalidCount = configs.filter(item => {
            const status = authStatusOf(item);
            return status === 'EXPIRED' || status === 'INVALID';
        }).length;
        warning.hidden = invalidCount === 0;
        warning.textContent = invalidCount > 0 ? `Token 已过期/无效 ${invalidCount} 个` : '';
        warning.title = invalidCount > 0 ? '点击更新过期或无效的 Token' : '';
        link.classList.toggle('auth-invalid', invalidCount > 0);
    } catch (error) {
        console.error('Token 状态检查失败', error);
        warning.hidden = true;
        link.classList.remove('auth-invalid');
    }
}

function authRow(item) {
    const status = authStatusOf(item);
    const invalid = status === 'EXPIRED' || status === 'INVALID';
    const row = document.createElement('div');
    row.className = invalid ? 'auth-row invalid' : 'auth-row';

    const info = document.createElement('div');
    info.className = 'auth-row-info';
    const category = document.createElement('span');
    category.className = 'auth-row-category';
    category.textContent = item.category || '未设置类别';
    const badge = document.createElement('span');
    badge.className = `auth-row-status ${status.toLowerCase()}`;
    badge.textContent = invalid ? `Token ${AUTH_STATUS_LABEL[status]}` : AUTH_STATUS_LABEL[status];
    category.appendChild(badge);
    const token = document.createElement('span');
    token.className = 'auth-row-token';
    token.textContent = maskToken(item.token);
    const expiry = document.createElement('span');
    expiry.className = 'auth-row-expiry';
    expiry.textContent = `过期：${authExpiryText(item, status)}`;
    info.append(category, token, expiry);

    const actions = document.createElement('div');
    actions.className = 'auth-row-actions';
    actions.append(
        authActionButton('查看', () => showAuthForm('view', item)),
        authActionButton('编辑', () => showAuthForm('edit', item)),
        authActionButton('删除', () => deleteAuth(item))
    );

    row.append(info, actions);
    return row;
}

function renderAuthList(configs) {
    const list = $('auth-list');
    list.replaceChildren();
    const invalidCount = configs.filter(item => {
        const status = authStatusOf(item);
        return status === 'EXPIRED' || status === 'INVALID';
    }).length;
    const tip = $('auth-invalid-tip');
    tip.hidden = invalidCount === 0;
    tip.textContent = invalidCount > 0
        ? `当前有 ${invalidCount} 个过期或无效 Token，请及时更新，否则相关工具与定时任务会执行失败`
        : '';
    if (!configs.length) {
        const empty = document.createElement('p');
        empty.className = 'auth-empty';
        empty.textContent = '暂无 Token，请点击“新增 Token”添加';
        list.appendChild(empty);
        return;
    }
    configs.forEach(item => list.appendChild(authRow(item)));
}

async function refreshAuthList(keepMessage = false) {
    if (!keepMessage) {
        showAuthMessage($('auth-list-message'), '', false);
    }
    try {
        const response = await fetch('/api/auth-config');
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        renderAuthList(await response.json());
    } catch (error) {
        console.error('Token 列表加载失败', error);
        showAuthMessage($('auth-list-message'), `加载失败：${error.message}`, true);
    }
}

let authEditingId = null;

function showAuthList() {
    authEditingId = null;
    $('auth-list-view').hidden = false;
    $('auth-form').hidden = true;
}

/**
 * 打开新增/编辑/查看界面；view 时字段只读、隐藏保存按钮。
 */
function showAuthForm(mode, item) {
    $('auth-list-view').hidden = true;
    $('auth-form').hidden = false;
    $('auth-form').reset();
    $('auth-message').hidden = true;
    $('auth-token-status').hidden = true;

    const readonly = mode === 'view';
    authEditingId = item?.id ?? null;
    $('auth-form-title').textContent = mode === 'new' ? '新增 Token'
        : (mode === 'edit' ? '编辑 Token' : '查看 Token');
    $('auth-category').disabled = readonly;
    $('auth-category').value = item?.category || '一线通';
    $('auth-token').value = item?.token || '';
    $('auth-token').readOnly = readonly;
    $('auth-submit').hidden = readonly;
    $('auth-cancel').textContent = readonly ? '关闭' : '取消';
    if (readonly) {
        const status = authStatusOf(item);
        $('auth-token-status').hidden = false;
        $('auth-token-status').textContent =
            `状态：${AUTH_STATUS_LABEL[status]} · 过期时间：${authExpiryText(item, status)}`;
    }
    if (mode !== 'view') {
        $('auth-token').focus();
    }
}

async function openAuthDialog() {
    showAuthList();
    $('auth-dialog').showModal();
    await refreshAuthList();
}

/**
 * Token 变更后当前用户可能改变，首页各栏与依赖用户的运行时数据都需要重新拉取。
 */
async function refreshHomeData() {
    const previousUserId = userId;
    await resolveUserId();
    // 用户切换后旧会话属于他人，直接切到新会话，避免界面残留他人数据
    if (userId !== previousUserId) startNewChat();
    // SSE 建连时按用户过滤，必须按新用户重建
    connectNotifications();
    await Promise.all([
        refreshAuthWarning(),
        loadMcps(),
        loadApiTools(),
        loadTasks(),
        loadTools(),
        loadTaskTargets(true),
        refreshSessions()
    ]);
    // MCP 重连可能晚于保存接口返回，稍后再拉一次，确保工具、来源与可调度目标一致
    setTimeout(() => {
        loadMcps();
        loadTools();
        loadTaskTargets(true);
    }, 1500);
}

async function submitAuth(event) {
    event.preventDefault();
    const message = $('auth-message');
    message.hidden = true;
    const payload = {
        id: authEditingId,
        category: $('auth-category').value,
        token: $('auth-token').value.trim()
    };
    if (!payload.token) {
        showAuthMessage(message, '保存失败：Token 不能为空', true);
        return;
    }

    $('auth-submit').disabled = true;
    try {
        const response = await fetch('/api/auth-config', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload)
        });
        if (!response.ok) {
            const body = await response.json().catch(() => ({}));
            throw new Error(body.message || `HTTP ${response.status}`);
        }
        const saved = await response.json().catch(() => ({}));
        showAuthList();
        await refreshAuthList(true);
        showAuthMessage($('auth-list-message'),
            saved.tokenStatus === 'VALID' ? '保存成功'
                : '保存成功，但该 Token 已过期，数据接口将无法访问，请更新为有效 Token',
            saved.tokenStatus !== 'VALID');
        await refreshHomeData();
    } catch (error) {
        showAuthMessage(message, `保存失败：${error.message}`, true);
    } finally {
        $('auth-submit').disabled = false;
    }
}

async function deleteAuth(item) {
    if (!window.confirm(`确认删除类别“${item.category}”的 Token 吗？`)) {
        return;
    }
    try {
        const response = await fetch(
            `/api/auth-config?category=${encodeURIComponent(item.category)}`, { method: 'DELETE' });
        if (!response.ok) {
            const body = await response.json().catch(() => ({}));
            throw new Error(body.message || `HTTP ${response.status}`);
        }
        await refreshAuthList(true);
        showAuthMessage($('auth-list-message'), '删除成功', false);
        await refreshHomeData();
    } catch (error) {
        showAuthMessage($('auth-list-message'), `删除失败：${error.message}`, true);
    }
}

$('auth-open').onclick = event => {
    event.preventDefault();
    openAuthDialog();
};
$('auth-close').onclick = () => $('auth-dialog').close();
$('auth-add').onclick = () => showAuthForm('new', null);
$('auth-cancel').onclick = showAuthList;
$('auth-form').onsubmit = submitAuth;

$('mcp-manage').onclick = () => openMcpPanel('all');
$('mcp-panel-close').onclick = () => $('mcp-panel').close();
$('mcp-panel-add').onclick = () => openMcpDialog(null);
$('mcp-cancel').onclick = () => $('mcp-dialog').close();
$('mcp-transport').onchange = syncMcpFields;
$('mcp-form').onsubmit = submitMcp;

$('api-manage').onclick = () => openApiPanel('all');
$('api-panel-close').onclick = () => $('api-panel').close();
$('api-panel-add').onclick = () => openApiDialog(null);
$('api-cancel').onclick = () => $('api-dialog').close();
$('api-form').onsubmit = submitApi;

$('task-manage').onclick = () => openTaskPanel('all');
// 侧栏与抽屉的统计卡片：点击后打开抽屉并按该卡片筛选
for (const card of document.querySelectorAll('[data-task-filter]')) {
    card.onclick = () => openTaskPanel(card.dataset.taskFilter);
}
$('task-filter-query').onclick = applyTaskFilters;
$('mcp-filter-query').onclick = applyMcpFilters;
$('mcp-filter-reset').onclick = () => {
    clearPanelTimeFields('mcp');
    mcpTimeRange = { createdStart: null, createdEnd: null, lastStart: null, lastEnd: null };
    setPanelFilterHint('mcp-filter-hint', '');
    renderMcpPanel();
};
$('api-filter-query').onclick = applyApiFilters;
$('api-filter-reset').onclick = () => {
    clearPanelTimeFields('api');
    apiTimeRange = { createdStart: null, createdEnd: null, lastStart: null, lastEnd: null };
    setPanelFilterHint('api-filter-hint', '');
    renderApiPanel();
};
$('task-filter-reset').onclick = () => {
    for (const id of ['task-filter-created-start', 'task-filter-created-end',
        'task-filter-last-start', 'task-filter-last-end']) {
        setDateTimeFieldValue(id, '');
    }
    taskTimeRange = { createdStart: null, createdEnd: null, lastStart: null, lastEnd: null };
    setTaskFilterHint('');
    renderTaskList();
};
$('task-panel-close').onclick = () => $('task-panel').close();
$('task-add').onclick = () => openTaskDialog(null);
$('task-cancel').onclick = () => $('task-dialog').close();
$('task-form').onsubmit = submitTask;
$('task-target-type').onchange = () => renderTaskTargetOptions('');
$('task-target').onchange = updateTaskTargetDescription;
$('task-frequency').onchange = updateTaskScheduleRows;
$('task-interval-unit').onchange = updateTaskScheduleRows;
$('task-weekday').onchange = updateTaskSchedulePreview;
['task-hour', 'task-minute'].forEach(id => {
    $(id).onchange = updateTaskSchedulePreview;
});
['task-day-of-month', 'task-interval', 'task-cron'].forEach(id => {
    $(id).oninput = updateTaskSchedulePreview;
});
$('task-log-close').onclick = () => $('task-log-dialog').close();
$('task-log-query').onclick = refreshTaskLogs;
$('task-log-reset').onclick = () => {
    setDateTimeFieldValue('task-log-start', '');
    setDateTimeFieldValue('task-log-end', '');
    refreshTaskLogs();
};

// 可用工具：管理面板的搜索、筛选、排序与批量标注
$('tool-manage').onclick = () => $('tool-dialog').showModal();
// 侧栏工具卡片：点击后打开抽屉并展示该卡片对应的数据
for (const card of document.querySelectorAll('[data-tool-card]')) {
    card.onclick = () => openToolPanelPreset(card.dataset.toolCard);
}
$('tool-panel-close').onclick = () => $('tool-dialog').close();
$('tool-search').oninput = (event) => {
    toolQuery = event.target.value.trim().toLowerCase();
    renderToolGroups();
};
$('tool-filters').onclick = (event) => {
    const button = event.target.closest('.tool-filter');
    if (!button) return;
    toolFilter = button.dataset.filter;
    syncToolFilterButtons();
    renderToolGroups();
};
$('tool-source-filters').onclick = (event) => {
    const button = event.target.closest('.tool-filter');
    if (!button) return;
    const source = button.dataset.source;
    if (source === 'all') {
        toolSourceFilters.clear();
    } else if (toolSourceFilters.has(source)) {
        toolSourceFilters.delete(source);
    } else {
        toolSourceFilters.add(source);
    }
    syncToolFilterButtons();
    renderToolGroups();
};
$('tool-sort').onchange = (event) => {
    toolSort = event.target.value;
    renderToolGroups();
};
$('tool-batch-clear').onclick = () => batchSetDangerous(toolCache.tools, false);

// 初始化时间选择控件与任务表单的时/分下拉
setupDateTimeFields();
fillTimeSelect($('task-hour'), 23);
$('task-hour').value = '8';
fillTimeSelect($('task-minute'), 59);
$('task-minute').value = '0';

// 初始化统计卡片的高亮状态
syncTaskFilterCards();

// 页面加载时立即请求一次 MCP、API、定时任务与工具列表
if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', () => {
        refreshAuthWarning();
        loadMcps();
        loadApiTools();
        loadTasks();
        loadTools();
    });
} else {
    refreshAuthWarning();
    loadMcps();
    loadApiTools();
    loadTasks();
    loadTools();
}

for (const button of document.querySelectorAll('[data-api-prompt]')) {
    button.onclick = () => {
        $('prompt').value = button.dataset.apiPrompt;
        $('prompt').focus();
    };
}

function emptyState() {
    const el = document.createElement('div');
    el.className = 'message empty';
    el.textContent = '发送一条消息，或点击左侧「试一试」开始。';
    return el;
}

$('messages').appendChild(emptyState());

function startNewChat() {
    sessionId = crypto.randomUUID();
    setSession();
    $('messages').replaceChildren(emptyState());
    $('trace').replaceChildren();
    eventCount = 0;
    toolCount = 0;
    $('count').textContent = '0';
    $('tools').textContent = '0';
    $('history').selectedIndex = -1;
    setStatus('就绪');
}

$('new-chat').onclick = () => {
    if (streaming) return;
    startNewChat();
};

$('delete-session').onclick = async () => {
    if (streaming) return;
    if (!confirm(`确认删除会话 ${sessionId.slice(0, 8)} 吗？删除后不可恢复。`)) return;
    try {
        await fetch(`/api/session/deleteSession?userId=${encodeURIComponent(userId)}&sessionId=${encodeURIComponent(sessionId)}`,
            { method: 'DELETE' });
    } catch (error) {
        console.error('删除会话失败', error);
    }
    // 无论服务端是否存在，列表都以服务端为准刷新
    await refreshSessions();
    startNewChat();
    setStatus('会话已删除');
};

$('clear-sessions').onclick = async () => {
    if (streaming) return;
    if (!confirm('确认清空全部会话吗？删除后不可恢复。')) return;
    try {
        await fetch(`/api/session/clearSessions?userId=${encodeURIComponent(userId)}`, { method: 'DELETE' });
    } catch (error) {
        console.error('清空会话失败', error);
    }
    await refreshSessions();
    startNewChat();
    setStatus('全部会话已清空');
};

function message(role, kind) {
    $('messages').querySelector('.message.empty')?.remove();
    const el = document.createElement('div');
    el.className = `message ${kind}`;
    const label = document.createElement('div');
    label.className = 'role';
    label.textContent = role;
    const text = document.createElement('div');
    text.className = 'text';
    const time = document.createElement('div');
    time.className = 'msg-time';
    time.hidden = true;
    el.append(label, text, time);
    $('messages').appendChild(el);
    $('messages').scrollTop = $('messages').scrollHeight;
    return text;
}

/** 记录气泡发起时间，调用后时间行显示「发起 yyyy-MM-dd HH:mm:ss」 */
function markMessageStart(textEl, when = Date.now()) {
    const el = textEl && textEl.closest ? textEl.closest('.message') : null;
    if (!el) return;
    el.dataset.startedAt = String(when);
    renderMessageTime(el);
}

/** 记录气泡完成时间，调用后时间行追加「完成 yyyy-MM-dd HH:mm:ss」 */
function markMessageEnd(textEl, when = Date.now()) {
    const el = textEl && textEl.closest ? textEl.closest('.message') : null;
    if (!el) return;
    el.dataset.finishedAt = String(when);
    renderMessageTime(el);
}

function renderMessageTime(el) {
    const box = el.querySelector('.msg-time');
    if (!box) return;
    const start = Number(el.dataset.startedAt || 0);
    if (!start) {
        box.hidden = true;
        box.textContent = '';
        return;
    }
    const parts = [`发起 ${formatClock(start)}`];
    const end = Number(el.dataset.finishedAt || 0);
    if (end) parts.push(`完成 ${formatClock(end)}`);
    box.textContent = parts.join(' · ');
    box.hidden = false;
}

function formatClock(ts) {
    const d = new Date(ts);
    const pad = n => String(n).padStart(2, '0');
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} `
        + `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}

/** 历史回放：按后端记录的时间补上发起/完成时间，旧数据无时间则保持隐藏 */
function applyHistoryTime(textEl, item) {
    const start = parseHistoryTime(item.startedAt);
    const end = parseHistoryTime(item.finishedAt);
    if (!start) return;
    markMessageStart(textEl, start);
    if (end) markMessageEnd(textEl, end);
}

/** 后端时间格式为 yyyy-MM-dd HH:mm:ss[.SSS]，转成可解析的本地时间 */
function parseHistoryTime(value) {
    if (!value) return 0;
    const ts = Date.parse(String(value).trim().replace(' ', 'T'));
    return Number.isNaN(ts) ? 0 : ts;
}

/* ==================== Markdown 表格渲染 ==================== */

/* 气泡文本的原始内容（含未渲染的 Markdown），流式追加时据此重新渲染 */
const MD_RAW = new WeakMap();

function mdIsSeparator(line) {
    return /^\s*\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)+\|?\s*$/.test(line || '');
}

function mdSplitRow(line) {
    let text = String(line).trim();
    if (text.startsWith('|')) text = text.slice(1);
    if (text.endsWith('|')) text = text.slice(0, -1);
    return text.split('|').map(cell => cell.trim());
}

function mdAligns(line) {
    return mdSplitRow(line).map(cell => {
        const left = cell.startsWith(':');
        const right = cell.endsWith(':');
        if (left && right) return 'center';
        if (right) return 'right';
        return left ? 'left' : '';
    });
}

/* 单元格内的简单行内语法：**加粗**、`代码`、[文字](链接) */
function mdInline(parent, text) {
    const pattern = /(\*\*[^*]+\*\*|`[^`]+`|\[[^\]]+\]\([^)\s]+\))/g;
    let last = 0;
    let match;
    while ((match = pattern.exec(text))) {
        if (match.index > last) parent.appendChild(document.createTextNode(text.slice(last, match.index)));
        const token = match[0];
        if (token.startsWith('**')) {
            const strong = document.createElement('strong');
            strong.textContent = token.slice(2, -2);
            parent.appendChild(strong);
        } else if (token.startsWith('`')) {
            const code = document.createElement('code');
            code.textContent = token.slice(1, -1);
            parent.appendChild(code);
        } else {
            const link = /^\[([^\]]+)\]\(([^)\s]+)\)$/.exec(token);
            const anchor = document.createElement('a');
            anchor.textContent = link[1];
            anchor.href = link[2];
            anchor.target = '_blank';
            anchor.rel = 'noopener';
            parent.appendChild(anchor);
        }
        last = match.index + token.length;
    }
    if (last < text.length) parent.appendChild(document.createTextNode(text.slice(last)));
}

function mdTable(header, aligns, rows) {
    const wrap = document.createElement('div');
    wrap.className = 'md-table';
    const table = document.createElement('table');

    const thead = document.createElement('thead');
    const headRow = document.createElement('tr');
    header.forEach((cell, index) => {
        const th = document.createElement('th');
        if (aligns[index]) th.style.textAlign = aligns[index];
        mdInline(th, cell);
        headRow.appendChild(th);
    });
    thead.appendChild(headRow);
    table.appendChild(thead);

    const tbody = document.createElement('tbody');
    for (const row of rows) {
        const tr = document.createElement('tr');
        for (let index = 0; index < header.length; index++) {
            const td = document.createElement('td');
            if (aligns[index]) td.style.textAlign = aligns[index];
            mdInline(td, row[index] ?? '');
            tr.appendChild(td);
        }
        tbody.appendChild(tr);
    }
    const totalRow = mdTotalRow(header, aligns, rows);
    if (totalRow) tbody.appendChild(totalRow);
    table.appendChild(tbody);
    wrap.appendChild(table);
    return wrap;
}

/* 数量列识别：只对这些列做合计，百分比/占比/均价等非数量列不合计 */
const MD_QUANTITY_HEADER_RE = /数量|台数|订单数|销量|台/;
const MD_RATIO_HEADER_RE = /占比|百分比|比例|增长|环比|同比|均价|单价|价格|金额|率/;

/**
 * 数量统计表末尾补一行「合计」：数量列求和，其它列写「—」。
 * 表里已有合计/总计行，或没有数量列时返回 null。
 */
function mdTotalRow(header, aligns, rows) {
    if (!rows || rows.length < 2) return null;
    // 单元格可能带 markdown 强调（如 **合计**），需去掉标记后再判断是否已有合计行
    const hasTotal = rows.some(row => /^(合计|总计)[：:]?$/.test(
        String(row[0] ?? '').replace(/[*_`~]/g, '').replace(/\s/g, '')));
    if (hasTotal) return null;
    const quantityIndexes = header
        .map((cell, index) => ({ text: String(cell ?? ''), index }))
        .filter(item => item.index > 0
            && MD_QUANTITY_HEADER_RE.test(item.text)
            && !MD_RATIO_HEADER_RE.test(item.text))
        .map(item => item.index);
    if (!quantityIndexes.length) return null;

    const totals = new Map();
    for (const index of quantityIndexes) {
        let sum = 0;
        let seen = false;
        for (const row of rows) {
            const value = mdParseNumber(row[index]);
            if (value === null) continue;
            sum += value;
            seen = true;
        }
        if (seen) totals.set(index, sum);
    }
    if (!totals.size) return null;

    const tr = document.createElement('tr');
    tr.className = 'md-total-row';
    header.forEach((cell, index) => {
        const td = document.createElement('td');
        if (aligns[index]) td.style.textAlign = aligns[index];
        if (index === 0) {
            td.textContent = '合计';
        } else if (totals.has(index)) {
            td.textContent = String(totals.get(index));
        } else {
            td.textContent = '—';
        }
        tr.appendChild(td);
    });
    return tr;
}

function mdParseNumber(value) {
    if (value === undefined || value === null) return null;
    const text = String(value).replace(/[,，\s]/g, '').replace(/[台辆单个]/g, '');
    if (!text || !/^-?\d+(\.\d+)?$/.test(text)) return null;
    return Number(text);
}

function mdHeading(level, text) {
    const el = document.createElement('div');
    el.className = `md-heading md-h${level}`;
    mdInline(el, text);
    return el;
}

/* 围栏代码块：保留原样文本，横向可滚动 */
function mdCodeBlock(code, lang) {
    const wrap = document.createElement('div');
    wrap.className = 'md-code';
    const pre = document.createElement('pre');
    const codeEl = document.createElement('code');
    if (lang) codeEl.className = `language-${lang}`;
    codeEl.textContent = code;
    pre.appendChild(codeEl);
    wrap.appendChild(pre);
    return wrap;
}

function mdList(lines, ordered) {
    const list = document.createElement(ordered ? 'ol' : 'ul');
    list.className = 'md-list';
    for (const line of lines) {
        const li = document.createElement('li');
        mdInline(li, line.replace(/^\s*(?:[-*+]|\d+[.)])\s+/, ''));
        list.appendChild(li);
    }
    return list;
}

function mdQuote(lines) {
    const quote = document.createElement('blockquote');
    quote.className = 'md-quote';
    for (const line of lines) {
        const p = document.createElement('div');
        mdInline(p, line.replace(/^\s*>\s?/, ''));
        quote.appendChild(p);
    }
    return quote;
}

/* 时间轴：连续两行以上“日期 + 描述”的内容按时间轴展示（如车辆生命周期节点） */
// 兼容日期/时间被反引号或加粗包裹的写法，如 `2025-01-25 14:40:39`、**2025-01-25**
const MD_TIMELINE_RE = /^\s*(?:[-*+]\s+)?[`*_]*(\d{4}[-/年]\d{1,2}[-/月]\d{1,2}日?)(?:\s+(\d{1,2}:\d{2}(?::\d{2})?))?[`*_]*\s+(.+)$/;

function mdTimelineDate(raw) {
    const m = /^(\d{4})[-/年](\d{1,2})[-/月](\d{1,2})日?$/.exec(raw);
    if (!m) return raw;
    return `${m[1]}-${m[2].padStart(2, '0')}-${m[3].padStart(2, '0')}`;
}

/* 输出侧兜底：车辆时间节点回答只保留工具返回的原样内容，去掉时序推理、异常判断与闭环结论 */
let lastUserQuestion = '';
const ANALYSIS_REQUEST_RE = /分析|异常|原因|为什么|为啥|是否合理|合理|对比|解释|判断|是否正常|有没有问题/;
const TIMELINE_ANALYSIS_WORDS = [
    '异常', '失真', '倒挂', '矛盾', '不一致', '不合理', '疑似',
    '隐含规则', '证据链', '闭环', '四元', '四者一致', '以业务实际为准',
    '推断', '推测', '预计', '意味着', '说明该', '同时触发', '校验', '验证',
    '早于', '晚于', '时序', '不可接受', '业务校验', '时间戳异常',
    '未发生', '未录入', '均为空', '无对应环节', '无记录', '为空',
    '全链路', '可信', '非空', '权威'
];
const VEHICLE_ANSWER_RE = /车架号|VIN|vin|车架|车辆|台账|invoiceDate|realSaleDate|bookDate|buyoutDate|jiNanOutDate|dealerInDate|is_book|flag_real_sale|truck_status_name/;
const VEHICLE_QUESTION_RE = /车架号|VIN|vin|车架|车辆|整车|时间节点|时间轴|生命周期|状态轨迹|台账|订车|实销|开票|出库|入库|买断|排产|下线|上线/;
const TIMELINE_ONLY_QUESTION_RE = /时间节点|时间轴|生命周期|状态轨迹|节点信息/;

function isVehicleQuestion(text) {
    return VEHICLE_QUESTION_RE.test(text || '');
}
const TIMELINE_NOISE_PAREN_RE = /[（(][^（）()]*(?:早于|晚于|同时|属|异常|失真|倒挂|规则|意味着|因此|所以|说明)[^（）()]*[）)]/g;
const TIMELINE_STATUS_EVIDENCE_RE = /^\s*(?:[-*+]\s+)?[A-Za-z_][\w.]*\s*=\s*\S+(?:\s*→.*)?$/;

/* 去掉时间轴行中括号内的原因说明与结论，只保留日期、节点名与工具返回值 */
function stripTimelineNoise(line) {
    return line
        .replace(TIMELINE_NOISE_PAREN_RE, '')
        .replace(/[，,、；;][^，,、；;。]*(?:早于|晚于|异常|失真|倒挂|属|同时触发)[^。]*$/, '')
        .replace(/[，,]\s*(?:属|说明|意味着|因此|所以)[^。；;]*$/, '')
        .replace(/\s{2,}/g, ' ')
        .trimEnd();
}

function sanitizeTimelineAnswer(text, allowAnalysis = false, timelineOnly = false) {
    const raw = text || '';
    if (!raw || allowAnalysis) return raw;
    // 仅在车辆时间节点类回答上生效，避免误删普通回答
    const timelineCount = raw.split('\n').filter(line => MD_TIMELINE_RE.test(line)).length;
    const nodeHits = (raw.match(/订车|实销|开票|出库|入库|买断|排产|下线|上线/g) || []).length;
    if (timelineCount < 2 && !VEHICLE_ANSWER_RE.test(raw) && nodeHits < 3) return raw;

    // 用户问的是时间节点时，只保留时间轴本身：前言、总结、异常提示、空节点清单一律不展示
    if (timelineOnly) {
        const timelineLines = raw.split('\n')
            .filter(line => MD_TIMELINE_RE.test(line))
            .map(line => stripTimelineNoise(line).trimEnd());
        if (timelineLines.length >= 2) return timelineLines.join('\n');
    }

    const blocks = [];
    let current = [];
    const flush = () => {
        if (current.length) blocks.push(current);
        current = [];
    };
    for (const line of raw.split('\n')) {
        if (line.trim()) {
            current.push(line);
        } else {
            flush();
            blocks.push([]);
        }
    }
    flush();

    const kept = [];
    // 紧跟在被删除的分析段落之后的 “字段 = 值 → 状态” 证据清单一并删除
    let dropStatusList = false;
    for (const block of blocks) {
        if (!block.length) {
            kept.push('');
            continue;
        }
        const blockText = block.join('\n');
        if (block.some(line => MD_TIMELINE_RE.test(line))) {
            kept.push(block.map(stripTimelineNoise).join('\n'));
            dropStatusList = false;
            continue;
        }
        // 非时间轴段落：含推理或异常判断（且不是表格）时整段删除
        if (!blockText.includes('|') && TIMELINE_ANALYSIS_WORDS.some(word => blockText.includes(word))) {
            dropStatusList = true;
            continue;
        }
        if (dropStatusList && block.every(line => TIMELINE_STATUS_EVIDENCE_RE.test(line))) {
            continue;
        }
        dropStatusList = false;
        kept.push(blockText);
    }
    return kept.join('\n').replace(/\n{3,}/g, '\n\n').trim();
}

/* 流结束后的兜底：即使没有收到最终 TEXT，也会清理已流式输出的分析内容 */
function applyAnswerGuard(target) {
    const raw = MD_RAW.get(target) || '';
    if (!raw.trim()) return;
    const allowAnalysis = !isVehicleQuestion(lastUserQuestion) || ANALYSIS_REQUEST_RE.test(lastUserQuestion);
    const timelineOnly = TIMELINE_ONLY_QUESTION_RE.test(lastUserQuestion);
    const cleaned = sanitizeTimelineAnswer(raw, allowAnalysis, timelineOnly);
    if (cleaned !== raw && cleaned.trim()) mdSet(target, cleaned);
}

function mdTimeline(lines) {
    const wrap = document.createElement('div');
    wrap.className = 'md-timeline';
    const items = [];
    for (const line of lines) {
        const m = MD_TIMELINE_RE.exec(line);
        if (!m) continue;
        const item = document.createElement('div');
        item.className = 'md-timeline-item';
        const dot = document.createElement('span');
        dot.className = 'md-timeline-dot';
        const body = document.createElement('div');
        body.className = 'md-timeline-body';
        const date = document.createElement('div');
        date.className = 'md-timeline-date';
        date.textContent = mdTimelineDate(m[1]) + (m[2] ? ' ' + m[2] : '');
        const text = document.createElement('div');
        text.className = 'md-timeline-text';
        mdInline(text, m[3]);
        body.append(date, text);
        item.append(dot, body);
        items.push(item);
    }
    // 首尾节点使用不同颜色，便于快速定位起点与终点
    items.forEach((item, index) => {
        if (index === 0) item.classList.add('md-timeline-first');
        if (index === items.length - 1) item.classList.add('md-timeline-last');
        wrap.appendChild(item);
    });
    return wrap;
}

function mdRender(el) {
    const raw = MD_RAW.get(el) || '';
    const cursor = el.querySelector('.cursor');
    el.replaceChildren();

    const lines = raw.split('\n');
    let buffer = [];
    const flush = () => {
        if (!buffer.length) return;
        const text = buffer.join('\n');
        buffer = [];
        if (!text.trim()) return;
        const block = document.createElement('div');
        block.className = 'md-p';
        mdInline(block, text);
        el.appendChild(block);
    };

    for (let i = 0; i < lines.length; i++) {
        const line = lines[i];

        // 围栏代码块必须优先于表格识别，避免代码里的 | 被当成表格
        const fence = /^\s*```(\S*)\s*$/.exec(line);
        if (fence) {
            flush();
            const codeLines = [];
            i++;
            // 流式过程中结束围栏可能还没到，先按代码块展示
            while (i < lines.length && !/^\s*```\s*$/.test(lines[i])) {
                codeLines.push(lines[i]);
                i++;
            }
            el.appendChild(mdCodeBlock(codeLines.join('\n'), fence[1]));
            continue;
        }

        if (line.includes('|') && mdIsSeparator(lines[i + 1])) {
            flush();
            const header = mdSplitRow(line);
            const aligns = mdAligns(lines[i + 1]);
            const rows = [];
            i += 2;
            while (i < lines.length && lines[i].trim() && lines[i].includes('|')) {
                rows.push(mdSplitRow(lines[i]));
                i++;
            }
            i--;
            el.appendChild(mdTable(header, aligns, rows));
            continue;
        }

        if (!line.trim()) {
            flush();
            continue;
        }

        const heading = /^\s*(#{1,6})\s+(.*)$/.exec(line);
        if (heading) {
            flush();
            el.appendChild(mdHeading(heading[1].length, heading[2]));
            continue;
        }

        if (/^\s*>\s?/.test(line)) {
            flush();
            const quotes = [];
            while (i < lines.length && /^\s*>\s?/.test(lines[i])) {
                quotes.push(lines[i]);
                i++;
            }
            i--;
            el.appendChild(mdQuote(quotes));
            continue;
        }

        if (/^\s*([-*_])\1{2,}\s*$/.test(line)) {
            flush();
            const hr = document.createElement('hr');
            hr.className = 'md-hr';
            el.appendChild(hr);
            continue;
        }

        // 连续 2 行以上“日期 + 描述”按时间轴渲染
        if (MD_TIMELINE_RE.test(line)) {
            const items = [line];
            let j = i + 1;
            while (j < lines.length && MD_TIMELINE_RE.test(lines[j])) {
                items.push(lines[j]);
                j++;
            }
            if (items.length >= 2) {
                flush();
                el.appendChild(mdTimeline(items));
                i = j - 1;
                continue;
            }
        }

        const ordered = /^\s*\d+[.)]\s+/.test(line);
        if (ordered || /^\s*[-*+]\s+/.test(line)) {
            flush();
            const items = [];
            const pattern = ordered ? /^\s*\d+[.)]\s+/ : /^\s*[-*+]\s+/;
            while (i < lines.length && pattern.test(lines[i])) {
                items.push(lines[i]);
                i++;
            }
            i--;
            el.appendChild(mdList(items, ordered));
            continue;
        }

        buffer.push(line);
    }
    flush();
    if (cursor) el.appendChild(cursor);
}

function mdSet(el, text) {
    MD_RAW.set(el, text || '');
    mdRender(el);
    // 历史消息或流式结束后的助手回答都渲染可点击选项；流式中（有光标）不渲染
    if (!el.querySelector('.cursor') && el.closest('.message.assistant')) {
        const kb = Boolean(el.closest('#kb-messages'));
        mdRenderFollowUps(el, question => {
            if (kb) {
                if (!kbStreaming) kbSend(question);
            } else if (!streaming) {
                send(question);
            }
        });
    }
}

function mdAppend(el, chunk) {
    if (!chunk) return;
    mdSet(el, (MD_RAW.get(el) || '') + chunk);
}

/* 从“选项 → 说明”形式的行中提取可点击的后续选项，兼容问句与维度标签 */
function mdFollowUps(text) {
    const result = [];
    let fenced = false;
    for (const raw of String(text || '').split(/\r?\n/)) {
        if (/^\s*```/.test(raw)) {
            fenced = !fenced;
            continue;
        }
        if (fenced) continue;
        let line = raw.trim();
        // 表格行不作为选项
        if (!line || line.startsWith('|')) continue;
        line = line.replace(/^[\s>*\-+•·🔹🔸✅💡📌]+/, '');
        const parts = line.split(/\s*(?:→|->)\s*/);
        if (parts.length < 2) continue;
        const label = parts[0].replace(/\*\*|`/g, '').trim();
        if (label.length < 2 || label.length > 40) continue;
        // 纯数字/百分比不是可选项
        if (/^[\d.,%]+$/.test(label) || label.includes('。')) continue;
        if (!result.includes(label)) result.push(label);
    }
    return result;
}

/* 在回答末尾渲染可点击的后续问题，点击后直接继续对话 */
function mdRenderFollowUps(el, onPick) {
    el.querySelector('.md-followups')?.remove();
    const items = mdFollowUps(MD_RAW.get(el) || '');
    if (!items.length) return;
    const box = document.createElement('div');
    box.className = 'md-followups';
    for (const item of items) {
        const button = document.createElement('button');
        button.type = 'button';
        button.className = 'md-followup';
        button.textContent = item;
        button.onclick = () => onPick(item);
        box.appendChild(button);
    }
    el.appendChild(box);
}

/* 容器是否停在底部：流式输出只在这里为真时才自动跟随，避免打断用户向上翻阅 */
function atBottom(box, threshold = 80) {
    return box.scrollHeight - box.scrollTop - box.clientHeight < threshold;
}

const SOURCE_CLASS = {
    TextBlockDeltaEvent: 'delta',
    AgentResultEvent: 'final',
    ToolCallEndEvent: 'tool-call',
    ToolResultEndEvent: 'tool-result',
    INTERRUPT: 'interrupt',
    InterruptRequested: 'interrupt'
};

function trace(type, detail, raw, source) {
    eventCount++;
    $('count').textContent = String(eventCount);
    const item = document.createElement('li');
    const button = document.createElement('button');
    button.type = 'button';
    const seq = document.createElement('span');
    seq.className = 'seq';
    seq.textContent = `#${eventCount}`;
    const event = document.createElement('span');
    event.className = 'event';
    event.textContent = `${type} ${detail}`;
    button.append(seq, event);
    if (source) {
        const origin = document.createElement('span');
        origin.className = `source ${SOURCE_CLASS[source] ?? 'other'}`;
        origin.textContent = source;
        button.append(origin);
    }
    button.onclick = () => {
        $('payload').textContent = JSON.stringify(raw, null, 2);
        $('detail').showModal();
    };
    item.appendChild(button);
    $('trace').prepend(item);
    $('trace').scrollTop = 0;
}

$('close-detail').onclick = () => $('detail').close();

// 点击抽屉/弹窗的空白背景（backdrop）时自动关闭
for (const dialog of document.querySelectorAll('dialog')) {
    dialog.addEventListener('click', event => {
        if (event.target === dialog) dialog.close();
    });
}

const TOOL_STATE_TEXT = { SUCCESS: '成功', ERROR: '失败', INTERRUPTED: '中断', DENIED: '拒绝', RUNNING: '执行中' };

// TOOL_RESULT 是终态事件：RUNNING 或缺失都说明框架没给终态，按成功处理
function toolStateText(event) {
    const name = !event.toolState || event.toolState === 'RUNNING' ? 'SUCCESS' : event.toolState;
    return TOOL_STATE_TEXT[name] ?? name;
}

function toolCard(event, anchor) {
    const stick = atBottom($('messages'));
    const card = document.createElement('div');
    card.className = 'message tool';
    card.dataset.toolId = event.toolId ?? '';
    const head = document.createElement('div');
    head.className = 'tool-head';
    const name = document.createElement('div');
    name.className = 'tool-name';
    name.textContent = `工具 ${event.toolName ?? '未知工具'}`;
    if (dangerousTools.has(event.toolName)) {
        card.classList.add('dangerous');
        const badge = document.createElement('span');
        badge.className = 'danger-badge';
        badge.textContent = '危险';
        name.appendChild(badge);
    }
    const state = document.createElement('span');
    state.className = 'tool-state';
    state.textContent = '执行中';
    head.append(name, state);
    const id = document.createElement('div');
    id.className = 'tool-id';
    id.textContent = `id ${event.toolId ?? '-'}`;
    const params = document.createElement('pre');
    params.className = 'tool-params';
    params.textContent = `参数\n${JSON.stringify(event.toolInput ?? {}, null, 2)}`;
    const result = document.createElement('pre');
    result.className = 'tool-result';
    result.textContent = '结果\n等待返回…';
    card.append(head, id, params, result);
    // 插到助手气泡之前，保证工具信息显示在助手回复的上面
    if (anchor && anchor.parentElement === $('messages')) {
        $('messages').insertBefore(card, anchor);
    } else {
        $('messages').appendChild(card);
    }
    if (stick) $('messages').scrollTop = $('messages').scrollHeight;
    return card;
}

// 工具失败文本前缀，与服务端 AgentService.FAILURE_PREFIXES 保持一致
const TOOL_FAILURE_PREFIXES = [
    '查询失败：',
    '定位参数缺失：',
    '本地 API 调用失败：',
    '本地 API 返回 HTTP ',
    '本地系统接口调用失败：',
    '参数错误：',
    '参数 keyword 不能为空'
];

/**
 * 工具可能把失败包装成正常文本返回（如车辆宽表统一以“查询失败：”开头），
 * 此时框架状态仍是 SUCCESS，需要按结果文本识别为失败。
 */
function toolResultFailed(event) {
    if (event.toolState === 'ERROR' || event.toolState === 'DENIED') return true;
    const text = toolResultText(event.toolResult);
    if (!text) return false;
    if (TOOL_FAILURE_PREFIXES.some(prefix => text.startsWith(prefix))
        || text.includes('Token 未配置或已过期')) {
        return true;
    }
    if (text.startsWith('{')) {
        try {
            const node = JSON.parse(text);
            if (node && typeof node.code === 'number' && node.code !== 0 && node.code !== 200) return true;
            if (node && node.success === false) return true;
        } catch (error) {
            // 非 JSON 结果，按普通文本处理
        }
    }
    return false;
}

function toolResultText(value) {
    if (typeof value !== 'string') return value == null ? '' : String(value);
    const text = value.trim();
    // 结果可能是被 JSON 序列化的字符串（首尾带引号），先还原为原始文本
    if (text.startsWith('"')) {
        try {
            const parsed = JSON.parse(text);
            if (typeof parsed === 'string') return parsed.trim();
        } catch (error) {
            // 保留原文
        }
    }
    return text;
}

function fillToolResult(card, event) {
    card.querySelector('.tool-result').textContent = `结果\n${toolResultText(event.toolResult)}`;
    const failed = toolResultFailed(event);
    card.classList.toggle('failed', failed);
    const state = card.querySelector('.tool-state');
    if (!state) return;
    state.textContent = failed && event.toolState !== 'DENIED' ? '失败' : toolStateText(event);
    state.classList.toggle('error', failed);
}

function attachToolResult(event, anchor) {
    const selector = event.toolId
        ? `.message.tool[data-tool-id="${CSS.escape(event.toolId)}"]`
        : null;
    const card = selector ? $('messages').querySelector(selector) : null;
    if (card) {
        fillToolResult(card, event);
        return;
    }
    // 没找到对应的调用卡片时补一张，保证结果不丢
    const fallback = toolCard({ toolName: event.toolName, toolId: event.toolId, toolInput: {} }, anchor);
    fillToolResult(fallback, event);
}

function confirmCard(pending) {
    // 同一时间只保留一张确认卡片
    $('messages').querySelectorAll('.message.confirm').forEach(card => card.remove());
    const card = document.createElement('div');
    card.className = 'message confirm';
    const title = document.createElement('div');
    title.className = 'confirm-title';
    title.textContent = '⚠ 危险工具需要确认';
    const hint = document.createElement('div');
    hint.className = 'confirm-hint';
    hint.textContent = '以下工具被标记为危险，是否继续执行？';
    const list = document.createElement('ul');
    list.className = 'confirm-tools';
    for (const call of pending) {
        const item = document.createElement('li');
        const name = document.createElement('b');
        name.textContent = call.toolName ?? '未知工具';
        const args = document.createElement('code');
        args.textContent = JSON.stringify(call.toolInput ?? {}, null, 2);
        item.append(name, args);
        list.appendChild(item);
        // 把对应工具卡片标记为待确认
        const toolCardEl = $('messages').querySelector(
            `.message.tool[data-tool-id="${CSS.escape(call.toolId ?? '')}"]`);
        if (toolCardEl) {
            toolCardEl.classList.add('dangerous');
            const stateEl = toolCardEl.querySelector('.tool-state');
            if (stateEl) stateEl.textContent = '待确认';
        }
    }
    const actions = document.createElement('div');
    actions.className = 'confirm-actions';
    const approve = document.createElement('button');
    approve.type = 'button';
    approve.className = 'btn-approve';
    approve.textContent = '同意执行';
    const reject = document.createElement('button');
    reject.type = 'button';
    reject.className = 'btn-reject';
    reject.textContent = '拒绝并终止';
    approve.onclick = () => resolveConfirm(card, true, pending);
    reject.onclick = () => resolveConfirm(card, false, pending);
    actions.append(approve, reject);
    card.append(title, hint, list, actions);
    $('messages').appendChild(card);
    $('messages').scrollTop = $('messages').scrollHeight;
}

async function resolveConfirm(card, approved, pending) {
    if (streaming) return;
    card.querySelectorAll('button').forEach(button => button.disabled = true);
    card.classList.add(approved ? 'approved' : 'rejected');
    if (!approved) {
        // 拒绝后将被拦截的工具卡片标记为已拒绝
        for (const call of pending) {
            const toolCardEl = $('messages').querySelector(
                `.message.tool[data-tool-id="${CSS.escape(call.toolId ?? '')}"]`);
            if (toolCardEl) {
                fillToolResult(toolCardEl, { toolState: 'DENIED', toolResult: '用户拒绝执行该危险工具' });
            }
        }
    }
    card.querySelectorAll('.confirm-actions button').forEach(button => {
        if (approved ? button.classList.contains('btn-reject') : button.classList.contains('btn-approve')) {
            button.hidden = true;
        }
    });

    const target = message('助手', 'assistant');
    markMessageStart(target);
    target.innerHTML = '<span class="cursor"></span>';
    const state = { done: false };

    streaming = true;
    interruptRequested = false;
    $('send').hidden = true;
    $('send').disabled = true;
    $('stop').hidden = false;
    $('stop').disabled = false;
    setStatus(approved ? '继续执行…' : '正在终止…');

    try {
        const response = await fetch('/api/chat/confirm', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                userId,
                sessionId,
                approved,
                toolCallIds: pending.map(call => call.toolId)
            })
        });
        await consumeStream(response, target, state);
        applyAnswerGuard(target);
        if (!approved) {
            mdAppend(target, `${target.textContent ? '\n' : ''}[本次对话已终止]`);
        }
        await refreshSessions();
        if (state.awaitingConfirm) {
            setStatus('等待危险工具确认…');
        } else if (!state.failed) {
            setStatus(approved ? '完成' : '已拒绝，对话终止');
        }
    } catch (error) {
        target.querySelector('.cursor')?.remove();
        if (!target.textContent.trim()) mdSet(target, '请求失败');
        setStatus(`失败：${error.message}`, true);
    } finally {
        streaming = false;
        markMessageEnd(target);
        $('send').hidden = false;
        $('send').disabled = false;
        $('stop').hidden = true;
        $('stop').disabled = false;
        if (pendingNotifySessionId && !state.awaitingConfirm) {
            const notified = pendingNotifySessionId;
            pendingNotifySessionId = null;
            openConversation(notified);
        }
    }
}

function handleEvent(event, target, state) {
    const stick = atBottom($('messages'));
    if (event.type === 'TEXT') {
        if (event.incremental) {
            mdAppend(target, event.content ?? '');
        } else {
            // 中断时保留已流式输出的内容，不用最终文本覆盖
            const content = sanitizeTimelineAnswer(event.content ?? '',
                ANALYSIS_REQUEST_RE.test(lastUserQuestion),
                TIMELINE_ONLY_QUESTION_RE.test(lastUserQuestion));
            if (!interruptRequested) {
                if (content.trim()) mdSet(target, content);
            } else if (!target.textContent.trim() && content.trim()) {
                mdSet(target, content);
            }
            state.done = true;
        }
        trace('TEXT', `${event.incremental ? 'delta' : 'final'} ${JSON.stringify(event.content ?? '')}`, event, event.source);
    } else if (event.type === 'TOOL_USE') {
        toolCount++;
        $('tools').textContent = String(toolCount);
        toolCard(event, target.closest('.message'));
        trace('TOOL_USE', `工具 ${event.toolName ?? ''} (${event.toolId ?? '-'})`, event, event.source);
    } else if (event.type === 'TOOL_RESULT') {
        attachToolResult(event, target.closest('.message'));
        trace('TOOL_RESULT', `工具 ${event.toolName ?? ''} ${toolStateText(event)}`, event, event.source);
    } else if (event.type === 'TOOL_CONFIRM') {
        // 危险工具被拦截，弹出确认卡片
        state.awaitingConfirm = true;
        const pending = event.pendingToolCalls ?? [];
        confirmCard(pending);
        trace('TOOL_CONFIRM', `待确认 ${pending.map(call => call.toolName).join(', ')}`, event, event.source);
    } else if (event.type === 'ERROR') {
        // 出错时保留已输出的文本，在末尾追加错误提示
        mdAppend(target, `${target.textContent ? '\n' : ''}[出错] ${event.error ?? '未知错误'}`);
        state.done = true;
        state.failed = true;
        setStatus('出错', true);
        trace('ERROR', event.error ?? '未知错误', event, event.source);
    } else if (event.type === 'COMPLETE') {
        trace('COMPLETE', '流结束', event, event.source);
    } else {
        trace(event.type ?? 'UNKNOWN', JSON.stringify(event).slice(0, 120), event, event.source);
    }
    if (stick) $('messages').scrollTop = $('messages').scrollHeight;
}

async function consumeStream(response, target, state) {
    if (!response.ok || !response.body) {
        throw new Error(`HTTP ${response.status}`);
    }
    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    for (;;) {
        const { value, done } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        const frames = buffer.split(/\r?\n\r?\n/);
        buffer = frames.pop() ?? '';
        for (const frame of frames) {
            const data = frame
                .split(/\r?\n/)
                .filter(line => line.startsWith('data:'))
                .map(line => line.slice(5).trimStart())
                .join('\n');
            if (!data) continue;
            let event;
            try {
                event = JSON.parse(data);
            } catch {
                continue;
            }
            handleEvent(event, target, state);
        }
    }
    target.querySelector('.cursor')?.remove();
}

async function send(text) {
    lastUserQuestion = text;
    const userBubble = message('你', 'user');
    userBubble.textContent = text;
    markMessageStart(userBubble);
    const target = message('助手', 'assistant');
    markMessageStart(target);
    target.innerHTML = '<span class="cursor"></span>';
    const state = { done: false };

    streaming = true;
    interruptRequested = false;
    // 发送与停止互斥显示：生成中只显示停止
    $('send').hidden = true;
    $('send').disabled = true;
    $('stop').hidden = false;
    $('stop').disabled = false;
    setStatus('生成中…');

    try {
        const response = await fetch('/api/chat', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ message: text, userId,sessionId, modelType: $('model-select').value })
        });
        await consumeStream(response, target, state);
        applyAnswerGuard(target);
        // 等待确认时移除空的助手气泡，保留确认卡片
        if (state.awaitingConfirm && !target.textContent.trim()) {
            target.closest('.message')?.remove();
        }
        if (interruptRequested) {
            target.closest('.message')?.classList.add('interrupted');
            mdAppend(target, `${target.textContent ? '\n' : ''}[已中断]`);
            trace('INTERRUPT', '用户中断运行', {userId, sessionId }, "InterruptRequested");
        }
        // 回答中的“问题？→ 说明”渲染为可点击选项，点击后继续当前对话
        if (!state.awaitingConfirm && !state.failed) {
            mdRenderFollowUps(target, question => {
                if (!streaming) send(question);
            });
        }
        // 本轮已写入服务端会话，刷新左侧列表
        await refreshSessions();
        if (interruptRequested) {
            setStatus('已中断');
        } else if (state.awaitingConfirm) {
            setStatus('等待危险工具确认…');
        } else if (!state.failed) {
            setStatus(state.done ? '完成' : '就绪');
        }
    } catch (error) {
        target.querySelector('.cursor')?.remove();
        if (!target.textContent.trim()) mdSet(target, '请求失败');
        setStatus(`失败：${error.message}`, true);
    } finally {
        streaming = false;
        markMessageEnd(target);
        $('send').hidden = false;
        $('send').disabled = false;
        $('stop').hidden = true;
        $('stop').disabled = false;
        if (pendingNotifySessionId && !state.awaitingConfirm) {
            const notified = pendingNotifySessionId;
            pendingNotifySessionId = null;
            openConversation(notified);
        }
    }
}

$('stop').onclick = async () => {
    if (!streaming) return;
    interruptRequested = true;
    $('stop').disabled = true;
    setStatus('正在中断…');
    try {
        const response = await fetch(
            `/api/chat/interrupt?userId=${encodeURIComponent(userId)}&sessionId=${encodeURIComponent(sessionId)}`,
            { method: 'POST' });
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
    } catch (error) {
        console.error('中断失败', error);
        setStatus(`中断失败：${error.message}`, true);
    }
};

$('compose').onsubmit = event => {
    event.preventDefault();
    if (streaming) return;
    const text = $('prompt').value.trim();
    if (!text) return;
    $('prompt').value = '';
    send(text);
};

$('prompt').onkeydown = event => {
    if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
        event.preventDefault();
        $('compose').requestSubmit();
    }
};

/* ==================== 模式切换 ==================== */

const MODE_KEY = 'chat-api.mode';

function switchMode(mode) {
    const target = mode === 'kb' ? 'kb' : 'chat';
    for (const tab of document.querySelectorAll('.mode-tab')) {
        const active = tab.dataset.mode === target;
        tab.classList.toggle('active', active);
        tab.setAttribute('aria-selected', String(active));
    }
    $('panel-chat').hidden = target !== 'chat';
    $('panel-kb').hidden = target !== 'kb';
    localStorage.setItem(MODE_KEY, target);
}

for (const tab of document.querySelectorAll('.mode-tab')) {
    tab.onclick = () => switchMode(tab.dataset.mode);
}

switchMode(localStorage.getItem(MODE_KEY) || 'chat');

/* ==================== 知识库模式（远程 Agent 纯透传） ==================== */

const KB_CONVERSATION_KEY = 'chat-api.kb.conversation';
const KB_SPACE_KEY = 'chat-api.kb.space';

let kbConversationId = sessionStorage.getItem(KB_CONVERSATION_KEY);
if (!kbConversationId) {
    kbConversationId = `kb-${crypto.randomUUID()}`;
    sessionStorage.setItem(KB_CONVERSATION_KEY, kbConversationId);
}
let kbStreaming = false;
let kbAbort;
let kbImageBase = '';

function setKbSession() {
    $('kb-session').textContent = kbConversationId.slice(0, 18);
    $('kb-desc').textContent = `conversationId ${kbConversationId} · 远程知识库 Agent 直连`;
}

function setKbStatus(text, error = false) {
    $('kb-status').textContent = text;
    $('kb-status').classList.toggle('error', error);
}

function setKbStreaming(value) {
    kbStreaming = value;
    $('kb-send').hidden = value;
    $('kb-send').disabled = value;
    $('kb-stop').hidden = !value;
    $('kb-stop').disabled = !value;
}

function kbEmptyState() {
    const el = document.createElement('div');
    el.className = 'message empty';
    el.textContent = '发送一条问题，远程知识库 Agent 的答案会实时流式显示在这里。';
    return el;
}

function kbMessage(role, kind) {
    $('kb-messages').querySelector('.message.empty')?.remove();
    const el = document.createElement('div');
    el.className = `message ${kind}`;
    const label = document.createElement('div');
    label.className = 'role';
    label.textContent = role;
    const text = document.createElement('div');
    text.className = 'text';
    el.append(label, text);
    $('kb-messages').appendChild(el);
    $('kb-messages').scrollTop = $('kb-messages').scrollHeight;
    return text;
}

function kbAppend(target, chunk) {
    if (!chunk) return;
    // 收到实际内容后才结束加载态，避免远程返回前加载图标提前消失
    target.querySelector('.cursor')?.remove();
    const box = $('kb-messages');
    const stick = atBottom(box);
    mdAppend(target, chunk);
    if (stick) box.scrollTop = box.scrollHeight;
}

/* 远程调用失败：把失败信息写入助手气泡，并切换为红色主题。 */
function kbFail(target, state, message) {
    if (state.failed) return;
    state.failed = true;
    target.querySelector('.cursor')?.remove();
    const text = String(message ?? '').trim() || '远程知识库调用失败';
    const note = document.createElement('div');
    note.className = 'kb-error-note';
    note.textContent = `[出错] ${text}`;
    target.appendChild(note);
    state.message.classList.add('error');
    const box = $('kb-messages');
    box.scrollTop = box.scrollHeight;
}

function kbParseJson(raw) {
    try {
        return JSON.parse(raw);
    } catch {
        return undefined;
    }
}

function kbText(payload, raw) {
    if (payload == null) return raw;
    if (typeof payload === 'string') return payload;
    for (const key of ['delta', 'text', 'content', 'answer']) {
        if (typeof payload[key] === 'string') return payload[key];
    }
    return '';
}

function kbPickSources(payload, raw) {
    if (Array.isArray(payload)) return payload;
    if (Array.isArray(payload?.sources)) return payload.sources;
    const parsed = kbParseJson(raw);
    if (Array.isArray(parsed)) return parsed;
    if (Array.isArray(parsed?.sources)) return parsed.sources;
    return undefined;
}

function kbResolveUrl(value) {
    const url = String(value ?? '').trim();
    if (!url) return '';
    if (/^(?:[a-z][a-z0-9+.-]*:)?\/\//i.test(url) || /^(?:data|blob):/i.test(url)) return url;
    if (!kbImageBase) return url;
    return `${kbImageBase}${url.startsWith('/') ? '' : '/'}${url}`;
}

/* 来源文档链接：不同上游字段命名不同，按常见候选依次尝试。 */
function kbSourceLink(source) {
    for (const key of ['docUrl', 'documentUrl', 'fileUrl', 'downloadUrl', 'url', 'link', 'href']) {
        const value = source?.[key];
        if (typeof value === 'string' && value.trim()) return kbResolveUrl(value);
    }
    return '';
}

/* 来源图片：兼容单图字段与图片数组两种形态。 */
function kbSourceImages(source) {
    const images = [];
    if (typeof source?.imgUrl === 'string') images.push(source.imgUrl);
    if (typeof source?.imageUrl === 'string') images.push(source.imageUrl);
    if (Array.isArray(source?.images)) {
        for (const image of source.images) {
            if (typeof image === 'string') images.push(image);
            else if (image?.url || image?.imgUrl) images.push(image.url || image.imgUrl);
        }
    }
    return [...new Set(images.map(kbResolveUrl).filter(Boolean))];
}

/* 取文档名：兼容 source/fileName 等字段，source 可能带路径。 */
function kbDocName(source) {
    for (const key of ['fileName', 'file', 'name', 'title', 'docName', 'documentName', 'source']) {
        const value = source?.[key];
        if (typeof value === 'string' && value.trim()) {
            const clean = value.trim().split(/[\\/]/).pop();
            return clean || value.trim();
        }
    }
    return '未命名来源';
}

/* 同一文档的多个片段按 docId（其次链接、文件名）归并为一篇文档。 */
function kbGroupSources(sources) {
    const groups = new Map();
    for (const source of sources) {
        if (!source || typeof source !== 'object') continue;
        const link = kbSourceLink(source);
        const name = kbDocName(source);
        // 同一文档的文字片段与图片片段 docId 不同，优先按文档名归并
        const key = name !== '未命名来源'
            ? `name:${name}`
            : (source.docId ? `id:${source.docId}` : (link ? `url:${link}` : 'unknown'));
        let doc = groups.get(key);
        if (!doc) {
            doc = { name, link, pages: new Set(), score: 0, images: [] };
            groups.set(key, doc);
        }
        if (!doc.link && link) doc.link = link;
        if (doc.name === '未命名来源' && name !== '未命名来源') doc.name = name;
        const page = source.pageNum ?? source.page;
        if (page != null && String(page).trim()) doc.pages.add(String(page).trim());
        const score = Number(source.score);
        if (Number.isFinite(score)) doc.score = Math.max(doc.score, score);
        for (const image of kbSourceImages(source)) {
            if (!doc.images.includes(image)) doc.images.push(image);
        }
    }
    return [...groups.values()];
}

/**
 * 图片加载后把链接盒固定为图片实际显示尺寸，
 * 避免竖图被 max-height 压缩后链接点击区域仍比图片宽。
 */
function fitImageLink(anchor, img) {
    const fit = () => {
        if (!img.naturalWidth || !img.clientWidth) return;
        anchor.style.width = `${img.clientWidth}px`;
        anchor.style.height = `${img.clientHeight}px`;
    };
    img.addEventListener('load', fit);
    if (img.complete) fit();
}

function kbSourceItem(doc) {
    const item = document.createElement('div');
    item.className = 'kb-reply-source';

    const title = document.createElement(doc.link ? 'a' : 'div');
    title.className = 'kb-source-title';
    title.textContent = doc.name;
    if (doc.link) {
        title.href = doc.link;
        title.target = '_blank';
        title.rel = 'noopener';
        title.title = '在新窗口打开文档';
    }
    item.appendChild(title);

    const meta = document.createElement('div');
    meta.className = 'kb-source-meta';
    const parts = [];
    if (doc.pages?.size) {
        const pages = [...doc.pages].sort((a, b) => {
            const na = Number(a);
            const nb = Number(b);
            if (Number.isFinite(na) && Number.isFinite(nb)) return na - nb;
            return String(a).localeCompare(String(b));
        });
        parts.push(`第 ${pages.join('、')} 页`);
    }
    if (doc.score) parts.push(`相似度 ${doc.score.toFixed(3)}`);
    if (parts.length) {
        meta.textContent = parts.join(' · ');
        item.appendChild(meta);
    }

    if (doc.images?.length) {
        const gallery = document.createElement('div');
        gallery.className = 'kb-source-images';
        for (const url of doc.images) {
            const anchor = document.createElement('a');
            anchor.href = url;
            anchor.target = '_blank';
            anchor.rel = 'noopener';
            anchor.title = '在新窗口查看原图';
            const img = document.createElement('img');
            img.className = 'kb-source-image';
            img.src = url;
            img.alt = doc.name;
            img.loading = 'lazy';
            // 图片加载失败时直接隐藏，避免出现裂图
            img.onerror = () => {
                anchor.remove();
                if (!gallery.childElementCount) gallery.remove();
            };
            anchor.appendChild(img);
            gallery.appendChild(anchor);
            fitImageLink(anchor, img);
        }
        item.appendChild(gallery);
    }
    return item;
}

/* 新版返回：docUrls/imageUrls 已是可直接访问的绝对地址，不再拼 kb.base-url。 */
function kbPickDocs(payload) {
    const list = payload?.docUrls;
    if (!Array.isArray(list)) return null;
    const docs = [];
    const seen = new Set();
    for (const item of list) {
        const link = typeof item?.docUrl === 'string' ? item.docUrl.trim() : '';
        if (!link || seen.has(link)) continue;
        seen.add(link);
        const name = typeof item?.docName === 'string' && item.docName.trim()
            ? item.docName.trim()
            : (link.split('/').pop() || link);
        docs.push({ name, link });
    }
    return docs;
}

function kbPickImages(payload) {
    const list = payload?.imageUrls;
    if (!Array.isArray(list)) return null;
    const images = [];
    const seen = new Set();
    for (const item of list) {
        const url = typeof item?.imageUrl === 'string' ? item.imageUrl.trim() : '';
        if (!url || seen.has(url)) continue;
        seen.add(url);
        const name = typeof item?.imageName === 'string' ? item.imageName.trim() : '';
        images.push({ url, name });
    }
    return images;
}

/* 把来源文档链接与图片渲染到该轮回答气泡下方；无来源时不显示任何内容。 */
function kbRenderSources(sources, docUrls, imageUrls, messageEl) {
    if (!messageEl) return;
    const list = $('kb-messages');
    const stick = atBottom(list);

    let box = messageEl.querySelector('.kb-reply-sources');
    const docs = docUrls && docUrls.length ? docUrls : kbGroupSources(sources || []);
    const images = imageUrls || [];
    if (!docs.length && !images.length) {
        box?.remove();
        return;
    }
    if (!box) {
        box = document.createElement('div');
        box.className = 'kb-reply-sources';
        messageEl.appendChild(box);
    }
    box.replaceChildren();

    if (docs.length) {
        const label = document.createElement('div');
        label.className = 'kb-reply-label';
        label.textContent = `引用来源（${docs.length} 篇文档）`;
        box.appendChild(label);
        for (const doc of docs) box.appendChild(kbSourceItem(doc));
    }

    if (images.length) {
        const label = document.createElement('div');
        label.className = 'kb-reply-label';
        label.textContent = `相关图片（${images.length}）`;
        box.appendChild(label);
        const gallery = document.createElement('div');
        gallery.className = 'kb-source-images';
        for (const image of images) {
            const anchor = document.createElement('a');
            anchor.href = image.url;
            anchor.target = '_blank';
            anchor.rel = 'noopener';
            anchor.title = image.name || '在新窗口查看原图';
            const img = document.createElement('img');
            img.className = 'kb-source-image';
            img.src = image.url;
            img.alt = image.name || '来源图片';
            img.loading = 'lazy';
            // 图片加载失败时直接隐藏，避免出现裂图
            img.onerror = () => {
                anchor.remove();
                if (!gallery.childElementCount) gallery.remove();
            };
            anchor.appendChild(img);
            gallery.appendChild(anchor);
            fitImageLink(anchor, img);
        }
        box.appendChild(gallery);
    }

    if (stick) list.scrollTop = list.scrollHeight;
}

function kbHandleFrame(frame, target, state) {
    let eventName = 'message';
    const dataLines = [];
    for (const line of frame.split(/\r?\n/)) {
        if (line.startsWith(':')) continue;
        if (line.startsWith('event:')) eventName = line.slice(6).trim();
        else if (line.startsWith('data:')) dataLines.push(line.slice(5).replace(/^ /, ''));
    }
    if (!dataLines.length) return;

    const raw = dataLines.join('\n');
    const payload = kbParseJson(raw);
    if (eventName === 'message' && typeof payload?.type === 'string') eventName = payload.type;

    // 控制台打印远程 Agent 的每个流式事件，便于联调排查
    console.debug(`[KB] ← ${eventName}`, payload ?? raw);

    // 新版来源格式：docUrls/imageUrls（绝对地址，原样使用）
    const docs = kbPickDocs(payload);
    if (docs) state.docUrls = docs;
    const images = kbPickImages(payload);
    if (images) state.imageUrls = images;

    if (eventName === 'meta') {
        // 先缓存来源，等本轮流式输出结束后再展示
        state.sources = kbPickSources(payload, raw) ?? state.sources;
        return;
    }
    if (eventName === 'delta') {
        kbAppend(target, kbText(payload, raw));
        state.receivedDelta = true;
        return;
    }
    if (eventName === 'done') {
        state.done = true;
        // 上游若没有增量、只在 done 里给完整答案，则兜底展示
        if (!state.receivedDelta) kbAppend(target, kbText(payload, raw));
        // 有些上游把来源放在 done 事件里
        state.sources = kbPickSources(payload, raw) ?? state.sources;
        kbRenderSources(state.sources, state.docUrls, state.imageUrls, state.message);
        state.sourcesRendered = true;
        return;
    }
    if (eventName === 'error') {
        kbFail(target, state, kbText(payload, raw) || raw);
        return;
    }
    // 上游未给事件名时的兼容处理
    if (eventName === 'message') {
        if (Array.isArray(payload?.sources)) {
            state.sources = payload.sources;
            return;
        }
        const text = kbText(payload, raw);
        if (text) {
            kbAppend(target, text);
            state.receivedDelta = true;
        }
    }
}

async function kbConsume(response, target, state) {
    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    for (;;) {
        const { value, done } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        const frames = buffer.split(/\r?\n\r?\n/);
        buffer = frames.pop() ?? '';
        for (const frame of frames) kbHandleFrame(frame, target, state);
    }
    if (buffer.trim()) kbHandleFrame(buffer, target, state);
}

async function kbSend(text) {
    kbMessage('你', 'user').textContent = text;
    const target = kbMessage('助手', 'assistant');
    target.innerHTML = '<span class="cursor"></span>';
    const state = {
        done: false,
        receivedDelta: false,
        failed: false,
        sources: undefined,
        docUrls: undefined,
        imageUrls: undefined,
        sourcesRendered: false,
        message: target.closest('.message')
    };

    $('notice-kb').textContent = '';
    setKbStreaming(true);
    setKbStatus('连接中…');
    kbAbort = new AbortController();

    const spaceText = $('kb-space').value.trim();
    const payload = { prompt: text, conversationId: kbConversationId };
    if (spaceText && Number.isFinite(Number(spaceText))) payload.spaceId = Number(spaceText);

    try {
        const response = await fetch('/api/kb/chat/stream', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload),
            signal: kbAbort.signal
        });
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        setKbStatus('生成中…');
        await kbConsume(response, target, state);
        if (state.failed) {
            setKbStatus('远程返回错误', true);
        } else {
            // 上游没有 done 事件时，流结束后补渲染一次来源
            if (!state.sourcesRendered) {
                kbRenderSources(state.sources, state.docUrls, state.imageUrls, state.message);
            }
            // 回答中的“问题？→ 说明”渲染为可点击选项，点击后继续当前对话
            mdRenderFollowUps(target, question => {
                if (!kbStreaming) kbSend(question);
            });
            setKbStatus(state.done ? '完成' : '已结束');
        }
    } catch (error) {
        target.querySelector('.cursor')?.remove();
        if (error.name === 'AbortError') {
            mdAppend(target, `${target.textContent ? '\n' : ''}[已停止]`);
            setKbStatus('已停止');
        } else {
            kbFail(target, state, `知识库请求失败：${error.message}`);
            setKbStatus('失败', true);
        }
    } finally {
        // 流结束（正常、失败或停止）后才移除加载图标
        target.querySelector('.cursor')?.remove();
        kbAbort = undefined;
        setKbStreaming(false);
    }
}

$('kb-new').onclick = () => {
    if (kbStreaming) return;
    kbConversationId = `kb-${crypto.randomUUID()}`;
    sessionStorage.setItem(KB_CONVERSATION_KEY, kbConversationId);
    setKbSession();
    $('kb-messages').replaceChildren(kbEmptyState());
    $('notice-kb').textContent = '';
    setKbStatus('就绪');
};

$('kb-stop').onclick = () => {
    if (!kbAbort) return;
    $('kb-stop').disabled = true;
    setKbStatus('正在停止…');
    kbAbort.abort();
};

$('kb-space').value = localStorage.getItem(KB_SPACE_KEY) || '';
$('kb-space').onchange = () => {
    const value = $('kb-space').value.trim();
    if (value) localStorage.setItem(KB_SPACE_KEY, value);
    else localStorage.removeItem(KB_SPACE_KEY);
};

$('kb-compose').onsubmit = event => {
    event.preventDefault();
    if (kbStreaming) return;
    const text = $('kb-prompt').value.trim();
    if (!text) return;
    $('kb-prompt').value = '';
    kbSend(text);
};

$('kb-prompt').onkeydown = event => {
    if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
        event.preventDefault();
        $('kb-compose').requestSubmit();
    }
};

for (const button of document.querySelectorAll('[data-kb-prompt]')) {
    button.onclick = () => {
        if (kbStreaming) return;
        $('kb-prompt').value = button.dataset.kbPrompt;
        $('kb-compose').requestSubmit();
    };
}

$('kb-messages').appendChild(kbEmptyState());
setKbSession();
setKbStatus('就绪');

fetch('/api/kb/config')
    .then(response => response.ok ? response.json() : null)
    .then(config => {
        if (config?.imageBaseUrl) kbImageBase = config.imageBaseUrl.replace(/\/$/, '');
    })
    .catch(() => { /* 来源图片仅用于展示，失败不影响问答 */ });
