const LATIN1 = new TextDecoder('latin1');
const UTF8 = new TextDecoder('utf-8');
const UTF16LE = new TextDecoder('utf-16le');
const UTF16BE = new TextDecoder('utf-16be');

const ID3_GENRES = [
    'Blues', 'Classic Rock', 'Country', 'Dance', 'Disco', 'Funk', 'Grunge', 'Hip-Hop', 'Jazz', 'Metal', 'New Age',
    'Oldies', 'Other', 'Pop', 'R&B', 'Rap', 'Reggae', 'Rock', 'Techno', 'Industrial', 'Alternative', 'Ska',
    'Death Metal', 'Pranks', 'Soundtrack', 'Euro-Techno', 'Ambient', 'Trip-Hop', 'Vocal', 'Jazz+Funk', 'Fusion',
    'Trance', 'Classical', 'Instrumental', 'Acid', 'House', 'Game', 'Sound Clip', 'Gospel', 'Noise',
    'Alternative Rock', 'Bass', 'Soul', 'Punk', 'Space', 'Meditative', 'Instrumental Pop', 'Instrumental Rock',
    'Ethnic', 'Gothic', 'Darkwave', 'Techno-Industrial', 'Electronic', 'Pop-Folk', 'Eurodance', 'Dream',
    'Southern Rock', 'Comedy', 'Cult', 'Gangsta', 'Top 40', 'Christian Rap', 'Pop/Funk', 'Jungle',
    'Native American', 'Cabaret', 'New Wave', 'Psychedelic', 'Rave', 'Showtunes', 'Trailer', 'Lo-Fi', 'Tribal',
    'Acid Punk', 'Acid Jazz', 'Polka', 'Retro', 'Musical', 'Rock & Roll', 'Hard Rock',
];

export const AUDIO_TYPES = {
    flac: { lossless: true, label: 'FLAC' },
    wav: { lossless: true, label: 'WAV' },
    wave: { lossless: true, label: 'WAV' },
    aif: { lossless: true, label: 'AIFF' },
    aiff: { lossless: true, label: 'AIFF' },
    aifc: { lossless: true, label: 'AIFF' },
    m4a: { lossless: null, label: 'M4A' },
    alac: { lossless: true, label: 'ALAC' },
    mp4: { lossless: null, label: 'MP4' },
    mp3: { lossless: false, label: 'MP3' },
    ogg: { lossless: false, label: 'Ogg' },
    oga: { lossless: false, label: 'Ogg' },
    opus: { lossless: false, label: 'Opus' },
};

export const extensionOf = name => {
    const dot = name.lastIndexOf('.');
    return dot < 0 ? '' : name.slice(dot + 1).toLowerCase();
};

export const isAudioName = name => Object.hasOwn(AUDIO_TYPES, extensionOf(name));

export function blobSource(blob) {
    return {
        size: blob.size,
        read: async (offset, length) => {
            const start = Math.max(0, Math.min(offset, blob.size));
            const end = Math.max(start, Math.min(offset + length, blob.size));
            return new Uint8Array(await blob.slice(start, end).arrayBuffer());
        },
    };
}

export function bytesSource(bytes) {
    return {
        size: bytes.length,
        read: async (offset, length) => bytes.subarray(Math.max(0, offset), Math.max(0, Math.min(offset + length, bytes.length))),
    };
}

const ascii = (b, start, length) => LATIN1.decode(b.subarray(start, start + length));
const be16 = (b, o) => (b[o] << 8) | b[o + 1];
const be24 = (b, o) => (b[o] << 16) | (b[o + 1] << 8) | b[o + 2];
const be32 = (b, o) => ((b[o] << 24) >>> 0) + ((b[o + 1] << 16) | (b[o + 2] << 8) | b[o + 3]);
const le16 = (b, o) => b[o] | (b[o + 1] << 8);
const le32 = (b, o) => (b[o] | (b[o + 1] << 8) | (b[o + 2] << 16)) + ((b[o + 3] << 24) >>> 0);
const be64 = (b, o) => be32(b, o) * 4294967296 + be32(b, o + 4);
const le64 = (b, o) => le32(b, o + 4) * 4294967296 + le32(b, o);
const synchsafe = (b, o) => ((b[o] & 0x7f) << 21) | ((b[o + 1] & 0x7f) << 14) | ((b[o + 2] & 0x7f) << 7) | (b[o + 3] & 0x7f);

function concat(parts) {
    const total = parts.reduce((sum, p) => sum + p.length, 0);
    const out = new Uint8Array(total);
    let at = 0;
    for (const p of parts) {
        out.set(p, at);
        at += p.length;
    }
    return out;
}

