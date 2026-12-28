import { html, useState, useEffect, useMemo, useRef, useCallback } from './vendor/preact-htm.js';
import { NamedIcon, ControlIcon } from './admin/icons.js';
import { blobSource, readAudioInfo } from './admin-upload/tags.js';
import { readZip, entryBlob, isJunkEntry } from './admin-upload/zip.js';
import * as L from './admin-upload/logic.js';
import * as api from './admin-upload/client.js';

const ACCEPT = '.flac,.wav,.wave,.aif,.aiff,.aifc,.m4a,.alac,.mp4,.mp3,.ogg,.oga,.opus,.zip,.jpg,.jpeg,.png,.webp,audio/*';
const READ_CONCURRENCY = 4;
const UPLOAD_CONCURRENCY = 2;
const HISTORY_LIMIT = 40;
const CANDIDATES_SHOWN = 4;
const SESSION_EXPIRED = 'Your session has expired. Sign in again.';
const IMAGE_TYPES = { jpg: 'image/jpeg', jpeg: 'image/jpeg', png: 'image/png', webp: 'image/webp' };
const BULK_FIELDS = [
    ['artists', 'Artists'], ['album', 'Album'], ['albumArtists', 'Album artists'], ['genre', 'Genre'],
    ['releaseDate', 'Release date'], ['discNumber', 'Disc'], ['discTotal', 'Disc total'], ['trackTotal', 'Track total'],
    ['explicit', 'Explicit'],
];
const ALBUM_FIELDS = [
    ['album', 'Album', 'wide'], ['albumArtists', 'Album artists', 'wide'], ['releaseDate', 'Release date', ''],
    ['genre', 'Genre', ''], ['barcode', 'Barcode', ''], ['discTotal', 'Discs', 'narrow'],
];
const COLUMNS = [
    ['discNumber', 'Disc', 'num'], ['trackNumber', '#', 'num'], ['title', 'Title', 'title'],
    ['artists', 'Artists', 'artists'], ['genre', 'Genre', 'genre'], ['isrc', 'ISRC', 'isrc'],
];
const PLACEHOLDERS = { releaseDate: 'yyyy-mm-dd', artists: 'Name; Name', albumArtists: 'Name; Name', barcode: 'UPC / EAN' };

let idCounter = 0;
const newId = prefix => `${prefix}${++idCounter}`;

const initialState = { tracks: {}, albums: [], selected: {}, anchor: null, history: [], uploads: {}, uploadOrder: [] };

function reducer(state, action) {
    switch (action.type) {
        case 'apply': {
            const change = action.fn(state);
            if (!change) return state;
            const history = action.label
                ? [...state.history, { label: action.label, tracks: state.tracks, albums: state.albums, selected: state.selected }].slice(-HISTORY_LIMIT)
                : state.history;
            return { ...state, ...change, history };
        }
        case 'patchTracks': {
            const tracks = { ...state.tracks };
            let changed = false;
            for (const [id, patch] of Object.entries(action.patches)) {
                if (!tracks[id]) continue;
                tracks[id] = { ...tracks[id], ...patch };
                changed = true;
            }
            return changed ? { ...state, tracks } : state;
        }
        case 'patchAlbum': {
            let changed = false;
            const albums = state.albums.map(a => {
                if (a.id !== action.id) return a;
                changed = true;
                return { ...a, ...(typeof action.patch === 'function' ? action.patch(a) : action.patch) };
            });
            return changed ? { ...state, albums } : state;
        }
        case 'select':
            return { ...state, selected: action.selected, anchor: action.anchor === undefined ? state.anchor : action.anchor };
        case 'undo': {
            const last = state.history[state.history.length - 1];
            if (!last) return state;
            const liveTracks = { ...last.tracks };
            for (const id of Object.keys(liveTracks)) {
                const now = state.tracks[id];
                if (now) liveTracks[id] = { ...liveTracks[id], library: now.library };
            }
            return { ...state, tracks: liveTracks, albums: last.albums, selected: last.selected, history: state.history.slice(0, -1) };
        }
        case 'upload': {
            const uploads = { ...state.uploads };
            const order = [...state.uploadOrder];
            for (const [id, patch] of Object.entries(action.patches)) {
                if (!uploads[id]) order.push(id);
                uploads[id] = { ...uploads[id], ...patch };
            }
            return { ...state, uploads, uploadOrder: order };
        }
        case 'dropUploads': {
            const drop = new Set(action.ids);
            const uploads = { ...state.uploads };
            drop.forEach(id => delete uploads[id]);
            return { ...state, uploads, uploadOrder: state.uploadOrder.filter(id => !drop.has(id)) };
        }
        case 'clear':
            return initialState;
        default:
            return state;
    }
}

function removeTracksFrom(state, ids) {
    const drop = new Set(ids);
    const tracks = { ...state.tracks };
    drop.forEach(id => delete tracks[id]);
    const albums = state.albums
        .map(a => (a.trackIds.some(id => drop.has(id)) ? { ...a, trackIds: a.trackIds.filter(id => !drop.has(id)) } : a))
        .filter(a => a.trackIds.length);
    const selected = Object.fromEntries(Object.entries(state.selected).filter(([id]) => !drop.has(id)));
    return { tracks, albums, selected };
}

const albumTracks = (state, album) => album.trackIds.map(id => state.tracks[id]).filter(Boolean);

function emptyAlbum(key, folder, trackIds, cover = null) {
    return {
        id: newId('a'), key, folder, trackIds, cover,
        mb: { status: 'idle', candidates: [], applied: null, release: null, mbTracks: [], error: null, showAll: false },
        library: { status: 'idle', matches: [], attachedId: null },
        search: null,
    };
}

async function collectDropped(dataTransfer) {
    const items = [...(dataTransfer.items ?? [])].filter(i => i.kind === 'file');
    const entries = items.map(i => i.webkitGetAsEntry?.()).filter(Boolean);
    const plain = [...(dataTransfer.files ?? [])];
    if (!entries.length) return plain.map(file => ({ file, path: file.name }));
    const out = [];
    const walk = async entry => {
        if (entry.isFile) {
            const file = await new Promise((resolve, reject) => entry.file(resolve, reject));
            out.push({ file, path: entry.fullPath.replace(/^\/+/, '') || file.name });
        } else if (entry.isDirectory) {
            const reader = entry.createReader();
            for (;;) {
                const batch = await new Promise((resolve, reject) => reader.readEntries(resolve, reject));
                if (!batch.length) break;
                for (const child of batch) await walk(child);
            }
        }
    };
    for (const entry of entries) await walk(entry);
    return out;
}

async function expandInputs(inputs, onStatus) {
    const audio = [];
    const images = [];
    const skipped = [];
    const problems = [];
    for (const { file, path } of inputs) {
        const kind = L.classifyFile(path);
        if (kind === 'audio') {
            audio.push({ blob: file, path, name: L.baseName(path), size: file.size });
        } else if (kind === 'image') {
            if (L.coverRank(path) > 0) images.push({ blob: file, path });
        } else if (kind === 'zip') {
            onStatus(`Opening ${L.baseName(path)}…`);
            try {
                const entries = await readZip(file);
                const root = path.replace(/\.zip$/i, '');
                for (const entry of entries) {
                    if (isJunkEntry(entry.name)) continue;
                    const entryPath = `${root}/${entry.name}`;
                    const entryKind = L.classifyFile(entry.name);
                    if (entryKind !== 'audio' && !(entryKind === 'image' && L.coverRank(entry.name) > 0)) {
                        skipped.push(entryPath);
                        continue;
                    }
                    if (!entry.supported) {
                        problems.push(`${entryPath}: ${entry.encrypted ? 'encrypted entries cannot be read' : 'unsupported compression'}.`);
                        continue;
                    }
                    onStatus(`Unpacking ${entry.name}…`);
                    if (entryKind === 'audio') {
                        const blob = await entryBlob(file, entry);
                        audio.push({ blob, path: entryPath, name: L.baseName(entry.name), size: entry.size });
                    } else {
                        images.push({ blob: await entryBlob(file, entry, IMAGE_TYPES[L.extensionOf(entry.name)] ?? 'image/jpeg'), path: entryPath });
                    }
                }
            } catch (e) {
                problems.push(`${path}: ${e.message}`);
            }
        } else {
            skipped.push(path);
        }
    }
    return { audio, images, skipped, problems };
}

async function readTrack(item) {
    const track = {
        id: newId('t'), path: item.path, name: item.name, size: item.size, blob: item.blob,
        ext: L.extensionOf(item.name), duration: null, format: L.extensionOf(item.name).toUpperCase(), lossy: L.isLossyExtension(item.name),
        picture: null, match: null, library: [], notice: null,
    };
    let info = null;
    try {
        info = await readAudioInfo(blobSource(item.blob), item.name);
    } catch (e) {
        track.notice = `The tags could not be read (${e.message}); the details come from the file name.`;
    }
    if (info) {
        track.duration = info.duration;
        if (info.lossless != null) track.lossy = !info.lossless;
        const codec = info.codec === 'alac' ? 'ALAC' : info.codec === 'mp4a' ? 'AAC' : info.codec === 'opus' ? 'Opus' : info.codec === 'vorbis' ? 'Vorbis' : null;
        track.format = codec ?? (info.format ? info.format.toUpperCase() : track.format);
        track.bits = info.bitsPerSample;
        track.rate = info.sampleRate;
        if (!info.format) track.notice = 'The file type was not recognised from its content. The server may not accept it.';
        if (info.picture) {
            track.picture = info.picture.offset != null
                ? item.blob.slice(info.picture.offset, info.picture.offset + info.picture.length, info.picture.mime)
                : new Blob([info.picture.bytes], { type: info.picture.mime });
        }
    }
    const initial = L.initialMeta(info?.tags, item.path);
    track.meta = initial.meta;
    track.fromPath = initial.fromPath;
    track.pathArtist = initial.pathArtist;
    track.original = initial.meta;
    return track;
}

