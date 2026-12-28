import { test } from 'node:test';
import assert from 'node:assert/strict';
import * as L from '../../../main/resources/static/admin-upload/logic.js';

const track = (id, meta, extra = {}) => ({ id, path: extra.path ?? `${id}.flac`, size: 1000, duration: extra.duration ?? null, meta: { ...L.emptyMeta(), ...meta }, ...extra });

const release = {
    id: 'aaaaaaaa-0000-0000-0000-000000000001',
    title: 'The Album',
    date: '2011-05-03',
    country: 'XE',
    barcode: '0123456789012',
    status: 'Official',
    releaseGroup: { id: 'bbbbbbbb-0000-0000-0000-000000000001', title: 'The Album', genres: [{ name: 'indie rock', count: 3 }] },
    artistCredit: [{ name: 'Band', joinphrase: '' }],
    media: [
        {
            format: 'Digital Media', trackCount: 3, tracks: [
                { id: 't1', position: 1, number: '1', title: 'Opening', recording: { id: 'r1', length: 200000, isrcs: ['GBAAA1100001'], artistCredit: [{ name: 'Band' }] } },
                { id: 't2', position: 2, number: '2', title: 'Middle Song', recording: { id: 'r2', length: 180000, isrcs: [], artistCredit: [{ name: 'Band' }, { name: 'Guest' }] } },
                { id: 't3', position: 3, number: '3', title: 'Closing Time', recording: { id: 'r3', length: 300000, isrcs: [], artistCredit: [{ name: 'Band' }] } },
            ],
        },
    ],
};

test('parsePath reads artist, album, year, disc and track from folders and file names', () => {
    assert.deepEqual(L.parsePath('Artist - Album (2011)/CD2/03 Title.flac'), {
        artist: 'Artist', album: 'Album', year: '2011', discNumber: 2, trackNumber: 3, title: 'Title', trackArtist: null,
    });
    const discTrack = L.parsePath('Some Album/1-03 Another Title.flac');
    assert.equal(discTrack.discNumber, 1);
    assert.equal(discTrack.trackNumber, 3);
    assert.equal(discTrack.title, 'Another Title');
    const nested = L.parsePath('Pink Floyd/The Wall/Disc 2/01 Hey You.flac');
    assert.equal(nested.artist, 'Pink Floyd');
    assert.equal(nested.album, 'The Wall');
    assert.equal(nested.discNumber, 2);
    assert.equal(nested.title, 'Hey You');
    const quality = L.parsePath('Artist - 2011 - Album [FLAC 24-96]/07. Song Name.flac');
    assert.equal(quality.album, 'Album');
    assert.equal(quality.year, '2011');
    assert.equal(quality.trackNumber, 7);
    const artistInName = L.parsePath('Compilation/05 - Somebody - A Song.mp3');
    assert.equal(artistInName.trackArtist, 'Somebody');
    assert.equal(artistInName.title, 'A Song');
    const sameArtist = L.parsePath('Band/Album/02 Band - Song.flac');
    assert.equal(sameArtist.trackArtist, null);
    assert.equal(sameArtist.title, 'Song');
    assert.equal(L.parsePath('archive/03_Title_Here.flac').title, 'Title Here');
    assert.equal(L.parsePath('x/1999.flac').trackNumber, null);
    assert.equal(L.parsePath('Artist - Album.zip/01.flac').album, 'Album');
});

test('albumFolder drops disc folders so discs of one album share a folder', () => {
    assert.equal(L.albumFolder('A - B/CD1/01.flac'), 'A - B');
    assert.equal(L.albumFolder('A - B/Disc 2/01.flac'), 'A - B');
    assert.equal(L.albumFolder('A - B/01.flac'), 'A - B');
});

test('groupTracks groups by release id, then album and album artist tags, then folder', () => {
    const tracks = [
        track('1', { album: 'X', albumArtists: ['A'] }, { path: 'one/1.flac' }),
        track('2', { album: 'x', albumArtists: ['a'] }, { path: 'two/2.flac' }),
        track('3', { album: 'X', albumArtists: ['B'] }, { path: 'one/3.flac' }),
        track('4', {}, { path: 'folder/CD1/4.flac' }),
        track('5', {}, { path: 'folder/CD2/5.flac' }),
        track('6', { album: 'Y', musicBrainzReleaseId: 'id' }, { path: 'a/6.flac' }),
        track('7', { album: 'Z', musicBrainzReleaseId: 'id' }, { path: 'b/7.flac' }),
        track('8', { album: 'Comp' }, { path: 'comp/8.flac' }),
        track('9', { album: 'Comp' }, { path: 'comp/9.flac' }),
    ];
    const groups = L.groupTracks(tracks).map(g => g.trackIds);
    assert.deepEqual(groups, [['1', '2'], ['3'], ['4', '5'], ['6', '7'], ['8', '9']]);
});