function addRaw(raw, key, value) {
    if (value == null) return;
    const text = String(value).replace(/\0+$/, '').trim();
    if (!text) return;
    const k = key.toLowerCase();
    (raw[k] ??= []).push(text);
}

function vorbisComments(b, start, raw) {
    let o = start;
    const vendorLength = le32(b, o);
    o += 4 + vendorLength;
    if (o + 4 > b.length) return;
    const count = le32(b, o);
    o += 4;
    for (let i = 0; i < count && o + 4 <= b.length; i++) {
        const length = le32(b, o);
        o += 4;
        if (o + length > b.length) break;
        const entry = UTF8.decode(b.subarray(o, o + length));
        o += length;
        const eq = entry.indexOf('=');
        if (eq > 0) addRaw(raw, entry.slice(0, eq), entry.slice(eq + 1));
    }
}

function flacPicture(b, start) {
    let o = start;
    const type = be32(b, o);
    const mimeLength = be32(b, o + 4);
    const mime = ascii(b, o + 8, mimeLength);
    o += 8 + mimeLength;
    const descLength = be32(b, o);
    o += 4 + descLength + 16;
    const length = be32(b, o);
    o += 4;
    return { type, mime: mime || 'image/jpeg', offset: o - start, length };
}

function base64Bytes(text) {
    const bin = atob(text.replace(/\s+/g, ''));
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
}

function pickPicture(current, next) {
    if (!next) return current;
    if (!current) return next;
    return current.type !== 3 && next.type === 3 ? next : current;
}

async function parseFlac(src, start, out) {
    let o = start + 4;
    for (let guard = 0; guard < 256 && o + 4 <= src.size; guard++) {
        const head = await src.read(o, 4);
        if (head.length < 4) break;
        const last = (head[0] & 0x80) !== 0;
        const type = head[0] & 0x7f;
        const length = be24(head, 1);
        const body = o + 4;
        if (type === 0) {
            const b = await src.read(body, 18);
            const rate = (b[10] << 12) | (b[11] << 4) | (b[12] >> 4);
            const bits = (((b[12] & 1) << 4) | (b[13] >> 4)) + 1;
            const samples = (b[13] & 0x0f) * 4294967296 + be32(b, 14);
            out.sampleRate = rate;
            out.bitsPerSample = bits;
            if (rate > 0 && samples > 0) out.duration = samples / rate;
        } else if (type === 4) {
            vorbisComments(await src.read(body, length), 0, out.raw);
        } else if (type === 6) {
            const b = await src.read(body, Math.min(length, 65536));
            const pic = flacPicture(b, 0);
            out.picture = pickPicture(out.picture, { type: pic.type, mime: pic.mime, offset: body + pic.offset, length: pic.length });
        }
        o = body + length;
        if (last) break;
    }
    out.audioStart = o;
}

function id3Text(data, encoding) {
    let text;
    switch (encoding) {
        case 1: {
            if (data.length >= 2 && data[0] === 0xfe && data[1] === 0xff) text = UTF16BE.decode(data.subarray(2));
            else if (data.length >= 2 && data[0] === 0xff && data[1] === 0xfe) text = UTF16LE.decode(data.subarray(2));
            else text = UTF16LE.decode(data);
            break;
        }
        case 2:
            text = UTF16BE.decode(data);
            break;
        case 3:
            text = UTF8.decode(data);
            break;
        default:
            text = LATIN1.decode(data);
    }
    return text.split('\0').map(s => s.replace(/^\uFEFF/, '').trim()).filter(Boolean);
}

function terminatorEnd(data, start, encoding) {
    if (encoding === 1 || encoding === 2) {
        for (let i = start; i + 1 < data.length; i += 2) if (data[i] === 0 && data[i + 1] === 0) return [i, i + 2];
    } else {
        for (let i = start; i < data.length; i++) if (data[i] === 0) return [i, i + 1];
    }
    return [data.length, data.length];
}

function removeUnsync(b) {
    const out = new Uint8Array(b.length);
    let n = 0;
    for (let i = 0; i < b.length; i++) {
        out[n++] = b[i];
        if (b[i] === 0xff && b[i + 1] === 0x00) i++;
    }
    return out.subarray(0, n);
}

const ID3_KEYS = {
    TIT2: 'title', TT2: 'title',
    TPE1: 'artist', TP1: 'artist',
    TALB: 'album', TAL: 'album',
    TPE2: 'albumartist', TP2: 'albumartist',
    TRCK: 'tracknumber', TRK: 'tracknumber',
    TPOS: 'discnumber', TPA: 'discnumber',
    TDRC: 'date', TYER: 'year', TYE: 'year', TDAT: 'id3date', TDOR: 'originaldate', TORY: 'originalyear',
    TCON: 'genre', TCO: 'genre',
    TSRC: 'isrc', TRC: 'isrc',
    TLEN: 'length', TLE: 'length',
    WOAF: 'url', WOAS: 'url',
};

