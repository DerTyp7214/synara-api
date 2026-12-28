export const META_FIELDS = [
    'title', 'artists', 'album', 'albumArtists', 'trackNumber', 'trackTotal', 'discNumber', 'discTotal',
    'releaseDate', 'genre', 'isrc', 'barcode', 'musicBrainzRecordingId', 'musicBrainzReleaseId',
    'musicBrainzReleaseGroupId', 'sourceUrl', 'explicit',
];

export const LIST_FIELDS = new Set(['artists', 'albumArtists']);
export const NUMBER_FIELDS = new Set(['trackNumber', 'trackTotal', 'discNumber', 'discTotal']);

export const emptyMeta = () => Object.fromEntries(META_FIELDS.map(f => [f, LIST_FIELDS.has(f) ? [] : null]));

const AUDIO_EXTENSIONS = new Set(['flac', 'wav', 'wave', 'aif', 'aiff', 'aifc', 'm4a', 'alac', 'mp4', 'mp3', 'ogg', 'oga', 'opus']);
const LOSSY_EXTENSIONS = new Set(['mp3', 'ogg', 'oga', 'opus']);
const IMAGE_EXTENSIONS = new Set(['jpg', 'jpeg', 'png', 'webp']);
const COVER_NAMES = ['front', 'cover', 'folder', 'albumart', 'albumartlarge', 'album', 'albumartsmall', 'thumb'];

export const extensionOf = name => {
    const base = name.slice(name.lastIndexOf('/') + 1);
    const dot = base.lastIndexOf('.');
    return dot <= 0 ? '' : base.slice(dot + 1).toLowerCase();
};
export const stripExtension = name => {
    const dot = name.lastIndexOf('.');
    return dot <= 0 ? name : name.slice(0, dot);
};
export const baseName = path => path.slice(path.lastIndexOf('/') + 1);
export const dirName = path => {
    const slash = path.lastIndexOf('/');
    return slash < 0 ? '' : path.slice(0, slash);
};

export function classifyFile(name) {
    const ext = extensionOf(name);
    if (ext === 'zip') return 'zip';
    if (AUDIO_EXTENSIONS.has(ext)) return 'audio';
    if (IMAGE_EXTENSIONS.has(ext)) return 'image';
    return 'other';
}

export const isLossyExtension = name => LOSSY_EXTENSIONS.has(extensionOf(name));

export function coverRank(name) {
    if (!IMAGE_EXTENSIONS.has(extensionOf(name))) return -1;
    const base = stripExtension(baseName(name)).toLowerCase().replace(/[\s_-]+/g, '');
    const index = COVER_NAMES.findIndex(n => base === n || base.startsWith(n));
    return index < 0 ? -1 : COVER_NAMES.length - index;
}

export function pickCover(names) {
    let best = null;
    let bestRank = 0;
    for (const name of names) {
        const rank = coverRank(name);
        if (rank > bestRank) {
            best = name;
            bestRank = rank;
        }
    }
    return best;
}

const DISC_DIR = /^(?:cd|disc|disk|disco|disque|disc\s*no\.?)\s*[-_.#]?\s*(\d{1,2})(?:\b|$)/i;
const QUALITY_TAG = /\s*[[(][^\])]*?(?:flac|mp3|aac|alac|wav|web|lossless|\d+\s*-?\s*bits?|khz|320|v0|cd\s*rip|vinyl|hi-?res)[^\])]*[\])]/gi;
const YEAR = /^(?:19|20)\d{2}$/;

const cleanSegment = s => s.replace(/\.zip$/i, '').replace(QUALITY_TAG, '').replace(/_+/g, s.includes(' ') ? '_' : ' ').replace(/\s+/g, ' ').trim();

export function albumFolder(path) {
    const dirs = dirName(path).split('/').filter(Boolean);
    if (dirs.length && DISC_DIR.test(dirs[dirs.length - 1].trim())) dirs.pop();
    return dirs.join('/');
}