test('fillAlbumDefaults uses the shared artist as album artist and numbers the first disc', () => {
    const filled = L.fillAlbumDefaults([
        track('1', { artists: ['Solo'], discNumber: 2 }),
        track('2', { artists: ['Solo'] }),
    ]);
    assert.deepEqual(filled.map(t => t.meta.albumArtists), [['Solo'], ['Solo']]);
    assert.equal(filled[1].meta.discNumber, 1);
    const mixed = L.fillAlbumDefaults([track('1', { artists: ['A'] }), track('2', { artists: ['B'] })], 'Folder Artist');
    assert.deepEqual(mixed[0].meta.albumArtists, ['Folder Artist']);
});

test('initialMeta prefers tags and falls back to the path', () => {
    const fromTags = L.initialMeta({ title: 'T', artists: ['A'], album: 'Al', albumArtists: [], trackNumber: 4 }, 'x/y/01 Other.flac');
    assert.equal(fromTags.meta.title, 'T');
    assert.equal(fromTags.meta.trackNumber, 4);
    assert.equal(fromTags.fromPath, false);
    const fromPath = L.initialMeta(null, 'Artist - Album (1999)/02 Song.flac');
    assert.equal(fromPath.meta.title, 'Song');
    assert.deepEqual(fromPath.meta.artists, ['Artist']);
    assert.equal(fromPath.meta.album, 'Album');
    assert.equal(fromPath.meta.releaseDate, '1999');
    assert.equal(fromPath.fromPath, true);
});

test('releaseTracks flattens media and keeps recordings, ISRCs and credits', () => {
    const tracks = L.releaseTracks(release);
    assert.equal(tracks.length, 3);
    assert.deepEqual(tracks[1], {
        key: '1-2', disc: 1, position: 2, number: 2, title: 'Middle Song', lengthMs: 180000, recordingId: 'r2', isrcs: [],
        artists: ['Band', 'Guest'], trackTotal: 3, format: 'Digital Media',
    });
});

test('matchRelease maps by track number, then title, then duration', () => {
    const mbTracks = L.releaseTracks(release);
    const byNumber = L.matchRelease([
        track('a', { trackNumber: 3, title: 'closing time' }, { duration: 300 }),
        track('b', { trackNumber: 1, title: 'Opening' }, { duration: 200.5 }),
    ], mbTracks);
    assert.equal(byNumber.assignments.a.key, '1-3');
    assert.equal(byNumber.assignments.b.key, '1-1');
    assert.equal(L.confidenceLabel(byNumber.assignments.a.score), 'high');

    const byTitle = L.matchRelease([
        track('x', { title: 'Middle Song (Remastered)' }),
        track('y', { title: 'Opening' }),
    ], mbTracks);
    assert.equal(byTitle.assignments.x.key, '1-2');
    assert.equal(byTitle.assignments.y.key, '1-1');

    const byDuration = L.matchRelease([
        track('p', { title: 'Track 1' }, { duration: 299 }),
        track('q', { title: 'Track 2' }, { duration: 181 }),
    ], mbTracks);
    assert.equal(byDuration.assignments.p, undefined);
    const wrongNumbers = L.matchRelease([
        track('m', { trackNumber: 2, title: 'Opening' }, { duration: 200 }),
        track('n', { trackNumber: 1, title: 'Middle Song' }, { duration: 180 }),
    ], mbTracks);
    assert.equal(wrongNumbers.assignments.m.key, '1-1');
    assert.equal(wrongNumbers.assignments.n.key, '1-2');

    const isrc = L.matchRelease([track('i', { isrc: 'GBAAA1100001', title: 'Whatever' })], mbTracks);
    assert.equal(isrc.assignments.i.key, '1-1');
});

test('matchRelease assigns every release track at most once', () => {
    const mbTracks = L.releaseTracks(release);
    const result = L.matchRelease([
        track('a', { trackNumber: 1, title: 'Opening' }),
        track('b', { trackNumber: 1, title: 'Opening' }),
    ], mbTracks);
    const keys = Object.values(result.assignments).map(a => a.key);
    assert.equal(new Set(keys).size, keys.length);
});

