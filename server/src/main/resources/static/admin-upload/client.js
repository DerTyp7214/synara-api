import { apiFetch, apiJson, HttpError } from '../admin/session.js';

export const UPLOAD_REQUEST = {
    url: '/customAudio/upload',
    fileField: 'file',
    metadataField: 'metadata',
    coverField: 'cover',
};

function responseIds(text) {
    if (!text) return {};
    let body;
    try {
        body = JSON.parse(text);
    } catch (e) {
        body = text.trim();
    }
    if (typeof body === 'string') return { songId: body || null };
    if (body && typeof body === 'object') {
        return {
            songId: body.songId ?? body.id ?? body.song?.id ?? null,
            albumId: body.albumId ?? body.album?.id ?? body.song?.album?.id ?? null,
        };
    }
    return {};
}

function sendOnce(file, fileName, metadata, cover, onProgress, signal) {
    return new Promise((resolve, reject) => {
        const form = new FormData();
        form.append(UPLOAD_REQUEST.metadataField, new Blob([JSON.stringify(metadata)], { type: 'application/json' }), 'metadata.json');
        if (cover) form.append(UPLOAD_REQUEST.coverField, cover, cover.name || `cover.${(cover.type.split('/')[1] || 'jpg').replace('jpeg', 'jpg')}`);
        form.append(UPLOAD_REQUEST.fileField, file, fileName);
        const xhr = new XMLHttpRequest();
        const abort = () => xhr.abort();
        xhr.open('POST', UPLOAD_REQUEST.url);
        xhr.withCredentials = true;
        xhr.upload.onprogress = e => {
            if (e.lengthComputable) onProgress?.(e.loaded, e.total);
        };
        xhr.onload = () => {
            signal?.removeEventListener('abort', abort);
            if (xhr.status >= 200 && xhr.status < 300) resolve(responseIds(xhr.responseText));
            else reject(new HttpError(xhr.status, (xhr.responseText || '').trim().replace(/^"|"$/g, '') || `${xhr.status} ${xhr.statusText}`));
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

export async function uploadOne(file, fileName, metadata, { cover = null, onProgress, signal } = {}) {
    try {
        return await sendOnce(file, fileName, metadata, cover, onProgress, signal);
    } catch (e) {
        if (e.status !== 401) throw e;
        const check = await apiFetch('/userInfo');
        if (!check.ok) throw e;
        return sendOnce(file, fileName, metadata, cover, onProgress, signal);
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

export const songsByIds = async ids => (ids.length ? (await getOrNull(`/song/byIds?${query({ ids })}`)) ?? [] : []);

export const imageUrl = (id, size = 160) => `/image/imageData/${encodeURIComponent(id)}?size=${size}`;