function parseAlbumDir(name) {
    const out = { artist: null, album: null, year: null };
    let text = cleanSegment(name);
    let m = /^(.+?)\s*[[(]((?:19|20)\d{2})[\])]$/.exec(text);
    if (m) {
        out.year = m[2];
        text = m[1].trim();
    }
    m = /^[[(]((?:19|20)\d{2})[\])]\s*[-.]?\s*(.+)$/.exec(text);
    if (m) {
        out.year = m[1];
        text = m[2].trim();
    }
    const parts = text.split(/\s+-\s+/).map(s => s.trim()).filter(Boolean);
    if (parts.length >= 3 && YEAR.test(parts[1])) {
        out.artist = parts[0];
        out.year = parts[1];
        out.album = parts.slice(2).join(' - ');
    } else if (parts.length >= 2 && YEAR.test(parts[0])) {
        out.year = parts[0];
        out.album = parts.slice(1).join(' - ');
    } else if (parts.length >= 2) {
        out.artist = parts[0];
        out.album = parts.slice(1).join(' - ');
    } else {
        out.album = text || null;
    }
    return out;
}

const sameName = (a, b) => normalizeText(a) === normalizeText(b);

export function parsePath(path) {
    const parts = path.split('/').filter(Boolean);
    const fileName = parts.pop() ?? '';
    const out = { artist: null, album: null, year: null, discNumber: null, trackNumber: null, title: null, trackArtist: null };
    if (parts.length) {
        const disc = DISC_DIR.exec(parts[parts.length - 1].trim());
        if (disc) {
            out.discNumber = Number(disc[1]);
            parts.pop();
        }
    }
    if (parts.length) {
        Object.assign(out, parseAlbumDir(parts[parts.length - 1]));
        if (!out.artist && parts.length >= 2) out.artist = cleanSegment(parts[parts.length - 2]) || null;
    }
    let base = stripExtension(fileName).trim();
    if (!base.includes(' ') && base.includes('_')) base = base.replace(/_+/g, ' ');
    base = base.replace(/\s+/g, ' ').trim();
    let m = /^(.+?)\s+-\s+(\d{1,3})\s+-\s+(.+)$/.exec(base);
    let rest = base;
    if (m && !/^\d+$/.test(m[1])) {
        out.trackArtist = m[1].trim();
        out.trackNumber = Number(m[2]);
        rest = m[3];
    } else if ((m = /^(\d{1,2})[-.](\d{2,3})(?:[\s._]*-?\s*|$)(.*)$/.exec(base))) {
        out.discNumber = Number(m[1]);
        out.trackNumber = Number(m[2]);
        rest = m[3];
    } else if ((m = /^(\d{1,3})(?:\s*[-.)_]\s*|\s+)(.+)$/.exec(base))) {
        out.trackNumber = Number(m[1]);
        rest = m[2];
    } else if ((m = /^(\d{1,3})$/.exec(base))) {
        out.trackNumber = Number(m[1]);
        rest = '';
    }
    rest = rest.replace(/^[-.\s]+/, '').trim();
    if (!out.trackArtist) {
        const split = /^(.+?)\s+-\s+(.+)$/.exec(rest);
        if (split) {
            if (out.artist && sameName(split[1], out.artist)) {
                rest = split[2];
            } else if (!out.artist || (out.album && sameName(split[1], out.album))) {
                if (!(out.album && sameName(split[1], out.album))) out.trackArtist = split[1].trim();
                rest = split[2];
            }
        }
    }
    out.title = rest.trim() || null;
    if (out.trackNumber === 0) out.trackNumber = null;
    return out;
}

export function normalizeText(value) {
    return String(value ?? '')
        .normalize('NFKD')
        .replace(/[\u0300-\u036f]/g, '')
        .toLowerCase()
        .replace(/[’'`´]/g, '')
        .replace(/&/g, ' and ')
        .replace(/[^\p{L}\p{N}]+/gu, ' ')
        .trim();
}

const stripVersion = value => String(value ?? '').replace(/\s*[[(][^\])]*[\])]/g, '').replace(/\s+-\s+.*$/, '');

function levenshtein(a, b) {
    if (a === b) return 0;
    if (!a.length) return b.length;
    if (!b.length) return a.length;
    let prev = Array.from({ length: b.length + 1 }, (_, i) => i);
    for (let i = 1; i <= a.length; i++) {
        const cur = [i];
        for (let j = 1; j <= b.length; j++) {
            cur[j] = Math.min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (a[i - 1] === b[j - 1] ? 0 : 1));
        }
        prev = cur;
    }
    return prev[b.length];
}

