import { html, render, useState, useEffect, useMemo, useRef, useCallback } from './vendor/preact-htm.js';

const OVERVIEW_URL = '/scheduledTaskConfiguration/taskOverview';
const OVERVIEW_SSE_URL = '/scheduledTaskConfiguration/observeTaskOverview';
const CONFIG_URL = '/scheduledTaskConfiguration/configuration';
const AUTH_COOKIE = 'synara-auth';
const REFRESH_COOKIE = 'synara-refresh';

const TRIGGER_TYPES = {
    cron: 'dev.dertyp.data.TriggerDefinition.Cron',
    interval: 'dev.dertyp.data.TriggerDefinition.Interval',
    after: 'dev.dertyp.data.TriggerDefinition.AfterTask',
    manual: 'dev.dertyp.data.TriggerDefinition.Manual',
};

const KIND_BY_WIRE = {
    CRON: 'cron',
    INTERVAL: 'interval',
    AFTER_TASK: 'after',
    MANUAL: 'manual',
    ONE_OFF: 'oneoff',
    EVENT: 'event',
};
const KIND_ORDER = ['cron', 'interval', 'after', 'manual', 'oneoff', 'event'];
const KL = { cron: 'Cron', interval: 'Interval', after: 'After task', manual: 'Manual', oneoff: 'One-off', event: 'Event' };
const KC = { cron: '#7fb2ff', interval: '#b39dfa', after: '#5fd0c4', manual: '#c9d1db', oneoff: '#f0b45e', event: '#f08fc0' };
const KI = {
    cron: () => html`<circle cx="12" cy="12" r="8" /><path d="M12 8v4l3 2" />`,
    interval: () => html`<path d="M4 12a8 8 0 0 1 14-5M20 12a8 8 0 0 1-14 5" /><path d="M18 3v4h-4M6 21v-4h4" />`,
    after: () => html`<path d="M5 5v8a3 3 0 0 0 3 3h11" /><path d="M15 12l4 4-4 4" />`,
    manual: () => html`<path d="M8 5v14l11-7z" />`,
    oneoff: () => html`<circle cx="12" cy="12" r="3" />`,
    event: () => html`<path d="M13 3L5 14h6l-1 7 8-11h-6z" />`,
};
const SL = {
    running: ['Running', '#7fb2ff'],
    ok: ['Succeeded', '#4cc79a'],
    failed: ['Failed', '#f0806f'],
    never: ['Never run', '#9aa4b1'],
    disabled: ['Disabled', '#6b7684'],
};
const STATUS_ORDER = { running: 0, failed: 1, ok: 2, never: 3, disabled: 4 };
const HL = {
    fail: ['Failing', '#f0806f'],
    warn: ['Warning', '#f0b45e'],
    ok: ['Healthy', '#4cc79a'],
    none: ['Not checked', '#4a5562'],
    off: ['Disabled', '#6b7684'],
};
const HEALTH_ORDER = { fail: 0, warn: 1, ok: 2, none: 3, off: 4 };
const HC = { SUCCESS: '#3fa57f', FAILURE: '#e0685a', RUNNING: '#5b9cff' };
const HOOKS = {
    'hook:LibraryIndexed': { name: 'Library indexed', human: 'Hook · after every library index' },
};
const STATUS_FILTERS = [['all', 'All'], ['running', 'Running'], ['warn', 'Needs attention'], ['disabled', 'Disabled']];
const GROUPS = [['none', 'None'], ['kind', 'Trigger type'], ['when', 'Time of day']];
const DEFAULT_VIEW = { view: 'list', q: '', kind: 'all', st: 'all', sort: 'next', dir: 'asc', group: 'none', sel: '' };
const ALLOWED = {
    view: ['list', 'tree'],
    kind: ['all', ...KIND_ORDER],
    st: STATUS_FILTERS.map(s => s[0]),
    sort: ['name', 'kind', 'next', 'last', 'health'],
    dir: ['asc', 'desc'],
    group: GROUPS.map(g => g[0]),
};
const MINUTE = 60000;
const HOUR = 60 * MINUTE;
const DAY = 24 * HOUR;
const WEEKDAYS = ['Sunday', 'Monday', 'Tuesday', 'Wednesday', 'Thursday', 'Friday', 'Saturday'];

function getCookie(name) {
    const parts = `; ${document.cookie}`.split(`; ${name}=`);
    return parts.length === 2 ? parts.pop().split(';').shift() : null;
}

function storeTokens(data) {
    const secure = location.protocol === 'https:' ? '; Secure' : '';
    const expires = new Date(data.expiresAt).toUTCString();
    document.cookie = `${AUTH_COOKIE}=${data.token}; path=/; expires=${expires}; SameSite=Strict${secure}`;
    document.cookie = `${REFRESH_COOKIE}=${data.refreshToken}; path=/; max-age=2592000; SameSite=Strict${secure}`;
}

function clearTokens() {
    document.cookie = `${AUTH_COOKIE}=; path=/; expires=Thu, 01 Jan 1970 00:00:00 GMT`;
    document.cookie = `${REFRESH_COOKIE}=; path=/; expires=Thu, 01 Jan 1970 00:00:00 GMT`;
}

async function tryTokenRefresh() {
    const refreshToken = getCookie(REFRESH_COOKIE);
    if (!refreshToken) return false;
    try {
        const res = await fetch('/refresh-token', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ refreshToken }),
        });
        if (!res.ok) return false;
        storeTokens(await res.json());
        return true;
    } catch (e) {
        return false;
    }
}

async function apiFetch(url, options = {}) {
    let res = await fetch(url, { credentials: 'same-origin', ...options });
    if (res.status === 401 && await tryTokenRefresh()) {
        res = await fetch(url, { credentials: 'same-origin', ...options });
    }
    return res;
}

async function errorText(res) {
    const text = (await res.text().catch(() => '')).trim();
    if (text.startsWith('"')) {
        try {
            return JSON.parse(text);
        } catch (e) {
            return text;
        }
    }
    return text || `${res.status} ${res.statusText}`;
}

class HttpError extends Error {
    constructor(status, message) {
        super(message);
        this.status = status;
    }
}

async function apiJson(url, options) {
    const res = await apiFetch(url, options);
    if (!res.ok) throw new HttpError(res.status, await errorText(res));
    const text = await res.text();
    return text ? JSON.parse(text) : null;
}

