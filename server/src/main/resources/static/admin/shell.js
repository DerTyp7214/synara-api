import {
    html, render, useState, useEffect, useLayoutEffect, useMemo, useRef, useCallback, useErrorBoundary,
} from '../vendor/preact-htm.js';
import { apiJson, clearTokens, Login, startSession } from './session.js';
import { SlotItems, UiPage, UI_HEADERS } from './ui-host.js';
import { TaskMonitor, TaskStatus } from '../admin-tasks.js';

const ROOT = document.getElementById('app');
const PAGE = ROOT.dataset.page;
const START_URL = '/admin#/';
const TASKS_URL = '/admin/tasks';
const UPLOAD_URL = '/admin/upload';
const OWN_PAGES = { tasks: '/ Admin / Tasks', upload: '/ Admin / Upload' };
const PAGE_ROUTE = '#/page/';
const SESSION_EXPIRED = 'Your session has expired. Sign in again.';
const TOAST_MS = 6000;
const SLOTS = [
    { slot: 'admin.dashboard', title: 'Administration' },
    { slot: 'settings', title: 'Settings' },
    { slot: 'library', title: 'Library' },
];

function pageHref(pageId, params = {}) {
    const query = new URLSearchParams(params).toString();
    return `/admin${PAGE_ROUTE}${encodeURIComponent(pageId)}${query ? `?${query}` : ''}`;
}

function readRoute() {
    if (OWN_PAGES[PAGE]) return { view: PAGE, key: PAGE };
    const start = { view: 'start', key: 'start' };
    const hash = location.hash;
    if (!hash.startsWith(PAGE_ROUTE)) return start;
    const path = hash.slice(PAGE_ROUTE.length);
    const mark = path.indexOf('?');
    try {
        const pageId = decodeURIComponent(mark < 0 ? path : path.slice(0, mark));
        if (!pageId) return start;
        const params = mark < 0 ? {} : Object.fromEntries(new URLSearchParams(path.slice(mark + 1)));
        return { view: 'page', key: hash, pageId, params };
    } catch (e) {
        return start;
    }
}

function useRoute() {
    const [route, setRoute] = useState(readRoute);
    useEffect(() => {
        if (OWN_PAGES[PAGE]) return undefined;
        const onHash = () => setRoute(readRoute());
        window.addEventListener('hashchange', onHash);
        onHash();
        return () => window.removeEventListener('hashchange', onHash);
    }, []);
    return route;
}

function useSlots(ready, authLost) {
    const [slots, setSlots] = useState({ loading: true, groups: [], error: null });
    const latest = useRef(0);

    const refresh = useCallback(async () => {
        const request = ++latest.current;
        const results = await Promise.allSettled(SLOTS.map(({ slot }) => apiJson(`/ui/renderSlot?slot=${encodeURIComponent(slot)}`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json', ...UI_HEADERS },
            body: '{}',
        })));
        if (request !== latest.current) return;
        const errors = results.filter(r => r.status === 'rejected').map(r => r.reason);
        if (errors.some(e => e.status === 401)) {
            authLost();
            return;
        }
        setSlots(previous => ({
            loading: false,
            groups: SLOTS.flatMap(({ slot, title }, i) => {
                if (results[i].status === 'rejected') return previous.groups.filter(g => g.slot === slot);
                const items = results[i].value?.items ?? [];
                return items.length ? [{ slot, title, items }] : [];
            }),
            error: errors.length ? errors[0].message : null,
        }));
    }, [authLost]);

    useEffect(() => {
        if (ready) refresh();
        return () => {
            latest.current++;
        };
    }, [ready, refresh]);

    return { slots, refresh };
}

function Guard({ children }) {
    const [error, reset] = useErrorBoundary(e => console.error(e));
    if (!error) return children;
    return html`
        <div class="errbox" role="alert">This part of the page could not be shown: ${error.message}</div>
        <div><button type="button" class="btn" onClick=${reset}>Try again</button></div>`;
}

const Toasts = ({ toast }) => html`
    <div class="toasts" aria-live="polite">${toast && html`<div class=${toast.error ? 'errbox' : 'notice'}>${toast.message}</div>`}</div>`;

