import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readAudioInfo, bytesSource, blobSource, normalizeTags, normalizeDate, mpegFrame } from '../../../main/resources/static/admin-upload/tags.js';

const enc = new TextEncoder();
const bytes = (...parts) => {
    const arrays = parts.map(p => (typeof p === 'string' ? Uint8Array.from(p, c => c.charCodeAt(0)) : p instanceof Uint8Array ? p : Uint8Array.from(p)));
    const out = new Uint8Array(arrays.reduce((s, a) => s + a.length, 0));
    let at = 0;
    arrays.forEach(a => {
        out.set(a, at);
        at += a.length;
    });
    return out;
};
const be32 = n => [(n >>> 24) & 255, (n >>> 16) & 255, (n >>> 8) & 255, n & 255];
const be16 = n => [(n >>> 8) & 255, n & 255];
const le32 = n => [n & 255, (n >>> 8) & 255, (n >>> 16) & 255, (n >>> 24) & 255];
const le16 = n => [n & 255, (n >>> 8) & 255];
const synchsafe = n => [(n >> 21) & 127, (n >> 14) & 127, (n >> 7) & 127, n & 127];
const PICTURE = Uint8Array.from([0xff, 0xd8, 0xff, 0xe0, 1, 2, 3, 4, 0xff, 0xd9]);

const sliceOf = (file, picture) => picture.bytes ?? file.subarray(picture.offset, picture.offset + picture.length);

function vorbisBlock(comments) {
    const vendor = enc.encode('test');
    const entries = comments.map(c => enc.encode(c));
    return bytes(le32(vendor.length), vendor, le32(entries.length), ...entries.flatMap(e => [le32(e.length), e]));
}

function flacFile() {
    const rate = 44100;
    const samples = rate * 180;
    const info = new Uint8Array(34);
    info[10] = (rate >> 12) & 255;
    info[11] = (rate >> 4) & 255;
    info[12] = ((rate & 15) << 4) | (1 << 1) | 0;
    info[13] = (15 << 4) | 0;
    info.set(be32(samples), 14);
    const comments = vorbisBlock([
        'TITLE=Ünïcode Song', 'ARTIST=First', 'ARTIST=Second', 'ALBUM=An Album', 'ALBUMARTIST=First',
        'TRACKNUMBER=3', 'TRACKTOTAL=12', 'DISCNUMBER=2/2', 'DATE=2011-05-03', 'GENRE=Rock', 'ISRC=gb-aaa-11-00001',
        'BARCODE=0123456789012', 'MUSICBRAINZ_TRACKID=11111111-2222-3333-4444-555555555555',
        'MUSICBRAINZ_ALBUMID=AAAAAAAA-2222-3333-4444-555555555555', 'ITUNESADVISORY=1',
    ]);
    const mime = enc.encode('image/jpeg');
    const picture = bytes(be32(3), be32(mime.length), mime, be32(0), be32(1), be32(1), be32(24), be32(0), be32(PICTURE.length), PICTURE);
    const block = (type, body, last) => bytes([(last ? 0x80 : 0) | type, (body.length >> 16) & 255, (body.length >> 8) & 255, body.length & 255], body);
    return bytes('fLaC', block(0, info), block(4, comments), block(6, picture, true), new Uint8Array(64));
}

test('FLAC: stream info, Vorbis comments and the front cover', async () => {
    const file = flacFile();
    const info = await readAudioInfo(bytesSource(file), 'x.flac');
    assert.equal(info.format, 'flac');
    assert.equal(info.lossless, true);
    assert.equal(info.sampleRate, 44100);
    assert.equal(info.bitsPerSample, 16);
    assert.equal(info.duration, 180);
    assert.equal(info.tags.title, 'Ünïcode Song');
    assert.deepEqual(info.tags.artists, ['First', 'Second']);
    assert.deepEqual(info.tags.albumArtists, ['First']);
    assert.equal(info.tags.trackNumber, 3);
    assert.equal(info.tags.trackTotal, 12);
    assert.equal(info.tags.discNumber, 2);
    assert.equal(info.tags.discTotal, 2);
    assert.equal(info.tags.releaseDate, '2011-05-03');
    assert.equal(info.tags.isrc, 'GBAAA1100001');
    assert.equal(info.tags.barcode, '0123456789012');
    assert.equal(info.tags.musicBrainzRecordingId, '11111111-2222-3333-4444-555555555555');
    assert.equal(info.tags.musicBrainzReleaseId, 'aaaaaaaa-2222-3333-4444-555555555555');
    assert.equal(info.tags.explicit, true);
    assert.equal(info.picture.mime, 'image/jpeg');
    assert.deepEqual(sliceOf(file, info.picture), PICTURE);
});