const idOf = t => t.key ?? t.id;
const kindOf = t => KIND_BY_WIRE[t.kind] ?? 'manual';
const statusOf = t => {
    if (t.running) return 'running';
    if (!t.enabled) return 'disabled';
    if (!t.recentRuns.length) return 'never';
    return t.recentRuns[0].status === 'FAILURE' ? 'failed' : 'ok';
};
const healthOf = t => {
    if (!t.enabled) return 'off';
    switch (t.health?.status) {
        case 'ERROR': return 'fail';
        case 'WARNING': return 'warn';
        case 'OK': return 'ok';
        default: return 'none';
    }
};
const needsAttention = t => {
    const h = healthOf(t);
    return h === 'warn' || h === 'fail' || statusOf(t) === 'failed';
};
const matchKind = (t, k) => k === 'all' || kindOf(t) === k;
const matchStatus = (t, s) => {
    if (s === 'all') return true;
    if (s === 'warn') return needsAttention(t);
    return statusOf(t) === s;
};
const matchQuery = (t, q) => {
    if (!q) return true;
    const n = q.toLowerCase();
    return t.name.toLowerCase().includes(n) || String(idOf(t)).toLowerCase().includes(n);
};
const matches = (t, v) => matchKind(t, v.kind) && matchStatus(t, v.st) && matchQuery(t, v.q);

const pad = n => String(n).padStart(2, '0');
const sameDay = (a, b) => a.getFullYear() === b.getFullYear() && a.getMonth() === b.getMonth() && a.getDate() === b.getDate();
const timeFmt = new Intl.DateTimeFormat(undefined, { hour: '2-digit', minute: '2-digit' });
const weekdayFmt = new Intl.DateTimeFormat(undefined, { weekday: 'short' });
const dateFmt = new Intl.DateTimeFormat(undefined, { month: 'short', day: 'numeric' });
const fullFmt = new Intl.DateTimeFormat(undefined, { dateStyle: 'full', timeStyle: 'medium' });
const timeZone = Intl.DateTimeFormat().resolvedOptions().timeZone;

function clock(ts) {
    return timeFmt.format(new Date(ts));
}

function absFuture(ts, now) {
    const d = new Date(ts);
    const n = new Date(now);
    if (sameDay(d, n)) return clock(ts);
    if (ts - now < 6 * DAY) return `${weekdayFmt.format(d)} ${clock(ts)}`;
    return `${dateFmt.format(d)}, ${clock(ts)}`;
}

function absPast(ts, now) {
    const d = new Date(ts);
    const n = new Date(now);
    if (sameDay(d, n)) return `Today ${clock(ts)}`;
    if (sameDay(d, new Date(now - DAY))) return `Yesterday ${clock(ts)}`;
    return `${dateFmt.format(d)}, ${clock(ts)}`;
}

function span(ms) {
    const m = Math.round(ms / MINUTE);
    if (m < 60) return `${Math.max(m, 1)} min`;
    const h = Math.floor(m / 60);
    if (h < 48) return m % 60 ? `${h} h ${m % 60} min` : `${h} h`;
    const d = Math.floor(h / 24);
    return h % 24 ? `${d} d ${h % 24} h` : `${d} d`;
}

function relFuture(ts, now) {
    const diff = ts - now;
    if (diff < 30000) return 'Due now';
    return `in ${span(diff)}`;
}

function duration(ms) {
    if (ms == null || ms < 0) return '—';
    const s = Math.round(ms / 1000);
    if (s < 60) return `${s} s`;
    const m = Math.floor(s / 60);
    if (m < 60) return `${m} min ${pad(s % 60)} s`;
    return `${Math.floor(m / 60)} h ${pad(m % 60)} min`;
}

function intervalText(seconds) {
    if (seconds % 86400 === 0) return seconds === 86400 ? 'Every day' : `Every ${seconds / 86400} days`;
    if (seconds % 3600 === 0) return seconds === 3600 ? 'Every hour' : `Every ${seconds / 3600} hours`;
    if (seconds % 60 === 0) return seconds === 60 ? 'Every minute' : `Every ${seconds / 60} minutes`;
    return `Every ${seconds} seconds`;
}

function cronText(expr) {
    const parts = expr.trim().split(/\s+/);
    if (parts.length !== 5) return 'Cron schedule';
    const [m, h, dom, mon, dow] = parts;
    const num = v => /^\d+$/.test(v);
    const step = v => (v.match(/^\*\/(\d+)$/) || [])[1];
    if (dom === '*' && mon === '*' && dow === '*') {
        if (num(m) && num(h)) return `Daily at ${pad(h)}:${pad(m)}`;
        if (num(m) && h === '*') return `Hourly at :${pad(m)}`;
        if (step(m) && h === '*') return `Every ${step(m)} minutes`;
        if (m === '*' && h === '*') return 'Every minute';
        if (num(m) && step(h)) return m === '0' ? `Every ${step(h)} hours` : `Every ${step(h)} hours at :${pad(m)}`;
    }
    if (dom === '*' && mon === '*' && num(dow) && num(m) && num(h)) {
        return `${WEEKDAYS[Number(dow) % 7]}s at ${pad(h)}:${pad(m)}`;
    }
    return 'Cron schedule';
}

function triggerInfo(t, byId) {
    const kind = kindOf(t);
    const trig = t.trigger;
    switch (kind) {
        case 'cron':
            return trig?.expression ? { text: cronText(trig.expression), expr: trig.expression } : { text: 'Cron schedule', expr: '' };
        case 'interval':
            return trig?.intervalSeconds ? { text: intervalText(trig.intervalSeconds), expr: `${trig.intervalSeconds} s` } : { text: 'Repeats', expr: '' };
        case 'after': {
            const dep = t.dependsOn ?? trig?.dependencyKey;
            return { text: `After ${byId.get(dep)?.name ?? dep}`, expr: dep ?? '' };
        }
        case 'oneoff':
            if (t.dependsOn && HOOKS[t.dependsOn]) return { text: 'Once, after library index', expr: t.dependsOn };
            return { text: 'Once', expr: t.dependsOn ?? '' };
        case 'event':
            return { text: 'Waits for a signal', expr: t.dependsOn ?? '' };
        default:
            return { text: 'Only when started', expr: '' };
    }
}

function nextInfo(t, now, byId) {
    if (t.running) return { label: 'Running', sub: `since ${clock(t.running.startTime)}`, sort: -1, at: null };
    if (!t.enabled) return { label: 'Disabled', sub: '', sort: Number.MAX_SAFE_INTEGER - 1, at: null };
    if (t.nextRunAt != null) {
        return { label: relFuture(t.nextRunAt, now), sub: absFuture(t.nextRunAt, now), sort: t.nextRunAt, at: t.nextRunAt };
    }
    if (t.estimatedNextRunAt != null) {
        const at = t.estimatedNextRunAt;
        return { label: `≈ ${relFuture(at, now)}`, sub: `≈ ${absFuture(at, now)}`, sort: at, at, estimate: true };
    }
    const kind = kindOf(t);
    if (kind === 'after') {
        const dep = byId.get(t.dependsOn);
        return { label: `After ${dep?.name ?? t.dependsOn}`, sub: 'when its trigger finishes', sort: Number.MAX_SAFE_INTEGER - 3, at: null };
    }
    if (kind === 'event') return { label: 'On signal', sub: '', sort: Number.MAX_SAFE_INTEGER - 2, at: null };
    if (kind === 'manual') return { label: 'Manual', sub: 'only when started', sort: Number.MAX_SAFE_INTEGER - 2, at: null };
    return { label: '—', sub: '', sort: Number.MAX_SAFE_INTEGER - 2, at: null };
}