test('rankCandidates puts the release with the right track count and barcode first', () => {
    const other = { ...release, id: 'other', barcode: null, media: [{ ...release.media[0], trackCount: 5 }] };
    const files = [track('1', { trackNumber: 1, title: 'Opening' }), track('2', { trackNumber: 2, title: 'Middle Song' }), track('3', { trackNumber: 3, title: 'Closing Time' })];
    const ranked = L.rankCandidates([other, release, release], files, { barcode: '123456789012', title: 'The Album' });
    assert.equal(ranked.length, 2);
    assert.equal(ranked[0].release.id, release.id);
    assert.equal(ranked[0].summary.trackCount, 3);
    assert.equal(ranked[0].fit.matched, 3);
});

test('applyRelease fills album and track fields from MusicBrainz', () => {
    const mbTrack = L.releaseTracks(release)[1];
    const meta = L.applyRelease({ ...L.emptyMeta(), title: 'middle', artists: ['band'] }, release, mbTrack);
    assert.equal(meta.title, 'Middle Song');
    assert.deepEqual(meta.artists, ['Band', 'Guest']);
    assert.deepEqual(meta.albumArtists, ['Band']);
    assert.equal(meta.album, 'The Album');
    assert.equal(meta.trackNumber, 2);
    assert.equal(meta.trackTotal, 3);
    assert.equal(meta.discNumber, 1);
    assert.equal(meta.discTotal, 1);
    assert.equal(meta.releaseDate, '2011-05-03');
    assert.equal(meta.barcode, '0123456789012');
    assert.equal(meta.musicBrainzRecordingId, 'r2');
    assert.equal(meta.musicBrainzReleaseId, release.id);
    assert.equal(meta.musicBrainzReleaseGroupId, release.releaseGroup.id);
    assert.equal(meta.genre, 'Indie Rock');
    const keepIsrc = L.applyRelease({ ...L.emptyMeta(), isrc: 'gbaaa1100001' }, release, L.releaseTracks(release)[0]);
    assert.equal(keepIsrc.isrc, 'gbaaa1100001');
});

test('bulk operations change only what they should', () => {
    const tracks = [track('1', { title: 'a song (feat. X & Y)', artists: ['Main'], trackNumber: 9 }), track('2', { title: 'another one ft. Z', artists: ['Main'], genre: 'Pop' })];
    assert.deepEqual(L.numberSequentially(tracks).map(t => t.meta.trackNumber), [1, 2]);
    assert.deepEqual(L.setField(tracks, 'artists', ['New']).map(t => t.meta.artists), [['New'], ['New']]);
    assert.deepEqual(L.fillDown(tracks, 'genre').map(t => t.meta.genre), [null, null]);
    assert.deepEqual(L.fillDown([...tracks].reverse(), 'genre').map(t => t.meta.genre), ['Pop', 'Pop']);
    const stripped = L.stripFeatTracks(tracks);
    assert.equal(stripped[0].meta.title, 'a song');
    assert.deepEqual(stripped[0].meta.artists, ['Main', 'X', 'Y']);
    assert.equal(stripped[1].meta.title, 'another one');
    assert.deepEqual(stripped[1].meta.artists, ['Main', 'Z']);
    assert.equal(tracks[0].meta.title, 'a song (feat. X & Y)');
    const inArtist = L.stripFeat({ ...L.emptyMeta(), title: 'Plain', artists: ['Main feat. Other'] });
    assert.deepEqual(inArtist.artists, ['Main', 'Other']);
});

test('titleCase capitalises words and keeps small words, acronyms and feat. lowercase', () => {
    assert.equal(L.titleCase('the end of the world'), 'The End of the World');
    assert.equal(L.titleCase('live at the BBC'), 'Live at the BBC');
    assert.equal(L.titleCase('song (feat. someone)'), 'Song (feat. Someone)');
    assert.equal(L.titleCase('part one: the beginning'), 'Part One: The Beginning');
    assert.equal(L.titleCase('rock-n-roll in the USA'), 'Rock-N-Roll in the USA');
    assert.equal(L.titleCase("don't stop me now"), "Don't Stop Me Now");
    assert.equal(L.titleCase('McCartney goes to iTunes'), 'McCartney Goes to iTunes');
});