const ID3_TXXX = {
    'musicbrainz album id': 'musicbrainz_albumid',
    'musicbrainz release group id': 'musicbrainz_releasegroupid',
    'musicbrainz track id': 'musicbrainz_trackid',
    'musicbrainz release track id': 'musicbrainz_releasetrackid',
    'musicbrainz album artist id': 'musicbrainz_albumartistid',
    barcode: 'barcode', upc: 'barcode', ean: 'barcode',
    artists: 'artists',
    isrc: 'isrc',
    itunesadvisory: 'itunesadvisory',
    'album artist': 'albumartist',
    totaltracks: 'totaltracks', totaldiscs: 'totaldiscs',
};

function id3Genre(value) {
    return value.replace(/^\((\d+)\)(.*)$/, (m, n, rest) => rest.trim() || ID3_GENRES[+n] || m)
        .replace(/^(\d+)$/, (m, n) => ID3_GENRES[+n] ?? m);
}

export function parseId3Bytes(tag, raw, base = null) {
    const major = tag[3];
    const flags = tag[5];
    const size = synchsafe(tag, 6);
    let body = tag.subarray(10, 10 + size);
    let bodyIsOriginal = true;
    if (flags & 0x80 && major < 4) {
        body = removeUnsync(body);
        bodyIsOriginal = false;
    }
    let o = 0;
    if (flags & 0x40) {
        if (major === 3) o = 4 + be32(body, 0);
        else if (major === 4) o = synchsafe(body, 0);
    }
    const idLength = major === 2 ? 3 : 4;
    const headLength = major === 2 ? 6 : 10;
    let picture = null;
    while (o + headLength <= body.length) {
        const id = ascii(body, o, idLength);
        if (!/^[A-Z0-9]{3,4}$/.test(id)) break;
        let frameSize;
        if (major === 2) frameSize = be24(body, o + 3);
        else if (major === 4) frameSize = synchsafe(body, o + 4);
        else frameSize = be32(body, o + 4);
        const frameFlags = major === 2 ? 0 : be16(body, o + 8);
        const dataStart = o + headLength;
        let data = body.subarray(dataStart, dataStart + frameSize);
        let dataIsOriginal = bodyIsOriginal;
        o = dataStart + frameSize;
        if (frameSize <= 0) continue;
        if (major === 4) {
            if (frameFlags & 0x000c) continue;
            if (frameFlags & 0x0001) data = data.subarray(4);
            if (frameFlags & 0x0002 || flags & 0x80) {
                data = removeUnsync(data);
                dataIsOriginal = false;
            }
        } else if (major === 3 && frameFlags & 0x00c0) {
            continue;
        }
        const enc = data[0];
        if (id === 'TXXX' || id === 'TXX') {
            const [end, next] = terminatorEnd(data, 1, enc);
            const desc = id3Text(data.subarray(1, end), enc)[0]?.toLowerCase() ?? '';
            const values = id3Text(data.subarray(next), enc);
            const key = ID3_TXXX[desc] ?? desc;
            values.forEach(v => addRaw(raw, key, v));
        } else if (id === 'UFID' || id === 'UFI') {
            const end = data.indexOf(0);
            if (end > 0 && LATIN1.decode(data.subarray(0, end)) === 'http://musicbrainz.org') {
                addRaw(raw, 'musicbrainz_trackid', LATIN1.decode(data.subarray(end + 1)));
            }
        } else if (id === 'APIC' || id === 'PIC') {
            let p = 1;
            let mime;
            if (id === 'PIC') {
                const format = ascii(data, 1, 3).toLowerCase();
                mime = format === 'png' ? 'image/png' : 'image/jpeg';
                p = 4;
            } else {
                const end = data.indexOf(0, 1);
                mime = LATIN1.decode(data.subarray(1, end)).toLowerCase() || 'image/jpeg';
                if (!mime.includes('/')) mime = `image/${mime === 'jpg' ? 'jpeg' : mime}`;
                p = end + 1;
            }
            const type = data[p];
            const [, next] = terminatorEnd(data, p + 1, enc);
            const image = data.subarray(next);
            const absolute = dataIsOriginal && base != null ? base + 10 + (data.byteOffset - body.byteOffset) + next : null;
            picture = pickPicture(picture, absolute != null
                ? { type, mime, offset: absolute, length: image.length }
                : { type, mime, bytes: image.slice() });
        } else if (id[0] === 'W' && ID3_KEYS[id]) {
            addRaw(raw, ID3_KEYS[id], LATIN1.decode(data).split('\0')[0]);
        } else if (id[0] === 'T' && ID3_KEYS[id]) {
            const key = ID3_KEYS[id];
            id3Text(data.subarray(1), enc).forEach(v => addRaw(raw, key, key === 'genre' ? id3Genre(v) : v));
        }
    }
    return picture;
}