async function mapLimit(items, limit, fn) {
    const results = new Array(items.length);
    let next = 0;
    const worker = async () => {
        while (next < items.length) {
            const i = next++;
            results[i] = await fn(items[i], i);
        }
    };
    await Promise.all(Array.from({ length: Math.min(limit, items.length) }, worker));
    return results;
}

function albumHints(tracks) {
    const common = field => L.commonValue(tracks, field);
    const albumArtists = common('albumArtists');
    const artists = common('artists');
    const releaseIds = new Set(tracks.map(t => t.meta.musicBrainzReleaseId).filter(Boolean));
    return {
        title: common('album').value ?? tracks.find(t => t.meta.album)?.meta.album ?? null,
        artists: albumArtists.value?.length ? albumArtists.value : artists.value?.length ? artists.value : tracks.find(t => t.meta.albumArtists.length)?.meta.albumArtists ?? [],
        barcode: common('barcode').value,
        releaseId: releaseIds.size === 1 ? [...releaseIds][0] : null,
    };
}

function errorMessage(e) {
    if (e?.status === 403) return 'This account is not allowed to do that.';
    return e?.message || String(e);
}

function useObjectUrl(blob) {
    const [url, setUrl] = useState(null);
    useEffect(() => {
        if (!blob) {
            setUrl(null);
            return undefined;
        }
        const next = URL.createObjectURL(blob);
        setUrl(next);
        return () => URL.revokeObjectURL(next);
    }, [blob]);
    return url;
}

const Pill = ({ tone = 'muted', title, children }) => html`<span class=${`ui-badge ui-tone-${tone} up-pill`} title=${title}>${children}</span>`;

function Progress({ value, label }) {
    const pct = Math.max(0, Math.min(100, Math.round(value * 100)));
    return html`
        <div class="ui-progress-track up-progress" role="progressbar" aria-label=${label} aria-valuemin="0" aria-valuemax="100" aria-valuenow=${pct}>
            <div style=${`width:${pct}%`}></div>
        </div>`;
}

function TextField({ label, value, placeholder, mixed, onCommit, className = '', invalid, id }) {
    const [draft, setDraft] = useState(null);
    const shown = draft ?? value ?? '';
    const commit = () => {
        if (draft != null && draft !== (value ?? '')) onCommit(draft);
        setDraft(null);
    };
    return html`
        <label class=${`field up-field ${className}`}>
            <span>${label}${mixed && html` <span class="up-mixed">mixed</span>`}</span>
            <input type="text" id=${id} value=${shown} placeholder=${mixed ? 'Different per track; type to set for all' : placeholder ?? ''}
                aria-invalid=${invalid ? 'true' : undefined}
                onFocus=${() => setDraft(value ?? '')} onInput=${e => setDraft(e.currentTarget.value)} onBlur=${commit}
                onKeyDown=${e => {
                    if (e.key === 'Enter') e.currentTarget.blur();
                    if (e.key === 'Escape') {
                        setDraft(value ?? '');
                        e.currentTarget.blur();
                    }
                }} />
        </label>`;
}

function Cell({ field, value, row, col, label, issue, onCommit }) {
    const [draft, setDraft] = useState(null);
    const formatted = L.formatFieldValue(field, value);
    const shown = draft ?? formatted;
    return html`
        <input type="text" class=${`up-cell${issue ? ` up-${issue.level}` : ''}${L.NUMBER_FIELDS.has(field) ? ' up-cell-num' : ''}`}
            value=${shown} data-row=${row} data-col=${col} aria-label=${label} title=${issue?.message ?? shown}
            aria-invalid=${issue?.level === 'error' ? 'true' : undefined} placeholder=${field === 'artists' ? 'Artist' : ''}
            onFocus=${e => {
                setDraft(formatted);
                e.currentTarget.select();
            }}
            onInput=${e => setDraft(e.currentTarget.value)}
            onBlur=${() => {
                if (draft != null && draft !== formatted) onCommit(L.parseFieldValue(field, draft));
                setDraft(null);
            }}
            onKeyDown=${e => {
                if (e.key === 'Escape') {
                    e.stopPropagation();
                    setDraft(formatted);
                    e.currentTarget.value = formatted;
                    e.currentTarget.select();
                }
            }} />`;
}

function Cover({ album, onImage, coverSourceLabel }) {
    const url = useObjectUrl(album.cover?.blob ?? null);
    const input = useRef(null);
    const [over, setOver] = useState(false);
    const accept = file => {
        if (file && file.type.startsWith('image/')) onImage(file);
    };
    return html`
        <div class=${`up-cover${over ? ' over' : ''}`}
            onDragOver=${e => {
                if ([...(e.dataTransfer?.items ?? [])].some(i => i.kind === 'file' && i.type.startsWith('image/'))) {
                    e.preventDefault();
                    e.stopPropagation();
                    setOver(true);
                }
            }}
            onDragLeave=${() => setOver(false)}
            onDrop=${e => {
                const file = [...(e.dataTransfer?.files ?? [])].find(f => f.type.startsWith('image/'));
                setOver(false);
                if (!file) return;
                e.preventDefault();
                e.stopPropagation();
                accept(file);
            }}>
            <button type="button" class="up-cover-btn" onClick=${() => input.current.click()}
                aria-label=${url ? 'Replace the cover image' : 'Choose a cover image'}>
                ${url ? html`<img src=${url} alt="" />` : html`<span class="up-cover-empty"><${NamedIcon} name="IMAGE" size=${28} /><span>No cover</span></span>`}
                <span class="up-cover-hint">${url ? 'Replace' : 'Add cover'}</span>
            </button>
            <span class="hint">${coverSourceLabel}</span>
            <input ref=${input} type="file" accept="image/*" hidden onChange=${e => {
                accept(e.currentTarget.files?.[0]);
                e.currentTarget.value = '';
            }} />
        </div>`;
}

const COVER_SOURCES = {
    embedded: 'Embedded in the files',
    folder: 'From the folder',
    archive: 'From the zip archive',
    dropped: 'Replaced; sent with every track',
};