function Dialog({ entry, toast, onFinish }) {
    const ref = useRef(null);
    const [title, setTitle] = useState(entry.title);
    const close = useCallback(() => onFinish(entry, false), [entry, onFinish]);
    const titleId = `dialog-title-${entry.id}`;
    const textId = `dialog-text-${entry.id}`;
    const confirm = entry.confirm;

    useLayoutEffect(() => {
        const dialog = ref.current;
        dialog.showModal();
        return () => dialog.close();
    }, []);

    return html`
        <dialog ref=${ref} class=${entry.large ? 'dialog-large' : ''} role=${confirm ? 'alertdialog' : undefined} onClose=${close}
            aria-labelledby=${titleId} aria-describedby=${confirm ? textId : undefined}>
            <div class="dialog-body">
                <div class="dialog-head">
                    <h2 id=${titleId}>${title}</h2>
                    ${!confirm && html`
                        <button type="button" class="closebtn" aria-label="Close" onClick=${close}>
                            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2"
                                stroke-linecap="round" aria-hidden="true"><path d="M6 6l12 12M18 6L6 18" /></svg>
                        </button>`}
                </div>
                ${confirm ? html`
                    <p class="dialog-text" id=${textId}>${confirm.message}</p>
                    <div class="actions">
                        <button type="button" class="btn" autofocus=${confirm.danger} onClick=${close}>${confirm.cancelLabel}</button>
                        <button type="button" class=${`btn ${confirm.danger ? 'danger' : 'primary'}`} autofocus=${!confirm.danger}
                            onClick=${() => onFinish(entry, true)}>${confirm.confirmLabel}</button>
                    </div>` : html`<${Guard}>${entry.render({ close, setTitle })}<//>`}
            </div>
            <${Toasts} toast=${toast} />
        </dialog>`;
}

function useDialogs() {
    const [dialogs, setDialogs] = useState([]);
    const open = useRef([]);
    const nextId = useRef(0);

    const show = useCallback(entry => {
        const added = { id: ++nextId.current, ...entry };
        open.current = [...open.current, added];
        setDialogs(open.current);
        return added;
    }, []);

    const finish = useCallback((entry, result) => {
        if (!open.current.includes(entry)) return;
        open.current = open.current.filter(e => e !== entry);
        setDialogs(open.current);
        entry.onFinish?.(result);
    }, []);

    const closeAll = useCallback(() => {
        [...open.current].reverse().forEach(entry => finish(entry, false));
    }, [finish]);

    return { dialogs, show, finish, closeAll };
}

function useToast() {
    const [toast, setToast] = useState(null);
    const timer = useRef(null);
    const say = useCallback((message, error = false) => {
        clearTimeout(timer.current);
        setToast({ message, error });
        timer.current = setTimeout(() => setToast(null), TOAST_MS);
    }, []);
    return [toast, say];
}

function Header({ user, status, menuOpen, onMenu, onSignOut }) {
    return html`
        <header class="topbar">
            <a class="brand" href=${START_URL}>
                <svg width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="#7fb2ff" stroke-width="2" stroke-linecap="round" aria-hidden="true">
                    <path d="M4 7h9M19 7h1M4 17h1M11 17h9" /><circle cx="16" cy="7" r="3" /><circle cx="8" cy="17" r="3" />
                </svg>
                <span class="brand-title">Synara <span class="muted">${OWN_PAGES[PAGE] ?? '/ Admin'}</span></span>
            </a>
            ${user && html`
                <div class="status">
                    ${status}
                    <span>${user.displayName || user.username}</span>
                    <button type="button" class="linkbtn" onClick=${onSignOut}>Sign out</button>
                    <button type="button" class="btn menubtn" aria-expanded=${menuOpen ? 'true' : 'false'} aria-controls="admin-nav" onClick=${onMenu}>Menu</button>
                </div>`}
        </header>`;
}

function Groups({ slots, variant, activePageId, shell }) {
    return slots.groups.map(({ slot, title, items }) => html`
        <section key=${slot} aria-labelledby=${`${variant}-${slot}`}>
            <h2 id=${`${variant}-${slot}`} class=${variant === 'nav' ? 'nav-title' : ''}>${title}</h2>
            <${Guard}><${SlotItems} slot=${slot} items=${items} variant=${variant} activePageId=${activePageId} shell=${shell} /><//>
        </section>`);
}

function Navigation({ route, slots, open, shell }) {
    return html`
        <nav id="admin-nav" class=${`nav${open ? ' open' : ''}`} aria-label="Admin area">
            <div class="nav-inner">
                <ul class="nav-links">
                    <li><a class="nav-link" href=${START_URL} aria-current=${route.view === 'start' ? 'page' : undefined}>Overview</a></li>
                    <li><a class="nav-link" href=${TASKS_URL} aria-current=${route.view === 'tasks' ? 'page' : undefined}>Tasks</a></li>
                    <li><a class="nav-link" href=${UPLOAD_URL} aria-current=${route.view === 'upload' ? 'page' : undefined}>Upload music</a></li>
                </ul>
                <${Groups} slots=${slots} variant="nav" activePageId=${route.pageId ?? null} shell=${shell} />
            </div>
        </nav>`;
}

function StartView({ slots, shell }) {
    return html`
        <h1 class="page-title">Overview</h1>
        <a class="card start-tasks" href=${TASKS_URL}>
            <b>Tasks</b><span class="muted">See what the scheduler is doing, start or cancel tasks and change their triggers.</span>
        </a>
        <a class="card start-tasks" href=${UPLOAD_URL}>
            <b>Upload music</b><span class="muted">Add audio files, folders or zip archives to the library, with tags checked against MusicBrainz.</span>
        </a>
        ${slots.loading && html`<div class="muted" role="status">Loading…</div>`}
        ${slots.error && html`
            <div class="errbox" role="alert">Some entries could not be loaded: ${slots.error}</div>
            <div><button type="button" class="btn" onClick=${shell.refreshSlots}>Try again</button></div>`}
        <${Groups} slots=${slots} variant="start" activePageId=${null} shell=${shell} />`;
}

function UploadView({ shell }) {
    const [loaded, setLoaded] = useState(null);
    useEffect(() => {
        import('../admin-upload.js').then(module => setLoaded({ module }), error => setLoaded({ error }));
    }, []);
    if (loaded?.error) return html`<main><div class="errbox" role="alert">The upload page could not be loaded: ${loaded.error.message}</div></main>`;
    if (!loaded) return html`<main><div class="muted" role="status">Loading…</div></main>`;
    return html`<${Guard}><${loaded.module.UploadPage} shell=${shell} /><//>`;
}