async function readId3At(src, offset, out) {
    const head = await src.read(offset, 10);
    if (head.length < 10 || ascii(head, 0, 3) !== 'ID3') return 0;
    const size = synchsafe(head, 6);
    const footer = head[5] & 0x10 ? 10 : 0;
    const tag = await src.read(offset, 10 + size);
    const picture = parseId3Bytes(tag, out.raw, offset);
    out.picture = pickPicture(out.picture, picture);
    return 10 + size + footer;
}

const MPEG_BITRATES = {
    '1-1': [0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448],
    '1-2': [0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384],
    '1-3': [0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320],
    '2-1': [0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256],
    '2-2': [0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160],
    '2-3': [0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160],
};
const MPEG_RATES = { 3: [44100, 48000, 32000], 2: [22050, 24000, 16000], 0: [11025, 12000, 8000] };

export function mpegFrame(b, o) {
    if (b[o] !== 0xff || (b[o + 1] & 0xe0) !== 0xe0) return null;
    const versionBits = (b[o + 1] >> 3) & 3;
    const layerBits = (b[o + 1] >> 1) & 3;
    const bitrateIndex = b[o + 2] >> 4;
    const rateIndex = (b[o + 2] >> 2) & 3;
    if (versionBits === 1 || layerBits === 0 || bitrateIndex === 0 || bitrateIndex === 15 || rateIndex === 3) return null;
    const layer = 4 - layerBits;
    const v1 = versionBits === 3;
    const bitrate = MPEG_BITRATES[`${v1 ? 1 : 2}-${layer}`][bitrateIndex] * 1000;
    const sampleRate = MPEG_RATES[versionBits][rateIndex];
    const padding = (b[o + 2] >> 1) & 1;
    const mono = (b[o + 3] >> 6) === 3;
    const samples = layer === 1 ? 384 : layer === 3 && !v1 ? 576 : 1152;
    const length = layer === 1 ? (Math.floor(12 * bitrate / sampleRate) + padding) * 4 : Math.floor(samples / 8 * bitrate / sampleRate) + padding;
    return { v1, layer, bitrate, sampleRate, mono, samples, length };
}

async function parseMpeg(src, start, out) {
    const window = await src.read(start, 131072);
    let at = -1;
    let frame = null;
    for (let i = 0; i + 4 <= window.length; i++) {
        const f = mpegFrame(window, i);
        if (!f) continue;
        const next = i + f.length;
        if (next + 4 <= window.length && !mpegFrame(window, next)) continue;
        at = i;
        frame = f;
        break;
    }
    if (!frame) return;
    out.sampleRate = frame.sampleRate;
    const sideInfo = frame.v1 ? (frame.mono ? 17 : 32) : (frame.mono ? 9 : 17);
    const x = at + 4 + sideInfo;
    const tagName = ascii(window, x, 4);
    if ((tagName === 'Xing' || tagName === 'Info') && x + 12 <= window.length) {
        const flags = be32(window, x + 4);
        if (flags & 1) {
            const frames = be32(window, x + 8);
            if (frames > 0) out.duration = frames * frame.samples / frame.sampleRate;
        }
    } else if (ascii(window, at + 36, 4) === 'VBRI') {
        const frames = be32(window, at + 36 + 14);
        if (frames > 0) out.duration = frames * frame.samples / frame.sampleRate;
    }
    if (out.duration == null && frame.bitrate > 0) {
        let end = src.size;
        const tail = await src.read(src.size - 128, 128);
        if (tail.length === 128 && ascii(tail, 0, 3) === 'TAG') end -= 128;
        out.duration = Math.max(0, end - start - at) * 8 / frame.bitrate;
    }
}

async function readId3v1(src, out) {
    if (src.size < 128) return;
    const b = await src.read(src.size - 128, 128);
    if (ascii(b, 0, 3) !== 'TAG') return;
    const text = (s, l) => LATIN1.decode(b.subarray(s, s + l)).replace(/\0.*$/, '').trim();
    const raw = out.raw;
    if (!raw.title) addRaw(raw, 'title', text(3, 30));
    if (!raw.artist) addRaw(raw, 'artist', text(33, 30));
    if (!raw.album) addRaw(raw, 'album', text(63, 30));
    if (!raw.year && !raw.date) addRaw(raw, 'year', text(93, 4));
    if (b[125] === 0 && b[126] !== 0 && !raw.tracknumber) addRaw(raw, 'tracknumber', String(b[126]));
    if (!raw.genre && ID3_GENRES[b[127]]) addRaw(raw, 'genre', ID3_GENRES[b[127]]);
}