function lastRunInfo(t, now) {
    if (t.running) return `Started ${absPast(t.running.startTime, now)} · ${duration(now - t.running.startTime)} so far`;
    const last = t.recentRuns[0];
    if (!last) return 'Never run';
    return `${absPast(last.startTime, now)} · ${duration(last.endTime - last.startTime)}`;
}

const progressOf = log => Math.max(0, Math.min(100, Math.round(log?.progress ?? 0)));

function readHash() {
    const params = new URLSearchParams(location.hash.slice(1));
    const v = { ...DEFAULT_VIEW };
    for (const k of Object.keys(DEFAULT_VIEW)) {
        const value = params.get(k);
        if (value == null) continue;
        if (ALLOWED[k] && !ALLOWED[k].includes(value)) continue;
        v[k] = value;
    }
    return v;
}

function writeHash(v) {
    const params = new URLSearchParams();
    for (const [k, d] of Object.entries(DEFAULT_VIEW)) {
        if (v[k] !== d) params.set(k, v[k]);
    }
    const h = params.toString();
    history.replaceState(null, '', h ? `#${h}` : `${location.pathname}${location.search}`);
}

const Icon = ({ kind, size = 14, color }) => html`
    <svg width=${size} height=${size} viewBox="0 0 24 24" fill="none" stroke=${color ?? KC[kind]} stroke-width="2.2"
        stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${KI[kind]()}</svg>`;

const KindTag = ({ t }) => {
    const k = kindOf(t);
    return html`<span class="kind" style=${{ color: KC[k] }}><${Icon} kind=${k} />${KL[k]}</span>`;
};

const Pill = ({ color, children, style }) => html`
    <span class="pill" style=${{ color, background: `${color}1f`, border: `1px solid ${color}40`, ...style }}>${children}</span>`;

const StatusPill = ({ t }) => {
    const [label, color] = SL[statusOf(t)];
    return html`<${Pill} color=${color}>${label}<//>`;
};

const HealthTag = ({ t }) => {
    const [label, color] = HL[healthOf(t)];
    return html`<span class="health" title=${t.health?.message ?? ''}><span class="dot" style=${{ background: color }}></span>${label}</span>`;
};

function History({ t, now }) {
    const runs = [...t.recentRuns].reverse().map(r => ({ status: r.status, start: r.startTime, end: r.endTime }));
    if (t.running) runs.push({ status: 'RUNNING', start: t.running.startTime, end: now });
    const shown = runs.slice(-10);
    const slots = [...Array(10 - shown.length).fill(null), ...shown];
    const ok = shown.filter(r => r.status === 'SUCCESS').length;
    const failed = shown.filter(r => r.status === 'FAILURE').length;
    const label = shown.length ? `Last ${shown.length} runs, oldest first: ${ok} succeeded, ${failed} failed` : 'No runs yet';
    return html`<span class="hist" role="img" aria-label=${label} title=${label}>
        ${slots.map((r, i) => html`<i key=${i} style=${{ background: r ? HC[r.status] : '#1e242c' }}
            title=${r ? `${r.status.toLowerCase()} · ${absPast(r.start, now)} · ${duration(r.end - r.start)}` : ''}></i>`)}
    </span>`;
}

function Login({ notice, onLoggedIn }) {
    const [username, setUsername] = useState('');
    const [password, setPassword] = useState('');
    const [error, setError] = useState(notice);
    const [busy, setBusy] = useState(false);

    useEffect(() => setError(notice), [notice]);

    const submit = async e => {
        e.preventDefault();
        setBusy(true);
        setError(null);
        try {
            const res = await fetch('/authenticate', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ username, password }),
            });
            if (res.status === 429) {
                const wait = res.headers.get('Retry-After');
                throw new Error(wait ? `Too many failed attempts. Try again in ${wait} s.` : 'Too many failed attempts. Try again later.');
            }
            if (res.status === 401) throw new Error('Wrong username or password.');
            if (!res.ok) throw new Error(await errorText(res));
            storeTokens(await res.json());
            const result = await checkSession();
            if (result.user) {
                setPassword('');
                onLoggedIn(result.user);
            } else {
                setError(result.notice);
            }
        } catch (err) {
            setError(err.message || 'Sign-in failed.');
        } finally {
            setBusy(false);
        }
    };

    return html`
        <div class="login-wrap">
            <form class="card login" onSubmit=${submit} aria-labelledby="login-title">
                <h1 id="login-title">Synara admin</h1>
                <p class="muted">Sign in with an administrator account to see and control scheduled tasks.</p>
                <label class="field">Username
                    <input type="text" autocomplete="username" required value=${username}
                        onInput=${e => setUsername(e.currentTarget.value)} />
                </label>
                <label class="field">Password
                    <input type="password" autocomplete="current-password" required value=${password}
                        onInput=${e => setPassword(e.currentTarget.value)} />
                </label>
                ${error && html`<div class="errbox" role="alert">${error}</div>`}
                <button class="btn primary" type="submit" disabled=${busy}>${busy ? 'Signing in…' : 'Sign in'}</button>
            </form>
        </div>`;
}

async function checkSession() {
    if (!getCookie(AUTH_COOKIE) && !getCookie(REFRESH_COOKIE)) return { notice: null };
    try {
        const res = await apiFetch('/userInfo');
        if (res.status === 401) {
            clearTokens();
            return { notice: 'Your session has expired. Sign in again.' };
        }
        if (!res.ok) return { notice: await errorText(res) };
        const info = await res.json();
        if (!info.isAdmin) {
            clearTokens();
            return { notice: `The account "${info.username}" is not an administrator. Sign in with an administrator account.` };
        }
        return { user: info };
    } catch (e) {
        return { notice: `The server could not be reached: ${e.message}` };
    }
}

