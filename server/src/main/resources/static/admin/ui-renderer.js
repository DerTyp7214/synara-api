import {
    html, createContext, useCallback, useContext, useEffect, useLayoutEffect, useReducer, useRef, useState,
} from '../vendor/preact-htm.js';
import { ControlIcon, NamedIcon } from './icons.js';

const SEARCH_DEBOUNCE_MS = 250;
const MENU_MARGIN = 8;
const MENU_GAP = 4;
const LOG_FOLLOW_DISTANCE = 24;
const LOG_OVERLAP_LINES = 20;
const MAX_LOG_LINES = 500;
const UNSUPPORTED = 'This element can\'t be shown in the browser.';
const REQUIRED = 'Fill in this field.';
const FIELD_TYPES = new Set(['textField', 'fileField', 'searchField', 'numberField', 'switch', 'select']);
const LINK_PROTOCOLS = new Set(['http:', 'https:']);
const BLURHASH_DIGITS = '0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz#$%*+,-.:;=?@[]^_{|}~';

export const HostContext = createContext(null);
const FormContext = createContext(null);

export function safeUrl(url) {
    try {
        const parsed = new URL(url);
        return LINK_PROTOCOLS.has(parsed.protocol) ? parsed.href : null;
    } catch (e) {
        return null;
    }
}

function serverValue(field) {
    switch (field.type) {
        case 'numberField':
            return { number: field.value ?? null };
        case 'switch':
            return { flag: field.value ?? false };
        case 'searchField':
            return { text: field.value?.value ?? '' };
        default:
            return { text: field.secret ? '' : field.value ?? '' };
    }
}

function collectFields(node, fields) {
    if (!node || node.type === 'form') return fields;
    if (FIELD_TYPES.has(node.type)) fields.set(node.key, node);
    [...(node.children ?? []), ...(node.actions ?? []), node.child, node.fallback].forEach(child => collectFields(child, fields));
    return fields;
}

export class FormState {
    component = null;
    busy = false;
    #edits = new Map();
    #errors = new Map();
    #mounted = new Map();
    #listeners = new Set();

    subscribe(listener) {
        this.#listeners.add(listener);
        return () => this.#listeners.delete(listener);
    }