function parseOggPages(b) {
    const pages = [];
    let o = 0;
    while (o + 27 <= b.length && ascii(b, o, 4) === 'OggS') {
        const segments = b[o + 26];
        if (o + 27 + segments > b.length) break;
        const table = b.subarray(o + 27, o + 27 + segments);
        const bodyLength = table.reduce((s, v) => s + v, 0);
        const bodyStart = o + 27 + segments;
        if (bodyStart + bodyLength > b.length) {
            pages.push({ partial: true });
            break;
        }
        pages.push({ serial: le32(b, o + 14), table, body: b.subarray(bodyStart, bodyStart + bodyLength) });
        o = bodyStart + bodyLength;
    }
    return pages;
}

function oggPackets(pages, wanted) {
    const packets = [];
    let serial = null;
    let current = [];
    for (const page of pages) {
        if (page.partial) return { packets, complete: false };
        if (serial == null) serial = page.serial;
        if (page.serial !== serial) continue;
        let at = 0;
        for (const seg of page.table) {
            current.push(page.body.subarray(at, at + seg));
            at += seg;
            if (seg < 255) {
                packets.push(concat(current));
                current = [];
                if (packets.length >= wanted) return { packets, complete: true };
            }
        }
    }
    return { packets, complete: false };
}

async function parseOgg(src, out) {
    let length = 65536;
    let packets = [];
    for (;;) {
        const b = await src.read(0, length);
        const result = oggPackets(parseOggPages(b), 2);
        packets = result.packets;
        if (result.complete || length >= src.size || length >= 64 * 1048576) break;
        length *= 4;
    }
    const id = packets[0];
    if (!id) return;
    let rate = 0;
    let preSkip = 0;
    if (ascii(id, 0, 7) === '\x01vorbis') {
        out.codec = 'vorbis';
        rate = le32(id, 12);
        if (packets[1] && ascii(packets[1], 0, 7) === '\x03vorbis') vorbisComments(packets[1], 7, out.raw);
    } else if (ascii(id, 0, 8) === 'OpusHead') {
        out.codec = 'opus';
        rate = 48000;
        preSkip = le16(id, 10);
        if (packets[1] && ascii(packets[1], 0, 8) === 'OpusTags') vorbisComments(packets[1], 8, out.raw);
    } else if (ascii(id, 0, 5) === '\x7fFLAC') {
        out.codec = 'flac';
        out.lossless = true;
        const info = id.subarray(13 + 4);
        rate = (info[10] << 12) | (info[11] << 4) | (info[12] >> 4);
        if (packets[1]) vorbisComments(packets[1], 4, out.raw);
    }
    out.sampleRate = rate;
    for (const value of out.raw.metadata_block_picture ?? []) {
        try {
            const bytes = base64Bytes(value);
            const pic = flacPicture(bytes, 0);
            out.picture = pickPicture(out.picture, { type: pic.type, mime: pic.mime, bytes: bytes.slice(pic.offset, pic.offset + pic.length) });
        } catch (e) {
            continue;
        }
    }
    delete out.raw.metadata_block_picture;
    if (rate > 0) {
        const tailLength = Math.min(src.size, 262144);
        const tail = await src.read(src.size - tailLength, tailLength);
        for (let i = tail.length - 27; i >= 0; i--) {
            if (tail[i] !== 0x4f || ascii(tail, i, 4) !== 'OggS') continue;
            const granule = le64(tail, i + 6);
            if (granule > 0 && granule < 2 ** 52) {
                out.duration = Math.max(0, granule - preSkip) / rate;
                break;
            }
        }
    }
}

const RIFF_INFO = { INAM: 'title', IART: 'artist', IPRD: 'album', ICRD: 'date', IGNR: 'genre', ITRK: 'tracknumber', IPRT: 'tracknumber' };