function useOverview(active, onAuthLost) {
    const [tasks, setTasks] = useState(null);
    const [live, setLive] = useState({ connected: false, updatedAt: 0, error: null });
    const authLost = useRef(onAuthLost);
    authLost.current = onAuthLost;

    const reload = useCallback(async () => {
        try {
            const data = await apiJson(OVERVIEW_URL);
            setTasks(data);
            setLive(l => ({ ...l, updatedAt: Date.now(), error: null }));
            return true;
        } catch (e) {
            if (e.status === 401) {
                authLost.current('Your session has expired. Sign in again.');
                return false;
            }
            if (e.status === 403) {
                authLost.current('This account is not an administrator. Sign in with an administrator account.');
                return false;
            }
            setLive(l => ({ ...l, connected: false, error: e.message }));
            return null;
        }
    }, []);

    useEffect(() => {
        if (!active) return undefined;
        let source = null;
        let timer = null;
        let stopped = false;
        let delay = 1000;

        const retry = () => {
            if (stopped) return;
            clearTimeout(timer);
            timer = setTimeout(connect, delay);
            delay = Math.min(delay * 2, 30000);
        };

        async function connect() {
            if (stopped) return;
            const loaded = await reload();
            if (stopped || loaded === false) return;
            if (loaded === null) {
                retry();
                return;
            }
            source = new EventSource(OVERVIEW_SSE_URL);
            source.onopen = () => {
                delay = 1000;
                setLive(l => ({ ...l, connected: true, error: null }));
            };
            source.onmessage = event => {
                try {
                    setTasks(JSON.parse(event.data));
                    setLive({ connected: true, updatedAt: Date.now(), error: null });
                } catch (e) {
                    setLive(l => ({ ...l, error: `Unreadable update: ${e.message}` }));
                }
            };
            source.onerror = () => {
                source.close();
                source = null;
                setLive(l => ({ ...l, connected: false }));
                retry();
            };
        }

        connect();
        return () => {
            stopped = true;
            clearTimeout(timer);
            if (source) source.close();
        };
    }, [active, reload]);

    return { tasks, live, reload };
}

function useNow(ms = 1000) {
    const [now, setNow] = useState(Date.now());
    useEffect(() => {
        const id = setInterval(() => setNow(Date.now()), ms);
        return () => clearInterval(id);
    }, [ms]);
    return now;
}

function Header({ user, live, now, onSignOut }) {
    const ago = live.updatedAt ? Math.max(0, Math.round((now - live.updatedAt) / 1000)) : null;
    const agoText = ago == null ? 'waiting for data' : ago < 60 ? `updated ${ago} s ago` : `updated ${span(ago * 1000)} ago`;
    return html`
        <header>
            <div class="brand">
                <svg width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="#7fb2ff" stroke-width="2" stroke-linecap="round" aria-hidden="true">
                    <circle cx="12" cy="12" r="9" /><path d="M12 7v5l3 2" />
                </svg>
                <div class="brand-title">Synara <span class="muted">/ Admin / Tasks</span></div>
            </div>
            ${user && html`
                <div class="status">
                    <span class="muted live" role="status">
                        <span class="dot" style=${{ background: live.connected ? '#3fb68b' : '#f0b45e' }}></span>
                        ${live.connected ? `Live · ${agoText}` : `Reconnecting… · ${agoText}`}
                    </span>
                    <span class="muted">Times in ${timeZone}</span>
                    <span>${user.displayName || user.username}</span>
                    <button type="button" class="linkbtn" onClick=${onSignOut}>Sign out</button>
                </div>`}
        </header>`;
}

function Tiles({ tasks, now }) {
    const running = tasks.filter(t => t.running).length;
    const due = tasks.filter(t => {
        if (t.running || !t.enabled) return false;
        const at = t.nextRunAt ?? t.estimatedNextRunAt;
        return at != null && at - now <= HOUR;
    }).length;
    const failed = tasks.filter(t => t.recentRuns.some(r => r.status === 'FAILURE' && r.endTime >= now - DAY)).length;
    const disabled = tasks.filter(t => !t.enabled).length;
    return html`
        <section class="tiles" aria-label="Summary">
            <div class="card tile"><div class="muted tile-label">Running now</div><b style=${{ color: '#7fb2ff' }}>${running}</b></div>
            <div class="card tile"><div class="muted tile-label">Due in the next hour</div><b>${due}</b></div>
            <div class="card tile"><div class="muted tile-label">Failed in last 24 h</div><b style=${{ color: failed ? '#f0806f' : '#e6e8eb' }}>${failed}</b></div>
            <div class="card tile"><div class="muted tile-label">Tasks</div><b>${tasks.length} <small>· ${disabled} disabled</small></b></div>
        </section>`;
}

function RunningCards({ tasks, byId, now, actions, busy }) {
    const running = tasks.filter(t => t.running);
    return html`
        <section aria-labelledby="running-title">
            <h2 id="running-title">Running now</h2>
            ${running.length === 0 && html`<div class="card idle muted">Nothing is running right now.</div>`}
            ${running.length > 0 && html`
                <div class="running">
                    ${running.map(t => {
                        const pct = progressOf(t.running);
                        const lines = (t.running.logs ?? []).slice(-5);
                        const id = idOf(t);
                        return html`
                            <div class="card run" key=${id}>
                                <div class="run-head">
                                    <div>
                                        <button type="button" class="linkbtn name" style=${{ fontSize: '15px', color: '#e6e8eb', textDecoration: 'none' }}
                                            onClick=${() => actions.select(id)}>${t.name}</button>
                                        <div class="mono muted" style=${{ fontSize: '12px', marginTop: '2px' }}>
                                            ${triggerInfo(t, byId).text} · started ${absPast(t.running.startTime, now)}
                                        </div>
                                    </div>
                                    <div class="run-pct">${pct}%</div>
                                </div>
                                <div class="bar" role="progressbar" aria-label=${`${t.name} progress`} aria-valuemin="0" aria-valuemax="100" aria-valuenow=${pct}>
                                    <div style=${{ width: `${pct}%` }}></div>
                                </div>
                                <div class="log mono">
                                    ${lines.length ? lines.map((l, i) => html`<div key=${i}>${l}</div>`) : html`<div class="dim">${t.running.message || 'No log lines yet'}</div>`}
                                </div>
                                <div class="run-foot muted">
                                    <span>${duration(now - t.running.startTime)} so far</span>
                                    ${t.key != null && html`
                                        <button type="button" class="btn danger" disabled=${busy[`cancel:${t.key}`]}
                                            onClick=${() => actions.cancel(t)}>${busy[`cancel:${t.key}`] ? 'Cancelling…' : 'Cancel'}</button>`}
                                </div>
                            </div>`;
                    })}
                </div>`}
        </section>`;
}