function CandidateRow({ candidate, best, applied, fileCount, onUse, busy }) {
    const s = candidate.summary;
    const countTone = s.trackCount === fileCount ? 'success' : 'warning';
    return html`
        <li class=${`up-candidate${applied ? ' applied' : ''}`}>
            <div class="up-candidate-text">
                <div class="up-candidate-title">
                    <b>${s.title}</b>${s.disambiguation && html` <span class="muted">(${s.disambiguation})</span>`}
                    <span class="muted"> · ${s.artist}</span>
                    ${best && !applied && html` <${Pill} tone="primary">Best match<//>`}
                    ${applied && html` <${Pill} tone="success">In use<//>`}
                </div>
                <div class="up-candidate-meta">
                    <${Pill} tone=${countTone} title=${`${fileCount} files added`}>${s.trackCount} tracks${s.discCount > 1 ? ` · ${s.discCount} discs` : ''}<//>
                    ${candidate.fit && html`<span>${candidate.fit.matched} of ${fileCount} files match</span>`}
                    <span>${s.date || 'no date'}</span>
                    ${s.country && html`<span>${s.country}</span>`}
                    ${s.formats.length > 0 && html`<span>${s.formats.join(', ')}</span>`}
                    ${s.barcode && html`<span class="mono">${s.barcode}</span>`}
                    ${s.status && s.status !== 'Official' && html`<span>${s.status}</span>`}
                </div>
            </div>
            <button type="button" class=${`btn sm${best && !applied ? ' primary' : ''}`} disabled=${busy || applied} onClick=${onUse}>
                ${applied ? 'In use' : 'Use this release'}
            </button>
        </li>`;
}

function SearchForm({ album, hints, onSearch, busy }) {
    const [title, setTitle] = useState(album.search?.title ?? hints.title ?? '');
    const [artist, setArtist] = useState(album.search?.artist ?? L.formatList(hints.artists));
    const [ref, setRef] = useState('');
    return html`
        <form class="up-search" onSubmit=${e => {
            e.preventDefault();
            onSearch({ title: title.trim(), artist: artist.trim(), ref: ref.trim() });
        }}>
            <label class="field">Album<input type="text" value=${title} onInput=${e => setTitle(e.currentTarget.value)} /></label>
            <label class="field">Artist<input type="text" value=${artist} onInput=${e => setArtist(e.currentTarget.value)} /></label>
            <label class="field">or MusicBrainz release link or id<input type="text" value=${ref} placeholder="https://musicbrainz.org/release/…"
                onInput=${e => setRef(e.currentTarget.value)} /></label>
            <button type="submit" class="btn" disabled=${busy}>Search</button>
        </form>`;
}

function MusicBrainzPanel({ album, tracks, actions }) {
    const mb = album.mb;
    const [searchOpen, setSearchOpen] = useState(false);
    const hints = useMemo(() => albumHints(tracks), [tracks]);
    const busy = mb.status === 'searching';
    const appliedSummary = mb.release ? L.releaseSummary(mb.release) : null;
    const candidates = mb.showAll ? mb.candidates : mb.candidates.slice(0, CANDIDATES_SHOWN);
    const matched = tracks.filter(t => t.match?.key).length;
    const uncertain = tracks.filter(t => t.match?.key && t.match.score < 0.5).length;
    const usedKeys = new Set(tracks.map(t => t.match?.key).filter(Boolean));
    const missing = mb.mbTracks.filter(t => !usedKeys.has(t.key));
    const showList = !mb.applied || mb.choosing;

    return html`
        <div class="up-panel" aria-live="polite">
            <div class="up-panel-head">
                <h3>MusicBrainz</h3>
                ${busy && html`<span class="muted up-inline"><span class="ui-spinner" aria-hidden="true"></span>Searching…</span>`}
                <div class="up-panel-actions">
                    ${mb.applied && !mb.choosing && html`<button type="button" class="btn sm" onClick=${() => actions.patchAlbum(album.id, a => ({ mb: { ...a.mb, choosing: true } }))}>Change release</button>`}
                    <button type="button" class="btn sm" aria-expanded=${searchOpen ? 'true' : 'false'} onClick=${() => setSearchOpen(o => !o)}>Search manually</button>
                </div>
            </div>
            ${searchOpen && html`<${SearchForm} album=${album} hints=${hints} busy=${busy} onSearch=${query => actions.searchManual(album.id, query)} />`}
            ${mb.applied && appliedSummary && html`
                <div class="up-applied">
                    <${NamedIcon} name="CHECK" size=${18} />
                    <div>
                        <div><b>${appliedSummary.title}</b> <span class="muted">· ${appliedSummary.artist} · ${[appliedSummary.date, appliedSummary.country].filter(Boolean).join(' · ')}</span></div>
                        <div class="hint">
                            ${matched} of ${tracks.length} files matched${uncertain ? `, ${uncertain} uncertain` : ''}. Fix a match in the Match column.
                            ${missing.length > 0 && ` Not among the files: ${missing.slice(0, 6).map(t => `${t.disc > 1 || mb.mbTracks.some(x => x.disc > 1) ? `${t.disc}-` : ''}${t.number} ${t.title}`).join(', ')}${missing.length > 6 ? ` and ${missing.length - 6} more` : ''}.`}
                        </div>
                    </div>
                </div>`}
            ${mb.status === 'error' && html`<div class="errbox" role="alert">MusicBrainz could not be searched: ${mb.error} <button type="button" class="linkbtn" onClick=${() => actions.lookup(album.id)}>Try again</button></div>`}
            ${mb.status === 'needsInput' && html`<p class="muted up-note">There is not enough to search with. Enter the album and artist above, or use "Search manually".</p>`}
            ${mb.status === 'empty' && html`<p class="muted up-note">No release found${album.search ? ` for "${album.search.title || album.search.ref}"` : ''}. Try "Search manually" with a different spelling or a MusicBrainz link.</p>`}
            ${showList && mb.candidates.length > 0 && html`
                <ul class="up-candidates" aria-label="Releases on MusicBrainz">
                    ${candidates.map((c, i) => html`<${CandidateRow} key=${c.release.id} candidate=${c} best=${i === 0} fileCount=${tracks.length}
                        applied=${mb.applied === c.release.id} busy=${busy} onUse=${() => actions.applyRelease(album.id, c.release)} />`)}
                </ul>
                <div class="row">
                    ${mb.candidates.length > CANDIDATES_SHOWN && html`<button type="button" class="linkbtn" onClick=${() => actions.patchAlbum(album.id, a => ({ mb: { ...a.mb, showAll: !a.mb.showAll } }))}>
                        ${mb.showAll ? 'Show fewer releases' : `Show all ${mb.candidates.length} releases`}</button>`}
                    ${mb.applied && html`<button type="button" class="linkbtn" onClick=${() => actions.patchAlbum(album.id, a => ({ mb: { ...a.mb, choosing: false } }))}>Keep the current release</button>`}
                </div>`}
        </div>`;
}

function LibraryPanel({ album, actions }) {
    const lib = album.library;
    if (!lib.matches.length) return null;
    return html`
        <div class="up-panel up-library">
            <div class="up-panel-head"><h3>Already in the library?</h3></div>
            <p class="hint up-note">An album with this name exists. Add the files to it, so they do not end up as a separate album.</p>
            <ul class="up-lib-list">
                ${lib.matches.map(m => html`
                    <li key=${m.id} class=${lib.attachedId === m.id ? 'attached' : ''}>
                        <span class="ui-picture up-lib-cover">${m.coverId ? html`<img src=${api.imageUrl(m.coverId, 96)} alt="" loading="lazy" />` : null}</span>
                        <span class="up-lib-text">
                            <b>${m.name}</b>
                            <span class="muted">${L.creditNames(m.artists).join(', ')} · ${m.songCount} songs${m.releaseDate ? ` · ${m.releaseDate}` : ''}${m.musicBrainzId ? ' · MusicBrainz' : ''}</span>
                        </span>
                        ${lib.attachedId === m.id
                            ? html`<span class="up-inline"><${Pill} tone="success">Files go to this album<//><button type="button" class="linkbtn" onClick=${() => actions.detach(album.id)}>Undo</button></span>`
                            : html`<button type="button" class="btn sm" onClick=${() => actions.attach(album.id, m)}>Add to this album</button>`}
                    </li>`)}
            </ul>
        </div>`;
}

function MatchSelect({ track, album, row, col, actions }) {
    const mb = album.mb;
    if (!mb.applied) return html`<span class="muted">—</span>`;
    const level = track.match?.key ? (track.match.manual ? 'manual' : L.confidenceLabel(track.match.score)) : 'none';
    const labels = { high: 'Sure', medium: 'Likely', low: 'Unsure', none: 'No match', manual: 'Set by hand' };
    const multiDisc = mb.mbTracks.some(t => t.disc > 1);
    return html`
        <div class="up-match">
            <span class=${`up-conf up-conf-${level}`} title=${track.match?.score != null ? `Match score ${Math.round(track.match.score * 100)} %` : ''}>${labels[level]}</span>
            <select class="up-match-select" data-row=${row} data-col=${col} aria-label=${`MusicBrainz track for ${track.meta.title ?? track.name}`}
                value=${track.match?.key ?? ''} onChange=${e => actions.setMatch(album.id, track.id, e.currentTarget.value || null)}>
                <option value="">No match</option>
                ${mb.mbTracks.map(t => html`<option value=${t.key}>${multiDisc ? `${t.disc}-` : ''}${t.number}. ${t.title} (${L.formatDuration(t.lengthMs / 1000)})</option>`)}
            </select>
        </div>`;
}

function StatusCell({ issues, upload }) {
    if (upload) {
        if (upload.status === 'uploading') {
            const value = upload.total ? upload.loaded / upload.total : 0;
            return html`<div class="up-status"><${Progress} value=${value} label="Upload progress" /><span class="hint">${Math.round(value * 100)} %</span></div>`;
        }
        if (upload.status === 'processing') return html`<span class="muted up-inline"><span class="ui-spinner" aria-hidden="true"></span>Processing on the server…</span>`;
        if (upload.status === 'done') return html`<span class="up-ok"><${NamedIcon} name="CHECK" size=${16} />Uploaded</span>`;
        if (upload.status === 'waiting') return html`<span class="muted">Waiting</span>`;
        if (upload.status === 'failed') return html`<span class="up-error-text" title=${upload.error}><${NamedIcon} name="ERROR" size=${16} />Failed: ${upload.error}</span>`;
        if (upload.status === 'cancelled') return html`<span class="muted">Cancelled</span>`;
    }
    if (!issues?.length) return html`<span class="up-ok" title="Ready"><${NamedIcon} name="CHECK" size=${16} /><span class="sr-only">Ready</span></span>`;
    return html`
        <ul class="up-issues">
            ${issues.map(i => html`<li class=${`up-${i.level}-text`}><${NamedIcon} name=${i.level === 'error' ? 'ERROR' : 'WARNING'} size=${14} /><span>${i.message}</span></li>`)}
        </ul>`;
}

function TrackTable({ album, tracks, issues, state, actions }) {
    const tableRef = useRef(null);
    const headCheck = useRef(null);
    const selectedCount = tracks.filter(t => state.selected[t.id]).length;
    const showMatch = !!album.mb.applied;
    const matchCol = COLUMNS.length;

    useEffect(() => {
        if (headCheck.current) headCheck.current.indeterminate = selectedCount > 0 && selectedCount < tracks.length;
    }, [selectedCount, tracks.length]);

    const focusCell = (row, col) => tableRef.current?.querySelector(`[data-row="${row}"][data-col="${col}"]`);

    const onKeyDown = e => {
        const t = e.target;
        if (!t.dataset || t.dataset.col == null) return;
        const row = Number(t.dataset.row);
        const col = Number(t.dataset.col);
        const isSelect = t.tagName === 'SELECT';
        let target = null;
        if (e.key === 'Enter' || ((e.key === 'ArrowDown' || e.key === 'ArrowUp') && !isSelect)) {
            const up = e.key === 'ArrowUp' || (e.key === 'Enter' && e.shiftKey);
            target = focusCell(row + (up ? -1 : 1), col);
            if (!target && e.key === 'Enter') {
                e.preventDefault();
                t.blur();
                return;
            }
        } else if (e.key === 'ArrowLeft' && (isSelect || (t.selectionStart === 0 && t.selectionEnd === 0))) {
            target = focusCell(row, col - 1);
        } else if (e.key === 'ArrowRight' && (isSelect || (t.selectionStart === t.value.length && t.selectionEnd === t.value.length))) {
            target = focusCell(row, col + 1);
        }
        if (target) {
            e.preventDefault();
            target.focus();
        }
    };

    const rowClick = (e, id) => {
        if (e.target.closest('input,select,button,a,label')) return;
        actions.select(album.id, id, { shift: e.shiftKey, toggle: e.ctrlKey || e.metaKey });
    };

    return html`
        <div class="up-table-box">
            <table class="up-table" ref=${tableRef} onKeyDown=${onKeyDown}>
                <caption class="sr-only">Tracks of ${L.commonValue(tracks, 'album').value ?? 'this album'}. Use the arrow keys or Enter to move between cells.</caption>
                <thead>
                    <tr>
                        <th class="up-col-check"><input ref=${headCheck} type="checkbox" aria-label="Select all tracks of this album"
                            checked=${selectedCount === tracks.length && tracks.length > 0}
                            onChange=${e => actions.selectAlbum(album.id, e.currentTarget.checked)} /></th>
                        ${COLUMNS.map(([, label, cls]) => html`<th class=${`up-col-${cls}`}>${label}</th>`)}
                        <th class="up-col-len">Length</th>
                        ${showMatch && html`<th class="up-col-match">Match</th>`}
                        <th class="up-col-status">Status</th>
                        <th class="up-col-act"><span class="sr-only">Remove</span></th>
                    </tr>
                </thead>
                <tbody>
                    ${tracks.map((track, row) => {
                        const trackIssues = issues[track.id] ?? [];
                        const upload = state.uploads[track.id];
                        const selected = !!state.selected[track.id];
                        const fieldIssue = field => trackIssues.find(i => i.field === field && i.level === 'error') ?? trackIssues.find(i => i.field === field);
                        const label = track.meta.title || track.name;
                        return html`
                            <tr key=${track.id} data-track=${track.id} class=${`${selected ? 'sel' : ''}${upload?.status === 'done' ? ' done' : ''}`}
                                onClick=${e => rowClick(e, track.id)}>
                                <td class="up-col-check"><input type="checkbox" checked=${selected} aria-label=${`Select ${label}`}
                                    onClick=${e => {
                                        e.preventDefault();
                                        actions.select(album.id, track.id, { shift: e.shiftKey, toggle: true });
                                    }} /></td>
                                ${COLUMNS.map(([field, colLabel, cls], col) => html`
                                    <td class=${`up-col-${cls}`}>
                                        <${Cell} field=${field} value=${track.meta[field]} row=${row} col=${col} issue=${fieldIssue(field)}
                                            label=${`${colLabel === '#' ? 'Track number' : colLabel} of ${label}`}
                                            onCommit=${value => actions.editTracks([track.id], field, value, `Edit ${L.FIELD_LABELS[field].toLowerCase()}`)} />
                                        ${field === 'title' && html`<div class="up-file" title=${track.path}>${track.path}</div>`}
                                    </td>`)}
                                <td class="up-col-len">
                                    <div>${L.formatDuration(track.duration)}</div>
                                    <${Pill} tone=${track.lossy ? 'warning' : 'muted'}
                                        title=${track.lossy ? 'Lossy source: the server converts it and stores it in its lossless format.' : `${track.bits ? `${track.bits} bit` : ''}${track.rate ? ` · ${track.rate / 1000} kHz` : ''}`}>${track.format}<//>
                                </td>
                                ${showMatch && html`<td class="up-col-match"><${MatchSelect} track=${track} album=${album} row=${row} col=${matchCol} actions=${actions} /></td>`}
                                <td class="up-col-status"><${StatusCell} issues=${trackIssues} upload=${upload} /></td>
                                <td class="up-col-act">
                                    <button type="button" class="ui-icon-button" aria-label=${`Remove ${label}`} title="Remove from the list"
                                        disabled=${upload?.status === 'uploading'} onClick=${() => actions.removeTracks([track.id])}>
                                        <${NamedIcon} name="CLOSE" size=${16} />
                                    </button>
                                </td>
                            </tr>`;
                    })}
                </tbody>
            </table>
        </div>`;
}

function AlbumCard({ album, tracks, validation, state, actions, albums }) {
    const headingId = `album-${album.id}`;
    const albumName = L.commonValue(tracks, 'album');
    const artists = L.commonValue(tracks, 'albumArtists');
    const totalDuration = tracks.reduce((s, t) => s + (t.duration ?? 0), 0);
    const totalSize = tracks.reduce((s, t) => s + (t.size ?? 0), 0);
    const formats = [...new Set(tracks.map(t => t.format))].join(', ');
    const errors = Object.values(validation.tracks).flat().filter(i => i.level === 'error').length;
    const warnings = Object.values(validation.tracks).flat().filter(i => i.level === 'warning').length + validation.album.filter(i => i.level === 'warning').length;
    const others = albums.filter(a => a.id !== album.id);
    const title = albumName.mixed ? 'Mixed album names' : albumName.value || 'Untitled album';

    return html`
        <section class="card up-album" aria-labelledby=${headingId}>
            <div class="up-album-head">
                <${Cover} album=${album} coverSourceLabel=${album.cover ? COVER_SOURCES[album.cover.source] : 'Drop an image here'}
                    onImage=${file => actions.setCover(album.id, file)} />
                <div class="up-album-main">
                    <div class="up-album-titlebar">
                        <div class="up-album-title">
                            <h2 id=${headingId}>${title}</h2>
                            <span class="muted">${[
                                artists.mixed ? 'Various album artists' : L.formatList(artists.value) || 'No album artist',
                                `${tracks.length} ${tracks.length === 1 ? 'track' : 'tracks'}`, L.formatDuration(totalDuration), L.formatBytes(totalSize), formats,
                            ].join(' · ')}</span>
                        </div>
                        <div class="up-album-badges">
                            ${errors > 0 && html`<${Pill} tone="error">${errors} ${errors === 1 ? 'error' : 'errors'}<//>`}
                            ${warnings > 0 && html`<${Pill} tone="warning">${warnings} ${warnings === 1 ? 'warning' : 'warnings'}<//>`}
                            ${!errors && !warnings && html`<${Pill} tone="success">Ready<//>`}
                        </div>
                    </div>
                    <div class="up-album-fields">
                        ${ALBUM_FIELDS.map(([field, label, size]) => {
                            const common = L.commonValue(tracks, field);
                            return html`<${TextField} key=${field} label=${label} className=${size} mixed=${common.mixed}
                                value=${common.mixed ? '' : L.formatFieldValue(field, common.value)} placeholder=${PLACEHOLDERS[field]}
                                onCommit=${text => actions.editTracks(album.trackIds, field, L.parseFieldValue(field, text), `Set ${label.toLowerCase()} of the album`)} />`;
                        })}
                    </div>
                    <div class="up-album-actions">
                        <button type="button" class="btn sm" onClick=${() => actions.selectAlbum(album.id, true)}>Select all</button>
                        <button type="button" class="btn sm" onClick=${() => actions.sortAlbum(album.id)}>Sort by disc and track</button>
                        <button type="button" class="btn sm" onClick=${() => actions.lookup(album.id)} disabled=${album.mb.status === 'searching'}>Search MusicBrainz again</button>
                        ${others.length > 0 && html`
                            <label class="up-inline up-merge">
                                <span class="sr-only">Merge this album into</span>
                                <select onChange=${e => {
                                    const target = e.currentTarget.value;
                                    e.currentTarget.value = '';
                                    if (target) actions.merge(album.id, target);
                                }}>
                                    <option value="">Merge into…</option>
                                    ${others.map(o => html`<option value=${o.id}>${actions.albumLabel(o)}</option>`)}
                                </select>
                            </label>`}
                        <button type="button" class="btn sm danger" onClick=${() => actions.removeAlbum(album.id)}>Remove album</button>
                    </div>
                </div>
            </div>
            ${validation.album.length > 0 && html`
                <ul class="up-album-issues">
                    ${validation.album.map(i => html`<li class=${i.level === 'info' ? 'notice' : 'warnbox'}>${i.message}</li>`)}
                </ul>`}
            <${MusicBrainzPanel} album=${album} tracks=${tracks} actions=${actions} />
            <${LibraryPanel} album=${album} actions=${actions} />
            <${TrackTable} album=${album} tracks=${tracks} issues=${validation.tracks} state=${state} actions=${actions} />
        </section>`;
}

function BulkBar({ count, actions, albums, canUndo, undoLabel }) {
    const [field, setField] = useState('artists');
    const [value, setValue] = useState('');
    const apply = () => {
        const parsed = field === 'explicit' ? (value === '' ? null : value === 'true') : L.parseFieldValue(field, value);
        actions.bulkSet(field, parsed);
    };
    return html`
        <div class="up-bulk" role="toolbar" aria-label="Edit the selected tracks">
            <div class="up-bulk-count"><b>${count}</b> selected</div>
            <form class="up-bulk-group" onSubmit=${e => {
                e.preventDefault();
                apply();
            }}>
                <label class="sr-only" for="bulk-field">Field</label>
                <select id="bulk-field" value=${field} onChange=${e => {
                    setField(e.currentTarget.value);
                    setValue('');
                }}>
                    ${BULK_FIELDS.map(([f, label]) => html`<option value=${f}>${label}</option>`)}
                </select>
                <label class="sr-only" for="bulk-value">Value</label>
                ${field === 'explicit'
                    ? html`<select id="bulk-value" value=${value} onChange=${e => setValue(e.currentTarget.value)}>
                        <option value="">Unknown</option><option value="true">Explicit</option><option value="false">Not explicit</option></select>`
                    : html`<input id="bulk-value" type="text" value=${value} placeholder=${PLACEHOLDERS[field] ?? 'New value'}
                        onInput=${e => setValue(e.currentTarget.value)} />`}
                <button type="submit" class="btn sm primary">Set</button>
                <button type="button" class="btn sm" title="Copy the value of the first selected track to the others" onClick=${() => actions.bulkFillDown(field)}>Fill down</button>
            </form>
            <div class="up-bulk-group">
                <button type="button" class="btn sm" onClick=${actions.bulkNumber}>Number 1…${count}</button>
                <button type="button" class="btn sm" onClick=${actions.bulkTitleCase}>Title Case</button>
                <button type="button" class="btn sm" title="Move feat. artists from the title into the artists" onClick=${actions.bulkStripFeat}>Split off feat.</button>
            </div>
            <div class="up-bulk-group">
                <label class="sr-only" for="bulk-move">Move to album</label>
                <select id="bulk-move" onChange=${e => {
                    const target = e.currentTarget.value;
                    e.currentTarget.value = '';
                    if (target) actions.moveSelected(target === 'new' ? null : target);
                }}>
                    <option value="">Move to…</option>
                    <option value="new">A new album (split)</option>
                    ${albums.map(a => html`<option value=${a.id}>${actions.albumLabel(a)}</option>`)}
                </select>
                <button type="button" class="btn sm danger" onClick=${actions.removeSelected}>Remove</button>
            </div>
            <div class="up-bulk-group up-bulk-end">
                <button type="button" class="btn sm" disabled=${!canUndo} title=${undoLabel ? `Undo: ${undoLabel}` : 'Nothing to undo'} onClick=${actions.undo}>Undo</button>
                <button type="button" class="ui-icon-button" aria-label="Clear the selection" onClick=${actions.clearSelection}><${NamedIcon} name="CLOSE" size=${18} /></button>
            </div>
        </div>`;
}

function UploadPanel({ state, actions, details }) {
    const ids = state.uploadOrder.filter(id => state.uploads[id]);
    if (!ids.length) return null;
    const list = ids.map(id => ({ id, ...state.uploads[id] }));
    const count = s => list.filter(u => u.status === s).length;
    const done = count('done');
    const failed = count('failed');
    const cancelled = count('cancelled');
    const active = count('uploading') + count('waiting') + count('processing');
    const total = list.reduce((s, u) => s + (u.total ?? 0), 0);
    const loaded = list.reduce((s, u) => s + (u.status === 'done' ? u.total ?? 0 : u.loaded ?? 0), 0);
    return html`
        <section class="card up-uploads" aria-labelledby="uploads-title">
            <div class="up-panel-head">
                <h2 id="uploads-title">Upload</h2>
                <span class="muted" aria-live="polite">${done} of ${list.length} done${failed ? ` · ${failed} failed` : ''}${cancelled ? ` · ${cancelled} cancelled` : ''} · ${L.formatBytes(loaded)} of ${L.formatBytes(total)}</span>
                <div class="up-panel-actions">
                    ${active > 0 && html`<button type="button" class="btn sm danger" onClick=${actions.cancelAll}>Cancel all</button>`}
                    ${(failed > 0 || cancelled > 0) && html`<button type="button" class="btn sm" onClick=${actions.retryFailed}>Retry ${failed + cancelled}</button>`}
                    ${done > 0 && !active && html`<button type="button" class="btn sm" onClick=${actions.clearUploaded}>Remove uploaded files from the list</button>`}
                </div>
            </div>
            <${Progress} value=${total ? loaded / total : 0} label="Overall upload progress" />
            <ol class="up-upload-list">
                ${list.map(u => {
                    const info = u.fileId ? details[u.fileId] : null;
                    const song = info && !info.missing ? info : null;
                    const albumName = song?.album?.name ?? u.meta?.album ?? u.album;
                    return html`
                        <li key=${u.id} class=${`up-upload up-upload-${u.status}`}>
                            <span class="up-upload-name" title=${u.path}>${song?.title ?? u.meta?.title ?? u.title}${albumName && html`<span class="muted"> · ${albumName}</span>`}</span>
                            <span class="up-upload-state">
                                ${u.status === 'uploading' && html`<${Progress} value=${u.total ? u.loaded / u.total : 0} label=${`Upload of ${u.title}`} />`}
                                ${u.status === 'waiting' && html`<span class="muted">Waiting</span>`}
                                ${u.status === 'uploading' && html`<span class="hint">${L.formatBytes(u.loaded)} of ${L.formatBytes(u.total)}</span>`}
                                ${u.status === 'processing' && html`<span class="muted up-inline"><span class="ui-spinner" aria-hidden="true"></span>Processing on the server…</span>`}
                                ${u.status === 'done' && html`<span class="up-ok"><${NamedIcon} name="CHECK" size=${16} />Done</span>`}
                                ${u.status === 'failed' && html`<span class="up-error-text">${u.error}</span>`}
                                ${u.status === 'cancelled' && html`<span class="muted">Cancelled</span>`}
                            </span>
                            <span class="up-upload-actions">
                                ${u.status === 'done' && info === null && html`<span class="hint">Looking up the song…</span>`}
                                ${song && html`<a href=${`/song/byId/${encodeURIComponent(song.id)}`} target="_blank" rel="noopener">Song</a>`}
                                ${song?.album?.id && html`<a href=${`/album/byId/${encodeURIComponent(song.album.id)}`} target="_blank" rel="noopener">Album</a>`}
                                ${u.status === 'done' && info?.missing && albumName && html`<a href=${`/album/search?${new URLSearchParams({ query: albumName, page: 0, pageSize: 10 })}`} target="_blank" rel="noopener"
                                    title="The new song was not found yet; this opens the album search">Album search</a>`}
                                ${(u.status === 'uploading' || u.status === 'waiting') && html`<button type="button" class="btn sm" onClick=${() => actions.cancelUpload(u.id)}>Cancel</button>`}
                                ${(u.status === 'failed' || u.status === 'cancelled') && html`<button type="button" class="btn sm" onClick=${() => actions.retry([u.id])}>Retry</button>`}
                            </span>
                        </li>`;
                })}
            </ol>
        </section>`;
}

function EmptyState({ onFiles, onFolder }) {
    return html`
        <div class="card up-empty">
            <div class="up-empty-icon"><${ControlIcon} name="upload" size=${40} /></div>
            <h2>Drop audio files, folders or zip archives anywhere on this page</h2>
            <p class="muted">FLAC, WAV, AIFF and ALAC are stored as they are. MP3, Ogg, Opus and AAC are accepted too; the server converts them to its lossless storage format, so their quality stays that of the source.</p>
            <div class="row up-empty-actions">
                <button type="button" class="btn primary" onClick=${onFiles}>Choose files</button>
                <button type="button" class="btn" onClick=${onFolder}>Choose a folder</button>
            </div>
            <ol class="up-steps">
                <li><b>Add</b><span>Files, whole folders and zip archives. Zips are unpacked in the browser.</span></li>
                <li><b>Check</b><span>Tags, file names and MusicBrainz fill in the details. Edit single cells or many tracks at once.</span></li>
                <li><b>Upload</b><span>Two files at a time, with progress. Every file is added to the library right after it arrives.</span></li>
            </ol>
        </div>`;
}

export function UploadPage({ shell }) {
    const { toast: say, authLost, confirm } = shell;
    const [state, setState] = useState(initialState);
    const stateRef = useRef(state);
    const dispatch = useCallback(action => {
        stateRef.current = reducer(stateRef.current, action);
        setState(stateRef.current);
    }, []);
    const [reading, setReading] = useState(null);
    const [dragging, setDragging] = useState(false);
    const [details, setDetails] = useState({});
    const filesInput = useRef(null);
    const folderInput = useRef(null);
    const lookupChain = useRef(Promise.resolve());
    const runner = useRef({ active: new Map(), queue: [] });

    const fail = useCallback(e => {
        if (e?.status === 401) authLost(SESSION_EXPIRED);
        else say(errorMessage(e), true);
    }, [authLost, say]);

    const validations = useMemo(() => {
        const out = {};
        for (const album of state.albums) out[album.id] = L.validateAlbum(albumTracks(state, album), album);
        return out;
    }, [state.albums, state.tracks]);

    const totals = useMemo(() => {
        let errors = 0;
        let warnings = 0;
        let firstProblem = null;
        for (const album of state.albums) {
            const v = validations[album.id];
            for (const id of album.trackIds) {
                for (const issue of v?.tracks[id] ?? []) {
                    if (issue.level === 'error') {
                        errors++;
                        firstProblem ??= id;
                    } else if (issue.level === 'warning') {
                        warnings++;
                    }
                }
            }
            warnings += (v?.album ?? []).filter(i => i.level === 'warning').length;
        }
        const tracks = state.albums.flatMap(a => a.trackIds);
        const pending = tracks.filter(id => !['done', 'waiting', 'uploading', 'processing'].includes(state.uploads[id]?.status));
        const active = tracks.filter(id => ['waiting', 'uploading', 'processing'].includes(state.uploads[id]?.status)).length;
        const size = pending.reduce((s, id) => s + (state.tracks[id]?.size ?? 0), 0);
        return { errors, warnings, firstProblem, count: tracks.length, pending, active, size };
    }, [state.albums, state.tracks, state.uploads, validations]);

    const apply = useCallback((label, fn) => dispatch({ type: 'apply', label, fn }), []);
    const patchAlbum = useCallback((id, patch) => dispatch({ type: 'patchAlbum', id, patch }), []);

    const checkTrackDuplicates = useCallback(async ids => {
        const tracks = ids.map(id => stateRef.current.tracks[id]).filter(Boolean);
        const found = {};
        const note = (trackId, song) => {
            const list = (found[trackId] ??= []);
            if (!list.some(s => s.id === song.id)) list.push({ id: song.id, title: song.title, album: song.album?.name ?? null });
        };
        try {
            const withIsrc = tracks.filter(t => t.meta.isrc);
            for (let i = 0; i < withIsrc.length; i += 40) {
                const chunk = withIsrc.slice(i, i + 40);
                const songs = await api.songsByIsrcs([...new Set(chunk.map(t => t.meta.isrc))]);
                for (const song of songs) {
                    for (const t of chunk) if (song.isrc && song.isrc.toUpperCase() === t.meta.isrc.toUpperCase()) note(t.id, song);
                }
            }
            const withMb = tracks.filter(t => t.meta.musicBrainzRecordingId);
            await mapLimit(withMb, 3, async t => {
                const songs = await api.songsByMbId(t.meta.musicBrainzRecordingId);
                songs.forEach(song => note(t.id, song));
            });
        } catch (e) {
            if (e?.status === 401) {
                authLost(SESSION_EXPIRED);
                return;
            }
        }
        dispatch({ type: 'patchTracks', patches: Object.fromEntries(tracks.map(t => [t.id, { library: found[t.id] ?? [] }])) });
    }, [authLost]);

    const checkLibraryAlbums = useCallback(async (albumId, releaseId) => {
        const s = stateRef.current;
        const album = s.albums.find(a => a.id === albumId);
        if (!album) return;
        const hints = albumHints(albumTracks(s, album));
        const matches = [];
        const add = list => list.forEach(a => {
            if (a && !matches.some(m => m.id === a.id)) matches.push(a);
        });
        try {
            if (releaseId) add(await api.libraryAlbumsByMbId(releaseId));
            if (hints.title) add(L.libraryAlbumMatches(await api.searchLibraryAlbums(hints.title), hints.title, hints.artists));
        } catch (e) {
            if (e?.status === 401) authLost(SESSION_EXPIRED);
            return;
        }
        patchAlbum(albumId, a => ({ library: { ...a.library, status: 'done', matches: matches.slice(0, 5) } }));
    }, [authLost, patchAlbum]);

    const runLookup = useCallback(async (albumId, manual = null) => {
        const s = stateRef.current;
        const album = s.albums.find(a => a.id === albumId);
        if (!album) return;
        const tracks = albumTracks(s, album);
        const hints = albumHints(tracks);
        const title = manual?.title ?? hints.title;
        const artists = manual ? L.parseList(manual.artist) : hints.artists;
        const ref = manual ? L.parseMbReleaseRef(manual.ref) : null;
        if (!ref && !hints.releaseId && !hints.barcode && !(title && artists.length) && !manual) {
            patchAlbum(albumId, a => ({ mb: { ...a.mb, status: 'needsInput' } }));
            await checkLibraryAlbums(albumId, null);
            return;
        }
        if (manual && !ref && !(title && artists.length)) {
            say('Enter an album and an artist, or a MusicBrainz release link.', true);
            return;
        }
        patchAlbum(albumId, a => ({ mb: { ...a.mb, status: 'searching', error: null }, search: manual }));
        const releases = [];
        const push = r => {
            if (r?.id) releases.push(r);
        };
        try {
            if (ref) push(await api.mbRelease(ref));
            if (!manual && hints.releaseId) push(await api.mbRelease(hints.releaseId));
            if (!manual && hints.barcode) push(await api.mbReleaseByBarcode(hints.barcode, hints.artists));
            if (!ref && title && artists.length) push(await api.mbSearchRelease(title, artists));
            const groups = [...new Set(releases.map(r => r.releaseGroup?.id ?? r['release-group']?.id).filter(Boolean))].slice(0, 2);
            for (const group of groups) {
                const list = await api.mbReleasesByGroup(group);
                list.forEach(r => push(r.releaseGroup || r['release-group'] ? r : { ...r, releaseGroup: { id: group } }));
            }
            const ranked = L.rankCandidates(releases, tracks, { ...hints, title });
            patchAlbum(albumId, a => ({ mb: { ...a.mb, status: ranked.length ? 'ready' : 'empty', candidates: ranked, choosing: a.mb.applied ? true : a.mb.choosing } }));
        } catch (e) {
            if (e?.status === 401) {
                authLost(SESSION_EXPIRED);
                return;
            }
            patchAlbum(albumId, a => ({ mb: { ...a.mb, status: 'error', error: errorMessage(e) } }));
        }
        if (!manual) await checkLibraryAlbums(albumId, hints.releaseId);
    }, [authLost, checkLibraryAlbums, patchAlbum, say]);

    const lookup = useCallback((albumId, manual = null) => {
        lookupChain.current = lookupChain.current.then(() => runLookup(albumId, manual)).catch(e => console.error(e));
        return lookupChain.current;
    }, [runLookup]);

    const ingest = useCallback(async inputs => {
        if (!inputs.length) return;
        setReading({ done: 0, total: 0, status: 'Looking at the files…' });
        try {
            const expanded = await expandInputs(inputs, status => setReading(r => ({ ...r, status })));
            const known = new Set(Object.values(stateRef.current.tracks).map(t => `${t.path}|${t.size}`));
            const fresh = expanded.audio.filter(a => !known.has(`${a.path}|${a.size}`));
            const duplicates = expanded.audio.length - fresh.length;
            setReading({ done: 0, total: fresh.length, status: 'Reading tags…' });
            let done = 0;
            const tracks = await mapLimit(fresh, READ_CONCURRENCY, async item => {
                const t = await readTrack(item);
                done++;
                if (done % 3 === 0 || done === fresh.length) setReading(r => ({ ...r, done }));
                return t;
            });
            const covers = {};
            for (const image of expanded.images) {
                const folder = L.albumFolder(image.path);
                const rank = L.coverRank(image.path);
                if (!covers[folder] || rank > covers[folder].rank) {
                    covers[folder] = { rank, blob: image.blob, source: /\.zip\//i.test(image.path) || inputs.some(i => /\.zip$/i.test(i.path) && image.path.startsWith(i.path.replace(/\.zip$/i, ''))) ? 'archive' : 'folder' };
                }
            }
            const newAlbumIds = [];
            if (tracks.length) {
                const current = stateRef.current;
                const byKey = new Map(current.albums.map(a => [a.key, a]));
                const groups = L.groupTracks(tracks);
                const byId = Object.fromEntries(tracks.map(t => [t.id, t]));
                const additions = [];
                const appended = {};
                for (const group of groups) {
                    const existing = byKey.get(group.key);
                    if (existing) {
                        appended[existing.id] = group.trackIds;
                        continue;
                    }
                    const groupTracks = L.fillAlbumDefaults(group.trackIds.map(id => byId[id]), byId[group.trackIds[0]].pathArtist);
                    groupTracks.forEach(t => {
                        byId[t.id] = t;
                    });
                    const folderCover = covers[group.folder];
                    const embedded = groupTracks.find(t => t.picture)?.picture;
                    const cover = folderCover ? { blob: folderCover.blob, source: folderCover.source } : embedded ? { blob: embedded, source: 'embedded' } : null;
                    const album = emptyAlbum(group.key, group.folder, L.sortTracks(groupTracks).map(t => t.id), cover);
                    additions.push(album);
                    newAlbumIds.push(album.id);
                }
                apply(null, s => {
                    const nextTracks = { ...s.tracks };
                    Object.values(byId).forEach(t => {
                        nextTracks[t.id] = t;
                    });
                    const albums = s.albums.map(a => (appended[a.id]
                        ? { ...a, trackIds: L.sortTracks([...a.trackIds, ...appended[a.id]].map(id => nextTracks[id]).filter(Boolean)).map(t => t.id) }
                        : a));
                    return { tracks: nextTracks, albums: [...albums, ...additions] };
                });
            }
            const notes = [];
            if (tracks.length) notes.push(`${tracks.length} ${tracks.length === 1 ? 'file' : 'files'} added`);
            if (duplicates) notes.push(`${duplicates} already in the list`);
            if (expanded.skipped.length) notes.push(`${expanded.skipped.length} skipped (not audio)`);
            if (expanded.problems.length) notes.push(expanded.problems.slice(0, 3).join(' '));
            if (notes.length) say(`${notes.join(', ')}.`, !tracks.length && (expanded.problems.length > 0 || !duplicates));
            else say('No audio files found.', true);
            newAlbumIds.forEach(id => lookup(id));
            if (tracks.length) checkTrackDuplicates(tracks.map(t => t.id));
        } catch (e) {
            fail(e);
        } finally {
            setReading(null);
        }
    }, [apply, checkTrackDuplicates, fail, lookup, say]);

    useEffect(() => {
        let depth = 0;
        const hasFiles = e => [...(e.dataTransfer?.types ?? [])].includes('Files');
        const enter = e => {
            if (!hasFiles(e)) return;
            depth++;
            setDragging(true);
        };
        const leave = e => {
            if (!hasFiles(e)) return;
            depth = Math.max(0, depth - 1);
            if (!depth) setDragging(false);
        };
        const over = e => {
            if (!hasFiles(e)) return;
            e.preventDefault();
            e.dataTransfer.dropEffect = 'copy';
        };
        const drop = e => {
            if (!hasFiles(e)) return;
            e.preventDefault();
            depth = 0;
            setDragging(false);
            collectDropped(e.dataTransfer).then(ingest).catch(fail);
        };
        window.addEventListener('dragenter', enter);
        window.addEventListener('dragleave', leave);
        window.addEventListener('dragover', over);
        window.addEventListener('drop', drop);
        return () => {
            window.removeEventListener('dragenter', enter);
            window.removeEventListener('dragleave', leave);
            window.removeEventListener('dragover', over);
            window.removeEventListener('drop', drop);
        };
    }, [ingest, fail]);

    const pendingWork = totals.pending.length > 0 || totals.active > 0;
    useEffect(() => {
        if (!pendingWork) return undefined;
        const warn = e => {
            e.preventDefault();
            e.returnValue = '';
        };
        window.addEventListener('beforeunload', warn);
        return () => window.removeEventListener('beforeunload', warn);
    }, [pendingWork]);

    const selectedIds = useMemo(() => state.albums.flatMap(a => a.trackIds).filter(id => state.selected[id]), [state.albums, state.selected]);

    useEffect(() => {
        const onKey = e => {
            const inField = e.target.closest?.('input,textarea,select,[contenteditable=true]');
            if (inField || document.querySelector('dialog[open]')) return;
            if ((e.ctrlKey || e.metaKey) && !e.shiftKey && e.key.toLowerCase() === 'z' && stateRef.current.history.length) {
                e.preventDefault();
                const label = stateRef.current.history[stateRef.current.history.length - 1].label;
                dispatch({ type: 'undo' });
                say(`Undone: ${label}.`);
            } else if (e.key === 'Escape' && Object.keys(stateRef.current.selected).length) {
                dispatch({ type: 'select', selected: {}, anchor: null });
            }
        };
        window.addEventListener('keydown', onKey);
        return () => window.removeEventListener('keydown', onKey);
    }, [say]);

    const missingDetails = useMemo(() => state.uploadOrder.map(id => state.uploads[id])
        .filter(u => u?.status === 'done' && u.fileId && details[u.fileId] === undefined), [state.uploads, state.uploadOrder, details]);
    useEffect(() => {
        if (!missingDetails.length) return undefined;
        const batch = missingDetails.slice(0, 20);
        setDetails(d => ({ ...d, ...Object.fromEntries(batch.map(u => [u.fileId, null])) }));
        mapLimit(batch, 2, async u => {
            let song = null;
            try {
                song = await api.findUploadedSong(u.fileId, u.meta ?? {});
            } catch (e) {
                song = null;
            }
            setDetails(d => ({ ...d, [u.fileId]: song ?? { missing: true } }));
        });
        return undefined;
    }, [missingDetails]);

    const pump = useCallback(() => {
        const r = runner.current;
        while (r.active.size < UPLOAD_CONCURRENCY && r.queue.length) {
            const id = r.queue.shift();
            const s = stateRef.current;
            const track = s.tracks[id];
            const album = s.albums.find(a => a.trackIds.includes(id));
            if (!track || s.uploads[id]?.status !== 'waiting') continue;
            const controller = new AbortController();
            r.active.set(id, controller);
            const cover = album?.cover && (album.cover.source === 'dropped' || (!track.picture && album.cover.source !== 'embedded')) ? album.cover.blob : null;
            dispatch({ type: 'upload', patches: { [id]: { status: 'uploading', loaded: 0, total: track.size, error: null } } });
            let last = 0;
            const meta = L.uploadMetadata(track.meta);
            api.uploadOne(track.blob, track.name, meta, {
                cover,
                signal: controller.signal,
                onSent: () => dispatch({ type: 'upload', patches: { [id]: { status: 'processing', loaded: track.size } } }),
                onProgress: (loaded, total) => {
                    const now = performance.now();
                    if (now - last < 150 && loaded < total) return;
                    last = now;
                    dispatch({ type: 'upload', patches: { [id]: { loaded, total } } });
                },
            }).then(result => {
                dispatch({ type: 'upload', patches: { [id]: { status: 'done', loaded: track.size, fileId: result.fileId ?? null, meta } } });
            }).catch(e => {
                if (e?.name === 'AbortError') {
                    dispatch({ type: 'upload', patches: { [id]: { status: 'cancelled' } } });
                    return;
                }
                if (e?.status === 401) {
                    dispatch({ type: 'upload', patches: { [id]: { status: 'failed', error: 'Signed out' } } });
                    authLost(SESSION_EXPIRED);
                    return;
                }
                const message = e?.status === 404 ? 'The server has no upload route for this (is it up to date?).' : errorMessage(e);
                dispatch({ type: 'upload', patches: { [id]: { status: 'failed', error: message } } });
            }).finally(() => {
                r.active.delete(id);
                pump();
            });
        }
    }, [authLost]);

    const enqueue = useCallback(ids => {
        const s = stateRef.current;
        const patches = {};
        for (const id of ids) {
            const t = s.tracks[id];
            if (!t || ['uploading', 'processing', 'done'].includes(s.uploads[id]?.status)) continue;
            patches[id] = { status: 'waiting', loaded: 0, total: t.size, error: null, title: t.meta.title ?? t.name, album: t.meta.album, path: t.path };
            if (!runner.current.queue.includes(id)) runner.current.queue.push(id);
        }
        dispatch({ type: 'upload', patches });
        pump();
    }, [pump]);

    const startUpload = async () => {
        if (totals.errors) {
            say(`Fix ${totals.errors} ${totals.errors === 1 ? 'error' : 'errors'} first.`, true);
            return;
        }
        const ids = totals.pending;
        if (!ids.length) return;
        if (totals.warnings) {
            const ok = await confirm({
                title: 'Upload with warnings?',
                message: `${totals.warnings} ${totals.warnings === 1 ? 'warning is' : 'warnings are'} still open, for example files that may already be in the library. Upload ${ids.length} ${ids.length === 1 ? 'file' : 'files'} anyway?`,
                confirmLabel: 'Upload',
            });
            if (!ok) return;
        }
        enqueue(ids);
    };

    const goToProblem = () => {
        const id = totals.firstProblem;
        const row = id && document.querySelector(`tr[data-track="${id}"]`);
        const input = row?.querySelector('[aria-invalid=true]') ?? row?.querySelector('input[type=text]');
        row?.scrollIntoView({ block: 'center', behavior: 'smooth' });
        input?.focus({ preventScroll: true });
    };

    const selectionOrdered = () => {
        const s = stateRef.current;
        return s.albums.flatMap(a => a.trackIds).filter(id => s.selected[id]);
    };

    const editSelected = (label, fn) => {
        const ids = selectionOrdered();
        if (!ids.length) return;
        apply(label, s => {
            const updated = fn(ids.map(id => s.tracks[id]));
            const tracks = { ...s.tracks };
            updated.forEach(t => {
                tracks[t.id] = t;
            });
            return { tracks };
        });
    };

    const moveTracks = (ids, targetId, label) => {
        apply(label, s => {
            const drop = new Set(ids);
            let albums = s.albums.map(a => ({ ...a, trackIds: a.trackIds.filter(id => !drop.has(id)) }));
            let target = albums.find(a => a.id === targetId);
            const tracks = { ...s.tracks };
            if (!target) {
                const source = s.albums.find(a => a.trackIds.includes(ids[0]));
                target = emptyAlbum(`split:${newId('k')}`, source?.folder ?? '', [], source?.cover ?? null);
                albums.push(target);
            } else {
                const ref = albumTracks(s, target)[0]?.meta;
                if (ref) {
                    ids.forEach(id => {
                        tracks[id] = {
                            ...tracks[id],
                            match: null,
                            meta: {
                                ...tracks[id].meta,
                                album: ref.album, albumArtists: [...ref.albumArtists], releaseDate: ref.releaseDate, barcode: ref.barcode,
                                musicBrainzReleaseId: ref.musicBrainzReleaseId, musicBrainzReleaseGroupId: ref.musicBrainzReleaseGroupId,
                            },
                        };
                    });
                }
            }
            albums = albums.map(a => (a.id === target.id
                ? { ...a, trackIds: L.sortTracks([...a.trackIds, ...ids].map(id => tracks[id])).map(t => t.id) }
                : a)).filter(a => a.trackIds.length);
            return { albums, tracks };
        });
    };

    const actions = {
        patchAlbum,
        lookup: albumId => lookup(albumId),
        searchManual: (albumId, query) => lookup(albumId, query),
        albumLabel: a => {
            const tracks = albumTracks(stateRef.current, a);
            const name = L.commonValue(tracks, 'album');
            return `${name.mixed ? 'Mixed names' : name.value || 'Untitled album'} (${tracks.length})`;
        },
        editTracks: (ids, field, value, label) => apply(label, s => {
            const tracks = { ...s.tracks };
            L.setField(ids.map(id => s.tracks[id]).filter(Boolean), field, value).forEach(t => {
                tracks[t.id] = t;
            });
            return { tracks };
        }),
        select: (albumId, id, { shift, toggle }) => {
            const s = stateRef.current;
            const album = s.albums.find(a => a.id === albumId);
            if (shift && s.anchor && album?.trackIds.includes(s.anchor)) {
                const range = L.rangeBetween(album.trackIds, s.anchor, id);
                const selected = toggle ? { ...s.selected } : {};
                range.forEach(r => {
                    selected[r] = true;
                });
                dispatch({ type: 'select', selected });
            } else if (toggle) {
                const selected = { ...s.selected };
                if (selected[id]) delete selected[id];
                else selected[id] = true;
                dispatch({ type: 'select', selected, anchor: id });
            } else {
                dispatch({ type: 'select', selected: { [id]: true }, anchor: id });
            }
        },
        selectAlbum: (albumId, on) => {
            const s = stateRef.current;
            const album = s.albums.find(a => a.id === albumId);
            if (!album) return;
            const selected = { ...s.selected };
            album.trackIds.forEach(id => {
                if (on) selected[id] = true;
                else delete selected[id];
            });
            dispatch({ type: 'select', selected, anchor: album.trackIds[0] });
        },
        clearSelection: () => dispatch({ type: 'select', selected: {}, anchor: null }),
        sortAlbum: albumId => apply('Sort tracks', s => ({
            albums: s.albums.map(a => (a.id === albumId ? { ...a, trackIds: L.sortTracks(albumTracks(s, a)).map(t => t.id) } : a)),
        })),
        setCover: (albumId, file) => apply('Replace cover', s => ({
            albums: s.albums.map(a => (a.id === albumId ? { ...a, cover: { blob: file, source: 'dropped' } } : a)),
        })),
        applyRelease: (albumId, release) => {
            const s = stateRef.current;
            const album = s.albums.find(a => a.id === albumId);
            if (!album) return;
            const files = albumTracks(s, album);
            const mbTracks = L.releaseTracks(release);
            const { assignments } = L.matchRelease(files, mbTracks);
            apply('Use MusicBrainz release', st => {
                const tracks = { ...st.tracks };
                for (const file of files) {
                    const a = assignments[file.id];
                    const mbTrack = a ? mbTracks.find(t => t.key === a.key) : null;
                    tracks[file.id] = { ...file, meta: L.applyRelease(file.meta, release, mbTrack), match: a ? { key: a.key, score: a.score } : { key: null, score: 0 } };
                }
                const albums = st.albums.map(x => (x.id === albumId ? {
                    ...x,
                    trackIds: L.sortTracks(x.trackIds.map(id => tracks[id]).filter(Boolean)).map(t => t.id),
                    mb: { ...x.mb, applied: release.id, release, mbTracks, choosing: false },
                } : x));
                return { tracks, albums };
            });
            const unmatched = files.length - Object.keys(assignments).length;
            say(unmatched ? `Release applied. ${unmatched} ${unmatched === 1 ? 'file has' : 'files have'} no matching track.` : 'Release applied to all files.');
            checkLibraryAlbums(albumId, release.id);
            setTimeout(() => checkTrackDuplicates(files.map(f => f.id)), 0);
        },
        setMatch: (albumId, trackId, key) => apply('Change match', s => {
            const album = s.albums.find(a => a.id === albumId);
            if (!album?.mb.release) return null;
            const tracks = { ...s.tracks };
            const track = tracks[trackId];
            const previous = track.match?.key ?? null;
            const mbTrack = key ? album.mb.mbTracks.find(t => t.key === key) : null;
            tracks[trackId] = { ...track, match: { key, score: key ? 1 : 0, manual: true }, meta: mbTrack ? L.applyRelease(track.meta, album.mb.release, mbTrack) : track.meta };
            if (key) {
                const other = album.trackIds.find(id => id !== trackId && tracks[id]?.match?.key === key);
                if (other) {
                    const swap = previous ? album.mb.mbTracks.find(t => t.key === previous) : null;
                    tracks[other] = {
                        ...tracks[other],
                        match: { key: previous, score: previous ? 1 : 0, manual: true },
                        meta: swap ? L.applyRelease(tracks[other].meta, album.mb.release, swap) : tracks[other].meta,
                    };
                }
            }
            return { tracks };
        }),
        attach: (albumId, libraryAlbum) => apply('Add to library album', s => {
            const album = s.albums.find(a => a.id === albumId);
            if (!album) return null;
            const tracks = { ...s.tracks };
            const names = L.creditNames(libraryAlbum.artists);
            album.trackIds.forEach(id => {
                const meta = tracks[id].meta;
                tracks[id] = {
                    ...tracks[id],
                    meta: {
                        ...meta,
                        album: libraryAlbum.name,
                        albumArtists: names.length ? names : meta.albumArtists,
                        barcode: libraryAlbum.barcode || meta.barcode,
                        musicBrainzReleaseId: libraryAlbum.musicBrainzId || meta.musicBrainzReleaseId,
                        releaseDate: meta.releaseDate || libraryAlbum.releaseDate || null,
                    },
                };
            });
            return {
                tracks,
                albums: s.albums.map(a => (a.id === albumId ? { ...a, library: { ...a.library, attachedId: libraryAlbum.id } } : a)),
            };
        }),
        detach: () => {
            const last = stateRef.current.history[stateRef.current.history.length - 1];
            if (last?.label === 'Add to library album') dispatch({ type: 'undo' });
            else say('Change the album fields to move the files to another album.');
        },
        removeTracks: ids => apply(ids.length === 1 ? 'Remove file' : 'Remove files', s => removeTracksFrom(s, ids)),
        removeAlbum: albumId => apply('Remove album', s => {
            const album = s.albums.find(a => a.id === albumId);
            return album ? removeTracksFrom(s, album.trackIds) : null;
        }),
        merge: (fromId, toId) => {
            const from = stateRef.current.albums.find(a => a.id === fromId);
            if (from) moveTracks(from.trackIds, toId, 'Merge albums');
        },
        moveSelected: targetId => {
            const ids = selectionOrdered();
            if (ids.length) moveTracks(ids, targetId, targetId ? 'Move tracks' : 'Split into a new album');
        },
        removeSelected: () => {
            const ids = selectionOrdered();
            if (ids.length) apply(ids.length === 1 ? 'Remove file' : 'Remove files', s => removeTracksFrom(s, ids));
        },
        bulkSet: (field, value) => {
            const label = BULK_FIELDS.find(f => f[0] === field)?.[1] ?? field;
            editSelected(`Set ${label.toLowerCase()}`, tracks => L.setField(tracks, field, value));
        },
        bulkFillDown: field => editSelected('Fill down', tracks => L.fillDown(tracks, field)),
        bulkNumber: () => editSelected('Number tracks', tracks => L.numberSequentially(tracks)),
        bulkTitleCase: () => editSelected('Title case', L.titleCaseTracks),
        bulkStripFeat: () => editSelected('Split off feat.', L.stripFeatTracks),
        undo: () => {
            const last = stateRef.current.history[stateRef.current.history.length - 1];
            if (!last) return;
            dispatch({ type: 'undo' });
            say(`Undone: ${last.label}.`);
        },
        cancelUpload: id => {
            const r = runner.current;
            r.queue = r.queue.filter(q => q !== id);
            const active = r.active.get(id);
            if (active) active.abort();
            else dispatch({ type: 'upload', patches: { [id]: { status: 'cancelled' } } });
        },
        cancelAll: () => {
            const r = runner.current;
            const waiting = r.queue;
            r.queue = [];
            dispatch({ type: 'upload', patches: Object.fromEntries(waiting.map(id => [id, { status: 'cancelled' }])) });
            r.active.forEach(c => c.abort());
        },
        retry: ids => enqueue(ids),
        retryFailed: () => enqueue(stateRef.current.uploadOrder.filter(id => ['failed', 'cancelled'].includes(stateRef.current.uploads[id]?.status))),
        clearUploaded: () => {
            const s = stateRef.current;
            const ids = s.uploadOrder.filter(id => s.uploads[id]?.status === 'done');
            apply(null, st => removeTracksFrom(st, ids));
            dispatch({ type: 'dropUploads', ids });
        },
    };

    const clearAll = async () => {
        if (runner.current.active.size) {
            say('Cancel the running uploads first.', true);
            return;
        }
        const ok = await confirm({ title: 'Clear the list?', message: 'All files and your edits are removed from this page. Nothing is deleted on the server.', confirmLabel: 'Clear', danger: true });
        if (ok) {
            runner.current.queue = [];
            dispatch({ type: 'clear' });
        }
    };

    const pickFiles = e => {
        const files = [...(e.currentTarget.files ?? [])];
        e.currentTarget.value = '';
        ingest(files.map(file => ({ file, path: file.webkitRelativePath || file.name })));
    };

    const empty = !state.albums.length;
    const lastLabel = state.history[state.history.length - 1]?.label;

    return html`
        <main class="upload" aria-busy=${reading ? 'true' : 'false'}>
            <div class="up-head">
                <div>
                    <h1 class="page-title">Upload music</h1>
                    <p class="muted up-sub">Add files to the library. Check the details before you upload; they are written into the stored files.</p>
                </div>
            </div>
            <input ref=${filesInput} type="file" multiple accept=${ACCEPT} hidden onChange=${pickFiles} />
            <input ref=${folderInput} type="file" webkitdirectory=${true} directory="" multiple hidden onChange=${pickFiles} />
            ${empty && !reading && html`<${EmptyState} onFiles=${() => filesInput.current.click()} onFolder=${() => folderInput.current.click()} />`}
            ${reading && html`
                <div class="card up-reading" role="status">
                    <div class="up-inline"><span class="ui-spinner" aria-hidden="true"></span><b>${reading.status}</b>${reading.total > 0 && html`<span class="muted">${reading.done} of ${reading.total}</span>`}</div>
                    <${Progress} value=${reading.total ? reading.done / reading.total : 0} label="Reading files" />
                </div>`}
            ${!empty && html`
                <div class="up-summary" role="region" aria-label="Summary">
                    <div class="up-summary-text">
                        <b>${state.albums.length} ${state.albums.length === 1 ? 'album' : 'albums'} · ${totals.count} ${totals.count === 1 ? 'track' : 'tracks'}</b>
                        <span class="muted">${L.formatBytes(totals.size)} to upload</span>
                        ${totals.errors > 0 && html`<button type="button" class="ui-badge ui-tone-error up-pill up-pill-btn" onClick=${goToProblem}>${totals.errors} ${totals.errors === 1 ? 'error' : 'errors'} · show</button>`}
                        ${totals.warnings > 0 && html`<${Pill} tone="warning">${totals.warnings} ${totals.warnings === 1 ? 'warning' : 'warnings'}<//>`}
                    </div>
                    <div class="up-summary-actions">
                        <button type="button" class="btn sm" onClick=${() => filesInput.current.click()}>Add files</button>
                        <button type="button" class="btn sm" onClick=${() => folderInput.current.click()}>Add folder</button>
                        <button type="button" class="btn sm" disabled=${!state.history.length} title=${lastLabel ? `Undo: ${lastLabel} (Ctrl+Z)` : 'Nothing to undo'} onClick=${actions.undo}>Undo</button>
                        <button type="button" class="btn sm" onClick=${clearAll}>Clear</button>
                        <button type="button" class="btn primary" disabled=${!totals.pending.length || totals.errors > 0}
                            title=${totals.errors ? 'Fix the errors first' : ''} onClick=${startUpload}>
                            ${totals.pending.length ? `Upload ${totals.pending.length} ${totals.pending.length === 1 ? 'file' : 'files'}` : totals.active ? 'Uploading…' : 'All uploaded'}
                        </button>
                    </div>
                </div>`}
            <${UploadPanel} state=${state} actions=${actions} details=${details} />
            ${state.albums.map(album => html`
                <${AlbumCard} key=${album.id} album=${album} tracks=${albumTracks(state, album)} validation=${validations[album.id]}
                    state=${state} actions=${actions} albums=${state.albums} />`)}
            ${selectedIds.length > 0 && html`<${BulkBar} count=${selectedIds.length} actions=${actions} albums=${state.albums}
                canUndo=${state.history.length > 0} undoLabel=${lastLabel} />`}
            ${dragging && html`<div class="up-drop" aria-hidden="true"><div><${ControlIcon} name="upload" size=${44} /><b>Drop to add the files</b><span>Audio files, folders and zip archives</span></div></div>`}
        </main>`;
}