async function parseRiff(src, out) {
    let o = 12;
    let byteRate = 0;
    for (let guard = 0; guard < 512 && o + 8 <= src.size; guard++) {
        const head = await src.read(o, 8);
        const id = ascii(head, 0, 4);
        const size = le32(head, 4);
        const body = o + 8;
        if (id === 'fmt ') {
            const b = await src.read(body, 16);
            out.sampleRate = le32(b, 4);
            byteRate = le32(b, 8);
            out.bitsPerSample = le16(b, 14);
        } else if (id === 'data') {
            const dataSize = size === 0xffffffff ? src.size - body : size;
            if (byteRate > 0) out.duration = dataSize / byteRate;
        } else if (id === 'LIST') {
            const b = await src.read(body, Math.min(size, 1048576));
            if (ascii(b, 0, 4) === 'INFO') {
                let p = 4;
                while (p + 8 <= b.length) {
                    const sub = ascii(b, p, 4);
                    const subSize = le32(b, p + 4);
                    const value = LATIN1.decode(b.subarray(p + 8, p + 8 + subSize)).replace(/\0.*$/s, '');
                    if (RIFF_INFO[sub] && !out.raw[RIFF_INFO[sub]]) addRaw(out.raw, RIFF_INFO[sub], value);
                    p += 8 + subSize + (subSize & 1);
                }
            }
        } else if (id === 'id3 ' || id === 'ID3 ') {
            const before = { ...out.raw };
            for (const key of Object.keys(out.raw)) delete out.raw[key];
            await readId3At(src, body, out);
            for (const [key, values] of Object.entries(before)) if (!out.raw[key]) out.raw[key] = values;
        }
        if (size === 0xffffffff) break;
        o = body + size + (size & 1);
    }
}

function extended80(b, o) {
    const exponent = ((b[o] & 0x7f) << 8) | b[o + 1];
    const mantissa = be32(b, o + 2) * 4294967296 + be32(b, o + 6);
    if (exponent === 0 && mantissa === 0) return 0;
    return mantissa * Math.pow(2, exponent - 16383 - 63);
}

async function parseAiff(src, out) {
    let o = 12;
    for (let guard = 0; guard < 512 && o + 8 <= src.size; guard++) {
        const head = await src.read(o, 8);
        const id = ascii(head, 0, 4);
        const size = be32(head, 4);
        const body = o + 8;
        if (id === 'COMM') {
            const b = await src.read(body, 18);
            const frames = be32(b, 2);
            out.bitsPerSample = be16(b, 6);
            const rate = extended80(b, 8);
            out.sampleRate = Math.round(rate);
            if (rate > 0) out.duration = frames / rate;
        } else if (id === 'ID3 ' || id === 'id3 ') {
            await readId3At(src, body, out);
        } else if (id === 'NAME' && !out.raw.title) {
            addRaw(out.raw, 'title', LATIN1.decode(await src.read(body, size)));
        } else if (id === 'AUTH' && !out.raw.artist) {
            addRaw(out.raw, 'artist', LATIN1.decode(await src.read(body, size)));
        }
        o = body + size + (size & 1);
    }
}

const MP4_CONTAINERS = new Set(['moov', 'trak', 'mdia', 'minf', 'stbl', 'udta', 'ilst']);
const MP4_KEYS = {
    '\u00a9nam': 'title', '\u00a9ART': 'artist', '\u00a9alb': 'album', aART: 'albumartist', '\u00a9day': 'date',
    '\u00a9gen': 'genre', '\u00a9too': null,
};
const MP4_FREEFORM = {
    isrc: 'isrc', barcode: 'barcode', upc: 'barcode', ean: 'barcode',
    'musicbrainz track id': 'musicbrainz_trackid',
    'musicbrainz album id': 'musicbrainz_albumid',
    'musicbrainz release group id': 'musicbrainz_releasegroupid',
    'musicbrainz release track id': 'musicbrainz_releasetrackid',
    artists: 'artists',
};

function mp4Atoms(b, start, end) {
    const atoms = [];
    let o = start;
    while (o + 8 <= end) {
        let size = be32(b, o);
        const type = ascii(b, o + 4, 4);
        let header = 8;
        if (size === 1) {
            size = be64(b, o + 8);
            header = 16;
        } else if (size === 0) {
            size = end - o;
        }
        if (size < header || o + size > end) break;
        atoms.push({ type, start: o, body: o + header, end: o + size });
        o += size;
    }
    return atoms;
}

function mp4DataAtoms(b, item) {
    return mp4Atoms(b, item.body, item.end).filter(a => a.type === 'data').map(a => ({
        kind: be32(b, a.body) & 0xffffff,
        start: a.body + 8,
        end: a.end,
    }));
}