function Seg({ label, items, value, onChange }) {
    return html`
        <div class="seg" role="group" aria-label=${label}>
            ${items.map(([k, l, n]) => html`
                <button type="button" key=${k} class=${k === value ? 'on' : ''} aria-pressed=${k === value}
                    onClick=${() => onChange(k)}>${l}${n !== undefined && html` <span class="n">${n}</span>`}</button>`)}
        </div>`;
}

function Toolbar({ tasks, view, set }) {
    const kinds = KIND_ORDER.filter(k => k === view.kind || tasks.some(t => kindOf(t) === k));
    return html`
        <div class="toolbar">
            <${Seg} label="View" items=${[['list', 'List'], ['tree', 'Tree']]} value=${view.view} onChange=${v => set({ view: v })} />
            <span class="sep" aria-hidden="true"></span>
            <input type="search" placeholder="Search name or key…" aria-label="Search tasks" value=${view.q}
                onInput=${e => set({ q: e.currentTarget.value })} />
            <span class="filter"><span class="tlabel" aria-hidden="true">Trigger</span>
                <${Seg} label="Filter by trigger" value=${view.kind} onChange=${v => set({ kind: v })}
                    items=${[['all', 'All', tasks.length], ...kinds.map(k => [k, KL[k], tasks.filter(t => matchKind(t, k)).length])]} />
            </span>
            <span class="filter"><span class="tlabel" aria-hidden="true">Status</span>
                <${Seg} label="Filter by status" value=${view.st} onChange=${v => set({ st: v })}
                    items=${STATUS_FILTERS.map(([k, l]) => [k, l, tasks.filter(t => matchStatus(t, k)).length])} />
            </span>
            ${view.view === 'list' && html`
                <label class="filter"><span class="tlabel">Group</span>
                    <select value=${view.group} onChange=${e => set({ group: e.currentTarget.value })}>
                        ${GROUPS.map(([k, l]) => html`<option key=${k} value=${k}>${l}</option>`)}
                    </select>
                </label>`}
        </div>`;
}

function timeGroup(t, now, byId) {
    if (!t.enabled) return 'Disabled';
    const n = nextInfo(t, now, byId);
    if (t.running || (n.at != null && n.at - now < MINUTE)) return 'Now';
    if (n.at != null && n.at - now <= HOUR) return 'Next hour';
    if (n.at != null && n.at - now <= DAY) return 'Next 24 hours';
    if (n.at != null) return 'Later';
    if (kindOf(t) === 'after') return 'After another task';
    return 'No fixed time';
}

const COLUMNS = [['name', 'Task', 28], ['kind', 'Trigger', 22], ['next', 'Next run', 15], ['last', 'Last 10 runs', 20], ['health', 'Health', 10]];

function ListView({ tasks, byId, view, set, now, actions, busy }) {
    const sorters = {
        name: (a, b) => a.name.localeCompare(b.name),
        kind: (a, b) => KIND_ORDER.indexOf(kindOf(a)) - KIND_ORDER.indexOf(kindOf(b)) || nextInfo(a, now, byId).sort - nextInfo(b, now, byId).sort,
        next: (a, b) => nextInfo(a, now, byId).sort - nextInfo(b, now, byId).sort || a.name.localeCompare(b.name),
        last: (a, b) => STATUS_ORDER[statusOf(a)] - STATUS_ORDER[statusOf(b)] || a.name.localeCompare(b.name),
        health: (a, b) => HEALTH_ORDER[healthOf(a)] - HEALTH_ORDER[healthOf(b)] || a.name.localeCompare(b.name),
    };
    const dir = view.dir === 'desc' ? -1 : 1;
    const rows = tasks.filter(t => matches(t, view)).sort((a, b) => dir * sorters[view.sort](a, b));
    const groupOf = view.group === 'kind' ? t => KL[kindOf(t)] : view.group === 'when' ? t => timeGroup(t, now, byId) : () => '';
    const counts = {};
    rows.forEach(t => { const g = groupOf(t); counts[g] = (counts[g] ?? 0) + 1; });

    const sortBy = k => set(k === view.sort ? { dir: view.dir === 'asc' ? 'desc' : 'asc' } : { sort: k, dir: 'asc' });
    const out = [];
    let current = null;
    rows.forEach(t => {
        const g = groupOf(t);
        if (view.group !== 'none' && g !== current) {
            current = g;
            out.push(html`<tr class="grp" key=${`g:${g}`}><td colspan="6">${g} · ${counts[g]}</td></tr>`);
        }
        const id = idOf(t);
        const trig = triggerInfo(t, byId);
        const next = nextInfo(t, now, byId);
        const sel = id === view.sel;
        out.push(html`
            <tr key=${id} class=${sel ? 'sel' : ''} tabindex="0" aria-selected=${sel}
                onClick=${() => actions.select(id)}
                onKeyDown=${e => { if ((e.key === 'Enter' || e.key === ' ') && e.target === e.currentTarget) { e.preventDefault(); actions.select(id); } }}>
                <td><div class="name">${t.name}</div><div class="sub mono">${id}</div></td>
                <td><${KindTag} t=${t} /><div class="sub trig">${trig.text} ${kindOf(t) === 'cron' && html`<span class="mono dim" style=${{ fontSize: '11px', whiteSpace: 'nowrap' }}>${trig.expr}</span>`}</div></td>
                <td><div>${next.label}</div><div class="sub">${next.sub}</div></td>
                <td><${History} t=${t} now=${now} /><div class="sub">${lastRunInfo(t, now)}</div></td>
                <td><${HealthTag} t=${t} /></td>
                <td style=${{ textAlign: 'right' }}>
                    ${t.key != null && !t.running && html`
                        <button type="button" class="btn sm runbtn" aria-label=${`Run ${t.name} now`} disabled=${busy[`run:${t.key}`]}
                            onClick=${e => { e.stopPropagation(); actions.run(t); }}>Run</button>`}
                </td>
            </tr>`);
    });

    return html`
        <div class="card tablebox">
            <table>
                <caption class="sr-only">Scheduled tasks</caption>
                <thead><tr>
                    ${COLUMNS.map(([k, l, w]) => html`
                        <th key=${k} style=${{ width: `${w}%` }} class=${k === view.sort ? 'on' : ''}
                            aria-sort=${k === view.sort ? (view.dir === 'asc' ? 'ascending' : 'descending') : 'none'}>
                            <button type="button" onClick=${() => sortBy(k)}>${l}${k === view.sort ? (view.dir === 'asc' ? ' ↓' : ' ↑') : ''}</button>
                        </th>`)}
                    <th class="plain" style=${{ width: '5%' }}><span class="sr-only">Actions</span></th>
                </tr></thead>
                <tbody>${out}</tbody>
            </table>
            ${rows.length === 0 && html`<div class="muted empty">No task matches these filters.</div>`}
        </div>`;
}