test('FLAC read from a Blob gives the same result', async () => {
    const file = flacFile();
    const info = await readAudioInfo(blobSource(new Blob([file])), 'x.flac');
    assert.equal(info.tags.album, 'An Album');
    assert.equal(info.duration, 180);
});

function id3Frame(id, body, version) {
    const size = version === 4 ? synchsafe(body.length) : be32(body.length);
    return bytes(id, size, [0, 0], body);
}

function mpegFrames(count) {
    const header = [0xff, 0xfb, 0x90, 0x00];
    const length = Math.floor(144 * 128000 / 44100);
    const frame = new Uint8Array(length);
    frame.set(header, 0);
    const xing = new Uint8Array(length);
    xing.set(header, 0);
    xing.set(enc.encode('Xing'), 4 + 32);
    xing.set(be32(1), 4 + 32 + 4);
    xing.set(be32(count), 4 + 32 + 8);
    return bytes(xing, frame, frame, frame);
}

test('MP3 with ID3v2.4: UTF-8 text, multiple artists, TXXX, UFID, APIC and Xing duration', async () => {
    const utf8 = s => bytes([3], enc.encode(s));
    const frames = bytes(
        id3Frame('TIT2', utf8('Café'), 4),
        id3Frame('TPE1', bytes([3], enc.encode('One'), [0], enc.encode('Two')), 4),
        id3Frame('TALB', utf8('Album'), 4),
        id3Frame('TPE2', utf8('One'), 4),
        id3Frame('TRCK', utf8('4/9'), 4),
        id3Frame('TPOS', utf8('1/1'), 4),
        id3Frame('TDRC', utf8('2020-02'), 4),
        id3Frame('TCON', utf8('(17)'), 4),
        id3Frame('TSRC', utf8('USRC17607839'), 4),
        id3Frame('TXXX', bytes([3], enc.encode('MusicBrainz Album Id'), [0], enc.encode('bbbbbbbb-2222-3333-4444-555555555555')), 4),
        id3Frame('TXXX', bytes([3], enc.encode('BARCODE'), [0], enc.encode('5012345678900')), 4),
        id3Frame('UFID', bytes('http://musicbrainz.org', [0], 'cccccccc-2222-3333-4444-555555555555'), 4),
        id3Frame('APIC', bytes([0], 'image/jpeg', [0], [3], 'front', [0], PICTURE), 4),
    );
    const tag = bytes('ID3', [4, 0, 0], synchsafe(frames.length), frames);
    const file = bytes(tag, mpegFrames(1000));
    const info = await readAudioInfo(bytesSource(file), 'x.mp3');
    assert.equal(info.format, 'mp3');
    assert.equal(info.lossless, false);
    assert.equal(info.tags.title, 'Café');
    assert.deepEqual(info.tags.artists, ['One', 'Two']);
    assert.deepEqual(info.tags.albumArtists, ['One']);
    assert.equal(info.tags.trackNumber, 4);
    assert.equal(info.tags.trackTotal, 9);
    assert.equal(info.tags.releaseDate, '2020-02');
    assert.equal(info.tags.genre, 'Rock');
    assert.equal(info.tags.isrc, 'USRC17607839');
    assert.equal(info.tags.barcode, '5012345678900');
    assert.equal(info.tags.musicBrainzReleaseId, 'bbbbbbbb-2222-3333-4444-555555555555');
    assert.equal(info.tags.musicBrainzRecordingId, 'cccccccc-2222-3333-4444-555555555555');
    assert.ok(Math.abs(info.duration - 1000 * 1152 / 44100) < 0.001);
    assert.deepEqual(sliceOf(file, info.picture), PICTURE);
});

test('MP3 with ID3v2.3: UTF-16 text and TYER plus TDAT', async () => {
    const utf16 = s => bytes([1, 0xff, 0xfe], ...[...s].map(c => le16(c.charCodeAt(0))), [0, 0]);
    const frames = bytes(
        id3Frame('TIT2', utf16('Söng'), 3),
        id3Frame('TPE1', utf16('Artist'), 3),
        id3Frame('TYER', bytes([0], '1999'), 3),
        id3Frame('TDAT', bytes([0], '3112'), 3),
        id3Frame('TCON', bytes([0], '13'), 3),
    );
    const tag = bytes('ID3', [3, 0, 0], synchsafe(frames.length), frames);
    const info = await readAudioInfo(bytesSource(bytes(tag, mpegFrames(10))), 'x.mp3');
    assert.equal(info.tags.title, 'Söng');
    assert.deepEqual(info.tags.artists, ['Artist']);
    assert.equal(info.tags.releaseDate, '1999-12-31');
    assert.equal(info.tags.genre, 'Pop');
});