function walkMp4(b, atoms, out, base) {
    for (const atom of atoms) {
        if (atom.type === 'mvhd') {
            const version = b[atom.body];
            const scale = version === 1 ? be32(b, atom.body + 20) : be32(b, atom.body + 12);
            const duration = version === 1 ? be64(b, atom.body + 24) : be32(b, atom.body + 16);
            if (scale > 0 && out.duration == null) out.duration = duration / scale;
        } else if (atom.type === 'stsd' && !out.codec) {
            const entry = mp4Atoms(b, atom.body + 8, atom.end)[0];
            if (entry) {
                out.codec = entry.type;
                if (entry.type === 'mp4a' || entry.type === 'alac' || entry.type === 'fLaC') {
                    out.sampleRate = be16(b, entry.body + 24) || out.sampleRate;
                    out.bitsPerSample = be16(b, entry.body + 18) || out.bitsPerSample;
                }
                const cookie = entry.type === 'alac' ? mp4Atoms(b, entry.body + 28, entry.end).find(a => a.type === 'alac') : null;
                if (cookie && cookie.end - cookie.body >= 28) {
                    out.bitsPerSample = b[cookie.body + 9];
                    out.sampleRate = be32(b, cookie.body + 24);
                }
            }
        } else if (atom.type === 'meta') {
            const probe = ascii(b, atom.body + 4, 4);
            const offset = probe === 'hdlr' ? 0 : 4;
            walkMp4(b, mp4Atoms(b, atom.body + offset, atom.end), out, base);
        } else if (atom.type === 'ilst') {
            for (const item of mp4Atoms(b, atom.body, atom.end)) mp4Item(b, item, out, base);
        } else if (MP4_CONTAINERS.has(atom.type)) {
            walkMp4(b, mp4Atoms(b, atom.body, atom.end), out, base);
        }
    }
}

function mp4Item(b, item, out, base) {
    const raw = out.raw;
    const values = mp4DataAtoms(b, item);
    const text = v => UTF8.decode(b.subarray(v.start, v.end));
    if (item.type === '----') {
        const parts = mp4Atoms(b, item.body, item.end);
        const name = parts.find(p => p.type === 'name');
        if (!name) return;
        const key = UTF8.decode(b.subarray(name.body + 4, name.end)).toLowerCase();
        values.forEach(v => addRaw(raw, MP4_FREEFORM[key] ?? key, text(v)));
    } else if (item.type === 'trkn' || item.type === 'disk') {
        const v = values[0];
        if (!v || v.end - v.start < 6) return;
        const number = be16(b, v.start + 2);
        const total = be16(b, v.start + 4);
        const [numKey, totalKey] = item.type === 'trkn' ? ['tracknumber', 'tracktotal'] : ['discnumber', 'disctotal'];
        if (number) addRaw(raw, numKey, String(number));
        if (total) addRaw(raw, totalKey, String(total));
    } else if (item.type === 'covr') {
        for (const v of values) {
            const mime = v.kind === 14 ? 'image/png' : v.kind === 27 ? 'image/bmp' : 'image/jpeg';
            out.picture = pickPicture(out.picture, { type: 3, mime, offset: base + v.start, length: v.end - v.start });
        }
    } else if (item.type === 'rtng') {
        const v = values[0];
        if (v) {
            const rating = b[v.start];
            if (rating === 1 || rating === 4) addRaw(raw, 'itunesadvisory', '1');
            else if (rating === 2) addRaw(raw, 'itunesadvisory', '2');
        }
    } else if (item.type === 'gnre') {
        const v = values[0];
        if (v && v.end - v.start >= 2) addRaw(raw, 'genre', ID3_GENRES[be16(b, v.start) - 1] ?? '');
    } else if (Object.hasOwn(MP4_KEYS, item.type)) {
        const key = MP4_KEYS[item.type];
        if (key) values.forEach(v => addRaw(raw, key, text(v)));
    }
}

async function parseMp4(src, out) {
    let o = 0;
    for (let guard = 0; guard < 4096 && o + 8 <= src.size; guard++) {
        const head = await src.read(o, 16);
        let size = be32(head, 0);
        const type = ascii(head, 4, 4);
        if (size === 1) size = be64(head, 8);
        else if (size === 0) size = src.size - o;
        if (size < 8) break;
        if (type === 'moov') {
            if (size > 256 * 1048576) break;
            const b = await src.read(o, size);
            walkMp4(b, mp4Atoms(b, 0, b.length), out, o);
            break;
        }
        o += size;
    }
    if (out.codec === 'alac' || out.codec === 'fLaC') out.lossless = true;
    else if (out.codec) out.lossless = false;
}

const first = (raw, ...keys) => {
    for (const key of keys) {
        const v = raw[key]?.[0];
        if (v) return v;
    }
    return null;
};

const splitNumber = value => {
    const match = /^\s*(\d+)\s*(?:\/\s*(\d+))?/.exec(value ?? '');
    return match ? [Number(match[1]), match[2] ? Number(match[2]) : null] : [null, null];
};

