import { html, useEffect, useLayoutEffect, useMemo, useRef, useState } from '../vendor/preact-htm.js';
import { apiJson } from './session.js';
import { openEventStream } from './sse.js';
import { ControlIcon } from './icons.js';
import { Activator, FormState, HostContext, Node, Visual, safeUrl } from './ui-renderer.js';

const UI_SCHEMA_VERSION = 3;
const API_VERSION = 14;
const MAX_PAGE_STREAMS = 2;
const MULTIPLEXED_PROTOCOLS = new Set(['h2', 'h3']);
const MAX_LIVE_STREAMS = MULTIPLEXED_PROTOCOLS.has(performance.getEntriesByType('navigation')[0]?.nextHopProtocol) ? 20 : 2;
const LIVE_LINGER_MS = 250;
const REPLACE_STREAM_DELAY_MS = 50;
const LIVE_FAILURES_BEFORE_YIELD = 3;
const START_HREF = '/admin#/';
const APPS_ONLY = 'This is only available in the Synara apps.';

export const UI_HEADERS = {
    'X-Ui-Schema-Version': String(UI_SCHEMA_VERSION),
    'X-Api-Version': String(API_VERSION),
    'X-Time-Zone': Intl.DateTimeFormat().resolvedOptions().timeZone,
};

const contributionUrl = (method, id, query = {}) => {
    const search = new URLSearchParams(query).toString();
    return `/ui/${method}/${encodeURIComponent(id)}${search ? `?${search}` : ''}`;
};

const post = (url, body, signal) => apiJson(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...UI_HEADERS },
    body: JSON.stringify(body),
    signal,
});

function createStreamPool(size, newestFirst) {
    let entries = [];
    let replacing = null;

    const balance = () => {
        const chosen = new Set(newestFirst ? entries.slice(-size) : entries.slice(0, size));
        entries.filter(entry => entry.stop && !chosen.has(entry)).forEach(entry => {
            entry.stop();
            entry.stop = null;
        });
        chosen.forEach(entry => {
            entry.stop ??= entry.open();
        });
    };

    return open => {
        const entry = { open, stop: null };
        entries = [...entries, entry];
        balance();
        return {
            remove: () => {
                entries = entries.filter(other => other !== entry);
                entry.stop?.();
                entry.stop = null;
                clearTimeout(replacing);
                replacing = setTimeout(balance, REPLACE_STREAM_DELAY_MS);
            },
            yield: () => {
                if (entries.length <= size) return;
                entries = [...entries.filter(other => other !== entry), entry];
                balance();
            },
        };
    };
}

const addPageStream = createStreamPool(MAX_PAGE_STREAMS, true);
const addLiveStream = createStreamPool(MAX_LIVE_STREAMS, false);
const liveFeeds = new Map();

function openLiveFeed({ contributionId, context, shell }, key) {
    const feed = { listeners: new Set(), failures: 0, stream: null, closing: null };
    feed.stream = addLiveStream(() => openEventStream(contributionUrl('subscribeLiveWithContext', contributionId, { key }), {
        method: 'POST',
        headers: UI_HEADERS,
        body: context,
        onAuthLost: () => shell.authLost(),
        onMessage: ({ data }) => {
            const update = JSON.parse(data);
            feed.failures = 0;
            feed.listeners.forEach(listener => listener.onUpdate(update));
        },
        onStatus: ({ state }) => {
            if (state === 'open') feed.listeners.forEach(listener => listener.onOpen());
            if (state === 'waiting') feed.failures++;
            if (state === 'failed' || feed.failures >= LIVE_FAILURES_BEFORE_YIELD) {
                feed.failures = 0;
                setTimeout(() => state === 'failed' ? feed.stream.remove() : feed.stream.yield());
            }
        },
    }));
    return feed;
}

function subscribeLive(host, key, listener) {
    const id = JSON.stringify([host.contributionId, key, host.context]);
    const feed = liveFeeds.get(id) ?? openLiveFeed(host, key);
    liveFeeds.set(id, feed);
    clearTimeout(feed.closing);
    feed.listeners.add(listener);
    return () => {
        feed.listeners.delete(listener);
        if (feed.listeners.size) return;
        feed.closing = setTimeout(() => {
            liveFeeds.delete(id);
            feed.stream.remove();
        }, LIVE_LINGER_MS);
    };
}

const withConfirmText = (action, confirmText) =>
    (action.type === 'invoke' || action.type === 'intake') && !action.confirmText ? { ...action, confirmText } : action;