test('MP3 without ID3v2 falls back to ID3v1', async () => {
    const v1 = new Uint8Array(128);
    v1.set(enc.encode('TAG'), 0);
    v1.set(enc.encode('Old Title'), 3);
    v1.set(enc.encode('Old Artist'), 33);
    v1.set(enc.encode('Old Album'), 63);
    v1.set(enc.encode('1987'), 93);
    v1[126] = 5;
    v1[127] = 17;
    const info = await readAudioInfo(bytesSource(bytes(mpegFrames(10), v1)), 'x.mp3');
    assert.equal(info.tags.title, 'Old Title');
    assert.deepEqual(info.tags.artists, ['Old Artist']);
    assert.equal(info.tags.trackNumber, 5);
    assert.equal(info.tags.releaseDate, '1987');
    assert.equal(info.tags.genre, 'Rock');
});

const atom = (type, ...body) => {
    const content = bytes(...body);
    return bytes(be32(content.length + 8), type, content);
};
const dataAtom = (kind, value) => atom('data', be32(kind), be32(0), value);

test('MP4/ALAC: ilst items, freeform tags, cover and codec', async () => {
    const mvhd = atom('mvhd', [0, 0, 0, 0], be32(0), be32(0), be32(1000), be32(245500), new Uint8Array(80));
    const cookie = atom('alac', [0, 0, 0, 0], be32(4096), [0, 24, 40, 10, 14, 2], be16(255), be32(0), be32(0), be32(96000));
    const alacEntry = atom('alac', new Uint8Array(6), be16(1), new Uint8Array(8), be16(2), be16(16), be16(0), be16(0), be16(0), be16(0), cookie);
    const stsd = atom('stsd', [0, 0, 0, 0], be32(1), alacEntry);
    const trak = atom('trak', atom('mdia', atom('minf', atom('stbl', stsd))));
    const ilst = atom('ilst',
        atom('\u00a9nam', dataAtom(1, enc.encode('Track Name'))),
        atom('\u00a9ART', dataAtom(1, enc.encode('Performer'))),
        atom('aART', dataAtom(1, enc.encode('Album Artist'))),
        atom('\u00a9alb', dataAtom(1, enc.encode('Record'))),
        atom('\u00a9day', dataAtom(1, enc.encode('2018-10-05T07:00:00Z'))),
        atom('trkn', dataAtom(0, bytes(be16(0), be16(7), be16(11), be16(0)))),
        atom('disk', dataAtom(0, bytes(be16(0), be16(1), be16(2)))),
        atom('rtng', dataAtom(21, [1])),
        atom('covr', dataAtom(13, PICTURE)),
        atom('----', atom('mean', [0, 0, 0, 0], 'com.apple.iTunes'), atom('name', [0, 0, 0, 0], 'ISRC'), dataAtom(1, enc.encode('GBXYZ1800001'))),
        atom('----', atom('mean', [0, 0, 0, 0], 'com.apple.iTunes'), atom('name', [0, 0, 0, 0], 'MusicBrainz Release Group Id'), dataAtom(1, enc.encode('dddddddd-2222-3333-4444-555555555555'))),
    );
    const meta = atom('meta', [0, 0, 0, 0], atom('hdlr', new Uint8Array(25)), ilst);
    const moov = atom('moov', mvhd, trak, atom('udta', meta));
    const file = bytes(atom('ftyp', 'M4A ', be32(0)), atom('mdat', new Uint8Array(100)), moov);
    const info = await readAudioInfo(bytesSource(file), 'x.m4a');
    assert.equal(info.format, 'mp4');
    assert.equal(info.codec, 'alac');
    assert.equal(info.lossless, true);
    assert.equal(info.sampleRate, 96000);
    assert.equal(info.bitsPerSample, 24);
    assert.equal(info.duration, 245.5);
    assert.equal(info.tags.title, 'Track Name');
    assert.deepEqual(info.tags.albumArtists, ['Album Artist']);
    assert.equal(info.tags.trackNumber, 7);
    assert.equal(info.tags.trackTotal, 11);
    assert.equal(info.tags.discNumber, 1);
    assert.equal(info.tags.discTotal, 2);
    assert.equal(info.tags.releaseDate, '2018-10-05');
    assert.equal(info.tags.explicit, true);
    assert.equal(info.tags.isrc, 'GBXYZ1800001');
    assert.equal(info.tags.musicBrainzReleaseGroupId, 'dddddddd-2222-3333-4444-555555555555');
    assert.equal(info.picture.mime, 'image/jpeg');
    assert.deepEqual(sliceOf(file, info.picture), PICTURE);
});

