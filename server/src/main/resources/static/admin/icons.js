import { html } from '../vendor/preact-htm.js';

const NAMED = {
    SETTINGS: html`<circle cx="12" cy="12" r="3.2" /><path d="M12 3v3M12 18v3M3 12h3M18 12h3M5.6 5.6l2.2 2.2M16.2 16.2l2.2 2.2M18.4 5.6l-2.2 2.2M7.8 16.2l-2.2 2.2" />`,
    MUSIC: html`<path d="M9 18V6l10-2v12" /><circle cx="6.5" cy="18" r="2.5" /><circle cx="16.5" cy="16" r="2.5" />`,
    ALBUM: html`<circle cx="12" cy="12" r="9" /><circle cx="12" cy="12" r="2.5" /><path d="M12 6a6 6 0 0 1 6 6" />`,
    ARTIST: html`<rect x="9" y="3" width="6" height="11" rx="3" /><path d="M5.5 11a6.5 6.5 0 0 0 13 0M12 17.5V21M9 21h6" />`,
    PLAYLIST: html`<path d="M4 6h12M4 11h12M4 16h7" /><path d="M18 18v-7l3 1.5" /><circle cx="16" cy="18" r="2" />`,
    IMAGE: html`<rect x="3" y="4" width="18" height="16" rx="2" /><circle cx="8.5" cy="9.5" r="1.5" /><path d="M21 16l-5-5L6 20" />`,
    STORAGE: html`<rect x="3" y="4" width="18" height="7" rx="2" /><rect x="3" y="13" width="18" height="7" rx="2" /><path d="M7 7.5h.01M7 16.5h.01M11 7.5h6M11 16.5h6" />`,
    STATS: html`<path d="M4 20h16M7 16v-5M12 16V5M17 16V9" />`,
    TASK: html`<circle cx="12" cy="12" r="9" /><path d="M12 7v5l3.5 2" />`,
    PLAY: html`<path d="M7 4.5v15l12-7.5z" />`,
    PAUSE: html`<path d="M8 5v14M16 5v14" />`,
    DOWNLOAD: html`<path d="M12 4v11M7.5 11L12 15.5 16.5 11M5 20h14" />`,
    IMPORT: html`<path d="M12 3v11M8 10.5l4 4 4-4" /><path d="M8 7H5v13h14V7h-3" />`,
    QUEUE: html`<path d="M9 6h11M9 12h11M9 18h11M4.5 6h.01M4.5 12h.01M4.5 18h.01" />`,
    PLUG: html`<path d="M9 3v5M15 3v5M6 8h12v3a6 6 0 0 1-12 0zM12 17v4" />`,
    LOGIN: html`<path d="M14 4h5v16h-5M4 12h10M10.5 8l4 4-4 4" />`,
    HEART: html`<path d="M12 20S4 15 4 9.2A4.2 4.2 0 0 1 12 7a4.2 4.2 0 0 1 8 2.2C20 15 12 20 12 20z" />`,
    SYNC: html`<path d="M20 11a8 8 0 0 0-14-4.5L4 9M4 13a8 8 0 0 0 14 4.5l2-2.5M4 4v5h5M20 20v-5h-5" />`,
    SEARCH: html`<circle cx="11" cy="11" r="6.5" /><path d="M16 16l4.5 4.5" />`,
    KEY: html`<circle cx="8" cy="15" r="4" /><path d="M11 12l8.5-8.5M16 7l3 3" />`,
    DATABASE: html`<ellipse cx="12" cy="6" rx="8" ry="3" /><path d="M4 6v12c0 1.7 3.6 3 8 3s8-1.3 8-3V6M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3" />`,
    WARNING: html`<path d="M12 4L2.8 20h18.4zM12 10v4.5M12 17.3h.01" />`,
    ERROR: html`<path d="M8.3 3h7.4L21 8.3v7.4L15.7 21H8.3L3 15.7V8.3zM12 7.5v5.5M12 16.3h.01" />`,
    INFO: html`<circle cx="12" cy="12" r="9" /><path d="M12 11v5.5M12 7.7h.01" />`,
    USER: html`<circle cx="12" cy="8" r="4" /><path d="M4 21c.6-4.3 3.7-6.5 8-6.5s7.4 2.2 8 6.5" />`,
    CHECK: html`<path d="M5 12.5l4.5 4.5L19 7.5" />`,
    CLOSE: html`<path d="M6 6l12 12M18 6L6 18" />`,
    LINK: html`<path d="M10 14a4.5 4.5 0 0 0 6.4 0l3-3A4.5 4.5 0 0 0 13 4.6l-1 1" /><path d="M14 10a4.5 4.5 0 0 0-6.4 0l-3 3a4.5 4.5 0 0 0 6.4 6.4l1-1" />`,
    FILE: html`<path d="M6 3h8l5 5v13H6zM14 3v5h5" />`,
    MORE: html`<path d="M5 12h.01M12 12h.01M19 12h.01" stroke-width="3" />`,
    BARCODE: html`<path d="M4 5v14M7.5 5v14M11 5v14M13.5 5v14M17 5v14M20 5v14" />`,
};

const CONTROL = {
    back: html`<path d="M15 5l-7 7 7 7" />`,
    forward: html`<path d="M9 5l7 7-7 7" />`,
    down: html`<path d="M5 9l7 7 7-7" />`,
    upload: html`<path d="M12 16V5M7.5 9L12 4.5 16.5 9M5 20h14" />`,
};

const Svg = ({ size, children }) => html`
    <svg class="ui-svg" width=${size} height=${size} viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9"
        stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${children}</svg>`;

export const NamedIcon = ({ name, size = 20 }) =>
    Object.hasOwn(NAMED, name) ? html`<${Svg} size=${size}>${NAMED[name]}<//>` : null;

export const ControlIcon = ({ name, size = 18 }) => html`<${Svg} size=${size}>${CONTROL[name]}<//>`;
