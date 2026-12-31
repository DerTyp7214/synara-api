import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import * as S from '../../../main/resources/static/admin/signin.js';

test('randomToken is a fresh base64url value long enough for a code verifier', () => {
    const tokens = new Set(Array.from({ length: 20 }, () => S.randomToken()));
    assert.equal(tokens.size, 20);
    tokens.forEach(token => assert.match(token, /^[A-Za-z0-9_-]{43,128}$/));
});

test('challengeOf is the unpadded base64url SHA-256 of the verifier', async () => {
    assert.equal(await S.challengeOf('dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk'), 'E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM');
});

test('parseAnswer reads a code or an error and ignores other addresses', () => {
    assert.deepEqual(S.parseAnswer('?code=abc&state=s'), { code: 'abc', error: null, description: null, state: 's' });
    assert.deepEqual(S.parseAnswer('?error=not_linked&error_description=Not%20linked&state=s'), {
        code: null, error: 'not_linked', description: 'Not linked', state: 's',
    });
    assert.equal(S.parseAnswer(''), null);
    assert.equal(S.parseAnswer('?next=%2Fadmin%2Fmirror&state=s'), null);
});

test('withoutAnswer drops the answer and keeps everything else', () => {
    assert.equal(S.withoutAnswer('?code=abc&state=s&iss=x'), '');
    assert.equal(S.withoutAnswer('?next=%2Fadmin%2Ftasks&error=access_denied&error_description=no&state=s'), '?next=%2Fadmin%2Ftasks');
});

test('returnPage accepts only the own admin pages', () => {
    ['/admin', '/admin/tasks', '/admin/upload', '/admin/mirror', '/admin#/', '/admin#/page/users?x=1']
        .forEach(page => assert.equal(S.returnPage(page), page));
    [
        null, undefined, '', 'https://evil.example', '//evil.example', '/admin/../x', '/admin/mirror/', '/admin?next=/admin',
        '/administrator', '/admin#x', '/admin/tasks#/', '/static/admin/session.js', 'javascript:alert(1)',
    ].forEach(page => assert.equal(S.returnPage(page), null, String(page)));
});

test('basePath and currentPage name the page below a base path', () => {
    assert.equal(S.basePath('/admin'), '');
    assert.equal(S.basePath('/admin/tasks'), '');
    assert.equal(S.basePath('/music/admin/upload'), '/music');
    assert.equal(S.currentPage('/admin', ''), '/admin');
    assert.equal(S.currentPage('/admin', '#/page/a'), '/admin#/page/a');
    assert.equal(S.currentPage('/music/admin/tasks', ''), '/admin/tasks');
    assert.equal(S.currentPage('/admin/', ''), '/admin');
    assert.equal(S.currentPage('/admin/unknown', ''), '/admin');
});

test('navigationTo tells a stay, a fragment change and a page load apart', () => {
    assert.equal(S.navigationTo('/admin', '/admin'), 'stay');
    assert.equal(S.navigationTo('/admin', '/admin#/page/a'), 'fragment');
    assert.equal(S.navigationTo('/admin?next=x', '/admin#/page/a'), 'load');
    assert.equal(S.navigationTo('/admin', '/admin/mirror'), 'load');
    assert.equal(S.navigationTo('/admin#/page/a', '/admin'), 'load');
});

test('isWebAddress only lets http and https through', () => {
    assert.ok(S.isWebAddress('https://id.example/authorize?x=1'));
    assert.ok(S.isWebAddress('http://127.0.0.1:8080/authorize'));
    ['javascript:alert(1)', 'data:text/html,x', '/relative', '', undefined].forEach(value => assert.ok(!S.isWebAddress(value)));
});

test('screenFor follows the password setting only with a provider', () => {
    const oidc = { label: 'Acme' };
    const passwordOnly = { sso: null, password: true, ssoFirst: false };
    assert.deepEqual(S.screenFor(null), passwordOnly);
    assert.deepEqual(S.screenFor({ passwordLogin: 'EVERYONE', oidc: null }), passwordOnly);
    assert.deepEqual(S.screenFor({ passwordLogin: 'OFF' }), passwordOnly);
    assert.deepEqual(S.screenFor({ passwordLogin: 'EVERYONE', oidc }), { sso: oidc, password: true, ssoFirst: false });
    assert.deepEqual(S.screenFor({ passwordLogin: 'ADMINS', oidc }), { sso: oidc, password: true, ssoFirst: true });
    assert.deepEqual(S.screenFor({ passwordLogin: 'OFF', oidc }), { sso: oidc, password: false, ssoFirst: true });
});

test('the mirror page asks to be returned to a page the sign-in accepts', () => {
    const source = readFileSync(new URL('../../../main/resources/static/mirror.js', import.meta.url), 'utf8');
    const [, page] = source.match(/next=\$\{encodeURIComponent\('([^']+)'\)\}/);
    assert.equal(page, '/admin/mirror');
    assert.equal(S.returnPage(page), page);
});