function ratio(a, b) {
    if (!a && !b) return 1;
    if (!a || !b) return 0;
    const lev = 1 - levenshtein(a, b) / Math.max(a.length, b.length);
    const ta = new Set(a.split(' '));
    const tb = new Set(b.split(' '));
    const shared = [...ta].filter(t => tb.has(t)).length;
    const jaccard = shared / (ta.size + tb.size - shared);
    return Math.max(lev, jaccard);
}

export function similarity(a, b) {
    const na = normalizeText(a);
    const nb = normalizeText(b);
    if (!na || !nb) return 0;
    return Math.max(ratio(na, nb), ratio(normalizeText(stripVersion(a)), normalizeText(stripVersion(b))) * 0.95);
}

export function creditNames(credits) {
    return (credits ?? []).map(c => c?.name || c?.artist?.name).filter(Boolean);
}

export function creditText(credits) {
    return (credits ?? []).map(c => `${c?.name || c?.artist?.name || ''}${c?.joinphrase ?? ''}`).join('').trim();
}

export function releaseTracks(release) {
    const media = release?.media ?? [];
    const out = [];
    media.forEach((medium, discIndex) => {
        const tracks = medium.tracks ?? [];
        tracks.forEach((track, i) => {
            const number = Number.parseInt(track.number ?? '', 10);
            out.push({
                key: `${discIndex + 1}-${i + 1}`,
                disc: discIndex + 1,
                position: track.position ?? i + 1,
                number: Number.isFinite(number) ? number : track.position ?? i + 1,
                title: track.title ?? track.recording?.title ?? '',
                lengthMs: track.recording?.length ?? null,
                recordingId: track.recording?.id ?? null,
                isrcs: (track.recording?.isrcs ?? []).map(s => s.toUpperCase()),
                artists: creditNames(track.recording?.artistCredit ?? track.recording?.['artist-credit']),
                trackTotal: medium.trackCount ?? medium['track-count'] ?? tracks.length,
                format: medium.format ?? null,
            });
        });
    });
    return out;
}

export function releaseSummary(release) {
    const media = release?.media ?? [];
    const trackCount = media.reduce((sum, m) => sum + (m.trackCount ?? m['track-count'] ?? m.tracks?.length ?? 0), 0);
    const formats = [...new Set(media.map(m => m.format).filter(Boolean))];
    return {
        id: release.id,
        title: release.title ?? '',
        artist: creditText(release.artistCredit ?? release['artist-credit']),
        date: release.date ?? null,
        country: release.country ?? null,
        barcode: release.barcode || null,
        status: release.status ?? null,
        disambiguation: release.disambiguation || null,
        trackCount,
        discCount: media.length,
        formats,
        releaseGroupId: release.releaseGroup?.id ?? release['release-group']?.id ?? null,
    };
}

export function rankCandidates(releases, files, hints = {}) {
    const count = files.length;
    const seen = new Set();
    return releases
        .filter(r => r && r.id && !seen.has(r.id) && seen.add(r.id))
        .map(release => {
            const summary = releaseSummary(release);
            let score = 0;
            if (summary.trackCount === count) score += 3;
            else score -= Math.min(2, Math.abs(summary.trackCount - count) * 0.5);
            if (hints.barcode && summary.barcode && summary.barcode.replace(/^0+/, '') === hints.barcode.replace(/^0+/, '')) score += 4;
            if (hints.releaseId && hints.releaseId === release.id) score += 5;
            if (hints.title) score += similarity(summary.title, hints.title);
            if (summary.status === 'Official') score += 0.3;
            if (summary.formats.some(f => /digital/i.test(f))) score += 0.2;
            const fit = count && summary.trackCount ? matchRelease(files, releaseTracks(release)) : null;
            if (fit) score += fit.average * 2;
            return { release, summary, score, fit: fit ? { matched: fit.matched, average: fit.average } : null };
        })
        .sort((a, b) => b.score - a.score);
}