function App() {
    const [session, setSession] = useState({ state: 'checking', user: null, notice: null });
    const [menuOpen, setMenuOpen] = useState(false);
    const [live, setLive] = useState(null);
    const [pageTitle, setPageTitle] = useState(null);
    const [toast, say] = useToast();
    const { dialogs, show, finish, closeAll } = useDialogs();
    const route = useRoute();
    const shownRoute = useRef(route.key);
    const mainRef = useRef(null);
    const ready = session.state === 'ready';

    const authLost = useCallback((notice = SESSION_EXPIRED) => {
        clearTokens();
        closeAll();
        setSession({ state: 'login', user: null, notice });
    }, [closeAll]);

    const { slots, refresh } = useSlots(ready, authLost);
    const onTitle = useCallback(title => {
        setPageTitle({ key: route.key, title });
    }, [route.key]);

    const shell = useMemo(() => {
        const dialog = ({ title = '', large = false, render: content, onClose }) => {
            const entry = show({ title, large, render: content, onFinish: onClose });
            return { close: () => finish(entry, false) };
        };
        const confirm = ({ message, title = 'Are you sure?', confirmLabel = 'OK', cancelLabel = 'Cancel', danger = false }) =>
            new Promise(resolve => {
                show({ title, confirm: { message, confirmLabel, cancelLabel, danger }, onFinish: resolve });
            });
        const navigate = (pageId, params = {}, { modal = false } = {}) => {
            if (!modal) {
                closeAll();
                location.assign(pageHref(pageId, params));
                return;
            }
            dialog({
                title: 'Loading…',
                large: true,
                render: ({ close, setTitle }) => html`
                    <${UiPage} pageId=${pageId} params=${params} modal=${true} onTitle=${setTitle} onClose=${close} shell=${shell} />`,
            });
        };
        const shell = { toast: say, confirm, dialog, navigate, pageHref, authLost, refreshSlots: refresh };
        return shell;
    }, [say, show, finish, closeAll, authLost, refresh]);

    useEffect(() => {
        startSession().then(r => {
            if (r.leaving) return;
            setSession(r.user ? { state: 'ready', user: r.user, notice: null } : { state: 'login', user: null, notice: r.notice });
        });
    }, []);

    useEffect(() => {
        if (shownRoute.current === route.key) return;
        shownRoute.current = route.key;
        closeAll();
        setMenuOpen(false);
        window.scrollTo(0, 0);
        mainRef.current?.focus();
        if (ready && route.view === 'start') refresh();
    }, [route, ready, closeAll, refresh]);

    useEffect(() => {
        if (OWN_PAGES[route.view]) return;
        document.title = pageTitle?.key === route.key ? `${pageTitle.title} · Synara admin` : 'Synara admin';
    }, [route, pageTitle]);

    const signOut = () => {
        clearTokens();
        closeAll();
        setSession({ state: 'login', user: null, notice: null });
    };

    let content;
    if (session.state === 'checking') {
        content = html`<main><div class="muted" role="status">Checking your session…</div></main>`;
    } else if (session.state === 'login') {
        content = html`<${Login} notice=${session.notice} onLoggedIn=${user => setSession({ state: 'ready', user, notice: null })} />`;
    } else {
        content = html`
            <div class="layout">
                <${Navigation} route=${route} slots=${slots} open=${menuOpen} shell=${shell} />
                ${route.view === 'tasks' ? html`<${TaskMonitor} shell=${shell} onLive=${setLive} />` : route.view === 'upload' ? html`<${UploadView} shell=${shell} />` : html`
                    <main ref=${mainRef} tabindex="-1">
                        ${route.view === 'start' ? html`<${StartView} slots=${slots} shell=${shell} />` : html`
                            <${Guard} key=${route.key}>
                                <${UiPage} pageId=${route.pageId} params=${route.params} modal=${false} onTitle=${onTitle} shell=${shell} />
                            <//>`}
                    </main>`}
            </div>`;
    }

    return html`
        <${Header} user=${ready ? session.user : null} status=${live && html`<${TaskStatus} live=${live} />`}
            menuOpen=${menuOpen} onMenu=${() => setMenuOpen(open => !open)} onSignOut=${signOut} />
        ${content}
        <${Toasts} toast=${dialogs.length ? null : toast} />
        ${dialogs.map((entry, i) => html`
            <${Dialog} key=${entry.id} entry=${entry} toast=${i === dialogs.length - 1 ? toast : null} onFinish=${finish} />`)}`;
}

render(html`<${App} />`, ROOT);
