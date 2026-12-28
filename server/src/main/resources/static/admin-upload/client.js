import { apiFetch, apiJson, HttpError } from '../admin/session.js';

export const UPLOAD_REQUEST = {
    url: '/customAudio/upload',
    fileField: 'file',
    metadataField: 'metadata',
    coverField: 'cover',
};

const UPLOAD_ERRORS = {
    400: 'The server refused the request',
    403: 'This account may not upload (it needs the EDIT capability).',
    413: 'Too large: files up to 4 GiB, covers up to 32 MiB.',
    415: 'The server did not accept the request format.',
    422: 'The server could not import the file',
};

function authToken() {
    const parts = `; ${document.cookie}`.split('; synara-auth=');
    return parts.length === 2 ? parts.pop().split(';').shift() : null;
}

function responseId(text) {
    try {
        const body = JSON.parse(text);
        return typeof body === 'string' ? body : body?.id ?? null;
    } catch (e) {
        return text?.trim().replace(/^"|"$/g, '') || null;
    }
}

function uploadError(xhr) {
    const detail = (xhr.responseText || '').trim().replace(/^"|"$/g, '');
    const known = UPLOAD_ERRORS[xhr.status];
    const message = known && detail && !known.endsWith('.') ? `${known}: ${detail}` : known ?? (detail || `${xhr.status} ${xhr.statusText}`);
    return new HttpError(xhr.status, message);
}

function sendOnce(file, fileName, metadata, cover, onProgress, onSent, signal) {
    return new Promise((resolve, reject) => {
        const form = new FormData();
        form.append(UPLOAD_REQUEST.metadataField, JSON.stringify(metadata));
        if (cover) form.append(UPLOAD_REQUEST.coverField, cover, cover.name || `cover.${(cover.type.split('/')[1] || 'jpg').replace('jpeg', 'jpg')}`);
        form.append(UPLOAD_REQUEST.fileField, file, fileName);
        const xhr = new XMLHttpRequest();
        const abort = () => xhr.abort();
        xhr.open('POST', UPLOAD_REQUEST.url);
        xhr.withCredentials = true;
        const token = authToken();
        if (token) xhr.setRequestHeader('Authorization', `Bearer ${token}`);
        xhr.upload.onprogress = e => {
            if (e.lengthComputable) onProgress?.(e.loaded, e.total);
        };
        xhr.upload.onload = () => onSent?.();
        xhr.onload = () => {
            signal?.removeEventListener('abort', abort);
            if (xhr.status >= 200 && xhr.status < 300) resolve({ fileId: responseId(xhr.responseText) });
            else reject(uploadError(xhr));
        };
        xhr.onerror = () => {
            signal?.removeEventListener('abort', abort);
            reject(new HttpError(0, 'The connection to the server failed.'));
        };
        xhr.onabort = () => {
            signal?.removeEventListener('abort', abort);
            reject(new DOMException('Upload cancelled', 'AbortError'));
        };
        if (signal?.aborted) {
            reject(new DOMException('Upload cancelled', 'AbortError'));
            return;
        }
        signal?.addEventListener('abort', abort, { once: true });
        xhr.send(form);
    });
}

export async function uploadOne(file, fileName, metadata, { cover = null, onProgress, onSent, signal } = {}) {
    try {
        return await sendOnce(file, fileName, metadata, cover, onProgress, onSent, signal);
    } catch (e) {
        if (e.status !== 401) throw e;
        const check = await apiFetch('/userInfo');
        if (!check.ok) throw e;
        return sendOnce(file, fileName, metadata, cover, onProgress, onSent, signal);
    }
}

const query = params => {
    const search = new URLSearchParams();
    for (const [key, value] of Object.entries(params)) {
        if (value == null) continue;
        if (Array.isArray(value)) value.forEach(v => search.append(key, v));
        else search.append(key, value);
    }
    return search.toString();
};

async function getOrNull(url) {
    try {
        return await apiJson(url);
    } catch (e) {
        if (e.status === 404 || e.status === 204) return null;
        throw e;
    }
}

export const mbRelease = id => getOrNull(`/musicBrainz/release/${encodeURIComponent(id)}`);

export const mbSearchRelease = (title, artists) => getOrNull(`/musicBrainz/release?${query({ title, artists })}`);

export const mbReleaseByBarcode = (barcode, artists) => getOrNull(`/musicBrainz/releaseByBarcode?${query({ barcode, artists })}`);

export const mbReleasesByGroup = async id => (await getOrNull(`/musicBrainz/releasesByReleaseGroup/${encodeURIComponent(id)}`)) ?? [];

export const libraryAlbumsByMbId = async id => (await getOrNull(`/album/byMusicBrainzId/${encodeURIComponent(id)}`)) ?? [];

export const searchLibraryAlbums = async text => (await getOrNull(`/album/search?${query({ query: text, page: 0, pageSize: 10 })}`))?.data ?? [];

export const songsByMbId = async id => (await getOrNull(`/song/byMusicBrainzId/${encodeURIComponent(id)}`)) ?? [];

export async function songsByIsrcs(isrcs) {
    if (!isrcs.length) return [];
    const tracks = isrcs.map(isrc => ({ id: '', title: '', duration: '-PT0.001S', images: [], isrc }));
    return (await getOrNull(`/song/byOriginalTracks?${query({ tracks: JSON.stringify(tracks) })}`)) ?? [];
}

export const searchSongs = async text => (await getOrNull(`/song/search?${query({ query: text, explicit: true, page: 0, pageSize: 25 })}`))?.data ?? [];

export async function findUploadedSong(fileId, metadata) {
    if (!fileId) return null;
    const stored = song => typeof song?.path === 'string' && song.path.includes(fileId);
    const lookups = [];
    if (metadata.musicBrainzRecordingId) lookups.push(() => songsByMbId(metadata.musicBrainzRecordingId));
    if (metadata.isrc) lookups.push(() => songsByIsrcs([metadata.isrc]));
    if (metadata.title) lookups.push(() => searchSongs([metadata.title, ...(metadata.artists ?? []).slice(0, 1)].join(' ')));
    for (const lookup of lookups) {
        const song = (await lookup()).find(stored);
        if (song) return song;
    }
    return null;
}

export const imageUrl = (id, size = 160) => `/image/imageData/${encodeURIComponent(id)}?size=${size}`;