export function confidenceLabel(score) {
    if (score == null) return 'none';
    if (score >= 0.75) return 'high';
    if (score >= 0.5) return 'medium';
    return 'low';
}

export function scorePair(meta, durationSec, mbTrack, singleDisc) {
    let score = 0;
    if (meta.isrc && mbTrack.isrcs.includes(meta.isrc.toUpperCase())) score += 1;
    if (meta.trackNumber != null && meta.trackNumber === mbTrack.number) {
        const disc = meta.discNumber ?? (singleDisc ? 1 : null);
        if (disc === mbTrack.disc) score += 0.45;
        else if (disc == null) score += 0.25;
    }
    if (meta.title && mbTrack.title) score += 0.35 * similarity(meta.title, mbTrack.title);
    if (durationSec != null && mbTrack.lengthMs != null) {
        const delta = Math.abs(durationSec * 1000 - mbTrack.lengthMs);
        if (delta <= 3000) score += 0.2;
        else if (delta <= 10000) score += 0.08;
        else if (delta > 30000) score -= 0.25;
    }
    return Math.min(1, score);
}

export function matchRelease(files, mbTracks) {
    const singleDisc = new Set(mbTracks.map(t => t.disc)).size <= 1;
    const pairs = [];
    files.forEach(file => {
        mbTracks.forEach((track, index) => {
            const score = scorePair(file.meta, file.duration, track, singleDisc);
            if (score >= 0.25) pairs.push({ fileId: file.id, index, score });
        });
    });
    pairs.sort((a, b) => b.score - a.score);
    const usedFiles = new Set();
    const usedTracks = new Set();
    const assignments = {};
    for (const pair of pairs) {
        if (usedFiles.has(pair.fileId) || usedTracks.has(pair.index)) continue;
        usedFiles.add(pair.fileId);
        usedTracks.add(pair.index);
        assignments[pair.fileId] = { key: mbTracks[pair.index].key, score: pair.score };
    }
    const matched = Object.keys(assignments).length;
    const average = files.length ? Object.values(assignments).reduce((s, a) => s + a.score, 0) / files.length : 0;
    return { assignments, matched, average };
}

export function dateYear(date) {
    const m = /^(\d{4})/.exec(date ?? '');
    return m ? m[1] : null;
}

export function applyRelease(meta, release, mbTrack) {
    const summary = releaseSummary(release);
    const albumArtists = creditNames(release.artistCredit ?? release['artist-credit']);
    const next = {
        ...meta,
        album: release.title ?? meta.album,
        albumArtists: albumArtists.length ? albumArtists : meta.albumArtists,
        releaseDate: release.date || meta.releaseDate,
        barcode: release.barcode || meta.barcode,
        discTotal: summary.discCount || meta.discTotal,
        musicBrainzReleaseId: release.id,
        musicBrainzReleaseGroupId: summary.releaseGroupId ?? meta.musicBrainzReleaseGroupId,
    };
    if (!meta.genre) {
        const genres = [...(release.genres ?? []), ...(release.releaseGroup?.genres ?? [])].sort((a, b) => (b.count ?? 0) - (a.count ?? 0));
        if (genres[0]?.name) next.genre = titleCase(genres[0].name);
    }
    if (!mbTrack) return next;
    return {
        ...next,
        title: mbTrack.title || meta.title,
        artists: mbTrack.artists.length ? mbTrack.artists : next.albumArtists,
        trackNumber: mbTrack.number,
        trackTotal: mbTrack.trackTotal,
        discNumber: mbTrack.disc,
        isrc: meta.isrc && mbTrack.isrcs.includes(meta.isrc.toUpperCase()) ? meta.isrc : mbTrack.isrcs[0] ?? meta.isrc,
        musicBrainzRecordingId: mbTrack.recordingId ?? meta.musicBrainzRecordingId,
    };
}