test('validateAlbum reports hard errors and warnings', () => {
    const tracks = [
        track('1', { title: 'A', artists: ['X'], album: 'Al', trackNumber: 1 }),
        track('2', { title: '', artists: [], album: 'Al', trackNumber: 1, releaseDate: '2011-13' }),
        track('3', { title: 'C', artists: ['X'], album: 'Other', trackNumber: 2, discNumber: 1 }, { library: [{ id: 's', title: 'C', album: 'Old' }] }),
    ];
    const v = L.validateAlbum(tracks);
    const levels = id => (v.tracks[id] ?? []).map(i => `${i.level}:${i.field ?? ''}`);
    assert.ok(levels('2').includes('error:title'));
    assert.ok(levels('2').includes('error:artists'));
    assert.ok(levels('2').includes('error:releaseDate'));
    assert.ok(levels('1').includes('warning:trackNumber'));
    assert.ok(levels('2').includes('warning:trackNumber'));
    assert.ok(!levels('3').includes('warning:trackNumber'));
    assert.ok(levels('3').includes('warning:'));
    assert.ok(v.album.some(i => i.message.includes('different album names')));
    assert.equal(levels('1').filter(l => l.startsWith('error')).length, 0);
});

test('validateAlbum mentions lossy files once per album', () => {
    const v = L.validateAlbum([track('1', { title: 'A', artists: ['X'], album: 'Al' }, { lossy: true }), track('2', { title: 'B', artists: ['X'], album: 'Al' })]);
    assert.equal(v.album.filter(i => i.level === 'info').length, 1);
    assert.equal(v.tracks['1'], undefined);
});

test('uploadMetadata drops empty values and adds the year', () => {
    const meta = { ...L.emptyMeta(), title: 'T', artists: ['A', 'B'], albumArtists: [], releaseDate: '2011-05-03', trackNumber: 1, explicit: false };
    assert.deepEqual(L.uploadMetadata(meta), { title: 'T', artists: ['A', 'B'], trackNumber: 1, releaseDate: '2011-05-03', explicit: false, year: '2011' });
});

test('field values are parsed from text', () => {
    assert.deepEqual(L.parseFieldValue('artists', ' A ;B; '), ['A', 'B']);
    assert.equal(L.parseFieldValue('trackNumber', '07'), 7);
    assert.equal(L.parseFieldValue('trackNumber', 'x'), 'x');
    assert.equal(L.parseFieldValue('trackNumber', ''), null);
    assert.equal(L.parseFieldValue('isrc', 'us-rc1-76-07839'), 'USRC17607839');
    assert.equal(L.parseFieldValue('explicit', 'yes'), true);
    assert.equal(L.formatFieldValue('artists', ['A', 'B']), 'A; B');
});

test('commonValue tells shared from mixed values', () => {
    assert.deepEqual(L.commonValue([track('1', { album: 'A' }), track('2', { album: 'A' })], 'album'), { value: 'A', mixed: false });
    assert.deepEqual(L.commonValue([track('1', { album: 'A' }), track('2', { album: 'B' })], 'album'), { value: null, mixed: true });
});

test('helpers for selection, covers, references and library matches', () => {
    assert.deepEqual(L.rangeBetween(['a', 'b', 'c', 'd'], 'c', 'a'), ['a', 'b', 'c']);
    assert.equal(L.pickCover(['x/back.jpg', 'x/folder.jpg', 'x/front.png', 'x/scan.png']), 'x/front.png');
    assert.equal(L.coverRank('x/booklet.pdf'), -1);
    assert.equal(L.parseMbReleaseRef('https://musicbrainz.org/release/1E477F68-C407-4EAE-AD01-518528CEDC2C'), '1e477f68-c407-4eae-ad01-518528cedc2c');
    assert.equal(L.parseMbReleaseRef('nothing'), null);
    assert.equal(L.classifyFile('a/b.FLAC'), 'audio');
    assert.equal(L.classifyFile('a.zip'), 'zip');
    assert.equal(L.isLossyExtension('x.opus'), true);
    const lib = [
        { id: '1', name: 'The Album (Deluxe)', artists: [{ name: 'Band' }] },
        { id: '2', name: 'The Album', artists: [{ name: 'Someone Else' }] },
        { id: '3', name: 'Different', artists: [{ name: 'Band' }] },
    ];
    assert.deepEqual(L.libraryAlbumMatches(lib, 'The Album', ['Band']).map(a => a.id), ['1']);
    assert.equal(L.formatDuration(3725), '1:02:05');
    assert.equal(L.formatBytes(1536), '1.5 KB');
});