export function normalizeDate(value) {
    if (!value) return null;
    const text = String(value).trim();
    let m = /^(\d{4})(?:[-./](\d{1,2})(?:[-./](\d{1,2}))?)?/.exec(text);
    if (m) {
        const pad = s => s.padStart(2, '0');
        if (m[3]) return `${m[1]}-${pad(m[2])}-${pad(m[3])}`;
        if (m[2]) return `${m[1]}-${pad(m[2])}`;
        return m[1];
    }
    m = /^(\d{1,2})[./](\d{1,2})[./](\d{4})$/.exec(text);
    if (m) return `${m[3]}-${m[2].padStart(2, '0')}-${m[1].padStart(2, '0')}`;
    return null;
}

const splitArtists = values => values.flatMap(v => v.split(/\s*;\s*|\0/)).map(s => s.trim()).filter(Boolean);
const uuidOf = value => /[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/i.exec(value ?? '')?.[0].toLowerCase() ?? null;

export function normalizeTags(raw) {
    const [trackNumber, trackTotalInline] = splitNumber(first(raw, 'tracknumber', 'track'));
    const [discNumber, discTotalInline] = splitNumber(first(raw, 'discnumber', 'disc'));
    const total = key => {
        const n = Number.parseInt(first(raw, ...key) ?? '', 10);
        return Number.isFinite(n) && n > 0 ? n : null;
    };
    let date = normalizeDate(first(raw, 'date', 'originaldate', 'year', 'originalyear'));
    const id3Date = first(raw, 'id3date');
    if (date && date.length === 4 && id3Date && /^\d{4}$/.test(id3Date)) {
        date = `${date}-${id3Date.slice(2, 4)}-${id3Date.slice(0, 2)}`;
    }
    const artists = raw.artists?.length ? splitArtists(raw.artists) : splitArtists(raw.artist ?? []);
    const albumArtists = splitArtists(raw.albumartist ?? raw['album artist'] ?? raw.album_artist ?? []);
    const advisory = first(raw, 'itunesadvisory', 'explicit', 'advisory');
    const barcode = first(raw, 'barcode', 'upc', 'ean');
    return {
        title: first(raw, 'title'),
        artists,
        album: first(raw, 'album'),
        albumArtists,
        trackNumber,
        trackTotal: trackTotalInline ?? total(['tracktotal', 'totaltracks']),
        discNumber,
        discTotal: discTotalInline ?? total(['disctotal', 'totaldiscs']),
        releaseDate: date,
        genre: first(raw, 'genre'),
        isrc: first(raw, 'isrc')?.replace(/[-\s]/g, '').toUpperCase() ?? null,
        barcode: barcode ? barcode.replace(/\s/g, '') : null,
        musicBrainzRecordingId: uuidOf(first(raw, 'musicbrainz_trackid')),
        musicBrainzReleaseId: uuidOf(first(raw, 'musicbrainz_albumid')),
        musicBrainzReleaseGroupId: uuidOf(first(raw, 'musicbrainz_releasegroupid')),
        sourceUrl: first(raw, 'url', 'website'),
        explicit: advisory == null ? null : advisory === '1' || advisory.toLowerCase() === 'true' || advisory.toLowerCase() === 'explicit',
        lengthMs: Number(first(raw, 'length')) || null,
    };
}

export async function readAudioInfo(src, fileName = '') {
    const out = { format: null, codec: null, lossless: null, duration: null, sampleRate: null, bitsPerSample: null, raw: {}, picture: null };
    const head = await src.read(0, 12);
    let start = 0;
    if (ascii(head, 0, 3) === 'ID3') {
        start = await readId3At(src, 0, out);
    }
    const probe = start ? await src.read(start, 12) : head;
    const kind = ascii(probe, 0, 4);
    if (kind === 'fLaC') {
        out.format = 'flac';
        out.lossless = true;
        await parseFlac(src, start, out);
    } else if (kind === 'OggS') {
        out.format = 'ogg';
        out.lossless = false;
        await parseOgg(src, out);
    } else if ((kind === 'RIFF' || kind === 'RF64') && ascii(probe, 8, 4) === 'WAVE') {
        out.format = 'wav';
        out.lossless = true;
        await parseRiff(src, out);
    } else if (kind === 'FORM' && /^AIF[FC]$/.test(ascii(probe, 8, 4))) {
        out.format = 'aiff';
        out.lossless = true;
        await parseAiff(src, out);
    } else if (ascii(probe, 4, 4) === 'ftyp') {
        out.format = 'mp4';
        await parseMp4(src, out);
    } else {
        const ext = extensionOf(fileName);
        if (ext === 'mp3' || mpegFrame(probe, 0) || start > 0) {
            out.format = 'mp3';
            out.codec = 'mp3';
            out.lossless = false;
            await parseMpeg(src, start, out);
            await readId3v1(src, out);
        }
    }
    const tags = normalizeTags(out.raw);
    if (out.duration == null && tags.lengthMs) out.duration = tags.lengthMs / 1000;
    return { ...out, tags };
}