function Node({ t, child, view, now, byId, actions }) {
    const id = idOf(t);
    const status = statusOf(t);
    const next = nextInfo(t, now, byId);
    const faded = !matches(t, view);
    const sel = id === view.sel;
    return html`
        <button type="button" class=${`node${sel ? ' sel' : ''}${faded ? ' faded' : ''}`} aria-pressed=${sel} onClick=${() => actions.select(id)}>
            <span class="dot" style=${{ background: SL[status][1] }} title=${SL[status][0]}></span>
            <span class="grow">
                <span class="name">${t.name}</span>
                ${!child && html`<span class="sub" style=${{ display: 'block' }}><${KindTag} t=${t} /> <span class="trig">${triggerInfo(t, byId).text}</span></span>`}
            </span>
            <${History} t=${t} now=${now} />
            <span class="meta">${t.running ? duration(now - t.running.startTime) : t.recentRuns[0] ? duration(t.recentRuns[0].endTime - t.recentRuns[0].startTime) : 'never run'}</span>
            <span class="meta when">${t.running ? html`<span style=${{ color: '#7fb2ff' }}>running</span>` : next.at != null ? next.sub : next.label}</span>
        </button>`;
}

function TreeView({ tasks, byId, view, now, actions }) {
    const props = { view, now, byId, actions };
    const nextSort = (a, b) => nextInfo(a, now, byId).sort - nextInfo(b, now, byId).sort || a.name.localeCompare(b.name);
    const childrenOf = useMemo(() => {
        const map = new Map();
        tasks.forEach(t => {
            if (t.dependsOn == null || t.dependsOn === idOf(t)) return;
            if (!map.has(t.dependsOn)) map.set(t.dependsOn, []);
            map.get(t.dependsOn).push(t);
        });
        return map;
    }, [tasks]);
    const placed = new Set();

    const descendants = (parent, seen = new Set()) => (childrenOf.get(parent) ?? []).flatMap(t => {
        const id = idOf(t);
        if (seen.has(id)) return [];
        seen.add(id);
        return [t, ...descendants(id, seen)];
    });

    const subtree = (parent, seen) => {
        const kids = (childrenOf.get(parent) ?? []).filter(t => !seen.has(idOf(t))).sort(nextSort);
        if (!kids.length) return null;
        kids.forEach(k => { seen.add(idOf(k)); placed.add(idOf(k)); });
        return html`<ul class="t">${kids.map(k => html`<li key=${idOf(k)}><${Node} t=${k} child=${true} ...${props} />${subtree(idOf(k), seen)}</li>`)}</ul>`;
    };

    const hookIds = [...new Set(tasks.map(t => t.dependsOn).filter(d => d && d.startsWith('hook:')))];
    const isRoot = t => t.dependsOn == null || (!t.dependsOn.startsWith('hook:') && !byId.has(t.dependsOn)) || t.dependsOn === idOf(t);
    const roots = tasks.filter(isRoot).sort(nextSort);
    const chainRoots = roots.filter(r => (childrenOf.get(idOf(r)) ?? []).some(c => idOf(c) !== idOf(r)));
    const blocks = [];

    hookIds.forEach(hook => {
        const members = descendants(hook);
        if (!members.some(t => matches(t, view))) {
            members.forEach(m => placed.add(idOf(m)));
            return;
        }
        const info = HOOKS[hook] ?? { name: hook.slice(5), human: 'Hook' };
        const running = members.filter(m => m.running).length;
        blocks.push(html`
            <div class="root" key=${hook}>
                <div class="roothead">
                    <${Icon} kind="event" size=${16} />
                    <span class="name">${info.name}</span>
                    <span class="muted" style=${{ fontSize: '13px' }}>${info.human}</span>
                    <span class="mono dim" style=${{ fontSize: '11px' }}>${hook}</span>
                    <span style=${{ flex: 1 }}></span>
                    <span class="when muted">${running ? `${running} running · ` : ''}${members.length} queued</span>
                </div>
                ${subtree(hook, new Set())}
            </div>`);
    });

    chainRoots.forEach(r => {
        const rid = idOf(r);
        placed.add(rid);
        const members = [r, ...descendants(rid, new Set([rid]))];
        if (!members.some(t => matches(t, view))) {
            members.forEach(m => placed.add(idOf(m)));
            return;
        }
        const trig = triggerInfo(r, byId);
        blocks.push(html`
            <div class="root" key=${rid}>
                <div class="roothead">
                    <span class="when">${trig.text}</span>
                    ${trig.expr && html`<span class="mono dim" style=${{ fontSize: '11px' }}>${trig.expr}</span>`}
                    <span class="muted" style=${{ fontSize: '12px' }}>· ${members.length} tasks in chain</span>
                </div>
                <ul class="t"><li><${Node} t=${r} child=${false} ...${props} />${subtree(rid, new Set([rid]))}</li></ul>
            </div>`);
    });

    const solo = tasks.filter(t => !placed.has(idOf(t)) && !chainRoots.includes(t) && !(t.dependsOn && t.dependsOn.startsWith('hook:')))
        .filter(t => matches(t, view)).sort(nextSort);
    if (solo.length) {
        blocks.push(html`
            <div key="solo">
                <div class="tlabel solo-label">Standalone tasks (nothing runs after them) · ${solo.length}</div>
                <div class="solo">${solo.map(t => html`<${Node} key=${idOf(t)} t=${t} child=${false} ...${props} />`)}</div>
            </div>`);
    }

    return html`
        <div class="card tree">
            ${blocks.length ? blocks : html`<div class="muted empty">No task matches these filters.</div>`}
        </div>`;
}

