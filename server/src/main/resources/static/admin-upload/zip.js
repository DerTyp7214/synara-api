const UTF8_STRICT = new TextDecoder('utf-8', { fatal: true });
const CP1252 = new TextDecoder('windows-1252');

const le16 = (b, o) => b[o] | (b[o + 1] << 8);
const le32 = (b, o) => (b[o] | (b[o + 1] << 8) | (b[o + 2] << 16)) + ((b[o + 3] << 24) >>> 0);
const le64 = (b, o) => le32(b, o + 4) * 4294967296 + le32(b, o);

export class ZipError extends Error {}

async function read(blob, offset, length) {
    return new Uint8Array(await blob.slice(offset, offset + length).arrayBuffer());
}

function decodeName(bytes, utf8Flag) {
    if (utf8Flag) return new TextDecoder('utf-8').decode(bytes);
    try {
        return UTF8_STRICT.decode(bytes);
    } catch (e) {
        return CP1252.decode(bytes);
    }
}

async function findEnd(blob) {
    const length = Math.min(blob.size, 65557);
    const tail = await read(blob, blob.size - length, length);
    for (let i = tail.length - 22; i >= 0; i--) {
        if (tail[i] !== 0x50 || le32(tail, i) !== 0x06054b50) continue;
        const end = {
            entries: le16(tail, i + 10),
            cdSize: le32(tail, i + 12),
            cdOffset: le32(tail, i + 16),
        };
        const position = blob.size - length + i;
        if (position >= 20) {
            const locator = await read(blob, position - 20, 20);
            if (le32(locator, 0) === 0x07064b50) {
                const z = await read(blob, le64(locator, 8), 56);
                if (le32(z, 0) === 0x06064b50) {
                    end.entries = le64(z, 32);
                    end.cdSize = le64(z, 40);
                    end.cdOffset = le64(z, 48);
                }
            }
        }
        return end;
    }
    throw new ZipError('This is not a zip archive or it is damaged.');
}

function zip64Values(extra, wanted) {
    let o = 0;
    while (o + 4 <= extra.length) {
        const id = le16(extra, o);
        const size = le16(extra, o + 2);
        if (id === 0x0001) {
            const values = {};
            let p = o + 4;
            for (const key of wanted) {
                values[key] = le64(extra, p);
                p += 8;
            }
            return values;
        }
        o += 4 + size;
    }
    return {};
}

export function isJunkEntry(name) {
    const parts = name.split('/');
    return parts.some(p => p === '__MACOSX' || p.startsWith('._')) || parts[parts.length - 1] === '.DS_Store';
}

export async function readZip(blob) {
    const end = await findEnd(blob);
    if (end.cdOffset + end.cdSize > blob.size) throw new ZipError('The zip archive is incomplete.');
    const cd = await read(blob, end.cdOffset, end.cdSize);
    const entries = [];
    let o = 0;
    for (let i = 0; i < end.entries && o + 46 <= cd.length; i++) {
        if (le32(cd, o) !== 0x02014b50) throw new ZipError('The zip directory is damaged.');
        const flags = le16(cd, o + 8);
        const method = le16(cd, o + 10);
        let compressedSize = le32(cd, o + 20);
        let size = le32(cd, o + 24);
        const nameLength = le16(cd, o + 28);
        const extraLength = le16(cd, o + 30);
        const commentLength = le16(cd, o + 32);
        let headerOffset = le32(cd, o + 42);
        const name = decodeName(cd.subarray(o + 46, o + 46 + nameLength), (flags & 0x800) !== 0);
        const extra = cd.subarray(o + 46 + nameLength, o + 46 + nameLength + extraLength);
        const wanted = [];
        if (size === 0xffffffff) wanted.push('size');
        if (compressedSize === 0xffffffff) wanted.push('compressedSize');
        if (headerOffset === 0xffffffff) wanted.push('headerOffset');
        if (wanted.length) {
            const values = zip64Values(extra, wanted);
            size = values.size ?? size;
            compressedSize = values.compressedSize ?? compressedSize;
            headerOffset = values.headerOffset ?? headerOffset;
        }
        o += 46 + nameLength + extraLength + commentLength;
        if (name.endsWith('/')) continue;
        entries.push({
            name,
            size,
            compressedSize,
            method,
            encrypted: (flags & 1) !== 0,
            supported: (flags & 1) === 0 && (method === 0 || method === 8),
            headerOffset,
        });
    }
    return entries;
}

export async function entryBlob(zip, entry, type = '') {
    if (entry.encrypted) throw new ZipError(`${entry.name} is encrypted.`);
    if (entry.method !== 0 && entry.method !== 8) throw new ZipError(`${entry.name} uses an unsupported compression method.`);
    const local = await read(zip, entry.headerOffset, 30);
    if (le32(local, 0) !== 0x04034b50) throw new ZipError(`${entry.name} could not be found in the archive.`);
    const start = entry.headerOffset + 30 + le16(local, 26) + le16(local, 28);
    const data = zip.slice(start, start + entry.compressedSize);
    if (entry.method === 0) return type ? new Blob([data], { type }) : data;
    const stream = data.stream().pipeThrough(new DecompressionStream('deflate-raw'));
    const out = await new Response(stream).blob();
    return type ? new Blob([out], { type }) : out;
}