function oggPage(serial, sequence, granule, packet, headerType = 0) {
    const segments = [];
    let left = packet.length;
    while (left >= 255) {
        segments.push(255);
        left -= 255;
    }
    segments.push(left);
    const granuleBytes = [...le32(granule % 4294967296), ...le32(Math.floor(granule / 4294967296))];
    return bytes('OggS', [0, headerType], granuleBytes, le32(serial), le32(sequence), le32(0), [segments.length], segments, packet);
}

test('Ogg Opus: OpusTags, embedded picture and duration from the last granule', async () => {
    const head = bytes('OpusHead', [1, 2], le16(312), le32(48000), le16(0), [0]);
    const mime = enc.encode('image/png');
    const pictureBlock = bytes(be32(3), be32(mime.length), mime, be32(0), be32(1), be32(1), be32(24), be32(0), be32(PICTURE.length), PICTURE);
    const base64 = Buffer.from(pictureBlock).toString('base64');
    const tags = bytes('OpusTags', vorbisBlock(['TITLE=Opus Song', 'ARTIST=Opus Artist', `METADATA_BLOCK_PICTURE=${base64}`, 'TRACKNUMBER=2']));
    const file = bytes(
        oggPage(7, 0, 0, head, 2),
        oggPage(7, 1, 0, tags),
        oggPage(7, 2, 48000 * 5, new Uint8Array(300)),
        oggPage(7, 3, 48000 * 10 + 312, new Uint8Array(300), 4),
    );
    const info = await readAudioInfo(bytesSource(file), 'x.opus');
    assert.equal(info.format, 'ogg');
    assert.equal(info.codec, 'opus');
    assert.equal(info.lossless, false);
    assert.equal(info.duration, 10);
    assert.equal(info.tags.title, 'Opus Song');
    assert.equal(info.tags.trackNumber, 2);
    assert.equal(info.picture.mime, 'image/png');
    assert.deepEqual(sliceOf(file, info.picture), PICTURE);
});

test('WAV: format chunk, data size and LIST INFO', async () => {
    const fmt = bytes(le16(1), le16(2), le32(44100), le32(176400), le16(4), le16(16));
    const infoList = bytes('INFO', 'INAM', le32(6), 'Title\0', 'IART', le32(4), 'Art\0', 'ITRK', le32(2), '5\0');
    const body = bytes('WAVE', 'fmt ', le32(fmt.length), fmt, 'LIST', le32(infoList.length), infoList, 'data', le32(176400 * 2), new Uint8Array(16));
    const file = bytes('RIFF', le32(body.length), body);
    const info = await readAudioInfo(bytesSource(file), 'x.wav');
    assert.equal(info.format, 'wav');
    assert.equal(info.lossless, true);
    assert.equal(info.duration, 2);
    assert.equal(info.tags.title, 'Title');
    assert.deepEqual(info.tags.artists, ['Art']);
    assert.equal(info.tags.trackNumber, 5);
});

test('AIFF: COMM chunk with an 80-bit sample rate', async () => {
    const rate = bytes([0x40, 0x0e, 0xac, 0x44, 0, 0, 0, 0, 0, 0]);
    const comm = bytes(be16(2), be32(44100 * 3), be16(16), rate);
    const body = bytes('AIFF', 'COMM', be32(comm.length), comm, 'NAME', be32(4), 'Name');
    const info = await readAudioInfo(bytesSource(bytes('FORM', be32(body.length), body)), 'x.aiff');
    assert.equal(info.format, 'aiff');
    assert.equal(info.sampleRate, 44100);
    assert.equal(info.duration, 3);
    assert.equal(info.tags.title, 'Name');
});

test('unknown content gives no format and no tags', async () => {
    const info = await readAudioInfo(bytesSource(new Uint8Array(64)), 'x.bin');
    assert.equal(info.format, null);
    assert.equal(info.tags.title, null);
});

test('normalizeTags and normalizeDate', () => {
    const tags = normalizeTags({ artist: ['A; B'], tracknumber: ['01/10'], totaldiscs: ['3'], date: ['2011'], upc: ['0 12345 67890 5'] });
    assert.deepEqual(tags.artists, ['A', 'B']);
    assert.equal(tags.trackNumber, 1);
    assert.equal(tags.trackTotal, 10);
    assert.equal(tags.discTotal, 3);
    assert.equal(tags.barcode, '012345678905');
    assert.equal(normalizeDate('2011.5.3'), '2011-05-03');
    assert.equal(normalizeDate('03.05.2011'), '2011-05-03');
    assert.equal(normalizeDate('soon'), null);
});

test('mpegFrame rejects invalid headers', () => {
    assert.equal(mpegFrame(Uint8Array.from([0xff, 0xfb, 0xf0, 0]), 0), null);
    assert.equal(mpegFrame(Uint8Array.from([0xff, 0xfb, 0x90, 0]), 0).bitrate, 128000);
});
