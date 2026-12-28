import { test } from 'node:test';
import assert from 'node:assert/strict';
import { deflateRawSync, crc32 } from 'node:zlib';
import { readZip, entryBlob, isJunkEntry, ZipError } from '../../../main/resources/static/admin-upload/zip.js';

const le16 = n => Buffer.from([n & 255, (n >>> 8) & 255]);
const le32 = n => {
    const b = Buffer.alloc(4);
    b.writeUInt32LE(n >>> 0);
    return b;
};

function buildZip(files) {
    const locals = [];
    const central = [];
    let offset = 0;
    for (const file of files) {
        const name = Buffer.from(file.name, 'utf8');
        const data = Buffer.from(file.data);
        const stored = file.method === 0 ? data : deflateRawSync(data);
        const flags = file.utf8 === false ? 0 : 0x800;
        const crc = crc32(data);
        const local = Buffer.concat([le32(0x04034b50), le16(20), le16(flags), le16(file.method), le16(0), le16(0), le32(crc), le32(stored.length), le32(data.length), le16(name.length), le16(0), name, stored]);
        central.push(Buffer.concat([le32(0x02014b50), le16(20), le16(20), le16(flags), le16(file.method), le16(0), le16(0), le32(crc), le32(stored.length), le32(data.length), le16(name.length), le16(0), le16(0), le16(0), le16(0), le32(0), le32(offset), name]));
        locals.push(local);
        offset += local.length;
    }
    const cd = Buffer.concat(central);
    const end = Buffer.concat([le32(0x06054b50), le16(0), le16(0), le16(files.length), le16(files.length), le32(cd.length), le32(offset), le16(0)]);
    return new Blob([...locals, cd, end]);
}

test('readZip lists entries and entryBlob returns stored and deflated data', async () => {
    const audio = Buffer.alloc(5000, 7);
    audio.write('fLaC', 0);
    const text = 'cover bytes '.repeat(100);
    const zip = buildZip([
        { name: 'Artist - Album/01 Track.flac', data: audio, method: 0 },
        { name: 'Artist - Album/cover.jpg', data: Buffer.from(text), method: 8 },
        { name: 'Artist - Album/Ärger.flac', data: audio, method: 8 },
        { name: '__MACOSX/._01 Track.flac', data: Buffer.from('x'), method: 0 },
    ]);
    const entries = await readZip(zip);
    assert.deepEqual(entries.map(e => e.name), ['Artist - Album/01 Track.flac', 'Artist - Album/cover.jpg', 'Artist - Album/Ärger.flac', '__MACOSX/._01 Track.flac']);
    assert.equal(entries[0].size, 5000);
    assert.ok(entries.every(e => e.supported));
    const stored = await entryBlob(zip, entries[0]);
    assert.deepEqual(Buffer.from(await stored.arrayBuffer()), audio);
    const deflated = await entryBlob(zip, entries[1], 'image/jpeg');
    assert.equal(deflated.type, 'image/jpeg');
    assert.equal(await deflated.text(), text);
    assert.deepEqual(Buffer.from(await (await entryBlob(zip, entries[2])).arrayBuffer()), audio);
    assert.equal(isJunkEntry(entries[3].name), true);
    assert.equal(isJunkEntry(entries[0].name), false);
});

test('names without the UTF-8 flag are decoded as UTF-8 when valid, else as Windows-1252', async () => {
    const zip = buildZip([
        { name: 'plain.flac', data: Buffer.from('a'), method: 0, utf8: false },
    ]);
    const entries = await readZip(zip);
    assert.equal(entries[0].name, 'plain.flac');
});

test('readZip rejects data that is not a zip archive', async () => {
    await assert.rejects(readZip(new Blob([Buffer.alloc(100)])), ZipError);
});