    #changed() {
        this.#listeners.forEach(listener => listener());
    }

    mount(field, focus) {
        this.#mounted.set(field.key, { field, focus });
    }

    unmount(key, focus) {
        if (this.#mounted.get(key)?.focus === focus) this.#mounted.delete(key);
    }

    value(field) {
        return this.#edits.get(field.key)?.value ?? serverValue(field);
    }

    note(field) {
        return this.#edits.get(field.key)?.note;
    }

    error(field) {
        return this.#errors.get(field.key) ?? (this.#edits.has(field.key) ? null : field.error ?? null);
    }

    set(key, value, note) {
        this.#edits.set(key, { value, note });
        this.#errors.delete(key);
        this.#changed();
    }

    setError(key, message) {
        this.#errors.set(key, message);
        this.#changed();
    }

    setErrors(errors) {
        this.#errors = new Map(Object.entries(errors));
        this.#changed();
        const shown = [...this.#fields().keys()].filter(key => this.#errors.has(key) && this.#mounted.has(key));
        this.#mounted.get(shown[0])?.focus();
        return [...this.#errors].filter(([key]) => !this.#mounted.has(key)).map(([, message]) => message);
    }

    setBusy(busy) {
        this.busy = busy;
        this.#changed();
    }

    reset() {
        this.#edits.clear();
        this.#errors.clear();
        this.#changed();
    }

    #fields() {
        const fields = new Map();
        (this.component?.children ?? []).forEach(child => collectFields(child, fields));
        this.#mounted.forEach(({ field }, key) => fields.set(key, field));
        return fields;
    }

    missing() {
        return Object.fromEntries([...this.#mounted].filter(([, { field }]) => {
            const value = this.value(field);
            return field.required && field.enabled !== false && !value.text?.trim() && value.number == null;
        }).map(([key]) => [key, REQUIRED]));
    }

    snapshot() {
        const values = Object.fromEntries([...this.#fields()].map(([key, field]) => [key, this.value(field)]));
        return { values, edits: new Map(this.#edits) };
    }

    adopt({ edits }) {
        edits.forEach((edit, key) => {
            if (this.#edits.get(key) === edit) this.#edits.delete(key);
        });
        this.#changed();
    }
}

function useFormUpdates(form) {
    const [, update] = useReducer(count => count + 1, 0);
    useLayoutEffect(() => form.subscribe(update), [form]);
}

let lastId = 0;

function useDomId() {
    const id = useRef(null);
    id.current ??= `ui-${++lastId}`;
    return id.current;
}

const toneClass = tone => `ui-tone-${(tone ?? 'DEFAULT').toLowerCase()}`;
const gapClass = size => `ui-gap-${(size ?? 'MEDIUM').toLowerCase()}`;
const alignClass = align => `ui-align-${align.toLowerCase().replace('_', '-')}`;

const imageUrl = (imageId, size) => `/image/imageData/${encodeURIComponent(imageId)}?size=${size}`;

function averageColor(blurHash) {
    if (!blurHash || blurHash.length < 6) return null;
    const color = [...blurHash.slice(2, 6)].reduce((value, digit) => value * 83 + BLURHASH_DIGITS.indexOf(digit), 0);
    return Number.isInteger(color) && color >= 0 && color <= 0xffffff ? `#${color.toString(16).padStart(6, '0')}` : null;
}

function Picture({ src, size, rounded, blurHash, large }) {
    const [failed, setFailed] = useState(false);
    useEffect(() => setFailed(false), [src]);
    return html`
        <span class=${`ui-picture${rounded ? ' ui-round' : ''}${large ? ' ui-picture-large' : ''}`}
            style=${{ width: `${size}px`, backgroundColor: averageColor(blurHash) ?? undefined }}>
            ${src && !failed && html`
                <img src=${src} alt="" loading="lazy" decoding="async" referrerpolicy="no-referrer" onError=${() => setFailed(true)} />`}
        </span>`;
}

function IconView({ icon, size = 20 }) {
    if (icon.type === 'url') return html`<${Picture} src=${safeUrl(icon.url)} size=${size} />`;
    if (icon.type === 'image') return html`<${Picture} src=${imageUrl(icon.imageId, 96)} size=${size} />`;
    return html`<${NamedIcon} name=${icon.name} size=${size} />`;
}

export function Visual({ icon, image, size = 24, imageSize = 40 }) {
    if (image) {
        return html`<${Picture} src=${imageUrl(image.imageId, 96)} size=${imageSize} rounded=${image.rounded ?? true} blurHash=${image.blurHash} />`;
    }
    return icon ? html`<${IconView} icon=${icon} size=${size} />` : null;
}

function Menu({ menu, anchor, onClose, onChoose }) {
    const ref = useRef(null);
    const titleId = useDomId();
    const [stack, setStack] = useState([menu]);
    const current = stack.at(-1);

    const place = useCallback(() => {
        const element = ref.current;
        if (!element || !anchor.current) return;
        element.style.maxHeight = '';
        const from = anchor.current.getBoundingClientRect();
        const { width, height } = element.getBoundingClientRect();
        const viewWidth = document.documentElement.clientWidth;
        const below = window.innerHeight - from.bottom - MENU_GAP - MENU_MARGIN;
        const above = from.top - MENU_GAP - MENU_MARGIN;
        const under = height <= below || below >= above;
        const shown = Math.min(height, Math.max(under ? below : above, 120));
        const start = from.left + from.width / 2 > viewWidth / 2 ? from.right - width : from.left;
        const top = under ? from.bottom + MENU_GAP : from.top - MENU_GAP - shown;
        element.style.maxHeight = `${shown}px`;
        element.style.left = `${Math.max(MENU_MARGIN, Math.min(start, viewWidth - width - MENU_MARGIN))}px`;
        element.style.top = `${Math.max(MENU_MARGIN, Math.min(top, window.innerHeight - shown - MENU_MARGIN))}px`;
    }, [anchor]);

    const entries = () => [...ref.current.querySelectorAll('[role=menuitem]')];

    useLayoutEffect(() => {
        const element = ref.current;
        if (element.showPopover && !element.matches(':popover-open')) element.showPopover();
        place();
        entries()[stack.length > 1 && current.items?.length ? 1 : 0]?.focus({ preventScroll: true });
    }, [current]);

    useEffect(() => {
        const onPointerDown = e => {
            if (!ref.current?.contains(e.target) && !anchor.current?.contains(e.target)) onClose(false);
        };
        document.addEventListener('pointerdown', onPointerDown, true);
        window.addEventListener('resize', place);
        window.addEventListener('scroll', place, true);
        return () => {
            document.removeEventListener('pointerdown', onPointerDown, true);
            window.removeEventListener('resize', place);
            window.removeEventListener('scroll', place, true);
        };
    }, []);

    const back = () => setStack(open => open.slice(0, -1));

    const choose = item => {
        if (item.enabled === false) return;
        if (item.action.type === 'openMenu') {
            setStack(open => [...open, item.action]);
            return;
        }
        onClose(true);
        onChoose(item.action);
    };

    const onKeyDown = e => {
        const items = entries();
        const index = items.indexOf(document.activeElement);
        const focus = to => items[(to + items.length) % items.length]?.focus();
        const submenu = document.activeElement?.getAttribute('aria-haspopup') === 'menu';
        if (e.key === 'ArrowDown') focus(index + 1);
        else if (e.key === 'ArrowUp') focus(index < 0 ? -1 : index - 1);
        else if (e.key === 'Home') focus(0);
        else if (e.key === 'End') focus(-1);
        else if (e.key === 'ArrowRight' && submenu) document.activeElement.click();
        else if (e.key === 'ArrowLeft' && stack.length > 1) back();
        else if (e.key === 'Escape') stack.length > 1 ? back() : onClose(true);
        else if (e.key === 'Tab') onClose(true);
        else if (e.key === ' ' && document.activeElement?.tagName === 'A') document.activeElement.click();
        else return;
        e.preventDefault();
        e.stopPropagation();
    };

    return html`
        <div ref=${ref} class="ui-menu" popover="manual" role="menu" tabindex="-1" onKeyDown=${onKeyDown}
            onClick=${e => e.stopPropagation()} aria-labelledby=${current.title ? titleId : undefined}>
            ${current.title && html`<div class="ui-menu-title" id=${titleId} role="presentation">${current.title}</div>`}
            ${stack.length > 1 && html`
                <button key="back" type="button" role="menuitem" class="ui-menu-item ui-tone-muted" onClick=${back}>
                    <${ControlIcon} name="back" size=${18} /><span>Back</span>
                </button>`}
            ${(current.items ?? []).map((item, i) => {
                const content = html`
                    ${item.icon && html`<${IconView} icon=${item.icon} size=${18} />`}<span class="ui-menu-label">${item.label}</span>
                    ${item.action.type === 'openMenu' && html`<${ControlIcon} name="forward" size=${16} />`}`;
                const className = `ui-menu-item ${toneClass(item.tone)}`;
                const key = `${stack.length}:${item.id ?? i}`;
                const url = item.enabled !== false && item.action.type === 'openUrl' ? safeUrl(item.action.url) : null;
                return url ? html`
                    <a key=${key} role="menuitem" tabindex="-1" class=${className} href=${url} target="_blank" rel="noopener noreferrer"
                        onClick=${() => setTimeout(() => onClose(true))}>${content}</a>` : html`
                    <button key=${key} type="button" role="menuitem" tabindex="-1" class=${className}
                        aria-disabled=${item.enabled === false ? 'true' : undefined}
                        aria-haspopup=${item.action.type === 'openMenu' ? 'menu' : undefined} onClick=${() => choose(item)}>${content}</button>`;
            })}
        </div>`;
}

function useControl(form, danger = false) {
    const host = useContext(HostContext);
    const ref = useRef(null);
    const running = useRef(false);
    const [busy, showBusy] = useState(false);
    const [menu, setMenu] = useState(null);

    const setBusy = value => {
        running.current = value;
        showBusy(value);
    };
    const closeMenu = useCallback(returnFocus => {
        setMenu(null);
        if (returnFocus) ref.current?.focus();
    }, []);
    const run = action => {
        if (running.current) return;
        if (action.type === 'openMenu') setMenu(open => open ? null : action);
        else host.dispatch(action, { form, control: { openMenu: setMenu, setBusy, danger } });
    };

    return {
        ref,
        busy,
        run,
        menuOpen: menu !== null,
        menuNode: menu && html`<${Menu} menu=${menu} anchor=${ref} onClose=${closeMenu} onChoose=${run} />`,
    };
}

export function Activator({ action, enabled = true, danger = false, current = false, label, children, ...rest }) {
    const host = useContext(HostContext);
    const form = useContext(FormContext);
    const { ref, busy, run, menuOpen, menuNode } = useControl(form, danger);

    if (!action) return html`<div class=${rest.class}>${children}</div>`;

    const url = enabled && action.type === 'openUrl' ? safeUrl(action.url) : null;
    if (url) {
        return html`<a class=${rest.class} href=${url} target="_blank" rel="noopener noreferrer" aria-label=${label}>${children}</a>`;
    }
    if (enabled && action.type === 'openPage' && !action.modal) {
        const onClick = e => {
            if (e.button || e.ctrlKey || e.metaKey || e.shiftKey || e.altKey) return;
            e.preventDefault();
            run(action);
        };
        return html`
            <a class=${rest.class} href=${host.shell.pageHref(action.pageId, action.params ?? {})} aria-label=${label}
                aria-current=${current ? 'page' : undefined} onClick=${onClick}>${children}</a>`;
    }
    return html`
        <button ref=${ref} type="button" class=${`${rest.class}${busy ? ' ui-busy' : ''}`} disabled=${!enabled} aria-label=${label}
            aria-disabled=${busy ? 'true' : undefined} aria-busy=${busy ? 'true' : undefined}
            aria-haspopup=${action.type === 'openMenu' ? 'menu' : action.type === 'openPage' ? 'dialog' : undefined}
            aria-expanded=${action.type === 'openMenu' ? String(menuOpen) : undefined} onClick=${() => run(action)}>${children}</button>
        ${menuNode}`;
}

function childKeys(children) {
    const seen = new Map();
    return children.map(child => {
        const id = child?.type === 'form' ? child.id : child?.key ?? '';
        const base = `${child?.type}:${id}`;
        const count = seen.get(base) ?? 0;
        seen.set(base, count + 1);
        return `${base}:${count}`;
    });
}

function Nodes({ nodes }) {
    const keys = childKeys(nodes);
    return nodes.map((node, i) => html`<${Node} key=${keys[i]} component=${node} />`);
}

function WeightedNodes({ nodes, weights, basis }) {
    if (!weights) return html`<${Nodes} nodes=${nodes} />`;
    const keys = childKeys(nodes);
    return nodes.map((node, i) => {
        const weight = weights[i] ?? 0;
        return html`<div key=${keys[i]} class="ui-cell" style=${{ flex: weight > 0 ? `${weight} 1 ${basis}` : 'none' }}><${Node} component=${node} /></div>`;
    });
}

function Column({ component: { children = [], spacing, align = 'STRETCH', weights } }) {
    return html`
        <div class=${`ui-column ${gapClass(spacing)} ${alignClass(align)}`}>
            <${WeightedNodes} nodes=${children} weights=${weights} basis="auto" />
        </div>`;
}

function Row({ component: { children = [], spacing, align = 'CENTER', weights } }) {
    return html`
        <div class=${`ui-row ${gapClass(spacing)} ${alignClass(align)}`}>
            <${WeightedNodes} nodes=${children} weights=${weights} basis="180px" />
        </div>`;
}

function Grid({ component: { children = [], columns = 2, spacing } }) {
    return html`<div class=${`ui-grid ${gapClass(spacing)}`} style=${{ '--ui-columns': Math.max(1, columns) }}><${Nodes} nodes=${children} /></div>`;
}

function Card({ component: { children = [], title, subtitle, icon, image, tone, actions = [] } }) {
    return html`
        <div class=${`card ui-card ui-surface ${toneClass(tone)}`}>
            ${(title || subtitle || icon || image) && html`
                <div class="ui-head">
                    <${Visual} icon=${icon} image=${image} />
                    <div class="ui-head-text">
                        ${title && html`<h3>${title}</h3>`}
                        ${subtitle && html`<div class="ui-secondary">${subtitle}</div>`}
                    </div>
                </div>`}
            <${Nodes} nodes=${children} />
            ${actions.length > 0 && html`<div class="ui-actions"><${Nodes} nodes=${actions} /></div>`}
        </div>`;
}

function Section({ component: { children = [], title, collapsible = false, collapsed = false } }) {
    const [closed, setClosed] = useState(collapsed);
    const id = useDomId();
    const open = !collapsible || !closed;
    return html`
        <section class="ui-section" aria-labelledby=${id}>
            <h2 id=${id}>
                ${collapsible ? html`
                    <button type="button" class="ui-section-toggle" aria-expanded=${String(open)} onClick=${() => setClosed(!closed)}>
                        <span>${title}</span><${ControlIcon} name="down" />
                    </button>` : title}
            </h2>
            ${open && html`<${Nodes} nodes=${children} />`}
        </section>`;
}

function Form({ component }) {
    const host = useContext(HostContext);
    const form = host.form(component);
    form.component = component;
    useFormUpdates(form);
    const { ref, busy, run, menuNode } = useControl(form);
    const { id, children = [], submit, submitLabel, cancelLabel, actions = [] } = component;

    useEffect(() => host.mountForm(form), [host, form]);

    const onSubmit = e => {
        e.preventDefault();
        e.stopPropagation();
        if (form.busy) return;
        const missing = form.missing();
        if (Object.keys(missing).length) form.setErrors(missing);
        else run({ ...submit, type: 'invoke' });
    };

    return html`
        <${FormContext.Provider} value=${form}>
            <form class="ui-form" novalidate data-form=${id} aria-busy=${form.busy ? 'true' : undefined} onSubmit=${onSubmit}>
                <${Nodes} nodes=${children} />
                <div class="ui-actions">
                    ${cancelLabel && html`<button type="button" class="btn ui-btn-text" disabled=${form.busy} onClick=${() => form.reset()}>${cancelLabel}</button>`}
                    <${Nodes} nodes=${actions} />
                    <button ref=${ref} type="submit" class=${`btn primary ui-btn${busy ? ' ui-busy' : ''}`} aria-disabled=${form.busy ? 'true' : undefined}>
                        ${busy && html`<span class="ui-spinner" aria-hidden="true"></span>`}${submitLabel}
                    </button>
                    ${menuNode}
                </div>
            </form>
        <//>`;
}

const TEXT_TAGS = { TITLE: 'h2', SUBTITLE: 'h3', BODY: 'p', CAPTION: 'p', CODE: 'pre' };

function Text({ component: { text, style = 'BODY', tone, emphasis = 'MEDIUM' } }) {
    return html`<${TEXT_TAGS[style] ?? 'p'} class=${`ui-text ui-text-${style.toLowerCase()} ${toneClass(tone)} ui-emphasis-${emphasis.toLowerCase()}`}>${text}<//>`;
}

const StandaloneIcon = ({ component: { icon, tone } }) => html`
    <span class=${`ui-icon ${toneClass(tone)}`}><${IconView} icon=${icon} size=${24} /></span>`;

function Image({ component: { imageId, url, rounded } }) {
    const src = imageId ? imageUrl(imageId, 320) : safeUrl(url);
    return src ? html`<${Picture} src=${src} size=${160} rounded=${rounded} large=${true} />` : null;
}

const Badge = ({ component: { text, tone, icon } }) => html`
    <span class=${`ui-badge ui-surface ${toneClass(tone)}`}>${icon && html`<${IconView} icon=${icon} size=${14} />`}${text}</span>`;

const Stat = ({ component: { label, value, unit, icon, tone } }) => html`
    <div class="ui-stat">
        <div class="ui-stat-label">${icon && html`<${IconView} icon=${icon} size=${16} />`}${label}</div>
        <div class=${`ui-stat-value ${toneClass(tone)}`}>${value}${unit && html`<small> ${unit}</small>`}</div>
    </div>`;

function Progress({ component: { value, label } }) {
    const known = value !== null && value !== undefined;
    const percent = known ? Math.round(Math.min(Math.max(value, 0), 1) * 100) : undefined;
    return html`
        <div class="ui-progress">
            ${label && html`<div class="ui-secondary">${label}</div>`}
            <div class=${`ui-progress-track${known ? '' : ' ui-indeterminate'}`} role="progressbar" aria-label=${label ?? 'Progress'}
                aria-valuemin="0" aria-valuemax="100" aria-valuenow=${percent}>
                <div style=${known ? { width: `${percent}%` } : undefined}></div>
            </div>
        </div>`;
}

const Tile = ({ component: { title, subtitle, icon, action, tone } }) => html`
    <${Activator} class=${`card ui-tile ui-surface ${toneClass(tone)}`} action=${action}>
        ${icon && html`<${IconView} icon=${icon} size=${24} />`}
        <span class="ui-item-title">${title}</span>
        ${subtitle && html`<span class="ui-secondary">${subtitle}</span>`}
    <//>`;

const BUTTON_CLASSES = { PRIMARY: 'primary', SECONDARY: '', DESTRUCTIVE: 'danger', TEXT: 'ui-btn-text' };

const Button = ({ component: { label, action, style = 'SECONDARY', icon, enabled = true } }) => html`
    <${Activator} class=${`btn ui-btn ${BUTTON_CLASSES[style] ?? ''}`} action=${action} enabled=${enabled} danger=${style === 'DESTRUCTIVE'}>
        ${icon && html`<${IconView} icon=${icon} size=${18} />`}${label}
    <//>`;

const ListItem = ({ component: { title, subtitle, icon, image, trailing, action } }) => html`
    <${Activator} class=${`ui-item${action ? ' ui-clickable' : ''}`} action=${action}>
        <${Visual} icon=${icon} image=${image} />
        <span class="ui-item-text">
            <span class="ui-item-title">${title}</span>
            ${subtitle && html`<span class="ui-secondary">${subtitle}</span>`}
        </span>
        ${trailing && html`<span class="ui-secondary ui-item-trailing">${trailing}</span>`}
    <//>`;

function TableRow({ cells = [], action }) {
    const onClick = e => {
        if (!e.target.closest('a, button, [role=menu]')) e.currentTarget.querySelector('.ui-row-action')?.click();
    };
    return html`
        <tr class=${action ? 'ui-clickable' : ''} onClick=${action ? onClick : undefined}>
            ${cells.map((cell, i) => html`
                <td key=${i}>${action && i === 0
                    ? html`<${Activator} class="ui-row-action" action=${action} label=${cell.trim() ? undefined : cells.join(' ')}>${cell}<//>`
                    : cell}</td>`)}
        </tr>`;
}

const Table = ({ component: { columns = [], rows = [] } }) => html`
    <div class="ui-table-box">
        <table class="ui-table">
            <thead><tr>${columns.map((column, i) => html`<th key=${i} scope="col">${column}</th>`)}</tr></thead>
            <tbody>${rows.map((row, i) => html`<${TableRow} key=${i} cells=${row.cells} action=${row.action} />`)}</tbody>
        </table>
    </div>`;

const Spacer = ({ component: { size } }) => html`<div class=${`ui-spacer ${gapClass(size)}`}></div>`;

const Divider = () => html`<hr class="ui-divider" />`;

const Fallback = ({ component: { type, text } }) => html`<p class="ui-text ui-text-caption ui-tone-muted">${(type === 'fallback' && text) || UNSUPPORTED}</p>`;

const EmptyState = ({ component: { title, description, icon, actions = [] } }) => html`
    <div class="ui-empty">
        ${icon && html`<span class="ui-empty-icon"><${IconView} icon=${icon} size=${48} /></span>`}
        <h2>${title}</h2>
        ${description && html`<p class="ui-secondary">${description}</p>`}
        ${actions.length > 0 && html`<div class="ui-row ui-gap-small"><${Nodes} nodes=${actions} /></div>`}
    </div>`;

function Log({ component: { lines = [], maxLines = MAX_LOG_LINES, dropped = 0 } }) {
    const ref = useRef(null);
    const following = useRef(true);
    const first = Math.max(0, lines.length - maxLines);
    const shown = lines.slice(first);

    useLayoutEffect(() => {
        if (following.current) ref.current.scrollTop = ref.current.scrollHeight;
    }, [lines]);

    const onScroll = e => {
        const { scrollHeight, scrollTop, clientHeight } = e.currentTarget;
        following.current = scrollHeight - scrollTop - clientHeight <= LOG_FOLLOW_DISTANCE;
    };

    return html`
        <div ref=${ref} class="ui-log mono" role="log" aria-live="off" aria-label="Log" tabindex="0" onScroll=${onScroll}>
            ${shown.map((line, i) => html`<div key=${dropped + first + i}>${line}</div>`)}
        </div>`;
}

function appendLines(log, added) {
    if (log.type !== 'log') return log;
    const lines = [...(log.lines ?? []), ...added];
    const excess = Math.max(0, lines.length - (log.maxLines ?? MAX_LOG_LINES));
    return { ...log, lines: lines.slice(excess), dropped: (log.dropped ?? 0) + excess };
}

function isAhead({ lines = [], dropped = 0 }, base = []) {
    const tail = base.slice(-LOG_OVERLAP_LINES);
    const shortest = dropped ? Math.min(1, tail.length) : tail.length;
    for (let end = lines.length; end >= shortest; end--) {
        const start = end - tail.length;
        if (tail.every((line, i) => start + i < 0 || lines[start + i] === line)) return true;
    }
    return false;
}

function rebase(current, child) {
    if (current.type !== 'log' || child.type !== 'log' || !isAhead(current, child.lines)) return child;
    return { ...child, lines: current.lines, dropped: current.dropped };
}

function Live({ component: { key: liveKey, child } }) {
    const host = useContext(HostContext);
    const [current, setCurrent] = useState(child);
    const served = useRef(null);
    const isLog = useRef(false);
    served.current ??= JSON.stringify(child);
    isLog.current = current.type === 'log';

    useLayoutEffect(() => {
        const next = JSON.stringify(child);
        if (next === served.current) return;
        served.current = next;
        setCurrent(shown => rebase(shown, child));
    }, [child]);

    useEffect(() => host.subscribeLive(liveKey, {
        onOpen: () => {
            if (isLog.current) host.refresh().catch(() => {});
        },
        onUpdate: update => {
            if (update.type === 'replace') setCurrent(update.child);
            else if (update.type === 'appendLines') setCurrent(shown => appendLines(shown, update.lines));
        },
    }), [host, liveKey]);

    return html`<${Node} component=${current} />`;
}

const Native = ({ component: { fallback } }) => fallback ? html`<${Node} component=${fallback} />` : null;

function useField(component) {
    const own = useRef(null);
    const enclosing = useContext(FormContext);
    const form = enclosing ?? (own.current ??= new FormState());
    const input = useRef(null);
    const id = useDomId();
    const focus = useCallback(() => input.current?.focus(), []);
    const { key, enabled = true, helper, required = false } = component;
    useFormUpdates(form);

    useLayoutEffect(() => form.mount(component, focus));
    useLayoutEffect(() => () => form.unmount(key, focus), [form, key]);

    const error = form.error(component);
    const describedBy = [error && `${id}-error`, helper && `${id}-helper`].filter(Boolean).join(' ');
    return {
        id,
        form,
        error,
        value: form.value(component),
        note: form.note(component),
        set: (value, note) => form.set(key, value, note),
        attributes: {
            ref: input,
            id,
            disabled: !enabled,
            'aria-invalid': error ? 'true' : undefined,
            'aria-required': required ? 'true' : undefined,
            'aria-describedby': describedBy || undefined,
        },
    };
}

const Label = ({ id, target = id, component: { label, required } }) => html`
    <label id=${`${id}-label`} for=${target} class="ui-label">${label}${required && html`<span aria-hidden="true"> *</span>`}</label>`;

const Support = ({ id, error, helper }) => html`
    ${error && html`<div id=${`${id}-error`} class="ui-error" role="alert">${error}</div>`}
    ${helper && html`<div id=${`${id}-helper`} class="ui-secondary">${helper}</div>`}`;

const INPUT_MODES = { URL: 'url', EMAIL: 'email', MULTILINE_URLS: 'url' };

function TextField({ component }) {
    const { id, value, error, set, attributes } = useField(component);
    const { secret = false, multiline = false, kind = 'TEXT', placeholder, helper } = component;
    const shared = {
        ...attributes,
        placeholder: placeholder ?? undefined,
        autocomplete: secret ? 'new-password' : 'off',
        spellcheck: secret || kind !== 'TEXT' ? false : undefined,
        autocapitalize: secret || kind !== 'TEXT' ? 'none' : undefined,
        inputmode: INPUT_MODES[kind],
        value: value.text ?? '',
        onInput: e => set({ text: e.currentTarget.value }),
    };
    return html`
        <div class="ui-field">
            <${Label} id=${id} component=${component} />
            ${multiline || kind === 'MULTILINE_URLS'
                ? html`<textarea ...${shared} rows="4" class=${secret ? 'ui-masked' : ''}></textarea>`
                : html`<input ...${shared} type=${secret ? 'password' : 'text'} />`}
            <${Support} id=${id} error=${error} helper=${helper} />
        </div>`;
}

function readBase64(file) {
    return new Promise((resolve, reject) => {
        const reader = new FileReader();
        reader.onload = () => resolve(reader.result.slice(reader.result.indexOf(',') + 1));
        reader.onerror = () => reject(reader.error);
        reader.readAsDataURL(file);
    });
}

function FileField({ component }) {
    const { id, form, value, note, error, set, attributes } = useField(component);
    const { key, accept = [], binary = false, allowPaste = true, secret = false, enabled = true, helper } = component;
    const picker = useRef(null);
    const pasteId = `${id}-paste`;

    const onPick = async e => {
        const input = e.currentTarget;
        const file = input.files[0];
        input.value = '';
        if (!file) return;
        if (accept.length && !accept.some(extension => file.name.toLowerCase().endsWith(extension.toLowerCase()))) {
            form.setError(key, `Choose a file of this type: ${accept.join(', ')}`);
            return;
        }
        try {
            const content = binary ? await readBase64(file) : await file.text();
            set({ text: content }, { fileName: file.name });
        } catch (e) {
            form.setError(key, `The file could not be read: ${e.message}`);
        }
    };

    return html`
        <div class="ui-field" role="group" aria-labelledby=${`${id}-label`}>
            <${Label} id=${id} component=${component} />
            <div class="ui-row ui-gap-small">
                <button ...${attributes} type="button" class="btn ui-btn" aria-labelledby=${`${id}-label ${id}-choose`} aria-invalid=${undefined}
                    aria-required=${undefined} onClick=${() => picker.current.click()}>
                    <${ControlIcon} name="upload" /><span id=${`${id}-choose`}>Choose file</span>
                </button>
                <input ref=${picker} type="file" hidden accept=${accept.join(',') || undefined} onChange=${onPick} />
                <span class="ui-secondary ui-file-name">${note?.fileName ?? 'No file chosen'}</span>
                ${note?.fileName && html`
                    <button type="button" class="ui-icon-button" aria-label="Remove file" disabled=${!enabled} onClick=${() => set({ text: '' })}>
                        <${NamedIcon} name="CLOSE" size=${16} />
                    </button>`}
            </div>
            ${allowPaste && !note?.fileName && html`
                <label class="ui-secondary" for=${pasteId}>${binary ? 'Or paste the content as base64' : 'Or paste the content'}</label>
                <textarea id=${pasteId} rows=${secret ? 2 : 4} class=${`mono${secret ? ' ui-masked' : ''}`} disabled=${!enabled}
                    autocomplete="off" autocapitalize="none" spellcheck=${false} aria-invalid=${error ? 'true' : undefined}
                    aria-describedby=${attributes['aria-describedby']} value=${value.text ?? ''}
                    onInput=${e => set({ text: e.currentTarget.value })}></textarea>`}
            <${Support} id=${id} error=${error} helper=${helper} />
        </div>`;
}

function NumberField({ component }) {
    const { id, value, note, error, set, attributes } = useField(component);
    const { min, max, step, helper } = component;

    const onInput = e => {
        const text = e.currentTarget.value;
        const parsed = text === '' ? NaN : Number(text);
        const number = Number.isFinite(parsed) ? Math.min(Math.max(parsed, min ?? -Infinity), max ?? Infinity) : null;
        set({ number }, { text });
    };
    const onBlur = () => {
        if (note && value.number !== null) set(value, { text: String(value.number) });
    };

    return html`
        <div class="ui-field">
            <${Label} id=${id} component=${component} />
            <input ...${attributes} type="number" inputmode=${step && step % 1 === 0 && !(min < 0) ? 'numeric' : 'decimal'}
                min=${min ?? undefined} max=${max ?? undefined} step=${step ?? 'any'}
                value=${note?.text ?? value.number ?? ''} onInput=${onInput} onBlur=${onBlur} />
            <${Support} id=${id} error=${error} helper=${helper} />
        </div>`;
}

function Switch({ component }) {
    const { id, value, error, set, attributes } = useField(component);
    return html`
        <div class="ui-field">
            <div class="ui-switch">
                <${Label} id=${id} component=${component} />
                <input ...${attributes} type="checkbox" role="switch" checked=${value.flag ?? false}
                    onChange=${e => set({ flag: e.currentTarget.checked })} />
            </div>
            <${Support} id=${id} error=${error} helper=${component.helper} />
        </div>`;
}

function Select({ component }) {
    const { id, value, error, set, attributes } = useField(component);
    const options = component.options ?? [];
    const selected = value.text ?? '';
    const option = options.find(o => o.value === selected);
    return html`
        <div class="ui-field">
            <${Label} id=${id} component=${component} />
            <div class="ui-input-row">
                <${Visual} icon=${option?.icon} image=${option?.image} size=${20} imageSize=${28} />
                <select ...${attributes} value=${selected} onChange=${e => set({ text: e.currentTarget.value })}>
                    ${!option && html`<option key="current" value=${selected}>${selected || 'Choose…'}</option>`}
                    ${options.map((o, i) => html`<option key=${i} value=${o.value}>${o.label}</option>`)}
                </select>
            </div>
            <${Support} id=${id} error=${error} helper=${component.helper} />
        </div>`;
}

function SearchField({ component }) {
    const host = useContext(HostContext);
    const { id, value, note, error, set, attributes } = useField(component);
    const { key, placeholder, helper, minChars = 2, enabled = true } = component;
    const [query, setQuery] = useState(null);
    const [results, setResults] = useState(null);
    const [status, setStatus] = useState('idle');
    const [focused, setFocused] = useState(false);
    const [active, setActive] = useState(-1);
    const list = useRef(null);
    const picked = note ? note.option : component.value;
    const text = query ?? picked?.label ?? '';
    const term = query?.trim() ?? '';
    const searching = term.length > 0 && term.length >= minChars;
    const open = focused && searching && results !== null;

    useEffect(() => {
        setActive(-1);
        setStatus('idle');
        if (!searching) {
            setResults(null);
            return undefined;
        }
        const request = new AbortController();
        const timer = setTimeout(async () => {
            setStatus('loading');
            try {
                const found = await host.search(key, query, request.signal);
                if (request.signal.aborted) return;
                setResults(found ?? []);
                setStatus('idle');
            } catch (e) {
                if (request.signal.aborted) return;
                setResults(null);
                setStatus('failed');
            }
        }, SEARCH_DEBOUNCE_MS);
        return () => {
            clearTimeout(timer);
            request.abort();
        };
    }, [host, key, query]);

    useLayoutEffect(() => {
        list.current?.children[active]?.scrollIntoView?.({ block: 'nearest' });
    }, [active]);

    const pick = option => {
        set({ text: option.value }, { option });
        setQuery(null);
    };
    const clear = () => {
        set({ text: '' }, { option: null });
        setQuery(null);
    };
    const onInput = e => e.currentTarget.value === '' ? clear() : setQuery(e.currentTarget.value);

    const onKeyDown = e => {
        const count = open ? results.length : 0;
        if (e.key === 'ArrowDown' && count) setActive((active + 1) % count);
        else if (e.key === 'ArrowUp' && count) setActive((active <= 0 ? count : active) - 1);
        else if (e.key === 'Enter' && query !== null) {
            if (count && active >= 0) pick(results[active]);
        } else if (e.key === 'Escape' && query !== null) setQuery(null);
        else return;
        e.preventDefault();
        e.stopPropagation();
    };

    let hint = helper;
    if (term && !searching) hint = `Type at least ${minChars} characters to search`;
    else if (query !== null && !focused) hint = picked ? `Pick one of the results. "${picked.label}" is still selected.` : 'Pick one of the results.';

    return html`
        <div class="ui-field">
            <${Label} id=${id} component=${component} />
            <div class="ui-input-row ui-search">
                ${query === null && (picked?.icon || picked?.image)
                    ? html`<${Visual} icon=${picked.icon} image=${picked.image} size=${20} imageSize=${28} />`
                    : html`<${NamedIcon} name="SEARCH" size=${18} />`}
                <input ...${attributes} type="text" role="combobox" autocomplete="off" spellcheck=${false} placeholder=${placeholder ?? undefined}
                    aria-autocomplete="list" aria-expanded=${String(open)} aria-controls=${`${id}-list`}
                    aria-describedby=${[attributes['aria-describedby'], `${id}-hint`].filter(Boolean).join(' ')}
                    aria-activedescendant=${open && active >= 0 ? `${id}-option-${active}` : undefined}
                    value=${text} onInput=${onInput} onKeyDown=${onKeyDown} onFocus=${() => setFocused(true)} onBlur=${() => setFocused(false)} />
                ${status === 'loading' && html`<span class="ui-spinner" aria-hidden="true"></span>`}
                ${(text || value.text) && html`
                    <button type="button" class="ui-icon-button" aria-label="Clear search" disabled=${!enabled} onClick=${() => {
                        clear();
                        attributes.ref.current.focus();
                    }}><${NamedIcon} name="CLOSE" size=${16} /></button>`}
            </div>
            <ul ref=${list} id=${`${id}-list`} class="ui-options" role="listbox" aria-labelledby=${`${id}-label`} hidden=${!open || !results.length}
                onMouseDown=${e => e.preventDefault()}>
                ${(results ?? []).map((option, i) => html`
                    <li key=${i} id=${`${id}-option-${i}`} role="option" aria-selected=${String(i === active)} onClick=${() => pick(option)}>
                        <${Visual} icon=${option.icon} image=${option.image} size=${20} imageSize=${32} /><span>${option.label}</span>
                    </li>`)}
            </ul>
            ${status === 'failed' && html`<div class="ui-error" role="alert">Search failed</div>`}
            <div class="sr-only" role="status">${open ? `${results.length} results` : ''}</div>
            ${open && !results.length && html`<div class="ui-secondary">No results</div>`}
            <${Support} id=${id} error=${error} helper=${null} />
            <div id=${`${id}-hint`} class="ui-secondary">${hint}</div>
        </div>`;
}

const COMPONENTS = {
    column: Column,
    row: Row,
    grid: Grid,
    card: Card,
    section: Section,
    form: Form,
    text: Text,
    icon: StandaloneIcon,
    image: Image,
    badge: Badge,
    stat: Stat,
    progress: Progress,
    tile: Tile,
    button: Button,
    listItem: ListItem,
    table: Table,
    spacer: Spacer,
    divider: Divider,
    fallback: Fallback,
    emptyState: EmptyState,
    log: Log,
    live: Live,
    native: Native,
    textField: TextField,
    fileField: FileField,
    searchField: SearchField,
    numberField: NumberField,
    switch: Switch,
    select: Select,
};

export function Node({ component }) {
    if (!component) return null;
    const View = Object.hasOwn(COMPONENTS, component.type) ? COMPONENTS[component.type] : Fallback;
    return html`<${View} component=${component} />`;
}