function DetailPanel({ t, tasks, byId, now, actions, busy }) {
    if (!t) {
        return html`<aside class="card" aria-label="Task details"><div class="muted">Select a task to see its details.</div></aside>`;
    }
    const id = idOf(t);
    const trig = triggerInfo(t, byId);
    const next = nextInfo(t, now, byId);
    const parent = t.dependsOn ? byId.get(t.dependsOn) : null;
    const hook = t.dependsOn && !parent ? HOOKS[t.dependsOn] ?? { name: t.dependsOn } : null;
    const children = tasks.filter(c => c.dependsOn === id && idOf(c) !== id);
    const lastFailure = t.recentRuns[0]?.status === 'FAILURE' ? t.recentRuns[0] : null;
    const warning = t.health && t.health.status !== 'OK' && t.health.message
        ? t.health.message
        : lastFailure ? `Last run failed${lastFailure.message ? `: ${lastFailure.message}` : '.'}` : null;
    const lines = t.running?.logs ?? [];
    const canControl = t.key != null;

    const chainItem = (role, task, current) => task
        ? html`<button type="button" key=${`${role}:${idOf(task)}`} class=${current ? 'cur' : ''} aria-current=${current ? 'true' : undefined}
              onClick=${current ? undefined : () => actions.select(idOf(task))}>
              <span class="role">${role}</span><span class="name">${task.name}</span></button>`
        : null;

    return html`
        <aside class="card" aria-label="Task details">
            <div>
                <div class="dtitle">${t.name}</div>
                <div class="mono dim dkey">${id}</div>
                <div class="row" style=${{ marginTop: '12px' }}><${KindTag} t=${t} /><${StatusPill} t=${t} /></div>
                ${warning && html`<div class="warnbox" role="status">${warning}</div>`}
            </div>
            ${canControl ? html`
                <div class="row">
                    ${t.running
                        ? html`<button type="button" class="btn danger" disabled=${busy[`cancel:${t.key}`]} onClick=${() => actions.cancel(t)}>
                              ${busy[`cancel:${t.key}`] ? 'Cancelling…' : 'Cancel run'}</button>`
                        : html`<button type="button" class="btn primary" disabled=${busy[`run:${t.key}`]} onClick=${() => actions.run(t)}>
                              ${busy[`run:${t.key}`] ? 'Starting…' : 'Run now'}</button>`}
                    <button type="button" class="btn" onClick=${() => actions.edit(t)}>Edit trigger</button>
                    <button type="button" class="btn" disabled=${busy[`toggle:${t.key}`]} onClick=${() => actions.toggle(t)}>${t.enabled ? 'Disable' : 'Enable'}</button>
                </div>` : html`
                <div class="notice">This queued task has no key, so it can't be started, cancelled or edited here.</div>`}
            <div class="dgrid">
                <div><div class="muted">Trigger</div><div class="v">${trig.text}</div>${trig.expr && html`<div class="mono dim x">${trig.expr}</div>`}</div>
                <div><div class="muted">Next run</div><div class="v">${next.label}</div>
                    ${next.at != null && html`<div class="dim x" title=${fullFmt.format(new Date(next.at))}>${next.estimate ? '≈ ' : ''}${fullFmt.format(new Date(next.at))}</div>`}
                    ${next.at == null && next.sub && html`<div class="dim x">${next.sub}</div>`}
                </div>
            </div>
            ${(parent || hook || children.length > 0) && html`
                <div>
                    <div class="muted dsec-title">Chain</div>
                    <div class="chain">
                        ${parent && chainItem('After', parent, false)}
                        ${hook && html`<div class="hook"><span class="role">After</span><span class="name">${hook.name}</span></div>`}
                        ${chainItem('This task', t, true)}
                        ${children.map(c => chainItem('Then', c, false))}
                    </div>
                </div>`}
            <div>
                <div class="muted dsec-title">Recent runs</div>
                <div class="runs">
                    ${t.running && html`
                        <div><${Pill} color=${SL.running[1]} style=${{ width: '84px', textAlign: 'center' }}>Running<//>
                            <span class="when">${absPast(t.running.startTime, now)}</span><span class="muted">${duration(now - t.running.startTime)}</span></div>`}
                    ${t.recentRuns.map((r, i) => html`
                        <div key=${i}>
                            <${Pill} color=${r.status === 'FAILURE' ? SL.failed[1] : SL.ok[1]} style=${{ width: '84px', textAlign: 'center' }}>${r.status === 'FAILURE' ? 'Failed' : 'Succeeded'}<//>
                            <span class="when" title=${fullFmt.format(new Date(r.startTime))}>${absPast(r.startTime, now)}</span>
                            <span class="muted">${duration(r.endTime - r.startTime)}</span>
                            ${r.message && r.status === 'FAILURE' && html`<span class="msg">${r.message}</span>`}
                        </div>`)}
                    ${!t.running && t.recentRuns.length === 0 && html`<div class="muted">No runs yet</div>`}
                </div>
            </div>
            ${t.running && html`
                <div>
                    <div class="muted dsec-title">Last log lines · ${progressOf(t.running)}%</div>
                    <div class="log mono">${lines.length ? lines.slice(-8).map((l, i) => html`<div key=${i}>${l}</div>`) : html`<div class="dim">No log lines yet</div>`}</div>
                </div>`}
        </aside>`;
}

function EditTrigger({ t, tasks, onClose, onSaved }) {
    const ref = useRef(null);
    const initial = t.trigger?.type;
    const [type, setType] = useState(Object.keys(TRIGGER_TYPES).find(k => TRIGGER_TYPES[k] === initial) ?? 'manual');
    const [expression, setExpression] = useState(t.trigger?.expression ?? '0 3 * * *');
    const [seconds, setSeconds] = useState(String(t.trigger?.intervalSeconds ?? 3600));
    const candidates = tasks.filter(o => o.key != null && o.key !== t.key).sort((a, b) => a.name.localeCompare(b.name));
    const [dependency, setDependency] = useState(t.trigger?.dependencyKey ?? candidates[0]?.key ?? '');
    const [error, setError] = useState(null);
    const [busy, setBusy] = useState(false);

    useEffect(() => {
        const dialog = ref.current;
        if (dialog && !dialog.open) dialog.showModal();
    }, []);

    const buildTrigger = () => {
        switch (type) {
            case 'cron': return { type: TRIGGER_TYPES.cron, expression: expression.trim() };
            case 'interval': return { type: TRIGGER_TYPES.interval, intervalSeconds: Number(seconds) };
            case 'after': return { type: TRIGGER_TYPES.after, dependencyKey: dependency };
            default: return { type: TRIGGER_TYPES.manual };
        }
    };

    const submit = async e => {
        e.preventDefault();
        setBusy(true);
        setError(null);
        try {
            await apiJson(CONFIG_URL, {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ key: t.key, name: t.name, enabled: t.enabled, trigger: buildTrigger() }),
            });
            onSaved(`Trigger of ${t.name} saved.`);
            ref.current?.close();
        } catch (err) {
            setError(err.message);
        } finally {
            setBusy(false);
        }
    };

    return html`
        <dialog ref=${ref} onClose=${onClose} aria-labelledby="edit-title">
            <form onSubmit=${submit}>
                <div>
                    <h2 id="edit-title">Edit trigger</h2>
                    <div class="muted" style=${{ marginTop: '4px' }}>${t.name} <span class="mono dim" style=${{ fontSize: '12px' }}>${t.key}</span></div>
                </div>
                <label class="field">Runs
                    <select value=${type} onChange=${e => setType(e.currentTarget.value)}>
                        <option value="cron">On a cron schedule</option>
                        <option value="interval">At a fixed interval</option>
                        <option value="after">After another task</option>
                        <option value="manual">Only when started by hand</option>
                    </select>
                </label>
                ${type === 'cron' && html`
                    <label class="field">Cron expression
                        <input type="text" class="mono" required value=${expression} onInput=${e => setExpression(e.currentTarget.value)}
                            aria-describedby="cron-hint" spellcheck="false" />
                        <span class="hint" id="cron-hint">Five fields: minute, hour, day of month, month, day of week. Runs in the server's time zone. ${cronText(expression)}.</span>
                    </label>`}
                ${type === 'interval' && html`
                    <label class="field">Interval in seconds
                        <input type="number" min="1" step="1" required value=${seconds} onInput=${e => setSeconds(e.currentTarget.value)}
                            aria-describedby="interval-hint" />
                        <span class="hint" id="interval-hint">${Number(seconds) > 0 ? intervalText(Number(seconds)) : 'Enter a number of seconds'}</span>
                    </label>`}
                ${type === 'after' && html`
                    <label class="field">Runs after
                        <select value=${dependency} onChange=${e => setDependency(e.currentTarget.value)}>
                            ${candidates.map(c => html`<option key=${c.key} value=${c.key}>${c.name} (${c.key})</option>`)}
                        </select>
                    </label>`}
                ${type === 'manual' && html`<div class="hint">The task only runs when an administrator starts it.</div>`}
                ${error && html`<div class="errbox" role="alert">${error}</div>`}
                <div class="actions">
                    <button type="button" class="btn" onClick=${() => ref.current?.close()}>Cancel</button>
                    <button type="submit" class="btn primary" disabled=${busy}>${busy ? 'Saving…' : 'Save'}</button>
                </div>
            </form>
        </dialog>`;
}

function App() {
    const [session, setSession] = useState({ state: 'checking', user: null, notice: null });
    const [view, setView] = useState(readHash);
    const [busy, setBusy] = useState({});
    const [toast, setToast] = useState(null);
    const [editing, setEditing] = useState(null);
    const toastTimer = useRef(null);
    const now = useNow();

    const authLost = useCallback(notice => {
        clearTokens();
        setSession({ state: 'login', user: null, notice });
    }, []);
    const { tasks, live, reload } = useOverview(session.state === 'ready', authLost);

    useEffect(() => {
        checkSession().then(r => setSession(r.user ? { state: 'ready', user: r.user, notice: null } : { state: 'login', user: null, notice: r.notice }));
    }, []);

    useEffect(() => {
        const onHash = () => setView(readHash());
        window.addEventListener('hashchange', onHash);
        return () => window.removeEventListener('hashchange', onHash);
    }, []);

    const set = useCallback(patch => setView(v => {
        const next = { ...v, ...patch };
        writeHash(next);
        return next;
    }), []);

    const say = useCallback((message, error = false) => {
        clearTimeout(toastTimer.current);
        setToast({ message, error });
        toastTimer.current = setTimeout(() => setToast(null), 6000);
    }, []);

    const withBusy = async (id, fn) => {
        setBusy(b => ({ ...b, [id]: true }));
        try {
            await fn();
        } catch (e) {
            if (e.status === 401) authLost('Your session has expired. Sign in again.');
            else say(e.status === 403 ? 'This account is not allowed to do that.' : e.message, true);
        } finally {
            setBusy(b => ({ ...b, [id]: false }));
        }
    };

    const actions = {
        select: id => set({ sel: id }),
        run: t => withBusy(`run:${t.key}`, async () => {
            const started = await apiJson(`/scheduledTaskConfiguration/triggerTask?key=${encodeURIComponent(t.key)}`, { method: 'POST' });
            say(started ? `${t.name} started.` : `${t.name} could not be started.`, !started);
            await reload();
        }),
        cancel: t => {
            if (!window.confirm(`Cancel the running ${t.name}?`)) return;
            withBusy(`cancel:${t.key}`, async () => {
                const cancelled = await apiJson(`/scheduledTaskConfiguration/cancelTask?key=${encodeURIComponent(t.key)}`, { method: 'POST' });
                say(cancelled ? `${t.name} cancelled.` : `${t.name} is not running.`, !cancelled);
                await reload();
            });
        },
        toggle: t => withBusy(`toggle:${t.key}`, async () => {
            await apiJson(CONFIG_URL, {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ key: t.key, name: t.name, enabled: !t.enabled, trigger: t.trigger ?? { type: TRIGGER_TYPES.manual } }),
            });
            say(`${t.name} ${t.enabled ? 'disabled' : 'enabled'}.`);
            await reload();
        }),
        edit: t => setEditing(idOf(t)),
    };

    const signOut = () => {
        clearTokens();
        setSession({ state: 'login', user: null, notice: null });
    };

    const byId = useMemo(() => new Map((tasks ?? []).map(t => [idOf(t), t])), [tasks]);

    let content;
    if (session.state === 'checking') {
        content = html`<main><div class="muted" role="status">Checking your session…</div></main>`;
    } else if (session.state === 'login') {
        content = html`<${Login} notice=${session.notice} onLoggedIn=${user => setSession({ state: 'ready', user, notice: null })} />`;
    } else if (!tasks) {
        content = html`<main><div class=${live.error ? 'errbox' : 'muted'} role="status">${live.error ? `Could not load tasks: ${live.error}` : 'Loading tasks…'}</div></main>`;
    } else {
        const selected = byId.get(view.sel) ?? null;
        const editTask = editing != null ? byId.get(editing) : null;
        const shared = { tasks, byId, view, set, now, actions, busy };
        content = html`
            <main>
                <div class="toasts" aria-live="polite">${toast && html`<div class=${toast.error ? 'errbox' : 'notice'}>${toast.message}</div>`}</div>
                ${live.error && html`<div class="errbox" role="status">${live.error}</div>`}
                <${Tiles} tasks=${tasks} now=${now} />
                <${RunningCards} ...${shared} />
                <section aria-labelledby="all-title">
                    <h2 id="all-title">All tasks</h2>
                    <${Toolbar} tasks=${tasks} view=${view} set=${set} />
                    <div class="split">
                        <div class="mainpane">
                            ${view.view === 'tree' ? html`<${TreeView} ...${shared} />` : html`<${ListView} ...${shared} />`}
                        </div>
                        <${DetailPanel} t=${selected} ...${shared} />
                    </div>
                </section>
                ${editTask && html`<${EditTrigger} t=${editTask} tasks=${tasks}
                    onClose=${() => setEditing(null)} onSaved=${message => { say(message); reload(); }} />`}
            </main>`;
    }

    return html`<${Header} user=${session.state === 'ready' ? session.user : null} live=${live} now=${now} onSignOut=${signOut} />${content}`;
}

render(html`<${App} />`, document.getElementById('app'));