export function initialMeta(tags, path, info = {}) {
    const meta = emptyMeta();
    const parsed = parsePath(path);
    const t = tags ?? {};
    meta.title = t.title || parsed.title || stripExtension(baseName(path));
    meta.artists = t.artists?.length ? [...t.artists] : parsed.trackArtist ? [parsed.trackArtist] : parsed.artist ? [parsed.artist] : [];
    meta.album = t.album || parsed.album || null;
    meta.albumArtists = t.albumArtists?.length ? [...t.albumArtists] : [];
    meta.trackNumber = t.trackNumber || parsed.trackNumber || null;
    meta.trackTotal = t.trackTotal || null;
    meta.discNumber = t.discNumber || parsed.discNumber || null;
    meta.discTotal = t.discTotal || null;
    meta.releaseDate = t.releaseDate || parsed.year || null;
    meta.genre = t.genre || null;
    meta.isrc = t.isrc || null;
    meta.barcode = t.barcode || null;
    meta.musicBrainzRecordingId = t.musicBrainzRecordingId || null;
    meta.musicBrainzReleaseId = t.musicBrainzReleaseId || null;
    meta.musicBrainzReleaseGroupId = t.musicBrainzReleaseGroupId || null;
    meta.sourceUrl = t.sourceUrl || null;
    meta.explicit = t.explicit ?? null;
    const fromPath = !t.title && !t.album && !t.artists?.length;
    return { meta, fromPath, pathArtist: parsed.artist, pathAlbum: parsed.album, ...info };
}

export function groupKey(meta, path) {
    if (meta.musicBrainzReleaseId) return `mb:${meta.musicBrainzReleaseId}`;
    const folder = albumFolder(path);
    if (meta.album) {
        const artist = meta.albumArtists.length ? normalizeText(meta.albumArtists.join(' ')) : `dir:${folder}`;
        return `tag:${normalizeText(meta.album)}|${artist}`;
    }
    return `dir:${folder}`;
}

export function groupTracks(tracks) {
    const groups = new Map();
    for (const track of tracks) {
        const key = groupKey(track.meta, track.path);
        if (!groups.has(key)) groups.set(key, { key, folder: albumFolder(track.path), trackIds: [] });
        groups.get(key).trackIds.push(track.id);
    }
    return [...groups.values()];
}

export function fillAlbumDefaults(tracks, pathArtist = null) {
    const withoutAlbumArtist = tracks.every(t => !t.meta.albumArtists.length);
    let albumArtists = null;
    if (withoutAlbumArtist) {
        const keys = new Set(tracks.map(t => t.meta.artists.join('\u0001')));
        if (keys.size === 1 && tracks[0]?.meta.artists.length) albumArtists = [...tracks[0].meta.artists];
        else if (pathArtist) albumArtists = [pathArtist];
    }
    const discs = new Set(tracks.map(t => t.meta.discNumber).filter(Boolean));
    return tracks.map(t => {
        const meta = { ...t.meta };
        if (albumArtists) meta.albumArtists = [...albumArtists];
        if (!meta.artists.length && meta.albumArtists.length) meta.artists = [...meta.albumArtists];
        if (meta.discNumber == null && discs.size > 0) meta.discNumber = 1;
        return { ...t, meta };
    });
}

export function compareTracks(a, b) {
    const discA = a.meta.discNumber ?? 1;
    const discB = b.meta.discNumber ?? 1;
    if (discA !== discB) return discA - discB;
    const numA = a.meta.trackNumber ?? Number.MAX_SAFE_INTEGER;
    const numB = b.meta.trackNumber ?? Number.MAX_SAFE_INTEGER;
    if (numA !== numB) return numA - numB;
    return a.path.localeCompare(b.path, undefined, { numeric: true, sensitivity: 'base' });
}

export const sortTracks = tracks => [...tracks].sort(compareTracks);

export function formatList(list) {
    return (list ?? []).join('; ');
}

export function parseList(text) {
    return String(text ?? '').split(';').map(s => s.trim()).filter(Boolean);
}

export function parseFieldValue(field, text) {
    if (LIST_FIELDS.has(field)) return parseList(text);
    if (NUMBER_FIELDS.has(field)) {
        const trimmed = String(text ?? '').trim();
        if (!trimmed) return null;
        const n = Number(trimmed);
        return Number.isInteger(n) ? n : trimmed;
    }
    if (field === 'explicit') {
        if (text === true || text === false || text === null) return text;
        const t = String(text ?? '').trim().toLowerCase();
        if (!t) return null;
        return t === 'true' || t === 'yes' || t === '1' || t === 'explicit';
    }
    if (field === 'isrc') {
        const t = String(text ?? '').replace(/[-\s]/g, '').toUpperCase();
        return t || null;
    }
    const t = String(text ?? '').trim();
    return t || null;
}