function Choices({ items, onChoose }) {
    return html`
        <div class="ui-choices">
            ${items.map((item, i) => html`
                <button key=${item.id ?? i} type="button" class=${`ui-item ui-clickable ui-tone-${(item.tone ?? 'DEFAULT').toLowerCase()}`}
                    disabled=${item.enabled === false} onClick=${() => onChoose(item.action)}>
                    <${Visual} icon=${item.icon} />
                    <span class="ui-item-text">
                        <span class="ui-item-title">${item.title}</span>
                        ${item.description && html`<span class="ui-secondary">${item.description}</span>`}
                    </span>
                </button>`)}
        </div>`;
}

function OpenLink({ url, close }) {
    const ref = useRef(null);
    useLayoutEffect(() => ref.current.focus(), []);
    return html`
        <p class="dialog-text">This opens in a new tab:</p>
        <p class="dialog-text ui-secondary">${url}</p>
        <div class="actions">
            <a ref=${ref} class="btn primary ui-btn" href=${url} target="_blank" rel="noopener noreferrer" onClick=${() => setTimeout(close)}>Open link</a>
        </div>`;
}

class UiHost {
    disposed = false;
    #forms = new Map();
    #mountedForms = new Set();

    constructor(contributionId, context, shell, refresh) {
        this.contributionId = contributionId;
        this.context = context;
        this.shell = shell;
        this.refresh = refresh;
    }

    form({ id, submit }) {
        const key = JSON.stringify([submit.contributionId, id]);
        if (!this.#forms.has(key)) this.#forms.set(key, new FormState());
        return this.#forms.get(key);
    }

    mountForm(form) {
        this.#mountedForms.add(form);
        return () => this.#mountedForms.delete(form);
    }

    formOf({ formId }, enclosing) {
        if (!formId) return null;
        if (enclosing?.component.id === formId) return enclosing;
        return [...this.#mountedForms].find(form => form.component.id === formId) ?? null;
    }

    subscribeLive(key, listener) {
        return subscribeLive(this, key, listener);
    }

    search(key, query, signal) {
        return this.request(contributionUrl('search', this.contributionId, { key, query }), this.context, signal);
    }

    async request(url, body, signal) {
        try {
            return await post(url, body, signal);
        } catch (e) {
            if (e.status === 401) this.shell.authLost();
            throw e;
        }
    }

    async dispatch(action, { form = null, control = null } = {}) {
        if (!Object.hasOwn(ACTIONS, action.type)) {
            this.shell.toast(APPS_ONLY, true);
            return;
        }
        try {
            await ACTIONS[action.type](this, action, { form, control });
        } catch (e) {
            if (e.status !== 401) this.shell.toast(e.message || 'The server could not be reached.', true);
        }
    }

    async confirmed({ confirmText }, control) {
        if (!confirmText?.trim()) return true;
        const answer = await this.shell.confirm({ message: confirmText, confirmLabel: 'Confirm', danger: control?.danger ?? false });
        return answer && !this.disposed;
    }

    choose(title, items) {
        const dialog = this.shell.dialog({
            title,
            render: () => html`
                <${Choices} items=${items} onChoose=${action => {
                    dialog.close();
                    this.dispatch(action);
                }} />`,
        });
    }
}

async function runInvoke(host, action, { form: enclosing, control }) {
    if (!await host.confirmed(action, control)) return;
    const { contributionId, actionId, params = {} } = action;
    const form = host.formOf(action, enclosing);
    const submitted = form?.snapshot();
    const submit = form?.component.submit;
    const isSubmit = submit?.contributionId === contributionId && submit.actionId === actionId;
    control?.setBusy(true);
    form?.setBusy(true);
    let result;
    try {
        result = await host.request(contributionUrl('invoke', contributionId, { actionId }), {
            values: { ...params, ...submitted?.values },
            context: host.context,
        });
        const { status, message, fieldErrors = {}, refresh = false } = result;
        const invalid = status === 'VALIDATION_ERROR';
        const unseen = form ? form.setErrors(invalid ? fieldErrors : {}) : Object.values(fieldErrors);
        const text = [...new Set([message, ...unseen])].filter(Boolean).join('\n');
        if (text) host.shell.toast(text, status !== 'OK');
        else if (status === 'UNAUTHORIZED') host.shell.toast('You are not allowed to do this.', true);
        else if (status !== 'OK' && !Object.keys(fieldErrors).length) host.shell.toast('The action failed.', true);
        if (refresh && !host.disposed) {
            const refreshed = await host.refresh().catch(() => false);
            if (refreshed && isSubmit && status === 'OK') form.adopt(submitted);
        }
    } finally {
        control?.setBusy(false);
        form?.setBusy(false);
    }
    if (result.next && !host.disposed) await host.dispatch(result.next, { form: enclosing, control });
}

async function runIntake(host, action, { control }) {
    if (!await host.confirmed(action, control)) return;
    const query = action.resolverId ? `?${new URLSearchParams({ resolverId: action.resolverId })}` : '';
    control?.setBusy(true);
    let result;
    try {
        result = await host.request(`/ui/intake${query}`, action.items);
    } finally {
        control?.setBusy(false);
    }
    const { status, message, handlers = [], next } = result;
    const choosing = status === 'NEEDS_CHOICE' && handlers.length > 0;
    if (message) host.shell.toast(message, status !== 'OK' && !choosing);
    else if (status === 'UNAUTHORIZED') host.shell.toast('You are not allowed to do this.', true);
    else if (status !== 'OK' && !choosing) host.shell.toast('The server can\'t do anything with this.', true);
    if (host.disposed) return;
    if (choosing) {
        host.choose('Choose an action', handlers.map(handler => ({
            ...handler,
            action: withConfirmText(handler.action, handler.confirmText),
        })));
    }
    if (next) await host.dispatch(next, { control });
}

function runOpenMenu(host, action, { control }) {
    if (control) control.openMenu(action);
    else host.choose(action.title ?? 'Choose an action', (action.items ?? []).map(item => ({ ...item, title: item.label })));
}

function runOpenPage(host, { pageId, params = {}, modal = false }) {
    const { shell } = host;
    const isCurrent = !modal && shell.pageHref(pageId, params) === location.pathname + location.hash;
    shell.navigate(pageId, params, { modal });
    if (isCurrent) return host.refresh();
    return undefined;
}

function runOpenUrl({ shell }, action) {
    const url = safeUrl(action.url);
    if (!url) {
        shell.toast('This link can\'t be opened in the browser.', true);
        return;
    }
    shell.dialog({ title: 'Open link', render: ({ close }) => html`<${OpenLink} url=${url} close=${close} />` });
}

const runAppOnly = ({ shell }) => shell.toast(APPS_ONLY);

const runDismissKeyboard = () => document.activeElement?.blur();

const runRefresh = host => host.refresh();

const ACTIONS = {
    openMenu: runOpenMenu,
    invoke: runInvoke,
    openEntity: runAppOnly,
    openPage: runOpenPage,
    intake: runIntake,
    dismissKeyboard: runDismissKeyboard,
    openUrl: runOpenUrl,
    openNative: runAppOnly,
    refresh: runRefresh,
};

function useUiHost(contributionId, context, shell, refresh) {
    const current = useRef(null);
    current.current = refresh;
    const host = useMemo(() => new UiHost(contributionId, context, shell, () => current.current()), [contributionId, context, shell]);
    useEffect(() => {
        host.disposed = false;
        return () => {
            host.disposed = true;
        };
    }, [host]);
    return host;
}

const ENTRIES = {
    listItem: item => item,
    tile: tile => tile,
    button: button => ({ ...button, title: button.label, danger: button.style === 'DESTRUCTIVE' }),
};

const entryOf = root => Object.hasOwn(ENTRIES, root.type) ? ENTRIES[root.type](root) : null;

function NavItem({ item: { contributionId, title, root }, activePageId }) {
    const entry = entryOf(root);
    if (!entry) {
        const reveal = () => document.getElementById(`ui-slot-${contributionId}`)?.scrollIntoView();
        return html`<a class="nav-link" href=${START_HREF} onClick=${reveal}>${title ?? contributionId}</a>`;
    }
    return html`
        <${Activator} class="nav-link ui-nav-link" action=${entry.action} enabled=${entry.enabled} danger=${entry.danger}
            current=${entry.action?.type === 'openPage' && entry.action.pageId === activePageId}>
            <${Visual} icon=${entry.icon} image=${entry.image} size=${18} imageSize=${20} /><span>${entry.title}</span>
        <//>`;
}

function StartItem({ item: { contributionId, root } }) {
    const entry = entryOf(root);
    return html`
        <div id=${`ui-slot-${contributionId}`}>
            ${entry ? html`
                <${Activator} class=${`card ui-item ui-entry${entry.action ? ' ui-clickable' : ''}`} action=${entry.action} enabled=${entry.enabled} danger=${entry.danger}>
                    <${Visual} icon=${entry.icon} image=${entry.image} />
                    <span class="ui-item-text">
                        <span class="ui-item-title">${entry.title}</span>
                        ${entry.subtitle && html`<span class="ui-secondary">${entry.subtitle}</span>`}
                    </span>
                    ${entry.trailing && html`<span class="ui-secondary">${entry.trailing}</span>`}
                    ${entry.action && html`<${ControlIcon} name="forward" />`}
                <//>` : html`<${Node} component=${root} />`}
        </div>`;
}

const SLOT_CONTEXT = {};

function SlotItem({ item, variant, activePageId, shell }) {
    const refresh = async () => {
        await shell.refreshSlots();
        return true;
    };
    const host = useUiHost(item.contributionId, SLOT_CONTEXT, shell, refresh);
    return html`
        <${HostContext.Provider} value=${host}>
            ${variant === 'nav' ? html`<${NavItem} item=${item} activePageId=${activePageId} />` : html`<${StartItem} item=${item} />`}
        <//>`;
}

export function SlotItems({ items, variant, activePageId, shell }) {
    return html`
        <div class=${variant === 'nav' ? 'nav-links' : 'ui-slot'}>
            ${items.map(item => html`
                <${SlotItem} key=${item.contributionId} item=${item} variant=${variant} activePageId=${activePageId} shell=${shell} />`)}
        </div>`;
}

const isRefusal = error => error?.status >= 400 && error.status < 500 && error.status !== 408 && error.status !== 429;

function followPage({ pageId, context, shell, show }) {
    let closed = false;
    let stream = null;
    let revision = -1;
    let streaming = false;
    let requested = 0;
    let applied = 0;
    let waits = 0;
    let received = false;

    const apply = render => {
        revision = render.revision ?? 0;
        show({ render, error: null, offline: false });
    };

    const openStream = () => openEventStream(contributionUrl('subscribeWithContext', pageId), {
        method: 'POST',
        headers: UI_HEADERS,
        body: context,
        onAuthLost: () => shell.authLost(),
        onMessage: ({ data }) => {
            const render = JSON.parse(data);
            const first = !streaming;
            const older = (render.revision ?? 0) < revision;
            streaming = true;
            received = true;
            waits = 0;
            if (older && !first) return;
            apply(render);
            if (older) load().catch(() => {});
        },
        onStatus: ({ state }) => {
            if (state === 'open') received = false;
            else streaming = false;
            if (state !== 'waiting' && state !== 'failed') return;
            if (++waits > 1) show({ offline: true });
            if (!received) load().catch(() => {});
        },
    });

    async function load() {
        const request = ++requested;
        try {
            const render = await post(contributionUrl('render', pageId), context);
            if (closed) return false;
            if (streaming ? (render.revision ?? 0) >= revision : request > applied) {
                applied = request;
                apply(render);
            }
            stream ??= addPageStream(() => {
                const stop = openStream();
                return () => {
                    streaming = false;
                    stop();
                };
            });
            return true;
        } catch (error) {
            if (closed) return false;
            if (error.status === 401) {
                shell.authLost();
                return false;
            }
            if (isRefusal(error)) {
                stream?.remove();
                stream = null;
                show({ render: null, error });
            } else {
                show({ error });
            }
            throw error;
        }
    }

    return {
        load,
        close: () => {
            closed = true;
            stream?.remove();
        },
    };
}

function usePage(pageId, context, shell) {
    const [page, setPage] = useState({ render: null, error: null, offline: false });
    const follower = useRef(null);

    useEffect(() => {
        setPage({ render: null, error: null, offline: false });
        const own = followPage({ pageId, context, shell, show: change => setPage(shown => ({ ...shown, ...change })) });
        follower.current = own;
        own.load().catch(() => {});
        return () => own.close();
    }, [pageId, context, shell]);

    return [page, () => follower.current.load()];
}

function PageBody({ page: { render, error, offline }, onRetry }) {
    if (!render && error) {
        return html`
            <div class="errbox" role="alert">${error.message || 'Could not load this content.'}</div>
            <div><button type="button" class="btn" onClick=${onRetry}>Try again</button></div>`;
    }
    if (!render) return html`<div class="muted" role="status">Loading…</div>`;
    return html`
        ${offline && html`<div class="notice" role="status">The connection to the server was lost. Trying again…</div>`}
        <div class="ui-page" key="page"><${Node} component=${render.root} /></div>`;
}

export function UiPage({ pageId, params, modal, onTitle, shell }) {
    const contextKey = JSON.stringify({ params: params ?? {} });
    const context = useMemo(() => JSON.parse(contextKey), [contextKey]);
    const [page, load] = usePage(pageId, context, shell);
    const host = useUiHost(pageId, context, shell, load);
    const { render, error } = page;
    const title = render ? render.title ?? pageId : error ? 'Page not available' : null;
    const toolbar = render?.toolbar ?? [];

    useEffect(() => {
        if (title !== null) onTitle(title);
    }, [title, onTitle]);

    return html`
        <${HostContext.Provider} value=${host}>
            ${(!modal || toolbar.length > 0) && html`
                <div class="ui-page-head" key="head">
                    ${!modal && html`<h1 class="page-title">${title ?? 'Loading…'}</h1>`}
                    ${toolbar.length > 0 && html`
                        <div class="ui-toolbar">${toolbar.map((item, i) => html`<${Node} key=${`${item.type}:${i}`} component=${item} />`)}</div>`}
                </div>`}
            <${PageBody} key="body" page=${page} onRetry=${() => load().catch(() => {})} />
        <//>`;
}