export function formatFieldValue(field, value) {
    if (LIST_FIELDS.has(field)) return formatList(value);
    if (value == null) return '';
    return String(value);
}

export function commonValue(tracks, field) {
    if (!tracks.length) return { value: null, mixed: false };
    const firstText = formatFieldValue(field, tracks[0].meta[field]);
    const mixed = tracks.some(t => formatFieldValue(field, t.meta[field]) !== firstText);
    return { value: mixed ? null : tracks[0].meta[field], mixed };
}

const SMALL_WORDS = new Set('a an the and but or nor for so yet as at by in of off on per to up via vs vs. feat. ft. feat with from into over'.split(' '));

function capitalize(word) {
    return word.replace(/^([^\p{L}\p{N}]*)(\p{L})/u, (m, lead, letter) => lead + letter.toUpperCase());
}

export function titleCase(text) {
    if (!text) return text;
    const words = text.split(/(\s+)/);
    const indexes = words.map((w, i) => (/\S/.test(w) ? i : -1)).filter(i => i >= 0);
    const firstIndex = indexes[0];
    const lastIndex = indexes[indexes.length - 1];
    let afterBreak = true;
    return words.map((word, i) => {
        if (!/\S/.test(word)) return word;
        const startsGroup = /^[([{"“]/.test(word);
        const core = word.replace(/^[^\p{L}\p{N}]+|[^\p{L}\p{N}.]+$/gu, '');
        const keepCase = /\p{Lu}/u.test(core.slice(1)) || (core.length > 1 && core === core.toUpperCase() && /\p{L}/u.test(core) && core.length <= 4)
            || /^\p{N}/u.test(core) || /\.\p{L}/u.test(core);
        let result;
        if (keepCase) {
            result = word;
        } else {
            const lower = word.toLowerCase();
            const small = SMALL_WORDS.has(core.toLowerCase());
            const feat = /^(?:feat|ft)\.?$/i.test(core);
            if (feat && i !== firstIndex) result = lower;
            else if (small && i !== firstIndex && i !== lastIndex && !afterBreak && !startsGroup) result = lower;
            else result = lower.split('-').map(capitalize).join('-');
        }
        afterBreak = /[:.!?\u2014\u2013]$/.test(word) || word === '-' || /^[–—]$/.test(word);
        return result;
    }).join('');
}

const FEAT_BRACKET = /\s*[([]\s*(?:feat\.?|ft\.?|featuring|with)\s+([^)\]]+)[)\]]/i;
const FEAT_TRAILING = /\s+(?:feat\.?|ft\.?|featuring)\s+(.+)$/i;

export function splitArtistNames(text) {
    return String(text ?? '')
        .split(/\s*,\s*|\s+&\s+|\s+and\s+|\s+x\s+(?=\S)/i)
        .map(s => s.trim())
        .filter(Boolean);
}

export function splitFeat(title) {
    if (!title) return { title, featured: [] };
    let m = FEAT_BRACKET.exec(title);
    if (m) return { title: (title.slice(0, m.index) + title.slice(m.index + m[0].length)).replace(/\s+/g, ' ').trim(), featured: splitArtistNames(m[1]) };
    m = FEAT_TRAILING.exec(title);
    if (m) return { title: title.slice(0, m.index).trim(), featured: splitArtistNames(m[1]) };
    return { title, featured: [] };
}

export function stripFeat(meta) {
    const { title, featured } = splitFeat(meta.title);
    const artists = [...meta.artists];
    let artistField = artists;
    if (!featured.length && artists.length) {
        const fromArtist = artists.flatMap(a => {
            const m = FEAT_TRAILING.exec(` ${a}`);
            return m ? [a.slice(0, m.index).trim(), ...splitArtistNames(m[1])] : [a];
        });
        artistField = fromArtist;
    }
    const seen = new Set(artistField.map(normalizeText));
    const merged = [...artistField];
    for (const name of featured) {
        if (!seen.has(normalizeText(name))) {
            seen.add(normalizeText(name));
            merged.push(name);
        }
    }
    return { ...meta, title, artists: merged.filter(Boolean) };
}

export function setField(tracks, field, value) {
    return tracks.map(t => ({ ...t, meta: { ...t.meta, [field]: LIST_FIELDS.has(field) ? [...(value ?? [])] : value } }));
}

export function numberSequentially(tracks, start = 1) {
    return tracks.map((t, i) => ({ ...t, meta: { ...t.meta, trackNumber: start + i } }));
}

export function fillDown(tracks, field) {
    if (!tracks.length) return tracks;
    const value = tracks[0].meta[field];
    return tracks.map((t, i) => (i === 0 ? t : { ...t, meta: { ...t.meta, [field]: LIST_FIELDS.has(field) ? [...(value ?? [])] : value } }));
}

export function titleCaseTracks(tracks) {
    return tracks.map(t => ({ ...t, meta: { ...t.meta, title: titleCase(t.meta.title) } }));
}

export function stripFeatTracks(tracks) {
    return tracks.map(t => ({ ...t, meta: stripFeat(t.meta) }));
}

const ISRC = /^[A-Z]{2}[A-Z0-9]{3}\d{7}$/;
const DATE = /^\d{4}(?:-(0[1-9]|1[0-2])(?:-(0[1-9]|[12]\d|3[01]))?)?$/;
const BARCODE = /^\d{8,14}$/;

export function validateAlbum(tracks, album = {}) {
    const byTrack = {};
    const albumIssues = [];
    const add = (id, level, field, message) => (byTrack[id] ??= []).push({ level, field, message });
    const seen = new Map();
    for (const t of tracks) {
        const m = t.meta;
        if (t.error) add(t.id, 'error', null, t.error);
        if (t.size === 0) add(t.id, 'error', null, 'The file is empty.');
        if (!m.title) add(t.id, 'error', 'title', 'Title is missing.');
        if (!m.artists.length) add(t.id, 'error', 'artists', 'Artist is missing.');
        for (const field of NUMBER_FIELDS) {
            const v = m[field];
            if (v != null && !(Number.isInteger(v) && v > 0)) add(t.id, 'error', field, `${FIELD_LABELS[field]} must be a whole number above 0.`);
        }
        if (m.releaseDate && !DATE.test(m.releaseDate)) add(t.id, 'error', 'releaseDate', 'Release date must look like 2024, 2024-05 or 2024-05-31.');
        if (!m.album) add(t.id, 'warning', 'album', 'Album is missing; the server will use the file tags or file name.');
        if (m.isrc && !ISRC.test(m.isrc)) add(t.id, 'warning', 'isrc', 'This does not look like an ISRC (12 characters, e.g. USRC17607839).');
        if (Number.isInteger(m.trackNumber) && Number.isInteger(m.trackTotal) && m.trackNumber > m.trackTotal) {
            add(t.id, 'warning', 'trackNumber', `Track ${m.trackNumber} is above the track total ${m.trackTotal}.`);
        }
        if (t.notice) add(t.id, 'warning', null, t.notice);
        if (t.library?.length) {
            const first = t.library[0];
            add(t.id, 'warning', null, `Already in the library: ${first.title}${first.album ? ` (${first.album})` : ''}.`);
        }
        if (t.match && t.match.score < 0.5) add(t.id, 'warning', null, 'The MusicBrainz track match is uncertain. Check it in the Match column.');
        if (Number.isInteger(m.trackNumber)) {
            const key = `${m.discNumber ?? 1}-${m.trackNumber}`;
            if (seen.has(key)) {
                const label = m.discNumber ? `${m.discNumber}-${m.trackNumber}` : `${m.trackNumber}`;
                add(t.id, 'warning', 'trackNumber', `Track number ${label} is used twice in this album.`);
                const other = seen.get(key);
                if (!(byTrack[other] ?? []).some(i => i.field === 'trackNumber' && i.message.includes('used twice'))) {
                    add(other, 'warning', 'trackNumber', `Track number ${label} is used twice in this album.`);
                }
            } else {
                seen.set(key, t.id);
            }
        }
    }
    if (tracks.length) {
        if (commonValue(tracks, 'album').mixed) albumIssues.push({ level: 'warning', message: 'The tracks have different album names, so they will end up on different albums.' });
        if (commonValue(tracks, 'albumArtists').mixed) albumIssues.push({ level: 'warning', message: 'The tracks have different album artists.' });
        if (tracks.every(t => !t.meta.albumArtists.length)) albumIssues.push({ level: 'warning', message: 'No album artist is set; the server uses the track artists.' });
        const lossy = tracks.filter(t => t.lossy).length;
        if (lossy) albumIssues.push({ level: 'info', message: `${lossy === tracks.length ? 'All files are' : `${lossy} of ${tracks.length} files are`} lossy (MP3, Ogg, Opus or AAC). The server converts them to its lossless storage format; the sound quality stays that of the source.` });
        const barcode = commonValue(tracks, 'barcode');
        if (!barcode.mixed && barcode.value && !BARCODE.test(barcode.value)) albumIssues.push({ level: 'warning', message: 'The barcode should be 8 to 14 digits.' });
    }
    if (album.mbError) albumIssues.push({ level: 'warning', message: album.mbError });
    return { album: albumIssues, tracks: byTrack };
}

export const FIELD_LABELS = {
    title: 'Title', artists: 'Artists', album: 'Album', albumArtists: 'Album artists', trackNumber: 'Track',
    trackTotal: 'Track total', discNumber: 'Disc', discTotal: 'Disc total', releaseDate: 'Release date',
    genre: 'Genre', isrc: 'ISRC', barcode: 'Barcode', musicBrainzRecordingId: 'MusicBrainz recording',
    musicBrainzReleaseId: 'MusicBrainz release', musicBrainzReleaseGroupId: 'MusicBrainz release group',
    sourceUrl: 'Source URL', explicit: 'Explicit',
};

export function uploadMetadata(meta) {
    const out = {};
    for (const field of META_FIELDS) {
        const value = meta[field];
        if (value == null || value === '') continue;
        if (Array.isArray(value)) {
            if (value.length) out[field] = [...value];
            continue;
        }
        out[field] = value;
    }
    const year = dateYear(meta.releaseDate);
    if (year) out.year = year;
    return out;
}

export function formatDuration(seconds) {
    if (seconds == null || !Number.isFinite(seconds)) return '';
    const total = Math.round(seconds);
    const h = Math.floor(total / 3600);
    const m = Math.floor((total % 3600) / 60);
    const s = String(total % 60).padStart(2, '0');
    return h ? `${h}:${String(m).padStart(2, '0')}:${s}` : `${m}:${s}`;
}

export function formatBytes(bytes) {
    if (bytes == null) return '';
    const units = ['B', 'KB', 'MB', 'GB', 'TB'];
    let v = bytes;
    let i = 0;
    while (v >= 1024 && i < units.length - 1) {
        v /= 1024;
        i++;
    }
    return `${v >= 100 || i === 0 ? Math.round(v) : v.toFixed(1)} ${units[i]}`;
}

export function rangeBetween(orderedIds, a, b) {
    const i = orderedIds.indexOf(a);
    const j = orderedIds.indexOf(b);
    if (i < 0 || j < 0) return [b];
    return orderedIds.slice(Math.min(i, j), Math.max(i, j) + 1);
}

export function parseMbReleaseRef(text) {
    const m = /(?:musicbrainz\.org\/release\/)?([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})/i.exec(String(text ?? '').trim());
    return m ? m[1].toLowerCase() : null;
}

export function libraryAlbumMatches(albums, name, artists) {
    const wanted = normalizeText(name);
    const wantedArtists = (artists ?? []).map(normalizeText).filter(Boolean);
    return (albums ?? []).filter(album => {
        const nameScore = similarity(album.name, name);
        if (nameScore < 0.85 && normalizeText(stripVersion(album.name)) !== normalizeText(stripVersion(name))) return false;
        if (!wanted) return false;
        if (!wantedArtists.length) return true;
        const names = creditNames(album.artists).map(normalizeText);
        return !names.length || names.some(n => wantedArtists.some(w => n === w || similarity(n, w) >= 0.85));
    });
}
